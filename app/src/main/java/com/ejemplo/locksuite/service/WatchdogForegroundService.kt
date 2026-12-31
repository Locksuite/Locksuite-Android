package com.ejemplo.locksuite.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.ejemplo.locksuite.worker.WatchdogWorker
import java.util.concurrent.TimeUnit

class WatchdogForegroundService : Service() {

    companion object {
        const val NOTIFICATION_ID = 9001
        const val CHANNEL_ID = "locksuite_watchdog_channel"
        @Volatile var temporaryPauseUntil: Long = 0L

        /** Notificación del aviso insistente de accesibilidad. Canal aparte, de alta prioridad. */
        const val NAG_NOTIFICATION_ID = 9003
        // Sufijo _v2: en Android 8+ un canal de notificación no se puede reconfigurar
        // por código una vez creado. La versión anterior lo creó sin vibración ni
        // bypass de "no molestar"; cambiando el id se crea uno nuevo con la
        // configuración correcta en vez de arrastrar el viejo para siempre.
        const val NAG_CHANNEL_ID = "locksuite_accessibility_nag_v2"

        /** Cada cuánto vuelve a aparecer el aviso. El dueño pidió 15-20 s. */
        private const val NAG_INTERVAL_MS = 18_000L

        /** Ritmo de la vigilancia de accesibilidad cuando todo está bien (pantalla prendida / apagada). */
        private const val ENFORCER_IDLE_MS = 60_000L
        private const val ENFORCER_SLEEP_MS = 180_000L
        private const val CHECK_ACTIVE_MS = 20_000L
        private const val CHECK_SLEEP_MS = 60_000L

        /**
         * Ritmo mientras la accesibilidad está caída. Más seguido porque es el momento
         * en que hay que corregir, y el equipo ya está inutilizado de todas formas.
         *
         * ⚠️ Este NO se tocó y no hay que tocarlo: es el que hace que la corrección sea
         * rápida cuando de verdad hace falta. Lo que se subió el 2/9 (de 20 s a 60 s) es
         * el ritmo del caso normal, ENFORCER_IDLE_MS, donde no está pasando nada.
         */
        private const val ENFORCER_FAST_MS = 5_000L

        /** Espera hasta poder confirmar una lectura nueva (el antirrebote del Enforcer es de 1,2 s). */
        private const val ENFORCER_CONFIRM_MS = 1_500L

        /**
         * Cada cuánto se reintenta arrancar la VPN y la marca de agua IGNORANDO los
         * espejos de estado en memoria. Cubre el caso raro de "el servicio está vivo pero
         * no sirve" (el túnel nunca se estableció, la ventana de la marca se perdió), que
         * un espejo booleano no puede ver. El caso común —el servicio se murió— lo detecta
         * el espejo al instante, porque se reinicia junto con el proceso.
         */
        private const val FORCE_RESTART_MS = 30 * 60_000L

        // ── Claves de los interruptores de "Protecciones de Accesibilidad" ──
        const val KEY_ACC_BOUNCE_SETTINGS = "acc_protect_bounce_settings"
        const val KEY_ACC_NAG = "acc_protect_nag"
        const val KEY_ACC_SUSPEND_ALL = "acc_protect_suspend_all"

        /**
         * Instancia viva del servicio, para poder pedirle una revisión inmediata.
         *
         * Motivo (18/8/2026): los interruptores de Protecciones de Accesibilidad solo
         * se hacían efectivos en el próximo ciclo del Watchdog, o sea **hasta 20
         * segundos después**. Quien los prueba toca el interruptor, mira el equipo, no
         * ve nada y concluye que no funcionan. Ahora el propio `PolicyManager` pide una
         * revisión al toque.
         */
        @Volatile private var instance: WatchdogForegroundService? = null

        @Volatile
        var running: Boolean = false
            private set

        @JvmStatic
        fun isRunning(): Boolean = running

        /**
         * Reaplica el modo primer plano / silencioso en la instancia viva si está corriendo,
         * tras cambiar `persistentNotificationsEnabled`.
         */
        @JvmStatic
        fun syncForegroundIfRunning() {
            instance?.syncForegroundFromPolicy(resetFallback = true)
        }

        /** Revisión inmediata del estado de accesibilidad. Segura si el servicio no corre. */
        @JvmStatic
        fun requestImmediateCheck() {
            val svc = instance ?: return
            // Se reinicia el antirrebote: quien llama acaba de cambiar algo a propósito,
            // así que no hay nada que "esperar a confirmar".
            com.ejemplo.locksuite.util.AccessibilityEnforcer.resetDebounce()
            svc.postBg {
                com.ejemplo.locksuite.util.Safe.guard("Watchdog.requestImmediateCheck") {
                    svc.checkAccessibilityStatus()
                }
                // Re-armar el ciclo con el ritmo que corresponda al estado nuevo.
                svc.rescheduleEnforcer(ENFORCER_FAST_MS)
            }
        }
    }

    private var lastBlockLaunchTime = 0L
    /** Desde cuándo suena una llamada, mientras la accesibilidad está caída. Ver RedScreenPolicy. */
    private var ringingSince: Long? = null
    private var lastSyncTime = 0L
    private var lastPrivateDnsEnforceTime = 0L
    private var lastPrivateDnsCheckAt = 0L

