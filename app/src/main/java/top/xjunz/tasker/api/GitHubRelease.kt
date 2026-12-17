/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api

import android.os.Build
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

// 本项目 GitHub 仓库所有者
const val UPDATE_REPO_OWNER = "lmk26"

// 本项目 GitHub 仓库名称
const val UPDATE_REPO_NAME = "AutoTask"

/**
 * The subset of the GitHub "get the latest release" payload that is used here.
 */
@Serializable
data class GitHubRelease(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("name") val name: String = "",
    @SerialName("body") val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    @SerialName("published_at") val publishedAt: String = "",
    @SerialName("assets") val assets: List<Asset> = emptyList()
) {

    @Serializable
    data class Asset(
        @SerialName("name") val name: String = "",
        @SerialName("size") val size: Long = 0,
        @SerialName("browser_download_url") val downloadUrl: String = ""
    )
}

private val gitHubJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

/**
 * Parses the payload of the GitHub "latest release" endpoint, returns null when
 * the response is not a release object (for example an error payload).
 */
fun parseGitHubRelease(json: String): GitHubRelease? {
    return runCatching { gitHubJson.decodeFromString<GitHubRelease>(json) }.getOrNull()
}

// 解析 GitHub releases 列表接口返回，兼容数组与单对象格式
fun parseGitHubReleaseList(json: String): List<GitHubRelease>? {
    val trimmed = json.trim()
    if (trimmed.startsWith("[")) {
        return runCatching { gitHubJson.decodeFromString<List<GitHubRelease>>(trimmed) }.getOrNull()
    }
    return parseGitHubRelease(trimmed)?.let(::listOf)
}

/**
 * Compares two version names such as `1.5.1`, `v1.4.7r56` or `1.5.1-debug`.
 *
 * Only the leading numeric segments are compared, so suffixes such as `r56` or
 * `-debug` never make two equal versions look different. Returns a positive
 * value when [left] is newer, a negative one when it is older and 0 when both
 * carry the same numbers.
 */
fun compareVersionNames(left: String, right: String): Int {
    val a = numericSegments(left)
    val b = numericSegments(right)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x.compareTo(y)
    }
    return 0
}

private fun numericSegments(version: String): List<Int> {
    return Regex("\\d+").findAll(version).mapNotNull { it.value.toIntOrNull() }.toList()
}

/**
 * Picks the APK asset that matches the ABI of the current device, falling back
 * to the universal package.
 *
 * ABI assets are named `<app>-<abi>-release.apk` by the release pipeline, so the
 * ABI appears as an *infix* (`-arm64-v8a-`), not as the suffix the old
 * `contains("-$abi.apk")` test assumed - that test matched nothing at all and
 * every device silently got the universal package. Both spellings are accepted
 * here so an older `app-arm64-v8a.apk` naming keeps working.
 *
 * Source archives (`v1.6.9.24.zip`, `.tar.gz`) and the `-source.zip` attachment
 * that the Gitee release page adds are dropped by the `.apk` filter, so they can
 * never be picked.
 */
fun GitHubRelease.pickApkAsset(): GitHubRelease.Asset? {
    val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
    if (apks.isEmpty()) return null
    val abi = currentAbiName()
    if (abi != null) {
        apks.firstOrNull { it.matchesAbi(abi) }?.let { return it }
    }
    return apks.firstOrNull { it.name.contains("universal", ignoreCase = true) } ?: apks.first()
}

/**
 * True when [name] carries [abi] as a whole `-`-delimited segment, in either the
 * `<app>-<abi>-release.apk` (current) or `<app>-<abi>.apk` (legacy) spelling.
 *
 * Deliberately not a bare `contains("-x86")`: that substring is also inside
 * `app-x86_64-release.apk`, which would hand an x86 device the wrong binary.
 */
private fun GitHubRelease.Asset.matchesAbi(abi: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith("-$abi.apk") || lower.contains("-$abi-")
}

private fun currentAbiName(): String? {
    val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: return null
    return when {
        abi.startsWith("arm64") -> "arm64-v8a"
        abi.startsWith("armeabi") -> "armeabi-v7a"
        abi.startsWith("x86_64") -> "x86_64"
        abi.startsWith("x86") -> "x86"
        else -> null
    }
}

/**
 * Converts the release into the model consumed by the update dialogs.
 *
 * [repositoryPageUrl] is a source-specific fallback for the release page: the
 * Gitee payload has no `html_url` (the key is simply absent, unlike GitHub's),
 * so without this the dialog's links would all be empty strings.
 */
fun GitHubRelease.toUpdateInfo(repositoryPageUrl: String = ""): UpdateInfo {
    val asset = pickApkAsset()
    val pageUrl = htmlUrl.ifBlank { repositoryPageUrl }
    val versionName = tagName.removePrefix("v").removePrefix("V").ifBlank { name }
    return UpdateInfo(
        binary = UpdateInfo.Binary(size = asset?.size ?: 0L),
        build = guessVersionCode(versionName).toString(),
        changelog = body.toDialogHtml(),
        direct_install_url = asset?.downloadUrl.orEmpty(),
        installUrl = pageUrl,
        install_url = pageUrl,
        name = name.ifBlank { versionName },
        update_url = pageUrl,
        updated_at = 0L,
        version = versionName,
        versionShort = versionName
    )
}

/**
 * Fills in the size of the ABI-matched asset when the payload omits it.
 *
 * Gitee's `assets[]` entries only carry `name` + `browser_download_url` - no
 * `size` at all - so the update dialog would otherwise claim the download is
 * "0 B". [probe] is expected to issue a HEAD request and return the
 * `Content-Length`; it is only called when the size is genuinely missing, so a
 * GitHub payload (which does carry sizes) costs no extra request and a Gitee
 * check costs exactly one. A null result leaves the release untouched rather
 * than failing the whole update check over a cosmetic detail.
 */
suspend fun GitHubRelease.withResolvedAssetSize(
    probe: suspend (url: String) -> Long?
): GitHubRelease {
    val picked = pickApkAsset() ?: return this
    if (picked.size > 0L || picked.downloadUrl.isBlank()) return this
    val size = runCatching { probe(picked.downloadUrl) }.getOrNull() ?: return this
    if (size <= 0L) return this
    return copy(
        assets = assets.map { if (it === picked) it.copy(size = size) else it }
    )
}

private fun guessVersionCode(versionName: String): Int {
    val segments = numericSegments(versionName)
    return segments.getOrElse(0) { 0 } * 10000 +
            segments.getOrElse(1) { 0 } * 100 +
            segments.getOrElse(2) { 0 }
}

/**
 * Release notes are markdown and the update dialog renders HTML, so escape the
 * markdown text and keep its line structure.
 */
private fun String.toDialogHtml(): String {
    if (isBlank()) return ""
    return replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\r\n", "\n")
        .lines()
        .joinToString("<br>")
}
