package com.ejemplo.locksuite.service

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.ejemplo.locksuite.mdm.PolicyManager
import com.google.firebase.database.FirebaseDatabase
import javax.crypto.Mac
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.crypto.spec.SecretKeySpec
import android.util.Base64
import java.security.MessageDigest

/**
 * Ejecuta UN comando del panel, venga por FCM o por el buzón de la base de datos.
 *
 * 22/9/2026 — POR QUÉ ESTO SALIÓ DE `LockSuiteFirebaseService`.
 *
 * Hasta hoy la única vía de entrada de un comando era `onMessageReceived()` de FCM. Si
 * el mensaje se perdía (equipo apagado más de un día → rechazo por ventana; FCM que
 * reordena → rechazo por el piso monotónico; más de 100 mensajes pendientes → FCM los
 * descarta; token viejo; Play Services restringido en un equipo kosher), el comando se
 * perdía para siempre y el panel quedaba mostrando un estado que el equipo no tenía.
 *
 * Ahora la Cloud Function además deja cada comando FIRMADO en
 * `devices/<id>/pendingCommands/<commandId>` y el equipo los drena solo (ver
 * `util/CommandMailbox.kt`). Las dos vías pasan por ACÁ, con la MISMA verificación de
 * firma y el MISMO registro de ids ya procesados, así que un comando nunca se aplica
 * dos veces aunque llegue por las dos.
 *
 * El cuerpo es el de `onMessageReceived()` tal cual estaba, con tres diferencias:
 * `source` (la ventana temporal solo rige para FCM), la sincronización coalescida al
 * final, y el borrado de la copia del buzón cuando el comando llegó por FCM.
 */
class CommandProcessor(private val context: Context) {

    enum class Source { FCM, MAILBOX }

    private val applicationContext: Context get() = context.applicationContext
    private val packageManager: PackageManager get() = context.packageManager
    private fun getSystemService(name: String): Any? = context.getSystemService(name)

    companion object {
        /** Timestamp más alto ya aceptado. Piso monotónico anti-repetición. */
        private const val KEY_LAST_CMD_TIMESTAMP = "last_command_timestamp"

        /** Timestamp (ms) de la última rotación de PIN remoto (`CHANGE_PIN`). */
        internal const val KEY_PIN_CHANGED_AT = "pin_changed_at_ms"

        /** Desorden tolerado en la entrega de FCM antes de considerar el mensaje repetido. */
        private const val REORDER_SLACK_MS = 10 * 60 * 1000L

        /**
         * Ventana absoluta contra el reloj del equipo. Amplia a propósito: acá NO vive la
         * protección anti-repetición (esa la dan commandId + el piso monotónico), así que
         * apretarla solo sirve para dejar inadministrable un equipo con la hora mal.
         */
        private const val ABSOLUTE_WINDOW_MS = 24 * 60 * 60 * 1000L

        /**
         * 1/1/2024 en epoch. Por debajo de esto el reloj del equipo no arrancó nunca
         * (no hubo hora de red ni RTC válido) y no sirve para comparar contra nada.
         */
        private const val CREDIBLE_CLOCK_FLOOR_MS = 1_704_067_200_000L

        /** Tope del registro de commandId ya procesados (ver recordCommand). */
        private const val MAX_PROCESSED_IDS = 600

        /**
         * Comandos que se están procesando AHORA en este proceso (26/10/2026, B.95).
         *
         * Con el buzón escuchado en vivo, un mismo comando puede entrar por dos vías casi a
         * la vez (FCM y el buzón, o dos drenados). `isReplay()` no alcanza para eso: el id
         * se registra recién DESPUÉS de verificar la firma, así que dos hilos que lleguen
         * juntos pasan los dos el chequeo y el comando se aplica dos veces — inofensivo en
         * un BLOCK_X, no en LOCK_DEVICE o UPDATE_APP. El segundo, ahora, se va en silencio.
         */
        private val IN_FLIGHT: MutableSet<String> =
            java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

        /** Lock para serializar lectura/escritura del registro anti-replay de comandos. */
        private val replayLock = Any()

        /** ¿Ya se aplicó este comando? Lo usa el buzón para no repetir lo que llegó por FCM. */
        fun alreadyProcessed(context: Context, commandId: String): Boolean = synchronized(replayLock) {
            val prefs = com.ejemplo.locksuite.util.PrefsHelper.getEncryptedPrefs(context)
            val processed = prefs.getStringSet("processed_command_ids", emptySet()) ?: emptySet()
            processed.any { it.substringBeforeLast(':', "") == commandId }
        }

        /**
         * Validación temporal pura (unit-testable) compartida por FCM y MAILBOX:
         *  - Rechaza comandos firmados antes del último CHANGE_PIN (con tolerancia REORDER_SLACK_MS).
         *  - Exige vigencia `expiresAt` si viene firmada (en MAILBOX cuando el reloj es creíble).
         *  - Aplica piso monotónico y ventana absoluta de 24h en comandos FCM.
         */
        internal fun checkCommandTemporalValidity(
            source: Source,
            timeMs: Long,
            expiresAtMs: Long?,
            expiresAtMalformed: Boolean,
            nowMs: Long,
            lastAcceptedMs: Long,
            pinChangedAtMs: Long
        ): String? {
            if (timeMs <= 0L) return "INVALID_TIMESTAMP"
            if (pinChangedAtMs > 0L && timeMs < pinChangedAtMs - REORDER_SLACK_MS) {
                return "STALE_PRE_PIN_CHANGE"
            }
            if (expiresAtMalformed) return "INVALID_EXPIRES_AT"
            val clockIsCredible = nowMs > CREDIBLE_CLOCK_FLOOR_MS
            if (expiresAtMs != null) {
                if (expiresAtMs <= 0L) return "INVALID_EXPIRES_AT"
                if (clockIsCredible && nowMs > expiresAtMs) {
                    return "COMMAND_EXPIRED"
                }
            }
            if (source == Source.FCM) {
                if (lastAcceptedMs > 0L && timeMs < lastAcceptedMs - REORDER_SLACK_MS) {
                    return "TIMESTAMP_OUT_OF_WINDOW"
                }
                if (clockIsCredible && Math.abs(nowMs - timeMs) > ABSOLUTE_WINDOW_MS) {
                    return "TIMESTAMP_OUT_OF_WINDOW"
                }
            }
            return null
        }

        /**
         * Aplica [action] a TODAS las apps y devuelve las que fallaron.
         *
         * 30/12/2026 (B.173): antes era `packagesList.all { … }`, que CORTA en la primera falla. Al bloquear
         * diez apps juntas desde el panel, si la segunda ya no estaba instalada las otras ocho quedaban sin
         * bloquear, y el panel solo decía "falló".
         */
        internal inline fun failedPackages(
            packages: List<String>,
            onError: (String, Exception) -> Unit = { pkg, e ->
                android.util.Log.w("LockSuiteFCM", "No se pudo aplicar el comando a $pkg", e)
            },
            action: (String) -> Boolean
        ): List<String> =
            packages.filterNot { pkg ->
                try {
                    action(pkg)
                } catch (e: Exception) {
                    onError(pkg, e)
                    false
                }
            }

        internal fun failedPackagesReason(failed: List<String>, total: Int): String? = when {
            failed.isEmpty() -> null
            total == 1 -> "No se pudo aplicar a ${failed.first()} (no está instalada o el sistema la protege)."
            else -> "Aplicado a ${total - failed.size} de $total apps. No se pudo: ${failed.joinToString(", ")}"
        }
    }

    fun process(data: Map<String, String>, source: Source) {
        val cid = data["commandId"]
        if (cid.isNullOrBlank()) {
            processInternal(data, source)
            return
        }
        if (!IN_FLIGHT.add(cid)) {
            android.util.Log.i("LockSuiteFCM", "Comando $cid ya se está procesando por la otra vía; se ignora el duplicado (${source.name}).")
            return
        }
        try {
            processInternal(data, source)
        } finally {
            IN_FLIGHT.remove(cid)
        }
    }

