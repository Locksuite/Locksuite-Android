package com.ejemplo.locksuite

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.UserManager
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.service.WatchdogForegroundService
import com.google.firebase.FirebaseApp
import com.ejemplo.locksuite.dns.DomainRuleEngine
import com.ejemplo.locksuite.dns.DnsActivityBuffer
import com.ejemplo.locksuite.dns.DomainRuleManager
import androidx.work.Configuration

/**
 * Punto de entrada del proceso.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * ARRANQUE DIRECTO (Direct Boot) — POR QUÉ ESTE ARCHIVO ESTÁ ESCRITO ASÍ
 * ─────────────────────────────────────────────────────────────────────────────
 * (arreglo del 21/8/2026 — ver B.20)
 *
 * `BootReceiver` está declarado `android:directBootAware="true"` en el Manifest y
 * escucha `LOCKED_BOOT_COMPLETED`. Eso significa que Android arranca ESTE proceso
 * **antes del primer desbloqueo del equipo**, con el almacenamiento cifrado por
 * credencial (CE) todavía sin montar. Y arrancar el proceso implica construir esta
 * clase y ejecutar este `onCreate()`.
 *
 * En ese estado, CUALQUIER llamada a `getSharedPreferences(...)` lanza
 * `IllegalStateException: SharedPreferences in credential encrypted storage are not
 * available until after user is unlocked`. Si esa excepción sale de `onCreate()` de
 * la Application, Android no puede crear la aplicación y **mata el proceso entero**:
 *
 *     FATAL EXCEPTION: main
 *     java.lang.RuntimeException: Unable to create application ...LockSuiteApplication
 *     Caused by: java.lang.IllegalStateException: SharedPreferences in credential
 *                encrypted storage are not available until after user is unlocked
 *
 * Eso es exactamente lo que pasaba: `domainRuleManager.loadRules()` era el único
 * bloque de este método que NO estaba envuelto en try/catch, y `LocaleManager.init()`
 * tampoco lo estaba. Consecuencias en cadena, todas reales y todas medidas en el
 * equipo del dueño:
 *
 *   1. El proceso muere en cada arranque, antes de que corra `BootReceiver`.
 *   2. Ni el Watchdog ni la VPN de filtrado llegan a iniciarse en ese ciclo.
 *   3. Al reiniciarse el proceso tras el desbloqueo, `BootGate.engage()` cierra la
 *      red con el proxy global a puerto muerto (127.0.0.1:9999)… y como el Watchdog
 *      quedó sin arrancar, nadie ejecuta el `tick()` que la vuelve a abrir a los
 *      120 s. **El equipo se queda sin internet hasta que alguien abre la app y
 *      apaga y prende la VPN a mano.**
 *
 * Reglas que hay que sostener acá, y que no son adornos:
 *
 * - **Los tres objetos del motor DNS se construyen SIEMPRE**, desbloqueado o no. Son
 *   `lateinit`: si no se asignan, cualquier acceso posterior revienta con
 *   `UninitializedPropertyAccessException` (por ejemplo `shouldVpnBeRunning()`, que
 *   los consulta). Construirlos no toca disco; lo que toca disco es `loadRules()`.
 * - **`loadRules()` se difiere, no se saltea.** Si el proceso arrancó bloqueado y
 *   sobrevive hasta el desbloqueo, el motor se quedaría con CERO reglas y el filtro
 *   DNS correría vacío en silencio durante toda la vida de ese proceso — una
 *   regresión de seguridad muda. Por eso se registra un receptor de
 *   `ACTION_USER_UNLOCKED` y ahí se completa la inicialización. Además
 *   `BootReceiver` llama a `ensureDomainRulesLoaded()` en `BOOT_COMPLETED` como
 *   segunda red.
 * - **Nada en este método puede lanzar hacia afuera.** Es el punto de entrada del
 *   proceso entero: una excepción acá no rompe una función, mata la app.
 */