    /**
     * Último reintento FORZADO de arrancar VPN + marca de agua, ignorando los espejos de
     * estado. Ver el bloque de batería dentro de `checkRunnable`.
     */
    private var lastForcedServiceRestart = 0L
    private var lastNagAt = 0L
    /** ¿El ciclo del aviso ya está encolado? Evita duplicar el ritmo al re-armarlo. */
    private var nagArmed = false
    @Volatile private var nagNotificationPosted = true
    /** Cuántos avisos van en esta racha. Solo para que el texto cambie en cada uno. */
    private var nagCount = 0
    @Volatile private var workManagerScheduled = false
    @Volatile private var isScreenInteractive = true
    @Volatile private var promotedByFallback = false
    private var screenReceiverRegistered = false
    private var accessibilityObserver: android.database.ContentObserver? = null
    private var privateDnsObserver: android.database.ContentObserver? = null
    private val bgLock = Any()
    private var bgThread: android.os.HandlerThread? = null
    @Volatile private var bgHandler: android.os.Handler? = null
    @Volatile private var destroyed = false

    private fun postBg(r: Runnable) {
        if (destroyed) return
        bgHandler?.post(r)
    }

    private fun postBgDelayed(r: Runnable, delayMs: Long) {
        if (destroyed) return
        bgHandler?.postDelayed(r, delayMs)
    }

    private fun rescheduleEnforcer(delayMs: Long) {
        if (destroyed) return
        bgHandler?.let {
            it.removeCallbacks(enforcerRunnable)
            it.postDelayed(enforcerRunnable, delayMs)
        }
    }

    /**
     * Aviso insistente de accesibilidad apagada (interruptor `acc_protect_nag`).
     *
     * Va en su propio ciclo de 18 s y NO dentro del ciclo de 20 s del Watchdog: el
     * pedido del dueño era "cada 15-20 segundos", y engancharlo al ciclo grande
     * significaría rehacer todo el resto del trabajo del Watchdog solo para mostrar
     * una notificación. Este runnable solo se encola mientras el aviso hace falta y se
     * desencola apenas la accesibilidad vuelve, así que en el caso normal (todo bien)
     * no corre nunca.
     */
    private val nagRunnable = object : Runnable {
        override fun run() {
            // 7/11/2026 (B.112): cada paso con su red. Si `showAccessibilityNag()` lanzaba, además
            // de matar el proceso el aviso no se volvía a encolar nunca (`nagArmed` quedaba en true).
            val hayQueAvisar = try {
                shouldNag()
            } catch (t: Throwable) {
                com.ejemplo.locksuite.util.Safe.report("Watchdog.shouldNag", t)
                false
            }
            if (!hayQueAvisar) {
                com.ejemplo.locksuite.util.Safe.guard("Watchdog.cancelNag") { cancelNag() }
                return
            }
            com.ejemplo.locksuite.util.Safe.guard("Watchdog.showAccessibilityNag") { showAccessibilityNag() }
            // Se re-encola siempre acá, no desde el ciclo de 20 s del Watchdog: así el
            // ritmo del aviso es exactamente NAG_INTERVAL_MS y no queda a merced de
            // cuándo le toque correr al Watchdog.
            postBgDelayed(this, NAG_INTERVAL_MS)
        }
    }

