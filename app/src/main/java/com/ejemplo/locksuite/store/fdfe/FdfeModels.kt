package com.ejemplo.locksuite.store.fdfe

import java.util.Locale

data class FdfeDeviceProfile(
    val sdkInt: Int,
    val abis: List<String>,
    val densityDpi: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val locale: String
) {
    fun profileFingerprint(): String {
        val abisKey = abis.joinToString(",") { it.trim().lowercase(Locale.ROOT) }
        val langKey = locale.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_').ifEmpty { "es" }
        val dpiBucket = when {
            densityDpi <= 190 -> 160
            densityDpi <= 280 -> 240
            densityDpi <= 400 -> 320
            densityDpi <= 560 -> 480
            else -> 640
        }
        return "$sdkInt|$abisKey|$dpiBucket|$langKey"
    }
}

data class FdfeSession(
    val authToken: String,
    val gsfId: String,
    val consistencyToken: String,
    val deviceConfigToken: String,
    val dfeCookie: String,
    val userAgent: String,
    val locale: String,
    val expiresAtMs: Long,
    val accountSlot: String
) {
    fun isValid(nowMs: Long, skewMs: Long = 5L * 60_000L): Boolean =
        authToken.isNotBlank() &&
            gsfId.isNotBlank() &&
            userAgent.isNotBlank() &&
            expiresAtMs > nowMs + skewMs

    companion object {
        /** Lo que dura una sesión si el servidor no dice cuánto (él las entrega por 40 min). */
        internal const val DEFAULT_TTL_MS = 35L * 60_000L
        private const val MIN_TTL_MS = 60_000L
        private const val MAX_TTL_MS = 60L * 60_000L

        /**
         * Vencimiento de la sesión en el reloj de ESTE equipo.
         *
         * 30/12/2026 (B.173): antes se guardaba tal cual la hora de vencimiento del servidor y se la
         * comparaba con el reloj del celular. Con el celular adelantado más de media hora la sesión nacía
         * vencida: cada descarga pedía otra, hasta agotar las 20 por hora que da el servidor y quedarse sin
         * Tienda. Con el celular atrasado, se usaba una sesión ya vencida. Ahora se cuenta cuánto le QUEDA
         * según el servidor ([serverNowMs]) y se suma al reloj local. Un servidor que todavía no manda su
         * hora, o un dato absurdo, cae en [DEFAULT_TTL_MS].
         */
        fun localExpiry(serverExpiresAtMs: Long, serverNowMs: Long, localNowMs: Long): Long {
            val reference = if (serverNowMs > 0L) serverNowMs else localNowMs
            val ttl = serverExpiresAtMs - reference
            return localNowMs + if (ttl in MIN_TTL_MS..MAX_TTL_MS) ttl else DEFAULT_TTL_MS
        }
    }
}

data class FdfeAppDetails(
    val packageName: String,
    val title: String,
    val versionCode: Long,
    val versionName: String,
    val downloadSizeBytes: Long,
    val isFree: Boolean = true,
    val offerType: Int = 1,
    val certificateHashes: List<String> = emptyList(),
    val updatedOn: String = ""
)

data class FdfeCookie(
    val name: String,
    val value: String
)

data class FdfeApkPart(
    val name: String,
    val downloadUrl: String,
    val compressedDownloadUrl: String = "",
    val sizeBytes: Long = 0L,
    val compressedSizeBytes: Long = 0L,
    val sha256Hex: String = "",
    val sha1Hex: String = ""
) {
    fun effectiveUrl(): String = downloadUrl.ifBlank { compressedDownloadUrl }

    fun isGzipped(): Boolean = downloadUrl.isBlank() && compressedDownloadUrl.isNotBlank()

    fun effectiveSizeBytes(): Long =
        if (isGzipped() && compressedSizeBytes > 0L) compressedSizeBytes
        else if (sizeBytes > 0L) sizeBytes
        else compressedSizeBytes.coerceAtLeast(0L)

    fun hasValidHash(): Boolean =
        (sha256Hex.length == 64 && isHex(sha256Hex)) ||
            (sha1Hex.length == 40 && isHex(sha1Hex))

    private fun isHex(s: String): Boolean {
        for (c in s) {
            val ok = (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')
            if (!ok) return false
        }
        return true
    }
}

data class FdfeDeliveryResult(
    val status: Int,
    val basePart: FdfeApkPart?,
    val splits: List<FdfeApkPart> = emptyList(),
    val cookies: List<FdfeCookie> = emptyList(),
    val hasObb: Boolean = false,
    val serverError: String? = null
) {
    fun allParts(): List<FdfeApkPart> {
        val base = basePart ?: return emptyList()
        return listOf(base) + splits
    }

    fun totalSizeBytes(): Long {
        var total = 0L
        for (p in allParts()) {
            val sz = p.effectiveSizeBytes()
            if (sz > 0L) total += sz
        }
        return total
    }

    fun cookieHeaderValue(): String =
        cookies.filter { it.name.isNotBlank() && it.value.isNotBlank() }
            .joinToString("; ") { "${it.name}=${it.value}" }
}

data class FdfeBuyResult(
    val encodedDeliveryToken: String = "",
    val inlineDelivery: FdfeDeliveryResult? = null,
    val status: Int = 0,
    val serverError: String? = null
)

sealed class FdfeError(val message: String) {
    class AuthExpired(msg: String = "Sesión Google Play vencida") : FdfeError(msg)
    class RateLimited(val retryAfterSec: Int, msg: String = "Google Play limitó temporalmente las consultas") : FdfeError(msg)
    class Forbidden(msg: String) : FdfeError(msg)
    class NotFound(val packageName: String) : FdfeError("La app $packageName no está disponible en Google Play")
    class PaidApp(val packageName: String) : FdfeError("La app $packageName requiere compra en Google Play")
    class DeviceIncompatible(msg: String) : FdfeError(msg)
    class PoolUnavailable(msg: String) : FdfeError(msg)
    class Network(msg: String) : FdfeError(msg)
    class Protocol(msg: String) : FdfeError(msg)
}
