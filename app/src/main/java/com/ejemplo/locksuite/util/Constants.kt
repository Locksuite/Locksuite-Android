package com.ejemplo.locksuite.util

object Constants {
    // AUDITORÍA DE SEGURIDAD (ver informe adjunto): acá vivía un hash+salt
    // "maestro" FIJO, idéntico en cada instalación de LockSuite, ofuscado con
    // un XOR de un solo byte. Cualquiera que decompilara la APK (jadx/apktool)
    // podía recuperarlo en segundos y quedaba con la llave de purga de
    // emergencia de TODOS los celulares kosher corriendo esta build, para
    // siempre. Se reemplazó por un código de recuperación aleatorio POR
    // DISPOSITIVO (mismo esquema hash+salt que ya usaba el PIN de admin) —
    // ver PinManager.getOrCreateRecoveryCode() / verifyMasterPassword().

    const val PREFS_NAME = "locksuite_secure_prefs"
    const val KEY_PIN_HASH = "pin_hash"
    const val KEY_PIN_SALT = "pin_salt"
    // Verificador local reforzado (PBKDF2-HMAC-SHA256 120k) separado del par SHA-256 sincronizado
    // para conservar compatibilidad exacta con admin-backend/functions/pin_security.js y la flota.
    const val KEY_PIN_LOCAL_HASH = "pin_local_hash"
    const val KEY_PIN_LOCAL_SALT = "pin_local_salt"
    // Credenciales (PIN + código de recuperación) cuya publicación en la nube CONFIRMÓ el
    // servidor. Si no coincide con lo que hay en el equipo, falta publicar. 1/11/2026, B.104:
    // ver mdm/PinCloudSyncPolicy y FirebaseDeviceSync.ensurePinPublished().
    const val KEY_PIN_CLOUD_ACKED = "pin_cloud_acked"
    const val KEY_RECOVERY_HASH = "recovery_hash"
    const val KEY_RECOVERY_SALT = "recovery_salt"
    const val KEY_RECOVERY_PLAINTEXT_CACHE = "recovery_plaintext_cache"
    const val LOCKOUT_COUNT_KEY = "lockout_count"
    const val LOCKOUT_TIME_KEY = "lockout_timestamp"
    // Marca monotónica (SystemClock.elapsedRealtime) del momento del bloqueo, además
    // del reloj de pared. Sin esto, el bloqueo de 5 minutos tras 5 PINs fallidos se
    // saltaba simplemente adelantando la hora del celular en Ajustes — ver
    // PinManager.getLockoutState().
    const val LOCKOUT_ELAPSED_KEY = "lockout_elapsed_realtime"
    const val MAX_ATTEMPTS = 5
    // Primer bloqueo: 5 minutos. Cada bloqueo seguido (sin un PIN correcto en el medio) dura el
    // doble que el anterior, con tope de una hora: 5, 10, 20, 40, 60. Es la misma escalera que
    // usa el servidor (admin-backend/functions/pin_security.js). Ver PinManager.lockoutDurationMs().
    const val LOCKOUT_DURATION_MS = 5 * 60 * 1000L // 5 minutos
    const val LOCKOUT_MAX_DURATION_MS = 60 * 60 * 1000L // 1 hora
    const val LOCKOUT_ROUNDS_KEY = "lockout_rounds"
    
    const val MDM_STATE_PREFS = "mdm_state"
    const val KIOSK_MODE_KEY = "kiosk_mode"
    
    fun getDefaultFrpAccounts(): List<String> {
        return listOf("117658682816902650896", "104618586569590320127")
    }

}