    /**
     * Vigilancia de la accesibilidad, en su propio ciclo y a ritmo variable.
     *
     * Va SEPARADO del ciclo grande del Watchdog a propósito. El pedido del dueño fue
     * *"tendría que detectar todo el tiempo si está activada la accesibilidad, y según
     * eso suspender/desuspender las apps"*, y acelerar el ciclo grande para lograrlo
     * habría multiplicado por cuatro también el trabajo caro que hace (sincronizar con
     * Firebase, reimponer DNS privado, revisar la VPN y la marca de agua). Esto en
     * cambio es barato: con la accesibilidad activa —el 99,9 % del tiempo— es una
     * consulta al AccessibilityManager y una comparación, y ni siquiera enumera apps.
     *
     * El ritmo se adapta solo: **60 s** cuando todo está bien, 5 s mientras la
     * accesibilidad está caída, que es cuando conviene corregir rápido y el equipo está de
     * todas formas inutilizable. Y además hay TRES avisos instantáneos que no cuestan nada:
     * el ContentObserver de este servicio y el propio servicio de accesibilidad, que avisa
     * al conectarse y al destruirse. O sea que este ciclo es la red de seguridad, no el
     * mecanismo principal.
     *
     * ⚠️ 2/9/2026 — EL RITMO NORMAL PASÓ DE 20 s A 60 s, Y HAY QUE SER PRECISO SOBRE QUÉ
     * SE PIERDE, PORQUE CONTRADICE EN APARIENCIA EL PEDIDO DEL 18/8 ("detectar todo el
     * tiempo"). No se pierde nada de la detección: apagar la accesibilidad desde Ajustes
     * dispara el `ContentObserver` sobre `ENABLED_ACCESSIBILITY_SERVICES` y el `onDestroy()`
     * del propio servicio, y los dos son **instantáneos**. Este ciclo nunca fue el que
     * detecta: es el que cubre el caso en que ninguna de esas dos señales llegue (el
     * sistema mata el servicio sin avisar, por ejemplo). Para ESE caso residual, la ventana
     * pasa de hasta 20 s a hasta 60 s — y en cuanto detecta, el ciclo se acelera solo a 5 s.
     * A cambio se ahorran 2.880 consultas al AccessibilityManager por día.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            com.ejemplo.locksuite.util.Safe.guard("Watchdog.screenReceiver") {
                val action = intent?.action ?: return
                when (action) {
                    Intent.ACTION_SCREEN_ON -> {
                        isScreenInteractive = true
                        postBg {
                            com.ejemplo.locksuite.util.Safe.guard("Watchdog.screenOn") {
                                val offlineRom = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()
                                if (!offlineRom) {
                                    com.ejemplo.locksuite.util.CommandMailbox.resumeLiveChannelIfNeeded(applicationContext)
                                    val nowEl = android.os.SystemClock.elapsedRealtime()
                                    if (nowEl - lastSyncTime > 180_000L) {
                                        lastSyncTime = nowEl
                                        try {
                                            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncLastSeenOnly(applicationContext)
                                        } catch (e: Exception) {
                                            e.printStackTrace()
                                        }
                                    }
                                }
                                bgHandler?.let { h ->
                                    h.removeCallbacks(checkRunnable)
                                    h.post(checkRunnable)
                                }
                            }
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenInteractive = false
                        postBg {
                            com.ejemplo.locksuite.util.Safe.guard("Watchdog.screenOff") {
                                if (!isDeviceCharging(applicationContext)) {
                                    com.ejemplo.locksuite.util.CommandMailbox.pauseLiveChannelForSleep(applicationContext)
                                }
                            }
                        }
                    }
                    Intent.ACTION_POWER_CONNECTED -> {
                        postBg {
                            com.ejemplo.locksuite.util.Safe.guard("Watchdog.powerConnected") {
                                com.ejemplo.locksuite.util.CommandMailbox.resumeLiveChannelIfNeeded(applicationContext)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isDeviceCharging(ctx: Context): Boolean = try {
        val batt = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = batt?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        plugged != 0
    } catch (_: Throwable) {
        false
    }

    private fun nextCheckDelayMs(): Long {
        if (isScreenInteractive) return CHECK_ACTIVE_MS
        val ctx = applicationContext
        val urgente = try {
            com.ejemplo.locksuite.util.BootGate.isActive(ctx) ||
                com.ejemplo.locksuite.mdm.TempInstallWindowManager.isActive(ctx) ||
                com.ejemplo.locksuite.mdm.TempSuspendManager.isActive(ctx) ||
                com.ejemplo.locksuite.mdm.GracePeriodManager.isActive(ctx)
        } catch (_: Throwable) {
            true
        }
        return if (urgente) CHECK_ACTIVE_MS else CHECK_SLEEP_MS
    }

    private val enforcerRunnable = object : Runnable {
        override fun run() {
            var verdict: com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict? = null
            try {
                verdict = checkAccessibilityStatus()
            } catch (e: Exception) {
                e.printStackTrace()
            }
            val effectiveVerdict = verdict ?: com.ejemplo.locksuite.util.AccessibilityEnforcer.lastVerdict
            val runningHint = if (effectiveVerdict == com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.OK) true else null
            // 7/11/2026 (B.112) — Autorreparación del zombi (habilitada en Ajustes pero sin enlazar).
            // Con la accesibilidad OK salta IPC extra usando runningHint; nunca lanza.
            com.ejemplo.locksuite.util.AccessibilityZombieHealer.tick(applicationContext, runningHint)
            val violada = effectiveVerdict == com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.VIOLATED
            val delay = when {
                // 30/12/2026 (B.173): hay una lectura nueva sin confirmar (recién arrancó el
                // proceso, o la accesibilidad acaba de caerse). Se vuelve a mirar apenas pasa el
                // antirrebote, en vez de esperar un ciclo normal entero (60 o 180 s). Con la protección
                // desactivada no se lee nada, así que esa lectura no se confirmaría nunca.
                verdict != com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.NOT_APPLICABLE &&
                    com.ejemplo.locksuite.util.AccessibilityEnforcer.hasUnconfirmedReading() -> ENFORCER_CONFIRM_MS
                violada -> ENFORCER_FAST_MS
                isScreenInteractive -> ENFORCER_IDLE_MS
                else -> ENFORCER_SLEEP_MS
            }
            postBgDelayed(this, delay)
        }
    }

    private val checkRunnable = object : Runnable {
        /**
         * 7/11/2026 (B.112): el ciclo se re-encola en un `finally`. Antes el `postDelayed` era la
         * última línea del cuerpo, así que una excepción en cualquier paso, además de matar el
         * proceso, cortaba para siempre el latido, el arranque protegido y la vigilancia de la VPN.
         */
        override fun run() {
            try {
                runCycle()
            } catch (t: Throwable) {
                com.ejemplo.locksuite.util.Safe.report("Watchdog.checkRunnable", t)
            } finally {
                postBgDelayed(this, nextCheckDelayMs())
            }
        }

