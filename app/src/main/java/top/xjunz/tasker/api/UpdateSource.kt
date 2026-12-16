/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Owner of the Gitee mirror that hosts the same releases as the GitHub repo.
 *
 * Gitee is reachable from mainland China without a proxy, while `api.github.com`
 * is frequently slow or outright unreachable there, so Gitee is the preferred
 * update channel and GitHub is only the fallback. Both expose the *same* JSON
 * shape at their "latest release" endpoint, which is why [GitHubRelease] is
 * reused verbatim for either source.
 */
const val GITEE_REPO_OWNER = "grh4hytc-qdb6ws"

/** Repository name of the releases on the Gitee mirror. */
const val GITEE_REPO_NAME = "AutoTask"

/** Gitee "get the latest release" endpoint. Anonymous access works (no token). */
const val GITEE_RELEASES_LATEST =
    "https://gitee.com/api/v5/repos/$GITEE_REPO_OWNER/$GITEE_REPO_NAME/releases/latest"

/** GitHub "get the latest release" endpoint, used only as the fallback. */
const val GITHUB_RELEASES_LATEST =
    "https://api.github.com/repos/$UPDATE_REPO_OWNER/$UPDATE_REPO_NAME/releases/latest"

/**
 * How long a resolved release is reused without touching the network.
 *
 * Gitee rate limits anonymous callers to 60 requests per minute per IP
 * (`X-RateLimit-Limit: 60`), which a launch-time check on a frequently
 * restarted app could actually exhaust, and every check costs the user a
 * round trip for an answer that changes a few times a month at most.
 */
const val UPDATE_CACHE_TTL_MILLS = 30 * 60 * 1000L

/**
 * Floor for a *manual* re-check: the user's "check now" button bypasses
 * [UPDATE_CACHE_TTL_MILLS], but a second tap within this window still reuses
 * the cached answer so button mashing cannot burn the rate limit.
 */
const val FORCE_REFRESH_FLOOR_MILLS = 10 * 1000L

/**
 * Upper bound for one full resolution (Gitee + optional GitHub fallback).
 *
 * The two per-source budgets (10s + 15s) would add up to 25s of spinner in the
 * worst case; this caps the whole thing at 20s and hands the fallback whatever
 * time is left, so a slow Gitee cannot make the fallback pointless.
 */
const val TOTAL_UPDATE_FETCH_BUDGET_MILLS = 20_000L

/**
 * One place a release can be fetched from, in [PRIORITY] order.
 */
enum class UpdateSource(
    val label: String,
    val latestUrl: String,
    val timeoutMills: Long
) {

    /** Preferred: reachable from mainland China without a proxy. */
    GITEE("Gitee", GITEE_RELEASES_LATEST, 10_000L),

    /** Fallback: Gitee API payload is a mirror of this one. */
    GITHUB("GitHub", GITHUB_RELEASES_LATEST, 15_000L);

    /** Human-browsable release page, used when the payload carries no `html_url`. */
    fun tagPageUrl(tag: String): String = when (this) {
        GITEE -> "https://gitee.com/$GITEE_REPO_OWNER/$GITEE_REPO_NAME/releases/tag/$tag"
        GITHUB -> "https://github.com/$UPDATE_REPO_OWNER/$UPDATE_REPO_NAME/releases/tag/$tag"
    }

    companion object {

        /**
         * Resolution order: Gitee first, GitHub only when Gitee has nothing.
         */
        val PRIORITY: List<UpdateSource> = listOf(GITEE, GITHUB)
    }
}

/**
 * Outcome of one "is there a newer build?" resolution.
 *
 * [Failure] is a real failure: both sources were tried and neither produced a
 * parsable release. It must never be reported as "you are up to date".
 */
sealed interface ReleaseFetchResult {

    /** A release was obtained. [fromCache] means no network call was made. */
    data class Success(
        val release: GitHubRelease,
        val source: UpdateSource,
        val fromCache: Boolean = false
    ) : ReleaseFetchResult

    /** No source produced a release; [reason] names each source's failure. */
    data class Failure(val reason: String) : ReleaseFetchResult
}

/**
 * Walks [UpdateSource.PRIORITY] and returns the first source that yields a
 * release, so Gitee is always asked before GitHub and a Gitee failure falls
 * through to GitHub instead of failing the check.
 *
 * [clock] and [fetch] are injected to keep this free of Android/ktor types (and
 * unit-testable): [fetch] receives the source plus the milliseconds it may
 * spend, which is its per-source budget clipped to the remaining share of
 * [totalBudgetMills]. When every source failed, a [ReleaseFetchResult.Failure]
 * carrying each reason is returned - never a success placeholder.
 */
suspend fun resolveReleaseInOrder(
    totalBudgetMills: Long,
    clock: () -> Long,
    fetch: suspend (source: UpdateSource, budgetMills: Long) -> ReleaseFetchResult
): ReleaseFetchResult {
    val deadline = clock() + totalBudgetMills
    val failures = ArrayList<String>()
    for (source in UpdateSource.PRIORITY) {
        val remaining = deadline - clock()
        if (remaining <= 0L) {
            failures.add("${source.label}: no time budget left")
            break
        }
        when (val result = fetch(source, minOf(source.timeoutMills, remaining))) {
            is ReleaseFetchResult.Success -> return result
            is ReleaseFetchResult.Failure -> failures.add("${source.label}: ${result.reason}")
        }
    }
    return ReleaseFetchResult.Failure(failures.joinToString("; "))
}

/**
 * Process-wide memory cache for the last successful resolution.
 *
 * Deliberately not persisted: a cold start re-checks once, which is what the
 * launch-time check wants anyway, and nothing here may outlive a process.
 */
object UpdateCheckCache {

    @Volatile
    private var cached: ReleaseFetchResult.Success? = null

    @Volatile
    private var cachedAt: Long = 0L

    @Volatile
    private var lastAttemptAt: Long = 0L

    /**
     * Returns a cached success that may be served instead of hitting the
     * network, or null when the caller has to fetch.
     *
     * A plain (automatic) check reuses the cache for [UPDATE_CACHE_TTL_MILLS].
     * A forced (manual) check ignores that TTL but still respects
     * [FORCE_REFRESH_FLOOR_MILLS] since the last attempt.
     */
    fun get(now: Long, forceRefresh: Boolean): ReleaseFetchResult.Success? {
        val hit = cached ?: return null
        if (forceRefresh) {
            val recent = lastAttemptAt != 0L && now - lastAttemptAt < FORCE_REFRESH_FLOOR_MILLS
            return if (recent) hit.copy(fromCache = true) else null
        }
        return if (now - cachedAt < UPDATE_CACHE_TTL_MILLS) hit.copy(fromCache = true) else null
    }

    /** Records that a network attempt is starting, for the forced-check floor. */
    fun recordAttempt(now: Long) {
        lastAttemptAt = now
    }

    /** Keeps [success] as the answer served for the next [UPDATE_CACHE_TTL_MILLS]. */
    fun store(now: Long, success: ReleaseFetchResult.Success) {
        cached = success
        cachedAt = now
    }

    /** Test-only hook: forget everything (no production caller). */
    fun clear() {
        cached = null
        cachedAt = 0L
        lastAttemptAt = 0L
    }
}
