package top.xjunz.tasker.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Android 17 (API 37) 局域网访问权限兼容工具。
 */
object LocalNetworkPermission {

    fun isGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return true
        return context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun needsRequest(context: Context, url: String): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            isLocalNetworkUrl(url) &&
            !isGranted(context)
    }

    /**
     * 基于字符串与 IP 数值判断目标地址是否为局域网地址，不触发 DNS 解析。
     */
    fun isLocalNetworkUrl(url: String): Boolean {
        val host = extractHost(url) ?: return false
        if (host == "localhost" || host == "::1") return false

        val ipv4 = parseIpv4(host)
        if (ipv4 != null) {
            val a = ipv4[0]
            val b = ipv4[1]
            if (a == 127) return false
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }

        if (host.contains(':')) {
            val normalized = host.lowercase()
            return normalized.startsWith("fe80:") ||
                normalized.startsWith("fc") ||
                normalized.startsWith("fd")
        }

        val lower = host.lowercase()
        return lower.endsWith(".local") ||
            lower.endsWith(".lan") ||
            lower.endsWith(".home") ||
            lower.endsWith(".internal") ||
            !lower.contains('.')
    }

    private fun extractHost(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val afterScheme = trimmed.substringAfter("://", trimmed)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.isEmpty()) return null
        if (hostPort.startsWith('[')) {
            val end = hostPort.indexOf(']')
            if (end <= 1) return null
            return hostPort.substring(1, end).trim().takeIf { it.isNotEmpty() }
        }
        val firstColon = hostPort.indexOf(':')
        val lastColon = hostPort.lastIndexOf(':')
        val host = if (firstColon != -1 && firstColon == lastColon) {
            hostPort.substring(0, firstColon)
        } else {
            hostPort
        }
        return host.trim().takeIf { it.isNotEmpty() }
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            octets[i] = num
        }
        return octets
    }
}