        private fun runCycle() {
            // 19/11/2026 (B.125, T3.2): alarma de rescate, siempre hacia adelante (casi siempre es una
            // comparación en memoria). Si el proceso muere y nadie lo revive, suena y lo levanta.
            // Ver util/ProcessHealth.kt.
            com.ejemplo.locksuite.util.ProcessHealth.scheduleRescueIfDue(applicationContext)

            // Arranque protegido: liberar la red si el filtro ya está listo, o si venció
            // la ventana de seguridad. Ver util/BootGate.kt.
            try {
                com.ejemplo.locksuite.util.BootGate.tick(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            // Un proxy puesto a mano en el Wi-Fi no puede saltear el filtro (Android 7 a 9). La VPN
            // lo mira en cada cambio de red; esto es la red de seguridad.
            com.ejemplo.locksuite.util.NetworkProxyGuard.reconcile(applicationContext)

            // Período de gracia: acá se chequea para que el cierre se sienta puntual
            // (hasta 20 s de retraso en vez de hasta 15 min). Quien lo GARANTIZA es el
            // WatchdogWorker, que sobrevive a que muera el proceso; esto es comodidad.
            // Sin período activo son dos lecturas de preferencias. Ver GracePeriodManager.
            try {
                com.ejemplo.locksuite.mdm.GracePeriodManager.checkAndHarden(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            try {
                com.ejemplo.locksuite.mdm.TempInstallWindowManager.checkAndExpire(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            try {
                com.ejemplo.locksuite.mdm.TempSuspendManager.checkAndExpire(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // ── BATERÍA (2/9/2026) ────────────────────────────────────────────────────
            // Los dos bloques de abajo hacían un startForegroundService() en CADA ciclo de
            // 20 s: 4.320 arranques por día de la VPN y otros tantos de la marca de agua,
            // los dos para servicios que ya estaban corriendo. Cada uno es una transacción
            // Binder contra ActivityManagerService que despierta al proceso y lo obliga a
            // reafirmar el primer plano. Ahora se consulta primero un espejo en memoria
            // (`isTunnelRunning` / `isRunning`), que no cuesta nada, y solo se arranca de
            // verdad cuando hace falta.
            //
            // Se conserva un reintento FORZADO cada FORCE_RESTART_MS, para el caso en que
            // el servicio esté vivo pero inútil (el túnel no llegó a establecerse, la
            // ventana de la marca de agua se perdió). O sea: se ahorra el 97 % de los
            // arranques sin perder la auto-reparación, solo dilatándola a lo sumo 5 min en
            // ese caso raro — el caso común, "el servicio se murió", lo detecta el espejo
            // al instante porque se reinicia con el proceso.
            val nowUptime = android.os.SystemClock.elapsedRealtime()
            val forceServiceRestart = nowUptime - lastForcedServiceRestart > FORCE_RESTART_MS
            if (forceServiceRestart) lastForcedServiceRestart = nowUptime

            // Garantizar que la VPN Kosher siga ejecutándose si alguna política la requiere
            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(
                applicationContext, forceServiceRestart
            )

            // ── SALUD DEL TÚNEL (6/9/2026, B.49) ──────────────────────────────────────
            // `ensureVpnRunning` de arriba responde "¿el servicio está vivo?". Esto
            // responde la pregunta que faltaba: "¿el túnel está recibiendo tráfico de
            // verdad?". No son lo mismo, y esa diferencia es la que dejó al equipo del
            // dueño sin internet con LockSuite reportando todo en verde: el hilo lector
            // estaba vivo y bloqueado en read(), sobre una interfaz a la que el sistema
            // no le enrutaba ni un paquete.
            //
            // En el caso normal esto son dos lecturas atómicas y una resta. Solo cuando
            // detecta algo consulta el estado de pantalla y de red, y recién ahí pide la
            // reparación. Ver KosherVpnService.tunnelHealth()/healIfBroken().
            try {
                com.ejemplo.locksuite.service.KosherVpnService.healIfBroken(applicationContext)
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // Garantizar que la marca de agua flotante siga ejecutándose si está activa o si el launcher está activo
            try {
                if (isScreenInteractive && (forceServiceRestart || !WatermarkService.isRunning)) {
                    val policyManager = com.ejemplo.locksuite.mdm.PolicyManager(applicationContext)
                    val wantWatermark = com.ejemplo.locksuite.mdm.WatermarkConfig.isEnabled(applicationContext) ||
                        (!policyManager.isLockSuiteSuspended() && policyManager.isKosherLauncherEnabled())
                    if (wantWatermark && Settings.canDrawOverlays(applicationContext)) {
                        val watermarkIntent = Intent(applicationContext, WatermarkService::class.java)
                        com.ejemplo.locksuite.util.ManagedServiceStarter.start(applicationContext, watermarkIntent)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // Sincronizar observadores de limpieza de videos/GIFs de WhatsApp (acoplado a whatsappMediaBalancedBlocked)
            try {
                com.ejemplo.locksuite.mdm.WhatsAppMediaCleaner.sync(applicationContext)
            } catch (_: Throwable) {}


            // Re-imponer "DNS Privado = Desactivado" cada 60s (o 30 min si DISALLOW_CONFIG_PRIVATE_DNS está cubierto).
            // B.133: separar `lastPrivateDnsCheckAt` (chequeo de 60 s) de `lastPrivateDnsEnforceTime` (30 min),
            // para no reevaluar `shouldVpnBeRunning()` cada 20 s durante 29 min cuando `cubierto == true`.
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (nowElapsed - lastPrivateDnsCheckAt > 60_000L) {
                lastPrivateDnsCheckAt = nowElapsed
                if (com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(applicationContext)) {
                    try {
                        val pm = com.ejemplo.locksuite.mdm.PolicyManager(applicationContext)
                        val spec = com.ejemplo.locksuite.mdm.PolicySpec.byId("privateDns")
                        val cubierto = spec != null && spec.supportedHere &&
                            pm.isExtraRestrictionEnabled(spec)
                        val intervalo = if (cubierto) 30 * 60_000L else 60_000L
                        if (nowElapsed - lastPrivateDnsEnforceTime > intervalo) {
                            lastPrivateDnsEnforceTime = nowElapsed
                            pm.disablePrivateDns()
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                } else {
                    lastPrivateDnsEnforceTime = nowElapsed
                }
            }

            // Latido para el estado "En línea" del panel (cada 3 min con pantalla encendida; con pantalla
            // apagada lo mantiene WatchdogWorker en ventanas Doze y al encender pantalla recupera al instante).
            if (!com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (isScreenInteractive && now - lastSyncTime > 180_000L) {
                    lastSyncTime = now
                    try {
                        com.ejemplo.locksuite.util.FirebaseDeviceSync.syncLastSeenOnly(applicationContext)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                // 26/10/2026 (B.95) — Buzón de comandos EN VIVO para los equipos sin FCM.
                // Sin FCM, el buzón es la única vía de un comando del panel, y hasta hoy se
                // revisaba cada 15 min (Worker): "le mando y no pasa nada". Esto pone o saca
                // un listener sobre devices/<id>/pendingCommands según el equipo tenga FCM o
                // no. En el caso normal (con FCM) son dos lecturas de preferencias. Ver
                // util/CommandMailbox.kt.
                try {
                    com.ejemplo.locksuite.util.CommandMailbox.ensureLiveChannel(applicationContext)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (!workManagerScheduled) {
                scheduleWorkManagerWatchdog()
            }
        }
    }

    private fun ensureForeground() {
        createNotificationChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (inner: Exception) {
                com.ejemplo.locksuite.util.Safe.report("Watchdog.ensureForeground", inner)
            }
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) { }
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) { }
    }

    /**
     * Decide entre promover a primer plano (notificación persistente) o correr en modo
     * silencioso según `persistentNotificationsEnabled` y el estado de fallback del llamador.
     */
    fun syncForegroundFromPolicy(resetFallback: Boolean = false) {
        if (resetFallback) promotedByFallback = false
        val policyEnabled = com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.isEnabled(this)
        when (com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.computeForegroundAction(
            policyEnabled = policyEnabled,
            requiredByCallerFallback = promotedByFallback
        )) {
            com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.ForegroundAction.PROMOTE_FOREGROUND -> {
                ensureForeground()
            }
            com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION -> {
                stopForegroundCompat()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        instance = this
        com.ejemplo.locksuite.diag.DiagLog.i("watchdog", "Servicio de vigilancia (Watchdog) creado")
        val policyEnabled = com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.isEnabled(this)
        val pendingFg = com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.consumePendingForegroundStart(
            WatchdogForegroundService::class.java.name
        )
        promotedByFallback = !policyEnabled && pendingFg
        if (policyEnabled || pendingFg) {
            ensureForeground()
        }
        // 7/11/2026 (B.112) — si este proceso nació con el equipo bloqueado, completar YA la
        // inicialización (Firebase, idioma, etc.) en vez de esperar a ACTION_USER_UNLOCKED.
        // Ver LockSuiteApplication.ensureUnlockedInit.
        com.ejemplo.locksuite.LockSuiteApplication.ensureUnlockedInit(this, "Watchdog creado")
        val purgado = if (com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(this)) {
            try {
                com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this).getBoolean("locksuite_purged", false)
            } catch (t: Throwable) {
                com.ejemplo.locksuite.util.Safe.report("Watchdog.onCreate", t)
                false
            }
        } else {
            false
        }
        if (purgado) {
            running = false
            stopSelf()
            return
        }

        isScreenInteractive = try {
            (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        } catch (_: Throwable) {
            true
        }
        if (!screenReceiverRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(screenReceiver, filter)
                }
                screenReceiverRegistered = true
            } catch (_: Exception) { }
        }

        val thread = android.os.HandlerThread("WatchdogBg").apply { start() }
        val handler = android.os.Handler(thread.looper)
        synchronized(bgLock) {
            bgThread = thread
            bgHandler = handler
        }
        running = true
        instance = this
        scheduleWorkManagerWatchdog()
        handler.post(checkRunnable)
        handler.post(enforcerRunnable)

        val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val masterUri = Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED)
        accessibilityObserver = object : android.database.ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                // Este observador dispara con CADA escritura de la lista de servicios de
                // accesibilidad, incluidas las intermedias de una transición. Por eso NO
                // se salta el antirrebote: se limita a despertar la revisión, y quien
                // decide si el estado cambió de verdad es el reconciliador.
                // 7/11/2026 (B.112): con red. Este aviso llega justo en el arranque y en cada
                // transición, que es cuando el DevicePolicyManager más falla, y una excepción
                // acá mataba el proceso —con la accesibilidad recién enlazada—.
                com.ejemplo.locksuite.util.Safe.guard("Watchdog.onChange") { checkAccessibilityStatus() }
                // Re-armar el ciclo con el ritmo que corresponda al estado nuevo.
                rescheduleEnforcer(1_500L)
                // Si el arranque protegido estaba esperando justamente a que se
                // activara la accesibilidad, liberar en el acto en vez de esperar
                // hasta 20 s al próximo ciclo.
                try {
                    com.ejemplo.locksuite.util.BootGate.tick(applicationContext)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        try {
            contentResolver.registerContentObserver(uri, false, accessibilityObserver!!)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            contentResolver.registerContentObserver(masterUri, false, accessibilityObserver!!)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        // El DNS privado deja ciego al filtro. Si alguien lo prende se apaga en el momento: con solo la vuelta
        // de 60 s quedaba un minuto sin filtrar cada vez (30/12/2026, B.173). Importa sobre todo en Android 9,
        // donde no existe la restricción que impide tocarlo.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val observer = object : android.database.ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    com.ejemplo.locksuite.util.Safe.guard("Watchdog.privateDns") {
                        if (com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(applicationContext)) {
                            com.ejemplo.locksuite.mdm.PolicyManager(applicationContext).disablePrivateDns()
                        }
                    }
                }
            }
            try {
                contentResolver.registerContentObserver(Settings.Global.getUriFor("private_dns_mode"), false, observer)
                privateDnsObserver = observer
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Marcar en línea y sincronizar estado en segundo plano (sin bloquear onCreate)
        if (!com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
            handler.post {
                try {
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.syncLastSeenOnly(applicationContext)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                try {
                    com.ejemplo.locksuite.util.FirebaseDeviceSync.requestSync(applicationContext)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    /**
     * Estado de la exigencia de Accesibilidad.
     *
     * ⚠️ CAMBIO IMPORTANTE DEL 18/8/2026 — POR QUÉ ESTO DEVUELVE `adminSession` EN VEZ
     * DE TRAGARSE TODO.
     *
     * La versión anterior devolvía `null` (o sea "no hacer nada") cuando había una
     * sesión de administrador abierta. Eso rompía las protecciones justo cuando alguien
     * las probaba: la sesión dura CINCO MINUTOS desde que ingresás el PIN, y para tocar
     * los interruptores en la app hay que ingresar el PIN. O sea que el dueño encendía
     * "suspender todas las apps", iba a Ajustes, apagaba la accesibilidad… y no pasaba
     * nada, porque su propia sesión estaba suprimiendo la protección. Reporte textual:
     * *"las otras 2 no funcionan"*. Funcionaban; estaban calladas.
     *
     * Ahora la sesión de administrador suprime ÚNICAMENTE la pantalla roja a pantalla
     * completa —para que el administrador pueda trabajar sin que se le tire encima— y
     * no toca ni la suspensión de apps ni el aviso. Es recuperable: al reactivar la
     * accesibilidad todo vuelve solo. Para silenciar todo a propósito está
     * `temporaryPauseUntil`, que es explícito y con vencimiento.
     */
    /**
     * ⚠️ REESCRITO EL 18/8/2026 — ahora esto NO decide nada por su cuenta.
     *
     * La lógica de "¿está la accesibilidad?" y "¿qué apps deberían estar suspendidas?"
     * se mudó entera a `util/AccessibilityEnforcer.kt`, que reconcilia contra el estado
     * REAL del sistema en vez de recordar lo que hizo la última vez. Acá solo queda lo
     * que necesita el contexto de un servicio: el aviso y la pantalla roja.
     *
     * El porqué del cambio está en el comentario de cabecera del Enforcer. Resumen: las
     * apps y el aviso fallaban igual y al mismo tiempo porque las dos cosas colgaban de
     * la misma pregunta mal respondida, y encima se recordaba "ya lo hice" en una
     * variable que otros mecanismos invalidaban por atrás.
     */
    private fun checkAccessibilityStatus(): com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict? {
        val context = applicationContext
        val now = android.os.SystemClock.elapsedRealtime()

        // null = lectura todavía sin confirmar (antirrebote). No tocar nada: actuar
        // sobre estados de transición era exactamente lo que producía el vaivén.
        val verdict = com.ejemplo.locksuite.util.AccessibilityEnforcer.evaluate(context)
        if (verdict == null) {
            if (com.ejemplo.locksuite.util.AccessibilityZombieHealer.reEnableIfPermitted(context)) {
                com.ejemplo.locksuite.util.AccessibilityEnforcer.resetDebounce()
            }
            return null
        }

        if (verdict == com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.VIOLATED &&
            com.ejemplo.locksuite.util.AccessibilityZombieHealer.reEnableIfPermitted(context)
        ) {
            com.ejemplo.locksuite.util.AccessibilityEnforcer.resetDebounce()
            return verdict
        }

        // Las apps se reconcilian SIEMPRE, con cualquier veredicto: es lo que hace que
        // se auto-repare si otro mecanismo las liberó por atrás.
        com.ejemplo.locksuite.util.AccessibilityEnforcer.reconcileApps(context, verdict)

        if (verdict != com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.VIOLATED) {
            val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
            if (prefs.getBoolean("browsers_suspended_by_watchdog", false)) {
                prefs.edit().remove("browsers_suspended_by_watchdog").apply()
                if (verdict == com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.OK) {
                    com.ejemplo.locksuite.mdm.PolicyManager(context).setBrowsersSuspended(false)
                } else {
                    val pm = com.ejemplo.locksuite.mdm.PolicyManager(context)
                    if (pm.isLockSuiteSuspended()) {
                        prefs.edit().putBoolean("browsers_suspended", false).apply()
                    } else {
                        pm.setBrowsersSuspended(false)
                    }
                }
            }
            cancelNag()
            return verdict
        }

        // ── La accesibilidad está APAGADA (confirmado) ──
        val policyManager = com.ejemplo.locksuite.mdm.PolicyManager(context)
        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)

        // Suspender navegadores (comportamiento histórico, siempre activo).
        if (!policyManager.areBrowsersSuspended()) {
            prefs.edit().putBoolean("browsers_suspended_by_watchdog", true).apply()
            policyManager.setBrowsersSuspended(true, fromWatchdog = true)
        }

        // Interruptor: aviso insistente cada ~18 s.
        if (prefs.getBoolean(KEY_ACC_NAG, false)) {
            startNagIfNeeded()
        } else {
            cancelNag()
        }

        // La pantalla roja a pantalla completa SÍ se calla con sesión de administrador
        // abierta o mientras dure la pausa temporal para ir a Ajustes. Ver RedScreenPolicy.
        ringingSince = if (isRingingNow()) ringingSince ?: now else null
        val roja = com.ejemplo.locksuite.util.RedScreenPolicy.decide(
            adminSession = com.ejemplo.locksuite.security.SessionManager.isActive(),
            paused = now < temporaryPauseUntil,
            sinceLastMs = now - lastBlockLaunchTime,
            screenOn = isScreenOnNow(),
            ringingForMs = ringingSince?.let { now - it },
            visible = com.ejemplo.locksuite.ui.emergency.BlockAccessibilityActivity.inFront,
        )
        if (roja != com.ejemplo.locksuite.util.RedScreenPolicy.Action.NONE) {
            lastBlockLaunchTime = now
            val blockIntent = Intent(context, com.ejemplo.locksuite.ui.emergency.BlockAccessibilityActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (roja == com.ejemplo.locksuite.util.RedScreenPolicy.Action.OPEN) addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            context.startActivity(blockIntent)
        }
        return verdict
    }

    /** Se pregunta en el momento: [isScreenInteractive] depende de un aviso, y si se perdiera la pantalla roja no saldría más. */
    private fun isScreenOnNow(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    } catch (_: Throwable) {
        true
    }

    /** ¿Está sonando una llamada? Sin permisos: por el modo de audio y, hasta Android 11, también si suena en silencio. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun isRingingNow(): Boolean = try {
        (getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.mode == android.media.AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
                (getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager)?.callState ==
                android.telephony.TelephonyManager.CALL_STATE_RINGING)
    } catch (_: Throwable) {
        false
    }

    // ──────────────────────────────────────────────
    // Aviso insistente de accesibilidad apagada
    // ──────────────────────────────────────────────

    private fun shouldNag(): Boolean {
        val context = applicationContext
        if (!com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                .getBoolean(KEY_ACC_NAG, false)
        ) return false
        // Se usa el ÚLTIMO veredicto confirmado, no una lectura nueva: si el aviso
        // consultara por su cuenta podría leer un estado de transición y cortarse solo
        // a mitad de la racha. Eso era, en parte, el "a veces avisa y a veces no".
        return com.ejemplo.locksuite.util.AccessibilityEnforcer.lastVerdict ==
            com.ejemplo.locksuite.util.AccessibilityEnforcer.Verdict.VIOLATED
    }

    private fun startNagIfNeeded() {
        // Si el ciclo ya está en marcha no hay que re-encolarlo: `nagArmed` lo dice sin
        // depender de comparar relojes. Antes se usaba `now - lastNagAt < INTERVALO`, que
        // además de frágil no distinguía "ya está corriendo" de "recién avisó".
        if (nagArmed) return
        nagArmed = true
        bgHandler?.removeCallbacks(nagRunnable)
        postBg(nagRunnable)
    }

    private fun cancelNag() {
        nagArmed = false
        nagCount = 0
        bgHandler?.removeCallbacks(nagRunnable)
        lastNagAt = 0L
        if (!nagNotificationPosted) return
        nagNotificationPosted = false
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NAG_NOTIFICATION_ID)
        } catch (e: Exception) {
            // ignorado
        }
    }

    /**
     * ⚠️ REESCRITO EL 18/8/2026 — antes avisaba UNA sola vez.
     *
     * Reporte del dueño: *"avisa una sola vez y listo"*. El ciclo de 18 s sí corría; lo
     * que no volvía a pasar era el AVISO. Tres motivos, los tres arreglados acá:
     *
     *  1. **Se re-publicaba la misma notificación, con el mismo id y el mismo texto.**
     *     Android trata eso como una ACTUALIZACIÓN de la notificación que ya está en la
     *     bandeja: la refresca en silencio y no vuelve a mostrar el cartel flotante ni a
     *     sonar. Visto desde afuera: apareció una vez y después "nada". Ahora se
     *     `cancel()` antes de volver a publicar y el texto cambia en cada aviso (lleva
     *     el número y hace cuánto que está apagada), así que el sistema no puede
     *     considerarla la misma.
     *  2. **Estaba como `setOngoing(true)`.** Una notificación persistente se comporta
     *     como "de estado", no como "alerta": muchas versiones y capas de fabricante no
     *     le muestran el cartel flotante. Sacado.
     *  3. **Le faltaba `setFullScreenIntent`.** Con `IMPORTANCE_HIGH` + intent de
     *     pantalla completa, el aviso se impone de verdad en vez de quedarse en la
     *     bandeja. Que es lo que se pidió: un aviso que moleste.
     *
     * Y se agregó vibración explícita en el canal. Ojo: en Android 8+ **el canal se crea
     * una sola vez y después NO se puede cambiar por código**. Si en el equipo ya
     * existía el canal viejo de esta versión, hay que reinstalar o borrar datos para que
     * tome la configuración nueva — por eso el id del canal lleva sufijo `_v2`.
     */
    private fun showAccessibilityNag() {
        lastNagAt = android.os.SystemClock.elapsedRealtime()
        nagCount++
        val context = applicationContext
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NAG_CHANNEL_ID,
                    "Protección de Accesibilidad",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Avisa cuando el servicio de Accesibilidad de LockSuite está desactivado"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 200, 400)
                    enableLights(true)
                    setShowBadge(true)
                    setBypassDnd(true)
                }
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            }

            val openIntent = Intent(context, com.ejemplo.locksuite.ui.emergency.BlockAccessibilityActivity::class.java)
                .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }
            val pending = android.app.PendingIntent.getActivity(
                context, 0, openIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )

            val minutos = (nagCount * NAG_INTERVAL_MS / 60_000L)
            val detalle = if (minutos >= 1L) {
                "Lleva $minutos ${if (minutos == 1L) "minuto" else "minutos"} desactivada."
            } else {
                "Aviso $nagCount."
            }

            val notification = NotificationCompat.Builder(context, NAG_CHANNEL_ID)
                .setContentTitle("⚠️ Protección desactivada")
                // El texto CAMBIA en cada aviso a propósito: es lo que hace que Android
                // lo trate como una alerta nueva y no como un refresco silencioso.
                .setContentText("El servicio de Accesibilidad de LockSuite está apagado. $detalle")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "El filtro de contenido no está funcionando porque el servicio de " +
                            "Accesibilidad de LockSuite fue desactivado. El equipo permanecerá " +
                            "restringido hasta que se vuelva a activar.\n\n$detalle"
                    )
                )
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setContentIntent(pending)
                // Con IMPORTANCE_HIGH esto fuerza el cartel flotante; si la pantalla
                // está bloqueada, abre directamente la pantalla de bloqueo.
                .setFullScreenIntent(pending, true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(false)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .build()

            val manager = androidx.core.app.NotificationManagerCompat.from(context)
            // Cancelar ANTES de publicar: sin esto Android reutiliza la notificación
            // existente y no vuelve a alertar. Es el arreglo del "avisa una sola vez".
            manager.cancel(NAG_NOTIFICATION_ID)
            manager.notify(NAG_NOTIFICATION_ID, notification)
            nagNotificationPosted = true
        } catch (e: Exception) {
            android.util.Log.w("LockSuite_Watchdog", "No se pudo mostrar el aviso de accesibilidad: ${e.message}")
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Protección del Sistema LockSuite")
            .setContentText("Servicio de seguridad empresarial activo.")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Servicios de Seguridad de LockSuite",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene activas las políticas del MDM LockSuite"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun scheduleWorkManagerWatchdog() {
        if (workManagerScheduled) return
        if (!com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(this)) {
            com.ejemplo.locksuite.diag.DiagLog.w(
                "watchdog",
                "Arranque Directo: almacenamiento bloqueado, difiriendo programacion de WorkManager"
            )
            return
        }
        try {
            val workRequest = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "LockSuiteWatchdog",
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
            workManagerScheduled = true
            com.ejemplo.locksuite.diag.DiagLog.i("watchdog", "WatchdogWorker programado exitosamente con WorkManager")
        } catch (e: Throwable) {
            com.ejemplo.locksuite.diag.DiagLog.w(
                "watchdog",
                "No se pudo programar el WatchdogWorker con WorkManager: ${e.message}"
            )
            android.util.Log.w("WatchdogForegroundService", "No se pudo programar el WatchdogWorker", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && !com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.isActionSync(intent)) {
            promotedByFallback = intent.getBooleanExtra(
                com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND,
                false
            )
        }
        val requireFg = intent?.getBooleanExtra(
            com.ejemplo.locksuite.mdm.PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND,
            false
        ) == true
        if (requireFg) {
            ensureForeground()
        }
        syncForegroundFromPolicy()
        // 19/11/2026 (B.125, T2.2): intent == null es el reinicio que hace el sistema por START_STICKY.
        com.ejemplo.locksuite.diag.DiagLog.firstEntry(
            if (intent == null) "reinicio START_STICKY del Watchdog" else "inicio del Watchdog"
        )
        val purgado = if (com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(this)) {
            try {
                com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this).getBoolean("locksuite_purged", false)
            } catch (t: Throwable) {
                com.ejemplo.locksuite.util.Safe.report("Watchdog.onStartCommand", t)
                false
            }
        } else {
            false
        }
        if (purgado) {
            running = false
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        running = false
        com.ejemplo.locksuite.diag.DiagLog.w("watchdog", "Servicio de vigilancia (Watchdog) destruido")
        if (instance === this) instance = null
        // El listener en vivo del buzón cuelga de este servicio (ver checkRunnable).
        try {
            com.ejemplo.locksuite.util.CommandMailbox.stopLiveChannel(applicationContext, "servicio detenido")
        } catch (e: Exception) {
            e.printStackTrace()
        }
        synchronized(bgLock) {
            bgHandler?.removeCallbacksAndMessages(null)
            bgHandler = null
            bgThread?.quitSafely()
            bgThread = null
        }
        accessibilityObserver?.let {
            try { contentResolver.unregisterContentObserver(it) } catch (e: Exception) { }
        }
        accessibilityObserver = null
        privateDnsObserver?.let {
            try { contentResolver.unregisterContentObserver(it) } catch (e: Exception) { }
        }
        privateDnsObserver = null
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver) } catch (_: Exception) { }
            screenReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
