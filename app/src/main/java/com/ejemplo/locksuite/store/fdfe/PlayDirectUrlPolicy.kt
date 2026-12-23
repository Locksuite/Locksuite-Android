package com.ejemplo.locksuite.store.fdfe

import java.net.URI
import java.util.Locale

/**
 * Política estricta de hosts permitidos para descargas directas de APK/splits desde Google Play
 * y para adjuntar cookies de autorización (`downloadAuthCookie`).
 */
object PlayDirectUrlPolicy {

    val ALLOWED_DOWNLOAD_SUFFIXES: List<String> = listOf(
        "gvt1.com",
        "gvt2.com",
        "gvt3.com",
        "dl.google.com",
        "play.googleapis.com",
        "android.clients.google.com",
        "googleusercontent.com"
    )

    private val IPV4_RE = Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")

    fun validateDownloadUrl(rawUrl: String?): String? {
        if (rawUrl == null) return null
        for (ch in rawUrl) {
            if (ch.code < 0x20 || ch.code == 0x7f || ch.isWhitespace()) return null
        }
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("https://", ignoreCase = true)) return null
        if (trimmed.contains("..") || trimmed.contains('\\')) return null

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (!uri.rawUserInfo.isNullOrEmpty()) return null
        if (uri.port != -1 && uri.port != 443) return null

        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (host.isEmpty() || host.contains(':') || IPV4_RE.matches(host)) return null

        val allowed = ALLOWED_DOWNLOAD_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
        return if (allowed) trimmed else null
    }

    fun isCookieSafeHost(rawUrl: String?): Boolean = validateDownloadUrl(rawUrl) != null
}