    private fun processInternal(data: Map<String, String>, source: Source) {
        val command = data["command"] ?: return
        var commandId = data["commandId"]
        // El id original: `commandId` se pone en null cuando el ack lo escribe una
        // corrutina aparte (APPLY_PROFILE, SYNC_*, UPDATE_LOCKSUITE), pero el buzón
        // igual tiene que poder borrar su entrada. Ver CommandMailbox.
        val originalCommandId = commandId
        
        val policyManager = PolicyManager(context)

        // Latido oportunista. Si llegó un mensaje FCM, el equipo está despierto y con red
        // AHORA MISMO: es el mejor momento posible para refrescar `lastSeen`, y no cuesta
        // nada porque la conexión ya está abierta. Va ANTES de validar la firma a
        // propósito: un equipo cuya credencial de comandos se desincronizó (ver
        // FirebaseDeviceSync.pushCommandSecret) tiene que seguir apareciendo en línea en
        // el panel, si no el diagnóstico apunta al lugar equivocado ("está desconectado")
        // cuando en realidad recibe todo y lo descarta.
        if (source == Source.FCM) {
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncLastSeenOnly(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Todo comando exige firma HMAC por dispositivo + timestamp + commandId, venga del
        // panel web (vía Cloud Functions) o de cualquier otro origen — no existe una vía "de
        // confianza implícita" sin firmar; las condiciones de abajo lo exigen siempre.
        val signature = data["signature"]
        val timestamp = data["timestamp"]

        // ⚠️ 2/9/2026 — POR QUÉ ESTO YA NO ES UN `if` GIGANTE QUE TERMINA EN `return` MUDO.
        //
        // Antes, cualquiera de estas cuatro causas descartaba el comando SIN dejar rastro
        // en ningún lado: ni ack, ni campo en Firebase, solo un Log.w que hay que estar
        // mirando por USB para ver. El panel, mientras tanto, escribía "status: sent" y
        // daba el comando por bueno. Ese es exactamente el síntoma "mando cosas desde la
        // web y en el celular no pasa nada" — y es indistinguible, desde el panel, de un
        // equipo apagado. Ahora cada rechazo escribe un ack con su motivo.
        val rejection: String? = when {
            commandId.isNullOrBlank() -> "MISSING_COMMAND_ID"
            signature.isNullOrBlank() -> "MISSING_SIGNATURE"
            timestamp.isNullOrBlank() -> "MISSING_TIMESTAMP"
            timestamp.toLongOrNull() == null -> "INVALID_TIMESTAMP"
            // Primero se verifica la firma HMAC en tiempo constante antes de tocar
            // preferencias o disparar lecturas de red (B.40 p.3).
            !verifyFcmSignature(data, timestamp, signature) -> "BAD_SIGNATURE"
            else -> temporalRejection(data, timestamp, source) ?: if (isReplay(commandId)) "REPLAY" else null
        }
        if (rejection != null) {
            android.util.Log.w("LockSuiteFCM", "Comando FCM rechazado ($rejection): $command")
            // 6/11/2026 (B.110): rastro para el panel. REPLAY es el mismo comando llegando por la
            // otra vía (normal): no se anota. Una firma mala es la señal de secreto desincronizado.
            if (rejection == "BAD_SIGNATURE") {
                com.ejemplo.locksuite.diag.DiagLog.e("cmd", "Comando rechazado (BAD_SIGNATURE): $command, vía ${source.name}")
            } else if (rejection != "REPLAY") {
                com.ejemplo.locksuite.diag.DiagLog.w("cmd", "Comando rechazado ($rejection): $command, vía ${source.name}")
            }
            // Un commandId ausente o en blanco no da dónde escribir el ack.
            //
            // 26/10/2026 (B.95): REPLAY tampoco escribe. Es el MISMO comando que ya se
            // procesó y que llegó otra vez por la otra vía (primero por el buzón y
            // después, tarde, por FCM): su ack verdadero —applied o failed— ya está
            // escrito, y un "rejected: REPLAY" encima lo PISABA, así que el panel
            // mostraba "rechazado" para algo que el celular había aplicado bien.
            if (!commandId.isNullOrBlank() && rejection != "REPLAY") {
                writeRejectionAck(commandId, command, rejection)
            }
            // BAD_SIGNATURE es la firma de que el secreto de comandos se desincronizó.
            // Marcarlo para que el panel lo muestre y ofrezca re-vincular, en vez de
            // dejar al administrador adivinando por qué el equipo no obedece.
            // Un comando legítimo que llegó tarde por FCM (equipo apagado más de un día,
            // FCM que reordena) también está en el buzón: se lo drena ya, sin esperar al
            // Worker de 15 min.
            if (rejection == "TIMESTAMP_OUT_OF_WINDOW" && source == Source.FCM) {
                com.ejemplo.locksuite.util.CommandMailbox.drainAsync(context, "FCM fuera de ventana")
            }
            if (rejection == "BAD_SIGNATURE") {
                try {
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.pushCommandSecret(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            return
        }
        recordCommand(commandId!!, timestamp!!.toLong())

        val packagesStr = data["packages"]
        val packagesList = packagesStr?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

        val requiresPackages = setOf(
            "HIDE_APP", "UNHIDE_APP", "SUSPEND_APP", "UNSUSPEND_APP", 
            "BLOCK_WEBVIEW", "UNBLOCK_WEBVIEW",
            "SET_APP_WEBVIEW_MODE",
            "BLOCK_APP_INTERNET", "UNBLOCK_APP_INTERNET",
            "INSTALL_APP",
            // Las reglas DNS mandan el DOMINIO por este mismo parámetro. Van acá para
            // que un comando sin dominio se rechace con un motivo en vez de aplicarse
            // sobre una lista vacía y contestar "listo" sin haber hecho nada.
            "SET_DOMAIN_RULE_BLOCK", "SET_DOMAIN_RULE_ALLOW",
            "SET_DOMAIN_RULE_FORCE_BLOCK", "SET_DOMAIN_RULE_FORCE_ALLOW", "REMOVE_DOMAIN_RULE"
        )
        if (requiresPackages.contains(command) && packagesList.isEmpty()) {
            android.util.Log.w("LockSuiteFCM", "Comando $command requiere una lista de paquetes, pero se recibió vacía.")
            sendCommandAck(commandId, command, false, "PACKAGES_LIST_EMPTY")
            return
        }

        var commandErrorReason: String? = null
        var success = true

        // ── LockSuite suspendido: no se aplican políticas ──
        // Mientras dura la suspensión el equipo tiene que estar realmente libre.
        // Si se dejaran pasar los comandos de política, un switch tocado en el
        // panel volvería a bloquear algo en el acto y la suspensión dejaría de
        // significar lo que dice. Se rechaza con un mensaje claro en vez de
        // ejecutar a medias. Las únicas excepciones son las que hacen falta
        // justamente para salir de este estado o para no perder el control
        // remoto del equipo.
        val allowedWhileSuspended = setOf(
            "RESUME_LOCKSUITE", "SUSPEND_LOCKSUITE", "UPDATE_LOCKSUITE", "UPDATE_LOCKSUITE_BETA",
            "VERIFY_PIN", "CHANGE_PIN", "CANCEL_UPDATE_APP",
            // Borrar LockSuite tiene que poder pedirse esté o no suspendido: un equipo
            // ya suspendido ("sin restricciones") igual hay que poder sacárselo de encima.
            "UNINSTALL_LOCKSUITE",
            // 6/11/2026 (B.110): el diagnóstico es de solo lectura y no cambia ninguna política;
            // un usuario con LockSuite suspendido también puede reportar un problema.
            "COLLECT_DIAGNOSTICS", "SET_DIAGNOSTICS_UPLOAD"
        )
        if (command !in allowedWhileSuspended && policyManager.isLockSuiteSuspended()) {
            commandErrorReason = "LockSuite está suspendido en este equipo. Desactivá la suspensión antes de cambiar políticas."
            com.ejemplo.locksuite.diag.DiagLog.w("cmd", "Comando ignorado porque LockSuite está suspendido: $command")
            sendCommandAck(commandId, command, false, commandErrorReason)
            return
        }

        try {
            success = when (command) {
                "LOCK_DEVICE" -> {
                    val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    try {
                        dpm.lockNow()
                        true
                    } catch (e: Exception) {
                        e.printStackTrace()
                        commandErrorReason = e.message ?: e.toString()
                        false
                    }
                }
                "BLOCK_INSTALL_APPS" -> policyManager.setInstallAppsBlocked(true)
                "UNBLOCK_INSTALL_APPS" -> policyManager.setInstallAppsBlocked(false)
                "BLOCK_UNINSTALL_APPS" -> policyManager.setUninstallAppsBlocked(true)
                "UNBLOCK_UNINSTALL_APPS" -> policyManager.setUninstallAppsBlocked(false)
                "BLOCK_FACTORY_RESET" -> policyManager.setFactoryResetBlocked(true)
                "UNBLOCK_FACTORY_RESET" -> policyManager.setFactoryResetBlocked(false)
                "ENABLE_FRP" -> policyManager.setFrpPolicy(policyManager.getFrpAccounts(), policyManager.useDefaultFrp(), true)
                "DISABLE_FRP" -> policyManager.setFrpPolicy(policyManager.getFrpAccounts(), policyManager.useDefaultFrp(), false)
                "BLOCK_ADB" -> policyManager.setDebuggingFeaturesBlocked(true)
                "UNBLOCK_ADB" -> policyManager.setDebuggingFeaturesBlocked(false)
                "BLOCK_USER_SWITCH" -> policyManager.setUserSwitchBlocked(true)
                "UNBLOCK_USER_SWITCH" -> policyManager.setUserSwitchBlocked(false)
                "BLOCK_MODIFY_ACCOUNTS" -> policyManager.setModifyAccountsBlocked(true)
                "UNBLOCK_MODIFY_ACCOUNTS" -> policyManager.setModifyAccountsBlocked(false)
                "BLOCK_SAFE_BOOT" -> policyManager.setSafeBootBlocked(true)
                "UNBLOCK_SAFE_BOOT" -> policyManager.setSafeBootBlocked(false)
                "BLOCK_UNKNOWN_SOURCES" -> policyManager.setUnknownSourcesBlocked(true)
                "UNBLOCK_UNKNOWN_SOURCES" -> policyManager.setUnknownSourcesBlocked(false)
                "BLOCK_VOLUME" -> policyManager.setAdjustVolumeBlocked(true)
                "UNBLOCK_VOLUME" -> policyManager.setAdjustVolumeBlocked(false)
                "BLOCK_APPS_CONTROL" -> policyManager.setAppsControlBlocked(true)
                "UNBLOCK_APPS_CONTROL" -> policyManager.setAppsControlBlocked(false)
                "BLOCK_BLUETOOTH_SHARING" -> policyManager.setBluetoothSharingBlocked(true)
                "UNBLOCK_BLUETOOTH_SHARING" -> policyManager.setBluetoothSharingBlocked(false)
                "BLOCK_EXTERNAL_MEDIA" -> policyManager.setExternalMediaBlocked(true)
                "UNBLOCK_EXTERNAL_MEDIA" -> policyManager.setExternalMediaBlocked(false)
                "BLOCK_TETHERING" -> policyManager.setTetheringBlocked(true)
                "UNBLOCK_TETHERING" -> policyManager.setTetheringBlocked(false)
                
                "BLOCK_WIFI" -> policyManager.setWifiConfigBlocked(true)
                "UNBLOCK_WIFI" -> policyManager.setWifiConfigBlocked(false)
                "BLOCK_BLUETOOTH" -> policyManager.setBluetoothBlocked(true)
                "UNBLOCK_BLUETOOTH" -> policyManager.setBluetoothBlocked(false)
                "BLOCK_VPN" -> policyManager.setVpnConfigBlocked(true)
                "UNBLOCK_VPN" -> policyManager.setVpnConfigBlocked(false)
                "ENABLE_STEALTH" -> setStealthMode(true)
                "DISABLE_STEALTH" -> setStealthMode(false)
                
                "DISABLE_CAMERA" -> policyManager.setCameraDisabled(true)
                "ENABLE_CAMERA" -> policyManager.setCameraDisabled(false)
                "BLOCK_SCREEN_CAPTURE" -> policyManager.setScreenCaptureBlocked(true)
                "UNBLOCK_SCREEN_CAPTURE" -> policyManager.setScreenCaptureBlocked(false)
                "DISABLE_STATUSBAR" -> policyManager.setStatusBarDisabled(true)
                "ENABLE_STATUSBAR" -> policyManager.setStatusBarDisabled(false)
                "ENABLE_KOSHER_LAUNCHER" -> policyManager.setKosherLauncherEnabled(true)
                "DISABLE_KOSHER_LAUNCHER" -> policyManager.setKosherLauncherEnabled(false)

                // Kiosco real del sistema operativo (Lock Task). Ver PolicyManager.
                // ⚠️ Con esto encendido, el equipo SOLO abre los paquetes de la lista de
                // apps permitidas del launcher. Si el marcador telefónico no está en esa
                // lista, el código de recuperación *#*#9999#*#* no se puede marcar.
                "ENABLE_KIOSK_LOCK_TASK" -> policyManager.setKioskLockTaskEnabled(true)
                "DISABLE_KIOSK_LOCK_TASK" -> policyManager.setKioskLockTaskEnabled(false)

                // Modo teléfono de teclas (estilo Nokia). Ver ui/launcher/NokiaKeypadScreen.kt.
                "ENABLE_NOKIA_MODE" -> policyManager.setNokiaKeypadMode(true)
                "DISABLE_NOKIA_MODE" -> policyManager.setNokiaKeypadMode(false)
                // ⚠️ Apagar el táctil solo afecta a la pantalla del launcher (Android no
                // deja apagar el digitalizador del equipo entero). Y en un celular sin
                // teclas físicas, deja el inicio manejable solo desde el panel o con el
                // gesto de emergencia de 3 s en la esquina superior derecha.
                "ENABLE_NOKIA_TOUCH" -> policyManager.setNokiaTouchEnabled(true)
                "DISABLE_NOKIA_TOUCH" -> policyManager.setNokiaTouchEnabled(false)

                "DISABLE_KEYGUARD" -> policyManager.setKeyguardDisabled(true)
                "ENABLE_KEYGUARD" -> policyManager.setKeyguardDisabled(false)
                "BLOCK_INTERNET" -> policyManager.setInternetBlocked(true)
                "UNBLOCK_INTERNET" -> policyManager.setInternetBlocked(false)
                "SUSPEND_BROWSERS" -> policyManager.setBrowsersSuspended(true)
                "UNSUSPEND_BROWSERS" -> policyManager.setBrowsersSuspended(false)
                "SUSPEND_SYSTEM_WEBVIEW" -> policyManager.setSystemWebViewSuspended(true)
                "UNSUSPEND_SYSTEM_WEBVIEW" -> policyManager.setSystemWebViewSuspended(false)
                "ENABLE_ADBLOCK" -> policyManager.setAdBlockingEnabled(true)
                "DISABLE_ADBLOCK" -> policyManager.setAdBlockingEnabled(false)
                "BLOCK_HAGEZI_DOH_BYPASS" -> policyManager.setHageziDohBypassBlocked(true)
                "UNBLOCK_HAGEZI_DOH_BYPASS" -> policyManager.setHageziDohBypassBlocked(false)
                "BLOCK_HAGEZI_NSFW" -> policyManager.setHageziNsfwBlocked(true)
                "UNBLOCK_HAGEZI_NSFW" -> policyManager.setHageziNsfwBlocked(false)
                "BLOCK_HAGEZI_GAMBLING_FAKE" -> policyManager.setHageziGamblingFakeBlocked(true)
                "UNBLOCK_HAGEZI_GAMBLING_FAKE" -> policyManager.setHageziGamblingFakeBlocked(false)
                "SYNC_HAGEZI_LISTS" -> {
                    val idToAck = commandId
                    commandId = null
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val res = com.ejemplo.locksuite.util.HageziUpdater.syncIfDue(applicationContext, force = true)
                        com.ejemplo.locksuite.util.FirebaseDeviceSync.writeCommandAck(
                            applicationContext,
                            idToAck,
                            "SYNC_HAGEZI_LISTS",
                            if (res.ok) "applied" else "failed",
                            res.error
                        )
                    }
                    true
                }
                "ENABLE_CHROME_POLICY" -> policyManager.setChromePolicyEnabled(true)
                "DISABLE_CHROME_POLICY" -> policyManager.setChromePolicyEnabled(false)
                "ENABLE_CHROME_WHITELIST_ONLY" -> policyManager.setChromeWhitelistOnlyEnabled(true)
                "DISABLE_CHROME_WHITELIST_ONLY" -> policyManager.setChromeWhitelistOnlyEnabled(false)
                "BLOCK_ASSISTANT" -> policyManager.setAssistantBlocked(true)
                "UNBLOCK_ASSISTANT" -> policyManager.setAssistantBlocked(false)
                "BLOCK_WHATSAPP_MEDIA_STRICT" -> policyManager.setWhatsAppMediaStrictBlocked(true)
                "UNBLOCK_WHATSAPP_MEDIA_STRICT" -> policyManager.setWhatsAppMediaStrictBlocked(false)
                "BLOCK_WHATSAPP_MEDIA_BALANCED" -> policyManager.setWhatsAppMediaBalancedBlocked(true)
                "UNBLOCK_WHATSAPP_MEDIA_BALANCED" -> policyManager.setWhatsAppMediaBalancedBlocked(false)
                "BLOCK_WHATSAPP_GROUP_LINKS" -> policyManager.setWhatsAppGroupLinksBlocked(true)
                "UNBLOCK_WHATSAPP_GROUP_LINKS" -> policyManager.setWhatsAppGroupLinksBlocked(false)
                "BLOCK_WHATSAPP_EXTERNAL_VIDEO" -> policyManager.setWhatsAppExternalVideoBlocked(true)
                "UNBLOCK_WHATSAPP_EXTERNAL_VIDEO" -> policyManager.setWhatsAppExternalVideoBlocked(false)
                "BLOCK_SPOTIFY_IMAGES" -> policyManager.setSpotifyImagesBlocked(true)
                "UNBLOCK_SPOTIFY_IMAGES" -> policyManager.setSpotifyImagesBlocked(false)
                "ENABLE_WATERMARK" -> policyManager.setWatermarkEnabled(true)
                "DISABLE_WATERMARK" -> policyManager.setWatermarkEnabled(false)
                "BLOCK_MERCADOLIBRE_CLIPS" -> policyManager.setMercadoLibreClipsBlocked(true)
                "UNBLOCK_MERCADOLIBRE_CLIPS" -> policyManager.setMercadoLibreClipsBlocked(false)
                "BLOCK_SHEIN_IMAGES" -> policyManager.setSheinImagesBlocked(true)
                "UNBLOCK_SHEIN_IMAGES" -> policyManager.setSheinImagesBlocked(false)
                "BLOCK_ALIEXPRESS_IMAGES" -> policyManager.setAliExpressImagesBlocked(true)
                "UNBLOCK_ALIEXPRESS_IMAGES" -> policyManager.setAliExpressImagesBlocked(false)
                "ENABLE_SAFE_SHOPPING" -> policyManager.setSafeShoppingEnabled(true)
                "DISABLE_SAFE_SHOPPING" -> policyManager.setSafeShoppingEnabled(false)
                "ENABLE_SAFE_SHOPPING_ML" -> policyManager.setSafeShoppingMercadoLibreEnabled(true)
                "DISABLE_SAFE_SHOPPING_ML" -> policyManager.setSafeShoppingMercadoLibreEnabled(false)
                "ENABLE_SAFE_SHOPPING_SHEIN" -> policyManager.setSafeShoppingSheinEnabled(true)
                "DISABLE_SAFE_SHOPPING_SHEIN" -> policyManager.setSafeShoppingSheinEnabled(false)
                "ENABLE_SAFE_SHOPPING_ALIEXPRESS" -> policyManager.setSafeShoppingAliExpressEnabled(true)
                "DISABLE_SAFE_SHOPPING_ALIEXPRESS" -> policyManager.setSafeShoppingAliExpressEnabled(false)
                "ENABLE_SAFE_SHOPPING_AMAZON" -> policyManager.setSafeShoppingAmazonEnabled(true)
                "DISABLE_SAFE_SHOPPING_AMAZON" -> policyManager.setSafeShoppingAmazonEnabled(false)
                "ENABLE_SAFE_SHOPPING_AIRBNB" -> policyManager.setSafeShoppingAirbnbEnabled(true)
                "DISABLE_SAFE_SHOPPING_AIRBNB" -> policyManager.setSafeShoppingAirbnbEnabled(false)
                "ENABLE_SAFE_SHOPPING_BOOKING" -> policyManager.setSafeShoppingBookingEnabled(true)
                "DISABLE_SAFE_SHOPPING_BOOKING" -> policyManager.setSafeShoppingBookingEnabled(false)
                "BLOCK_COOKIDOO_IMAGES" -> policyManager.setCookidooImagesBlocked(true)
                "UNBLOCK_COOKIDOO_IMAGES" -> policyManager.setCookidooImagesBlocked(false)
                "BLOCK_ZONAPROP_IMAGES" -> policyManager.setZonapropImagesBlocked(true)
                "UNBLOCK_ZONAPROP_IMAGES" -> policyManager.setZonapropImagesBlocked(false)
                "BLOCK_MYHERITAGE_IMAGES" -> policyManager.setMyHeritageImagesBlocked(true)
                "UNBLOCK_MYHERITAGE_IMAGES" -> policyManager.setMyHeritageImagesBlocked(false)
                "BLOCK_GIFS" -> policyManager.setGifsBlocked(true)
                "UNBLOCK_GIFS" -> policyManager.setGifsBlocked(false)
                "BLOCK_MAPS_IMAGES" -> policyManager.setMapsImagesBlocked(true)
                "UNBLOCK_MAPS_IMAGES" -> policyManager.setMapsImagesBlocked(false)
                "BLOCK_WHATSAPP_STATUS" -> {
                    policyManager.setWhatsAppBlockStatus(true)
                    true
                }
                "UNBLOCK_WHATSAPP_STATUS" -> {
                    policyManager.setWhatsAppBlockStatus(false)
                    true
                }
                "BLOCK_WHATSAPP_CHANNELS" -> {
                    policyManager.setWhatsAppBlockChannels(true)
                    true
                }
                "UNBLOCK_WHATSAPP_CHANNELS" -> {
                    policyManager.setWhatsAppBlockChannels(false)
                    true
                }
                "BLOCK_MERCADOPAGO_OFFERS" -> {
                    policyManager.setMercadoPagoBlockOffers(true)
                    true
                }
                "UNBLOCK_MERCADOPAGO_OFFERS" -> {
                    policyManager.setMercadoPagoBlockOffers(false)
                    true
                }
                "BLOCK_MP_OFFERS_ACCESSIBILITY" -> {
                    policyManager.setMercadoPagoBlockOffersAccessibility(true)
                    true
                }
                "UNBLOCK_MP_OFFERS_ACCESSIBILITY" -> {
                    policyManager.setMercadoPagoBlockOffersAccessibility(false)
                    true
                }
                "BLOCK_MP_OFFERS_VPN" -> {
                    policyManager.setMercadoPagoBlockOffersVpn(true)
                    true
                }
                "UNBLOCK_MP_OFFERS_VPN" -> {
                    policyManager.setMercadoPagoBlockOffersVpn(false)
                    true
                }
                "BLOCK_ML_IN_MP" -> {
                    policyManager.setMercadoLibreInMpBlocked(true)
                    true
                }
                "UNBLOCK_ML_IN_MP" -> {
                    policyManager.setMercadoLibreInMpBlocked(false)
                    true
                }

                "HIDE_APP" -> {
                    val appController = com.ejemplo.locksuite.mdm.AppController(context)
                    val failed = failedPackages(packagesList) { appController.hideApp(it, true) }
                    commandErrorReason = failedPackagesReason(failed, packagesList.size)
                    failed.isEmpty()
                }
                "UNHIDE_APP" -> {
                    val appController = com.ejemplo.locksuite.mdm.AppController(context)
                    val failed = failedPackages(packagesList) { appController.hideApp(it, false) }
                    commandErrorReason = failedPackagesReason(failed, packagesList.size)
                    failed.isEmpty()
                }
                "SUSPEND_APP" -> {
                    val appController = com.ejemplo.locksuite.mdm.AppController(context)
                    val failed = failedPackages(packagesList) { appController.suspendApp(it, true) }
                    commandErrorReason = failedPackagesReason(failed, packagesList.size)
                    failed.isEmpty()
                }
                "UNSUSPEND_APP" -> {
                    val appController = com.ejemplo.locksuite.mdm.AppController(context)
                    val failed = failedPackages(packagesList) { appController.suspendApp(it, false) }
                    commandErrorReason = failedPackagesReason(failed, packagesList.size)
                    failed.isEmpty()
                }
                "UNSUSPEND_ALL_APPS" -> {
                    val appController = com.ejemplo.locksuite.mdm.AppController(context)
                    val userApps = appController.getUserApps(loadIcon = false)
                    for (app in userApps) {
                        if (!app.isCritical) {
                            appController.suspendApp(app.packageName, false)
                        }
                    }
                    val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                    prefs.edit().remove("allowed_packages").apply()
                    policyManager.refreshInstallRestriction()
                    true
                }
                "BLOCK_WEBVIEW" -> {
                    val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                    packagesList.forEach { pkg ->
                        prefs.edit().remove(com.ejemplo.locksuite.mdm.PolicyManager.KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg).apply()
                        if (com.ejemplo.locksuite.mdm.WebViewBlockManager.getAppMode(context, pkg) ==
                            com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.APP_MODE_ALLOW
                        ) {
                            com.ejemplo.locksuite.mdm.WebViewBlockManager.setAppMode(
                                context, pkg, com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.APP_MODE_INHERIT
                            )
                        }
                        com.ejemplo.locksuite.mdm.WebViewBlockManager.setBlocked(context, pkg, true)
                    }
                    com.ejemplo.locksuite.mdm.PlayStoreManager.releaseWebViewOwnership(context, packagesList.toSet())
                    com.ejemplo.locksuite.mdm.ClassicStorePolicyManager.releaseWebViewOwnership(context, packagesList.toSet())
                    com.ejemplo.locksuite.mdm.WhitelistManager.releaseNowebOwnership(context, packagesList.toSet())
                    true
                }
                "SET_APP_WEBVIEW_MODE" -> {
                    val rawMode = data["webViewMode"]
                    val normalized = com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.normalizeAppModeOrNull(rawMode)
                    if (normalized == null) {
                        commandErrorReason = "Modo WebView por app desconocido: $rawMode"
                        false
                    } else {
                        val failed = failedPackages(packagesList) { policyManager.setAppWebViewMode(it, normalized) }
                        commandErrorReason = failedPackagesReason(failed, packagesList.size)
                        failed.isEmpty()
                    }
                }
                "UNBLOCK_WEBVIEW" -> {
                    val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                    val isGlobalStrict = policyManager.getEmbeddedBrowserMode() ==
                        com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.MODE_STRICT
                    packagesList.forEach { pkg ->
                        if (pkg in com.ejemplo.locksuite.mdm.WebViewBlockManager.DEFAULT_PROFILE_BLOCKED_PACKAGES) {
                            prefs.edit().putBoolean(com.ejemplo.locksuite.mdm.PolicyManager.KEY_WEBVIEW_MANUAL_UNBLOCK_PREFIX + pkg, true).apply()
                        }
                        com.ejemplo.locksuite.mdm.WebViewBlockManager.setBlocked(context, pkg, false)
                        // H-9 #3: si el equipo está en modo global ESTRICTO y la app heredaba el perfil,
                        // relajar a ESTÁNDAR para que el botón legado no parezca inoperante sobre WebViews de contenido.
                        if (isGlobalStrict &&
                            com.ejemplo.locksuite.mdm.WebViewBlockManager.getAppMode(context, pkg) ==
                            com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.APP_MODE_INHERIT
                        ) {
                            com.ejemplo.locksuite.mdm.WebViewBlockManager.setAppMode(
                                context, pkg, com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.APP_MODE_STANDARD
                            )
                        }
                    }
                    true
                }
                "BLOCK_APP_INTERNET" -> {
                    val supported = packagesList.filter {
                        com.ejemplo.locksuite.mdm.PerAppInternetBlockPolicy.isSupported(it)
                    }
                    if (supported.isEmpty()) {
                        commandErrorReason = "El bloqueo de internet por app solo está disponible para Pulsar y Subway Surfers."
                        false
                    } else {
                        supported.forEach { policyManager.setPerAppInternetBlocked(it, true) }
                        true
                    }
                }
                "UNBLOCK_APP_INTERNET" -> {
                    packagesList.forEach { policyManager.setPerAppInternetBlocked(it, false) }
                    true
                }
                "SET_HIDE_SUSPENDED_APPS" -> {
                    val enabled = data["enabled"]?.toBoolean() ?: true
                    policyManager.setHideSuspendedApps(enabled)
                    true
                }
                "ENABLE_HIDE_SUSPENDED_APPS" -> {
                    policyManager.setHideSuspendedApps(true)
                    true
                }
                "DISABLE_HIDE_SUSPENDED_APPS" -> {
                    policyManager.setHideSuspendedApps(false)
                    true
                }
                "ENABLE_SETTINGS_EVASION" -> policyManager.setSettingsEvasionEnabled(true)
                "DISABLE_SETTINGS_EVASION" -> policyManager.setSettingsEvasionEnabled(false)
                "BLOCK_POPULAR_NON_KOSHER" -> {
                    policyManager.setBlockPopularNonKosher(true)
                }
                "UNBLOCK_POPULAR_NON_KOSHER" -> {
                    policyManager.setBlockPopularNonKosher(false)
                }
                "APPLY_PRESET_PROFILE" -> {
                    val presetJson = data["presetJson"]
                    if (!presetJson.isNullOrEmpty()) {
                        policyManager.importPolicyPresetJson(presetJson)
                    } else {
                        false
                    }
                }

                // ── PERFILES MAESTROS DE ALTA (9/9/2026) — ver mdm/EnrollmentProfiles.kt ──
                //
                // `APPLY_PRESET_PROFILE` (arriba) manda el perfil entero dentro del `data`
                // de FCM, y eso tiene un techo MEDIDO: la Function rechaza con 413 a los
                // 3.000 bytes, el perfil completo de políticas ya pesa 2.009, y con las
                // listas de apps que le faltan (B.28) llega a 3.580. O sea que por ahí
                // nunca va a entrar un perfil completo. Los dos comandos de acá abajo son
                // la salida, y ninguno de los dos manda el perfil por FCM:
                //
                //   · APPLY_MASTER_PROFILE — el perfil está DENTRO DEL APK. Cero red, cero
                //     tamaño. Es el que sirve para dar de alta un equipo que todavía no
                //     tiene ni cuenta de Google ni Wi-Fi, que es cuando más falta hace.
                //   · APPLY_PROFILE — el perfil vive en `globalSettings/profiles/<id>` y
                //     por FCM viaja solo el id. Mismo patrón que `SYNC_WHITELIST` (B.53).
                "APPLY_MASTER_PROFILE" -> {
                    val level = data["level"]
                    // Solo lo usa el perfil de gracia. Viaja en ms como cadena porque el
                    // `data` de FCM es Map<String,String>: un valor no numérico da 0, o sea
                    // "sin vencimiento", y eso NO es un valor por omisión aceptable — un
                    // perfil de gracia sin cierre es un equipo abierto para siempre. Por eso
                    // la rama de abajo se niega a aplicarlo en vez de asumir una duración.
                    val graceMs = data["graceMs"]?.toLongOrNull() ?: 0L
                    val graceTarget = data["graceTarget"]
                        ?: com.ejemplo.locksuite.mdm.EnrollmentProfiles.LEVEL_STRICT
                    if (level == com.ejemplo.locksuite.mdm.EnrollmentProfiles.LEVEL_GRACE && graceMs <= 0L) {
                        android.util.Log.w("LockSuiteFCM", "APPLY_MASTER_PROFILE de gracia SIN duración: se rechaza.")
                        commandErrorReason = "El perfil de gracia necesita una duración: sin vencimiento, el equipo quedaría abierto para siempre."
                        false
                    } else {
                        val ok = policyManager.applyMasterProfile(level, graceMs, graceTarget)
                        if (!ok) {
                            android.util.Log.w("LockSuiteFCM", "APPLY_MASTER_PROFILE: nivel desconocido o fallo: $level")
                        }
                        ok
                    }
                }
                // Cortar la gracia antes de tiempo, SIN aplicar el perfil de cierre. Es
                // distinto de "cerrar ahora": esto solo apaga el temporizador y deja el
                // equipo como está. Para cerrar ya, se manda APPLY_MASTER_PROFILE con el
                // nivel que corresponda, que cancela la gracia de paso.
                "CANCEL_GRACE_PERIOD" -> {
                    com.ejemplo.locksuite.mdm.GracePeriodManager.cancel(context, "cancelado desde el panel")
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
                    true
                }
                "START_TEMP_INSTALL_WINDOW" -> {
                    val durationMs = data["durationMs"]?.toLongOrNull() ?: 0L
                    if (!com.ejemplo.locksuite.mdm.TempInstallWindowClock.validateDuration(durationMs)) {
                        commandErrorReason = "Duración inválida (debe ser entre 1 minuto y 30 días)."
                        false
                    } else {
                        val ok = com.ejemplo.locksuite.mdm.TempInstallWindowManager.start(context, durationMs, "panel")
                        if (!ok) {
                            commandErrorReason = "No se pudo habilitar la instalación temporal (¿LockSuite suspendido?)."
                        } else {
                            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
                        }
                        ok
                    }
                }
                "STOP_TEMP_INSTALL_WINDOW" -> {
                    val ok = com.ejemplo.locksuite.mdm.TempInstallWindowManager.stop(context, "cancelado desde el panel")
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(context)
                    ok
                }
                "APPLY_PROFILE" -> {
                    val profileId = data["profileId"]
                    if (profileId.isNullOrBlank()) {
                        false
                    } else {
                        // Se acka desde el hilo de IO, igual que SYNC_WHITELIST: leer de
                        // la base y aplicar ~50 políticas no puede correr en el hilo que
                        // atiende el mensaje FCM.
                        val idToAck = commandId
                        commandId = null
                        CoroutineScope(Dispatchers.IO).launch {
                            val ok = com.ejemplo.locksuite.util.FirebaseDeviceSync
                                .pullAndApplyProfile(applicationContext, profileId)
                            sendCommandAck(
                                idToAck, "APPLY_PROFILE", ok,
                                if (ok) null else "No se pudo leer o verificar globalSettings/profiles/$profileId"
                            )
                        }
                        true
                    }
                }
                "UPDATE_ALLOWLIST" -> {
                    val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                    prefs.edit()
                        .putStringSet("allowed_packages", packagesList.toSet())
                        .apply()
                    policyManager.refreshInstallRestriction()
                    // 2/9/2026 — La lista de Lock Task se arma DESDE esta misma lista, así
                    // que hay que reaplicarla acá. Sin esto, una app recién permitida desde
                    // el panel no se podría abrir en un equipo con el kiosco encendido, y
                    // el síntoma sería "agregué la app y no aparece / no abre" sin ningún
                    // error a la vista.
                    policyManager.applyKioskLockTask(policyManager.isKioskLockTaskEnabled())
                    true
                }
                "INSTALL_APP" -> {
                    val pkg = packagesList.singleOrNull()?.trim()
                    val critical = pkg != null && com.ejemplo.locksuite.mdm.AppController(context).isCritical(pkg)
                    val invalidReason = com.ejemplo.locksuite.mdm.RemoteInstallPolicy.validatePackageName(pkg, critical)
                    if (pkg == null || invalidReason != null) {
                        commandErrorReason = invalidReason ?: "Indicá exactamente un paquete válido."
                        false
                    } else {
                        val idToAck = commandId
                        commandId = null
                        CoroutineScope(Dispatchers.IO).launch {
                            com.ejemplo.locksuite.util.RemoteAppInstaller.executeRemoteInstall(
                                applicationContext, pkg, idToAck
                            )
                        }
                        true
                    }
                }
                "UPDATE_APP" -> {
                    // Todo el flujo (destapar Play Store, levantar restricciones,
                    // armar el watchdog, tapar la pantalla, automatizar el clic y
                    // volver a bloquear) vive en UpdateFlowManager. Acá solo se
                    // traduce el resultado a un ACK para el panel.
                    val packageName = packagesList.firstOrNull()
                    if (packageName.isNullOrBlank()) {
                        commandErrorReason = "No package specified"
                        false
                    } else {
                        // B.97: el panel puede elegir el camino ("auto" / "play" / "hosted").
                        // Viene dentro del payload firmado; un valor desconocido o ausente es
                        // "auto" (UpdateRoutePlanner.normalizePref), igual que un panel viejo.
                        val error = com.ejemplo.locksuite.util.UpdateFlowManager.start(
                            context = context,
                            packageName = packageName,
                            source = com.ejemplo.locksuite.util.UpdateFlowManager.SOURCE_PANEL,
                            cancelable = true,
                            routePref = data["route"] ?: com.ejemplo.locksuite.mdm.UpdateRoutePlanner.PREF_AUTO
                        )
                        if (error != null) {
                            commandErrorReason = error
                            false
                        } else {
                            true
                        }
                    }
                }
                "CANCEL_UPDATE_APP" -> {
                    // B.97: hasOpenFlow y no isRunning — una actualización por la Tienda está
                    // abierta sin la marca de instalación prendida, y requestCancel es el que
                    // sabe decir "ya no se puede frenar" si la instalación ya arrancó.
                    if (com.ejemplo.locksuite.util.UpdateFlowManager.hasOpenFlow(context)) {
                        com.ejemplo.locksuite.util.UpdateFlowManager.requestCancel(context)
                        true
                    } else {
                        // Igual se fuerza la limpieza: si el panel manda cancelar es
                        // porque ve algo trabado, y el caso clásico era preferencias
                        // limpias con el overlay negro todavía en pantalla.
                        com.ejemplo.locksuite.util.UpdateFlowManager.forceCleanup(
                            context,
                            com.ejemplo.locksuite.util.UpdateFlowManager.RESULT_CANCELLED
                        )
                        true
                    }
                }
                "SUSPEND_LOCKSUITE" -> {
                    policyManager.setLockSuiteSuspended(true)
                }
                "RESUME_LOCKSUITE" -> {
                    policyManager.setLockSuiteSuspended(false)
                }
                "UNINSTALL_LOCKSUITE" -> {
                    // Libera el equipo del todo y lo deja listo para desinstalar:
                    // levanta TODAS las restricciones, desbloquea TODAS las apps, suelta
                    // el kiosco, saca Device Owner y abre el pedido de desinstalación EN
                    // EL EQUIPO. Es irreversible. Ver mdm/DeviceRelease.kt.
                    //
                    // El ack va por una corrutina aparte (como UPDATE_LOCKSUITE y los
                    // perfiles) y se escribe PRIMERO, antes de tocar nada: el paso 2 de la
                    // liberación borra las preferencias —incluido el secreto de comandos—
                    // y después se suelta Device Owner, así que un ack dejado para el final
                    // podría no salir nunca. Por eso el panel marca "aplicado" apenas el
                    // equipo acepta la orden, no cuando la app termina de borrarse: para
                    // entonces ya no puede reportar nada.
                    val idToAck = commandId
                    commandId = null
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        com.ejemplo.locksuite.util.FirebaseDeviceSync.writeCommandAck(
                            applicationContext, idToAck, "UNINSTALL_LOCKSUITE", "applied",
                            "El equipo se está liberando: se quitan todas las restricciones, se " +
                                "desbloquean todas las apps y se abre el pedido para desinstalar " +
                                "LockSuite en el teléfono."
                        )
                        // Darle tiempo al ack a que llegue antes de borrar las preferencias
                        // (el secreto de comandos vive ahí) y soltar Device Owner.
                        kotlinx.coroutines.delay(2500)
                        com.ejemplo.locksuite.mdm.DeviceRelease.releaseAndPrepareUninstall(
                            applicationContext, promptUninstall = true
                        )
                    }
                    true
                }
                "PROTECT_ACCESSIBILITY" -> {
                    policyManager.setAccessibilityProtection(true)
                }
                "UNPROTECT_ACCESSIBILITY" -> {
                    policyManager.setAccessibilityProtection(false)
                }

                // ── Sub-interruptores de Protecciones de Accesibilidad (17/8/2026) ──
                // Todos exigen PIN del dispositivo (no están en la excepción de
                // sendCommandV8) y quedan fuera de allowedWhileSuspended: mientras
                // LockSuite esté suspendido no se cambian políticas a medias.
                // Bloquear el cambio de idioma del sistema. Es la defensa más barata
                // contra la evasión por cambio de idioma: cualquier filtro que compare
                // texto de pantalla queda mudo si el equipo cambia a un idioma que no
                // está en las listas. Ver PolicyManager.setLocaleChangeBlocked().
                "BLOCK_LOCALE_CHANGE" -> policyManager.setLocaleChangeBlocked(true)
                "UNBLOCK_LOCALE_CHANGE" -> policyManager.setLocaleChangeBlocked(false)

                // 4/9/2026 — agujero de "Ajustes de la cuenta de Google": el historial
                // de YouTube y Mi Actividad se veían dentro de Ajustes, sin navegador.
                // Ver mdm/GoogleAccountWebPolicy.kt. Viene ENCENDIDO de fábrica.
                "BLOCK_GOOGLE_ACCOUNT_WEB" -> policyManager.setGoogleAccountWebBlocked(true)
                "UNBLOCK_GOOGLE_ACCOUNT_WEB" -> policyManager.setGoogleAccountWebBlocked(false)
                // Modo del bloqueo de la cuenta (4/9 tarde). ESTRICTO rebota la pantalla
                // entera de "Gestionar tu cuenta de Google"; NORMAL la deja abrir y
                // bloquea solo el historial/actividad por dominio. Por defecto NORMAL.
                "SET_GOOGLE_ACCOUNT_MODE_STRICT" -> policyManager.setGoogleAccountBlockStrict(true)
                "SET_GOOGLE_ACCOUNT_MODE_NORMAL" -> policyManager.setGoogleAccountBlockStrict(false)
                // Portal cautivo (5/9). Ver mdm/CaptivePortalPolicy.kt: esa ventana
                // esquiva la VPN por diseño, así que esto es Capa 3 y nada más.
                "ENABLE_CAPTIVE_PORTAL_GUARD" -> policyManager.setCaptivePortalGuard(true)
                "DISABLE_CAPTIVE_PORTAL_GUARD" -> policyManager.setCaptivePortalGuard(false)
                // Solo el tapado de imágenes de esa ventana, sin tocar el resto del
                // guard. Es la salida de emergencia para un portal que quede inusable
                // (8/9/2026, ver CaptivePortalPolicy).
                "ENABLE_CAPTIVE_PORTAL_IMAGES" -> policyManager.setCaptivePortalCoverImages(true)
                "DISABLE_CAPTIVE_PORTAL_IMAGES" -> policyManager.setCaptivePortalCoverImages(false)

                // ── MODO LISTA BLANCA (8/9/2026) — ver mdm/WhitelistManager.kt ──
                //
                // Las decisiones por app y el catálogo personalizado NO viajan por el
                // `data` de FCM: se leen de `globalSettings/whitelist` en la base de
                // datos y por FCM va solo el aviso (`SYNC_WHITELIST`). El motivo es el
                // mismo que ya obligó a repensar los presets en B.28: el `data` de FCM
                // tiene un tope duro de ~4 KB y la Function corta en 3.000 bytes, y una
                // lista de 25 apps con sus dominios lo pasa sola. Un comando que se
                // trunca en silencio es peor que un comando que no llega.
                "ENABLE_WHITELIST_MODE" -> {
                    val ok = policyManager.setWhitelistModeEnabled(true)
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncWhitelistState(applicationContext, force = true)
                    CoroutineScope(Dispatchers.IO).launch {
                        com.ejemplo.locksuite.util.FirebaseDeviceSync.pullWhitelistConfig(applicationContext)
                    }
                    ok
                }
                "DISABLE_WHITELIST_MODE" -> {
                    val ok = policyManager.setWhitelistModeEnabled(false)
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncWhitelistState(applicationContext, force = true)
                    ok
                }
                "SET_WHITELIST_SIMULATION" -> policyManager.setWhitelistSimulation(true)
                "SET_WHITELIST_ENFORCE" -> policyManager.setWhitelistSimulation(false)
                "ENABLE_WHITELIST_SHARED_CDN" -> policyManager.setWhitelistSharedCdnAllowed(true)
                "DISABLE_WHITELIST_SHARED_CDN" -> policyManager.setWhitelistSharedCdnAllowed(false)
                // ── REGLAS DNS DESDE EL PANEL (10/9/2026) ──
                //
                // Hasta hoy las reglas de dominio solo se podían tocar desde la pantalla
                // del PROPIO celular: no había ningún comando para esto y el panel no
                // tenía sección de DNS. O sea que el pedido del dueño que B.53 cita
                // textual —*"si yo quiero permitir o prohibir específicamente un dominio
                // lo pueda hacer desde la sección dns en forzar prohibir/permitir"*—
                // estaba resuelto a medias: la mecánica existía, la forma de llegar a
                // ella desde el panel no.
                //
                // Importa más desde el 10/9, porque `FORCE_ALLOW` pasó a ser LA salida de
                // emergencia de los dominios no kosher que ahora se bloquean siempre
                // (ver WhitelistManager.alwaysBlockedInAppDomains). Una salida de
                // emergencia a la que solo se llega teniendo el teléfono en la mano no es
                // una salida de emergencia.
                //
                // El dominio viaja en `packages`, que es el parámetro de propósito
                // general que ya usan HIDE_APP y compañía. `setRule` levanta la VPN sola
                // si hacía falta, así que no hay nada más que hacer acá.
                "SET_DOMAIN_RULE_BLOCK", "SET_DOMAIN_RULE_ALLOW",
                "SET_DOMAIN_RULE_FORCE_BLOCK", "SET_DOMAIN_RULE_FORCE_ALLOW" -> {
                    val tipo = when (command) {
                        "SET_DOMAIN_RULE_BLOCK" -> com.ejemplo.locksuite.dns.RuleType.BLOCK
                        "SET_DOMAIN_RULE_ALLOW" -> com.ejemplo.locksuite.dns.RuleType.ALLOW
                        "SET_DOMAIN_RULE_FORCE_BLOCK" -> com.ejemplo.locksuite.dns.RuleType.FORCE_BLOCK
                        else -> com.ejemplo.locksuite.dns.RuleType.FORCE_ALLOW
                    }
                    val manager = com.ejemplo.locksuite.dns.DomainRuleManager(context)
                    // 30/12/2026 (B.173): el resultado se contesta. Antes el panel mostraba «Regla
                    // aplicada» también cuando el dominio no servía y la regla no hacía nada.
                    val rejected = packagesList.mapNotNull {
                        (manager.setRule(it, tipo) as? com.ejemplo.locksuite.dns.DomainRuleManager.RuleResult.Rejected)?.reason
                    }
                    if (rejected.isNotEmpty()) commandErrorReason = rejected.first()
                    rejected.isEmpty()
                }
                "REMOVE_DOMAIN_RULE" -> {
                    val manager = com.ejemplo.locksuite.dns.DomainRuleManager(context)
                    packagesList.forEach { manager.clearRule(it) }
                    true
                }
                "SYNC_WHITELIST" -> {
                    val idToAck = commandId
                    commandId = null
                    CoroutineScope(Dispatchers.IO).launch {
                        val ok = com.ejemplo.locksuite.util.FirebaseDeviceSync
                            .pullWhitelistConfig(applicationContext)
                        sendCommandAck(
                            idToAck, "SYNC_WHITELIST", ok,
                            if (ok) null else "No se pudo leer deviceWhitelists del dispositivo"
                        )
                    }
                    true
                }
                // ── TIENDA PLAY (29/10/2026, B.101) — ver mdm/PlayStoreManager.kt ──
                //
                // SYNC_PLAY_STORE solo AVISA: el catálogo y los paquetes extra viven en
                // `globalSettings/playStore` y `devices/<id>/playStoreExtras` (el tope de
                // 3.000 bytes del FCM no deja mandar una lista; misma regla que SYNC_WHITELIST).
                // SET_PLAY_STORE_MODE sí lleva el valor (`storeMode`), que la Function ya
                // validó contra la lista de modos. Si aun así llega uno que acá no se
                // reconoce, se RECHAZA: un dato roto no puede cerrar ni abrir la tienda.
                "SYNC_PLAY_STORE" -> {
                    val idToAck = commandId
                    commandId = null
                    CoroutineScope(Dispatchers.IO).launch {
                        val ok = com.ejemplo.locksuite.util.FirebaseDeviceSync
                            .pullPlayStoreConfig(applicationContext)
                        sendCommandAck(
                            idToAck, "SYNC_PLAY_STORE", ok,
                            if (ok) null else "No se pudo leer la configuración de la Tienda Play"
                        )
                    }
                    true
                }
                "SET_PLAY_STORE_MODE" -> {
                    val storeMode = data["storeMode"]
                    if (com.ejemplo.locksuite.mdm.PlayStoreCatalog.modeFromProfile(storeMode) == null) {
                        commandErrorReason = "Modo de la Tienda Play desconocido: $storeMode"
                        false
                    } else {
                        com.ejemplo.locksuite.mdm.PlayStoreManager.setMode(context, storeMode)
                    }
                }
                // ── SOLICITUDES DE APPS (10/9/2026, B.59) ──
                //
                // Lo manda el panel después de aprobar o rechazar un pedido. El equipo
                // lee `devices/<id>/appRequests`, le avisa al usuario de lo que todavía
                // no vio y marca esos pedidos como avisados.
                //
                // ⚠️ Este comando NO cambia ninguna política. Lo que abre una app es
                // `globalSettings/allowedPackages` (más `SYNC_WHITELIST` para los
                // dominios y `UNSUSPEND_APP`/`UNHIDE_APP` si estaba instalada). Acá
                // solo se cierra el silencio: que el usuario se entere de la respuesta
                // sin tener que volver a abrir la Tienda a probar suerte.
                "SYNC_APP_REQUESTS" -> {
                    val idToAck = commandId
                    commandId = null
                    CoroutineScope(Dispatchers.IO).launch {
                        val ok = com.ejemplo.locksuite.util.FirebaseDeviceSync
                            .revisarSolicitudesResueltas(applicationContext)
                        sendCommandAck(
                            idToAck, "SYNC_APP_REQUESTS", ok,
                            if (ok) null else "No se pudo leer devices/<id>/appRequests"
                        )
                    }
                    true
                }
                // ── DIAGNÓSTICO REMOTO (6/11/2026, B.110) ──
                //
                // COLLECT_DIAGNOSTICS: «juntá tu logcat, los últimos cierres del proceso, el estado del
                // sistema y el de estas apps, y subilo». Es de SOLO LECTURA: no toca ninguna política
                // (por eso la Function no pide PIN para este comando). Corre en una corrutina porque
                // lee el logcat y espera a Firebase (hasta ~30 s); el ack lo escribe ella al terminar.
                "COLLECT_DIAGNOSTICS" -> {
                    val idToAck = commandId
                    commandId = null
                    val pkgs = packagesList
                    CoroutineScope(Dispatchers.IO).launch {
                        val (ok, reason) = try {
                            com.ejemplo.locksuite.diag.DiagUploader.collectAndUpload(applicationContext, pkgs)
                        } catch (t: Throwable) {
                            false to (t.message ?: t.toString())
                        }
                        sendCommandAck(idToAck, "COLLECT_DIAGNOSTICS", ok, reason)
                    }
                    true
                }
                // SET_DIAGNOSTICS_UPLOAD: interruptor de la subida del registro (por defecto encendido).
                // Apagado: nada del registro sale del teléfono. Sí exige PIN (lo decide la Function).
                "SET_DIAGNOSTICS_UPLOAD" -> {
                    val enabled = data["enabled"]?.toBoolean() ?: true
                    com.ejemplo.locksuite.diag.DiagLog.setUploadEnabled(applicationContext, enabled)
                    true
                }
                "CLEAR_WHITELIST_AUDIT" -> {
                    com.ejemplo.locksuite.mdm.WhitelistManager.clearAudit()
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncWhitelistState(applicationContext, force = true)
                    true
                }
                // ── TERMINAR EL ALTA POR QR (10/9/2026, B.61) ──
                // Aplica lo que el aprovisionamiento dejó afuera para que el equipo se
                // pudiera terminar de dar de alta: agregar la cuenta de Google y fijar
                // el idioma. Ver EnrollmentProfiles.POST_ALTA.
                "FINISH_ENROLLMENT" -> {
                    val ok = policyManager.finishEnrollment()
                    if (!ok) {
                        commandErrorReason =
                            "No había nada pendiente del alta, o alguna restricción no se pudo aplicar"
                    }
                    // Que el panel vea en el acto que el alta ya no está pendiente.
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(applicationContext)
                    ok
                }
                // ── DETECTOR DE NAVEGADORES EMBEBIDOS / WEBVIEWS (B.60 → B.154) ──
                "ENABLE_IAB_FINDER" -> policyManager.setEmbeddedBrowserFinder(true)
                "DISABLE_IAB_FINDER" -> policyManager.setEmbeddedBrowserFinder(false)
                "ENABLE_IAB_SIMULATION" -> policyManager.setEmbeddedBrowserSimulation(true)
                "DISABLE_IAB_SIMULATION" -> policyManager.setEmbeddedBrowserSimulation(false)
                "SET_IAB_MODE_STANDARD" -> policyManager.setEmbeddedBrowserMode(
                    com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.MODE_STANDARD
                )
                "SET_IAB_MODE_STRICT" -> policyManager.setEmbeddedBrowserMode(
                    com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.MODE_STRICT
                )
                "CLEAR_IAB_AUDIT" -> {
                    com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.limpiarAuditoria()
                    com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.resetAntiLoop()
                    com.ejemplo.locksuite.util.FirebaseDeviceSync
                        .syncEmbeddedBrowserState(applicationContext)
                    true
                }
                "BLOCK_CONTACT_PHOTO_PICKER" -> policyManager.setContactPhotoPickerBlocked(true)
                "UNBLOCK_CONTACT_PHOTO_PICKER" -> policyManager.setContactPhotoPickerBlocked(false)
                "BLOCK_GEMINI_MESSAGES" -> policyManager.setGeminiMessagesBlocked(true)
                "UNBLOCK_GEMINI_MESSAGES" -> policyManager.setGeminiMessagesBlocked(false)
                "BLOCK_SANTANDER" -> policyManager.setSantanderBlocked(true)
                "UNBLOCK_SANTANDER" -> policyManager.setSantanderBlocked(false)
                "BLOCK_PLAY_STORE_APP" -> policyManager.setPlayStoreAppBlocked(true)
                "UNBLOCK_PLAY_STORE_APP" -> policyManager.setPlayStoreAppBlocked(false)
                "BLOCK_PLAY_STORE_ACCESSIBILITY" -> policyManager.setPlayStoreAccessibilityBlocked(true)
                "UNBLOCK_PLAY_STORE_ACCESSIBILITY" -> policyManager.setPlayStoreAccessibilityBlocked(false)
                "ENABLE_PLAY_STORE_OPEN_NO_IMAGES" -> policyManager.setPlayStoreOpenNoImages(true)
                "DISABLE_PLAY_STORE_OPEN_NO_IMAGES" -> policyManager.setPlayStoreOpenNoImages(false)
                "ENABLE_CLASSIC_STORE" -> policyManager.setClassicStoreEnabled(true)
                "DISABLE_CLASSIC_STORE" -> policyManager.setClassicStoreEnabled(false)
                "ENABLE_ACC_BOUNCE_SETTINGS" -> policyManager.setAccBounceSettings(true)
                "DISABLE_ACC_BOUNCE_SETTINGS" -> policyManager.setAccBounceSettings(false)
                "ENABLE_ACC_NAG" -> policyManager.setAccNag(true)
                "DISABLE_ACC_NAG" -> policyManager.setAccNag(false)
                "ENABLE_PERSISTENT_NOTIFICATIONS" -> policyManager.setPersistentNotificationsEnabled(true)
                "DISABLE_PERSISTENT_NOTIFICATIONS" -> policyManager.setPersistentNotificationsEnabled(false)
                "ENABLE_ACC_SUSPEND_ALL" -> policyManager.setAccSuspendAll(true)
                "DISABLE_ACC_SUSPEND_ALL" -> policyManager.setAccSuspendAll(false)
                "ENABLE_BOOT_GATE_ACCESSIBILITY" -> policyManager.setBootGateWaitAccessibility(true)
                "DISABLE_BOOT_GATE_ACCESSIBILITY" -> policyManager.setBootGateWaitAccessibility(false)

                // ── Arranque protegido (ver util/BootGate.kt) ──
                "ENABLE_BOOT_GATE" -> policyManager.setBootGateEnabled(true)
                "DISABLE_BOOT_GATE" -> policyManager.setBootGateEnabled(false)

                "UPDATE_LOCKSUITE", "UPDATE_LOCKSUITE_BETA" -> {
                    val isBeta = command == "UPDATE_LOCKSUITE_BETA"
                    val channel = if (isBeta) {
                        com.ejemplo.locksuite.mdm.BetaUpdatePolicy.CHANNEL_BETA
                    } else {
                        com.ejemplo.locksuite.mdm.BetaUpdatePolicy.CHANNEL_STABLE
                    }
                    val ackCmd = command
                    val idToAck = commandId
                    commandId = null
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val deviceId = com.ejemplo.locksuite.util.FirebaseDeviceSync.deviceId(applicationContext)
                        val baseRef = FirebaseDatabase.getInstance().reference
                        val progressRef = baseRef.child("devices/$deviceId/updateProgress")
                        
                        val error = com.ejemplo.locksuite.util.SelfUpdater.checkAndPerformUpdate(
                            applicationContext,
                            false,
                            channel
                        ) { progress ->
                            com.ejemplo.locksuite.util.FirebaseDeviceSync.runAuthenticated {
                                progressRef.setValue(progress)
                            }
                        }

                        com.ejemplo.locksuite.util.FirebaseDeviceSync.runAuthenticated {
                            progressRef.removeValue()
                        }
                        
                        // Mismo camino autenticado que el resto de los acks: este
                        // corre en un hilo de IO y puede llegar con la sesión
                        // anónima todavía sin abrir. Ver FirebaseDeviceSync.writeCommandAck.
                        com.ejemplo.locksuite.util.FirebaseDeviceSync.writeCommandAck(
                            applicationContext, idToAck, ackCmd,
                            if (error == null) "applied" else "failed",
                            error
                        )
                    }
                    true
                }
                "CHANGE_PIN" -> {
                    val newHash = data["pinHash"]
                    val newSalt = data["pinSalt"]
                    if (!newHash.isNullOrBlank() && !newSalt.isNullOrBlank()) {
                        val isValidBase64 = try {
                            android.util.Base64.decode(newHash, android.util.Base64.NO_WRAP)
                            android.util.Base64.decode(newSalt, android.util.Base64.NO_WRAP)
                            true
                        } catch (e: Exception) {
                            false
                        }
                        if (isValidBase64) {
                            val cmdTs = timestamp.toLongOrNull() ?: 0L
                            com.ejemplo.locksuite.security.PinManager.applyRemotePinHash(
                                context,
                                newHash,
                                newSalt,
                                cmdTs,
                                KEY_PIN_CHANGED_AT
                            )

                            // MED-11: Cerrar sesiones locales activas y resetear intentos fallidos
                            com.ejemplo.locksuite.security.SessionManager.closeSession()
                            com.ejemplo.locksuite.security.PinManager.resetAttempts(context)
                            true
                        } else {
                            commandErrorReason = "pinHash or pinSalt invalid format"
                            false
                        }
                    } else {
                        commandErrorReason = "pinHash or pinSalt empty"
                        false
                    }
                }
                else -> {
                    // ── Registro declarativo de restricciones (2/9/2026) ──
                    // Antes de dar el comando por desconocido, se busca en PolicySpec. Eso
                    // hace que agregar una restricción nueva NO requiera tocar este archivo:
                    // alcanza con sumarla a la lista de mdm/PolicySpec.kt. Es el patrón
                    // FeatureRegistry de A Bloq, y existe justamente para que no vuelva a
                    // pasar que una política quede a medio cablear entre los cinco lugares
                    // que había que tocar a mano.
                    val blockSpec = com.ejemplo.locksuite.mdm.PolicySpec.byBlockCommand(command)
                    val unblockSpec = com.ejemplo.locksuite.mdm.PolicySpec.byUnblockCommand(command)
                    when {
                        blockSpec != null -> {
                            if (!blockSpec.supportedHere) {
                                // Se aplica igual (queda guardada y va a regir si el equipo
                                // se actualiza), pero se dice que no rige HOY. Android
                                // acepta y descarta en silencio una restricción que no
                                // conoce: sin este aviso, el panel mostraría el interruptor
                                // encendido sobre un equipo donde no hace nada.
                                commandErrorReason = "Guardada, pero este equipo (Android API " +
                                    "${android.os.Build.VERSION.SDK_INT}) no soporta " +
                                    "${blockSpec.label}: requiere API ${blockSpec.minSdk}."
                            }
                            policyManager.setExtraRestriction(blockSpec, true)
                        }
                        unblockSpec != null -> policyManager.setExtraRestriction(unblockSpec, false)
                        else -> {
                            commandErrorReason = "Unknown command: $command"
                            false
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            // Throwable y no Exception: un método que no existe en la ROM (NoSuchMethodError) o falta de
            // memoria tiraban abajo el proceso entero, y el panel se quedaba sin respuesta para siempre,
            // porque el comando ya había quedado anotado como procesado.
            e.printStackTrace()
            commandErrorReason = e.message ?: e.toString()
            success = false
            com.ejemplo.locksuite.diag.DiagLog.e("cmd", "Excepción ejecutando $command", e)
        }

        // 6/11/2026 (B.110): si el comando falló, el motivo queda también en el registro de
        // diagnóstico (el ack del panel se pisa con el siguiente comando; esto no).
        if (!success) {
            com.ejemplo.locksuite.diag.DiagLog.e("cmd", "El comando $command falló: ${commandErrorReason ?: "sin motivo"}")
        }

        // Registrar confirmación de ejecución del comando (Command ACK).
        // Pasa por FirebaseDeviceSync.writeCommandAck, que autentica primero: sin
        // eso el ack se perdía justo en el caso normal (proceso recién levantado
        // por el propio FCM, sin sesión anónima todavía). Ver el comentario de esa
        // función — era la causa de "sin confirmación del celular" en el panel.
        com.ejemplo.locksuite.util.FirebaseDeviceSync.writeCommandAck(
            context, commandId, command,
            if (success) "applied" else "failed",
            commandErrorReason
        )

        // Si el comando llegó por FCM, su copia del buzón ya no hace falta. Si llegó
        // por el buzón, la borra el propio drenado (CommandMailbox).
        if (source == Source.FCM && !originalCommandId.isNullOrBlank()) {
            com.ejemplo.locksuite.util.CommandMailbox.removeEntry(context, originalCommandId)
        }

        // Reportar el nuevo estado al panel. 22/9/2026: COALESCIDO. Antes era un
        // syncDeviceInfo() completo POR COMANDO (token FCM, ~80 campos, enumerar
        // TODAS las apps): el carrito de la ficha manda N comandos seguidos y eso
        // eran N sincronizaciones pesadas. requestSync() junta todo lo que pase en
        // unos segundos en UNA sola, que lee el estado al correr.
        if (command != "UNINSTALL_LOCKSUITE") {
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.requestSync(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }


    /**
     * Escribe el ACK de un comando en Firebase. Extraído para poder responderle
     * al panel también cuando el comando se rechaza antes de entrar al `when`
     * (por ejemplo con LockSuite suspendido): sin esto, el panel se quedaba
     * esperando una confirmación que nunca llegaba.
     */
    private fun sendCommandAck(commandId: String?, command: String, success: Boolean, reason: String?) {
        com.ejemplo.locksuite.util.FirebaseDeviceSync.writeCommandAck(
            context, commandId, command, if (success) "applied" else "failed", reason
        )
    }

    /** Ack de un comando que ni siquiera llegó a ejecutarse: no pasó la autenticación. */
    private fun writeRejectionAck(commandId: String, command: String, reason: String) {
        com.ejemplo.locksuite.util.FirebaseDeviceSync.writeCommandAck(
            context, commandId, command, "rejected", reason
        )
    }

    /**
     * ¿El timestamp del comando está fuera de la ventana aceptable?
     *
     * ⚠️ 2/9/2026 — POR QUÉ ESTO YA NO ES `abs(now - t) > 5 min`.
     *
     * El timestamp lo pone la Cloud Function, con el reloj de Google. La comparación se
     * hacía contra `System.currentTimeMillis()`, que es el reloj de PARED DEL CELULAR.
     * En un equipo kosher sin SIM, sin hora de red, o después de quedarse sin batería, ese
     * reloj puede estar corrido horas o días — y entonces **TODOS los comandos del panel
     * se rechazan**, en silencio, para siempre. El equipo aparece en línea, el panel dice
     * "enviado", y no pasa nada. Es una de las causas de "no puedo controlarlo desde la
     * web", y es la más difícil de sospechar porque nada apunta al reloj.
     *
     * La protección contra repetición NO depende de este chequeo: la dan
     * `commandId` + `isReplay()` (registro de ids ya procesados) y, desde ahora, un piso
     * MONOTÓNICO — se recuerda el timestamp más alto aceptado y se rechaza cualquiera
     * muy anterior. Eso no necesita que el reloj del equipo esté bien, solo que el del
     * servidor avance, que es lo único que un atacante no puede retroceder.
     *
     * El chequeo absoluto se conserva, pero con ventana amplia (24 h) y solo cuando el
     * reloj del equipo es creíble. Si el reloj está claramente mal (anterior a 2024), se
     * omite: mejor obedecer con el reloj roto que quedar inadministrable.
     */
    private fun temporalRejection(data: Map<String, String>, timestamp: String, source: Source): String? {
        val timeMs = timestamp.toLongOrNull() ?: return "INVALID_TIMESTAMP"
        val rawExpires = data["expiresAt"]
        val expiresPresent = !rawExpires.isNullOrBlank()
        val expiresAtMs = if (expiresPresent) rawExpires!!.toLongOrNull() else null
        val expiresMalformed = expiresPresent && expiresAtMs == null

        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getEncryptedPrefs(context)
        val lastAccepted = prefs.getLong(KEY_LAST_CMD_TIMESTAMP, 0L)
        val pinChangedAt = prefs.getLong(KEY_PIN_CHANGED_AT, 0L)

        return checkCommandTemporalValidity(
            source = source,
            timeMs = timeMs,
            expiresAtMs = expiresAtMs,
            expiresAtMalformed = expiresMalformed,
            nowMs = System.currentTimeMillis(),
            lastAcceptedMs = lastAccepted,
            pinChangedAtMs = pinChangedAt
        )
    }

    private fun verifyFcmSignature(data: Map<String, String>, timestamp: String, signature: String): Boolean {
        return try {
            // La ventana temporal se mira DESPUÉS de la firma, en temporalRejection().
            val secret = com.ejemplo.locksuite.util.FirebaseDeviceSync.getOrCreateCommandSecret(context)
            val mac = Mac.getInstance("HmacSHA256")
            val secretKey = SecretKeySpec(secret.toByteArray(), "HmacSHA256")
            mac.init(secretKey)
            
            val message = data
                .filterKeys { it != "signature" }
                .toSortedMap()
                .entries
                .joinToString("\n") { (key, value) -> "$key=$value" }
            val expectedBytes = mac.doFinal(message.toByteArray())
            val expectedSig = Base64.encodeToString(expectedBytes, Base64.NO_WRAP)

            MessageDigest.isEqual(expectedSig.toByteArray(), signature.toByteArray())
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun isReplay(commandId: String): Boolean = synchronized(replayLock) {
        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getEncryptedPrefs(context)
        val processed = prefs.getStringSet("processed_command_ids", emptySet()) ?: emptySet()
        processed.any { it.substringBeforeLast(':', "") == commandId }
    }

    /**
     * Registra el comando ya procesado junto a su timestamp de recepción y purga por
     * antigüedad real, no por conteo. Antes se guardaba un Set<String> de solo
     * commandId y se purgaba "el primero" (processed.first()) al pasar de 100
     * elementos — pero un Set recuperado de SharedPreferences NO garantiza orden de
     * inserción, así que podía borrar un comando recién procesado en vez de uno
     * viejo, reabriendo brevemente su ventana de repetición.
     */
    private fun recordCommand(commandId: String, timestampMs: Long) = synchronized(replayLock) {
        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getEncryptedPrefs(context)
        val lastAccepted = prefs.getLong(KEY_LAST_CMD_TIMESTAMP, 0L)
        val now = System.currentTimeMillis()
        // 22/9/2026: 35 DÍAS (antes 10 min). Con el buzón de comandos un mismo comando
        // puede llegar dos veces —por FCM y por el buzón— con horas o días de diferencia,
        // y el registro de ids ya procesados es lo que evita aplicarlo dos veces. Se
        // topea en MAX_PROCESSED_IDS (los más nuevos) para que no crezca sin límite.
        val maxAgeMs = 35L * 24 * 60 * 60 * 1000
        val processed = (prefs.getStringSet("processed_command_ids", emptySet()) ?: emptySet())
            .mapNotNull { entry ->
                val id = entry.substringBeforeLast(':', "")
                val ts = entry.substringAfterLast(':', "").toLongOrNull()
                if (id.isEmpty() || ts == null) null else id to ts
            }
            .filter { (_, ts) -> now - ts < maxAgeMs }
            .map { (id, ts) -> "$id:$ts" }
            .toMutableSet()
        processed.add("$commandId:$now")
        val acotado = if (processed.size <= MAX_PROCESSED_IDS) processed else processed
            .sortedByDescending { it.substringAfterLast(':', "0").toLongOrNull() ?: 0L }
            .take(MAX_PROCESSED_IDS)
            .toMutableSet()
        val editor = prefs.edit().putStringSet("processed_command_ids", acotado)
        if (timestampMs > lastAccepted) {
            editor.putLong(KEY_LAST_CMD_TIMESTAMP, timestampMs)
        }
        editor.commit()
    }

    private fun setStealthMode(enabled: Boolean): Boolean {
        val aliasComponent = ComponentName(context, "com.ejemplo.locksuite.LauncherAlias")
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        return try {
            packageManager.setComponentEnabledSetting(
                aliasComponent,
                state,
                PackageManager.DONT_KILL_APP
            )
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
