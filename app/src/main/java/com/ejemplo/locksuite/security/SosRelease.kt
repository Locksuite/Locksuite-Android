package com.ejemplo.locksuite.security

import android.content.Context
import com.ejemplo.locksuite.BuildConfig
import com.ejemplo.locksuite.util.PrefsHelper
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SOS: liberación de emergencia del Device Owner por DESAFÍO-RESPUESTA FIRMADO (Ed25519),
 * 100% offline, sin panel ni servidor. Complementa el código de recuperación por dispositivo.
 *
 * El equipo NO guarda ningún secreto reutilizable: solo una clave PÚBLICA Ed25519 embebida vía
 * `BuildConfig.SOS_RELEASE_PUBKEY`. La semilla privada vive únicamente fuera del repo para usarse
 * en `admin-backend/support/sos-signer.html`.
 */
object SosRelease {

    // --- Formato (tiene que coincidir byte a byte con admin-backend/support/sos-signer.html) ---
    internal const val VERSION: Byte = 0x01
    internal const val DOMAIN = "LOCKSUITE-SOS-v1"
    internal const val CHALLENGE_PREFIX = "LSOS1C:"
    internal const val RESPONSE_PREFIX = "LSOS1R:"

    internal const val DID_LEN = 8
    internal const val NONCE_LEN = 16
    internal const val SIG_LEN = 64
    internal const val PUBKEY_LEN = 32
    internal const val CHALLENGE_LEN = 1 + DID_LEN + NONCE_LEN + 4 + 2 // 31
    internal const val RESPONSE_LEN = 1 + SIG_LEN                      // 65 (ver + firma)

    const val TTL_MINUTES = 1440 // 24 horas

    private const val KEY_PENDING = "sos_pending_challenge"

    // --------------------------------------------------------------------------------
    //  Configuración
    // --------------------------------------------------------------------------------

    /** Clave pública Ed25519 embebida (32 bytes), o null si la build no tiene SOS configurado. */
    private fun publicKey(): ByteArray? {
        val raw = BuildConfig.SOS_RELEASE_PUBKEY.trim()
        if (raw.isEmpty()) return null
        return try {
            val bytes = PinManager.base64Decode(raw)
            if (bytes.size == PUBKEY_LEN) bytes else null
        } catch (_: Exception) {
            null
        }
    }

    /** true si esta build puede hacer la liberación SOS sin conexión. */
    fun isConfigured(): Boolean = publicKey() != null

    // --------------------------------------------------------------------------------
    //  Device ID
    // --------------------------------------------------------------------------------

