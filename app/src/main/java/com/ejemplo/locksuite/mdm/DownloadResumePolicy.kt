package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * Pure download-resilience policy for Store & OTA downloads (no Android dependencies).
 *
 * Governs partial `.part` cache naming, strict HTTP `Content-Range` / `ETag` compatibility
 * validation on `206 Partial Content`, progress-aware retry budgeting, and transient vs.
 * permanent error classification.
 */
object DownloadResumePolicy {

    const val MIN_PROGRESS_FOR_RETRY_RESET_BYTES = 256L * 1024L
    const val MAX_CONSECUTIVE_NO_PROGRESS_FAILURES = 4
    const val MAX_TOTAL_ATTEMPTS = 12
    const val NETWORK_HANDOFF_WAIT_MAX_MS = 15_000L
    const val PARTIAL_CACHE_PREFIX = "store_part_"
    const val PARTIAL_CACHE_SUFFIX = ".part"

    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
    private val CONTENT_RANGE_416_REGEX = Regex("^bytes\\s+\\*/(\\d+)$", RegexOption.IGNORE_CASE)

    data class ContentRangeInfo(val start: Long, val end: Long, val total: Long)

    fun parseContentRange416Total(header: String?): Long {
        val raw = header?.trim() ?: return -1L
        val match = CONTENT_RANGE_416_REGEX.matchEntire(raw) ?: return -1L
        return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }

    fun partialCacheFileName(sha256: String?): String? {
        val norm = sha256?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (!SHA256_REGEX.matches(norm)) return null
        return "$PARTIAL_CACHE_PREFIX${norm.take(24)}$PARTIAL_CACHE_SUFFIX"
    }

    fun parseContentRange(header: String?): ContentRangeInfo? {
        val raw = header?.trim() ?: return null
        val match = CONTENT_RANGE_REGEX.matchEntire(raw) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        val totalRaw = match.groupValues[3]
        val total = if (totalRaw == "*") -1L else (totalRaw.toLongOrNull() ?: return null)
        if (total >= 0L && end >= total) return null
        return ContentRangeInfo(start = start, end = end, total = total)
    }

    private fun normalizeEtag(etag: String?): String {
        val trimmed = etag?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val withoutWeak = if (trimmed.startsWith("W/", ignoreCase = true)) {
            trimmed.substring(2).trim()
        } else {
            trimmed
        }
        return withoutWeak
    }

    fun isEtagCompatible(previousEtag: String?, currentEtag: String?): Boolean {
        val prev = normalizeEtag(previousEtag)
        val curr = normalizeEtag(currentEtag)
        if (prev.isEmpty() || curr.isEmpty()) return true
        return prev == curr
    }

    private val PERMANENT_OR_NON_RESUME_TOKENS = listOf(
        "HTTP 400",
        "HTTP 401",
        "HTTP 403",
        "HTTP 404",
        "HTTP 410",
        "HTTP 416",
        "huella",
        "sha-256",
        "espacio insuficiente",
        "tamaño máximo",
        "excede el límite",
        "URL de descarga inválida",
        "Solo se permiten descargas HTTPS",
        "paquete inválido",
        "cancelad",
        "firma digital",
        "requiere Android con API",
        "arquitectura",
        "splits",
        "Error al instalar"
    )

    fun shouldKeepPartialOnFailure(error: String?, wasCancelled: Boolean): Boolean {
        if (wasCancelled) return false
        val msg = error?.trim().orEmpty()
        if (msg.isEmpty()) return false
        return PERMANENT_OR_NON_RESUME_TOKENS.none { token ->
            msg.contains(token, ignoreCase = true)
        }
    }

    fun nextRetryDelayMs(consecutiveNoProgressFailures: Int): Long = when {
        consecutiveNoProgressFailures <= 1 -> 2_000L
        consecutiveNoProgressFailures == 2 -> 4_000L
        consecutiveNoProgressFailures == 3 -> 8_000L
        else -> 12_000L
    }

    fun canContinueRetrying(totalAttemptsDone: Int, consecutiveNoProgressFailures: Int): Boolean =
        totalAttemptsDone < MAX_TOTAL_ATTEMPTS &&
            consecutiveNoProgressFailures < MAX_CONSECUTIVE_NO_PROGRESS_FAILURES

    fun remainingBytesNeeded(totalBytes: Long, alreadyOnDiskBytes: Long): Long {
        if (totalBytes <= 0L) return 0L
        return (totalBytes - alreadyOnDiskBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
    }
}
