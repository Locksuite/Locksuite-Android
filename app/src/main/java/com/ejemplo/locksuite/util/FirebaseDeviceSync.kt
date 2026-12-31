package com.ejemplo.locksuite.util

// FirebaseDeviceSync.kt — CORREGIDO
//
// Cambios respecto al original que mandaste (todo lo demás es idéntico,
// línea por línea, para que el diff sea mínimo):
//
//   1) syncDeviceInfo(): la rama "else" del fetch del token (cuando
//      task.isSuccessful es false) no existía. Si Play Services está
//      desactualizado/restringido — típico en un celular kosher bloqueado —
//      el token nunca se genera y esto quedaba en silencio absoluto, para
//      siempre, build tras build. Ahora loguea la excepción real y además
//      escribe un campo "fcmTokenError" en la DB (raíz + info) para que
//      puedas ver la causa sin conectar el celular por USB.
//
//   2) syncToken() y writeFields(): sus updateChildren() no tenían
//      addOnFailureListener. El try/catch de Kotlin NO atrapa fallos
//      asincrónicos de Firebase (ej. permission-denied de las reglas) —
//      solo excepciones lanzadas de forma síncrona. Sin esto, un rechazo
//      de las reglas de seguridad también sería silencioso.

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import com.ejemplo.locksuite.mdm.PinCloudSyncPolicy
import com.ejemplo.locksuite.mdm.PinCloudSyncPolicy.CloudFlag
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.mdm.UpdateStepLog
import com.ejemplo.locksuite.security.PinManager
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import java.security.SecureRandom

object FirebaseDeviceSync {

    private const val COMMAND_SECRET_KEY = "command_auth_secret"
    private const val APPS_SYNC_FORCE_MS = 12 * 60 * 60_000L