    /** Primeros 8 bytes de SHA-256(ANDROID_ID). No expone el ANDROID_ID crudo. */
    private fun deviceId(context: Context): ByteArray {
        val androidId = try {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            )
        } catch (_: Exception) {
            null
        } ?: "locksuite-unknown-device"
        val digest = MessageDigest.getInstance("SHA-256").digest(androidId.toByteArray(Charsets.UTF_8))
        return digest.copyOfRange(0, DID_LEN)
    }

    // --------------------------------------------------------------------------------
    //  Desafío (helpers puros internos para pruebas unitarias JVM)
    // --------------------------------------------------------------------------------

    internal fun buildChallengeBytes(did: ByteArray, nonce: ByteArray, tsSeconds: Long, ttlMin: Int): ByteArray {
        val buf = ByteBuffer.allocate(CHALLENGE_LEN)
        buf.put(VERSION)
        buf.put(did)
        buf.put(nonce)
        buf.putInt(tsSeconds.toInt())
        buf.putShort(ttlMin.toShort())
        return buf.array()
    }

    internal data class ParsedChallenge(
        val bytes: ByteArray,
        val did: ByteArray,
        val nonce: ByteArray,
        val tsSeconds: Long,
        val ttlMin: Int
    )

    internal fun parseChallenge(bytes: ByteArray): ParsedChallenge? {
        if (bytes.size != CHALLENGE_LEN || bytes[0] != VERSION) return null
        val buf = ByteBuffer.wrap(bytes)
        buf.get()
        val did = ByteArray(DID_LEN); buf.get(did)
        val nonce = ByteArray(NONCE_LEN); buf.get(nonce)
        val ts = buf.int.toLong() and 0xFFFFFFFFL
        val ttl = buf.short.toInt() and 0xFFFF
        return ParsedChallenge(bytes, did, nonce, ts, ttl)
    }

    internal fun isExpired(c: ParsedChallenge, nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        return nowSec > c.tsSeconds + c.ttlMin.toLong() * 60L
    }

    internal fun encodeBase64Url(bytes: ByteArray): String =
        PinManager.base64EncodeNoWrap(bytes)
            .replace('+', '-')
            .replace('/', '_')
            .trimEnd('=')

    internal fun decodeBase64Url(s: String): ByteArray {
        val clean = s.trim().replace('-', '+').replace('_', '/')
        val padded = when (clean.length % 4) {
            2 -> "$clean=="
            3 -> "$clean="
            else -> clean
        }
        return PinManager.base64Decode(padded)
    }

    private fun loadPending(context: Context): ParsedChallenge? {
        val stored = PrefsHelper.getEncryptedPrefs(context).getString(KEY_PENDING, null) ?: return null
        val bytes = try {
            decodeBase64Url(stored)
        } catch (_: Exception) {
            return null
        }
        return parseChallenge(bytes)
    }

    private fun savePending(context: Context, bytes: ByteArray) {
        PrefsHelper.getEncryptedPrefs(context).edit()
            .putString(KEY_PENDING, encodeBase64Url(bytes))
            .commit()
    }

    private fun clearPending(context: Context) {
        PrefsHelper.getEncryptedPrefs(context).edit().remove(KEY_PENDING).commit()
    }

    @Synchronized
    private fun currentChallengeBytes(context: Context): ByteArray {
        val did = deviceId(context)
        val pending = loadPending(context)
        if (pending != null && !isExpired(pending) && pending.did.contentEquals(did)) {
            return pending.bytes
        }
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val tsSeconds = System.currentTimeMillis() / 1000L
        val bytes = buildChallengeBytes(did, nonce, tsSeconds, TTL_MINUTES)
        savePending(context, bytes)
        return bytes
    }

    fun challengeText(context: Context): String =
        CHALLENGE_PREFIX + encodeBase64Url(currentChallengeBytes(context))

    /** Mismo desafío en Crockford base32, en grupos de 5, para dictar por teléfono si hace falta. */
    fun challengeDictation(context: Context): String =
        crockford32(currentChallengeBytes(context)).chunked(5).joinToString("-")

    /** Fuerza un desafío nuevo (invalida el pendiente). */
    @Synchronized
    fun regenerate(context: Context) {
        clearPending(context)
        currentChallengeBytes(context)
    }

    // --------------------------------------------------------------------------------
    //  Respuesta
    // --------------------------------------------------------------------------------

    enum class FailReason { BAD_FORMAT, NO_CHALLENGE, NONCE_MISMATCH, DEVICE_MISMATCH, EXPIRED, BAD_SIGNATURE, NOT_CONFIGURED }

    sealed class Result {
        object Success : Result()
        data class Locked(val remainingMs: Long) : Result()
        data class Failed(val reason: FailReason) : Result()
    }

    /**
     * Verifica una respuesta `LSOS1R:...` (sincronizada para evitar doble consumo TOCTOU del nonce).
     * Si valida: consume el nonce (borra el pendiente) y limpia el rate-limit SOS.
     */
    @Synchronized
    fun verifyResponse(context: Context, scanned: String): Result {
        val pub = publicKey() ?: return Result.Failed(FailReason.NOT_CONFIGURED)

        when (val lock = PinManager.getLockoutState(context, PinManager.SOS_LOCKOUT)) {
            is LockoutState.Locked -> return Result.Locked(lock.remainingMs)
            LockoutState.Open -> {}
        }

        val text = scanned.trim()
        if (!text.startsWith(RESPONSE_PREFIX)) return Result.Failed(FailReason.BAD_FORMAT)
        val respBytes = try {
            decodeBase64Url(text.removePrefix(RESPONSE_PREFIX))
        } catch (_: Exception) {
            return Result.Failed(FailReason.BAD_FORMAT)
        }
        if (respBytes.size != RESPONSE_LEN || respBytes[0] != VERSION) {
            return Result.Failed(FailReason.BAD_FORMAT)
        }
        val sig = respBytes.copyOfRange(1, RESPONSE_LEN)

        val pending = loadPending(context) ?: return Result.Failed(FailReason.NO_CHALLENGE)

        if (!pending.did.contentEquals(deviceId(context))) {
            clearPending(context)
            return fail(context, FailReason.DEVICE_MISMATCH)
        }
        if (isExpired(pending)) {
            clearPending(context)
            return fail(context, FailReason.EXPIRED)
        }

        val signedMessage = buildSignedMessage(pending.bytes)
        if (!verifyEd25519(pub, signedMessage, sig)) return fail(context, FailReason.BAD_SIGNATURE)

        clearPending(context)
        PinManager.resetAttempts(context, PinManager.SOS_LOCKOUT)
        return Result.Success
    }

    private fun fail(context: Context, reason: FailReason): Result {
        PinManager.recordFailedAttempt(context, PinManager.SOS_LOCKOUT)
        return Result.Failed(reason)
    }

    fun lockoutState(context: Context): LockoutState =
        PinManager.getLockoutState(context, PinManager.SOS_LOCKOUT)

    // --------------------------------------------------------------------------------
    //  Cripto / utilidades
    // --------------------------------------------------------------------------------

    internal fun buildSignedMessage(challengeBytes: ByteArray): ByteArray =
        DOMAIN.toByteArray(Charsets.US_ASCII) + challengeBytes

    internal fun verifyEd25519(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean {
        if (pub.size != PUBKEY_LEN || sig.size != SIG_LEN) return false
        return try {
            val params = Ed25519PublicKeyParameters(pub, 0)
            val signer = Ed25519Signer()
            signer.init(false, params)
            signer.update(msg, 0, msg.size)
            signer.verifySignature(sig)
        } catch (_: Exception) {
            false
        }
    }

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    internal fun crockford32(data: ByteArray): String {
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in data) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(CROCKFORD[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) {
            sb.append(CROCKFORD[(buffer shl (5 - bits)) and 0x1F])
        }
        return sb.toString()
    }
}