class LockSuiteApplication : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.INFO)
            .build()

    companion object {
        private const val TAG = "LockSuiteApplication"

        lateinit var domainRuleEngine: DomainRuleEngine
            private set
        lateinit var dnsActivityBuffer: DnsActivityBuffer
            private set
        lateinit var domainRuleManager: DomainRuleManager
            private set

        private val domainRulesLock = Any()

        /** Las reglas DNS ya se cargaron en este proceso. */
        @Volatile
        private var domainRulesLoaded = false

        /** La lista blanca ya se cargó en este proceso (reintenta si falló de forma transitoria). */
        @Volatile
        private var whitelistLoaded = false

        /**
         * ¿Está montado el almacenamiento cifrado por credencial (o sea, ya se puede
         * leer `SharedPreferences`)?
         *
         * Antes de API 24 no existe el Arranque Directo, así que siempre es `true`.
         * Ante un fallo raro consultando el `UserManager` se devuelve `true` a
         * propósito: mantiene el comportamiento histórico y quien llama igual está
         * envuelto en try/catch. Devolver `false` ahí dejaría al equipo sin
         * inicializar para siempre por un error transitorio, que es peor.
         */
        fun isStorageUnlocked(context: Context): Boolean = try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                true
            } else {
                context.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
            }
        } catch (e: Exception) {
            true
        }

        /**
         * 7/11/2026 (B.112) — LA CARRERA DEL ARRANQUE. Llamarla al principio de todo punto de
         * entrada que Android puede ejecutar en este proceso (servicio de accesibilidad,
         * Watchdog, VPN, BootReceiver, FCM). Idempotente, barata y nunca lanza.
         *
         * Por qué hace falta: `BootReceiver` es `directBootAware` y escucha
         * `LOCKED_BOOT_COMPLETED`, así que en cada encendido Android puede crear este proceso
         * con el equipo TODAVÍA BLOQUEADO. En ese proceso (1) Android no instala los
         * `ContentProvider` que no son `directBootAware` —entre ellos el de `androidx.startup`,
         * que inicializa WorkManager, y el de Firebase— y (2) `onCreate()` difiere toda la
         * inicialización hasta `ACTION_USER_UNLOCKED`. Al desbloquear, ese MISMO proceso sigue
         * vivo, y Android le enlaza el servicio de accesibilidad ANTES de mandar
         * `ACTION_USER_UNLOCKED` (en `UserController`, el desbloqueo de los servicios del sistema
         * —`AccessibilityManagerService.onUnlockUser()`— corre antes de `finishUserUnlocked()`,
         * que es el que manda el broadcast). Resultado: componentes que corren sin Firebase, sin
         * idioma y sin el resto de `initializeUnlocked()`. El crash de WorkManager del 6/11 en
         * `WatchdogForegroundService.onCreate()` fue UNA consecuencia de esto; cualquier otra
         * dependencia de esa inicialización puede ser la siguiente.
         *
         * Con esto, el primero que llega después del desbloqueo hace la inicialización completa,
         * sea quien sea, y los demás la encuentran hecha.
         */
        fun ensureUnlockedInit(context: Context, origen: String) {
            try {
                val app = context.applicationContext as? LockSuiteApplication ?: return
                app.runUnlockedInitOnce(origen)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "ensureUnlockedInit($origen): ${t.message}")
            }
        }

        /**
         * Carga las reglas DNS si todavía no se cargaron y el almacenamiento está
         * disponible. Idempotente y segura de llamar desde cualquier lado.
         *
         * @return true si el motor de reglas ya tiene las reglas cargadas.
         */
        fun ensureDomainRulesLoaded(context: Context): Boolean {
            if (domainRulesLoaded && whitelistLoaded) return true
            if (!isStorageUnlocked(context)) return false
            synchronized(domainRulesLock) {
                if (domainRulesLoaded && whitelistLoaded) return true
                if (!isStorageUnlocked(context)) return false
                if (!domainRulesLoaded) {
                    try {
                        domainRuleManager.loadRules()
                        domainRulesLoaded = true
                    } catch (e: Exception) {
                        // Incluye UninitializedPropertyAccessException si alguien llama a esto
                        // antes de que corra onCreate().
                        android.util.Log.w(TAG, "No se pudieron cargar las reglas DNS: ${e.message}")
                        return false
                    }
                }
                // La lista blanca viaja en el mismo llamado a propósito: comparte el
                // momento exacto en que se puede leer el disco, y si se cargara por su
                // cuenta habría una ventana en la que el filtro DNS ya está resolviendo
                // con el Trie vacío. Si falla de forma transitoria, `whitelistLoaded`
                // queda en false para reintentar en la siguiente llamada.
                if (!whitelistLoaded) {
                    try {
                        com.ejemplo.locksuite.mdm.WhitelistManager(context.applicationContext).reload()
                        whitelistLoaded = true
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "No se pudo cargar la lista blanca: ${e.message}")
                    }
                }
                if (domainRulesLoaded && whitelistLoaded) {
                    android.util.Log.i(TAG, "Reglas DNS y lista blanca cargadas.")
                }
                return domainRulesLoaded
            }
        }
    }

    /**
     * Receptor de `ACTION_USER_UNLOCKED`, solo presente si el proceso arrancó en
     * Arranque Directo. Se guarda en un campo para poder darlo de baja una vez que
     * hizo su trabajo.
     */
    @Volatile private var unlockReceiver: BroadcastReceiver? = null
    private var packageReceiverRegistered = false

    /**
     * 7/11/2026 (B.112): `initializeUnlocked()` corre UNA sola vez por proceso. Ver
     * `ensureUnlockedInit`. `Done` se lee sin candado (camino rápido); `Started` solo adentro
     * del candado, y es lo que corta una reentrada del MISMO hilo (el candado de la JVM es
     * reentrante). Un SEGUNDO hilo que llega mientras otro inicializa espera a que termine, así
     * nadie sigue de largo sin Firebase.
     */
    private val unlockedInitLock = Any()
    @Volatile private var unlockedInitDone = false
    private var unlockedInitStarted = false

    /** Marcas de tiempo de las excepciones de hilos de trabajo atrapadas sin matar el proceso. */
    private val swallowedCrashes = ArrayList<Long>()

    override fun onCreate() {
        super.onCreate()

        // Procesos aparte (ver util/AppProcess.kt): no inician Firebase, VPN, Watchdog, DNS ni ReconcileScheduler.
        when (com.ejemplo.locksuite.util.AppProcess.suffix) {
            com.ejemplo.locksuite.util.AppProcess.SHOPPING -> {
                // Desde Android 9 dos procesos no pueden compartir la carpeta del WebView (cookies, caché,
                // service workers). La común queda para Verificación Google: ahí está guardada la sesión.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        android.webkit.WebView.setDataDirectorySuffix("shopping")
                    } catch (_: Throwable) {}
                }
                return
            }
            com.ejemplo.locksuite.util.AppProcess.VERIFICATION -> {
                try {
                    com.ejemplo.locksuite.util.LocaleManager.init(this)
                } catch (_: Throwable) {}
                return
            }
        }

        // 6/11/2026 (B.110) — Registro de diagnóstico remoto: lo PRIMERO, antes de cualquier otra
        // inicialización, para que queden anotadas también las fallas del arranque. Usa el
        // almacenamiento protegido del dispositivo (anda en Arranque Directo) y nunca lanza.
        // Ver diag/DiagLog.kt.
        com.ejemplo.locksuite.diag.DiagLog.init(this)

        // Red de seguridad forense: capturar excepciones no controladas antes de que
        // maten el proceso, guardando el stack trace en disco para que el próximo arranque
        // o sincronización con Firebase lo reporte al panel.
        installGlobalCrashHandler()

        // 0. Motor de reglas DNS. Los objetos se construyen SIEMPRE (ver cabecera):
        //    son `lateinit` y medio proyecto los consulta. Lo que se difiere si el
        //    equipo todavía no se desbloqueó es leerlas del disco.
        domainRuleEngine = DomainRuleEngine()
        dnsActivityBuffer = DnsActivityBuffer()
        domainRuleManager = DomainRuleManager(this, domainRuleEngine)

        if (!isStorageUnlocked(this)) {
            android.util.Log.w(
                TAG,
                "Arranque Directo: el almacenamiento cifrado todavía no está montado. " +
                    "Se difiere la inicialización hasta que el usuario desbloquee."
            )
            registerUnlockReceiver()
            // 7/11/2026 (B.112) — re-chequeo. Si el desbloqueo ocurrió entre la consulta de arriba
            // y el registro del receptor, `ACTION_USER_UNLOCKED` ya se mandó y no va a volver a
            // llegar: este proceso se quedaba para siempre sin Firebase ni el resto de la
            // inicialización (el equipo figuraba desconectado en el panel hasta reiniciarse).
            if (isStorageUnlocked(this)) {
                runUnlockedInitOnce("re-chequeo tras registrar el receptor de desbloqueo")
            }
            return
        }

        runUnlockedInitOnce("onCreate")
    }

    /**
     * Corre `initializeUnlocked()` una sola vez por proceso, y solo con el almacenamiento ya
     * desbloqueado. La llaman `onCreate()`, el receptor de desbloqueo y `ensureUnlockedInit()`.
     */
    private fun runUnlockedInitOnce(origen: String) {
        if (unlockedInitDone) return
        if (!isStorageUnlocked(this)) return
        synchronized(unlockedInitLock) {
            if (unlockedInitStarted) return
            unlockedInitStarted = true
            try {
                unlockReceiver?.let { r ->
                    try {
                        unregisterReceiver(r)
                    } catch (ignored: Exception) {
                    }
                    unlockReceiver = null
                }
                if (origen != "onCreate") {
                    com.ejemplo.locksuite.diag.DiagLog.i(
                        "boot", "Proceso nacido con el equipo bloqueado: inicialización completa disparada por $origen"
                    )
                }
                initializeUnlocked()
            } catch (t: Throwable) {
                com.ejemplo.locksuite.util.Safe.report("initializeUnlocked ($origen)", t)
            } finally {
                unlockedInitDone = true
            }
        }
    }

    /**
     * Espera al desbloqueo del equipo para completar la inicialización.
     *
     * Si el sistema mata este proceso antes de que llegue el broadcast no se pierde
     * nada: al desbloquear llega `BOOT_COMPLETED`, arranca un proceso nuevo con el
     * almacenamiento ya montado y `onCreate()` hace la inicialización completa por el
     * camino normal.
     */
    private fun registerUnlockReceiver() {
        if (unlockReceiver != null) return
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    android.util.Log.i(TAG, "Usuario desbloqueado: completando la inicialización diferida.")
                    // Desregistra el receptor adentro (B.112): puede haberla corrido antes otro
                    // componente vía ensureUnlockedInit(), y entonces acá no hace nada.
                    runUnlockedInitOnce("ACTION_USER_UNLOCKED")
                }
            }
            val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            // ACTION_USER_UNLOCKED es un broadcast protegido del sistema: el sistema lo
            // entrega igual con RECEIVER_NOT_EXPORTED, y con targetSdk 34 declarar la
            // bandera evita la excepción de registro en Android 14.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            unlockReceiver = receiver
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo registrar el receptor de desbloqueo: ${e.message}")
        }
    }

    /**
     * Todo lo que necesita el almacenamiento cifrado montado. Se llama desde
     * `onCreate()` cuando el equipo ya está desbloqueado, o desde el receptor de
     * `ACTION_USER_UNLOCKED` cuando el proceso arrancó en Arranque Directo.
     *
     * Cada paso va en su propio try/catch a propósito: un fallo transitorio en uno
     * (típicamente Binder con el DevicePolicyManager, muy común en los primeros
     * segundos del arranque) no debe impedir que corran los demás.
     */
    private fun initializeUnlocked() {
        // 0a. Se lee antes que nada, mientras las marcas siguen como las dejó el proceso anterior.
        val installsBefore = com.ejemplo.locksuite.mdm.MissedInstallSweep.stateBefore(this)

        // 0b. Reglas DNS desde disco.
        ensureDomainRulesLoaded(this)

        // 0c. ARRANQUE PROTEGIDO — red de seguridad contra un proxy huérfano.
        //
        // Si un arranque anterior dejó puesto el proxy global a puerto muerto y nadie
        // llegó a sacarlo (proceso muerto, Watchdog sin arrancar, ventana vencida en
        // un boot anterior), el equipo queda sin internet. Cualquier arranque de este
        // proceso —incluido el que provoca el usuario al abrir la app— lo detecta y lo
        // limpia. Ver util/BootGate.kt y B.20.
        try {
            com.ejemplo.locksuite.util.BootGate.healStuckProxy(this, "arranque del proceso")
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 1. Inicializar Firebase
        try {
            FirebaseApp.initializeApp(this)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 1b. Inicializar LocaleManager.
        // Envuelto en try/catch: lee SharedPreferences, así que era la SEGUNDA bomba de
        // Arranque Directo esperando detrás de loadRules(). Ver la cabecera del archivo.
        try {
            com.ejemplo.locksuite.util.LocaleManager.init(this)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        try {
            com.ejemplo.locksuite.ui.theme.LockSuiteMode.init(this)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val purged = try {
            com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this)
                .getBoolean("locksuite_purged", false)
        } catch (_: Throwable) {
            false
        }
        if (purged) {
            android.util.Log.i(TAG, "LockSuite purgado: omitiendo inicialización MDM y servicios.")
            try {
                com.ejemplo.locksuite.mdm.PolicyManager(this).setKosherLauncherComponentEnabled(false)
            } catch (_: Throwable) {}
            try {
                com.ejemplo.locksuite.mdm.PolicyManager(this).disableAllSafeShoppingComponentsAndPurge()
            } catch (_: Throwable) {}
            try {
                com.ejemplo.locksuite.mdm.LauncherIconsManager.disableAllForPurge(this)
            } catch (_: Throwable) {}
            try {
                com.ejemplo.locksuite.util.ProcessHealth.cancelAll(this)
            } catch (_: Throwable) {}
            try {
                com.ejemplo.locksuite.mdm.StealthModeManager.resetForRelease(this)
            } catch (_: Throwable) {}
            return
        }

        try {
            com.ejemplo.locksuite.mdm.PolicyManager(this).syncKosherLauncherComponentState()
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "syncKosherLauncherComponentState falló: ${t.message}")
        }

        try {
            com.ejemplo.locksuite.mdm.PolicyManager(this).syncSafeShoppingComponents()
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "syncSafeShoppingComponents falló: ${t.message}")
        }

        try {
            com.ejemplo.locksuite.mdm.LauncherIconsManager.syncAll(this)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "LauncherIconsManager.syncAll falló: ${t.message}")
        }

        try {
            com.ejemplo.locksuite.mdm.StealthModeManager.syncComponentState(this, isDashboardForeground = false)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "StealthModeManager.syncComponentState falló: ${t.message}")
        }

        try {
            com.ejemplo.locksuite.provisioning.RomAutoEnroll.applyIfNeeded(this, "LockSuiteApplication")
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "RomAutoEnroll.applyIfNeeded falló: ${t.message}")
        }

        // 1c. (26/10/2026, B.97) Una actualización de app por la Tienda de LockSuite que
        // quedó a mitad porque el proceso murió: su trabajo murió con él, así que se cierra
        // ya con el motivo, en vez de dejarla "en curso" hasta el watchdog de 10 minutos
        // (y rechazando pedidos nuevos mientras tanto). Va antes de que cualquier comando
        // pendiente se procese. Lo de Google Play no se toca: lo retoma la Accesibilidad.
        try {
            com.ejemplo.locksuite.util.UpdateFlowManager.closeOrphanedAfterRestart(this)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo revisar la actualización a medias: ${e.message}")
        }
        try {
            com.ejemplo.locksuite.util.PlayStoreSurgicalManager.healAfterRestart(this)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo limpiar sesión quirúrgica huérfana: ${e.message}")
        }
        try {
            com.ejemplo.locksuite.mdm.TempSuspendManager.checkAndExpire(this)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo verificar suspensión temporal: ${e.message}")
        }

        // 2. Re-aplicar restricciones MDM locales fuera del hilo principal.
        // En instalaciones nuevas (y en arranques con muchas apps instaladas),
        // reapplyAllRestrictions() realiza decenas de llamadas IPC a DevicePolicyManager,
        // escanea todos los paquetes instalados y reconcilia la lista blanca. Ejecutarlo
        // de forma síncrona en el hilo principal de Application.onCreate() congelaba el
        // proceso (hasta 20s en equipos de gama de entrada como Qin F21 Pro o CAT S22 Flip),
        // manteniendo visible la ventana de splash nativa (#0B192C azul) y provocando que
        // el sistema operativo disparara un ANR antes de mostrar la UI de bienvenida o PIN.
        //
        // 19/11/2026 (B.125, T1): por ReconcileScheduler, no por una corrutina propia. Así la
        // pasada del arranque y la que pide BootReceiver (broadcast de arranque o de
        // actualización) son UNA sola: antes eran dos pasadas enteras en fila (por reapplyLock)
        // y la segunda corría con el broadcast retenido → ANR. Ver util/ReconcileScheduler.kt.
        com.ejemplo.locksuite.util.ReconcileScheduler.request(
            this, "arranque del proceso", startup = true
        )

        // 2b. Activar la licencia Knox (Samsung) — no hace nada en otras marcas ni
        // mientras el SDK de Knox no este integrado (ver KnoxHardening.kt).
        try {
            com.ejemplo.locksuite.mdm.KnoxHardening.activateLicense(this)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 3. Iniciar el servicio Watchdog persistentemente
        val serviceIntent = Intent(this, WatchdogForegroundService::class.java)
        try {
            com.ejemplo.locksuite.util.ManagedServiceStarter.start(this, serviceIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 3b. Garantizar que la VPN se inicie inmediatamente si la requiere la configuración
        try {
            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(this)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val offlineRom = com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()

        // 4. Marcar el dispositivo como "En línea" de forma casi instantánea al iniciar la app
        //    (solo escribe el timestamp lastSeen, sin esperar la sincronización completa)
        if (!offlineRom) {
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.syncLastSeenOnly(this)
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // 5. Sincronizar información completa del dispositivo de forma proactiva.
            //    22/9/2026: por la vía coalescida y fuera del hilo principal. Antes corría
            //    acá mismo, en el hilo principal, en CADA arranque del proceso (incluido el
            //    que dispara un FCM con el equipo dormido): enumerar todas las apps y armar
            //    ~80 campos en un CAT S22 Flip es tiempo de pantalla trabada al arrancar.
            try {
                com.ejemplo.locksuite.util.FirebaseDeviceSync.requestSync(this)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 6. Receptor de instalaciones REGISTRADO EN TIEMPO DE EJECUCIÓN (22/9/2026).
        registerPackageReceiver()
        // 6b. ... y lo que se instaló mientras no había nadie escuchando (30/12/2026, B.173).
        com.ejemplo.locksuite.mdm.MissedInstallSweep.onProcessStart(this, installsBefore)

        // 7. Buzón de comandos: lo que el panel mandó mientras el proceso no estaba
        //    (FCM perdido, equipo apagado). Ver util/CommandMailbox.kt.
        if (!offlineRom) {
            try {
                com.ejemplo.locksuite.util.CommandMailbox.drainAsync(this, "arranque del proceso")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 8. (7/11/2026, B.112) Autorreparación de la accesibilidad «zombi»: si el proceso
        //    anterior murió en medio de un ciclo del ajuste, reponer el servicio YA.
        com.ejemplo.locksuite.util.AccessibilityZombieHealer.onProcessStart(this)

        // 9. (19/11/2026, B.125, T2.3 y T3.2) ¿Este arranque viene de una detención forzada?
        //    (queda anotado) y se arma la alarma de rescate. Nunca lanza.
        com.ejemplo.locksuite.util.ProcessHealth.onProcessStart(this)
        com.ejemplo.locksuite.util.ProcessHealth.scheduleRescueIfDue(this)
    }

    /**
     * ⚠️ 22/9/2026 — EL RECEPTOR DE INSTALACIONES NO RECIBÍA NADA DESDE ANDROID 8.
     *
     * `PackageReceiver` estaba declarado SOLO en el Manifest. Desde Android 8 (API 26),
     * un receptor de Manifest de una app con targetSdk ≥ 26 **no recibe** los broadcasts
     * implícitos `PACKAGE_ADDED` / `PACKAGE_REMOVED` / `PACKAGE_REPLACED` de otras apps
     * (no están en la lista de excepciones). Toda la flota es Android 11, 13 y 16, así que
     * en la práctica ese receptor estaba muerto, y con él:
     *
     *  • el "bloqueo programático" de instalación (con apps permitidas, se levanta
     *    `DISALLOW_INSTALL_APPS` y se confía en este receptor para desinstalar lo no
     *    autorizado) quedaba ABIERTO;
     *  • un navegador recién instalado no se suspendía hasta el Worker (≤ 15 min);
     *  • `launcher_packages_version` no cambiaba y la lista del launcher kosher quedaba
     *    congelada (B.40 punto 10);
     *  • el panel no se enteraba de una instalación hasta la sincronización horaria.
     *
     * Registrado acá vive lo que vive el proceso, que los servicios de primer plano
     * mantienen arriba. En Android 7 NO se registra: ahí el del Manifest sí funciona, y
     * registrarlo dos veces duplicaría cada evento.
     */
    private fun registerPackageReceiver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (packageReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
            val receiver = com.ejemplo.locksuite.receiver.PackageReceiver()
            // Son broadcasts protegidos del sistema: llegan igual con NOT_EXPORTED, y en
            // Android 14 declarar la bandera evita la excepción de registro.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            packageReceiverRegistered = true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo registrar el receptor de instalaciones: ${e.message}")
        }
    }

    /**
     * Capturador de excepciones no controladas.
     * Permite que cualquier error fatal en hilos secundarios o corrutinas deje su
     * traza registrada en las preferencias antes de terminar el proceso, para que
     * FirebaseDeviceSync la suba a Firebase y el panel la muestre en vez de un "crash" mudo.
     */
    private fun installGlobalCrashHandler() {
        try {
            val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                // 7/11/2026 (B.112) — RED PARA HILOS DE TRABAJO. Una excepción en una corrutina,
                // un ejecutor o un hilo suelto SIN Looper ya no mata el proceso: se anota y la
                // tarea se pierde. El hilo principal y los hilos con Looper siguen muriendo como
                // antes, a propósito. Las reglas y el porqué están en util/CrashNetPolicy.kt.
                if (trySwallowWorkerCrash(thread, throwable)) return@setDefaultUncaughtExceptionHandler
                // 6/11/2026 (B.110): primero al registro de diagnóstico (que sí anda en Arranque
                // Directo, a diferencia de las preferencias de abajo). No lanza.
                com.ejemplo.locksuite.diag.DiagLog.fatal(thread, throwable)
                try {
                    val sw = java.io.StringWriter()
                    val pw = java.io.PrintWriter(sw)
                    throwable.printStackTrace(pw)
                    val stackTrace = sw.toString().take(2000)
                    android.util.Log.e(TAG, "FATAL UNCAUGHT EXCEPTION on thread ${thread.name}: $stackTrace")
                    if (isStorageUnlocked(this)) {
                        try {
                            com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this)
                                .edit()
                                .putString("last_fatal_crash_trace", stackTrace)
                                .putLong("last_fatal_crash_time", System.currentTimeMillis())
                                .commit()
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
                val deaths = try {
                    com.ejemplo.locksuite.util.CrashNetPolicy.countInWindow(
                        com.ejemplo.locksuite.diag.DiagLog.crashTimes(), System.currentTimeMillis()
                    )
                } catch (_: Throwable) { 1 }
                if (com.ejemplo.locksuite.util.CrashNetPolicy.shouldDieQuietly(deaths)) {
                    com.ejemplo.locksuite.util.ProcessHealth.reviveSoon(this)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(10)
                }
                defaultHandler?.uncaughtException(thread, throwable)
            }
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "No se pudo instalar el manejador global de crashes: ${e.message}")
        }
    }

    /** true = la excepción se anotó y el proceso sigue vivo. Nunca lanza. */
    private fun trySwallowWorkerCrash(thread: Thread?, throwable: Throwable): Boolean {
        return try {
            val main = android.os.Looper.getMainLooper().thread
            val isMain = thread == null || thread === main
            // Solo se puede preguntar por el Looper del hilo ACTUAL. Si el manejador corre en
            // otro hilo que el que falló (no debería), se asume que tiene Looper: no se traga.
            val hasLooper = thread !== Thread.currentThread() || android.os.Looper.myLooper() != null
            val now = android.os.SystemClock.elapsedRealtime()
            val enVentana = synchronized(swallowedCrashes) {
                swallowedCrashes.removeAll { now - it >= com.ejemplo.locksuite.util.CrashNetPolicy.BURST_WINDOW_MS }
                com.ejemplo.locksuite.util.CrashNetPolicy.countInWindow(swallowedCrashes, now)
            }
            val swallow = com.ejemplo.locksuite.util.CrashNetPolicy.shouldSwallow(
                isMainThread = isMain,
                threadHasLooper = hasLooper,
                isFatalVmError = com.ejemplo.locksuite.util.CrashNetPolicy.isFatalVmError(throwable),
                swallowedInWindow = enVentana,
            )
            if (!swallow) return false
            synchronized(swallowedCrashes) { swallowedCrashes.add(now) }
            com.ejemplo.locksuite.diag.DiagLog.e(
                "crash-net",
                "Excepción no atrapada en el hilo de trabajo '${thread?.name}': se anotó y el proceso SIGUE VIVO (B.112)",
                throwable
            )
            android.util.Log.e(TAG, "Excepción atrapada en hilo de trabajo '${thread?.name}' (proceso vivo)", throwable)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