    @Volatile private var consecutiveFcmFailures = 0
    @Volatile private var lastSyncedAppsHash: String? = null
    @Volatile private var lastSyncedAppsAtMs: Long = 0L
    @Volatile private var legacyAppsCleared = false
    @Volatile private var lastExitInfoTimestamp: Long = -1L
    @Volatile private var lastExitInfoMap: Map<String, Any>? = null
    @Volatile private var lastPushedSecretFingerprint: String? = null
    private val whitelistCallbackExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "LockSuiteWhitelistCb").apply { isDaemon = true }
    }
    private val syncCallbackExecutor = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "LockSuiteFbCb").apply { isDaemon = true }
    }
    private val commandSecretLock = Any()
    @Volatile private var cachedCommandSecret: String? = null

    fun invalidateCommandSecretCache() {
        cachedCommandSecret = null
    }

    fun isSyncBlocked(context: Context): Boolean {
        val ctx = context.applicationContext
        if (!com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(ctx)) return true
        if (com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) return true
        return try {
            PrefsHelper.getMdmPrefs(ctx).getBoolean("locksuite_purged", false)
        } catch (_: Exception) {
            true
        }
    }

    fun cancelPendingSync() {
        syncPending.set(false)
        try {
            syncHandler.removeCallbacksAndMessages(null)
        } catch (_: Exception) { }
    }

    fun invalidateAppsSyncCache() {
        lastSyncedAppsHash = null
        lastSyncedAppsAtMs = 0L
        legacyAppsCleared = false
    }

    /**
     * Credencial aleatoria por dispositivo para autenticar comandos FCM. No se
     * incluye en la APK y queda protegida por el almacén cifrado local.
     */
    fun getOrCreateCommandSecret(context: Context): String {
        cachedCommandSecret?.let { return it }
        return synchronized(commandSecretLock) {
            cachedCommandSecret?.let { return@synchronized it }
            val prefs = PrefsHelper.getEncryptedPrefs(context)
            prefs.getString(COMMAND_SECRET_KEY, null)?.let {
                cachedCommandSecret = it
                return@synchronized it
            }
            val entropy = ByteArray(32)
            SecureRandom().nextBytes(entropy)
            Base64.encodeToString(entropy, Base64.NO_WRAP).also { secret ->
                prefs.edit().putString(COMMAND_SECRET_KEY, secret).commit()
                cachedCommandSecret = secret
            }
        }
    }

    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)

    // ─────────────────────────────────────────────────────────────────────────
    // ¿ESTE EQUIPO TIENE FCM?  (26/10/2026, B.95)
    //
    // Se anota en preferencias el resultado de pedirle el token a FCM. Lo usa el buzón de
    // comandos para decidir si tiene que escucharse en vivo (ver CommandMailbox): un
    // equipo sin FCM no tiene otra forma de enterarse a tiempo de un comando del panel.
    // ─────────────────────────────────────────────────────────────────────────
    private const val KEY_FCM_OK = "fcm_token_ok"
    private const val KEY_FCM_REASON = "fcm_token_reason"

    /** true = tiene token de FCM; false = no lo pudo conseguir; null = todavía no se sabe. */
    fun fcmAvailable(context: Context): Boolean? {
        val prefs = PrefsHelper.getMdmPrefs(context)
        return if (prefs.contains(KEY_FCM_OK)) prefs.getBoolean(KEY_FCM_OK, false) else null
    }

    fun markFcmState(context: Context, ok: Boolean, reason: String?) {
        try {
            PrefsHelper.getMdmPrefs(context).edit()
                .putBoolean(KEY_FCM_OK, ok)
                .putString(KEY_FCM_REASON, reason ?: "")
                .putLong("fcm_token_checked_at", System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Escribe campos sueltos de diagnóstico en `devices/<id>` (solo en la raíz, sin la
     * copia en `info/` ni el `lastSeen` de [writeFields]: son datos para mirar, no estado
     * que el resto del panel lea). Un valor null borra el campo.
     */
    fun reportFields(context: Context, fields: Map<String, Any?>) {
        val ctx = context.applicationContext
        withAuth {
            try {
                FirebaseDatabase.getInstance()
                    .getReference("devices/${deviceId(ctx)}")
                    .updateChildren(fields)
                    .addOnFailureListener { e ->
                        android.util.Log.w("FirebaseDeviceSync", "reportFields: ${e.message}")
                    }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun syncToken(context: Context, token: String) {
        if (isSyncBlocked(context)) return
        // 19/11/2026 (B.125, T5): el cambio de estado «mal → bien» también se anota, una vez.
        val estabaMal = fcmAvailable(context) == false
        markFcmState(context, true, null)
        if (estabaMal) {
            com.ejemplo.locksuite.diag.DiagLog.i("fcm", "El token FCM volvió a obtenerse")
        }
        withAuth {
            val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
            val ref = FirebaseDatabase.getInstance().getReference("devices/${deviceId(context)}")
            val payload = mutableMapOf<String, Any?>(
                "fcmToken" to token,
                "info/fcmToken" to token,
                "lastSeen" to ServerValue.TIMESTAMP,
                "info/lastSeen" to ServerValue.TIMESTAMP,
                // 26/10/2026: con token, el error viejo de FCM ya no es cierto. Antes
                // quedaba pegado para siempre en la base (nadie lo borraba), y ahora que
                // el panel lo muestra, mentiría.
                "fcmTokenError" to null,
                "info/fcmTokenError" to null
            )
            if (authUid.isNotEmpty()) {
                payload["ownerUid"] = authUid
                payload["info/ownerUid"] = authUid
            }
            ref.updateChildren(payload).addOnFailureListener { it.printStackTrace() }
        }
    }

    internal data class NetworkSnapshot(
        val transport: String,
        val validated: Boolean,
        val cellularPresent: Boolean
    )

    internal fun currentNetworkSnapshot(context: Context): NetworkSnapshot {
        return try {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
                ?: return NetworkSnapshot("Desconocida", validated = false, cellularPresent = false)
            var activePhysicalCaps: android.net.NetworkCapabilities? = null
            cm.activeNetwork?.let { active ->
                val caps = cm.getNetworkCapabilities(active)
                if (caps != null && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    activePhysicalCaps = caps
                }
            }
            var fallbackCaps: android.net.NetworkCapabilities? = null
            var cellularPresent = false
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    cellularPresent = true
                }
                if (fallbackCaps == null ||
                    (!fallbackCaps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                ) {
                    fallbackCaps = caps
                }
            }
            val chosen = activePhysicalCaps ?: fallbackCaps
            if (chosen == null) {
                NetworkSnapshot("Sin red", validated = false, cellularPresent = cellularPresent)
            } else {
                val transport = NetworkForwarder.transportLabelForCaps(chosen)
                val validated = chosen.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                NetworkSnapshot(transport, validated, cellularPresent || transport == "Datos móviles")
            }
        } catch (_: Exception) {
            NetworkSnapshot("Desconocida", validated = false, cellularPresent = false)
        }
    }

    /**
     * Escribe únicamente el timestamp de lastSeen (y el transporte de red actual).
     * Llamar al arrancar la app para aparecer "En línea" en el panel web de forma
     * casi instantánea, sin esperar a que se complete la sincronización completa.
     */
    fun syncLastSeenOnly(context: Context) {
        if (isSyncBlocked(context)) return
        withAuth {
            val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
            val ref = FirebaseDatabase.getInstance().getReference("devices/${deviceId(context)}")
            val netSnap = currentNetworkSnapshot(context)
            val payload = mutableMapOf<String, Any>(
                "lastSeen" to ServerValue.TIMESTAMP,
                "info/lastSeen" to ServerValue.TIMESTAMP,
                "networkTransport" to netSnap.transport,
                "info/networkTransport" to netSnap.transport,
                "networkValidated" to netSnap.validated,
                "info/networkValidated" to netSnap.validated,
                "cellularDataConnected" to netSnap.cellularPresent,
                "info/cellularDataConnected" to netSnap.cellularPresent
            )
            if (authUid.isNotEmpty()) {
                payload["ownerUid"] = authUid
                payload["info/ownerUid"] = authUid
            }
            ref.updateChildren(payload)
                .addOnSuccessListener {
                    // 22/9/2026: si este equipo había pedido re-vinculación y el latido
                    // vuelve a pasar, es que un administrador lo aprobó. Se sincroniza YA
                    // —eso publica el secreto de comandos nuevo— en vez de esperar la
                    // vuelta horaria del Worker: sin secreto, la Function rechaza todo
                    // comando (412) y el panel no podía mandarle nada durante hasta una hora.
                    try {
                        val p = PrefsHelper.getMdmPrefs(context)
                        if (p.getLong("rebind_requested_at", 0L) > 0L) {
                            p.edit().remove("rebind_requested_at").apply()
                            requestSync(context)
                        }
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }
                    // 1/11/2026 (B.104): el latido pasó, o sea que hay sesión y el nodo es de este uid
                    // —el mejor momento para publicar el PIN si todavía no está confirmado—. En el
                    // hilo de sincronización y no acá: este oyente corre en el hilo principal y
                    // `ensurePinPublished` lee las prefs cifradas.
                    try {
                        syncHandler.post { ensurePinPublished(context) }
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }
                    // 6/11/2026 (B.110): el latido pasó, o sea que hay sesión y red: es el momento de
                    // subir el registro de diagnóstico si la política lo permite (casi siempre
                    // contesta «nada que subir» sin tocar disco ni red). Ver diag/DiagUploader.kt.
                    try {
                        syncHandler.post { com.ejemplo.locksuite.diag.DiagUploader.flushIfDue(context) }
                    } catch (ex: Exception) {
                        ex.printStackTrace()
                    }
                }
                .addOnFailureListener { e ->
                    e.printStackTrace()
                    // 22/9/2026: con las reglas nuevas, un equipo cuyo uid anónimo cambió
                    // (reinstalar la app, borrar datos) ya NO puede escribir su nodo — antes
                    // cualquiera podía, y eso era el agujero. Acá se detecta y se le pide al
                    // panel que lo re-vincule. Ver requestRebind().
                    if (isPermissionDenied(e)) requestRebind(context)
                }
        }
    }

    /** ¿La escritura la rechazaron las reglas de seguridad? */
    private fun isPermissionDenied(e: Exception): Boolean {
        val msg = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return msg.contains("permission", ignoreCase = true) &&
            (msg.contains("denied", ignoreCase = true) || msg.contains("denegad", ignoreCase = true))
    }

    /**
     * PEDIDO DE RE-VINCULACIÓN  (22/9/2026)
     *
     * Las reglas nuevas atan el nodo `devices/<id>` al uid anónimo que lo creó
     * (`ownerUid`). Antes cualquier sesión anónima podía reescribir ese campo con su
     * propio uid y adueñarse del nodo de CUALQUIER equipo —cambiarle el token de FCM,
     * el PIN, el secreto de comandos—; ahora no. La contracara: si el propio equipo
     * cambia de uid (reinstalar LockSuite o borrarle los datos), deja de poder escribir.
     *
     * Para eso existe `deviceClaims/<id>/<uid>`: lo único que un uid nuevo puede
     * escribir es un pedido A SU NOMBRE para un equipo que ya existe. El panel lo
     * muestra ("este celular se reinstaló y pide volver a vincularse") y un
     * administrador lo aprueba de un toque, que pasa el `ownerUid` al uid nuevo y borra
     * el secreto de comandos viejo para que el equipo publique el suyo.
     *
     * Se pide como mucho una vez cada 30 minutos: el latido falla cada pocos minutos
     * mientras nadie apruebe, y no tiene sentido reescribir el mismo pedido cada vez.
     */
    fun requestRebind(context: Context) {
        try {
            val ctx = context.applicationContext
            val prefs = PrefsHelper.getMdmPrefs(ctx)
            val now = System.currentTimeMillis()
            val last = prefs.getLong("rebind_requested_at", 0L)
            if (last > 0L && now - last in 0..(30 * 60 * 1000L)) return
            prefs.edit().putLong("rebind_requested_at", now).apply()
            withAuth {
                val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@withAuth
                val versionName = try {
                    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
                } catch (e: Exception) { "" }
                val claim = mutableMapOf<String, Any>(
                    "at" to ServerValue.TIMESTAMP,
                    "model" to "${Build.MANUFACTURER} ${Build.MODEL}".take(120),
                    "versionName" to versionName.take(40)
                )
                val localName = prefs.getString("device_name", "") ?: ""
                if (localName.isNotBlank()) claim["deviceName"] = localName.take(120)
                FirebaseDatabase.getInstance()
                    .getReference("deviceClaims/${deviceId(ctx)}/$uid")
                    .setValue(claim)
                    .addOnSuccessListener {
                        android.util.Log.w("FirebaseDeviceSync", "Equipo sin permiso sobre su nodo: pedido de re-vinculación enviado al panel.")
                    }
                    .addOnFailureListener { it.printStackTrace() }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Publica el estado del flujo de actualización por Play Store para que el
     * panel pueda mostrarlo en vivo (y ofrecer el botón de cancelar) sin tener
     * que sincronizar el dispositivo entero en cada cambio de etapa.
     */
    /**
     * Escribe el ACK de un comando FCM.
     *
     * ⚠️ POR QUÉ ESTO VIVE ACÁ Y NO EN `LockSuiteFirebaseService` (3/9/2026).
     *
     * Los tres escritores de ack del servicio FCM llamaban a
     * `FirebaseDatabase.getInstance().reference...setValue()` **directo, sin pasar
     * por `withAuth`**. Las reglas de `devices/$id` exigen `auth != null`, así que
     * cuando el comando llegaba con el proceso recién levantado por FCM —o sea el
     * caso NORMAL: el equipo estaba dormido y el mensaje lo despertó— la sesión
     * anónima todavía no existía y la escritura se rechazaba por permisos. Encima
     * el fallo era mudo: una de las dos escrituras no tenía `addOnFailureListener`
     * y la otra lo tenía vacío.
     *
     * Desde el panel eso se veía como **"✓ Comando enviado (sin confirmación del
     * celular)"** a los 10 segundos, que es indistinguible de un equipo apagado —
     * y es, textual, el "mando actualizar desde la web y no pasa nada" que reportó
     * el dueño. El comando podía haberse aplicado perfectamente en el celular: lo
     * que no llegaba era la respuesta.
     *
     * `withAuth` hace la sesión anónima primero y recién después escribe. Es el
     * mismo camino que usa todo el resto del archivo; los acks eran la excepción.
     */
    fun writeCommandAck(
        context: Context,
        commandId: String?,
        command: String,
        status: String,
        reason: String?
    ) {
        if (commandId.isNullOrBlank()) return
        val ctx = context.applicationContext
        withAuth {
            try {
                val ackData = mutableMapOf<String, Any>(
                    "status" to status,
                    "command" to command,
                    "timestamp" to ServerValue.TIMESTAMP
                )
                if (!reason.isNullOrBlank()) ackData["reason"] = reason
                val base = FirebaseDatabase.getInstance().reference
                val id = deviceId(ctx)
                base.child("devices/$id/commandAcks/$commandId").setValue(ackData)
                    .addOnFailureListener { e ->
                        android.util.Log.e(
                            "FirebaseDeviceSync",
                            "No se pudo escribir el ack de $command ($status): ${e.message}", e
                        )
                    }
                base.child("devices/$id/info/commandAcks/$commandId").setValue(ackData)
                    .addOnFailureListener { }
            } catch (e: Exception) {
                android.util.Log.e("FirebaseDeviceSync", "Error armando el ack de $command: ${e.message}", e)
            }
        }
    }

    /** El último registro paso a paso que se subió (B.97): se sube solo cuando cambia. */
    @Volatile private var lastStepsSent: String? = null

    fun syncUpdateFlow(context: Context) {
        val prefs = PrefsHelper.getMdmPrefs(context)
        // B.97: "en curso" = hay un flujo abierto, por el camino que sea. Antes exigía
        // además `mdm_install_in_progress`, que la ruta de la Tienda no prende mientras
        // baja: el panel la habría mostrado como terminada.
        val running = UpdateFlowManager.hasOpenFlow(context)
        val stage = prefs.getString(UpdateFlowManager.KEY_STAGE, UpdateFlowManager.STAGE_IDLE)
            ?: UpdateFlowManager.STAGE_IDLE
        val detail = prefs.getString(UpdateFlowManager.KEY_DETAIL, null)
        val pkg = prefs.getString(UpdateFlowManager.KEY_PKG, "") ?: ""
        val stepsRaw = prefs.getString(UpdateFlowManager.KEY_STEPS, "") ?: ""
        val baseVc = prefs.getLong(UpdateFlowManager.KEY_BASE_VERSION, -1L)
        val baseVn = prefs.getString(UpdateFlowManager.KEY_BASE_VERSION_NAME, "") ?: ""

        withAuth {
            val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
            val ref = FirebaseDatabase.getInstance().getReference("devices/${deviceId(context)}")
            val flow = mapOf(
                "running" to running,
                "packageName" to pkg,
                "stage" to stage,
                "statusText" to UpdateFlowManager.stageLabel(stage, detail, UpdateFlowManager.isInstallMode(context)),
                "source" to (prefs.getString(UpdateFlowManager.KEY_SOURCE, "") ?: ""),
                "cancelable" to prefs.getBoolean(UpdateFlowManager.KEY_CANCELABLE, true),
                "startedAt" to prefs.getLong(UpdateFlowManager.KEY_STARTED_AT, 0L),
                "lastResult" to (prefs.getString(UpdateFlowManager.KEY_LAST_RESULT, "") ?: ""),
                "lastResultPackage" to (prefs.getString(UpdateFlowManager.KEY_LAST_RESULT_PKG, "") ?: ""),
                "lastResultAt" to prefs.getLong(UpdateFlowManager.KEY_LAST_RESULT_AT, 0L),
                "debugLabels" to (prefs.getString(UpdateFlowManager.KEY_DEBUG_LABELS, "") ?: ""),
                // 3/9/2026: sin estos dos campos, un fracaso de actualizacion se
                // veia en el panel como "ERROR" a secas. El motivo es lo unico que
                // convierte eso en algo accionable ("faltan 180 MB"), y el espacio
                // libre permite ver el problema ANTES de mandar la actualizacion.
                "lastResultReason" to (prefs.getString(UpdateFlowManager.KEY_LAST_RESULT_REASON, "") ?: ""),
                "freeSpaceMb" to UpdateFlowManager.freeSpaceMb(context),
                // ── 26/10/2026 (B.97): el proceso entero a la vista ──
                // Por qué camino va (Google Play / Tienda), por qué, cuánto lleva bajado,
                // quién instaló la app, de qué versión a qué versión, y si el flujo está
                // esperando que desbloqueen el celular.
                "route" to (prefs.getString(UpdateFlowManager.KEY_ROUTE, "") ?: ""),
                "routePref" to (prefs.getString(UpdateFlowManager.KEY_ROUTE_PREF, "") ?: ""),
                "routeWhy" to (prefs.getString(UpdateFlowManager.KEY_ROUTE_WHY, "") ?: ""),
                "progress" to prefs.getInt(UpdateFlowManager.KEY_PROGRESS, -1),
                "installer" to (prefs.getString(UpdateFlowManager.KEY_INSTALLER, "") ?: ""),
                "versionBefore" to (if (baseVc >= 0L) "$baseVn ($baseVc)" else baseVn),
                "versionAfter" to (prefs.getString(UpdateFlowManager.KEY_VERSION_AFTER, "") ?: ""),
                "keyguardLocked" to (running && UpdateFlowManager.isKeyguardLocked(context)),
                "stepsCount" to UpdateStepLog.decode(stepsRaw).size,
                // ── 29/10/2026 (B.101): el mismo flujo también instala (Tienda Play) ──
                // "update" o "install". Sin esto el panel diría "Actualizando Waze" de una
                // instalación, y "Actualización: éxito" de la última.
                "mode" to (prefs.getString(UpdateFlowManager.KEY_MODE, UpdateFlowManager.MODE_UPDATE)
                    ?: UpdateFlowManager.MODE_UPDATE),
                "lastMode" to (prefs.getString(UpdateFlowManager.KEY_LAST_MODE, UpdateFlowManager.MODE_UPDATE)
                    ?: UpdateFlowManager.MODE_UPDATE)
            )
            val payload = mutableMapOf<String, Any>(
                "updateFlow" to flow,
                "info/updateFlow" to flow,
                "lastSeen" to ServerValue.TIMESTAMP
            )
            // El registro paso a paso va en su propio nodo y SOLO cuando cambia: son hasta
            // 40 líneas, y el resto del estado se sube cada 1,5 s mientras dura el flujo.
            // Va una sola vez (sin la copia en info/), que es donde lo lee la ficha.
            if (stepsRaw != lastStepsSent) {
                payload["updateFlowSteps"] = UpdateStepLog.decode(stepsRaw).map { st ->
                    mapOf("t" to st.at, "k" to st.kind, "m" to st.msg)
                }
                lastStepsSent = stepsRaw
            }
            if (authUid.isNotEmpty()) payload["ownerUid"] = authUid
            ref.updateChildren(payload).addOnFailureListener {
                // Si no se pudo subir, la próxima vez se vuelve a mandar el registro.
                lastStepsSent = null
                it.printStackTrace()
            }
        }
    }

    /**
     * Sincroniza el código de recuperación de emergencia EN TEXTO PLANO a
     * deviceSecrets/{id}/recoveryCode. Solo lectura para admins autorizados
     * (ver database.rules.json) — el dispositivo verifica localmente contra
     * el hash+salt, nunca contra este valor en texto plano.
     */
    fun syncRecoveryCode(context: Context, plaintextCode: String) {
        withAuth {
            val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
            val secretsRef = FirebaseDatabase.getInstance().getReference("deviceSecrets/${deviceId(context)}")
            val payload = mutableMapOf<String, Any>(
                "recoveryCode" to plaintextCode
            )
            if (authUid.isNotEmpty()) {
                payload["ownerUid"] = authUid
            }
            secretsRef.updateChildren(payload).addOnFailureListener { it.printStackTrace() }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────────────────
    // PUBLICACIÓN DEL PIN DE ADMINISTRADOR  (1/11/2026, B.104)
    //
    // El panel no conoce el PIN de ningún celular. Para cada comando, la Cloud Function
    // (`verifyDevicePin`) compara el PIN que escribe el administrador contra el verificador
    // `deviceSecrets/<id>/{pinHash,pinSalt}`, y ese verificador lo escribe el CELULAR. Si no
    // está, contesta `DEVICE_PIN_NOT_ENROLLED` y el panel dice "este dispositivo no tiene un
    // PIN de administrador configurado", aunque el celular lo tenga y funcione.
    //
    // ⚠️ POR QUÉ EL PIN "NO LLEGABA" CON UN CELULAR NUEVO. Hasta B.104 el verificador se
    // escribía UNA sola vez, en el instante de elegir el PIN, sin esperar confirmación del
    // servidor y sin volver a intentarlo jamás. Cualquier cosa que hiciera caer esa única
    // escritura dejaba al celular convencido de que estaba todo bien (su PIN local anda) y a
    // la nube sin verificador, para siempre:
    //   • el celular nuevo todavía sin internet, o sin la sesión anónima abierta (la escritura
    //     salía sin usuario y las reglas la rechazaban: solo se imprimía un stack trace);
    //   • varias sesiones anónimas abiertas a la vez al arrancar (ver SignInGate), con lo que
    //     el nodo `devices/<id>` quedaba a nombre de un uid y el PIN se escribía con otro;
    //   • el PIN elegido antes de que el latido reclamara `devices/<id>/ownerUid`;
    //   • un "Eliminar del panel", que borra `deviceSecrets/<id>` entero y no le avisa al celular;
    //   • reinstalar LockSuite, que cambia el uid hasta que el panel aprueba la re-vinculación.
    // Lo único que lo arreglaba era volver a elegir el PIN a mano, que dispara otra escritura.
    //
    // Ahora: (1) se anota qué credenciales CONFIRMÓ el servidor; (2) lo no confirmado se
    // reintenta solo, con espera creciente, en cada latido y en cada sincronización; (3) la
    // bandera pública `hasPinConfigured` se escribe recién DESPUÉS de la confirmación, así el
    // panel nunca dice "tiene PIN" cuando la Function va a contestar que no; (4) cada tanto se
    // mira esa bandera: si el panel borró el equipo, se vuelve a publicar. Las decisiones viven
    // en `PinCloudSyncPolicy` (puro, con pruebas). La Cloud Function y las reglas no cambian.
    // ──────────────────────────────────────────────────────────────────────────────────────

    private val pinPublishLock = Any()
    // Todo lo que sigue se toca solo adentro de pinPublishLock, salvo lo marcado @Volatile.
    private var pinPublishInFlight = false
    private var pinPublishStartedMs = 0L
    private var pinPublishKey = ""
    private var pinPublishGen = 0
    @Volatile private var pinPublishLastAttemptMs = 0L
    @Volatile private var pinPublishFailures = 0
    @Volatile private var pinCloudCheckLastMs = 0L

    /**
     * Primer intento inmediato, justo al elegir o cambiar el PIN en el celular
     * (`PinManager.saveAdminPin`). Si falla, [ensurePinPublished] lo reintenta solo.
     */
    fun syncPinCredentials(context: Context, pinHash: String, pinSalt: String) {
        val ctx = context.applicationContext
        // El código de recuperación viaja en la misma publicación (ver PinManager.saveAdminPin,
        // que lo genera antes). Se lee de donde vive, no se recibe: así el primer intento y los
        // reintentos publican exactamente lo mismo.
        val recovery = try {
            PinManager.credentialsForSync(ctx)?.recoveryCode
        } catch (e: Exception) {
            null
        }
        publishPinCredentials(ctx, PinManager.PublishableCredentials(pinHash, pinSalt, recovery))
    }

    /**
     * Se asegura de que la nube tenga el verificador del PIN de ESTE equipo. Barato de llamar
     * seguido (cada latido, cada sincronización): sin PIN en el equipo, o con todo confirmado,
     * no escribe nada.
     *
     * @param force salta la espera entre reintentos (se usa al elegir un PIN nuevo).
     */
    fun ensurePinPublished(context: Context, force: Boolean = false) {
        try {
            val ctx = context.applicationContext
            val creds = PinManager.credentialsForSync(ctx) ?: return
            val now = System.currentTimeMillis()
            if (PinCloudSyncPolicy.needsPublish(creds.key(), PinManager.cloudAckedKey(ctx), CloudFlag.UNKNOWN)) {
                if (force || PinCloudSyncPolicy.mayAttempt(now, pinPublishLastAttemptMs, pinPublishFailures)) {
                    publishPinCredentials(ctx, creds)
                }
                return
            }
            // Todo figura confirmado. De vez en cuando se comprueba que la nube lo siga sabiendo.
            if (PinCloudSyncPolicy.shouldCheckCloudFlag(now, pinCloudCheckLastMs)) {
                pinCloudCheckLastMs = now
                checkCloudPinFlag(ctx)
            }
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "ensurePinPublished: ${e.message}")
        }
    }

    /** Lee `devices/<id>/hasPinConfigured`; si la nube no lo tiene (p. ej. "Eliminar del panel"), vuelve a publicar. */
    private fun checkCloudPinFlag(ctx: Context) {
        withAuth {
            try {
                if (FirebaseAuth.getInstance().currentUser == null) return@withAuth
                FirebaseDatabase.getInstance()
                    .getReference("devices/${deviceId(ctx)}/hasPinConfigured")
                    .get()
                    .addOnCompleteListener { task ->
                        try {
                            // Sin poder leer (sin red, sin permiso) no se decide nada: manda la confirmación.
                            if (!task.isSuccessful) return@addOnCompleteListener
                            val flag = if (task.result?.value == true) CloudFlag.PRESENT else CloudFlag.ABSENT
                            val creds = PinManager.credentialsForSync(ctx) ?: return@addOnCompleteListener
                            if (PinCloudSyncPolicy.needsPublish(creds.key(), PinManager.cloudAckedKey(ctx), flag)) {
                                android.util.Log.w(
                                    "FirebaseDeviceSync",
                                    "La nube no tiene registrado el PIN de este equipo (¿lo eliminaron del panel?): se vuelve a publicar."
                                )
                                publishPinCredentials(ctx, creds)
                            }
                        } catch (e: Exception) {
                            android.util.Log.w("FirebaseDeviceSync", "checkCloudPinFlag: ${e.message}")
                        }
                    }
            } catch (e: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "checkCloudPinFlag: ${e.message}")
            }
        }
    }

    /**
     * Publica el verificador (y el código de recuperación) en tres escrituras ENCADENADAS, cada una
     * recién cuando el servidor confirmó la anterior:
     *
     *   0. `devices/<id>/ownerUid`: el equipo reclama su nodo. Las reglas dejan escribir
     *      `deviceSecrets/<id>` solo si `devices/<id>` es de este uid (o no existe todavía), así
     *      que esto cierra la carrera con el latido del arranque. Si el nodo es de OTRO uid
     *      (reinstalación) se pide la re-vinculación al panel, igual que hace el latido.
     *   1. `deviceSecrets/<id>/{pinHash,pinSalt,recoveryCode,ownerUid}`.
     *   2. `devices/<id>/hasPinConfigured` (la bandera que lee el panel).
     * Con la confirmación de la 2 se anota en el equipo que esas credenciales quedaron publicadas.
     *
     * El secreto de comandos va en su PROPIA escritura (`pushCommandSecret`), nunca en esta: un
     * `updateChildren` es atómico y la regla de `commandSecret` rechaza el cambio una vez que el
     * valor existe (2/9/2026: eso se llevaba puesto también el PIN y el panel seguía viendo el
     * viejo).
     */
    private fun publishPinCredentials(ctx: Context, creds: PinManager.PublishableCredentials) {
        val key = creds.key()
        val now = System.currentTimeMillis()
        val gen: Int = synchronized(pinPublishLock) {
            if (!PinCloudSyncPolicy.mayStartPublish(pinPublishInFlight, key == pinPublishKey, now, pinPublishStartedMs)) {
                return
            }
            pinPublishInFlight = true
            pinPublishStartedMs = now
            pinPublishKey = key
            pinPublishLastAttemptMs = now
            ++pinPublishGen
        }
        try {
            withAuth {
                try {
                    val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
                    if (uid.isEmpty()) {
                        pinPublishEnd(ctx, gen, false, "sesión anónima", null)
                        return@withAuth
                    }
                    val id = deviceId(ctx)
                    val db = FirebaseDatabase.getInstance()
                    val claim = mapOf<String, Any>("ownerUid" to uid, "info/ownerUid" to uid)
                    db.getReference("devices/$id").updateChildren(claim)
                        .addOnFailureListener { e ->
                            if (isPermissionDenied(e)) requestRebind(ctx)
                            pinPublishEnd(ctx, gen, false, "nodo del equipo", e)
                        }
                        .addOnSuccessListener {
                            if (!pinPublishIsCurrent(gen)) return@addOnSuccessListener
                            val secrets = mutableMapOf<String, Any>(
                                "pinHash" to creds.pinHash,
                                "pinSalt" to creds.pinSalt,
                                "ownerUid" to uid
                            )
                            creds.recoveryCode?.let { secrets["recoveryCode"] = it }
                            db.getReference("deviceSecrets/$id").updateChildren(secrets)
                                .addOnFailureListener { e -> pinPublishEnd(ctx, gen, false, "verificador", e) }
                                .addOnSuccessListener {
                                    if (!pinPublishIsCurrent(gen)) return@addOnSuccessListener
                                    // Escritura independiente del secreto de comandos (ver arriba).
                                    pushCommandSecret(ctx)
                                    // Recién con el verificador confirmado se avisa en la ruta pública.
                                    val pub = mapOf<String, Any>(
                                        "hasPinConfigured" to true,
                                        "info/hasPinConfigured" to true,
                                        "ownerUid" to uid,
                                        "info/ownerUid" to uid
                                    )
                                    db.getReference("devices/$id").updateChildren(pub)
                                        .addOnFailureListener { e -> pinPublishEnd(ctx, gen, false, "bandera pública", e) }
                                        .addOnSuccessListener {
                                            // Si entre tanto cambió el PIN, lo confirmado ya no es lo vigente: no se anota.
                                            if (PinManager.credentialsForSync(ctx)?.key() == key) {
                                                PinManager.markPublishedToCloud(ctx, key)
                                            }
                                            pinPublishEnd(ctx, gen, true, "", null)
                                        }
                                }
                        }
                } catch (e: Exception) {
                    pinPublishEnd(ctx, gen, false, "excepción", e)
                }
            }
        } catch (e: Exception) {
            pinPublishEnd(ctx, gen, false, "excepción", e)
        }
    }

    private fun pinPublishIsCurrent(gen: Int): Boolean = synchronized(pinPublishLock) { gen == pinPublishGen }

    /** Cierra un intento de publicación. Un intento viejo, ya reemplazado por otro, no toca el estado del vigente. */
    private fun pinPublishEnd(ctx: Context, gen: Int, ok: Boolean, step: String, e: Exception?) {
        synchronized(pinPublishLock) {
            if (gen != pinPublishGen) return
            pinPublishInFlight = false
            pinPublishFailures = if (ok) 0 else (pinPublishFailures + 1).coerceAtMost(30)
        }
        val detail = if (ok) null else "$step: ${e?.message ?: "sin detalle"}".take(140)
        if (!ok) {
            android.util.Log.w("FirebaseDeviceSync", "PIN todavía sin publicar ($detail); se reintenta solo.")
        }
        reportPinPublishState(ctx, detail)
    }

    /**
     * Deja en `devices/<id>` el motivo del último intento fallido (`pinPublishError`), o lo borra si
     * salió bien, para que el panel pueda explicar por qué un celular no tiene PIN publicado sin
     * conectarlo por USB. Si lo que falló fue justamente la escritura de `devices/<id>` (otro uid),
     * esto tampoco pasa: ahí el aviso es el pedido de re-vinculación.
     */
    private fun reportPinPublishState(ctx: Context, detail: String?) {
        try {
            val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
            if (uid.isEmpty()) return
            val payload = mutableMapOf<String, Any?>(
                "pinPublishError" to detail,
                "info/pinPublishError" to detail,
                "ownerUid" to uid,
                "info/ownerUid" to uid
            )
            FirebaseDatabase.getInstance().getReference("devices/${deviceId(ctx)}")
                .updateChildren(payload)
                .addOnFailureListener { /* es un aviso de cortesía: no se reintenta */ }
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "reportPinPublishState: ${e.message}")
        }
    }

    /**
     * Publica el secreto de firma de comandos en su PROPIA escritura de una sola ruta, y
     * deja anotado en `devices/{id}` si el servidor lo rechazó.
     *
     * Por qué existe separado (2/9/2026): la regla de `deviceSecrets/$id/commandSecret`
     * no deja que el dispositivo cambie el valor una vez que existe. Eso es correcto como
     * defensa (que nadie que adivine un deviceId pueda re-vincularse el equipo), pero
     * tiene un efecto colateral grave: el secreto vive en EncryptedSharedPreferences, que
     * NO sobrevive a reinstalar la app ni a una invalidación del Keystore, mientras que el
     * deviceId (ANDROID_ID) SÍ sobrevive. Cuando se desincronizan, la Cloud Function firma
     * cada comando con el secreto viejo, el equipo verifica con el nuevo, y **todos los
     * comandos del panel se descartan en silencio**: el panel dice "enviado" y en el
     * celular no pasa nada.
     *
     * No se puede arreglar desde el equipo (la regla lo impide, y aflojarla abriría el
     * agujero que la regla cierra). Lo que sí se puede es DECIRLO: si la escritura falla,
     * se marca `commandSecretMismatch = true` en `devices/{id}` —una ruta que el equipo sí
     * puede escribir— y el panel muestra el aviso con el botón "Re-vincular", que borra
     * `deviceSecrets/{id}/commandSecret` (un admin autorizado sí puede) para que la próxima
     * sincronización del equipo lo vuelva a escribir con `!data.exists()`.
     */
    fun pushCommandSecret(context: Context) {
        val id = deviceId(context)
        val secret = getOrCreateCommandSecret(context)
        val fp = "$id:$secret"
        if (fp == lastPushedSecretFingerprint) return
        withAuth {
            FirebaseDatabase.getInstance()
                .getReference("deviceSecrets/$id/commandSecret")
                .setValue(secret)
                .addOnSuccessListener {
                    lastPushedSecretFingerprint = fp
                    markCommandSecretMismatch(context, false)
                }
                .addOnFailureListener { e ->
                    e.printStackTrace()
                    markCommandSecretMismatch(context, true)
                }
        }
    }

    /**
     * Reconcilia el NOMBRE del dispositivo entre el panel y el celular.
     *
     * ⚠️ 2/9/2026 — ESTE ERA EL BUG DE "PONGO EL NOMBRE DESDE LA WEB Y NO SE REGISTRA".
     *
     * El panel escribe `devices/{id}/deviceName`. Pero `syncDeviceInfo()` incluía
     * `"deviceName" to prefs.getString("device_name", "")` en su writeFields() —o sea que
     * en la siguiente sincronización (el Watchdog las dispara todo el tiempo, y de entrada
     * al arrancar el servicio) el celular **pisaba el nombre del panel con la cadena
     * vacía**. El único lugar que traía el nombre desde Firebase era un LaunchedEffect
     * dentro de DashboardScreen, o sea que solo pasaba si alguien abría el panel local del
     * celular. En la práctica el nombre duraba segundos.
     *
     * Regla nueva, explícita: **el panel manda.** Si Firebase tiene un nombre no vacío, es
     * el bueno y el celular lo adopta en sus preferencias (para mostrarlo en su propia
     * pantalla). Solo si Firebase NO tiene nombre y el celular sí, se sube el del celular.
     * Nunca se escribe una cadena vacía sobre un nombre existente.
     */
    private fun reconcileDeviceName(context: Context) {
        withAuth {
            try {
                val id = deviceId(context)
                val prefs = PrefsHelper.getMdmPrefs(context)
                val localName = prefs.getString("device_name", "") ?: ""
                FirebaseDatabase.getInstance()
                    .getReference("devices/$id/deviceName")
                    .get()
                    .addOnSuccessListener { snap ->
                        val remoteName = snap.getValue(String::class.java) ?: ""
                        if (remoteName.isNotEmpty()) {
                            // El panel manda: adoptarlo localmente si cambió.
                            if (remoteName != localName) {
                                prefs.edit().putString("device_name", remoteName).apply()
                            }
                        } else if (localName.isNotEmpty()) {
                            // Firebase no tiene nombre todavía y el celular sí: subirlo.
                            writeFields(context, mapOf("deviceName" to localName))
                        }
                    }
                    .addOnFailureListener { it.printStackTrace() }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    /**
     * Sube el nombre elegido EN EL CELULAR, pisando el de Firebase a propósito.
     * Lo llama únicamente el botón "Guardar" de la pantalla de identificación del
     * Dashboard local — es la única situación en que el celular tiene que ganarle al panel.
     */
    fun pushDeviceName(context: Context, name: String) {
        PrefsHelper.getMdmPrefs(context).edit().putString("device_name", name).apply()
        withAuth { writeFields(context, mapOf("deviceName" to name)) }
    }

    /** Bandera visible para el panel. Se escribe en `devices/{id}`, no en `deviceSecrets`. */
    private fun markCommandSecretMismatch(context: Context, mismatch: Boolean) {
        try {
            val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
            val payload = mutableMapOf<String, Any>(
                "commandSecretMismatch" to mismatch,
                "info/commandSecretMismatch" to mismatch
            )
            if (authUid.isNotEmpty()) {
                payload["ownerUid"] = authUid
                payload["info/ownerUid"] = authUid
            }
            FirebaseDatabase.getInstance()
                .getReference("devices/${deviceId(context)}")
                .updateChildren(payload)
                .addOnFailureListener { it.printStackTrace() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun syncDeviceInfo(context: Context) {
        if (isSyncBlocked(context)) return
        val policyManager = PolicyManager(context)
        val tempInstall = com.ejemplo.locksuite.mdm.TempInstallWindowManager.statusForSync(context)
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        val prefs = PrefsHelper.getMdmPrefs(context)

        // El nombre del dispositivo YA NO se manda dentro del writeFields() de abajo.
        // Ver reconcileDeviceName() para el porqué completo: mandarlo ahí era lo que
        // borraba el nombre puesto desde el panel.
        reconcileDeviceName(context)

        val aliasComponent = android.content.ComponentName(context, "com.ejemplo.locksuite.LauncherAlias")
        val isStealth = try {
            val state = context.packageManager.getComponentEnabledSetting(aliasComponent)
            state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } catch (e: Exception) {
            false
        }

        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnCompleteListener { task ->
                    if (task.isSuccessful && !task.result.isNullOrBlank()) {
                        consecutiveFcmFailures = 0
                        syncToken(context, task.result!!)
                        com.ejemplo.locksuite.util.CommandMailbox.ensureLiveChannel(context)
                    } else {
                        // FIX #1: ver nota al principio del archivo.
                        val reason = task.exception?.message ?: "FCM no devolvió ningún token"
                        val failures = ++consecutiveFcmFailures
                        val estabaMal = fcmAvailable(context) == false
                        // Exigir 3 fallos seguidos (salvo si ya estaba en false) para evitar que un
                        // error transitorio de red/Play Services dispare la escucha RTDB en vivo.
                        if (estabaMal || failures >= 3) {
                            markFcmState(context, false, reason)
                            if (!estabaMal) {
                                com.ejemplo.locksuite.diag.DiagLog.w(
                                    "fcm",
                                    "No se pudo obtener el token FCM ($failures intentos): ${reason.take(160)} " +
                                        "(los comandos siguen llegando por el buzón en vivo)"
                                )
                            }
                            com.ejemplo.locksuite.util.CommandMailbox.ensureLiveChannel(context)
                        }
                        withAuth {
                            val ref = FirebaseDatabase.getInstance().getReference("devices/${deviceId(context)}")
                            ref.updateChildren(
                                mapOf(
                                    "fcmTokenError" to reason,
                                    "info/fcmTokenError" to reason
                                )
                            ).addOnFailureListener { it.printStackTrace() }
                        }
                    }
                }
        } catch (e: Exception) {
            // Sin Play Services, FirebaseMessaging puede ni siquiera inicializarse.
            consecutiveFcmFailures++
            if (fcmAvailable(context) == false || consecutiveFcmFailures >= 3) {
                markFcmState(context, false, e.message ?: e.javaClass.simpleName)
            }
            e.printStackTrace()
        }

        val pInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: Exception) {
            null
        }
        val currentVersionCode = if (pInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode
            }
        } else {
            0
        }
        val currentVersionName = pInfo?.versionName ?: "Unknown"

        // Una sola consulta a getUserRestrictions() por sincronización: la lista se usa
        // dos veces en el reporte de abajo.
        val policyDrift = policyManager.divergentRestrictions()
        val netSnap = currentNetworkSnapshot(context)

        withAuth {
            // La Function usa esta credencial para firmar cada comando. No se
            // replica bajo /devices, que el panel consume habitualmente.
            // Va por pushCommandSecret() para que un rechazo de las reglas quede
            // REPORTADO (commandSecretMismatch) en vez de perderse en un stack trace:
            // ese rechazo es lo que deja el equipo sordo a los comandos del panel.
            pushCommandSecret(context)
            // 1/11/2026 (B.104): lo mismo para el verificador del PIN. Una sola vez publicado y
            // confirmado esto no escribe nada; si no, es otro intento (con espera creciente).
            ensurePinPublished(context)
            writeFields(
                context,
                mapOf(
                    "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
                    "isDeviceOwner" to dpm.isDeviceOwnerApp(context.packageName),
                    "kioskEnabled" to false,
                    "allowedAppCount" to 0,
                    "versionCode" to currentVersionCode,
                    "versionName" to currentVersionName,

                    // Las reglas DNS POR APP (bloquear WebView / bloquear internet de
                    // una app puntual) dependen de ConnectivityManager.getConnectionOwnerUid(),
                    // que existe recién desde Android 10 (API 29). En equipos con
                    // Android 7, 8 o 9 el filtro no puede saber qué app hizo cada
                    // consulta DNS, así que esas reglas NO se aplican — y hasta ahora
                    // eso pasaba en silencio: el panel mostraba el interruptor activado
                    // igual. Se reporta explícitamente para que se vea desde el panel
                    // en qué equipos esas reglas realmente rigen.
                    "perAppDnsRulesSupported" to (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q),
                    "androidSdkInt" to Build.VERSION.SDK_INT,

                    "wifiBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_WIFI),
                    "bluetoothBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH),
                    "vpnBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_VPN),
                    "installAppsBlocked" to policyManager.isInstallAppsBlocked(),
                    "uninstallAppsBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_UNINSTALL_APPS),
                    "factoryResetBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_FACTORY_RESET),
                    "frpEnabled" to policyManager.isFrpEnabled(),
                    "adbBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_DEBUGGING_FEATURES),
                    "userSwitchBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_USER_SWITCH),
                    "modifyAccountsBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS),
                    "safeBootBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_SAFE_BOOT),
                    // 2/9/2026 — faltaba reportarla, y el perfil del panel la necesita:
                    // sin este campo, guardar un perfil desde el panel la daba por
                    // apagada y al aplicarlo la QUITABA del equipo de destino.
                    "networkResetBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_NETWORK_RESET),
                    "unknownSourcesBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES),
                    "adjustVolumeBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_ADJUST_VOLUME),
                    "appsControlBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_APPS_CONTROL),
                    "bluetoothSharingBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_BLUETOOTH_SHARING),
                    "externalMediaBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA),
                    "tetheringBlocked" to policyManager.isRestrictionEnabled(android.os.UserManager.DISALLOW_CONFIG_TETHERING),

                    "cameraDisabled" to policyManager.isCameraDisabled(),
                    "screenCaptureBlocked" to policyManager.isScreenCaptureBlocked(),
                    "statusBarDisabled" to policyManager.isStatusBarDisabled(),
                    "keyguardDisabled" to policyManager.isKeyguardDisabled(),
                    "internetBlocked" to policyManager.isInternetBlocked(),
                    "browsersSuspended" to policyManager.areBrowsersSuspended(),
                    "systemWebViewSuspended" to policyManager.isSystemWebViewSuspended(),
                    "adBlockingEnabled" to policyManager.isAdBlockingEnabled(),
                    "hageziDohBypassBlocked" to policyManager.isHageziDohBypassBlocked(),
                    "hageziNsfwBlocked" to policyManager.isHageziNsfwBlocked(),
                    "hageziGamblingFakeBlocked" to policyManager.isHageziGamblingFakeBlocked(),
                    "hageziLastSyncAt" to com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                        .getLong(com.ejemplo.locksuite.mdm.HageziListsPolicy.PREF_LAST_SYNC_AT, 0L),
                    "hageziDomainCount" to com.ejemplo.locksuite.util.AdBlocker.loadedDomainCount,
                    "chromePolicyEnabled" to policyManager.isChromePolicyEnabled(),
                    "chromeWhitelistOnly" to policyManager.isChromeWhitelistOnlyEnabled(),
                    "gifsBlocked" to policyManager.isGifsBlocked(),
                    "mapsImagesBlocked" to policyManager.isMapsImagesBlocked(),
                    "assistantBlocked" to policyManager.isAssistantBlocked(),
                    "whatsappMediaStrictBlocked" to policyManager.isWhatsAppMediaStrictBlocked(),
                    "whatsappMediaBalancedBlocked" to policyManager.isWhatsAppMediaBalancedBlocked(),
                    "whatsappGroupLinksBlocked" to policyManager.isWhatsAppGroupLinksBlocked(),
                    "whatsappExternalVideoBlocked" to policyManager.isWhatsAppExternalVideoBlocked(),
                    "spotifyImagesBlocked" to policyManager.isSpotifyImagesBlocked(),
                    "watermarkEnabled" to policyManager.isWatermarkEnabled(),
                    "watermarkStyle" to com.ejemplo.locksuite.mdm.WatermarkConfig.getStyle(context).name,
                    "watermarkOpacity" to com.ejemplo.locksuite.mdm.WatermarkConfig.getOpacity(context),
                    "watermarkPosition" to com.ejemplo.locksuite.mdm.WatermarkConfig.getPosition(context).name,
                    "mercadoLibreClipsBlocked" to policyManager.isMercadoLibreClipsBlocked(),
                    "sheinImagesBlocked" to policyManager.isSheinImagesBlocked(),
                    "aliExpressImagesBlocked" to policyManager.isAliExpressImagesBlocked(),
                    "cookidooImagesBlocked" to policyManager.isCookidooImagesBlocked(),
                    "zonapropImagesBlocked" to policyManager.isZonapropImagesBlocked(),
                    "myheritageImagesBlocked" to policyManager.isMyHeritageImagesBlocked(),
                    "safeShoppingEnabled" to policyManager.isSafeShoppingEnabled(),
                    "safeShoppingMercadoLibre" to policyManager.isSafeShoppingMercadoLibreEnabled(),
                    "safeShoppingShein" to policyManager.isSafeShoppingSheinEnabled(),
                    "safeShoppingAliExpress" to policyManager.isSafeShoppingAliExpressEnabled(),
                    "safeShoppingAmazon" to policyManager.isSafeShoppingAmazonEnabled(),
                    "safeShoppingAirbnb" to policyManager.isSafeShoppingAirbnbEnabled(),
                    "safeShoppingBooking" to policyManager.isSafeShoppingBookingEnabled(),
                    "safeShoppingModelsReady" to com.ejemplo.locksuite.shopping.SafeShoppingModelManager.areModelsReady(context),
                    "whatsappBlockStatus" to policyManager.isWhatsAppBlockStatusEnabled(),
                    "whatsappBlockChannels" to policyManager.isWhatsAppBlockChannelsEnabled(),
                    "mercadoPagoBlockOffers" to policyManager.isMercadoPagoBlockOffersEnabled(),
                    "mercadoPagoBlockOffersAccessibility" to policyManager.isMercadoPagoBlockOffersAccessibilityEnabled(),
                    "mercadoPagoBlockOffersVpn" to policyManager.isMercadoPagoBlockOffersVpnEnabled(),
                    "blockMlInMp" to policyManager.isMercadoLibreInMpBlocked(),
                    "blockPopularNonKosher" to policyManager.isBlockPopularNonKosherEnabled(),

                    // Ajustes/actividad de la cuenta de Google (4/9/2026). El segundo
                    // campo son las clases de Play services que el servicio vio y no
                    // supo clasificar: es el dato con el que se calibra el rebote en un
                    // equipo donde no dispara, en vez de adivinar (como `debugLabels`).
                    // Portal cautivo: el interruptor y, sobre todo, la VISIBILIDAD.
                    // Como no se puede impedir del todo navegar ahí (la ventana esquiva
                    // la VPN), lo que sí se puede es que el administrador VEA cuántas
                    // veces se abrió y cuánto tiempo estuvo abierta.
                    // Perfil maestro de alta (9/9/2026). Es lo primero que hay que mirar
                    // cuando un equipo se comporta distinto a los demás y nadie recuerda
                    // cómo se lo dio de alta: dice con qué nivel se configuró y cuándo.
                    "masterProfileId" to policyManager.getAppliedMasterProfileId(),
                    // ── ALTA POR QR (10/9/2026, B.61) ──
                    // `enrollmentPending` es lo que hace que el panel muestre el botón
                    // "Terminar alta": el aprovisionamiento aplica el perfil SALVO las
                    // restricciones que impiden agregar la cuenta de Google y fijar el
                    // idioma, y sin esta marca ese equipo se quedaría a mitad de camino
                    // para siempre sin que nadie lo notara.
                    "enrollmentPending" to policyManager.isEnrollmentPending(),
                    // El checksum del certificado con el que está firmada ESTA app, en
                    // el formato exacto del QR. Se publica desde el equipo para que el
                    // panel no tenga que pedírselo a nadie ni calcularlo a mano: el
                    // primer equipo se da de alta por ADB como siempre, y a partir de
                    // ahí el panel ya tiene el dato para generar QR para el resto.
                    "signatureChecksum" to (com.ejemplo.locksuite.util.ApkSignatureVerifier
                        .checksumDeFirmaParaQr(context) ?: ""),
                    "masterProfileAt" to policyManager.getAppliedMasterProfileAt(),
                    // Período de gracia (10/9/2026). `graceRemainingMs` es el MÍNIMO entre
                    // el reloj de pared y el acumulador de tiempo real: es el que va a
                    // disparar de verdad, y mostrar el otro sería mentirle al administrador.
                    // `graceLastCloseReason` dice "vencido (tiempo de uso…)" cuando cerró
                    // por el acumulador y no por el reloj — o sea, cuando alguien movió la
                    // hora del equipo. Ese dato es la razón de que el campo exista.
                    "graceActive" to com.ejemplo.locksuite.mdm.GracePeriodManager.isActive(context),
                    "graceRemainingMs" to com.ejemplo.locksuite.mdm.GracePeriodManager.remainingMs(context),
                    "graceDeadline" to com.ejemplo.locksuite.mdm.GracePeriodManager.deadline(context),
                    "graceStartedAt" to com.ejemplo.locksuite.mdm.GracePeriodManager.startedAt(context),
                    "graceTargetProfile" to com.ejemplo.locksuite.mdm.GracePeriodManager.targetProfile(context),
                    "graceLastCloseReason" to com.ejemplo.locksuite.mdm.GracePeriodManager.lastCloseReason(context),
                    "tempInstallActive" to tempInstall.active,
                    "tempInstallRemainingMs" to tempInstall.remainingMs,
                    "tempInstallDeadline" to tempInstall.deadlineWall,
                    "tempInstallStartedAt" to tempInstall.startedAtWall,
                    "tempInstallDurationMs" to tempInstall.durationMs,
                    "tempInstallLastCloseReason" to tempInstall.lastCloseReason,
                    "captivePortalGuard" to policyManager.isCaptivePortalGuardEnabled(),
                    "captivePortalCoverImages" to policyManager.isCaptivePortalCoverImagesEnabled(),
                    "captivePortalOpens" to policyManager.getCaptivePortalOpens(),
                    "captivePortalTotalMs" to policyManager.getCaptivePortalTotalMs(),
                    "captivePortalLastOpenAt" to policyManager.getCaptivePortalLastOpenAt(),
                    // 8/9: cuántas veces el guard cerró la ventana por su cuenta. Es el
                    // número a mirar cuando alguien reporta que el Wi-Fi se le corta.
                    "captivePortalForcedCloses" to policyManager.getCaptivePortalForcedCloses(),
                    "captivePortalLastCloseReason" to policyManager.getCaptivePortalLastCloseReason(),
                    // Clases de selector de fotos vistas y no clasificadas: es el dato
                    // para calibrar el rebote en un equipo donde no dispare.
                    "photoPickerSeenClasses" to policyManager.getPhotoPickerSeenClasses(),
                    "googleAccountWebBlocked" to policyManager.isGoogleAccountWebBlocked(),
                    "googleAccountBlockStrict" to policyManager.isGoogleAccountBlockStrict(),
                    "googleAccountBlockMode" to policyManager.getGoogleAccountBlockMode(),
                    "googleAccountWebSeenClasses" to policyManager.getGoogleAccountWebSeenClasses(),
                    // 16/9: el registro unificado de rebotes de la Capa 3. Es lo que
                    // contesta "se me cierra esta app, ¿por qué?" sin ADB y sin sesión
                    // de diagnóstico. Ver mdm/Layer3Audit.kt.
                    "layer3Audit" to policyManager.getLayer3Audit(),
                    "contactPhotoPickerBlocked" to policyManager.isContactPhotoPickerBlocked(),
                    "geminiMessagesBlocked" to policyManager.isGeminiMessagesBlocked(),
                    "santanderBlocked" to policyManager.isSantanderBlocked(),
                    "playStoreAppBlocked" to policyManager.isPlayStoreAppBlocked(),
                    "playStoreAccessibilityBlocked" to policyManager.isPlayStoreAccessibilityBlocked(),
                    "playStoreOpenNoImages" to policyManager.isPlayStoreOpenNoImagesEnabled(),
                    "playStoreOpenNoImagesEffective" to policyManager.isPlayStoreOpenNoImagesEffective(),
                    "classicStoreEnabled" to policyManager.isClassicStoreEnabled(),
                    "googleVerifyIconVisible" to com.ejemplo.locksuite.mdm.LauncherIconsManager.shouldShowGoogleVerifyIcon(context),
                    "playStoreIconVisible" to com.ejemplo.locksuite.mdm.LauncherIconsManager.shouldShowPlayStoreIcon(context),
                    "kosherLauncherEnabled" to policyManager.isKosherLauncherEnabled(),
                    "stealthModeEnabled" to isStealth,

                    // Suspensión temporal de LockSuite: el panel muestra un
                    // interruptor con este valor y un cartel bien visible cuando
                    // está en true, para que no se olvide un equipo suspendido.
                    "locksuiteSuspended" to policyManager.isLockSuiteSuspended(),
                    "locksuiteSuspendedAt" to policyManager.getLockSuiteSuspendedAt(),
                    "accessibilityProtected" to policyManager.isAccessibilityProtectionEnabled(),
                    "settingsEvasionEnabled" to policyManager.isSettingsEvasionEnabled(),
                    "iabFinderEnabled" to policyManager.isEmbeddedBrowserFinderEnabled(),
                    "iabFinderSimulation" to policyManager.isEmbeddedBrowserSimulation(),
                    "iabFinderMode" to policyManager.getEmbeddedBrowserMode(),
                    "iabFinderStrict" to (
                        policyManager.getEmbeddedBrowserMode() ==
                            com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.MODE_STRICT
                        ),
                    "iabAppModes" to com.ejemplo.locksuite.mdm.WebViewBlockManager.getAllAppModes(context)
                        .entries.associate { (pkg, mode) -> pkg.replace(".", "_") to mode },

                    // Sub-interruptores de Protecciones de Accesibilidad (17/8/2026).
                    // El panel los muestra como una sección propia; sin esto los switches
                    // del panel arrancarían siempre apagados aunque en el equipo estén
                    // encendidos.
                    "accBounceSettings" to policyManager.isAccBounceSettingsEnabled(),
                    "accNag" to policyManager.isAccNagEnabled(),
                    "accSuspendAll" to policyManager.isAccSuspendAllEnabled(),
                    "persistentNotificationsEnabled" to policyManager.isPersistentNotificationsEnabled(),
                    // Estado REAL, no la intención: dice si la suspensión de emergencia
                    // está aplicada ahora mismo. Sin esto, la única forma de saber si el
                    // interruptor hizo algo era mirar el equipo y adivinar.
                    "accEmergencySuspendActive" to prefs.getBoolean(
                        com.ejemplo.locksuite.util.AccessibilityEnforcer.KEY_EMERGENCY_ACTIVE, false
                    ),
                    // Estado en vivo del servicio de accesibilidad, medido como lo mide
                    // el reconciliador (AccessibilityManager, no la cadena de Settings).
                    "accessibilityRunning" to
                        com.ejemplo.locksuite.util.AccessibilityEnforcer.isServiceRunning(context),
                    "accessibilityZombie" to
                        com.ejemplo.locksuite.util.AccessibilityEnforcer.isZombie(context),
                    // Bloqueo de cambio de idioma: la defensa más barata contra la
                    // evasión por cambio de idioma del sistema.
                    "localeChangeBlocked" to policyManager.isLocaleChangeBlocked(),

                    // Arranque protegido
                    "bootGateEnabled" to policyManager.isBootGateEnabled(),
                    "bootGateWaitAccessibility" to policyManager.isBootGateWaitAccessibilityEnabled(),
                    "bootGateLastResult" to com.ejemplo.locksuite.util.BootGate.lastResult(context),

                    // Salud del túnel DNS (6/9/2026, B.49). Misma filosofía que B.34: el
                    // síntoma "se cae el internet" tuvo cinco causas distintas y en las
                    // cinco el panel mostró el filtro en verde, porque lo único que se
                    // reportaba era si el servicio estaba vivo. Estos tres campos dicen si
                    // está SIRVIENDO: `SIN_CAPTURA` significa que el sistema no le está
                    // enrutando tráfico al túnel (el equipo se quedó sin DNS), `SIN_SALIDA`
                    // que entra tráfico pero no se puede resolver hacia afuera.
                    "dnsTunnelHealth" to com.ejemplo.locksuite.service.KosherVpnService.tunnelHealth(context),
                    "dnsTunnelPacketsIn" to com.ejemplo.locksuite.service.KosherVpnService.tunnelPacketsIn.get(),
                    "dnsTunnelHeals" to com.ejemplo.locksuite.service.KosherVpnService.tunnelHeals,

                    // Transporte de red activo (Wi-Fi vs Datos móviles)
                    "networkTransport" to netSnap.transport,
                    "networkValidated" to netSnap.validated,
                    "cellularDataConnected" to netSnap.cellularPresent,

                    // Kiosco real del sistema operativo (Lock Task)
                    "kioskLockTaskEnabled" to policyManager.isKioskLockTaskEnabled(),
                    "hideSuspendedApps" to policyManager.isHideSuspendedApps(),

                    // Modo teléfono de teclas
                    "nokiaKeypadMode" to policyManager.isNokiaKeypadMode(),
                    "nokiaTouchEnabled" to policyManager.isNokiaTouchEnabled(),

                    // ── Divergencia entre lo pedido y lo que el sistema TIENE puesto ──
                    // Ver PolicyManager.divergentRestrictions(). `isRestrictionEnabled()`
                    // lee la preferencia, o sea lo que LockSuite QUISO aplicar; esto compara
                    // contra `dpm.getUserRestrictions()`, que es lo que el equipo tiene de
                    // verdad. Cuando difieren, el panel mostraba el interruptor encendido
                    // sobre un equipo desprotegido, en silencio.
                    "policyDrift" to policyDrift.joinToString(","),
                    "policyDriftCount" to policyDrift.size,

                    // Modo lista blanca (8/9/2026). Los escalares viajan acá, con el
                    // resto del estado; el nodo grande de la auditoría lo publica
                    // syncWhitelistState() aparte y solo cuando cambió.
                    "whitelistEnabled" to policyManager.isWhitelistModeEnabled(),
                    "whitelistSimulation" to policyManager.isWhitelistSimulation(),
                    "whitelistSharedCdn" to policyManager.isWhitelistSharedCdnAllowed(),

                    // Tienda Play (B.101): modo, cuántas apps se ofrecen y qué instaló la
                    // tienda. Son datos chicos y viajan con el resto del estado.
                    "playStore" to com.ejemplo.locksuite.mdm.PlayStoreManager.statusForSync(context),

                    // ── Reglas DNS de este equipo (10/9/2026) ──
                    //
                    // Se publican para que el panel pueda MOSTRARLAS. Antes solo se veían
                    // en la pantalla del propio celular, así que desde el panel se podía
                    // (ahora) poner una regla y no había forma de saber cuáles había —
                    // ni de sacar una que ya no hiciera falta. Un forzar-permitir que
                    // nadie recuerda haber puesto es un agujero silencioso.
                    //
                    // Son decenas de entradas como mucho y se escriben con el resto del
                    // estado, sin un ciclo propio, así que no agregan ni un despertar.
                    "dnsRules" to com.ejemplo.locksuite.dns.DomainRuleManager(context)
                        .getAllRules()
                        .entries
                        .associate { (dominio, tipo) -> firebaseKey(dominio) to
                            mapOf("domain" to dominio, "rule" to tipo.name) }
                )
                // Restricciones del registro declarativo (mdm/PolicySpec.kt). Se agregan
                // desde la misma lista que las aplica, así una restricción nueva aparece en
                // el panel sin tocar este archivo.
                    + policyManager.extraRestrictionsStatus()
                    + getLatestProcessExitInfo(context)
                    // 6/11/2026 (B.110): versión del registro de diagnóstico e interruptor de subida,
                    // para que el panel sepa si este celular lo tiene y si está encendido.
                    + com.ejemplo.locksuite.diag.DiagLog.deviceFields()
            )
            syncAppsListInternal(context)
            if (com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.instantanea().isNotEmpty()) {
                syncEmbeddedBrowserState(context)
            }
        }
    }

    private fun syncAppsListInternal(context: Context) {
        try {
            val appController = com.ejemplo.locksuite.mdm.AppController(context)
            val apps = appController.getUserApps(loadIcon = false)
            // B.97 — la versión de cada app, para la ficha del panel (sección Actualizaciones:
            // ver de qué versión a qué versión quedó cada una). UNA sola llamada al sistema
            // para todas, no una por app (ver el cuidado de batería del 27/9).
            val versiones = installedVersions(context)
            val appsMap = mutableMapOf<String, Any>()
            for (app in apps) {
                val safePackageName = app.packageName.replace(".", "_")
                val datos = mutableMapOf<String, Any>(
                    "packageName" to app.packageName,
                    "label" to app.label,
                    "isHidden" to app.isHidden,
                    "isSuspended" to app.isSuspended,
                    "isWebViewBlocked" to app.isWebViewBlocked,
                    "isInternetBlocked" to app.isInternetBlocked,
                    "appType" to app.appType,
                    "isCritical" to app.isCritical
                )
                versiones[app.packageName]?.let { (vn, vc) ->
                    datos["versionName"] = vn
                    datos["versionCode"] = vc
                }
                if (app.webViewMode != com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.APP_MODE_INHERIT) {
                    datos["webViewMode"] = app.webViewMode
                }
                appsMap[safePackageName] = datos
            }
            val appsHash = computeAppsMapHash(appsMap)
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (appsHash != null &&
                appsHash == lastSyncedAppsHash &&
                lastSyncedAppsAtMs != 0L &&
                nowElapsed - lastSyncedAppsAtMs < APPS_SYNC_FORCE_MS
            ) {
                return
            }
            withAuth {
                val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
                val id = deviceId(context)
                val db = FirebaseDatabase.getInstance()
                db.getReference("deviceApps/$id")
                    .setValue(appsMap)
                    .addOnSuccessListener {
                        if (appsHash != null) {
                            lastSyncedAppsHash = appsHash
                            lastSyncedAppsAtMs = android.os.SystemClock.elapsedRealtime()
                        }
                        // Purga en segundo plano la copia duplicada histórica bajo devices/$id/{apps,info/apps}
                        // una sola vez por ciclo de vida para achicar el nodo raíz `devices`.
                        if (!legacyAppsCleared) {
                            val clearLegacy = mutableMapOf<String, Any?>(
                                "apps" to null,
                                "info/apps" to null
                            )
                            if (authUid.isNotEmpty()) {
                                clearLegacy["ownerUid"] = authUid
                            }
                            db.getReference("devices/$id")
                                .updateChildren(clearLegacy)
                                .addOnSuccessListener { legacyAppsCleared = true }
                                .addOnFailureListener { it.printStackTrace() }
                        }
                    }
                    .addOnFailureListener { it.printStackTrace() }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun computeAppsMapHash(appsMap: Map<String, Any>): String? = try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val sb = StringBuilder()
        for (k in appsMap.keys.sorted()) {
            val v = appsMap[k] as? Map<*, *> ?: continue
            sb.append(k).append('=')
                .append(v["packageName"]).append('|')
                .append(v["label"]).append('|')
                .append(v["isHidden"]).append('|')
                .append(v["isSuspended"]).append('|')
                .append(v["isWebViewBlocked"]).append('|')
                .append(v["webViewMode"]).append('|')
                .append(v["isInternetBlocked"]).append('|')
                .append(v["appType"]).append('|')
                .append(v["isCritical"]).append('|')
                .append(v["versionName"]).append('|')
                .append(v["versionCode"]).append('\n')
        }
        Base64.encodeToString(digest.digest(sb.toString().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    } catch (_: Exception) {
        null
    }

    /** paquete → (versionName, versionCode) de todo lo instalado, en una sola llamada. */
    private fun installedVersions(context: Context): Map<String, Pair<String, Long>> = try {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            0
        }
        pm.getInstalledPackages(flags).associate { pi ->
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
            else @Suppress("DEPRECATION") pi.versionCode.toLong()
            pi.packageName to ((pi.versionName ?: "") to vc)
        }
    } catch (e: Exception) {
        emptyMap()
    }

    /**
     * Reporte del último motivo de salida del proceso anterior (API 30+).
     * Permite detectar en el panel Firebase si el proceso anterior sufrió un ANR (REASON_ANR),
     * Crash, Out-of-memory o cierre forzado, con su descripción y timestamp.
     */
    private fun getLatestProcessExitInfo(context: Context): Map<String, Any> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyMap()
        return try {
            getLatestProcessExitInfoApi30(context)
        } catch (e: Throwable) {
            emptyMap()
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun getLatestProcessExitInfoApi30(context: Context): Map<String, Any> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: return emptyMap()
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
        if (exits.isNullOrEmpty()) return emptyMap()
        val exit = exits[0]
        if (exit.timestamp == lastExitInfoTimestamp) {
            lastExitInfoMap?.let { return it }
        }
        val reason = com.ejemplo.locksuite.diag.DiagExits.realReason(
            exit.reason, exit.timestamp, com.ejemplo.locksuite.diag.DiagLog.crashTimes()
        )
        val reasonStr = when (reason) {
            android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
            android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER"
            else -> "REASON_$reason"
        }

        var traceSnippet = ""
        val esAnr = exit.reason == android.app.ApplicationExitInfo.REASON_ANR
        try {
            exit.traceInputStream?.use { stream ->
                // 19/11/2026 (B.125, T2.1): en un ANR se guarda el MOTIVO (`Subject:`), el hilo
                // principal y los hilos de LockSuite, no solo las primeras 35 líneas. Ver
                // diag/AnrTraceHead.kt. El resto de los cierres (crash) sigue como antes.
                if (esAnr) {
                    val lines = stream.bufferedReader(Charsets.UTF_8).useLines { it.take(3000).toList() }
                    traceSnippet = com.ejemplo.locksuite.diag.AnrTraceHead.extract(lines)
                    return@use
                }
                val reader = java.io.BufferedReader(java.io.InputStreamReader(stream))
                val sb = StringBuilder()
                var lines = 0
                var line = reader.readLine()
                while (line != null && lines < 35 && sb.length < 1500) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(line)
                    lines++
                    line = reader.readLine()
                }
                traceSnippet = sb.toString()
            }
        } catch (_: Throwable) { }

        // La traza de una excepción no la da Android: la guardó LockSuiteApplication antes de morir.
        // Solo si este cierre fue por eso: si no, mostraba la de una falla vieja que no tenía nada que ver.
        if (traceSnippet.isBlank() && reason == android.app.ApplicationExitInfo.REASON_CRASH) {
            try {
                val saved = PrefsHelper.getMdmPrefs(context)
                    .getString("last_fatal_crash_trace", null)
                if (!saved.isNullOrBlank()) {
                    traceSnippet = saved.take(1500)
                }
            } catch (_: Throwable) { }
        }

        var detail = com.ejemplo.locksuite.diag.DiagSanitizer.sanitize(exit.description, 250)
        if ((detail.isBlank() || detail.equals("crash", ignoreCase = true)) && traceSnippet.isNotBlank()) {
            val firstLine = traceSnippet.lines().firstOrNull { it.isNotBlank() } ?: ""
            detail = com.ejemplo.locksuite.diag.DiagSanitizer.sanitize(firstLine, 250)
        }
        // 19/11/2026 (B.125, T2.1): en un ANR el detalle que ve el panel incluye el motivo.
        if (esAnr && traceSnippet.startsWith("Subject:")) {
            val subject = traceSnippet.lineSequence().first().removePrefix("Subject:").trim()
            val cleanSubject = com.ejemplo.locksuite.diag.DiagSanitizer.sanitize(subject, 200)
            detail = com.ejemplo.locksuite.diag.DiagSanitizer.sanitize(
                if (detail.isBlank()) cleanSubject else "$detail — $cleanSubject",
                250
            )
        }

        val res = mutableMapOf<String, Any>(
            "lastExitReason" to reasonStr,
            "lastExitTimestamp" to exit.timestamp,
            "lastExitImportance" to exit.importance,
            "lastExitDetail" to detail
        )
        if (traceSnippet.isNotBlank()) {
            val maxTraceChars = if (esAnr) com.ejemplo.locksuite.diag.AnrTraceHead.MAX_CHARS else 1500
            res["lastExitTrace"] = com.ejemplo.locksuite.diag.DiagSanitizer.sanitizeBlock(
                traceSnippet,
                maxTraceChars
            )
        }
        lastExitInfoTimestamp = exit.timestamp
        lastExitInfoMap = res
        return res
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MODO LISTA BLANCA (8/9/2026) — ver mdm/WhitelistManager.kt
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Baja la configuración de la lista blanca desde `globalSettings/whitelist` y la
     * aplica en el equipo. Lo dispara el comando FCM `SYNC_WHITELIST`.
     *
     * **Por qué la configuración NO viaja por FCM.** El `data` de un mensaje FCM tiene
     * un tope duro de ~4 KB y la Cloud Function corta en 3.000 bytes; el catálogo de la
     * lista blanca con sus dominios lo pasa con 25 apps. B.28 ya dejó anotado que a los
     * presets les faltaba poco para el mismo problema y que el camino correcto era
     * exactamente este: dejar el dato en la base y mandar por FCM solo el aviso. Un
     * comando que se trunca en silencio es peor que uno que no llega, porque el panel
     * lo da por aplicado.
     *
     * **Por qué es global y no por dispositivo.** La condición kosher de una app no
     * cambia de un celular a otro: si Waze está permitida, lo está en toda la flota.
     * Lo que sí es por dispositivo son los interruptores (encendido, simulación), que
     * viajan como cualquier otra política, por comando. Así un equipo se puede pasar a
     * estricto sin tocar a los demás, y el catálogo se edita en un solo lugar.
     *
     * Estructura esperada:
     * ```
     * globalSettings/whitelist/decisions/<paquete>   = "allow" | "block"
     * globalSettings/whitelist/custom/<paquete>      = {label, allow:[…], block:[…]}
     * ```
     * (Las claves de Firebase no admiten `.`, así que los paquetes viajan con `_`.)
     *
     * @return true si se leyó y se aplicó.
     */
    /**
     * Baja la configuración de lista blanca PROPIA de este equipo (`deviceWhitelists/<deviceId>`),
     * y por compatibilidad con el modo lista negra sigue leyendo `devices/<deviceId>/appPolicy`.
     * Si se llama desde el hilo principal, deriva a un hilo secundario para evitar ANR.
     */
    fun pullWhitelistConfig(context: Context): Boolean {
        val ctx = context.applicationContext
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            Thread({ pullWhitelistConfig(ctx) }, "LockSuiteWhitelistPull").start()
            return true
        }
        return try {
            val id = deviceId(ctx)
            val deviceWlRef = FirebaseDatabase.getInstance().getReference("deviceWhitelists/$id")
            val latch = java.util.concurrent.CountDownLatch(1)
            var ok = false
            var deviceWhitelistChanged = false
            var hasPerDeviceNode = false
            withAuth {
                deviceWlRef.get()
                    .addOnSuccessListener(whitelistCallbackExecutor) { snap ->
                        try {
                            val wl = com.ejemplo.locksuite.mdm.WhitelistManager(ctx)
                            if (snap.exists()) {
                                hasPerDeviceNode = true
                                val appsList = mutableListOf<com.ejemplo.locksuite.mdm.WhitelistCatalogIo.WhitelistAppEntry>()
                                snap.child("apps").children.forEach { child ->
                                    val pkg = child.child("packageName").getValue(String::class.java)
                                        ?: child.key?.replace("_", ".") ?: return@forEach
                                    val label = child.child("label").getValue(String::class.java) ?: pkg
                                    val status = child.child("status").getValue(String::class.java)
                                        ?: if (child.child("enabled").getValue(Boolean::class.java) == false) {
                                            com.ejemplo.locksuite.mdm.WhitelistCatalogIo.STATUS_DISABLED
                                        } else {
                                            com.ejemplo.locksuite.mdm.WhitelistCatalogIo.STATUS_ENABLED
                                        }
                                    val access = child.child("access").getValue(String::class.java)
                                        ?: com.ejemplo.locksuite.mdm.WhitelistCatalogIo.ACCESS_DOMAINS
                                    val allow = child.child("allow").children.mapNotNull { it.getValue(String::class.java) }
                                    val block = child.child("block").children.mapNotNull { it.getValue(String::class.java) }
                                    appsList.add(
                                        com.ejemplo.locksuite.mdm.WhitelistCatalogIo.WhitelistAppEntry(
                                            packageName = pkg,
                                            label = label,
                                            status = com.ejemplo.locksuite.mdm.WhitelistCatalogIo.normalizeStatus(status),
                                            access = com.ejemplo.locksuite.mdm.WhitelistCatalogIo.normalizeAccess(access),
                                            allow = allow,
                                            block = block
                                        )
                                    )
                                }
                                val globalAllow = snap.child("globalAllow").children.mapNotNull { it.getValue(String::class.java) }
                                val globalBlock = snap.child("globalBlock").children.mapNotNull { it.getValue(String::class.java) }
                                val incoming = com.ejemplo.locksuite.mdm.WhitelistCatalogIo.normalizeCatalog(
                                    com.ejemplo.locksuite.mdm.WhitelistCatalogIo.DeviceWhitelistCatalog(
                                        apps = appsList,
                                        globalAllow = globalAllow,
                                        globalBlock = globalBlock
                                    )
                                )
                                val current = wl.getDeviceCatalog()
                                if (!wl.hasSavedDeviceCatalog() ||
                                    com.ejemplo.locksuite.mdm.WhitelistCatalogIo.catalogsDiffer(current, incoming)
                                ) {
                                    wl.saveDeviceCatalog(
                                        catalog = incoming,
                                        reason = "remote_sync",
                                        createBackup = wl.hasSavedDeviceCatalog(),
                                        pushToCloud = false
                                    )
                                    deviceWhitelistChanged = true
                                }
                            } else {
                                // Sin nodo propio todavía: el dispositivo conserva `default_whitelist_catalog.txt`.
                                wl.reload()
                            }
                            ok = true
                        } catch (e: Exception) {
                            android.util.Log.e("FirebaseDeviceSync", "Lista blanca: error aplicando deviceWhitelists: ${e.message}", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(whitelistCallbackExecutor) { e ->
                        android.util.Log.e("FirebaseDeviceSync", "Lista blanca: no se pudo leer deviceWhitelists/$id: ${e.message}", e)
                        latch.countDown()
                    }
            }
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS)

            // Mantener compatibilidad con appPolicy de modo lista negra cuando corresponda.
            var policyChanged = false
            if (ok) {
                policyChanged = pullDeviceAppPolicy(ctx)
                if (policyChanged && !com.ejemplo.locksuite.mdm.WhitelistManager(ctx).isEnabled()) {
                    try {
                        com.ejemplo.locksuite.mdm.WhitelistManager(ctx).reconcileApps()
                    } catch (e: Exception) {
                        android.util.Log.w("FirebaseDeviceSync", "Lista blanca: reconcile falló: ${e.message}")
                    }
                }
                if (deviceWhitelistChanged || policyChanged || hasPerDeviceNode) {
                    syncWhitelistState(ctx, force = true)
                    requestSync(ctx)
                }
            }
            ok
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "Lista blanca: pullWhitelistConfig falló: ${e.message}", e)
            false
        }
    }

    /** Publica el catálogo de lista blanca editado localmente en el celular hacia `deviceWhitelists/<deviceId>`. */
    fun pushDeviceWhitelist(
        context: Context,
        catalog: com.ejemplo.locksuite.mdm.WhitelistCatalogIo.DeviceWhitelistCatalog
    ) {
        val ctx = context.applicationContext
        val norm = com.ejemplo.locksuite.mdm.WhitelistCatalogIo.normalizeCatalog(catalog)
        Thread({
            withAuth {
                try {
                    val id = deviceId(ctx)
                    val appsMap = mutableMapOf<String, Any>()
                    for (app in norm.apps) {
                        val safeKey = app.packageName.replace(".", "_")
                        appsMap[safeKey] = mapOf(
                            "packageName" to app.packageName,
                            "label" to app.label,
                            "status" to app.status,
                            "enabled" to (app.status == com.ejemplo.locksuite.mdm.WhitelistCatalogIo.STATUS_ENABLED),
                            "access" to app.access,
                            "allow" to app.allow,
                            "block" to app.block
                        )
                    }
                    val payload = mapOf(
                        "apps" to appsMap,
                        "globalAllow" to norm.globalAllow,
                        "globalBlock" to norm.globalBlock,
                        "updatedAt" to ServerValue.TIMESTAMP,
                        "updatedBy" to "device"
                    )
                    FirebaseDatabase.getInstance()
                        .getReference("deviceWhitelists/$id")
                        .setValue(payload)
                        .addOnFailureListener { e ->
                            android.util.Log.w("FirebaseDeviceSync", "No se pudo subir deviceWhitelists/$id: ${e.message}")
                        }
                } catch (e: Exception) {
                    android.util.Log.w("FirebaseDeviceSync", "Error subiendo deviceWhitelists: ${e.message}")
                }
            }
        }, "LockSuiteWhitelistPush").start()
    }

    private fun pullDeviceAppPolicy(context: Context): Boolean {
        val ctx = context.applicationContext
        return try {
            val ref = FirebaseDatabase.getInstance().getReference("devices/${deviceId(ctx)}/appPolicy")
            val latch = java.util.concurrent.CountDownLatch(1)
            var changed = false
            withAuth {
                ref.get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            val json = org.json.JSONObject()
                            snap.children.forEach { child ->
                                val pkg = child.key?.replace("_", ".") ?: return@forEach
                                val state = child.getValue(String::class.java) ?: return@forEach
                                if (state == com.ejemplo.locksuite.mdm.WhitelistManager.STATE_ALLOW ||
                                    state == com.ejemplo.locksuite.mdm.WhitelistManager.STATE_BLOCK ||
                                    state == com.ejemplo.locksuite.mdm.WhitelistManager.STATE_UNSET) {
                                    json.put(pkg, state)
                                }
                            }
                            changed = com.ejemplo.locksuite.mdm.WhitelistManager(ctx)
                                .replaceDeviceDecisions(json.toString())
                        } catch (e: Exception) {
                            android.util.Log.e("FirebaseDeviceSync", "appPolicy: error aplicando: ${e.message}", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.w("FirebaseDeviceSync", "appPolicy: no se pudo leer: ${e.message}")
                        latch.countDown()
                    }
            }
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
            changed
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "appPolicy: pullDeviceAppPolicy falló: ${e.message}", e)
            false
        }
    }

    /**
     * Lee la configuración de la TIENDA PLAY (B.101) y la aplica en este equipo. La dispara
     * el comando FCM `SYNC_PLAY_STORE`, que no lleva datos: la lista viaja por la base por
     * la misma razón que la de la lista blanca (el `data` de un mensaje FCM tiene un tope de
     * ~4 KB y un catálogo de decenas de apps con dominios no entra).
     *
     * Estructura esperada:
     * ```
     * globalSettings/playStore/apps/<paquete_>  = {packageName,label,tier,access,status,allow:[…],block:[…],iconUrl}
     * devices/<id>/playStoreExtras/<paquete_>   = {packageName,label,access,status,allow:[…],block:[…],iconUrl}
     * ```
     * (Las claves de Firebase no admiten `.`: el paquete real se lee del campo
     * `packageName`, no de la clave — `_` → `.` no es reversible si el paquete ya tenía `_`.)
     *
     * Los dos nodos se leen primero y se aplican JUNTOS, con una sola reconciliación
     * (ver `PlayStoreManager.replaceConfig`). Si uno no se pudo leer se conserva lo que el
     * equipo ya tenía de ese nodo: un error de red nunca abre ni cierra la tienda.
     *
     * @return true si se aplicó algo.
     */
    fun pullPlayStoreConfig(context: Context): Boolean {
        val ctx = context.applicationContext
        return try {
            var globalJson: String? = null
            var extrasJson: String? = null
            var classicWv: Set<String>? = null
            var classicNet: Set<String>? = null
            var auroraJson: String? = null
            val latch = java.util.concurrent.CountDownLatch(4)
            withAuth {
                val db = FirebaseDatabase.getInstance()
                db.getReference("globalSettings/playStore/apps").get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            globalJson = playStoreAppsJson(snap)
                        } catch (e: Exception) {
                            android.util.Log.e("FirebaseDeviceSync", "Tienda Play: catálogo ilegible: ${e.message}", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.e("FirebaseDeviceSync", "Tienda Play: no se pudo leer el catálogo global: ${e.message}", e)
                        latch.countDown()
                    }
                db.getReference("devices/${deviceId(ctx)}/playStoreExtras").get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            extrasJson = playStoreAppsJson(snap)
                        } catch (e: Exception) {
                            android.util.Log.e("FirebaseDeviceSync", "Tienda Play: extras ilegibles: ${e.message}", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.w("FirebaseDeviceSync", "Tienda Play: no se pudieron leer los extras: ${e.message}")
                        latch.countDown()
                    }
                db.getReference("storeApps").get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            val wv = LinkedHashSet<String>()
                            val net = LinkedHashSet<String>()
                            snap.children.forEach { child ->
                                val pkg = child.child("packageName").getValue(String::class.java)
                                    ?: child.key?.replace("_", ".") ?: return@forEach
                                if (child.child("blockWebView").getValue(Boolean::class.java) == true) {
                                    wv.add(pkg)
                                }
                                if (child.child("blockInternet").getValue(Boolean::class.java) == true) {
                                    net.add(pkg)
                                }
                            }
                            classicWv = wv
                            classicNet = net
                        } catch (e: Exception) {
                            android.util.Log.w("FirebaseDeviceSync", "Tienda clásica: no se pudo leer bloqueos: ${e.message}")
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.w("FirebaseDeviceSync", "Tienda clásica: fallo leyendo storeApps: ${e.message}")
                        latch.countDown()
                    }
                db.getReference("auroraStore/packages").get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            auroraJson = auroraPackagesJson(snap)
                        } catch (e: Exception) {
                            android.util.Log.w("FirebaseDeviceSync", "Tienda Aurora: catálogo ilegible: ${e.message}")
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.w("FirebaseDeviceSync", "Tienda Aurora: fallo leyendo auroraStore/packages: ${e.message}")
                        latch.countDown()
                    }
            }
            // Tope alto pero finito: corre en un hilo de IO lanzado por el propio comando
            // FCM, nunca en el hilo principal ni en el lector del túnel.
            latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
            com.ejemplo.locksuite.mdm.PlayStoreManager.replaceConfig(ctx, globalJson, extrasJson)
            if (classicWv != null && classicNet != null) {
                com.ejemplo.locksuite.mdm.ClassicStorePolicyManager.replaceConfig(ctx, classicWv!!, classicNet!!)
            }
            if (auroraJson != null) {
                com.ejemplo.locksuite.mdm.AuroraStoreManager.replacePackages(ctx, auroraJson)
            }
            val anySuccess = globalJson != null || extrasJson != null || auroraJson != null
            if (anySuccess) {
                PrefsHelper.getMdmPrefs(ctx).edit()
                    .putLong(KEY_STORE_LAST_BG_SYNC_AT, System.currentTimeMillis())
                    .apply()
            }
            anySuccess
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "Tienda Play: pullPlayStoreConfig falló: ${e.message}", e)
            false
        }
    }

    /** Intervalo de revisión automática en segundo plano de la Tienda (6 horas). */
    const val STORE_BG_SYNC_INTERVAL_MS = 6L * 60L * 60L * 1000L
    const val KEY_STORE_LAST_BG_SYNC_AT = "store_last_bg_sync_at"
    private const val URL_AURORA_STORE = "https://aurorastore-5i52mt6h3q-uc.a.run.app"
    private const val URL_AURORA_STORE_HOSTING = "https://locksuite-nueva.web.app/api/auroraStore"
    private const val URL_AURORA_STORE_RESCUE = "https://panel.locksuite.download/api/auroraStore"
    @Volatile private var storeStalePullInFlight = false

    fun isStoreBgSyncDue(lastSyncAtMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        lastSyncAtMs <= 0L || nowMs < lastSyncAtMs || (nowMs - lastSyncAtMs) >= STORE_BG_SYNC_INTERVAL_MS

    /** Ejecuta [pullPlayStoreConfig] solo si pasaron al menos [STORE_BG_SYNC_INTERVAL_MS]. */
    fun pullPlayStoreConfigIfDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = PrefsHelper.getMdmPrefs(context.applicationContext).getLong(KEY_STORE_LAST_BG_SYNC_AT, 0L)
        if (!isStoreBgSyncDue(last, nowMs)) return false
        return pullPlayStoreConfig(context)
    }

    /**
     * Al abrir la Tienda o tras una falla de caché, refresca la configuración en segundo plano
     * si pasaron más de [maxAgeMs] desde la última descarga desde Firebase.
     */
    fun pullStoreIfStaleAsync(context: Context, maxAgeMs: Long = 3L * 60_000L) {
        val ctx = context.applicationContext
        val now = System.currentTimeMillis()
        val lastBg = PrefsHelper.getMdmPrefs(ctx).getLong(KEY_STORE_LAST_BG_SYNC_AT, 0L)
        val lastAu = com.ejemplo.locksuite.mdm.AuroraStoreManager.updatedAt(ctx)
        val newest = maxOf(lastBg, lastAu)
        if (newest > 0L && now >= newest && (now - newest) < maxAgeMs) return
        if (storeStalePullInFlight) return
        storeStalePullInFlight = true
        Thread({
            try {
                pullPlayStoreConfig(ctx)
            } catch (e: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "pullStoreIfStaleAsync: ${e.message}")
            } finally {
                storeStalePullInFlight = false
            }
        }, "LockSuiteStoreStalePull").start()
    }

    /**
     * Descarga de Firebase únicamente el nodo actualizado de un paquete (`auroraStore/packages/<key>`)
     * y lo fusiona en caché local. Útil para autorreparar URLs vencidas tras un HTTP 404.
     */
    fun pullSingleAuroraPackageBlocking(
        context: Context,
        packageName: String
    ): com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraPackage? {
        val ctx = context.applicationContext
        val key = packageName.replace('.', '_')
        val latch = java.util.concurrent.CountDownLatch(1)
        var obj: org.json.JSONObject? = null
        runAuthenticated {
            FirebaseDatabase.getInstance()
                .getReference("auroraStore/packages/$key")
                .get()
                .addOnSuccessListener { snap ->
                    try {
                        if (snap.exists()) {
                            obj = auroraPackageToJsonObject(snap, packageName)
                        }
                    } catch (_: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
                .addOnFailureListener {
                    latch.countDown()
                }
        }
        latch.await(10L, java.util.concurrent.TimeUnit.SECONDS)
        val resolved = obj ?: return null
        return com.ejemplo.locksuite.mdm.AuroraStoreManager.upsertSinglePackage(ctx, resolved)
    }

    data class ServerSyncResponse(
        val auroraPkg: com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraPackage?,
        val error: String?
    )

    private fun getBlockingIdToken(): String? {
        var token: String? = null
        val authLatch = java.util.concurrent.CountDownLatch(1)
        withAuth {
            val user = FirebaseAuth.getInstance().currentUser
            if (user == null) {
                authLatch.countDown()
            } else {
                user.getIdToken(false)
                    .addOnSuccessListener { res ->
                        token = res?.token
                        authLatch.countDown()
                    }
                    .addOnFailureListener {
                        authLatch.countDown()
                    }
            }
        }
        authLatch.await(12L, java.util.concurrent.TimeUnit.SECONDS)
        return token?.takeIf { it.isNotBlank() }
    }

    private fun postAuroraStoreSingleUrl(
        endpointUrl: String,
        idToken: String,
        reqJson: org.json.JSONObject,
        readTimeoutMs: Int
    ): Pair<Int, org.json.JSONObject> {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(endpointUrl).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Authorization", "Bearer $idToken")
            }
            conn.outputStream.use { os ->
                os.write(reqJson.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val bodyText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val trimmed = bodyText.trim()
            if (trimmed.isEmpty()) {
                code to org.json.JSONObject()
            } else {
                if (!trimmed.startsWith("{")) {
                    throw java.io.IOException("Respuesta no JSON desde $endpointUrl (HTTP $code)")
                }
                code to org.json.JSONObject(trimmed)
            }
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    data class FdfeDispenserResponse(
        val session: com.ejemplo.locksuite.store.fdfe.FdfeSession?,
        val errorCode: String? = null,
        val errorMessage: String? = null,
        val retryAfterSec: Int = 0,
        val httpStatus: Int = 0
    )

    /**
     * Envía POST JSON a `auroraStore` priorizando el espejo propio Cloudflare/Hosting con timeout corto
     * (evita bloqueos de filtros tipo Techloq sobre `*.run.app`) para solicitudes rápidas del Dispenser.
     */
    private fun postAuroraDispenserJson(
        idToken: String,
        reqJson: org.json.JSONObject,
        readTimeoutMs: Int = 25_000
    ): Pair<Int, org.json.JSONObject> {
        return try {
            postAuroraStoreSingleUrl(URL_AURORA_STORE_RESCUE, idToken, reqJson, readTimeoutMs)
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "Dispenser panel.locksuite.download falló (${e.message}); probando Hosting")
            try {
                postAuroraStoreSingleUrl(URL_AURORA_STORE_HOSTING, idToken, reqJson, readTimeoutMs)
            } catch (e2: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "Dispenser Hosting falló (${e2.message}); probando Cloud Run")
                postAuroraStoreSingleUrl(URL_AURORA_STORE, idToken, reqJson, readTimeoutMs)
            }
        }
    }

    /** Solicita al servidor un token temporal FDFE de Google Play para este equipo (Camino A). */
    fun dispenseFdfeToken(
        context: Context,
        profile: com.ejemplo.locksuite.store.fdfe.FdfeDeviceProfile,
        excludeSlot: String? = null,
        forceRefresh: Boolean = false
    ): FdfeDispenserResponse {
        val ctx = context.applicationContext
        val idToken = getBlockingIdToken()
            ?: return FdfeDispenserResponse(null, "NO_AUTH", "Sin sesión Firebase del dispositivo.")
        return try {
            val specs = org.json.JSONObject().apply {
                put("sdkInt", profile.sdkInt)
                put("abis", org.json.JSONArray(profile.abis))
                put("densityDpi", profile.densityDpi)
                put("screenWidth", profile.screenWidth)
                put("screenHeight", profile.screenHeight)
                put("locale", profile.locale)
            }
            val req = org.json.JSONObject().apply {
                put("action", "dispenseToken")
                put("deviceId", deviceId(ctx))
                put("deviceSpecs", specs)
                if (!excludeSlot.isNullOrBlank()) put("excludeSlot", excludeSlot)
                if (forceRefresh) put("forceRefresh", true)
            }
            val (code, resp) = postAuroraDispenserJson(idToken, req, readTimeoutMs = 25_000)
            if (code !in 200..299 || !resp.optBoolean("success", false)) {
                return FdfeDispenserResponse(
                    session = null,
                    errorCode = resp.optString("code").ifBlank { "HTTP_$code" },
                    errorMessage = resp.optString("error").ifBlank { "Error del servidor (HTTP $code)" },
                    retryAfterSec = resp.optInt("retryAfterSec", 0),
                    httpStatus = code
                )
            }
            val session = com.ejemplo.locksuite.store.fdfe.FdfeSession(
                authToken = resp.optString("authToken"),
                gsfId = resp.optString("gsfId"),
                consistencyToken = resp.optString("consistencyToken"),
                deviceConfigToken = resp.optString("deviceConfigToken"),
                dfeCookie = resp.optString("dfeCookie"),
                userAgent = resp.optString("userAgent"),
                locale = resp.optString("locale").ifBlank { "es-AR" },
                expiresAtMs = com.ejemplo.locksuite.store.fdfe.FdfeSession.localExpiry(
                    serverExpiresAtMs = resp.optLong("expiresAt", 0L),
                    serverNowMs = resp.optLong("serverNow", 0L),
                    localNowMs = System.currentTimeMillis()
                ),
                accountSlot = resp.optString("accountSlot")
            )
            if (session.authToken.isBlank() || session.gsfId.isBlank() || session.userAgent.isBlank()) {
                return FdfeDispenserResponse(null, "INVALID_RESPONSE", "Respuesta incompleta del dispenser.", httpStatus = code)
            }
            FdfeDispenserResponse(session = session, httpStatus = code)
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "dispenseFdfeToken: ${e.message}")
            FdfeDispenserResponse(null, "NETWORK", e.message ?: "Error de red solicitando sesión Google Play.")
        }
    }

    /** Notifica al servidor un error 429/403/401 en un slot del pool para activar el circuit breaker. */
    fun reportDispenserFailure(
        context: Context,
        accountSlot: String,
        httpStatus: Int,
        reason: String
    ) {
        if (accountSlot.isBlank()) return
        val ctx = context.applicationContext
        val idToken = getBlockingIdToken() ?: return
        try {
            val req = org.json.JSONObject().apply {
                put("action", "reportDispenserFailure")
                put("deviceId", deviceId(ctx))
                put("accountSlot", accountSlot)
                put("httpStatus", httpStatus)
                put("reason", reason.take(180))
            }
            postAuroraDispenserJson(idToken, req, readTimeoutMs = 10_000)
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "reportDispenserFailure: ${e.message}")
        }
    }

    /**
     * Envía POST JSON a `auroraStore` probando primero Cloud Run directo (180 s) y cayendo a
     * Hosting `/api/auroraStore` (65 s) si un filtro de red (ej. Techloq) bloquea `*.run.app`.
     */
    private fun postAuroraStoreJson(
        idToken: String,
        reqJson: org.json.JSONObject,
        directReadTimeoutMs: Int = 180_000
    ): Pair<Int, org.json.JSONObject> {
        return try {
            postAuroraStoreSingleUrl(URL_AURORA_STORE, idToken, reqJson, directReadTimeoutMs)
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "auroraStore directo falló (${e.message}); reintentando vía Hosting")
            try {
                postAuroraStoreSingleUrl(URL_AURORA_STORE_HOSTING, idToken, reqJson, minOf(directReadTimeoutMs, 65_000))
            } catch (e2: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "auroraStore Hosting falló (${e2.message}); reintentando vía dominio propio")
                postAuroraStoreSingleUrl(URL_AURORA_STORE_RESCUE, idToken, reqJson, minOf(directReadTimeoutMs, 65_000))
            }
        }
    }

    /**
     * Pide a la Cloud Function (`auroraStore` -> `deviceSyncPackage`) que sincronice o genere
     * variantes compatibles bajo demanda para este dispositivo (ABI + `deviceSdk`).
     */
    fun requestServerSyncPackage(
        context: Context,
        packageName: String,
        deviceAbis: List<String>,
        deviceSdk: Int,
        failedUrl: String? = null
    ): ServerSyncResponse {
        val ctx = context.applicationContext
        val idToken = getBlockingIdToken()
            ?: return ServerSyncResponse(null, "Sin sesión Firebase del dispositivo para sincronizar.")

        return try {
            val reqJson = org.json.JSONObject().apply {
                put("action", "deviceSyncPackage")
                put("deviceId", deviceId(ctx))
                put("packageName", packageName)
                put("deviceSdk", deviceSdk)
                put("abis", org.json.JSONArray(deviceAbis))
                if (!failedUrl.isNullOrBlank()) put("failedUrl", failedUrl)
            }
            val (code, resp) = postAuroraStoreJson(idToken, reqJson, directReadTimeoutMs = 180_000)
            val pkgJson = resp.optJSONObject("packageData")
            val parsed = if (pkgJson != null) {
                com.ejemplo.locksuite.mdm.AuroraStoreManager.upsertSinglePackage(ctx, pkgJson)
            } else {
                null
            }
            val err = when {
                code !in 200..299 -> resp.optString("error").ifBlank { "Error del servidor (HTTP $code)" }
                resp.optBoolean("success", false) -> null
                else -> resp.optJSONObject("result")?.optString("error")?.ifBlank { null }
                    ?: "No se pudo obtener la app en el servidor."
            }
            ServerSyncResponse(parsed, err)
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "requestServerSyncPackage($packageName): ${e.message}")
            ServerSyncResponse(null, e.message ?: "Error de red sincronizando con el servidor.")
        }
    }

    /**
     * Pide al servidor (`deviceSyncMissing`, solo espejos gratuitos) que resuelva bajo demanda
     * paquetes instalados del usuario que aún no tienen variante en `auroraStore/packages`.
     * @return cantidad de paquetes actualizados en caché local.
     */
    fun requestServerSyncMissing(
        context: Context,
        packages: List<String>,
        deviceAbis: List<String>,
        deviceSdk: Int
    ): Int {
        if (packages.isEmpty()) return 0
        val ctx = context.applicationContext
        val idToken = getBlockingIdToken() ?: return 0
        return try {
            val reqJson = org.json.JSONObject().apply {
                put("action", "deviceSyncMissing")
                put("deviceId", deviceId(ctx))
                put("packages", org.json.JSONArray(packages))
                put("deviceSdk", deviceSdk)
                put("abis", org.json.JSONArray(deviceAbis))
            }
            val (code, resp) = postAuroraStoreJson(idToken, reqJson, directReadTimeoutMs = 55_000)
            if (code !in 200..299 || !resp.optBoolean("success", false)) {
                return 0
            }
            val syncedObj = resp.optJSONObject("synced") ?: return 0
            var updated = 0
            val keys = syncedObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val pkgJson = syncedObj.optJSONObject(k) ?: continue
                if (com.ejemplo.locksuite.mdm.AuroraStoreManager.upsertSinglePackage(ctx, pkgJson) != null) {
                    updated++
                }
            }
            updated
        } catch (e: Exception) {
            android.util.Log.w("FirebaseDeviceSync", "requestServerSyncMissing: ${e.message}")
            0
        }
    }

    data class RemoteInstallMeta(
        val auroraPkg: com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraPackage?,
        val classicLabel: String?,
        val classicUrl: String?,
        val classicSha256: String?,
        val classicVersionCode: Long,
        val fetchError: String?
    )

    fun fetchRemoteInstallMeta(context: Context, packageName: String): RemoteInstallMeta {
        val pkgKey = packageName.replace('.', '_')
        var auroraPkg: com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraPackage? = null
        var classicLabel: String? = null
        var classicUrl: String? = null
        var classicSha256: String? = null
        var classicVersionCode = 0L
        var errorMsg: String? = null
        val latch = java.util.concurrent.CountDownLatch(2)

        runAuthenticated {
            val db = FirebaseDatabase.getInstance()
            db.getReference("auroraStore/packages/$pkgKey").get()
                .addOnSuccessListener { snap ->
                    try {
                        if (snap.exists()) {
                            auroraPackageToJsonObject(snap, packageName)?.let { obj ->
                                val arr = org.json.JSONArray().put(obj)
                                auroraPkg = com.ejemplo.locksuite.mdm.AuroraStoreCatalog
                                    .parsePackages(arr.toString())
                                    ?.get(packageName)
                            }
                        }
                    } catch (e: Exception) {
                        errorMsg = e.message ?: e.toString()
                    } finally {
                        latch.countDown()
                    }
                }
                .addOnFailureListener { e ->
                    errorMsg = e.message ?: e.toString()
                    latch.countDown()
                }

            db.getReference("storeApps/$pkgKey").get()
                .addOnSuccessListener { snap ->
                    try {
                        if (snap.exists()) {
                            classicLabel = snap.child("label").getValue(String::class.java)
                                ?: snap.child("name").getValue(String::class.java)
                            classicUrl = snap.child("apkUrl").getValue(String::class.java)
                                ?: snap.child("url").getValue(String::class.java)
                            classicSha256 = snap.child("sha256").getValue(String::class.java)
                            classicVersionCode = snap.child("versionCode").getValue(Long::class.java) ?: 0L
                        }
                    } catch (e: Exception) {
                        if (errorMsg == null) errorMsg = e.message ?: e.toString()
                    } finally {
                        latch.countDown()
                    }
                }
                .addOnFailureListener { e ->
                    if (errorMsg == null) errorMsg = e.message ?: e.toString()
                    latch.countDown()
                }
        }

        try {
            latch.await(12, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            if (errorMsg == null) errorMsg = "Tiempo de espera agotado consultando el servidor"
        }
        return RemoteInstallMeta(
            auroraPkg = auroraPkg,
            classicLabel = classicLabel,
            classicUrl = classicUrl,
            classicSha256 = classicSha256,
            classicVersionCode = classicVersionCode,
            fetchError = errorMsg
        )
    }

    private fun auroraPackageToJsonObject(
        child: com.google.firebase.database.DataSnapshot,
        fallbackPkg: String? = null
    ): org.json.JSONObject? {
        val pkg = child.child("packageName").getValue(String::class.java)
            ?: fallbackPkg
            ?: child.key?.replace("_", ".")
            ?: return null
        val o = org.json.JSONObject()
        o.put("packageName", pkg)
        child.child("title").getValue(String::class.java)?.let { o.put("title", it) }
        child.child("versionCode").getValue(Long::class.java)?.let { o.put("versionCode", it) }
        child.child("versionName").getValue(String::class.java)?.let { o.put("versionName", it) }
        child.child("latestVersionCode").getValue(Long::class.java)?.let { o.put("latestVersionCode", it) }
        child.child("latestVersionName").getValue(String::class.java)?.let { o.put("latestVersionName", it) }
        child.child("primarySource").getValue(String::class.java)?.let { o.put("primarySource", it) }
        child.child("status").getValue(String::class.java)?.let { o.put("status", it) }
        child.child("error").getValue(String::class.java)?.let { o.put("error", it) }
        child.child("updatedAt").getValue(Long::class.java)?.let { o.put("updatedAt", it) }
        o.put("hasObb", child.child("hasObb").getValue(Boolean::class.java) == true)
        val variantsObj = org.json.JSONObject()
        child.child("variants").children.forEach { vSnap ->
            val vKey = vSnap.key ?: return@forEach
            val vo = org.json.JSONObject()
            vSnap.child("apkUrl").getValue(String::class.java)?.let { vo.put("apkUrl", it) }
            vSnap.child("sha256").getValue(String::class.java)?.let { vo.put("sha256", it) }
            vSnap.child("sizeBytes").getValue(Long::class.java)?.let { vo.put("sizeBytes", it) }
            vSnap.child("versionCode").getValue(Long::class.java)?.let { vo.put("versionCode", it) }
            vSnap.child("versionName").getValue(String::class.java)?.let { vo.put("versionName", it) }
            vSnap.child("splitCount").getValue(Long::class.java)?.let { vo.put("splitCount", it.toInt()) }
            vSnap.child("bundleFormat").getValue(String::class.java)?.let { vo.put("bundleFormat", it) }
            vSnap.child("minSdk").getValue(Long::class.java)?.let { vo.put("minSdk", it.toInt()) }
            vSnap.child("source").getValue(String::class.java)?.let { vo.put("source", it) }
            vSnap.child("signerSha256").getValue(String::class.java)?.let { vo.put("signerSha256", it) }
            val sigsArr = org.json.JSONArray()
            vSnap.child("signerSha256s").children.forEach { s ->
                s.getValue(String::class.java)?.let { sigsArr.put(it) }
            }
            if (sigsArr.length() > 0) vo.put("signerSha256s", sigsArr)
            val abisArr = org.json.JSONArray()
            vSnap.child("abis").children.forEach { a ->
                a.getValue(String::class.java)?.let { abisArr.put(it) }
            }
            vo.put("abis", abisArr)
            variantsObj.put(vKey, vo)
        }
        o.put("variants", variantsObj)
        return o
    }

    /** Serializa `auroraStore/packages` en JSON limpio para [AuroraStoreManager.replacePackages]. */
    private fun auroraPackagesJson(node: com.google.firebase.database.DataSnapshot): String {
        val arr = org.json.JSONArray()
        node.children.forEach { child ->
            auroraPackageToJsonObject(child)?.let { arr.put(it) }
        }
        return arr.toString()
    }

    /** Un nodo de apps de la Tienda Play → arreglo JSON para `PlayStoreManager`. */
    private fun playStoreAppsJson(node: com.google.firebase.database.DataSnapshot): String {
        val arr = org.json.JSONArray()
        node.children.forEach { child ->
            val o = org.json.JSONObject()
            val pkg = child.child("packageName").getValue(String::class.java)
                ?: child.key?.replace("_", ".") ?: return@forEach
            o.put("packageName", pkg)
            child.child("label").getValue(String::class.java)?.let { o.put("label", it) }
            // Firebase devuelve los números como Long; si el panel escribió texto, se ignora
            // (PlayStoreCatalog descarta una entrada global sin nivel válido: falla cerrado).
            child.child("tier").getValue(Long::class.java)?.let { o.put("tier", it.toInt()) }
            child.child("access").getValue(String::class.java)?.let { o.put("access", it) }
            child.child("status").getValue(String::class.java)?.let { o.put("status", it) }
            child.child("iconUrl").getValue(String::class.java)?.let { o.put("iconUrl", it) }
            if (child.child("requiresPlayLicense").getValue(Boolean::class.java) == true) {
                o.put("requiresPlayLicense", true)
            }
            o.put("allow", org.json.JSONArray(
                child.child("allow").children.mapNotNull { it.getValue(String::class.java) }
            ))
            o.put("block", org.json.JSONArray(
                child.child("block").children.mapNotNull { it.getValue(String::class.java) }
            ))
            arr.put(o)
        }
        return arr.toString()
    }

    /**
     * Publica al panel el estado de la lista blanca y la auditoría.
     *
     * **La auditoría es la parte que hace usable todo el modo.** Sin ella, "el equipo no
     * puede entrar a tal lado" es un reporte sin dato: hay que adivinar qué dominio
     * faltaba. Con ella, el panel muestra la lista exacta de lo que se bloqueó (o se
     * habría bloqueado en simulación), ordenada por cantidad de intentos, y cada línea
     * tiene un botón para agregarla a la app que corresponda.
     *
     * Se publica agregada —dominio y cantidad, no una entrada por consulta— a propósito:
     * el buffer de DNS crudo son miles de líneas por hora y **hoy no llega al panel de
     * ninguna forma** (B.52 da por sentado que sí; se verificó que `DnsActivityBuffer`
     * solo se lee desde la pantalla del celular). Mandar el crudo sería mucho tráfico y
     * un registro de navegación del usuario en la nube; el agregado alcanza para
     * completar las listas y no es un historial.
     */
    /**
     * Firma de la última auditoría publicada (cantidad de dominios + total de golpes).
     * Sirve para no reescribir el mismo nodo cada 15 minutos: con 300 dominios eso son
     * ~15 KB por ciclo, o sea más de un mega por día de datos móviles del usuario final
     * por un dato que no cambió. Es el mismo criterio de B.30 con los arranques de
     * servicio: no gastar por costumbre.
     */
    @Volatile private var lastAuditSignature: String = ""

    fun syncWhitelistState(context: Context, force: Boolean = false) {
        val ctx = context.applicationContext
        try {
            val wl = com.ejemplo.locksuite.mdm.WhitelistManager(ctx)
            val audit = com.ejemplo.locksuite.mdm.WhitelistManager.auditSnapshot()
            val signature = "${audit.size}:${audit.sumOf { it.second }}"
            if (!force && signature == lastAuditSignature) {
                // Nada nuevo que contar: se publican igual los escalares (son booleanos
                // y conteos chicos) y se saltea el nodo grande.
                withAuth {
                    writeFields(
                        ctx,
                        mapOf(
                            "whitelistEnabled" to wl.isEnabled(),
                            "whitelistSimulation" to wl.isSimulation(),
                            "whitelistSharedCdn" to wl.isSharedCdnAllowed(),
                            "whitelistDomainCount" to wl.ruleCount(),
                            "whitelistAppCount" to wl.getDeviceCatalog().apps.size,
                            "whitelistHasCustomCatalog" to wl.hasSavedDeviceCatalog(),
                            "whitelistAuditCount" to audit.size
                        )
                    )
                }
                return
            }
            lastAuditSignature = signature
            val auditMap = mutableMapOf<String, Any>()
            for ((domain, hits) in audit) {
                auditMap[firebaseKey(domain)] = mapOf("domain" to domain, "hits" to hits)
            }
            val decisions = mutableMapOf<String, Any>()
            for ((pkg, state) in wl.allDecisions()) decisions[pkg.replace(".", "_")] = state

            withAuth {
                writeFields(
                    ctx,
                    mapOf(
                        "whitelistEnabled" to wl.isEnabled(),
                        "whitelistSimulation" to wl.isSimulation(),
                        "whitelistSharedCdn" to wl.isSharedCdnAllowed(),
                        "whitelistDomainCount" to wl.ruleCount(),
                        "whitelistAppCount" to wl.getDeviceCatalog().apps.size,
                        "whitelistHasCustomCatalog" to wl.hasSavedDeviceCatalog(),
                        "whitelistAuditCount" to audit.size,
                        "whitelistAuditDropped" to com.ejemplo.locksuite.mdm.WhitelistManager.auditDropped(),
                        "whitelistDecisions" to decisions
                    )
                )
                try {
                    FirebaseDatabase.getInstance()
                        .getReference("devices/${deviceId(ctx)}/whitelistAudit")
                        .setValue(auditMap)
                        .addOnFailureListener { e ->
                            android.util.Log.e("FirebaseDeviceSync", "Lista blanca: no se pudo publicar la auditoría: ${e.message}", e)
                        }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "Lista blanca: syncWhitelistState falló: ${e.message}", e)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DETECTOR DE NAVEGADORES EMBEBIDOS (10/9/2026, B.60)
    // ─────────────────────────────────────────────────────────────────────────

    /** Firma de la última auditoría publicada, para no reescribir el mismo nodo. */
    @Volatile private var lastIabSignature: String = ""

    /**
     * Publica al panel el estado del detector y lo que anotó.
     *
     * **La auditoría es la parte que hace usable el modo entero**, igual que en la
     * lista blanca (B.53): sin ella, encender el detector es apostar a ciegas sobre
     * un universo de apps abierto. Con ella, se enciende en simulación, se usa el
     * equipo unos días, y el panel muestra la lista exacta de lo que se habría
     * bloqueado, con el motivo de cada una.
     *
     * Mismo criterio de ahorro que `syncWhitelistState`: si no cambió nada, se
     * publican solo los escalares y se saltea el nodo grande. No gastar datos
     * móviles del usuario final por costumbre (B.30).
     */
    fun syncEmbeddedBrowserState(context: Context) {
        val ctx = context.applicationContext
        try {
            val pm = PolicyManager(ctx)
            val anotado = com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.instantanea()
            val firma = "${anotado.size}:${anotado.sumOf { it.veces }}:${anotado.count { it.antiLoopTriggered }}:${anotado.joinToString(",") { "${it.packageName}:${it.effectiveMode}:${it.detectedUrl}" }}"
            val escalares = mapOf(
                "iabFinderEnabled" to pm.isEmbeddedBrowserFinderEnabled(),
                "iabFinderSimulation" to pm.isEmbeddedBrowserSimulation(),
                "iabFinderMode" to pm.getEmbeddedBrowserMode(),
                "iabFinderStrict" to (
                    pm.getEmbeddedBrowserMode() ==
                        com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.MODE_STRICT
                    ),
                "iabAppModes" to com.ejemplo.locksuite.mdm.WebViewBlockManager.getAllAppModes(ctx)
                    .entries.associate { (pkg, mode) -> pkg.replace(".", "_") to mode },
                "iabFinderCount" to anotado.size,
                "iabFinderDropped" to com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.descartadas()
            )
            if (firma == lastIabSignature) {
                withAuth { writeFields(ctx, escalares) }
                return
            }
            lastIabSignature = firma
            val mapa = mutableMapOf<String, Any>()
            for (a in anotado) {
                // Las claves de Firebase no admiten `.` — mismo patrón que la
                // auditoría de la lista blanca y que las solicitudes de apps.
                val entry = mutableMapOf<String, Any>(
                    "packageName" to a.packageName,
                    "reason" to a.motivo,
                    "blocked" to a.bloqueado,
                    "hits" to a.veces,
                    "effectiveMode" to a.effectiveMode,
                    "antiLoopTriggered" to a.antiLoopTriggered
                )
                if (a.activityClass.isNotBlank()) entry["activityClass"] = a.activityClass
                if (a.detectedUrl.isNotBlank()) entry["detectedUrl"] = a.detectedUrl
                mapa[a.packageName.replace(".", "_")] = entry
            }
            withAuth {
                writeFields(ctx, escalares)
                try {
                    FirebaseDatabase.getInstance()
                        .getReference("devices/${deviceId(ctx)}/embeddedBrowserAudit")
                        .setValue(mapa)
                        .addOnFailureListener { e ->
                            android.util.Log.e("FirebaseDeviceSync", "IAB: no se pudo publicar la auditoría: ${e.message}", e)
                        }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "IAB: syncEmbeddedBrowserState falló: ${e.message}", e)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SOLICITUDES DE APPS (10/9/2026, B.59) — ver mdm/AppRequestManager.kt
    // ─────────────────────────────────────────────────────────────────────────
    //
    // El usuario pide desde la Tienda, el administrador aprueba desde el panel.
    // Toda la DECISIÓN vive en AppRequestManager, que es Kotlin puro y tiene banco
    // de pruebas; acá está solamente la parte que habla con Firebase.
    //
    // ⚠️ El nodo `devices/<id>/appRequests` NO decide si una app se puede instalar.
    // Eso lo decide `globalSettings/allowedPackages`, que solo escribe un
    // administrador autenticado. Un equipo que se inventara `status: "approved"` en
    // su propio subárbol no consigue nada. Ver el encabezado de AppRequestManager.

    /** Lee los pedidos de este equipo. `onResult` corre en el hilo que traiga Firebase. */
    fun leerSolicitudesApp(
        context: Context,
        onResult: (List<com.ejemplo.locksuite.mdm.AppRequestManager.Solicitud>) -> Unit
    ) {
        val ctx = context.applicationContext
        try {
            withAuth {
                FirebaseDatabase.getInstance()
                    .getReference("devices/${deviceId(ctx)}/appRequests")
                    .get()
                    .addOnSuccessListener { snap -> onResult(parsearSolicitudes(snap)) }
                    .addOnFailureListener { e ->
                        android.util.Log.e("FirebaseDeviceSync", "Solicitudes: no se pudieron leer: ${e.message}", e)
                        // Lista vacía y no un error mudo: la Tienda tiene que poder
                        // abrirse igual, solo que sin el estado de los pedidos.
                        onResult(emptyList())
                    }
            }
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "Solicitudes: leerSolicitudesApp falló: ${e.message}", e)
            onResult(emptyList())
        }
    }

    private fun parsearSolicitudes(
        snap: com.google.firebase.database.DataSnapshot
    ): List<com.ejemplo.locksuite.mdm.AppRequestManager.Solicitud> =
        snap.children.mapNotNull { hijo ->
            // El nombre real se lee del campo `packageName` y NO de la clave: la clave
            // cambia `.` por `_` y esa transformación no es reversible cuando el
            // paquete ya tenía un `_` (está afirmado en el banco de pruebas).
            val pkg = hijo.child("packageName").getValue(String::class.java)
                ?: hijo.key?.replace("_", ".")
                ?: return@mapNotNull null
            com.ejemplo.locksuite.mdm.AppRequestManager.Solicitud(
                packageName = pkg,
                label = hijo.child("label").getValue(String::class.java) ?: pkg,
                estado = hijo.child("status").getValue(String::class.java)
                    ?: com.ejemplo.locksuite.mdm.AppRequestManager.PENDIENTE,
                pedidaEnMs = hijo.child("requestedAt").getValue(Long::class.java) ?: 0L,
                resueltaEnMs = hijo.child("resolvedAt").getValue(Long::class.java) ?: 0L,
                avisada = hijo.child("notified").getValue(Boolean::class.java) ?: false,
                // B.101: "play" si el pedido salió de la Tienda Play; vacío = tienda vieja.
                fuente = hijo.child("store").getValue(String::class.java) ?: ""
            )
        }

    /**
     * Manda un pedido. Devuelve **siempre** un veredicto, haya entrado o no — un botón
     * que no dice nada es el bug de B.28/B.42/B.54. El texto para el usuario sale de
     * `AppRequestManager.motivo(veredicto, idioma)`, y el banco de pruebas afirma que
     * ningún veredicto se queda sin texto en ninguno de los tres idiomas.
     *
     * Devolver el veredicto y no el texto es lo que le permite a la pantalla saber si
     * el pedido **entró de verdad** (y recién ahí pintar el botón como "Pedida"). Con
     * un String no se podía distinguir "entró" de "no entró" sin comparar cadenas.
     *
     * La decisión la toma [com.ejemplo.locksuite.mdm.AppRequestManager.decidir] con lo
     * que la pantalla ya tiene cargado — no se vuelve a consultar la red para decidir,
     * porque la Tienda ya leyó `allowedPackages` y los pedidos al abrirse. Y se toma
     * **acá adentro** a propósito: si la pantalla decidiera y después llamara a
     * escribir, tarde o temprano aparece un camino que escribe sin decidir.
     */
    fun enviarSolicitudApp(
        context: Context,
        paqueteCrudo: String?,
        etiqueta: String,
        nota: String?,
        permitidas: Set<String>,
        existentes: Collection<com.ejemplo.locksuite.mdm.AppRequestManager.Solicitud>,
        fuente: String? = null
    ): com.ejemplo.locksuite.mdm.AppRequestManager.Veredicto {
        val ctx = context.applicationContext
        val veredicto = com.ejemplo.locksuite.mdm.AppRequestManager.decidir(
            paqueteCrudo, permitidas, existentes, System.currentTimeMillis()
        )
        if (veredicto != com.ejemplo.locksuite.mdm.AppRequestManager.Veredicto.OK) return veredicto

        // decidir() ya devolvió OK, así que normalizarPaquete no puede dar null acá.
        val paquete = com.ejemplo.locksuite.mdm.AppRequestManager.normalizarPaquete(paqueteCrudo)
            ?: return com.ejemplo.locksuite.mdm.AppRequestManager.Veredicto.PAQUETE_INVALIDO
        val clave = com.ejemplo.locksuite.mdm.AppRequestManager.claveFirebase(paquete)
        val cuerpo = com.ejemplo.locksuite.mdm.AppRequestManager.cuerpo(
            paquete, etiqueta, nota, System.currentTimeMillis(), fuente
        )
        try {
            withAuth {
                FirebaseDatabase.getInstance()
                    .getReference("devices/${deviceId(ctx)}/appRequests/$clave")
                    .setValue(cuerpo)
                    .addOnFailureListener { e ->
                        android.util.Log.e("FirebaseDeviceSync", "Solicitudes: no se pudo escribir $clave: ${e.message}", e)
                    }
            }
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "Solicitudes: enviarSolicitudApp falló: ${e.message}", e)
        }
        return veredicto
    }

    /**
     * Lo que dispara el comando FCM `SYNC_APP_REQUESTS`: busca pedidos ya contestados
     * que el usuario todavía no vio, le avisa, y los marca como avisados.
     *
     * **Por qué hace falta un aviso y no alcanza con que la Tienda lo muestre:** el
     * usuario pidió una app y no tiene forma de saber cuándo le contestaron. Sin esto,
     * la única manera de enterarse es volver a abrir la Tienda a ver si cambió — que es
     * el mismo modo de falla mudo que B.54 arregló en la actualización de apps.
     */
    fun revisarSolicitudesResueltas(context: Context): Boolean {
        val ctx = context.applicationContext
        return try {
            val ref = FirebaseDatabase.getInstance()
                .getReference("devices/${deviceId(ctx)}/appRequests")
            val latch = java.util.concurrent.CountDownLatch(1)
            var ok = false
            withAuth {
                ref.get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            val avisos = com.ejemplo.locksuite.mdm.AppRequestManager
                                .avisosPendientes(parsearSolicitudes(snap))
                            for (aviso in avisos) {
                                avisarSolicitudResuelta(ctx, aviso)
                                ref.child(com.ejemplo.locksuite.mdm.AppRequestManager.claveFirebase(aviso.packageName))
                                    .child("notified")
                                    .setValue(true)
                            }
                            ok = true
                        } catch (e: Exception) {
                            android.util.Log.e("FirebaseDeviceSync", "Solicitudes: error avisando: ${e.message}", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.e("FirebaseDeviceSync", "Solicitudes: no se pudo leer appRequests: ${e.message}", e)
                        latch.countDown()
                    }
            }
            // Mismo tope que pullWhitelistConfig: corre en un hilo de IO lanzado por el
            // propio comando FCM, nunca en el principal ni en el lector del túnel.
            latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
            ok
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "Solicitudes: revisarSolicitudesResueltas falló: ${e.message}", e)
            false
        }
    }

    private const val CANAL_SOLICITUDES = "locksuite_app_requests"

    private fun avisarSolicitudResuelta(
        context: Context,
        aviso: com.ejemplo.locksuite.mdm.AppRequestManager.Aviso
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val canal = android.app.NotificationChannel(
                    CANAL_SOLICITUDES,
                    "Pedidos de apps",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Avisa cuando el administrador contesta un pedido de app"
                    setShowBadge(true)
                }
                nm.createNotificationChannel(canal)
            }
            // El texto sale de AppRequestManager (probado, en los tres idiomas) y nombra la
            // tienda de donde salió el pedido: la vieja o la Tienda Play.
            val (titulo, texto) = com.ejemplo.locksuite.mdm.AppRequestManager
                .textoAviso(aviso, LocaleManager.getLang())
            // Un id por paquete: si hay tres pedidos contestados salen tres avisos y no
            // uno pisando al anterior. `hashCode()` puede ser negativo y eso está bien,
            // el id de notificación es un Int cualquiera mientras sea estable.
            val id = 47_000 + (aviso.packageName.hashCode() and 0xFFFF)
            val n = androidx.core.app.NotificationCompat.Builder(context, CANAL_SOLICITUDES)
                .setContentTitle(titulo)
                .setContentText(texto)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(texto))
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
            nm.notify(id, n)
        } catch (e: Exception) {
            // Que no se pueda notificar NO puede tumbar el ciclo: el estado igual queda
            // guardado y la Tienda lo va a mostrar la próxima vez que se abra.
            android.util.Log.w("FirebaseDeviceSync", "Solicitudes: no se pudo notificar: ${e.message}")
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PERFILES GUARDADOS EN LA NUBE (9/9/2026) — ver mdm/EnrollmentProfiles.kt
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Baja un perfil de `globalSettings/profiles/<id>` y lo aplica. Lo dispara el comando
     * FCM `APPLY_PROFILE`, que lleva **solo el id**.
     *
     * ─────────────────────────────────────────────────────────────────────────
     * POR QUÉ EL PERFIL NO PUEDE SEGUIR VIAJANDO POR FCM — ESTÁ MEDIDO
     * ─────────────────────────────────────────────────────────────────────────
     *
     * `sendCommandV8` rechaza con HTTP 413 cualquier `presetJson` de más de 3.000 bytes,
     * porque el `data` de un mensaje FCM tiene un tope duro de ~4 KB. El perfil completo
     * de políticas de hoy pesa **2.009 bytes** — el 67 % del tope. Agregarle lo que B.28
     * dejó anotado como faltante (apps suspendidas, apps ocultas, los interruptores de la
     * lista blanca) lo lleva a **3.580 bytes**: rechazado.
     *
     * O sea que **el perfil completo nunca pudo viajar por FCM**, y B.28 tenía razón sin
     * saber cuánto le faltaba. Esta ruta lo saca de ahí: el dato queda en la base y por
     * FCM va el aviso. Es exactamente el patrón que estrenó la lista blanca en B.53, que
     * es el que hay que usar de acá en adelante para cualquier configuración grande.
     *
     * ─────────────────────────────────────────────────────────────────────────
     * POR QUÉ EL PERFIL SE GUARDA COMO UNA CADENA Y NO COMO UN OBJETO ANIDADO
     * ─────────────────────────────────────────────────────────────────────────
     *
     * Porque **Realtime Database no devuelve el mismo objeto que le diste**: descarta los
     * arrays vacíos (la clave desaparece), no conserva el orden y puede cambiarte el tipo
     * numérico. El perfil va firmado con HMAC sobre su forma canónica, así que
     * cualquiera de esas tres cosas rompe la firma y el equipo rechaza el perfil con
     * "archivo alterado". **Eso ya pasó y costó una sesión entera: es literalmente B.28**,
     * donde casi ningún perfil creado desde el panel se podía aplicar.
     *
     * Guardándolo como `json` —una cadena— la base no puede tocar el contenido: vuelve
     * byte por byte y la firma verifica. Es una decisión de una línea que hace imposible
     * toda esa clase de bug.
     *
     * Estructura esperada:
     * ```
     * globalSettings/profiles/<id> = { name: "…", createdAt: 123, json: "<el .locksuite entero>" }
     * ```
     *
     * @return true si se leyó, se verificó la firma y se aplicó.
     */
    fun pullAndApplyProfile(context: Context, profileId: String): Boolean {
        val ctx = context.applicationContext
        if (profileId.isBlank()) return false
        return try {
            val ref = FirebaseDatabase.getInstance()
                .getReference("globalSettings/profiles/$profileId")
            val latch = java.util.concurrent.CountDownLatch(1)
            var ok = false
            withAuth {
                ref.get()
                    .addOnSuccessListener(syncCallbackExecutor) { snap ->
                        try {
                            val json = snap.child("json").getValue(String::class.java)
                            if (json.isNullOrBlank()) {
                                android.util.Log.e(
                                    "FirebaseDeviceSync",
                                    "Perfil '$profileId': el nodo no tiene el campo 'json'."
                                )
                            } else {
                                // La firma la verifica importPolicyPresetJson(), que es el
                                // único lugar del proyecto que sabe hacerlo. Un perfil con
                                // firma inválida tira SecurityException y NO se aplica.
                                ok = com.ejemplo.locksuite.mdm.PolicyManager(ctx)
                                    .importPolicyPresetJson(json)
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("FirebaseDeviceSync", "Perfil '$profileId': error aplicando: ${e.message}", e)
                        } finally {
                            latch.countDown()
                        }
                    }
                    .addOnFailureListener(syncCallbackExecutor) { e ->
                        android.util.Log.e("FirebaseDeviceSync", "Perfil '$profileId': no se pudo leer: ${e.message}", e)
                        latch.countDown()
                    }
            }
            // Mismo tope que pullWhitelistConfig: esto corre en un hilo de IO lanzado por
            // el propio comando FCM, nunca en el hilo principal ni en el lector del túnel.
            latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
            if (ok) syncDeviceInfo(ctx)
            ok
        } catch (e: Exception) {
            android.util.Log.e("FirebaseDeviceSync", "pullAndApplyProfile falló: ${e.message}", e)
            false
        }
    }

    /** `withAuth` para otros archivos del paquete (el buzón de comandos). */
    fun runAuthenticated(action: () -> Unit) = withAuth(action)

    // ─────────────────────────────────────────────────────────────────────────
    // SINCRONIZACIÓN COALESCIDA  (22/9/2026)
    //
    // `syncDeviceInfo()` es la operación más cara del archivo: pide el token de FCM,
    // arma ~80 campos (cada uno escrito dos veces, arriba y en `info/`), consulta
    // `getUserRestrictions()` y enumera TODAS las apps del equipo para el mapa `apps`.
    // Hasta hoy se llamaba entera después de CADA comando del panel, y la ficha nueva
    // (celular.html) manda los cambios del carrito uno detrás de otro: 20 interruptores
    // eran 20 sincronizaciones completas seguidas, en un CAT S22 Flip de 2 GB.
    //
    // `requestSync()` junta todos los pedidos que caen dentro de SYNC_COALESCE_MS en UNA
    // sola sincronización, que lee el estado AL CORRER — así no se pierde ningún cambio:
    // lo que pase después de que arranca, dispara la siguiente.
    // ─────────────────────────────────────────────────────────────────────────

    private const val SYNC_COALESCE_MS = 2_500L
    private val syncPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val syncHandler: android.os.Handler by lazy {
        val t = android.os.HandlerThread("LockSuiteSync")
        t.start()
        android.os.Handler(t.looper)
    }

    fun requestSync(context: Context) {
        val ctx = context.applicationContext
        if (isSyncBlocked(ctx)) return
        if (!syncPending.compareAndSet(false, true)) return
        syncHandler.postDelayed({
            syncPending.set(false)
            if (isSyncBlocked(ctx)) return@postDelayed
            try {
                syncDeviceInfo(ctx)
            } catch (e: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "requestSync: ${e.message}")
            }
        }, SYNC_COALESCE_MS)
    }

    /** Relee la lista blanca y la política de apps del equipo, en un hilo propio. */
    fun pullWhitelistConfigAsync(context: Context) {
        val ctx = context.applicationContext
        if (isSyncBlocked(ctx)) return
        Thread({
            if (isSyncBlocked(ctx)) return@Thread
            try {
                pullWhitelistConfig(ctx)
            } catch (e: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "pullWhitelistConfigAsync: ${e.message}")
            }
        }, "LockSuiteWhitelistPull").start()
    }

    /** Relee la configuración de la Tienda Play, en un hilo propio. */
    fun pullPlayStoreConfigAsync(context: Context) {
        val ctx = context.applicationContext
        if (isSyncBlocked(ctx)) return
        Thread({
            if (isSyncBlocked(ctx)) return@Thread
            try {
                pullPlayStoreConfig(ctx)
            } catch (e: Exception) {
                android.util.Log.w("FirebaseDeviceSync", "pullPlayStoreConfigAsync: ${e.message}")
            }
        }, "LockSuitePlayStorePull").start()
    }

    private fun writeFields(context: Context, fields: Map<String, Any>) {
        val authUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
        val ref = FirebaseDatabase.getInstance().getReference("devices/${deviceId(context)}")
        val payload = mutableMapOf<String, Any>()
        fields.forEach { (key, value) ->
            payload[key] = value
            payload["info/$key"] = value
        }
        if (authUid.isNotEmpty()) {
            payload["ownerUid"] = authUid
            payload["info/ownerUid"] = authUid
        }
        payload["lastSeen"] = ServerValue.TIMESTAMP
        payload["info/lastSeen"] = ServerValue.TIMESTAMP
        try {
            ref.updateChildren(payload)
                .addOnFailureListener { it.printStackTrace() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * 1/11/2026 (B.104): la sesión anónima se abre UNA sola vez por arranque aunque la pidan
     * varios a la vez (latido, sincronización, token, buzón de comandos, PIN). Antes cada pedido
     * abría la suya, el "usuario actual" cambiaba de uid en el medio y las reglas —que atan
     * `devices/<id>` y `deviceSecrets/<id>` al uid que los creó— rechazaban lo que viniera después.
     * Ver SignInGate.
     */
    private val signInGate = SignInGate(
        isSignedIn = { FirebaseAuth.getInstance().currentUser != null },
        startSignIn = { done ->
            // Requiere Anonymous Auth habilitado en Firebase Console.
            FirebaseAuth.getInstance().signInAnonymously()
                .addOnSuccessListener { done(true) }
                .addOnFailureListener { e ->
                    // Loguear el error real para facilitar el diagnóstico
                    android.util.Log.e("FirebaseDeviceSync", "signInAnonymously falló: ${e.message}", e)
                    done(false)
                }
        },
        onError = { e -> android.util.Log.e("FirebaseDeviceSync", "acción autenticada falló: ${e.message}", e) }
    )

    private fun withAuth(action: () -> Unit) {
        // Con sesión corre al instante (no se re-autentica en cada ciclo). Sin sesión espera a que el
        // único intento en curso termine y corre igual aunque haya fallado —como antes—: algunas
        // acciones solo dejan rastro en el log y las que escriben vuelven a mirar si hay usuario.
        signInGate.run(action)
    }
}
