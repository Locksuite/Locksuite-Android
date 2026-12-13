package com.ejemplo.locksuite.provisioning.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifrado autenticado AES-128-GCM para el intercambio `PeerInfo` durante el emparejamiento ADB.
 *
 * Deriva la clave de 16 bytes desde el secreto de sesión SPAKE2 (64 bytes) mediante HKDF-SHA256
 * (RFC 5869) con salt nulo/ceros (32 bytes) e info exacta `"adb pairing_auth aes-128-gcm key"`
 * (sin byte nulo final), usando JCA estándar sin depender de BouncyCastle.
 */
internal class AdbPairingCipher(sharedSecret: ByteArray) {

    private val aesKey = SecretKeySpec(deriveAes128Key(sharedSecret), "AES")
    private var encryptSeq: Long = 0L
    private var decryptSeq: Long = 0L

    fun encrypt(plaintext: ByteArray): ByteArray {
        val nonce = buildNonce(encryptSeq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(plaintext)
        encryptSeq++
        return ciphertext
    }

    fun decrypt(ciphertext: ByteArray): ByteArray {
        val nonce = buildNonce(decryptSeq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        val plaintext = cipher.doFinal(ciphertext)
        decryptSeq++
        return plaintext
    }

    companion object {
        private const val GCM_TAG_BITS = 128
        private const val AES_128_KEY_BYTES = 16
        private const val NONCE_BYTES = 12
        private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(StandardCharsets.UTF_8)

        internal fun deriveAes128Key(ikm: ByteArray): ByteArray {
            return hkdfSha256(
                salt = ByteArray(32),
                ikm = ikm,
                info = HKDF_INFO,
                length = AES_128_KEY_BYTES
            )
        }

        /** HKDF-SHA256 RFC 5869 (Extract + Expand). */
        internal fun hkdfSha256(
            salt: ByteArray,
            ikm: ByteArray,
            info: ByteArray,
            length: Int
        ): ByteArray {
            require(length > 0 && length <= 255 * 32) { "Invalid HKDF output length: $length" }
            val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt

            val extractMac = Mac.getInstance("HmacSHA256")
            extractMac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
            val prk = extractMac.doFinal(ikm)

            val expandMac = Mac.getInstance("HmacSHA256")
            expandMac.init(SecretKeySpec(prk, "HmacSHA256"))

            val out = ByteArray(length)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                expandMac.reset()
                if (t.isNotEmpty()) {
                    expandMac.update(t)
                }
                expandMac.update(info)
                expandMac.update(counter.toByte())
                t = expandMac.doFinal()
                val toCopy = minOf(t.size, length - offset)
                System.arraycopy(t, 0, out, offset, toCopy)
                offset += toCopy
                counter++
            }
            return out
        }

        internal fun buildNonce(sequence: Long): ByteArray {
            return ByteBuffer.allocate(NONCE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(sequence)
                .putInt(0)
                .array()
        }
    }
}
