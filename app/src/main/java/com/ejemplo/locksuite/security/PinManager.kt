package com.ejemplo.locksuite.security

import android.content.Context
import com.ejemplo.locksuite.mdm.PinCloudSyncPolicy
import com.ejemplo.locksuite.util.Constants
import com.ejemplo.locksuite.util.PrefsHelper
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object PinManager {

    private val cacheLock = Any()

    @Volatile private var cachedCredentials: PublishableCredentials? = null
    @Volatile private var credentialsLoaded = false
    @Volatile private var cachedCloudAcked: String? = null
    @Volatile private var cloudAckedLoaded = false

    // Esquema dual (B.169):
    //  - Par sincronizado (`KEY_PIN_HASH` / `KEY_PIN_SALT`): SHA-256(sal || UTF-8(pin)) en Base64
    //    estándar, byte a byte idéntico a `admin-backend/functions/pin_security.js` y compatible
    //    con la flota real.
    //  - Par local reforzado (`KEY_PIN_LOCAL_HASH` / `KEY_PIN_LOCAL_SALT`): PBKDF2-HMAC-SHA256
    //    120.000 iteraciones (con fallback PBKDF2-HMAC-SHA1 en API 24-25).
    internal const val PBKDF2_PREFIX = "pbkdf2:"
    internal const val PBKDF2_ITERATIONS = 120_000
    internal const val PBKDF2_SHA256 = "PBKDF2WithHmacSHA256"
    internal const val PBKDF2_SHA1 = "PBKDF2WithHmacSHA1"

    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** Base64 estándar sin saltos de línea (compatible API 24+ y tests JVM puros sin mock de android.util.Base64). */
    internal fun base64EncodeNoWrap(input: ByteArray): String {
        if (input.isEmpty()) return ""
        val out = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i++].toInt() and 0xFF
            val hasB1 = i < input.size
            val b1 = if (hasB1) input[i++].toInt() and 0xFF else 0
            val hasB2 = i < input.size
            val b2 = if (hasB2) input[i++].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(B64_ALPHABET[(triple ushr 18) and 0x3F])
            out.append(B64_ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (hasB1) B64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) B64_ALPHABET[triple and 0x3F] else '=')
        }
        return out.toString()
    }

    /** Decodifica Base64 estándar ignorando espacios/saltos de línea. Lanza IllegalArgumentException si es inválido. */
    internal fun base64Decode(input: String): ByteArray {
        val clean = buildString(input.length) {
            for (c in input) {
                if (c != '\n' && c != '\r' && c != ' ' && c != '\t') append(c)
            }
        }
        if (clean.isEmpty()) return ByteArray(0)
        if (clean.length % 4 != 0) throw IllegalArgumentException("Invalid Base64 length")
        val out = ByteArray((clean.length / 4) * 3 - (if (clean.endsWith("==")) 2 else if (clean.endsWith("=")) 1 else 0))
        var outIdx = 0
        var i = 0
        while (i < clean.length) {
            val c0 = decodeB64Char(clean[i])
            val c1 = decodeB64Char(clean[i + 1])
            val ch2 = clean[i + 2]
            val ch3 = clean[i + 3]
            val c2 = if (ch2 == '=') 0 else decodeB64Char(ch2)
            val c3 = if (ch3 == '=') 0 else decodeB64Char(ch3)
            if (c0 < 0 || c1 < 0 || c2 < 0 || c3 < 0) throw IllegalArgumentException("Invalid Base64 char")
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            if (ch2 != '=') out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            if (ch3 != '=') out[outIdx++] = (triple and 0xFF).toByte()
            i += 4
        }
        return out
    }

    private fun decodeB64Char(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> (c - 'a') + 26
        in '0'..'9' -> (c - '0') + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }

    private fun generateSalt(): ByteArray {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        return salt
    }

    internal fun pbkdf2(pin: String, salt: ByteArray, iterations: Int, algo: String, keyBits: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, keyBits)
        return try {
            SecretKeyFactory.getInstance(algo).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** Hash legacy SHA-256(sal || UTF-8(PIN)) en Base64 estándar. Exacto respecto a `pin_security.js`. */
    internal fun hashPinLegacy(pin: String, salt: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(pin.toByteArray(Charsets.UTF_8))
        return base64EncodeNoWrap(digest.digest())
    }

    /** Hash PBKDF2 autodescriptivo (`pbkdf2:<algo>:<iteraciones>:<base64>`). */
    internal fun hashPinPbkdf2(pin: String, salt: ByteArray): String {
        return try {
            val h = pbkdf2(pin, salt, PBKDF2_ITERATIONS, PBKDF2_SHA256, 256)
            PBKDF2_PREFIX + "sha256:" + PBKDF2_ITERATIONS + ":" + base64EncodeNoWrap(h)
        } catch (_: GeneralSecurityException) {
            val h = pbkdf2(pin, salt, PBKDF2_ITERATIONS, PBKDF2_SHA1, 160)
            PBKDF2_PREFIX + "sha1:" + PBKDF2_ITERATIONS + ":" + base64EncodeNoWrap(h)
        }
    }

    internal fun isPbkdf2Format(storedHash: String): Boolean = storedHash.startsWith(PBKDF2_PREFIX)

    /** Verifica [input] únicamente contra un hash en formato PBKDF2 válido (tiempo constante). */
    internal fun matchesPbkdf2(input: String, salt: ByteArray, storedHash: String): Boolean {
        if (!storedHash.startsWith(PBKDF2_PREFIX)) return false
        val parts = storedHash.removePrefix(PBKDF2_PREFIX).split(":")
        if (parts.size != 3) return false
        val algo = when (parts[0]) {
            "sha256" -> PBKDF2_SHA256
            "sha1" -> PBKDF2_SHA1
            else -> return false
        }
        val keyBits = if (parts[0] == "sha1") 160 else 256
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations < 1_000 || iterations > 2_000_000) return false
        val computed = try {
            base64EncodeNoWrap(pbkdf2(input, salt, iterations, algo, keyBits))
        } catch (_: GeneralSecurityException) {
            return false
        }
        return constantTimeEquals(computed, parts[2])
    }

    internal fun matchesStored(input: String, salt: ByteArray, storedHash: String): Boolean {
        return if (isPbkdf2Format(storedHash)) {
            matchesPbkdf2(input, salt, storedHash)
        } else {
            constantTimeEquals(hashPinLegacy(input, salt), storedHash)
        }
    }

    fun saveAdminPin(context: Context, pin: String) {
        val syncSalt = generateSalt()
        val syncHash = hashPinLegacy(pin, syncSalt)
        val syncSaltStr = base64EncodeNoWrap(syncSalt)

        val localSalt = generateSalt()
        val localHash = hashPinPbkdf2(pin, localSalt)
        val localSaltStr = base64EncodeNoWrap(localSalt)

        synchronized(cacheLock) {
            val prefs = PrefsHelper.getEncryptedPrefs(context)
            prefs.edit()
                .putString(Constants.KEY_PIN_HASH, syncHash)
                .putString(Constants.KEY_PIN_SALT, syncSaltStr)
                .putString(Constants.KEY_PIN_LOCAL_HASH, localHash)
                .putString(Constants.KEY_PIN_LOCAL_SALT, localSaltStr)
                .commit()
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean("pin_configured_mirror", true)
                .apply()
            credentialsLoaded = false
            cachedCredentials = null
        }

        // Generar (si todavía no existe) el código de recuperación de emergencia
        // por dispositivo antes de publicar las credenciales (B.104).
        try {
            getOrCreateRecoveryCode(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Sincronizar el par SHA-256 compatible con pin_security.js hacia Firebase.
        if (!com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncPinCredentials(context, syncHash, syncSaltStr)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * Pre-siembra un PIN administrativo ya hasheado (SHA-256 legacy desde ROM)
     * únicamente si todavía no existe ningún PIN guardado en `/data`.
     */
    fun seedPrehashedAdminPinIfAbsent(context: Context, hashB64: String, saltB64: String): Boolean {
        if (isPinConfigured(context)) return false
        val salt = try {
            base64Decode(saltB64)
        } catch (_: Exception) {
            return false
        }
        val hash = try {
            base64Decode(hashB64)
        } catch (_: Exception) {
            return false
        }
        if (salt.size < 8 || hash.size != 32) return false

        synchronized(cacheLock) {
            val prefs = PrefsHelper.getEncryptedPrefs(context)
            prefs.edit()
                .putString(Constants.KEY_PIN_HASH, hashB64)
                .putString(Constants.KEY_PIN_SALT, saltB64)
                .remove(Constants.KEY_PIN_LOCAL_HASH)
                .remove(Constants.KEY_PIN_LOCAL_SALT)
                .commit()
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean("pin_configured_mirror", true)
                .commit()
            credentialsLoaded = false
            cachedCredentials = null
        }

        try {
            getOrCreateRecoveryCode(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return true
    }

    enum class SeedPinResult { SEEDED, ALREADY_SET, INVALID }

    /** Valida un par SHA-256 legacy en Base64 (sal >= 8 bytes, hash == 32 bytes). */
    internal fun isValidPrehashedSha256(hashB64: String?, saltB64: String?): Boolean {
        val h = hashB64?.trim().orEmpty()
        val s = saltB64?.trim().orEmpty()
        if (h.isEmpty() || s.isEmpty() || isPbkdf2Format(h)) return false
        val salt = try { base64Decode(s) } catch (_: Exception) { return false }
        val hash = try { base64Decode(h) } catch (_: Exception) { return false }
        return salt.size >= 8 && hash.size == 32
    }

    /** Valida un par PBKDF2 (`pbkdf2:<sha256|sha1>:<iters>:<b64>`) + sal en Base64 (>= 8 bytes). */
    internal fun isValidPrehashedPbkdf2(storedHash: String?, saltB64: String?): Boolean {
        val h = storedHash?.trim().orEmpty()
        val s = saltB64?.trim().orEmpty()
        if (!h.startsWith(PBKDF2_PREFIX) || s.isEmpty()) return false
        val salt = try { base64Decode(s) } catch (_: Exception) { return false }
        if (salt.size < 8) return false
        val parts = h.removePrefix(PBKDF2_PREFIX).split(":")
        if (parts.size != 3) return false
        val expectedBytes = when (parts[0]) {
            "sha256" -> 32
            "sha1" -> 20
            else -> return false
        }
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations !in 10_000..2_000_000) return false
        val hashBytes = try { base64Decode(parts[2]) } catch (_: Exception) { return false }
        return hashBytes.size == expectedBytes
    }

    /**
     * Pre-siembra un bundle dual-hash de PIN (par sincronizado SHA-256 + par local PBKDF2)
     * únicamente si no hay ningún PIN configurado. Nunca escribe un string PBKDF2 en `KEY_PIN_HASH`.
     */
    fun seedPrehashedAdminPinBundleIfAbsent(
        context: Context,
        shaHashB64: String?,
        shaSaltB64: String?,
        localPbkdf2Hash: String?,
        localSaltB64: String?
    ): SeedPinResult {
        if (isPinConfigured(context)) return SeedPinResult.ALREADY_SET
        val hasSha = isValidPrehashedSha256(shaHashB64, shaSaltB64)
        val hasPbkdf2 = isValidPrehashedPbkdf2(localPbkdf2Hash, localSaltB64)
        if (!hasSha && !hasPbkdf2) return SeedPinResult.INVALID

        val cleanShaHash = shaHashB64?.trim()
        val cleanShaSalt = shaSaltB64?.trim()
        val cleanLocalHash = localPbkdf2Hash?.trim()
        val cleanLocalSalt = localSaltB64?.trim()

        synchronized(cacheLock) {
            if (isPinConfigured(context)) return SeedPinResult.ALREADY_SET
            val edit = PrefsHelper.getEncryptedPrefs(context).edit()
            if (hasSha && cleanShaHash != null && cleanShaSalt != null) {
                edit.putString(Constants.KEY_PIN_HASH, cleanShaHash)
                    .putString(Constants.KEY_PIN_SALT, cleanShaSalt)
            } else {
                edit.remove(Constants.KEY_PIN_HASH)
                    .remove(Constants.KEY_PIN_SALT)
            }
            if (hasPbkdf2 && cleanLocalHash != null && cleanLocalSalt != null) {
                edit.putString(Constants.KEY_PIN_LOCAL_HASH, cleanLocalHash)
                    .putString(Constants.KEY_PIN_LOCAL_SALT, cleanLocalSalt)
            } else {
                edit.remove(Constants.KEY_PIN_LOCAL_HASH)
                    .remove(Constants.KEY_PIN_LOCAL_SALT)
            }
            edit.commit()
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean("pin_configured_mirror", true)
                .commit()
            credentialsLoaded = false
            cachedCredentials = null
        }

        try {
            getOrCreateRecoveryCode(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        if (hasSha && cleanShaHash != null && cleanShaSalt != null &&
            !com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
        ) {
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncPinCredentials(context, cleanShaHash, cleanShaSalt)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return SeedPinResult.SEEDED
    }

    /** Verificador del PIN tal como se guarda y se publica (hash + sal en base64) y el código de recuperación. */
    data class PublishableCredentials(val pinHash: String, val pinSalt: String, val recoveryCode: String?) {
        /** Clave para comparar contra la última publicación que el servidor confirmó. */
        fun key(): String = PinCloudSyncPolicy.credentialKey(pinHash, pinSalt, recoveryCode)
    }

    /**
     * Aplica un cambio de PIN remoto de forma atómica respecto de la caché en memoria y limpia
     * cualquier verificador PBKDF2 local previo para impedir que el PIN viejo siga siendo aceptado.
     */
    fun applyRemotePinHash(
        context: Context,
        newHash: String,
        newSalt: String,
        cmdTs: Long,
        keyPinChangedAt: String
    ): PublishableCredentials? = synchronized(cacheLock) {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val prevChangedAt = prefs.getLong(keyPinChangedAt, 0L)
        val newChangedAt = maxOf(prevChangedAt, cmdTs)
        val edit = prefs.edit()
            .putString(Constants.KEY_PIN_HASH, newHash)
            .putString(Constants.KEY_PIN_SALT, newSalt)
            .remove(Constants.KEY_PIN_LOCAL_HASH)
            .remove(Constants.KEY_PIN_LOCAL_SALT)
        if (newChangedAt > 0L) {
            edit.putLong(keyPinChangedAt, newChangedAt)
        }
        edit.commit()
        PrefsHelper.getMdmPrefs(context)
            .edit()
            .putBoolean("pin_configured_mirror", true)
            .commit()
        credentialsLoaded = false
        cachedCredentials = null
        val creds = credentialsForSyncLocked(context)
        if (creds != null) {
            markPublishedToCloudLocked(context, creds.key())
        }
        creds
    }

    /**
     * Lo que hay que tener publicado en la nube para este equipo (siempre el par SHA-256),
     * o `null` si todavía no tiene PIN.
     */
    fun credentialsForSync(context: Context): PublishableCredentials? = synchronized(cacheLock) {
        credentialsForSyncLocked(context)
    }

    private fun credentialsForSyncLocked(context: Context): PublishableCredentials? {
        if (credentialsLoaded) return cachedCredentials
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val hash = prefs.getString(Constants.KEY_PIN_HASH, null)
        val salt = prefs.getString(Constants.KEY_PIN_SALT, null)
        val out = if (hash.isNullOrEmpty() || salt.isNullOrEmpty()) {
            null
        } else {
            val recovery = prefs.getString(Constants.KEY_RECOVERY_PLAINTEXT_CACHE, null)?.takeIf { it.isNotEmpty() }
            PublishableCredentials(hash, salt, recovery)
        }
        cachedCredentials = out
        credentialsLoaded = true
        return out
    }

    /** Clave de las credenciales cuya publicación confirmó el servidor la última vez; `null` si nunca. */
    fun cloudAckedKey(context: Context): String? = synchronized(cacheLock) {
        if (cloudAckedLoaded) return cachedCloudAcked
        val acked = PrefsHelper.getEncryptedPrefs(context).getString(Constants.KEY_PIN_CLOUD_ACKED, null)
        cachedCloudAcked = acked
        cloudAckedLoaded = true
        acked
    }

    /** Anota que el servidor confirmó haber recibido [credentialsKey]. Solo lo llama quien vio la confirmación. */
    fun markPublishedToCloud(context: Context, credentialsKey: String) = synchronized(cacheLock) {
        markPublishedToCloudLocked(context, credentialsKey)
    }

    private fun markPublishedToCloudLocked(context: Context, credentialsKey: String) {
        PrefsHelper.getEncryptedPrefs(context).edit()
            .putString(Constants.KEY_PIN_CLOUD_ACKED, credentialsKey)
            .commit()
        cachedCloudAcked = credentialsKey
        cloudAckedLoaded = true
    }

    fun isPinConfigured(context: Context): Boolean {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val encHasPin = prefs.contains(Constants.KEY_PIN_HASH) || prefs.contains(Constants.KEY_PIN_LOCAL_HASH)
        val mdmPrefs = PrefsHelper.getMdmPrefs(context)
        if (encHasPin) {
            if (!mdmPrefs.getBoolean("pin_configured_mirror", false)) {
                mdmPrefs.edit().putBoolean("pin_configured_mirror", true).commit()
            }
            return true
        }
        return mdmPrefs.getBoolean("pin_configured_mirror", false)
    }

    /**
     * Verifica el PIN contra el verificador PBKDF2 local si existe; de lo contrario verifica
     * contra el hash SHA-256 sincronizado (legacy/remoto) y, si coincide, migra transparentemente
     * el par local a PBKDF2 sin modificar el par SHA-256 de sincronización.
     */
    fun verifyPin(context: Context, inputPin: String): Boolean {
        val snapshot = synchronized(cacheLock) {
            val prefs = PrefsHelper.getEncryptedPrefs(context)
            val localHash = prefs.getString(Constants.KEY_PIN_LOCAL_HASH, null)
            val localSalt = prefs.getString(Constants.KEY_PIN_LOCAL_SALT, null)
            val syncHash = prefs.getString(Constants.KEY_PIN_HASH, null)
            val syncSalt = prefs.getString(Constants.KEY_PIN_SALT, null)
            arrayOf(localHash, localSalt, syncHash, syncSalt)
        }
        val localHash = snapshot[0]
        val localSaltStr = snapshot[1]
        if (!localHash.isNullOrEmpty() && !localSaltStr.isNullOrEmpty()) {
            val localSalt = try { base64Decode(localSaltStr) } catch (_: Exception) { return false }
            val ok = matchesPbkdf2(inputPin, localSalt, localHash)
            if (ok && (snapshot[2].isNullOrEmpty() || snapshot[3].isNullOrEmpty())) {
                try {
                    val newSyncSalt = generateSalt()
                    val newSyncHash = hashPinLegacy(inputPin, newSyncSalt)
                    val newSyncSaltStr = base64EncodeNoWrap(newSyncSalt)
                    var wrote = false
                    synchronized(cacheLock) {
                        val prefs = PrefsHelper.getEncryptedPrefs(context)
                        if (prefs.getString(Constants.KEY_PIN_LOCAL_HASH, null) == localHash &&
                            (prefs.getString(Constants.KEY_PIN_HASH, null).isNullOrEmpty() ||
                                prefs.getString(Constants.KEY_PIN_SALT, null).isNullOrEmpty())
                        ) {
                            prefs.edit()
                                .putString(Constants.KEY_PIN_HASH, newSyncHash)
                                .putString(Constants.KEY_PIN_SALT, newSyncSaltStr)
                                .commit()
                            credentialsLoaded = false
                            cachedCredentials = null
                            wrote = true
                        }
                    }
                    if (wrote && !com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                        try {
                            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncPinCredentials(context, newSyncHash, newSyncSaltStr)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            return ok
        }

        val syncHash = snapshot[2] ?: return false
        val syncSaltStr = snapshot[3] ?: return false
        val syncSalt = try { base64Decode(syncSaltStr) } catch (_: Exception) { return false }
        val ok = constantTimeEquals(hashPinLegacy(inputPin, syncSalt), syncHash)
        if (ok) {
            // Upgrade transparente del verificador local a PBKDF2 (preservando KEY_PIN_HASH/SALT).
            try {
                val newLocalSalt = generateSalt()
                val newLocalHash = hashPinPbkdf2(inputPin, newLocalSalt)
                val newLocalSaltStr = base64EncodeNoWrap(newLocalSalt)
                synchronized(cacheLock) {
                    val prefs = PrefsHelper.getEncryptedPrefs(context)
                    // Solo escribir si el hash sincronizado no cambió concurrentemente (p.ej. CHANGE_PIN remoto).
                    if (prefs.getString(Constants.KEY_PIN_HASH, null) == syncHash &&
                        prefs.getString(Constants.KEY_PIN_SALT, null) == syncSaltStr
                    ) {
                        prefs.edit()
                            .putString(Constants.KEY_PIN_LOCAL_HASH, newLocalHash)
                            .putString(Constants.KEY_PIN_LOCAL_SALT, newLocalSaltStr)
                            .commit()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return ok
    }

    internal fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var result = 0
        for (i in a.indices) {
            result = result or (a[i].code xor b[i].code)
        }
        return result == 0
    }

    /**
     * Genera (una sola vez por dispositivo) un código de recuperación de 10 dígitos al azar
     * para la purga de emergencia, lo guarda con PBKDF2 en EncryptedSharedPreferences y
     * sincroniza el texto plano a Firebase (deviceSecrets/{id}/recoveryCode).
     */
    fun getOrCreateRecoveryCode(context: Context): String {
        val code = synchronized(cacheLock) {
            val prefs = PrefsHelper.getEncryptedPrefs(context)
            prefs.getString(Constants.KEY_RECOVERY_PLAINTEXT_CACHE, null)?.let { return it }

            val rng = SecureRandom()
            val generated = (1..10).map { rng.nextInt(10) }.joinToString("")
            val salt = generateSalt()
            val hash = hashPinPbkdf2(generated, salt)
            val saltStr = base64EncodeNoWrap(salt)

            prefs.edit()
                .putString(Constants.KEY_RECOVERY_HASH, hash)
                .putString(Constants.KEY_RECOVERY_SALT, saltStr)
                .putString(Constants.KEY_RECOVERY_PLAINTEXT_CACHE, generated)
                .commit()
            credentialsLoaded = false
            cachedCredentials = null
            generated
        }

        if (!com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncRecoveryCode(context, code)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return code
    }

    /** Verifica la credencial de recuperación local (PBKDF2 o legacy SHA-256 con migración automática). */
    fun verifyMasterPassword(context: Context, input: String): Boolean {
        val snapshot = synchronized(cacheLock) {
            val prefs = PrefsHelper.getEncryptedPrefs(context)
            prefs.getString(Constants.KEY_RECOVERY_HASH, null) to
                prefs.getString(Constants.KEY_RECOVERY_SALT, null)
        }
        val storedHash = snapshot.first ?: return false
        val saltStr = snapshot.second ?: return false
        val salt = try { base64Decode(saltStr) } catch (_: Exception) { return false }

        val ok = matchesStored(input, salt, storedHash)
        if (ok && !isPbkdf2Format(storedHash)) {
            try {
                val newSalt = generateSalt()
                val newHash = hashPinPbkdf2(input, newSalt)
                val newSaltStr = base64EncodeNoWrap(newSalt)
                synchronized(cacheLock) {
                    val prefs = PrefsHelper.getEncryptedPrefs(context)
                    if (prefs.getString(Constants.KEY_RECOVERY_HASH, null) == storedHash) {
                        prefs.edit()
                            .putString(Constants.KEY_RECOVERY_HASH, newHash)
                            .putString(Constants.KEY_RECOVERY_SALT, newSaltStr)
                            .commit()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return ok
    }

    /**
     * Claves de preferencias para un contador de bloqueo anti-fuerza-bruta.
     * El PIN usa las claves históricas; el SOS usa el namespace `lockout_sos_*`.
     */
    data class LockoutKeys(
        val count: String,
        val time: String,
        val elapsed: String,
        val boot: String,
        /** Bloqueos seguidos sin un acierto en el medio. Ver [lockoutDurationMs]. */
        val rounds: String
    )

    val PIN_LOCKOUT = LockoutKeys(
        count = Constants.LOCKOUT_COUNT_KEY,
        time = Constants.LOCKOUT_TIME_KEY,
        elapsed = Constants.LOCKOUT_ELAPSED_KEY,
        boot = "lockout_boot_count",
        rounds = Constants.LOCKOUT_ROUNDS_KEY
    )

    val SOS_LOCKOUT = LockoutKeys(
        count = "lockout_sos_count",
        time = "lockout_sos_timestamp",
        elapsed = "lockout_sos_elapsed_realtime",
        boot = "lockout_sos_boot_count",
        rounds = "lockout_sos_rounds"
    )

    /**
     * Cuánto dura el bloqueo número [rounds] (1 = el primero): 5, 10, 20, 40 y 60 minutos.
     *
     * 30/12/2026 (B.173). Antes el bloqueo duraba siempre 5 minutos y al vencer la cuenta volvía
     * a cero: 5 intentos cada 5 minutos son 1.440 por día, y con un teclado USB o Bluetooth que
     * escriba solo, un PIN de 4 dígitos (10.000 combinaciones) caía en menos de una semana. Con la
     * escalera son 120 por día en régimen. La cuenta de rondas la borra SOLO un acierto (o un
     * cambio de PIN desde el panel): no vence por tiempo, para que adelantar el reloj no la borre.
     * A quien se equivoca al tipear no le cambia nada: el primer bloqueo sigue siendo de 5 minutos.
     */
    internal fun lockoutDurationMs(rounds: Int): Long {
        val doublings = (rounds - 1).coerceIn(0, 10)
        return minOf(Constants.LOCKOUT_DURATION_MS shl doublings, Constants.LOCKOUT_MAX_DURATION_MS)
    }

    /** Resultado de un intento. Ver [tryPin] y [tryMasterPassword]. */
    sealed class AttemptResult {
        object Success : AttemptResult()
        data class Wrong(val remainingAttempts: Int) : AttemptResult()
        data class Locked(val remainingMs: Long) : AttemptResult()
    }

    private val attemptLock = Any()

    /** Un intento de PIN de administrador, con el bloqueo por intentos incluido. Llamar fuera del hilo principal. */
    fun tryPin(context: Context, inputPin: String): AttemptResult =
        attempt(context, PIN_LOCKOUT) { verifyPin(context, inputPin) }

    /** Lo mismo para el código de recuperación (comparte el contador con el PIN). */
    fun tryMasterPassword(context: Context, input: String): AttemptResult =
        attempt(context, PIN_LOCKOUT) { verifyMasterPassword(context, input) }

    /**
     * El ÚNICO camino para probar una credencial desde una pantalla. 30/12/2026 (B.173).
     *
     * Antes cada pantalla (ingreso, emergencia y re-autenticación) hacía por su cuenta «verificar,
     * y si falla anotar», mirando si había bloqueo en una variable de la propia pantalla que se
     * refresca cada 3 s: con dos pantallas abiertas se podía seguir probando sin que rigiera el
     * bloqueo. Acá se mira el bloqueo guardado, se RESERVA el intento antes de calcular (si el
     * proceso muere a mitad de camino, el intento ya quedó contado) y un acierto borra todo. Todo
     * bajo el mismo candado: dos intentos a la vez se hacen uno detrás del otro.
     */
    private fun attempt(context: Context, keys: LockoutKeys, verify: () -> Boolean): AttemptResult =
        synchronized(attemptLock) {
            (getLockoutState(context, keys) as? LockoutState.Locked)?.let {
                return AttemptResult.Locked(it.remainingMs)
            }
            val status = recordFailedAttempt(context, keys)
            if (verify()) {
                resetAttempts(context, keys)
                return AttemptResult.Success
            }
            when (status) {
                is LockoutStatus.Warning -> AttemptResult.Wrong(status.remainingAttempts)
                LockoutStatus.LockedOut -> AttemptResult.Locked(
                    (getLockoutState(context, keys) as? LockoutState.Locked)?.remainingMs ?: 0L
                )
            }
        }

    private fun readBootCount(context: Context): Int {
        return try {
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                -1
            )
        } catch (_: Exception) {
            -1
        }
    }

    fun recordFailedAttempt(context: Context, keys: LockoutKeys = PIN_LOCKOUT): LockoutStatus {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val count = prefs.getInt(keys.count, 0) + 1
        val editor = prefs.edit().putInt(keys.count, count)
        return if (count >= Constants.MAX_ATTEMPTS) {
            editor
                .putInt(keys.rounds, prefs.getInt(keys.rounds, 0) + 1)
                .putLong(keys.time, System.currentTimeMillis())
                .putLong(keys.elapsed, android.os.SystemClock.elapsedRealtime())
                .putInt(keys.boot, readBootCount(context))
                .commit()
            LockoutStatus.LockedOut
        } else {
            editor.commit()
            LockoutStatus.Warning(Constants.MAX_ATTEMPTS - count)
        }
    }

    internal fun computeLockoutRemainingMs(
        wallNow: Long,
        lockWall: Long,
        monoNow: Long,
        lockMono: Long,
        sameBoot: Boolean,
        duration: Long
    ): Long {
        val monoRemaining = if (sameBoot) {
            ((lockMono + duration) - monoNow).coerceAtMost(duration)
        } else {
            duration
        }
        if (lockWall <= 0L || wallNow < lockWall) {
            return monoRemaining
        }
        val wallRemaining = ((lockWall + duration) - wallNow).coerceAtMost(duration)
        return maxOf(wallRemaining, monoRemaining)
    }

    fun getLockoutState(context: Context, keys: LockoutKeys = PIN_LOCKOUT): LockoutState {
        val prefs = PrefsHelper.getEncryptedPrefs(context)
        val count = prefs.getInt(keys.count, 0)
        if (count < Constants.MAX_ATTEMPTS) return LockoutState.Open

        val duration = lockoutDurationMs(prefs.getInt(keys.rounds, 1))

        val wallNow = System.currentTimeMillis()
        val lockWall = prefs.getLong(keys.time, 0L)

        val lockMono = prefs.getLong(keys.elapsed, -1L)
        val lockBoot = prefs.getInt(keys.boot, -1)
        val currentBoot = readBootCount(context)
        val monoNow = android.os.SystemClock.elapsedRealtime()
        val sameBoot = (lockBoot == -1 || currentBoot == -1 || lockBoot == currentBoot) &&
            lockMono >= 0L && monoNow >= lockMono

        if (!sameBoot || (lockWall > 0L && wallNow < lockWall)) {
            val edit = prefs.edit()
            if (!sameBoot) {
                edit.putLong(keys.elapsed, monoNow)
                    .putInt(keys.boot, currentBoot)
            }
            if (lockWall <= 0L || wallNow < lockWall) {
                val elapsedOnBoot = if (sameBoot) (monoNow - lockMono).coerceAtLeast(0L) else 0L
                edit.putLong(keys.time, wallNow - elapsedOnBoot)
            }
            edit.commit()
        }

        val remaining = computeLockoutRemainingMs(
            wallNow = wallNow,
            lockWall = lockWall,
            monoNow = monoNow,
            lockMono = lockMono,
            sameBoot = sameBoot,
            duration = duration
        )
        return if (remaining > 0) {
            LockoutState.Locked(remaining)
        } else {
            // Venció: hay intentos de nuevo, pero la cuenta de rondas NO se borra (el próximo
            // bloqueo dura el doble). Eso solo lo hace un acierto, en resetAttempts().
            clearLock(context, keys).commit()
            LockoutState.Open
        }
    }

    private fun clearLock(context: Context, keys: LockoutKeys): android.content.SharedPreferences.Editor =
        PrefsHelper.getEncryptedPrefs(context).edit()
            .remove(keys.count)
            .remove(keys.time)
            .remove(keys.elapsed)
            .remove(keys.boot)

    /** Borra los intentos fallidos y la escalera de bloqueos. Solo después de un acierto (o de un PIN nuevo). */
    fun resetAttempts(context: Context, keys: LockoutKeys = PIN_LOCKOUT) {
        clearLock(context, keys).remove(keys.rounds).commit()
    }

    /**
     * Detecta PINs triviales (todos los dígitos iguales, o secuencias ascendentes/descendentes).
     */
    fun isTrivialPin(pin: String): Boolean {
        if (pin.isEmpty()) return true
        if (pin.all { it == pin[0] }) return true

        var ascending = true
        for (i in 0 until pin.length - 1) {
            if (pin[i + 1].code - pin[i].code != 1) {
                ascending = false
                break
            }
        }
        if (ascending) return true

        var descending = true
        for (i in 0 until pin.length - 1) {
            if (pin[i].code - pin[i + 1].code != 1) {
                descending = false
                break
            }
        }
        if (descending) return true

        return false
    }
}

sealed class LockoutStatus {
    object LockedOut : LockoutStatus()
    data class Warning(val remainingAttempts: Int) : LockoutStatus()
}

sealed class LockoutState {
    object Open : LockoutState()
    data class Locked(val remainingMs: Long) : LockoutState()
}
