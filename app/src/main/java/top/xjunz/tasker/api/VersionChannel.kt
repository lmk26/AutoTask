/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api

/**
 * Which prompt the update check has to raise, if any.
 *
 * The distinction exists because a `-beta` release is an opt-in preview: the
 * user may ask to stop being told about *those* while still wanting every
 * stable release. Collapsing the two into a single "ignore updates" flag would
 * silently drop stable releases too, which is exactly what must not happen.
 */
enum class UpdatePromptKind {

    /** Nothing to show: no newer version, or a beta the user muted. */
    NONE,

    /** A newer `-beta` build and the user has not muted betas. */
    BETA,

    /** A newer stable build. Always shown, whatever the beta mute says. */
    NORMAL
}

/**
 * True when [this] is a version name that identifies a beta build.
 *
 * Rule (deliberately narrow, so a non-beta can never be muted by accident):
 *
 * 1. Leading/trailing whitespace and a single leading `v`/`V` are dropped, so
 *    the Gitee spelling (`1.6.9.27-beta`) and the GitHub spelling
 *    (`v1.6.9.27-beta`) are treated identically.
 * 2. The **first** `-` starts the pre-release section; only identifiers after
 *    it are considered. The core part before it is never inspected, so
 *    `1.6.9.beta-hotfix` (core `1.6.9.beta`, pre-release id `hotfix`) is *not*
 *    a beta - a bare `contains("beta")` would have got that wrong.
 * 3. The pre-release section is split on `-` again, and any identifier that is
 *    `beta`, starts with `beta.` (`beta.1`, `beta.2`), or is `beta` followed by
 *    digits only (`beta2`) marks the whole version as a beta. Matching is
 *    case-insensitive so `-Beta` is accepted as well.
 *
 * Consequences, all covered by unit tests: `1.6.9.27-beta` -> true,
 * `v1.6.9.27-beta` -> true, `1.6.9.27-beta.1` -> true, `1.6.9.27` -> false,
 * `1.6.9.27-rc1` -> false, `1.6.9.beta-hotfix` -> false, `betamax` -> false.
 *
 * Note that this only answers "is it a beta". Whether a beta prompts at all is
 * [decideUpdatePrompt]'s job, and how a beta compares against the installed
 * version is [compareVersionNames]'s - see the release-convention note on
 * [decideUpdatePrompt] before touching either.
 */
fun String.isBetaVersion(): Boolean {
    var normalized = trim()
    if (normalized.isEmpty()) return false
    if (normalized.first() == 'v' || normalized.first() == 'V') {
        normalized = normalized.substring(1)
    }
    // Only the pre-release section may carry the marker; the core never does.
    val preReleaseStart = normalized.indexOf('-')
    if (preReleaseStart < 0) return false
    // A version needs a non-empty core; `-beta` alone names nothing.
    if (preReleaseStart == 0) return false
    val preRelease = normalized.substring(preReleaseStart + 1)
    if (preRelease.isEmpty()) return false
    return preRelease.split('-').any { it.isBetaPreReleaseIdentifier() }
}

/**
 * True when one semver pre-release identifier names a beta build.
 *
 * Kept separate from [isBetaVersion] so the accepted spellings are visible in
 * one place: `beta`, `beta.N` and `betaN` (digits only) - never `betamax`.
 */
private fun String.isBetaPreReleaseIdentifier(): Boolean {
    val id = lowercase()
    if (id == "beta") return true
    if (!id.startsWith("beta")) return false
    val tail = id.substring("beta".length)
    // `beta.1`, `beta.2`, ...
    if (tail.startsWith(".")) return tail.length > 1
    // `beta2`, but not `betamax`.
    return tail.isNotEmpty() && tail.all { it.isDigit() }
}

/**
 * The single place that decides which update prompt to show.
 *
 * The ordering of the branches is the whole point of this function, so it is
 * spelled out rather than folded into a boolean expression:
 *
 * - no newer version -> [UpdatePromptKind.NONE];
 * - a **stable** release always wins, whatever [suppressBeta] says - muting
 *   betas must never mute a stable release;
 * - a beta is muted only when [suppressBeta] is set.
 *
 * [isBeta] is expected to come from [isBetaVersion] on the release's version
 * name, so both update sources (Gitee first, GitHub fallback) share the rule.
 *
 * ## Release convention this relies on (deliberate, not an oversight)
 *
 * [compareVersionNames] compares **numeric segments only** and ignores any
 * pre-release suffix. `1.6.9.27-beta` and `1.6.9.27` therefore compare *equal*,
 * which means a user sitting on `1.6.9.27-beta` would never be told that
 * `1.6.9.27` shipped. That was reviewed on 2026-12-13 and resolved by
 * **convention instead of code**, by explicit product decision:
 *
 * > a stable release must bump its numeric core above its own beta, i.e. the
 * > beta `1.6.9.27-beta` is followed by the stable `1.6.9.28`, never by
 * > `1.6.9.27`.
 *
 * Under that convention every beta -> stable step increases a numeric segment,
 * the suffix-blind comparison sees a real difference, and the prompt fires. The
 * alternative - making a suffixed version sort *below* its equal-length core
 * (standard semver) - was rejected because it would also redefine how the
 * historical `-debug` / `r56` tags compare, and that is release-pipeline logic.
 *
 * So: **do not "fix" [compareVersionNames] without revisiting this.** If the
 * convention is ever dropped, this is the place that has to change.
 */
fun decideUpdatePrompt(
    hasUpdate: Boolean,
    isBeta: Boolean,
    suppressBeta: Boolean
): UpdatePromptKind {
    if (!hasUpdate) return UpdatePromptKind.NONE
    // Stable releases are never suppressed: this branch must stay *before* the
    // suppressBeta check.
    if (!isBeta) return UpdatePromptKind.NORMAL
    if (suppressBeta) return UpdatePromptKind.NONE
    return UpdatePromptKind.BETA
}
