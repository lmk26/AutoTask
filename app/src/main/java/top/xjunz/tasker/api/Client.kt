/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.BuildConfig

/**
 * @author xjunz 2023/03/01
 */
class Client {

    private val host = "http://no-such-host:886"

    private val httpClient: HttpClient = HttpClient(CIO) {
        expectSuccess = false
        engine {
            requestTimeout = 5000
        }
    }

    /**
     * Dedicated client for the update check, with timeouts the release endpoints
     * actually need.
     *
     * [httpClient] caps every request at 5s at the engine level, and that cap is
     * hard: it applies *below* any `withTimeout`, so it would silently clip the
     * 10s/15s per-source budgets to 5s and turn a slow-but-working Gitee
     * (measured 4-7s here) into a spurious "timeout" fallback. The purchase calls
     * that share [httpClient] talk to a different, tiny endpoint, so raising its
     * timeout globally would be the wrong fix - this client is only used for
     * `releases/latest` and the HEAD size probe.
     */
    private val releaseHttpClient: HttpClient = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) {
            // Generous ceilings; the real budget is enforced per source by
            // withTimeout() in fetchRelease(), so these must not be the limit.
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 15_000
        }
    }

    suspend fun getCurrentPrice(): HttpResponse {
        return withContext(Dispatchers.IO) {
            httpClient.post("$host/p/c")
        }
    }

    suspend fun createOrder(deviceId: String): HttpResponse {
        return withContext(Dispatchers.IO) {
            httpClient.post("$host/o/c") {
                encryptHeaders(deviceId)
            }
        }
    }

    suspend fun checkOderState(orderId: String): HttpResponse {
        return withContext(Dispatchers.IO) {
            httpClient.post("$host/o/r") {
                encryptHeaders(orderId)
            }
        }
    }

    suspend fun restorePurchase(uid: String, deviceId: String): HttpResponse {
        return withContext(Dispatchers.IO) {
            httpClient.post("$host/u/c") {
                encryptHeaders(uid, deviceId)
            }
        }
    }

    suspend fun consumeRedeem(code: String, deviceId: String): HttpResponse {
        return withContext(Dispatchers.IO) {
            httpClient.post("$host/g/c") {
                encryptHeaders(code, deviceId)
            }
        }
    }

    /**
     * Fetches the latest release, preferring Gitee and falling back to GitHub.
     *
     * The original author's update server (bq04 / AppCenter) is out of service.
     * Gitee is asked first because `api.github.com` is often slow or blocked from
     * mainland China; GitHub answers the same JSON shape, so a Gitee failure
     * (network error, non-2xx, unparsable body) simply falls through to it.
     *
     * Each source gets its own timeout ([UpdateSource.timeoutMills]) clipped to
     * what is left of [TOTAL_UPDATE_FETCH_BUDGET_MILLS], so the fallback always
     * gets a real chance instead of waiting behind a Gitee stall. Both failing
     * yields [ReleaseFetchResult.Failure] - never a fabricated success.
     *
     * `Accept: application/json` is sent to both: Gitee only speaks JSON, and
     * GitHub's API answers `application/json` as well, so one header serves both
     * and no branching is needed.
     */
    suspend fun getLatestRelease(forceRefresh: Boolean = false): ReleaseFetchResult {
        val now = System.currentTimeMillis()
        UpdateCheckCache.get(now, forceRefresh)?.let { cached ->
            logcat("UpdateSource: ${cached.source.label} served from cache (force=$forceRefresh)")
            return cached
        }
        UpdateCheckCache.recordAttempt(now)
        val result = resolveReleaseInOrder(
            totalBudgetMills = TOTAL_UPDATE_FETCH_BUDGET_MILLS,
            clock = System::currentTimeMillis
        ) { source, budgetMills ->
            fetchRelease(source, budgetMills)
        }
        if (result is ReleaseFetchResult.Success) {
            logcat("UpdateSource: served by ${result.source.label} (${result.release.tagName})")
            UpdateCheckCache.store(System.currentTimeMillis(), result)
        } else {
            logcat("UpdateSource: failed, $result")
        }
        return result
    }

    /**
     * Asks one [source] for its latest release within [budgetMills], returning a
     * [ReleaseFetchResult.Failure] (never throwing) on any problem so the caller
     * can move on to the next source.
     */
    private suspend fun fetchRelease(
        source: UpdateSource,
        budgetMills: Long
    ): ReleaseFetchResult {
        return try {
            val response = withTimeout(budgetMills) {
                withContext(Dispatchers.IO) {
                    releaseHttpClient.get(source.latestUrl) {
                        header(HttpHeaders.Accept, "application/json")
                        header(HttpHeaders.UserAgent, "AutoTask/${BuildConfig.VERSION_NAME}")
                    }
                }
            }
            if (!response.status.isSuccess()) {
                return ReleaseFetchResult.Failure("HTTP ${response.status.value}")
            }
            val body = response.bodyAsText()
            val releases = parseGitHubReleaseList(body)
                ?: return ReleaseFetchResult.Failure("unexpected release payload")
            if (releases.isEmpty()) {
                return ReleaseFetchResult.Empty
            }
            val release = releases.first()
            if (release.tagName.isBlank()) {
                return ReleaseFetchResult.Failure("payload carries no tag_name")
            }
            ReleaseFetchResult.Success(
                release = release.withResolvedAssetSize { probeContentLength(it) },
                source = source
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: TimeoutCancellationException) {
            ReleaseFetchResult.Failure("timeout after ${budgetMills}ms")
        } catch (e: Throwable) {
            ReleaseFetchResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Reads `Content-Length` of [url] via HEAD, used only to fill in the asset
     * size Gitee omits. Returns null when the server does not say.
     */
    private suspend fun probeContentLength(url: String): Long? {
        val response = withTimeout(8_000L) {
            withContext(Dispatchers.IO) {
                releaseHttpClient.head(url) {
                    header(HttpHeaders.UserAgent, "AutoTask/${BuildConfig.VERSION_NAME}")
                }
            }
        }
        return response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.takeIf { it > 0L }
    }

    fun close() {
        httpClient.close()
        releaseHttpClient.close()
    }
}