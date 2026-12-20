package com.ejemplo.locksuite.mdm

import java.security.MessageDigest

/**
 * Política pura del canal Beta de actualizaciones de LockSuite (B.160).
 *
 * - Canal por defecto de los equipos y del panel: [CHANNEL_STABLE] (`version.json`).
 * - Canal opcional en todos los equipos desde el botón discreto «Actualización Beta»
 *   protegido por clave numérica de 4 dígitos (verificada en tiempo constante por SHA-256).
 */
object BetaUpdatePolicy {

    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_BETA = "beta"

    const val CMD_UPDATE_BETA = "UPDATE_LOCKSUITE_BETA"

    // SHA-256 hex (UTF-8) de la clave Beta de 4 dígitos.
    private const val EXPECTED_CODE_SHA256 =
        "169564455792f758d4dd0e6770c9dd5b9bd905d182e6cffa022e46d950e111f5"

    private val CODE_REGEX = Regex("^\\d{4}$")

    fun normalizeChannel(raw: String?): String =
        if (raw != null && raw.trim().equals(CHANNEL_BETA, ignoreCase = true)) {
            CHANNEL_BETA
        } else {
            CHANNEL_STABLE
        }

    fun isBetaChannel(raw: String?): Boolean =
        normalizeChannel(raw) == CHANNEL_BETA

    fun verifyCode(rawInput: String?): Boolean {
        val clean = rawInput?.trim() ?: return false
        if (!CODE_REGEX.matches(clean)) return false
        val actual = sha256Hex(clean)
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.US_ASCII),
            EXPECTED_CODE_SHA256.toByteArray(Charsets.US_ASCII)
        )
    }

    internal fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }
}
