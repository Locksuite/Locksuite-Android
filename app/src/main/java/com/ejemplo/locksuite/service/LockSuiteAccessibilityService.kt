package com.ejemplo.locksuite.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.ejemplo.locksuite.dns.DomainRuleManager
import com.ejemplo.locksuite.dns.DomainRuleTrie
import com.ejemplo.locksuite.mdm.AccessibilityBouncePolicy
import com.ejemplo.locksuite.mdm.CaptivePortalPolicy
import com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector
import com.ejemplo.locksuite.mdm.EmbeddedBrowserDetector.esBloqueable
import com.ejemplo.locksuite.mdm.GoogleAccountWebPolicy
import com.ejemplo.locksuite.mdm.Layer3Audit
import com.ejemplo.locksuite.mdm.MercadoPagoOffersPolicy
import com.ejemplo.locksuite.mdm.PhotoPickerPolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.mdm.WebViewBlockManager
import com.ejemplo.locksuite.mdm.UpdateStepLog
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.UpdateFlowManager
import com.ejemplo.locksuite.util.PlayButtonFinder
import com.ejemplo.locksuite.util.PlayStoreSurgicalManager
import com.ejemplo.locksuite.util.PlayUpdateSessionWatcher
import com.ejemplo.locksuite.util.LocaleManager
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy
import com.ejemplo.locksuite.ui.playstore.PlayStoreText

/**
 * Capa 3 — Servicio de Accesibilidad.
 *
 * ADVERTENCIA DE RENDIMIENTO PARA QUIEN EDITE ESTE ARCHIVO
 * ────────────────────────────────────────────────────────
 * `onAccessibilityEvent` se ejecuta EN EL HILO PRINCIPAL y el sistema lo llama
 * hasta ~10 veces por segundo (notificationTimeout = 100 ms) mientras el usuario
 * usa el teléfono. Todo lo que se agregue en el camino directo del evento se paga
 * multiplicado por diez, cada segundo, con la pantalla encendida. Reglas de la casa:
 *
 *   • Nada de `new` en el camino caliente: ni PolicyManager, ni getSystemService,
 *     ni concatenación de strings para logs. Todo cacheado en campos.
 *   • Nada de consultas al PackageManager por evento. Se cachean con TTL.
 *   • Todo recorrido del árbol de nodos lleva tope de profundidad Y tope de nodos.
 *   • Los logs de diagnóstico van detrás de `if (VERBOSE)`. Como VERBOSE es una
 *     constante `false`, R8 elimina por completo el bloque en la versión final.
 *   • El snapshot de configuración se lee una vez por ráfaga desde SharedPreferences,
 *     no por evento individual.
 */
class LockSuiteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: LockSuiteAccessibilityService? = null
        private const val TAG = "LockSuite_WV"

        fun disableSelfIfRunning() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    instance?.disableSelf()
                } catch (_: Throwable) {}
            }
        }

        fun onTempInstallWindowClosed() {
            val svc = instance ?: return
            svc.cachedFlags = null
            svc.mainHandler.post {
                com.ejemplo.locksuite.util.Safe.guard("a11y.tempInstallClosed") {
                    val f = svc.flags()
                    val playWin = svc.findWindowRootForPackages(setOf(PKG_PLAY_STORE))
                    val playVisible = if (playWin != null) {
                        playWin.first.recycle()
                        true
                    } else {
                        false
                    }
                    val topPkg = svc.getOriginApp()
                    val allowFallbackTop = !playVisible && svc.hasNoInteractiveWindows() && topPkg == PKG_PLAY_STORE
                    if (!f.suspended && !f.playUpdateActive &&
                        !com.ejemplo.locksuite.util.PlayStoreSurgicalManager.shouldMonitorOverlay(svc.applicationContext) &&
                        (playVisible || allowFallbackTop) &&
                        (f.playStoreAccessibilityBlocked || f.playStoreOpenNoImagesEffective || svc.policyManager.isPlayStoreAppBlocked())
                    ) {
                        Log.i(TAG, "🔒 Ventana temporal cerrada con Play Store abierta: redirigiendo")
                        if (com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(svc.applicationContext)) {
                            com.ejemplo.locksuite.util.PlayStoreSurgicalManager.bringStoreToFront(svc.applicationContext)
                        } else {
                            svc.performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
            }
        }

        fun onPlayStoreOpenModeDisabled() {
            val svc = instance ?: return
            svc.cachedFlags = null
            svc.mainHandler.post {
                com.ejemplo.locksuite.util.Safe.guard("a11y.playStoreOpenModeDisabled") {
                    val f = svc.flags()
                    val allowPlayTemp = f.tempInstallActive &&
                        com.ejemplo.locksuite.mdm.TempInstallWindowManager.isActive(svc.applicationContext)
                    val playWin = svc.findWindowRootForPackages(setOf(PKG_PLAY_STORE))
                    val playVisible = if (playWin != null) {
                        playWin.first.recycle()
                        true
                    } else {
                        false
                    }
                    val topPkg = svc.getOriginApp()
                    val allowFallbackTop = !playVisible && svc.hasNoInteractiveWindows() && topPkg == PKG_PLAY_STORE
                    if (!f.suspended && !f.playUpdateActive && !allowPlayTemp &&
                        !com.ejemplo.locksuite.util.PlayStoreSurgicalManager.shouldMonitorOverlay(svc.applicationContext) &&
                        (playVisible || allowFallbackTop) &&
                        (f.playStoreAccessibilityBlocked || f.playStoreOpenNoImagesEffective || svc.policyManager.isPlayStoreAppBlocked())
                    ) {
                        Log.i(TAG, "🔒 Modo Play Store desactivado con Play Store abierta: redirigiendo")
                        if (com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(svc.applicationContext)) {
                            com.ejemplo.locksuite.util.PlayStoreSurgicalManager.bringStoreToFront(svc.applicationContext)
                        } else {
                            svc.performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
            }
        }

        /**
         * Logs de diagnóstico del camino caliente. Dejar en `false` para producción.
         * Al ser `const`, el compilador de Kotlin y R8 eliminan por completo los
         * bloques `if (VERBOSE) { ... }` — no queda ni la rama ni el string.
         * (El proyecto tiene `buildConfig = false`, por eso no se usa BuildConfig.DEBUG.)
         */
        private const val VERBOSE = false

        private const val SETTINGS_PKG = "com.android.settings"
        private const val LOCKSUITE_PKG = "com.ejemplo.locksuite"
        private const val DEBOUNCE_MS = 300L
        /** Tope de espera de los re-escaneos diferidos cuando la pantalla no se queda quieta. */
        private const val SCAN_MAX_WAIT_MS = 1_200L
        /**
         * Debounce del RE-ESCANEO del árbol durante el scroll en portales cautivos.
         * Con `translateRegions()` los recuadros se corren con el delta del propio evento;
         * este debounce gobierna cada cuánto se recorre el árbol para ajustar.
         */
        private const val IMAGE_SCROLL_DEBOUNCE_MS = 90L
        private const val PKG_WHATSAPP = "com.whatsapp"
        private const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        private const val PKG_PLAY_STORE = "com.android.vending"
        private const val PKG_HTML_VIEWER = "com.android.htmlviewer"
        private const val PLAY_UPDATE_DEBOUNCE_MS = 250L

        /** Vida útil del cache de "qué paquetes son navegadores". */
        private const val BROWSER_CACHE_TTL_MS = 10 * 60 * 1000L

        /** Vida útil del snapshot de flags, como red de seguridad además del listener. */
        private const val FLAGS_MAX_AGE_MS = 3_000L

        /** Topes de seguridad para cualquier recorrido del árbol de accesibilidad. */
        private const val MAX_TREE_DEPTH = 40
        private const val MAX_NODES_PER_SCAN = 2_500

        /** Mínimo entre re-escaneos de WebView por CONTENT_CHANGED en el mismo paquete. */
        private const val WEBVIEW_CONTENT_SCAN_MIN_MS = 1_200L

        /** Mínimo entre escaneos del marcador ante ráfagas de CONTENT_CHANGED. */
        private const val DIALER_SCAN_MIN_MS = 500L

        /**
         * Antirrebote del detector estructural de navegadores embebidos (B.60).
         *
         * Es alto a propósito. El detector recorre el árbol de vistas, y `B.13` pasó
         * una sesión entera sacando del camino caliente cosas razonables en sí mismas
         * que mataban la fluidez del equipo. Además solo corre en cambio de ventana:
         * un usuario no abre un navegador embebido nuevo cada segundo y medio.
         */
        private const val IAB_REARM_MS = 900L
        private const val IAB_CUSTOM_TAB_CONTENT_THROTTLE_MS = 700L
        private const val IAB_FRAGMENT_CONTENT_THROTTLE_MS = 3_000L

        /**
         * Cuántas cadenas nativas como mucho junta el retrato de cada tipo (ids, editables,
         * descripciones). Como `walkIab()` ya NO desciende dentro del DOM del WebView para
         * estas listas, 80 vistas nativas alcanzan de sobra sin truncar barras inferiores.
         */
        private const val MAX_IAB_STRINGS = 80
        private const val MAX_WEBVIEW_FRAMELESS_TEXTS = 60
        private const val MAX_WEBVIEW_FRAMELESS_NODES = 120
        private const val MAX_WEBVIEW_FRAMELESS_DEPTH = 14
        private const val MAX_WEBVIEW_FRAMELESS_TEXT_LEN = 110

        /** Pausa tras un rebote fallido en Mercado Pago, para no encadenar "atrás". */
        private const val MP_BACKOFF_MS = 4_000L

        /** Pausa tras tener que forzar HOME desde el menú de Accesibilidad de Ajustes. */
        private const val ACC_BOUNCE_BACKOFF_MS = 3_000L

        // ── Flujo de actualización por Play Store ──
        /** Mínimo entre dos relanzamientos de Play Store si el usuario se va a otra app. */
        private const val STORE_RELAUNCH_MIN_MS = 1_500L
        /** Mínimo entre dos clics automáticos, para no encadenar toques sobre la misma pantalla. */
        private const val UPDATE_CLICK_COOLDOWN_MS = 1_500L
        /** Con "Abrir" en pantalla y sin haber hecho nada, se da por ya actualizada pasado esto. */
        private const val UPDATE_UP_TO_DATE_GRACE_MS = 3_000L
        /** Sin haber podido clickear ni ver progreso pasado esto, se aborta y se destapa la pantalla. */
        private const val UPDATE_STALL_MS = 75_000L
        /** Cada cuánto el flujo vuelve a mirar la pantalla, sin depender de eventos. */
        private const val UPDATE_TICK_MS = 700L
        /** Cuánto se espera tras apretar un candidato antes de probar el siguiente. */
        private const val CANDIDATE_WAIT_MS = 2_500L
        /** Cuántos candidatos distintos se prueban antes de rendirse. */
        private const val MAX_CANDIDATES = 6
        /** Máximo de avisos emergentes/hojas (ej. Asistente IA, Play Points) que se descartan por sesión. */
        private const val MAX_DISMISSALS = 3
        /** Cuántos padres se suben como máximo buscando quién acepta el clic. */
        private const val CLICK_PARENT_DEPTH = 6

        // ── Correcciones del 3/9/2026 (CAT S22 Flip / Android 11) ──
        //
        // El equipo del reporte es un Snapdragon 215 con 2 GB de RAM y una pantalla
        // de 480×640. Los tres números de abajo son los que estaban calibrados
        // contra un teléfono normal y no contra ese.

        /**
         * Cuánto se espera a que la ficha de Play Store TERMINE DE DIBUJARSE antes
         * de sacar cualquier conclusión.
         *
         * Antes había un solo número, 3,5 s, contados desde que aparecía la VENTANA
         * de Play Store. Pero la ventana existe apenas arranca la Activity, cuando
         * la ficha todavía es una pantalla en blanco: en un equipo lento la ficha
         * tarda entre 4 y 8 s en tener botones. O sea que el flujo concluía "no hay
         * ningún botón" sobre una pantalla que todavía no había dibujado ninguno, y
         * cerraba informando "la app ya está actualizada". Un falso éxito, y encima
         * el que hace que el dueño busque el problema donde no está.
         *
         * Ahora hay dos condiciones y las dos tienen que cumplirse: que haya pasado
         * este tiempo Y que la ficha tenga contenido dibujado (`Result.rendered`).
         */
        private const val UPDATE_CARD_RENDER_MS = 9_000L

        /**
         * Tope duro para dejar de esperar a que la ficha se dibuje. Si pasó esto y
         * la pantalla sigue vacía, el problema no es la lentitud: es que Play Store
         * no está mostrando la ficha (sin red, sin cuenta, ficha inexistente).
         */
        private const val UPDATE_CARD_GIVEUP_MS = 30_000L

        /**
         * Cuánto puede quedarse la descarga sin avanzar un solo punto porcentual
         * antes de darla por trabada. Cubre el caso "Play Store dejó la descarga
         * esperando Wi-Fi" y el caso "no hay espacio y el sistema abortó la sesión".
         * Antes no existía ningún tope acá: el ciclo salía por un `return` que
         * estaba ANTES del freno por estancamiento, así que la única salida era el
         * watchdog de 10 minutos.
         */
        private const val DOWNLOAD_STALL_MS = 150_000L

        /**
         * En una pantalla chica la fila de botones puede quedar debajo del borde
         * visible, y Android no instancia en el árbol de accesibilidad lo que no
         * está dibujado: el botón "Actualizar" simplemente no existe para nosotros.
         * Cuando la ficha ya está dibujada y no aparece ningún candidato, se baja
         * un poco antes de rendirse. Tope bajo a propósito: bajar de más lleva a
         * los carruseles de "apps similares", que es el bug 4 de B.9.
         */
        private const val MAX_UPDATE_SCROLLS = 3
        private const val SCROLL_COOLDOWN_MS = 1_200L

        /**
         * 26/10/2026 (B.97) — cuánto puede quedarse Google Play con la descarga "en
         * cola" (barra en la fila de botones que NO avanza, y sin sesión de instalación)
         * antes de cerrar diciendo eso. Antes no había tope: cualquier barra de progreso
         * en pantalla se leía como "descargando" y la única salida era el watchdog de 10
         * minutos. Una barra CON valor que avanza reinicia la cuenta: es una descarga de
         * verdad (versiones de Play Store que bajan antes de abrir la sesión).
         */
        private const val QUEUED_STALL_MS = 240_000L

        /**
         * B.97 — cuánto tiene que SOSTENERSE "Esperando Wi-Fi / esperando red" en la
         * descarga para cerrar diciéndolo. Un cambio de red hace parpadear ese cartel en
         * una descarga que sigue sola; cerrar al primer cuadro la cortaba.
         */
        private const val WAITING_NETWORK_CONFIRM_MS = 10_000L

        // Paquetes que actúan como renderizadores de WebView del sistema
        private val WEBVIEW_PROVIDER_PACKAGES = setOf(
            "com.google.android.webview",
            "com.android.webview",
            "com.android.chrome",
            "com.google.android.apps.chrome"
        )

        // Paquetes de navegadores conocidos
        private val KNOWN_BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "org.mozilla.firefox",
            "org.mozilla.focus",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.microsoft.emmx",
            "com.sec.android.app.sbrowser",
            "com.brave.browser",
            "com.duckduckgo.mobile.android",
            "com.android.browser",
            "com.UCMobile.intl",
            "com.kiwibrowser.browser",
            "com.android.htmlviewer",
            "com.google.android.googlequicksearchbox" // App de Google / Asistente / Lens (Punto 1)
        )

        private const val PKG_MERCADOPAGO = "com.mercadopago.wallet"

        // ──────────────────────────────────────────────────────────────
        // Detección de la sección "Ofertas" de Mercado Pago
        //
        // 16/9/2026: las listas y la decisión se mudaron a `mdm/MercadoPagoOffersPolicy`,
        // que es una función pura con banco de pruebas. Acá quedó solo el recorrido del
        // árbol, que es lo único que necesita el servicio.
        //
        // El porqué de la mudanza, resumido (el detalle largo está en ese archivo): la
        // regla *"pantalla WebView de Mercado Pago + UNA palabra débil → bloquear"*
        // sacaba al usuario del asistente (Mago) y de cobros de ANSES, porque casi toda
        // Mercado Pago es una pantalla WebView y palabras como "beneficio" o "descuento"
        // aparecen sueltas en pantallas perfectamente legítimas. Se estaba tratando la
        // MENCIÓN de una palabra como si fuera la SECCIÓN.
        //
        // Si se escapa una pantalla de ofertas: agregar su título o su id de vista a las
        // listas de ese archivo — que ahora el panel te dice cuáles son (`layer3Audit`).
        // **No volver a la regla de una sola palabra débil.**
        // ──────────────────────────────────────────────────────────────

        /**
         * Tope de cadenas que junta el retrato de Mercado Pago. Sin esto, una pantalla
         * con doscientos nodos de texto armaría doscientas cadenas en el hilo principal
         * — el multiplicador del camino caliente que B.13 pasó una sesión entera sacando
         * de este archivo.
         */
        private const val MAX_MP_CADENAS = 60
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCheckedAt = 0L

    // ── Re-escaneos diferidos por CONTENT_CHANGED (30/12/2026, B.173) ──
    // La espera es la de siempre cuando la pantalla se queda quieta. Lo nuevo es el tope: con un
    // video o una cuenta regresiva en pantalla los avisos no paran, y sin tope la revisión se
    // postergaba para siempre. Ver CoalescedDelay.
    private val whatsappScanDelay = com.ejemplo.locksuite.util.CoalescedDelay(350L, SCAN_MAX_WAIT_MS)
    private val mercadoPagoScanDelay = com.ejemplo.locksuite.util.CoalescedDelay(350L, SCAN_MAX_WAIT_MS)
    private val mlClipsScanDelay = com.ejemplo.locksuite.util.CoalescedDelay(300L, SCAN_MAX_WAIT_MS)
    private val geminiMessagesScanDelay = com.ejemplo.locksuite.util.CoalescedDelay(300L, SCAN_MAX_WAIT_MS)
    private val santanderScanDelay = com.ejemplo.locksuite.util.CoalescedDelay(300L, SCAN_MAX_WAIT_MS)

    private fun postCoalesced(r: Runnable, delay: com.ejemplo.locksuite.util.CoalescedDelay) {
        mainHandler.removeCallbacks(r)
        mainHandler.postDelayed(r, delay.onEvent(SystemClock.elapsedRealtime()))
    }

    private fun cancelCoalesced(r: Runnable, delay: com.ejemplo.locksuite.util.CoalescedDelay) {
        mainHandler.removeCallbacks(r)
        delay.reset()
    }

    /** Último reposicionamiento de recuadros de imágenes por scroll (elapsedRealtime). */
    private var lastImageScrollAt = 0L

    private val whatsappScanRunnable = Runnable {
        // 7/11/2026 (B.112): hilo principal; una excepción acá mataba el proceso con el servicio enlazado.
        com.ejemplo.locksuite.util.Safe.guard("a11y.whatsappScan") {
            whatsappScanDelay.reset()
            val f = flags()
            if (f.waStatus || f.waChannels || f.waMediaBalanced) {
                scanWhatsAppTree(f.waStatus, f.waChannels, lastWaPkgName, lastWaWindowClassName, f.waMediaBalanced)
            }
        }
    }

    // Stack de paquetes activos: [0] = el más reciente que NO es browser/webview-provider
    private val appPackageStack = ArrayDeque<String>(5)

    // True cuando la ventana más reciente con cambio de estado fue LockSuite mismo
    // (ej. GoogleVerificationActivity). Evita atribuir eventos de WEBVIEW_PROVIDER_PACKAGES
    // a una app bloqueada anterior que quedó en appPackageStack (B.147).
    @Volatile private var lockSuiteInForeground = false

    // Guardas de rebote separadas por función. Antes había UNA sola compartida, así que
    // un bloqueo de WhatsApp en curso hacía que se perdiera en silencio un bloqueo de
    // Mercado Pago o de WebView que ocurriera en esos 700 ms.
    @Volatile private var webViewBlockInProgress = false
    @Volatile private var waBlockInProgress = false
    @Volatile private var mpBlockInProgress = false

    // Overlay de actualización de apps y tapado de imágenes en portales cautivos
    lateinit var overlayManager: BlockOverlayManager

    // ──────────────────────────────────────────────
    // Servicios del sistema cacheados
    //
    // getSystemService() no es gratis: hace una búsqueda por nombre y, la primera vez,
    // una llamada al ServiceManager. Antes se llamaba en cada evento.
    // ──────────────────────────────────────────────
    private val powerManager: PowerManager by lazy {
        getSystemService(Context.POWER_SERVICE) as PowerManager
    }

    /**
     * Instancia única de PolicyManager. Antes se construía una nueva
     * (`PolicyManager(applicationContext)`) en CADA evento y en cada runnable de
     * escaneo — hasta cuatro por evento. Su constructor resuelve el DevicePolicyManager
     * y arma un ComponentName, así que eran decenas de objetos por segundo tirados a la
     * basura, con la presión de GC que eso implica.
     *
     * Cachear la instancia NO congela la configuración: PolicyManager lee las
     * SharedPreferences en cada getter, así que sigue viendo los cambios al instante.
     */
    private val policyManager: PolicyManager by lazy { PolicyManager(applicationContext) }

    private val mdmPrefs: SharedPreferences by lazy { PrefsHelper.getMdmPrefs(applicationContext) }

    // ──────────────────────────────────────────────
    // Snapshot de configuración
    //
    // Cada evento leía entre 3 y 8 booleanos de SharedPreferences. Ahora se leen una
    // vez y se guardan; el snapshot se invalida solo cuando algo escribe en las prefs
    // (listener) y, por las dudas, se vuelve a leer si tiene más de FLAGS_MAX_AGE_MS.
    // ──────────────────────────────────────────────
    private class Flags(
        val suspended: Boolean,
        val waStatus: Boolean,
        val waChannels: Boolean,
        val waMediaBalanced: Boolean,
        val assistantBlocked: Boolean,
        val mlClipsBlocked: Boolean,
        val mpOffers: Boolean,
        val settingsEvasion: Boolean,
        val playStoreAccessibilityBlocked: Boolean,
        val updateInProgress: Boolean,
        val updatingPkg: String?,
        /**
         * Ruta del flujo de actualización (B.97). Todo lo que este servicio hace por una
         * actualización —tapar, manejar Play Store, relanzarla, dejarla abierta, no seguir
         * el scroll— es SOLO para la ruta de Google Play. La de la Tienda es silenciosa:
         * el usuario sigue con el teléfono y los filtros tienen que seguir andando.
         */
        val updateRoute: String,
        /** Rebotar al usuario si entra al menú de Accesibilidad de Ajustes. */
        val accSettingsBounce: Boolean,
        /** Rebotar las pantallas web de la cuenta de Google (historial, actividad). */
        val googleAccountWeb: Boolean,
        /** Modo estricto: rebota TAMBIÉN "Gestionar tu cuenta de Google" entera. */
        val googleAccountStrict: Boolean,
        /** Rebotar el selector de foto de contacto / Google Illustrations / Google Fotos. */
        val contactPhotoPicker: Boolean,
        val geminiMessages: Boolean,
        val santanderBlock: Boolean,
        /** Vigilar la ventana de "Iniciar sesión en la red" (portal cautivo). */
        val captivePortalGuard: Boolean,
        /** Tapar las imágenes DE esa ventana. Se puede apagar sin apagar el guard. */
        val captivePortalCoverImages: Boolean,
        /** Detector estructural de navegadores embebidos (B.60 → B.154). */
        val iabFinder: Boolean,
        /** El detector solo anota y no bloquea. En perfiles operativos se aplica en false. */
        val iabSimulation: Boolean,
        /** Modo global del detector IAB (`standard` o `strict`). */
        val iabMode: String,
        /** Reglas DNS personalizadas por dominio para evaluar URLs visibles en IAB / Custom Tabs. */
        val dnsAllowedDomains: Set<String>,
        val dnsBlockedDomains: Set<String>,
        val dnsRuleTrie: DomainRuleTrie,
        /** Bloquear cambio de idioma del sistema o por app (Android 13+). */
        val localeChangeBlocked: Boolean,
        /** Ventana temporal para permitir instalar apps y abrir Play Store. */
        val tempInstallActive: Boolean,
        /** Modo Play Store abierta sin imágenes (solo apps autorizadas). */
        val playStoreOpenNoImagesEffective: Boolean,
        val takenAt: Long
    ) {
        /** ¿Hay un flujo de actualización POR GOOGLE PLAY en curso? */
        val playUpdateActive: Boolean
            get() = updateInProgress && !updatingPkg.isNullOrBlank() &&
                updateRoute == UpdateFlowManager.ROUTE_PLAY_STORE
    }

    private data class CachedDnsRules(
        val allowed: Set<String>,
        val blocked: Set<String>,
        val trie: com.ejemplo.locksuite.dns.DomainRuleTrie
    )

    @Volatile private var cachedFlags: Flags? = null
    @Volatile private var cachedDnsRules: CachedDnsRules? = null
    private var settingsAntiEvasionBackoffUntil: Long = 0L
    private var webViewHomeBackoffUntil: Long = 0L

    // Se guarda como campo porque SharedPreferences mantiene los listeners con
    // referencias débiles: si no lo retenemos, el recolector se lo lleva y dejamos
    // de enterarnos de los cambios de configuración.
    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "layer3_audit") return@OnSharedPreferenceChangeListener
            if (key == null || key.startsWith("dns_")) {
                cachedDnsRules = null
            }
            cachedFlags = null
        }

    private fun flags(): Flags {
        val cached = cachedFlags
        if (cached != null && SystemClock.elapsedRealtime() - cached.takenAt < FLAGS_MAX_AGE_MS) {
            return cached
        }
        val p = mdmPrefs
        val dns = cachedDnsRules ?: run {
            val (a, b) = DomainRuleManager.splitRulesFromPrefs(p)
            val t = DomainRuleManager.buildRuleTrieFromPrefs(p)
            CachedDnsRules(a, b, t).also { cachedDnsRules = it }
        }
        val dnsAllowed = dns.allowed
        val dnsBlocked = dns.blocked
        val dnsTrie = dns.trie
        val fresh = Flags(
            suspended = policyManager.isLockSuiteSuspended(),
            waStatus = policyManager.isWhatsAppBlockStatusEnabled(),
            waChannels = policyManager.isWhatsAppBlockChannelsEnabled(),
            waMediaBalanced = policyManager.isWhatsAppMediaBalancedBlocked(),
            assistantBlocked = policyManager.isAssistantBlocked(),
            mlClipsBlocked = policyManager.isMercadoLibreClipsBlocked(),
            mpOffers = policyManager.isMercadoPagoBlockOffersAccessibilityEnabled(),
            settingsEvasion = p.getBoolean("settings_evasion_enabled", false),
            playStoreAccessibilityBlocked = policyManager.isPlayStoreAccessibilityBlocked(),
            updateInProgress = p.getBoolean("mdm_install_in_progress", false),
            updatingPkg = p.getString("updating_package", null),
            // Ausente = Google Play: es lo que deja un flujo de una versión anterior.
            updateRoute = p.getString(UpdateFlowManager.KEY_ROUTE, UpdateFlowManager.ROUTE_PLAY_STORE)
                ?: UpdateFlowManager.ROUTE_PLAY_STORE,
            accSettingsBounce = p.getBoolean("acc_protect_bounce_settings", false),
            // Encendido por defecto: ver el comentario de PolicyManager sobre por qué
            // este interruptor es la excepción a "todo apagado de fábrica".
            googleAccountWeb = p.getBoolean("block_google_account_web", true),
            // Por defecto NORMAL: el modo estricto rebota la pantalla entera de la
            // cuenta y eso dejó al dueño sin poder administrarla (ver GoogleAccountWebPolicy).
            googleAccountStrict = GoogleAccountWebPolicy.isStrict(
                p.getString(GoogleAccountWebPolicy.KEY_MODE, GoogleAccountWebPolicy.MODE_NORMAL)
            ),
            contactPhotoPicker = p.getBoolean("block_contact_photo_picker", true),
            geminiMessages = p.getBoolean("block_gemini_messages", true),
            santanderBlock = p.getBoolean(com.ejemplo.locksuite.mdm.SantanderBlockPolicy.KEY_ENABLED, true),
            captivePortalGuard = p.getBoolean(CaptivePortalPolicy.KEY_ENABLED, true),
            // Encendido por defecto, igual que el guard. Es la válvula de escape del
            // 8/9: si un portal real queda inusable con las imágenes tapadas, el
            // administrador apaga SOLO esto desde el panel y el resto del guard sigue.
            captivePortalCoverImages = p.getBoolean(CaptivePortalPolicy.KEY_COVER_IMAGES, true),
            // B.60 — APAGADO de fábrica, y en SIMULACIÓN de fábrica. Los dos valores
            // por omisión son deliberados y van en direcciones distintas a propósito:
            // encender el detector no puede alcanzar para que empiece a bloquear. El
            // falso positivo de un detector estructural rompe una app y nadie sabe por
            // qué — este proyecto ya lo pagó en B.43, B.50 y B.15.
            iabFinder = p.getBoolean(EmbeddedBrowserDetector.KEY_ENABLED, false),
            iabSimulation = p.getBoolean(EmbeddedBrowserDetector.KEY_SIMULATION, true),
            iabMode = EmbeddedBrowserDetector.normalizeGlobalMode(
                p.getString(EmbeddedBrowserDetector.KEY_MODE, EmbeddedBrowserDetector.MODE_STANDARD)
            ),
            dnsAllowedDomains = dnsAllowed,
            dnsBlockedDomains = dnsBlocked,
            dnsRuleTrie = dnsTrie,
            localeChangeBlocked = policyManager.isLocaleChangeBlocked(),
            tempInstallActive = p.getBoolean(com.ejemplo.locksuite.mdm.TempInstallWindowManager.KEY_ACTIVE, false),
            playStoreOpenNoImagesEffective = policyManager.isPlayStoreOpenNoImagesEffective(),
            takenAt = SystemClock.elapsedRealtime()
        )
        cachedFlags = fresh
        return fresh
    }

    // ──────────────────────────────────────────────
    // Cache de clasificación de paquetes
    //
    // isBrowserPackage() hacía un packageManager.queryIntentActivities(MATCH_ALL) —
    // una llamada IPC que enumera TODAS las actividades capaces de abrir https en el
    // equipo — por cada paquete desconocido. Y se la llamaba desde trackPackage(), o
    // sea EN CADA EVENTO DE ACCESIBILIDAD. Era, de lejos, el mayor consumo de CPU del
    // servicio. Ahora se consulta una sola vez cada BROWSER_CACHE_TTL_MS y se guarda
    // el conjunto completo; la comprobación por evento pasa a ser un lookup O(1).
    // ──────────────────────────────────────────────
    @Volatile private var browserPkgCache: Set<String> = emptySet()
    private var browserPkgCacheAt = 0L

    private val sysInputCache = HashMap<String, Boolean>(32)

    private fun browserPackages(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        if (browserPkgCacheAt != 0L && now - browserPkgCacheAt < BROWSER_CACHE_TTL_MS) {
            return browserPkgCache
        }
        val resolved = try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            }
            list.mapTo(HashSet()) { it.activityInfo.packageName }
        } catch (e: Exception) {
            emptySet<String>()
        }
        browserPkgCache = resolved
        browserPkgCacheAt = now
        return resolved
    }

    private fun isBrowserPackage(packageName: String): Boolean {
        if (KNOWN_BROWSER_PACKAGES.contains(packageName)) return true
        return browserPackages().contains(packageName)
    }

    private val updateTickRunnable = object : Runnable {
        override fun run() {
            // 7/11/2026 (B.112): hilo principal; una excepción acá mataba el proceso con el servicio enlazado.
            com.ejemplo.locksuite.util.Safe.guard("a11y.updateTick") {
                val ctx = applicationContext
                val pkg = UpdateFlowManager.currentPackage(ctx)
                // B.97: solo la ruta de Google Play tiene ciclo; la de la Tienda no toca la pantalla.
                if (pkg.isNullOrBlank() || !UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                    return   // sin re-encolar: el flujo terminó (o no es de Google Play)
                }
                try {
                    scanAndAct(pkg)
                } catch (e: Exception) {
                    Log.w(TAG, "tick de actualización: ${e.message}")
                }
                mainHandler.postDelayed(this, UPDATE_TICK_MS)
            }
        }
    }

    /** La llama UpdateFlowManager.start(). */
    fun startUpdateTicker() {
        mainHandler.removeCallbacks(updateTickRunnable)
        mainHandler.post(updateTickRunnable)
    }

    /** La llama UpdateFlowManager.finish(). Tiene que estar en TODOS los caminos de salida. */
    fun stopUpdateTicker() {
        mainHandler.removeCallbacks(updateTickRunnable)
    }

    // ── B.164: Guardia de ficha de Google Play (sin overlays ni cortinas) ────
    private var lastSurgicalEvalAt: Long = 0L
    private var lastSurgicalScrollAt: Long = 0L
    private var surgicalSessionStartedAtMs: Long = 0L
    private var surgicalAnchoredTitle: String? = null
    private var surgicalAnchoredDeveloper: String? = null
    private var surgicalAnchoredHeaderTopPx: Int = -1
    private var surgicalAnchoredHeaderBottomPx: Int = -1
    private var surgicalAnchoredWindowWidthPx: Int = -1
    private var surgicalPreviousAnchoredTitle: String? = null
    private var surgicalKnownAliases: Set<String> = emptySet()
    private var surgicalMissingHeaderSinceMs: Long = 0L
    private var surgicalUserInteractedBeforeAnchor: Boolean = false
    private var surgicalPromoDismissAttempts: Int = 0
    private var surgicalStatusBarHeightPx: Int = -1
    private val surgicalDeferredEvalRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.surgicalDeferredEval") {
            evaluateSurgicalPlayStoreScreen(fromTicker = false, fromScroll = false)
        }
    }

    private val surgicalTickRunnable = object : Runnable {
        override fun run() {
            com.ejemplo.locksuite.util.Safe.guard("a11y.surgicalTick") {
                val ctx = applicationContext
                PlayStoreSurgicalManager.healStaleSession(ctx)
                if (!PlayStoreSurgicalManager.shouldMonitorOverlay(ctx)) {
                    stopSurgicalMonitoring()
                    return@guard
                }
                if (UpdateFlowManager.isKeyguardLocked(ctx)) {
                    PlayStoreSurgicalManager.onKeyguardOrScreenOff(ctx)
                    stopSurgicalMonitoring()
                    return@guard
                }
                // Una pantalla rara que haga fallar UNA evaluación no puede matar el ciclo: sin
                // este try, la guardia quedaba "encendida" pero sin nadie mirando la ficha.
                try {
                    evaluateSurgicalPlayStoreScreen(fromTicker = true, fromScroll = false)
                } catch (t: Throwable) {
                    com.ejemplo.locksuite.util.Safe.report("a11y.surgicalTick.eval", t)
                }
                if (PlayStoreSurgicalManager.shouldMonitorOverlay(ctx)) {
                    mainHandler.postDelayed(this, 400L)
                }
            }
        }
    }

    fun startSurgicalMonitoring(
        targetPackage: String,
        appLabel: String,
        aliases: Set<String>,
        previousAnchoredTitle: String?
    ) {
        val now = SystemClock.elapsedRealtime()
        lastSurgicalEvalAt = 0L
        lastSurgicalScrollAt = 0L
        surgicalSessionStartedAtMs = now
        surgicalAnchoredTitle = null
        surgicalAnchoredDeveloper = null
        surgicalAnchoredHeaderTopPx = -1
        surgicalAnchoredHeaderBottomPx = -1
        surgicalAnchoredWindowWidthPx = -1
        surgicalPreviousAnchoredTitle = previousAnchoredTitle
        surgicalKnownAliases = aliases.ifEmpty {
            PlayStoreSurgicalPolicy.buildKnownAliases(targetPackage, listOf(appLabel))
        }
        surgicalMissingHeaderSinceMs = 0L
        surgicalUserInteractedBeforeAnchor = false
        surgicalPromoDismissAttempts = 0
        setSurgicalEventsEnabled(true)
        mainHandler.removeCallbacks(surgicalDeferredEvalRunnable)
        mainHandler.removeCallbacks(surgicalTickRunnable)
        mainHandler.postDelayed(surgicalTickRunnable, 400L)
    }

    fun stopSurgicalMonitoring() {
        stopSurgicalTicker()
        setSurgicalEventsEnabled(false)
    }

    private fun stopSurgicalTicker() {
        mainHandler.removeCallbacks(surgicalTickRunnable)
        mainHandler.removeCallbacks(surgicalDeferredEvalRunnable)
        lastSurgicalEvalAt = 0L
        lastSurgicalScrollAt = 0L
        surgicalSessionStartedAtMs = 0L
        surgicalAnchoredTitle = null
        surgicalAnchoredDeveloper = null
        surgicalAnchoredHeaderTopPx = -1
        surgicalAnchoredHeaderBottomPx = -1
        surgicalAnchoredWindowWidthPx = -1
        surgicalPreviousAnchoredTitle = null
        surgicalKnownAliases = emptySet()
        surgicalMissingHeaderSinceMs = 0L
        surgicalUserInteractedBeforeAnchor = false
        surgicalPromoDismissAttempts = 0
    }

    private fun realScreenHeightPx(): Int {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.maximumWindowMetrics.bounds.height()
            } else {
                val pt = android.graphics.Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealSize(pt)
                if (pt.y > 0) pt.y else resources.displayMetrics.heightPixels
            }
        } catch (_: Exception) {
            resources.displayMetrics.heightPixels
        }
    }

    // ──────────────────────────────────────────────
    // Configuración del servicio
    // ──────────────────────────────────────────────
    override fun onServiceConnected() {
        // 19/11/2026 (B.125, T2.2): quién arrancó este proceso, si fue el enlace de accesibilidad.
        com.ejemplo.locksuite.diag.DiagLog.firstEntry("enlace de accesibilidad")
        // 6/11/2026 (B.110): rastro para el panel de que el servicio se enlazó.
        com.ejemplo.locksuite.diag.DiagLog.i("a11y", "Servicio de accesibilidad conectado")
        // 7/11/2026 (B.112) — LA CARRERA DEL ARRANQUE. Al desbloquear, Android enlaza este
        // servicio ANTES de mandar ACTION_USER_UNLOCKED: si el proceso nació con el equipo
        // bloqueado, a esta altura todavía no corrió la inicialización completa (Firebase,
        // idioma, receptores…). Se la completa acá. Ver LockSuiteApplication.ensureUnlockedInit.
        com.ejemplo.locksuite.LockSuiteApplication.ensureUnlockedInit(this, "servicio de accesibilidad conectado")
        connectServiceWithRetry(1)
    }

    /**
     * 7/11/2026 (B.112) — red de seguridad de la conexión. Una excepción en `onServiceConnected`
     * mataba el proceso EN EL MOMENTO MISMO en que Android acababa de enlazar el servicio: la
     * receta exacta del zombi. Ahora se anota y se reintenta (3 intentos, cada 3 s); mientras no
     * se complete, `onAccessibilityEvent` sale temprano porque `overlayManager` no existe.
     */
    private fun connectServiceWithRetry(intento: Int) {
        try {
            connectService()
        } catch (t: Throwable) {
            com.ejemplo.locksuite.util.Safe.report("a11y.onServiceConnected (intento $intento)", t)
            if (intento < 3) {
                mainHandler.postDelayed({
                    com.ejemplo.locksuite.util.Safe.guard("a11y.connectRetry") {
                        connectServiceWithRetry(intento + 1)
                    }
                }, 3_000L)
            }
        }
    }

    private var keyguardReceiverRegistered = false
    private var lastObservedKeyguardLocked: Boolean? = null
    @Volatile private var cachedScreenInteractive = true
    @Volatile private var scrollEventsEnabled = false
    @Volatile private var surgicalEventsEnabled = false

    private fun setScrollEventsEnabled(enabled: Boolean) {
        if (scrollEventsEnabled == enabled) return
        scrollEventsEnabled = enabled
        updateDynamicEventTypes()
    }

    private fun setSurgicalEventsEnabled(enabled: Boolean) {
        if (surgicalEventsEnabled == enabled) return
        surgicalEventsEnabled = enabled
        updateDynamicEventTypes()
    }

    private fun updateDynamicEventTypes() {
        try {
            val info = serviceInfo ?: return
            var types = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SELECTED
            if (scrollEventsEnabled || surgicalEventsEnabled) {
                types = types or AccessibilityEvent.TYPE_VIEW_SCROLLED
            }
            if (surgicalEventsEnabled) {
                types = types or AccessibilityEvent.TYPE_VIEW_CLICKED
            }
            info.eventTypes = types
            serviceInfo = info
        } catch (e: Exception) {
            if (VERBOSE) Log.w(TAG, "No se pudo actualizar eventTypes: ${e.message}")
        }
    }

    private val keyguardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            com.ejemplo.locksuite.util.Safe.guard("a11y.keyguardReceiver") {
                UpdateFlowManager.invalidateKeyguardCache()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        cachedScreenInteractive = false
                        PlayStoreSurgicalManager.onKeyguardOrScreenOff(applicationContext)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        cachedScreenInteractive = true
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        cachedScreenInteractive = true
                        lastObservedKeyguardLocked = false
                        val ctx = applicationContext
                        if (UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                            val pkg = UpdateFlowManager.currentPackage(ctx)
                            if (!pkg.isNullOrBlank()) {
                                mainHandler.post {
                                    com.ejemplo.locksuite.util.Safe.guard("a11y.userPresentTick") {
                                        if (UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                                            scanAndAct(pkg)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun connectService() {
        // LockSuite purgado: el equipo ya fue liberado y la app está por desinstalarse.
        // No se arranca nada y el servicio se saca solo de la lista de activos. La marca
        // la ponen DeviceRelease/EmergencyActivity (locksuite_purged).
        if (PrefsHelper.getMdmPrefs(this).getBoolean("locksuite_purged", false)) {
            try { disableSelf() } catch (_: Exception) {}
            return
        }
        // Configurar capacidades del servicio de accesibilidad.
        // TYPE_VIEW_SCROLLED solo se habilita dinámicamente mientras hay un portal cautivo
        // abierto con cobertura de imágenes activa (evita cientos de eventos/min de scroll).
        scrollEventsEnabled = false
        surgicalEventsEnabled = false
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                          AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                          AccessibilityEvent.TYPE_VIEW_SELECTED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = info.flags or
                     AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                     AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                     AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        info.notificationTimeout = 100
        serviceInfo = info

        cachedScreenInteractive = try { powerManager.isInteractive } catch (_: Exception) { true }

        // IMPORTANTE: overlayManager se inicializa ANTES de publicar `instance`.
        // PackageReceiver hace `instance?.overlayManager`, y si `instance` quedaba
        // publicado primero había una ventana real en la que ese acceso reventaba con
        // UninitializedPropertyAccessException.
        overlayManager = BlockOverlayManager(this)

        mdmPrefs.registerOnSharedPreferenceChangeListener(prefsListener)
        cachedFlags = null

        if (!keyguardReceiverRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_USER_PRESENT)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(keyguardReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(keyguardReceiver, filter)
                }
                keyguardReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo registrar receptor de keyguard: ${e.message}")
            }
        }

        val p = PrefsHelper.getMdmPrefs(this)
        if (!p.contains("accessibility_protection_enabled")) {
            p.edit().putBoolean("accessibility_protection_enabled", true).apply()
            try { policyManager.applyAccessibilityProtection(true) } catch (e: Exception) { }
        }

        instance = this
        awaitWindowList()

        // Resolver ya las señales que dependen del equipo y del idioma (componente de
        // la pantalla de Accesibilidad y su título localizado). Ver
        // refreshAccessibilitySignals().
        try { refreshAccessibilitySignals(force = true) } catch (e: Exception) { }

        // Aviso INSTANTÁNEO y certero de que la accesibilidad volvió.
        //
        // Este es el momento exacto en que el servicio empieza a funcionar, así que no
        // hace falta esperar a que ningún ciclo lo descubra ni pasar por el antirrebote:
        // se reconcilia acá mismo y las apps se liberan al toque. Junto con el aviso de
        // onDestroy() y el ContentObserver del Watchdog, el ciclo periódico queda como
        // red de seguridad y no como el mecanismo principal.
        try {
            com.ejemplo.locksuite.util.AccessibilityEnforcer.reconcileNow(applicationContext)
            com.ejemplo.locksuite.util.BootGate.tick(applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Reconciliación al conectar: ${e.message}")
        }

        // 9/9/2026 (B.54) — Si el servicio se re-vincula EN MEDIO de una
        // actualizacion (el sistema mata y recrea los servicios de accesibilidad
        // seguido, sobre todo en equipos con poca RAM como el CAT S22 Flip), el
        // ticker del flujo quedo cortado junto con el instance viejo y nadie lo
        // vuelve a arrancar: onServiceConnected() no lo miraba. Resultado: el flujo
        // seguia marcado "en curso" con Play Store destapada y la instalacion
        // habilitada, pero SIN pantalla y SIN nadie que lo llevara a un cierre con
        // motivo. En Android 12+ ni siquiera lo rescataba la alarma watchdog (ver
        // UpdateFlowManager.armWatchdog / B.54). Se re-arma el ticker, el watcher de
        // sesiones y se redibuja el overlay para que el flujo retome y termine diciendo en que quedo.
        try {
            val ctx = applicationContext
            if (com.ejemplo.locksuite.util.UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                val pkg = com.ejemplo.locksuite.util.UpdateFlowManager.currentPackage(ctx)
                if (!pkg.isNullOrBlank()) {
                    com.ejemplo.locksuite.util.UpdateFlowManager.showOverlay(
                        ctx, pkg,
                        com.ejemplo.locksuite.util.UpdateFlowManager.currentStage(ctx)
                    )
                    com.ejemplo.locksuite.util.UpdateFlowManager.ensureSessionWatcherStarted(ctx, pkg)
                    startUpdateTicker()
                    Log.i(TAG, "Flujo de actualizacion en curso al reconectar: ticker y watcher re-armados para $pkg")
                }
            }
            if (PlayStoreSurgicalManager.shouldMonitorOverlay(ctx)) {
                Log.w(TAG, "Guardia de ficha Play huérfana al reconectar accesibilidad: cerrando (fail-closed).")
                PlayStoreSurgicalManager.onAccessibilityDisconnected(ctx)
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo re-armar el flujo de actualizacion al reconectar: ${e.message}")
        }

        Log.i(TAG, "✅ LockSuiteAccessibilityService conectado (Programmatic config + XML capabilities)")
    }

    // ──────────────────────────────────────────────
    // Evento principal
    //
    // Orden deliberado: primero lo que descarta el evento con el menor costo posible,
    // después lo caro. Cada `return` temprano ahorra trabajo diez veces por segundo.
    // ──────────────────────────────────────────────
    /**
     * 7/11/2026 (B.112) — RED DE SEGURIDAD. Este método corre en el HILO PRINCIPAL del proceso
     * y el cuerpo es de ~320 líneas sin un `try` general. Una excepción cualquiera (nodo
     * reciclado, preferencia nula, estado inconsistente) no rompe un evento: MATA EL PROCESO, y
     * si el proceso muere con este servicio enlazado Android lo deja en `mCrashedServices`
     * («Activado» en Ajustes pero sin enlazar) hasta que se actualice la app o alguien apague y
     * prenda el interruptor. Ver B.109 y B.112. Perder un evento es barato; perder la
     * accesibilidad del equipo no. Va afuera del cuerpo a propósito: no se tocó ninguna línea de
     * la lógica, solo se renombró (`handleAccessibilityEvent`).
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event != null) frozenGuard.onEvent(event.windowId, event.eventTime)
            handleAccessibilityEvent(event)
        } catch (t: Throwable) {
            try {
                com.ejemplo.locksuite.diag.DiagLog.e(
                    "a11y", "Excepción en onAccessibilityEvent (atrapada para no matar el proceso)", t
                )
            } catch (_: Throwable) { }
        }
    }

    private fun handleAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::overlayManager.isInitialized) return
        val ev = event ?: return
        val packageName = ev.packageName?.toString() ?: return

        // Filtro de tipo de evento adelantado: es una comparación de enteros y descarta
        // el evento antes de tocar SharedPreferences o el PackageManager.
        val eventType = ev.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SELECTED &&
            eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return

        // Ignorar nuestra propia app (limpiando sesión de portal cautivo si salimos hacia LockSuite/Launcher)
        if (packageName == LOCKSUITE_PKG) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                lockSuiteInForeground = true
                originClearedByLauncher = true
                clearActiveCustomTabWatch()
                cancelIabRetries()
                if (PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)) {
                    val phase = PlayStoreSurgicalManager.getPhase(applicationContext)
                    val elapsed = SystemClock.elapsedRealtime() - surgicalSessionStartedAtMs
                    if (phase != PlayStoreSurgicalPolicy.Phase.LAUNCHING || elapsed >= 1_500L) {
                        PlayStoreSurgicalManager.exitPlayStore(
                            applicationContext,
                            reason = "Usuario volvió a LockSuite",
                            returnToStore = false
                        )
                    }
                }
            }
            if (captiveOpenedAt != 0L &&
                eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
                !hasActiveCaptivePortalWindow()
            ) {
                finishCaptivePortalSession()
            }
            return
        }

        // LockSuite purgado: el equipo fue liberado y la app está por desinstalarse. El
        // servicio no bloquea, no rebota y no dibuja nada, y se apaga solo (disableSelf)
        // para no quedar a medio andar si la desinstalación se demora. Va después del
        // filtro barato de tipo de evento, y se lee directo (sin la caché de flags) porque
        // es un estado terminal: no tiene que esperar a que la caché venza.
        if (mdmPrefs.getBoolean("locksuite_purged", false)) {
            if (captiveOpenedAt != 0L) finishCaptivePortalSession()
            clearActiveCustomTabWatch()
            cancelIabRetries()
            try {
                if (overlayManager.isBlockingMessageVisible()) overlayManager.hideBlockingMessageOverlay()
                overlayManager.clearAll()
            } catch (_: Exception) {}
            try { disableSelf() } catch (_: Exception) {}
            return
        }

        val f = flags()

        // ──────────────────────────────────────────────
        // LockSuite SUSPENDIDO
        //
        // El administrador levantó todas las restricciones a propósito (modo
        // "como si LockSuite no estuviera"). Mientras dure la suspensión, este
        // servicio no bloquea, no rebota, no automatiza y no dibuja nada: lo
        // único que hace es asegurarse de no dejar ninguna ventana negra suya
        // colgada en pantalla de antes de la suspensión.
        // ──────────────────────────────────────────────
        if (f.suspended) {
            if (captiveOpenedAt != 0L) finishCaptivePortalSession()
            clearActiveCustomTabWatch()
            cancelIabRetries()
            if (overlayManager.isBlockingMessageVisible()) {
                overlayManager.hideBlockingMessageOverlay()
            }
            if (overlayManager.hasRegions("")) {
                overlayManager.clearAll()
            }
            return
        }

        // Bloqueo y automatización durante actualización de apps (UPDATE_APP)
        // NOTA: este check va ANTES del check de pantalla apagada, porque UPDATE_APP
        // puede llegar con la pantalla apagada y necesitamos procesar los eventos.
        val updatingPkg = f.updatingPkg
        if (f.playUpdateActive && !updatingPkg.isNullOrBlank()) {
            // B.97: con la pantalla de bloqueo puesta no se fuerza la pantalla prendida
            // (quedaría encendida en el bolsillo hasta el watchdog) ni se relanza Play
            // Store (se abriría detrás del keyguard, sin que nadie la vea). El flujo espera
            // a que desbloqueen: ver scanAndAct.
            if (lastObservedKeyguardLocked == true && packageName != "com.android.systemui") {
                UpdateFlowManager.invalidateKeyguardCache()
            }
            val bloqueado = UpdateFlowManager.isKeyguardLocked(applicationContext)
            if (lastObservedKeyguardLocked != bloqueado) {
                lastObservedKeyguardLocked = bloqueado
                if (!bloqueado) {
                    UpdateFlowManager.invalidateKeyguardCache()
                }
            }
            // Asegurar que la pantalla esté encendida durante la actualización
            if (!bloqueado) ensureScreenOnForUpdate()
            if (packageName == PKG_PLAY_STORE) {
                handlePlayStoreAutoUpdate(ev, updatingPkg)
                return
            } else if (packageName != "com.google.android.gms" &&
                packageName != "com.google.android.packageinstaller" &&
                packageName != "com.android.packageinstaller" &&
                packageName != "com.android.systemui") {
                // La actualización sigue en curso pero al frente hay otra app.
                //
                // Dos correcciones respecto de la versión anterior:
                //
                //  1. El overlay se dibuja TAMBIÉN acá. Antes solo se dibujaba
                //     dentro de handlePlayStoreAutoUpdate(), o sea únicamente
                //     cuando el evento venía de Play Store: si el usuario salía a
                //     otra app veía esa app sin tapar.
                //
                //  2. El relanzamiento de Play Store está limitado a uno cada
                //     STORE_RELAUNCH_MIN_MS. Antes se relanzaba en CADA evento
                //     (el sistema los manda hasta diez veces por segundo) y encima
                //     con FLAG_ACTIVITY_CLEAR_TASK, así que la tarea de Play Store
                //     se destruía y recreaba sin parar y la descarga no llegaba a
                //     arrancar nunca. Es la causa más probable del síntoma "la app
                //     no se actualiza". Ahora openStore() usa solo NEW_TASK, que
                //     trae la tarea existente al frente en vez de recrearla.
                UpdateFlowManager.showOverlay(
                    applicationContext,
                    updatingPkg,
                    UpdateFlowManager.currentStage(applicationContext)
                )
                // B.99: misma puerta que el ciclo (relaunchStoreIfDue): rápida si Google Play
                // se venía viendo, cada vez más espaciada si no llega a aparecer. Y el motivo
                // dice qué apareció, sin suponer que fue el usuario: en el QEMAY-QM01 era el
                // cartel del sistema de Play Store cerrándose.
                if (!bloqueado) {
                    relaunchStoreIfDue(
                        applicationContext, updatingPkg, SystemClock.elapsedRealtime(),
                        "al frente apareció ${frenteTexto(applicationContext, packageName, false)}"
                    )
                }
                return
            }
        }

        // Garantizar que no consuma batería si la pantalla está inactiva (apagada)
        // Esto va DESPUÉS del check de UPDATE_APP, que sí necesita funcionar con pantalla apagada
        if (!cachedScreenInteractive) {
            return
        }

        // ── B.164: Guardia de ficha de Google Play (sin overlays, salida inmediata) ──
        if (!f.playUpdateActive && PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)) {
            if (UpdateFlowManager.isKeyguardLocked(applicationContext)) {
                PlayStoreSurgicalManager.onKeyguardOrScreenOff(applicationContext)
                return
            }
            val targetPkg = PlayStoreSurgicalManager.currentPackage(applicationContext)
            val phase = PlayStoreSurgicalManager.getPhase(applicationContext)
            val elapsed = SystemClock.elapsedRealtime() - surgicalSessionStartedAtMs
            when {
                packageName == PKG_PLAY_STORE -> {
                    when (eventType) {
                        AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                            if (surgicalAnchoredTitle == null) {
                                val clickedTexts = ArrayList<String>(4)
                                try {
                                    ev.text?.forEach { cs ->
                                        val t = cs?.toString()?.trim().orEmpty()
                                        if (t.isNotEmpty()) clickedTexts.add(t)
                                    }
                                    val cd = ev.contentDescription?.toString()?.trim().orEmpty()
                                    if (cd.isNotEmpty()) clickedTexts.add(cd)
                                } catch (_: Exception) { }
                                if (!PlayStoreSurgicalPolicy.isSafePreAnchorClick(clickedTexts)) {
                                    surgicalUserInteractedBeforeAnchor = true
                                }
                            }
                            mainHandler.removeCallbacks(surgicalDeferredEvalRunnable)
                            mainHandler.postDelayed(surgicalDeferredEvalRunnable, 120L)
                        }
                        AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                            if (surgicalAnchoredTitle == null) {
                                surgicalUserInteractedBeforeAnchor = true
                            }
                            lastSurgicalScrollAt = SystemClock.elapsedRealtime()
                            evaluateSurgicalPlayStoreScreen(fromTicker = false, fromScroll = true)
                        }
                        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                            lastSurgicalEvalAt = 0L
                            evaluateSurgicalPlayStoreScreen(fromTicker = false, fromScroll = false)
                        }
                        else -> {
                            evaluateSurgicalPlayStoreScreen(fromTicker = false, fromScroll = false)
                        }
                    }
                    return
                }
                packageName == PlayStoreSurgicalPolicy.PKG_GMS ||
                    packageName == PlayStoreSurgicalPolicy.PKG_GSF_LOGIN -> {
                    if (eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
                        eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
                    ) {
                        evaluateSurgicalPlayStoreScreen(fromTicker = false, fromScroll = false)
                    }
                    return
                }
                targetPkg != null && packageName == targetPkg -> {
                    PlayStoreSurgicalManager.onTargetAppOpened(applicationContext)
                    return
                }
                isLauncherPackage(packageName) -> {
                    if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (phase != PlayStoreSurgicalPolicy.Phase.LAUNCHING || elapsed >= 1_200L)
                    ) {
                        PlayStoreSurgicalManager.exitPlayStore(
                            applicationContext,
                            reason = "Usuario salió al inicio",
                            returnToStore = false
                        )
                    }
                    return
                }
                isBrowserPackage(packageName) -> {
                    if (phase == PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    } else {
                        PlayStoreSurgicalManager.exitPlayStore(
                            applicationContext,
                            reason = "Escape al navegador ($packageName)",
                            returnToStore = true
                        )
                    }
                    return
                }
                packageName != LOCKSUITE_PKG &&
                    packageName != "com.android.systemui" &&
                    packageName != "com.google.android.packageinstaller" &&
                    packageName != "com.android.packageinstaller" &&
                    !isSystemOrInputPackage(packageName) -> {
                    if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        (phase != PlayStoreSurgicalPolicy.Phase.LAUNCHING || elapsed >= 1_000L)
                    ) {
                        val isChooser = packageName == "android" ||
                            packageName.contains("chooser", ignoreCase = true) ||
                            packageName.contains("resolver", ignoreCase = true)
                        PlayStoreSurgicalManager.exitPlayStore(
                            applicationContext,
                            reason = "Cambio de app ($packageName)",
                            returnToStore = isChooser
                        )
                    }
                    return
                }
            }
        }

        // Los clics solo interesan a la guardia de ficha y al reloj de inactividad del portal cautivo.
        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            !(f.captivePortalGuard && captiveOpenedAt != 0L)
        ) {
            return
        }

        // ── Scroll: mantener los recuadros de imágenes pegados al contenido ──
        // TYPE_VIEW_SCROLLED se emite muchísimas veces durante un desplazamiento y no
        // dispara los demás bloqueos (WhatsApp/MP/WebView/Ajustes), así que se maneja
        // aparte y barato. Detalle en handleScrollEvent().
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            // 22/9/2026 — el scroll dentro de la ventana del portal cautivo es SEÑAL DE VIDA
            // (el usuario está leyendo los términos del Wi-Fi del avión). B.70 lo quiso
            // contar, pero este `return` salía antes de llegar al código del portal: solo
            // contaba CONTENT_CHANGED, y la ventana se podía cerrar con el usuario en
            // plena lectura. Es una comparación de paquete: gratis en el camino caliente.
            if (f.captivePortalGuard && captiveOpenedAt != 0L &&
                (CaptivePortalPolicy.isCaptivePortalWindow(packageName, null) ||
                    (captivePortalPkg != null && packageName == captivePortalPkg))
            ) {
                captiveLastActivityAt = SystemClock.elapsedRealtime()
            }
            handleScrollEvent(ev, packageName, f)
            return
        }

        // Bloqueo de Google Play Store por Accesibilidad fuera del flujo de actualización
        // y fuera de la ventana temporal de instalación.
        // (B.97: la ruta de la Tienda no abre Play Store, así que no la exime;
        //  B.157: la Play Store libre queda cerrada aún con playStoreOpenNoImagesEffective,
        //  redirigiendo a la Tienda de LockSuite o a Home salvo dentro de Ventana Quirúrgica).
        val allowPlayTemp = f.tempInstallActive &&
            com.ejemplo.locksuite.mdm.TempInstallWindowManager.isActive(applicationContext)
        val allowSurgicalMonitor = PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)
        val surgicalHandedOff = PlayStoreSurgicalManager.isHandedOff(applicationContext)
        val restrictDirectPlay = f.playStoreAccessibilityBlocked ||
            f.playStoreOpenNoImagesEffective ||
            surgicalHandedOff
        if (!f.playUpdateActive && !allowPlayTemp && !allowSurgicalMonitor && restrictDirectPlay) {
            if (packageName == PKG_PLAY_STORE) {
                if (UpdateFlowManager.isFinishingNoticeActive()) {
                    return
                }
                Log.w(TAG, "🚫 Bloqueo de Google Play Store por Accesibilidad activo. Bloqueando y redirigiendo...")
                Layer3Audit.anotar(
                    applicationContext, "play-store", packageName, null,
                    "Bloqueo de Play Store por Accesibilidad activo", true
                )
                overlayManager.hideBlockingMessageOverlay()
                if (surgicalHandedOff || com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(applicationContext)) {
                    PlayStoreSurgicalManager.bringStoreToFront(applicationContext)
                } else {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
                // Con una instalación silenciosa en curso (la Tienda, o la ruta de la Tienda
                // de una actualización) NO se re-imponen las restricciones: le cortaría la
                // instalación a mitad. Esa ventana la cierra quien la abrió.
                if (!f.updateInProgress && !PlayStoreSurgicalManager.isActive(applicationContext)) {
                    policyManager.restoreInstallRestrictions()
                }
                return
            } else if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                !UpdateFlowManager.isFinishingNoticeActive()
            ) {
                val splitPlay = findWindowRootForPackages(
                    setOf(PKG_PLAY_STORE),
                    allowActiveFallback = false,
                    requireMultiAppWindow = true
                )
                if (splitPlay != null) {
                    splitPlay.first.recycle()
                    Log.w(TAG, "🚫 Play Store abierta en ventana múltiple. Bloqueando y regresando a Home...")
                    Layer3Audit.anotar(
                        applicationContext, "play-store", PKG_PLAY_STORE, null,
                        "Bloqueo de Play Store en ventana múltiple", true
                    )
                    overlayManager.hideBlockingMessageOverlay()
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    if (!f.updateInProgress && !PlayStoreSurgicalManager.isActive(applicationContext)) {
                        policyManager.restoreInstallRestrictions()
                    }
                    return
                }
            }
        }

        // ── Actualizar stack de paquetes de apps reales ──
        if (packageName == "com.android.systemui" &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            val sysCls = ev.className?.toString()?.lowercase() ?: ""
            if (sysCls.contains("notification") || sysCls.contains("shade")) {
                originClearedByLauncher = true
            }
        }
        trackPackage(packageName)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            !WEBVIEW_PROVIDER_PACKAGES.contains(packageName) &&
            !isSystemOrInputPackage(packageName)
        ) {
            lockSuiteInForeground = false
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            !AccessibilityBouncePolicy.isTransientWindowPackage(packageName)
        ) {
            val evCls = ev.className?.toString()
            if (packageName != PKG_WHATSAPP && packageName != PKG_WHATSAPP_BUSINESS) {
                lastWaWindowClassName = null
                cancelCoalesced(whatsappScanRunnable, whatsappScanDelay)
            }
            lastPhotoEventPkg = packageName
            lastPhotoEventCls = evCls
            lastGAccWindowPkg = packageName
            lastGAccWindowCls = evCls
            lastLegalEventPkg = packageName
            lastLegalEventCls = evCls
        }

        // ── Bloqueo de Estados, Canales y Videos/GIFs en WhatsApp ──
        if ((f.waStatus || f.waChannels || f.waMediaBalanced) &&
            (packageName == PKG_WHATSAPP || packageName == PKG_WHATSAPP_BUSINESS)) {
            handleWhatsAppBlocking(eventType, ev, packageName, f.waStatus, f.waChannels, f.waMediaBalanced)
        }

        // ── Bloqueo de Asistente / Gemini / Circle to Search / Lens / Bixby (B.163-A) ──
        if (f.assistantBlocked &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            com.ejemplo.locksuite.mdm.AssistantBlockPolicy.shouldBlock(packageName, ev.className?.toString())
        ) {
            if (triggerAssistantBounce(packageName, ev.className?.toString())) return
        }

        // ── Bloqueo de Clips / Mercado Play en Mercado Libre (B.163-C) ──
        if (f.mlClipsBlocked && packageName == com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.PKG_MERCADOLIBRE) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                ev.className?.toString()?.takeIf { it.isNotBlank() }?.let {
                    lastMlWindowClass = it
                }
            }
            handleMercadoLibreBlocking(eventType)
        }

        // ── Bloqueo de Ofertas en Mercado Pago ──
        if (f.mpOffers && packageName == PKG_MERCADOPAGO) {
            handleMercadoPagoBlocking(eventType)
        }

        // ── Ajustes de la cuenta de Google (historial de YouTube, Mi Actividad) ──
        //
        // Costo en el camino caliente: un booleano ya cacheado, una comparación de
        // enteros y a lo sumo tres comparaciones de string sobre el nombre del
        // paquete. Solo al CAMBIAR DE VENTANA, que es cuando aparece una pantalla
        // nueva — no en los CONTENT_CHANGED, que son los que llegan diez por segundo.
        if (f.googleAccountWeb &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            GoogleAccountWebPolicy.isCandidatePackage(packageName)
        ) {
            if (handleGoogleAccountWebBounce(ev, packageName, f.googleAccountStrict)) return
        }

        // ── Bloqueo de Gemini en Google Mensajes (switch: block_gemini_messages) ──
        if (f.geminiMessages && packageName == com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                ev.className?.toString()?.takeIf { it.isNotBlank() }?.let {
                    lastGeminiMessagingWindowClass = it
                }
            }
            handleGeminiMessagesBlocking(eventType)
        }

        // ── Bloqueo quirúrgico de navegación externa en Santander Argentina (switch: block_santander_external) ──
        if (f.santanderBlock && (
                packageName == com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER ||
                (WEBVIEW_PROVIDER_PACKAGES.contains(packageName) &&
                    getOriginApp() == com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER)
            )
        ) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                ev.className?.toString()?.takeIf { it.isNotBlank() }?.let {
                    lastSantanderWindowClass = it
                }
            }
            handleSantanderBlocking(eventType)
        }

        // ── Selector de foto de contacto / Google Illustrations (switch: block_contact_photo_picker) ──
        if (f.contactPhotoPicker && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (handleContactPhotoPickerBounce(ev.className?.toString(), packageName)) return
        }

        // ── Ventana de "Iniciar sesión en la red" (portal cautivo) ──
        // Ver mdm/CaptivePortalPolicy.kt: esta ventana esquiva la VPN por diseño, así
        // que la Capa 2 no puede hacer NADA ahí. Esto es lo único que puede.
        if (f.captivePortalGuard) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                updateCaptivePortalState(packageName, ev.className?.toString())
            } else if (captiveOpenedAt != 0L &&
                (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                 eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                 eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) &&
                (CaptivePortalPolicy.isCaptivePortalWindow(packageName, ev.className?.toString()) ||
                    (captivePortalPkg != null && packageName == captivePortalPkg))
            ) {
                // Señal de vida de la ventana: la página cambió, o el usuario interactuó
                // (click, scroll), o sea que alguien la está usando. Reinicia el reloj de
                // inactividad (ver IDLE_CLOSE_MS).
                // Va ANTES del antirrebote de CONTENT_CHANGED de abajo a propósito:
                // no queremos que un trámite lento se cierre porque el antirrebote se
                // comió justo los eventos que probaban que el usuario estaba ahí.
                captiveLastActivityAt = SystemClock.elapsedRealtime()
            }
        } else if (captiveOpenedAt != 0L) {
            finishCaptivePortalSession()
        }

        // Debounce para CONTENT_CHANGED (se dispara muy seguido)
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastCheckedAt < DEBOUNCE_MS) {
                if (needsTrailingCheck(packageName, f)) {
                    scheduleTrailingCheck(packageName, DEBOUNCE_MS - (now - lastCheckedAt))
                }
                return
            }
            lastCheckedAt = now
            clearTrailingCheck(packageName)
        }

        if (VERBOSE) {
            Log.d(TAG, "EVENT pkg=$packageName type=${eventType.toEventName()} stack=${appPackageStack.toList()}")
        }

        // ── Bloqueo de WebView ──
        handleWebViewBlocking(packageName, eventType, ev.className?.toString(), ev)

        // ── Rebote de Licencias y Términos Legales en Ajustes (Punto D) ──
        //
        // 4/9 (tarde): tenía un GLOBAL_ACTION_BACK a ciegas, sin antirrebote, sin
        // excepción para el administrador y sin verificar nada. Eso es exactamente la
        // forma del bug de B.15 punto 1 ("rebota mucho más cosas, casi no se puede
        // abrir Ajustes"), que costó una sesión entera. Ahora tiene las dos guardas
        // mínimas que tienen todos los demás rebotes del archivo.
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (isSettingsPackage(packageName) ||
                packageName == GoogleAccountWebPolicy.PKG_GMS ||
                packageName == PKG_HTML_VIEWER)
        ) {
            val cls = ev.className?.toString() ?: ""
            if (isLegalOrLicenseScreen(packageName, cls) &&
                !com.ejemplo.locksuite.security.SessionManager.isActive()
            ) {
                val now = SystemClock.elapsedRealtime()
                if (now < legalBounceBackoffUntil) {
                    scheduleDeferredLegalRecheck(packageName, cls, legalBounceBackoffUntil - now)
                } else if (performLegalLicenseBounce(packageName, cls)) {
                    return
                }
            }
        }

        // ── Rebote de cambio de idioma por aplicación (Android 13+ / API 33+) ──
        if (f.localeChangeBlocked &&
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            isSettingsPackage(packageName)
        ) {
            val cls = ev.className?.toString() ?: ""
            if ((cls.contains("AppLocalePicker", ignoreCase = true) ||
                 cls.contains("AppLocaleDetails", ignoreCase = true) ||
                 cls.contains("LocalePicker", ignoreCase = true)) &&
                !com.ejemplo.locksuite.security.SessionManager.isActive()
            ) {
                Log.w(TAG, "🚫 Selector de idioma detectado ($cls): rebotando al usuario.")
                Layer3Audit.anotar(
                    applicationContext, "idioma", packageName, cls,
                    "selector de idioma del sistema o por aplicación bloqueado", true
                )
                val match = findWindowRootForPackages(setOf(packageName))
                val isFocused = if (match != null) {
                    match.first.recycle()
                    match.second
                } else {
                    true
                }
                performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
                return
            }
        }

        // ── Rebote selectivo de LockSuite dentro de Accesibilidad en Ajustes ──
        if (!isSettingsPackage(packageName)) {
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                !AccessibilityBouncePolicy.isTransientWindowPackage(packageName)
            ) {
                inAccessibilityContext = false
                lastSettingsClass = ""
                lastSettingsWindowTitleFolded = ""
            }
        } else if (f.accSettingsBounce) {
            if (handleAccessibilitySettingsBounce(packageName, ev, eventType)) return
        }

        // ── Anti-evasión en Ajustes ──
        if (f.settingsEvasion && isSettingsPackage(packageName)) {
            handleSettingsAntiEvasion(packageName)
        }

        // ── Códigos secretos en el marcador ──
        if (isDialerLikePackage(packageName)) {
            handleDialerIntercept(eventType)
        }

        // ── Tapado de imágenes en portales cautivos Wi-Fi (Opción B, B.126) ──
        handleCaptivePortalImageCover(packageName)
    }

    // ──────────────────────────────────────────────
    // Revisión de CIERRE de una ráfaga de CONTENT_CHANGED (30/12/2026, B.173)
    //
    // El antirrebote global atiende el PRIMER aviso de cada ráfaga y descarta los que llegan en
    // los 300 ms siguientes. Pero las pantallas de Ajustes se arman en tandas: el primer aviso
    // llega con la pantalla a medio dibujar y el último —cuando aparecen "Forzar detención", el
    // interruptor de LockSuite o el WebView— era justo uno de los descartados. Si después la
    // pantalla se quedaba quieta, nadie la volvía a mirar: el "a veces no rebota".
    //
    // Ahora un aviso descartado de una pantalla PROTEGIDA deja agendada una revisión para cuando
    // vence el antirrebote. No sube el ritmo máximo (sigue siendo una cada 300 ms): agrega como
    // mucho una revisión por ráfaga, y solo en Ajustes, el marcador y las apps con el navegador
    // interno bloqueado. En el resto de las apps el costo es una comparación.
    // ──────────────────────────────────────────────
    private val trailingPkgs = LinkedHashSet<String>(4)
    private var trailingDueAt = 0L
    private val dialerLikeCache = HashMap<String, Boolean>(16)

    private val trailingCheckRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.trailingCheck") {
            val pkgs = trailingPkgs.toList()
            trailingPkgs.clear()
            trailingDueAt = 0L
            if (pkgs.isEmpty() || !cachedScreenInteractive) return@guard
            val f = flags()
            if (f.suspended || f.playUpdateActive) return@guard
            lastCheckedAt = SystemClock.elapsedRealtime()
            for (pkg in pkgs) runTrailingCheck(pkg, f)
        }
    }

    private fun runTrailingCheck(pkg: String, f: Flags) {
        val type = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        // Solo la ventana PROPIA de la app: entre el aviso y esta revisión el usuario pudo haberse
        // ido a otra (por ejemplo a un navegador permitido), y esa no se toca.
        if (wantsWebViewTrailing(pkg)) checkAndBlockWebViewInTree(pkg, type, onlyOwnWindow = true)
        if (isSettingsPackage(pkg)) {
            if (f.accSettingsBounce && handleAccessibilitySettingsBounce(pkg, null, type)) return
            if (f.settingsEvasion) handleSettingsAntiEvasion(pkg)
        }
        if (isDialerLikePackage(pkg)) {
            // El escaneo diferido del marcador vuelve a mirar qué app está al frente antes de leerla.
            val left = DIALER_SCAN_MIN_MS - (SystemClock.elapsedRealtime() - lastDialerScanAt)
            mainHandler.removeCallbacks(dialerTrailingScanRunnable)
            mainHandler.postDelayed(dialerTrailingScanRunnable, left.coerceIn(0L, DIALER_SCAN_MIN_MS))
        }
    }

    /** App con el navegador interno bloqueado (los proveedores de WebView tienen su propio camino). */
    private fun wantsWebViewTrailing(pkg: String): Boolean =
        !WEBVIEW_PROVIDER_PACKAGES.contains(pkg) &&
            !(captiveCustomTabActive && pkg == captivePortalPkg) &&
            WebViewBlockManager.isBlocked(this, pkg)

    private fun needsTrailingCheck(pkg: String, f: Flags): Boolean =
        ((f.accSettingsBounce || f.settingsEvasion) && isSettingsPackage(pkg)) ||
            isDialerLikePackage(pkg) ||
            wantsWebViewTrailing(pkg)

    /** Un aviso de [pkg] se atendió ahora mismo: su revisión de cierre ya no hace falta. */
    private fun clearTrailingCheck(pkg: String) {
        if (trailingPkgs.isEmpty() || !trailingPkgs.remove(pkg)) return
        if (trailingPkgs.isEmpty()) {
            mainHandler.removeCallbacks(trailingCheckRunnable)
            trailingDueAt = 0L
        }
    }

    private fun scheduleTrailingCheck(pkg: String, delayMs: Long) {
        val dueAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1L)
        val alreadyPending = trailingPkgs.isNotEmpty()
        if (trailingPkgs.size < 6) trailingPkgs.add(pkg)
        // Si ya hay una agendada que vence antes (o al mismo tiempo), esa atiende a todas.
        if (alreadyPending && trailingDueAt <= dueAt) return
        trailingDueAt = dueAt
        mainHandler.removeCallbacks(trailingCheckRunnable)
        mainHandler.postDelayed(trailingCheckRunnable, delayMs.coerceAtLeast(1L))
    }

    /** ¿Es un marcador / teléfono / contactos? Memorizado: la respuesta para un paquete no cambia. */
    private fun isDialerLikePackage(pkg: String): Boolean {
        dialerLikeCache[pkg]?.let { return it }
        val result = pkg.contains("dialer", ignoreCase = true) ||
            pkg.contains("phone", ignoreCase = true) ||
            pkg.contains("contact", ignoreCase = true)
        if (dialerLikeCache.size < 256) dialerLikeCache[pkg] = result
        return result
    }

    // ──────────────────────────────────────────────
    // Camino rápido de scroll (portales cautivos Wi-Fi)
    // ──────────────────────────────────────────────
    private fun handleScrollEvent(ev: AccessibilityEvent, packageName: String, f: Flags) {
        if (f.playUpdateActive) return
        // Chequeo O(1): si no hay nada tapado, este evento no nos interesa.
        if (overlayManager.regionCount() == 0) return

        // 1. Adelanto por delta del propio evento.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val dx = ev.scrollDeltaX
            val dy = ev.scrollDeltaY
            // -1 es el valor centinela de "el emisor no informó el delta".
            if (dx != -1 || dy != -1) {
                overlayManager.translateRegions(
                    if (dx == -1) 0 else dx,
                    if (dy == -1) 0 else dy
                )
            }
        }

        // 2. Corrección real, con debounce.
        val nowScroll = SystemClock.elapsedRealtime()
        if (nowScroll - lastImageScrollAt < IMAGE_SCROLL_DEBOUNCE_MS) return
        lastImageScrollAt = nowScroll
        handleCaptivePortalImageCover(packageName)
    }

    // ──────────────────────────────────────────────
    // Tapado de imágenes en portales cautivos Wi-Fi (B.50 / B.126 Opción B)
    // ──────────────────────────────────────────────
    private fun handleCaptivePortalImageCover(packageName: String) {
        if (captiveOpenedAt == 0L) {
            if (overlayManager.hasRegions("captive:")) {
                overlayManager.clearStaleRegions("captive:", emptySet())
            }
            return
        }
        val f = flags()
        if (!f.captivePortalCoverImages) {
            if (overlayManager.hasRegions("captive:")) {
                overlayManager.clearStaleRegions("captive:", emptySet())
            }
            return
        }

        // Ignorar ventanas del teclado (IME) y SystemUI para no parpadear ni borrar recuadros al tipear credenciales.
        if (packageName == "com.android.systemui" || AccessibilityBouncePolicy.isImePackageBySegment(packageName)) {
            return
        }

        val isProvider = WEBVIEW_PROVIDER_PACKAGES.contains(packageName)
        val trackedPortalPkg = captivePortalPkg
        val activePkg = when {
            CaptivePortalPolicy.isCaptivePortalWindow(packageName, null) ||
                (trackedPortalPkg != null && packageName == trackedPortalPkg) -> packageName
            isProvider && trackedPortalPkg != null -> trackedPortalPkg
            isProvider -> getOriginApp() ?: packageName
            else -> packageName
        }

        // Mientras la ventana de portal cautivo está visible (incluso en pantalla dividida) se tapan sus <img> no clicables;
        // los controles clicables/editables (Conectar, captcha, planes) quedan visibles.
        val esPortal = CaptivePortalPolicy.isCaptivePortalWindow(activePkg, null) ||
            (trackedPortalPkg != null && activePkg == trackedPortalPkg)

        if (esPortal) {
            runCaptivePortalImageCover(activePkg)
        } else if (trackedPortalPkg != null && hasActiveCaptivePortalWindow()) {
            runCaptivePortalImageCover(trackedPortalPkg)
        } else if (overlayManager.hasRegions("captive:")) {
            overlayManager.clearStaleRegions("captive:", emptySet())
        }
    }

    private val pathStack = IntArray(MAX_TREE_DEPTH + 2)
    private var nodeBudget = 0

    private fun runCaptivePortalImageCover(activePkg: String) {
        val targetPkgs = buildSet {
            add(activePkg)
            captivePortalPkg?.let { add(it) }
        }
        val match = findWindowRootForPackages(targetPkgs) ?: return
        val root = match.first
        try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg == LOCKSUITE_PKG ||
                rootPkg == "com.android.systemui" ||
                AccessibilityBouncePolicy.isImePackageBySegment(rootPkg)
            ) {
                // Ignorar si la ventana es nuestra, SystemUI o teclado, para no borrar overlays
                return
            }
            val foundKeys = mutableSetOf<String>()
            nodeBudget = MAX_NODES_PER_SCAN
            scanCaptivePortalNode(root, 0, foundKeys)
            overlayManager.clearStaleRegions("captive:", foundKeys)
        } finally {
            root.recycle()
        }
    }

    private fun buildCaptivePortalKey(depth: Int): String {
        val sb = StringBuilder(16)
        sb.append("captive:")
        for (i in 0 until depth) {
            sb.append(pathStack[i])
            sb.append('.')
        }
        return sb.toString()
    }

    private fun scanCaptivePortalNode(node: AccessibilityNodeInfo, depth: Int, foundKeys: MutableSet<String>) {
        if (depth > MAX_TREE_DEPTH) return
        if (nodeBudget-- <= 0) return

        val className = node.className?.toString()
        if (className == CaptivePortalPolicy.WEB_CONTAINER_CLASS) {
            // El WebView NO se tapa: se baja por sus hijos.
        } else if (className != null && className in CaptivePortalPolicy.WEB_IMAGE_CLASS_NAMES) {
            // Una imagen que además es un control es el botón de "Conectar", el
            // captcha o la tarjeta del plan. Taparla es impedir el login.
            if (!node.isClickable && !node.isEditable) {
                val rectPortal = Rect()
                node.getBoundsInScreen(rectPortal)
                if (!rectPortal.isEmpty && node.isVisibleToUser) {
                    val keyPortal = buildCaptivePortalKey(depth)
                    foundKeys.add(keyPortal)
                    overlayManager.blockRegion(keyPortal, rectPortal)
                }
                return
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = childOf(node, i) ?: continue
            try {
                pathStack[depth] = i
                scanCaptivePortalNode(child, depth + 1, foundKeys)
            } finally {
                child.recycle()
            }
        }
    }

    // ──────────────────────────────────────────────
    // Preguntas a otras apps (31/12/2026, B.173)
    //
    // `getChild`, `getRoot`, `rootInActiveWindow`, `getParent`, `refresh` y `performAction` esperan en
    // este hilo, hasta 5 s cada una, a que conteste la app mirada. Con una app colgada adelante LockSuite
    // se colgaba con ella. TODAS las preguntas pasan por acá; no llamarlas directo. Ver FrozenWindowGuard.
    // ──────────────────────────────────────────────
    private val frozenGuard = com.ejemplo.locksuite.util.FrozenWindowGuard()
    private var frozenLookDueAt = 0L

    private inline fun <T> ask(windowId: Int, noAnswer: T, question: () -> T): T {
        val askedAt = SystemClock.uptimeMillis()
        if (!frozenGuard.mayAsk(windowId, askedAt)) {
            scheduleFrozenLook()
            return noAnswer
        }
        val answer = question()
        noteAnswer(windowId, askedAt, SystemClock.uptimeMillis(), answer != noAnswer)
        return answer
    }

    private fun noteAnswer(windowId: Int, askedAt: Long, now: Long, answered: Boolean) {
        if (!frozenGuard.onAnswer(windowId, askedAt, now, answered)) return
        com.ejemplo.locksuite.diag.DiagLog.w("a11y", "Una app colgada no contestó en 5 s: se la deja de mirar un momento")
        scheduleFrozenLook()
    }

    private fun childOf(node: AccessibilityNodeInfo, i: Int): AccessibilityNodeInfo? =
        ask(node.windowId, null) { node.getChild(i) }

    private fun parentOf(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        ask(node.windowId, null) { node.parent }

    private fun rootOf(window: AccessibilityWindowInfo): AccessibilityNodeInfo? =
        ask(window.id, null) { window.root }

    /** `rootInActiveWindow`. Qué ventana es la activa se averigua solo si hay alguna colgada. */
    private fun frontRoot(): AccessibilityNodeInfo? {
        if (frozenGuard.anyResting() && !frozenGuard.mayAsk(activeWindowId(), SystemClock.uptimeMillis())) {
            scheduleFrozenLook()
            return null
        }
        val askedAt = SystemClock.uptimeMillis()
        val root = rootInActiveWindow
        val now = SystemClock.uptimeMillis()
        if (root != null) {
            if (frozenGuard.anyResting()) frozenGuard.onAnswer(root.windowId, askedAt, now, answered = true)
        } else if (now - askedAt >= 1_000L) {
            noteAnswer(activeWindowId(), askedAt, now, answered = false)
        }
        return root
    }

    private fun activeWindowId(): Int = try {
        windowList().firstOrNull { it.isActive }?.id ?: -1
    } catch (_: Exception) {
        -1
    }

    private fun act(node: AccessibilityNodeInfo, action: Int): Boolean =
        ask(node.windowId, false) { node.performAction(action) }

    private fun scheduleFrozenLook() {
        val at = frozenGuard.nextLookAt() ?: return
        if (frozenLookDueAt == at && at > SystemClock.uptimeMillis()) return
        frozenLookDueAt = at
        mainHandler.removeCallbacks(frozenLookRunnable)
        mainHandler.postAtTime(frozenLookRunnable, at)
    }

    /**
     * Lo que quedó sin mirar se mira de nuevo: las apps que estén en pantalla en este momento se tratan
     * como si acabaran de avisar un cambio de contenido (la que tiene el foco, al final).
     */
    private val frozenLookRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.frozenLook") {
            frozenLookDueAt = 0L
            frozenGuard.startLook()
            if (!cachedScreenInteractive) return@guard
            val pkgs = LinkedHashSet<String>(4)
            for (w in windowList().sortedBy { it.isFocused }) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val root = rootOf(w) ?: continue
                root.packageName?.toString()?.let { pkgs.add(it) }
                root.recycle()
            }
            for (pkg in pkgs) {
                if (pkg == LOCKSUITE_PKG) continue
                lastCheckedAt = 0L
                val ev = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                ev.packageName = pkg
                handleAccessibilityEvent(ev)
            }
        }
    }

    // ──────────────────────────────────────────────
    // La lista de ventanas (31/12/2026, B.173)
    //
    // Al enlazarse el servicio Android todavía no la tiene: la arma cuando alguna ventana agarra el foco, y
    // hasta entonces cada `getWindows()` espera 5 s y vuelve vacío (de Android 7 a 16). Si LockSuite se
    // reinició con una pantalla suya adelante, esa ventana la tiene que dibujar este mismo hilo: se esperaba
    // a sí mismo 5 s por pregunta, hasta que Android lo cerraba por colgado y volvía a empezar.
    // Por eso la primera vez la espera otro hilo, y acá SIEMPRE se pide por [windowList], nunca con `windows`.
    // ──────────────────────────────────────────────
    @Volatile private var windowListReady = false

    /** Las ventanas que hay en pantalla. Vacía mientras Android no tenga la lista. */
    private fun windowList(): List<AccessibilityWindowInfo> = if (windowListReady) windows else emptyList()

    /** Cuando Android tiene la lista, se mira lo que ya estaba en pantalla antes de que LockSuite volviera. */
    private fun awaitWindowList() {
        windowListReady = false
        Thread({
            while (instance === this && !windowListReady) {
                val askedAt = SystemClock.uptimeMillis()
                val list = try { windows } catch (_: Exception) { emptyList() }
                if (list.isNotEmpty()) {
                    windowListReady = true
                    mainHandler.post(frozenLookRunnable)
                } else if (SystemClock.uptimeMillis() - askedAt < 1_000L) {
                    Thread.sleep(5_000L)   // contestó «vacía» sin esperar: no insistir en el acto
                }
            }
        }, "LockSuiteVentanas").start()
    }

    // ──────────────────────────────────────────────
    // Búsqueda multi-ventana (split-screen / PiP / ventanas libres)
    // ──────────────────────────────────────────────
    private fun hasNoInteractiveWindows(): Boolean = try {
        windowList().isEmpty()
    } catch (_: Exception) {
        true
    }

    /**
     * Busca entre las ventanas `TYPE_APPLICATION` una perteneciente a [pkgs] y devuelve
     * `(root, isFocused)`. Recicla todos los `AccessibilityNodeInfo` obtenidos que no
     * se devuelven; quien llama DEBE reciclar `root` en un `try/finally`.
     */
    private fun findWindowRootForPackages(
        pkgs: Set<String>,
        allowActiveFallback: Boolean = true,
        requireMultiAppWindow: Boolean = false
    ): Pair<AccessibilityNodeInfo, Boolean>? {
        if (pkgs.isEmpty()) return null
        try {
            val winList = windowList()
            if (requireMultiAppWindow) {
                var appWindows = 0
                for (w in winList) {
                    if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        appWindows++
                        if (appWindows >= 2) break
                    }
                }
                if (appWindows < 2) return null
            }
            var unfocusedMatch: AccessibilityNodeInfo? = null
            for (w in winList) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val wRoot = rootOf(w) ?: continue
                val wPkg = wRoot.packageName?.toString()
                if (wPkg != null && wPkg in pkgs) {
                    if (w.isFocused) {
                        unfocusedMatch?.recycle()
                        return wRoot to true
                    }
                    if (unfocusedMatch == null) {
                        unfocusedMatch = wRoot
                    } else {
                        wRoot.recycle()
                    }
                } else {
                    wRoot.recycle()
                }
            }
            if (unfocusedMatch != null) {
                return unfocusedMatch to false
            }
        } catch (e: Exception) {
            if (VERBOSE) Log.w(TAG, "Error consultando windows: ${e.message}")
        }
        if (!allowActiveFallback) return null
        val fallback = try { frontRoot() } catch (_: Exception) { null } ?: return null
        val fPkg = fallback.packageName?.toString()
        return if (fPkg != null && fPkg in pkgs) {
            fallback to true
        } else {
            fallback.recycle()
            null
        }
    }

    private fun isPackageWindowFocused(pkg: String): Boolean {
        val match = findWindowRootForPackages(setOf(pkg)) ?: return true
        match.first.recycle()
        return match.second
    }

    // ──────────────────────────────────────────────
    // Rastreo de paquetes
    // ──────────────────────────────────────────────
    private fun isSystemOrInputPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        // Memorizado: la respuesta para un paquete dado nunca cambia, y calcularla
        // implicaba un lowercase() (que asigna un String nuevo) más múltiples contains().
        sysInputCache[pkg]?.let { return it }
        val lower = pkg.lowercase()
        val result = pkg == LOCKSUITE_PKG ||
               pkg == "com.android.systemui" ||
               lower.contains("captiveportal") ||
               AccessibilityBouncePolicy.isImePackageBySegment(pkg)
        if (sysInputCache.size < 256) sysInputCache[pkg] = result
        return result
    }

    private var originClearedByLauncher = false

    private fun trackPackage(packageName: String) {
        // Orden a propósito: primero los dos chequeos que son lookups en HashSet en
        // memoria, y recién después el que puede tocar el cache de navegadores.
        if (WEBVIEW_PROVIDER_PACKAGES.contains(packageName)) return
        if (isSystemOrInputPackage(packageName)) return
        if (isBrowserPackage(packageName)) return

        // Es una app real: restaura la atribución fresca incluso si ya estaba arriba del stack
        // (por ejemplo, si el usuario volvió del launcher a la misma app).
        originClearedByLauncher = false
        if (appPackageStack.firstOrNull() == packageName) return

        appPackageStack.addFirst(packageName)
        if (appPackageStack.size > 5) appPackageStack.removeLast()
    }

    private fun getOriginApp(): String? = appPackageStack.firstOrNull()

    private fun getFreshOriginApp(): String? =
        if (originClearedByLauncher) null else appPackageStack.firstOrNull()

    private fun isLockSuiteWindowFocused(): Boolean {
        val match = findWindowRootForPackages(setOf(LOCKSUITE_PKG)) ?: return false
        val focused = match.second
        match.first.recycle()
        return focused
    }

    // ──────────────────────────────────────────────
    // Lógica principal de bloqueo de WebView
    // ──────────────────────────────────────────────
    private fun handleWebViewBlocking(
        packageName: String,
        eventType: Int,
        activityClass: String? = null,
        event: AccessibilityEvent? = null
    ) {
        if (WEBVIEW_PROVIDER_PACKAGES.contains(packageName)) {
            if (lockSuiteInForeground && isLockSuiteWindowFocused()) {
                if (VERBOSE) Log.d(TAG, "WebView provider dentro de LockSuite en foco: permitido ($packageName)")
                return
            }
            // H-6: Custom Tab de portal cautivo Wi-Fi bajo vigilancia de CaptivePortalPolicy.
            if (captiveCustomTabActive && packageName == captivePortalPkg) {
                return
            }
            val originApp = getFreshOriginApp()
            if (VERBOSE) Log.d(TAG, "WebView provider detectado. originApp=$originApp")
            if (originApp != null && WebViewBlockManager.isBlocked(this, originApp)) {
                Log.w(TAG, "🚫 Bloqueando WebView de $originApp (provider=$packageName)")
                triggerBlock(originApp, triggerPkg = packageName, isFocused = isPackageWindowFocused(packageName))
                return
            }
            // H-7 #2: com.android.chrome está tanto en WEBVIEW_PROVIDER_PACKAGES como en navegadores;
            // respetar el bloqueo directo sobre el navegador si el admin lo marcó.
            if (isBrowserPackage(packageName) && WebViewBlockManager.isBlocked(this, packageName)) {
                checkAndBlockWebViewInTree(packageName, eventType)
                return
            }
            // H-7 #3/#4 (fail-closed): si no hay origen fresco (tras Launcher/notificación o reinicio
            // de Accesibilidad), evaluar atribuyendo al propio paquete de ventana (hereda política global).
            val effectiveSubject = if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                activeAllowedCustomTabPkg == packageName &&
                activeAllowedCustomTabSubject != null
            ) {
                activeAllowedCustomTabSubject!!
            } else {
                originApp?.takeIf { it != packageName } ?: packageName
            }
            if (!WebViewBlockManager.isBlocked(this, effectiveSubject)) {
                maybeDetectEmbeddedBrowser(
                    subjectPkg = effectiveSubject,
                    windowPkg = packageName,
                    eventType = eventType,
                    activityClass = activityClass,
                    fromWebViewOrBrowserWindow = true,
                    event = event
                )
            }
            return
        }

        if (isBrowserPackage(packageName)) {
            // H-6: Custom Tab de portal cautivo Wi-Fi bajo vigilancia de CaptivePortalPolicy.
            if (captiveCustomTabActive && packageName == captivePortalPkg) {
                return
            }
            val originApp = getFreshOriginApp()
            if (VERBOSE) Log.d(TAG, "Browser detectado. originApp=$originApp")
            if (originApp != null && originApp != packageName && WebViewBlockManager.isBlocked(this, originApp)) {
                Log.w(TAG, "🚫 Bloqueando Custom Tab/Browser de $originApp (browser=$packageName)")
                triggerBlock(originApp, triggerPkg = packageName, isFocused = isPackageWindowFocused(packageName))
                return
            }
            if (WebViewBlockManager.isBlocked(this, packageName)) {
                checkAndBlockWebViewInTree(packageName, eventType)
                return
            }
            val effectiveSubject = if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                activeAllowedCustomTabPkg == packageName &&
                activeAllowedCustomTabSubject != null
            ) {
                activeAllowedCustomTabSubject!!
            } else {
                originApp?.takeIf { it != packageName } ?: packageName
            }
            if (!WebViewBlockManager.isBlocked(this, effectiveSubject)) {
                maybeDetectEmbeddedBrowser(
                    subjectPkg = effectiveSubject,
                    windowPkg = packageName,
                    eventType = eventType,
                    activityClass = activityClass,
                    fromWebViewOrBrowserWindow = true,
                    event = event
                )
            }
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            activeAllowedCustomTabPkg != null &&
            packageName != activeAllowedCustomTabPkg &&
            !isSystemOrInputPackage(packageName)
        ) {
            clearActiveCustomTabWatch()
        }

        if (!WebViewBlockManager.isBlocked(this, packageName)) {
            // ── B.60 → B.154 — DETECTOR ESTRUCTURAL DE NAVEGADORES EMBEBIDOS / CUSTOM TABS ──
            maybeDetectEmbeddedBrowser(
                subjectPkg = packageName,
                windowPkg = packageName,
                eventType = eventType,
                activityClass = activityClass,
                fromWebViewOrBrowserWindow = false,
                event = event
            )
            return
        }
        checkAndBlockWebViewInTree(packageName, eventType)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DETECTOR ESTRUCTURAL DE NAVEGADORES EMBEBIDOS (10/9/2026, B.60 → B.154)
    // Ver mdm/EmbeddedBrowserDetector.kt: toda la decisión vive allá, en una
    // función pura con banco de pruebas. Acá está solo el retrato y el freno.
    // ─────────────────────────────────────────────────────────────────────────

    private var lastIabScanKey: String? = null
    private var lastIabScanAt = 0L
    private val iabRetryRunnables = mutableListOf<Runnable>()
    private var activeAllowedCustomTabPkg: String? = null
    private var activeAllowedCustomTabSubject: String? = null
    private var activeAllowedCustomTabActivity: String? = null
    private var lastCustomTabContentCheckAt = 0L
    private var lastFragmentContentCheckPkg: String? = null
    private var lastFragmentContentCheckAt = 0L

    private fun cancelIabRetries() {
        iabRetryRunnables.forEach { mainHandler.removeCallbacks(it) }
        iabRetryRunnables.clear()
    }

    private fun clearActiveCustomTabWatch() {
        activeAllowedCustomTabPkg = null
        activeAllowedCustomTabSubject = null
        activeAllowedCustomTabActivity = null
        lastCustomTabContentCheckAt = 0L
    }

    private fun maybeDetectEmbeddedBrowser(
        subjectPkg: String,
        windowPkg: String,
        eventType: Int,
        activityClass: String?,
        fromWebViewOrBrowserWindow: Boolean,
        event: AccessibilityEvent? = null
    ) {
        val f = flags()
        val appMode = WebViewBlockManager.getAppMode(this, subjectPkg)
        val plan = EmbeddedBrowserDetector.resolveEffectivePlan(
            f.iabFinder, f.iabSimulation, f.iabMode, appMode
        )
        if (plan.modo == EmbeddedBrowserDetector.Modo.OFF) {
            if (activeAllowedCustomTabPkg == windowPkg) {
                clearActiveCustomTabWatch()
            }
            return
        }

        val now = SystemClock.elapsedRealtime()

        // H-2: vigilancia acotada en CONTENT_CHANGED:
        //  1) Custom Tab permitido activo (OAuth / pagos): re-escaneo barato cada 700 ms para cortar
        //     trampolines ("Ayuda", "Privacidad", navegación externa) sin costo fuera de Custom Tabs.
        //  2) Apps single-Activity / Fragments / BottomSheets: re-escaneo acotado cada 3 s en
        //     cambios de subárbol/pane.
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (activeAllowedCustomTabPkg == windowPkg) {
                if (now - lastCustomTabContentCheckAt < IAB_CUSTOM_TAB_CONTENT_THROTTLE_MS) return
                lastCustomTabContentCheckAt = now
                runIabDetection(
                    subjectPkg = activeAllowedCustomTabSubject ?: subjectPkg,
                    windowPkg = windowPkg,
                    activityClass = activeAllowedCustomTabActivity ?: activityClass,
                    plan = plan,
                    f = f,
                    fromWebViewOrBrowserWindow = true,
                    isFinalRetry = true
                )
                return
            }
            if (!fromWebViewOrBrowserWindow &&
                !WEBVIEW_PROVIDER_PACKAGES.contains(windowPkg) &&
                !isSystemOrInputPackage(windowPkg)
            ) {
                val types = event?.contentChangeTypes ?: 0
                val relevantChange = types == 0 ||
                    (types and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE) != 0 ||
                    (types and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) != 0 ||
                    (types and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE) != 0
                if (!relevantChange) return
                if (lastFragmentContentCheckPkg == windowPkg &&
                    now - lastFragmentContentCheckAt < IAB_FRAGMENT_CONTENT_THROTTLE_MS
                ) {
                    return
                }
                lastFragmentContentCheckPkg = windowPkg
                lastFragmentContentCheckAt = now
                runIabDetection(
                    subjectPkg = subjectPkg,
                    windowPkg = windowPkg,
                    activityClass = activityClass,
                    plan = plan,
                    f = f,
                    fromWebViewOrBrowserWindow = false,
                    isFinalRetry = true
                )
            }
            return
        }

        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val actKey = activityClass?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "*"
        val scanKey = "$subjectPkg|$windowPkg|$actKey"
        if (lastIabScanKey == scanKey && now - lastIabScanAt < IAB_REARM_MS) return
        lastIabScanKey = scanKey
        lastIabScanAt = now

        cancelIabRetries()
        val done = runIabDetection(
            subjectPkg = subjectPkg,
            windowPkg = windowPkg,
            activityClass = activityClass,
            plan = plan,
            f = f,
            fromWebViewOrBrowserWindow = fromWebViewOrBrowserWindow,
            isFinalRetry = false
        )
        if (!done) {
            val delays = if (fromWebViewOrBrowserWindow) {
                longArrayOf(450L, 1_100L, 2_000L)
            } else {
                longArrayOf(550L, 1_400L)
            }
            delays.forEachIndexed { idx, delayMs ->
                val isLast = idx == delays.lastIndex
                lateinit var r: Runnable
                r = Runnable {
                    try {
                        com.ejemplo.locksuite.util.Safe.guard("a11y.iabRetryScan") {
                            val fNow = flags()
                            if (fNow.suspended || webViewBlockInProgress) return@guard
                            if (WebViewBlockManager.isBlocked(this, subjectPkg)) return@guard
                            val appModeNow = WebViewBlockManager.getAppMode(this, subjectPkg)
                            val planNow = EmbeddedBrowserDetector.resolveEffectivePlan(
                                fNow.iabFinder, fNow.iabSimulation, fNow.iabMode, appModeNow
                            )
                            if (planNow.modo == EmbeddedBrowserDetector.Modo.OFF) return@guard
                            val finished = runIabDetection(
                                subjectPkg = subjectPkg,
                                windowPkg = windowPkg,
                                activityClass = activityClass,
                                plan = planNow,
                                f = fNow,
                                fromWebViewOrBrowserWindow = fromWebViewOrBrowserWindow,
                                isFinalRetry = isLast
                            )
                            if (finished) {
                                cancelIabRetries()
                            }
                        }
                    } finally {
                        iabRetryRunnables.remove(r)
                    }
                }
                iabRetryRunnables.add(r)
                mainHandler.postDelayed(r, delayMs)
            }
        }
    }

    /** Devuelve true si ya bloqueó, aplicó anti-bucle, armó vigilancia activa o está exento (detiene retries). */
    private fun runIabDetection(
        subjectPkg: String,
        windowPkg: String,
        activityClass: String?,
        plan: EmbeddedBrowserDetector.EffectivePlan,
        f: Flags,
        fromWebViewOrBrowserWindow: Boolean,
        isFinalRetry: Boolean
    ): Boolean {
        val match = findWindowRootForPackages(setOf(windowPkg)) ?: return false
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            buildIabRetrato(root, subjectPkg, windowPkg, activityClass, fromWebViewOrBrowserWindow)
        } catch (e: Exception) {
            Log.w(TAG, "IAB: no se pudo armar el retrato de $subjectPkg: ${e.message}")
            null
        } finally {
            root.recycle()
        } ?: return false

        if (fromWebViewOrBrowserWindow && !retrato.esCustomTab) {
            val actLower = retrato.activityClass.lowercase()
            val seemsStandaloneBrowser = actLower.contains("chrometabbed") ||
                actLower.contains("sbrowsermain") ||
                actLower.contains("fenix.homeactivity") ||
                retrato.idsDeVista.any {
                    it.contains("tab_switcher") || it.contains("tabs_button") || it.contains("new_tab_button")
                }
            return seemsStandaloneBrowser || isFinalRetry
        }

        if (EmbeddedBrowserDetector.isExempt(retrato)) return true

        // H-2 #4: si un Custom Tab aún muestra barra vacía, "about:blank" o "Cargando...",
        // esperar al último escalón de la escalera (hasta 2 s) para no bloquear OAuth lento.
        if (!isFinalRetry && retrato.esCustomTab &&
            EmbeddedBrowserDetector.primeraUrlSaneada(retrato).isEmpty()
        ) {
            return false
        }

        val dnsResolver: (String) -> com.ejemplo.locksuite.dns.RuleType? = { f.dnsRuleTrie.resolve(it) }
        val veredicto = EmbeddedBrowserDetector.evaluar(
            r = retrato,
            modo = plan.modo,
            reglasPermitidas = f.dnsAllowedDomains,
            reglasBloqueadas = f.dnsBlockedDomains,
            resolveDnsRule = dnsResolver,
            googleAccountStrict = f.googleAccountStrict
        )
        if (!veredicto.esBloqueable()) {
            if (fromWebViewOrBrowserWindow &&
                retrato.esCustomTab &&
                veredicto == EmbeddedBrowserDetector.Veredicto.WEBVIEW_DE_CONTENIDO
            ) {
                activeAllowedCustomTabPkg = windowPkg
                activeAllowedCustomTabSubject = subjectPkg
                activeAllowedCustomTabActivity = retrato.activityClass.ifBlank { activityClass }
                lastCustomTabContentCheckAt = SystemClock.elapsedRealtime()
                return true
            }
            return false
        }

        if (activeAllowedCustomTabPkg == windowPkg) {
            clearActiveCustomTabWatch()
        }

        val motivo = EmbeddedBrowserDetector.motivo(
            r = retrato,
            modo = plan.modo,
            reglasPermitidas = f.dnsAllowedDomains,
            reglasBloqueadas = f.dnsBlockedDomains,
            resolveDnsRule = dnsResolver,
            googleAccountStrict = f.googleAccountStrict
        )
        val detectedUrl = EmbeddedBrowserDetector.primeraUrlSaneada(retrato)
        val modeStr = EmbeddedBrowserDetector.modeLabel(plan.modo)

        if (plan.simulation) {
            EmbeddedBrowserDetector.anotar(
                packageName = subjectPkg,
                motivo = motivo,
                bloqueado = false,
                activityClass = retrato.activityClass,
                detectedUrl = detectedUrl,
                effectiveMode = modeStr
            )
            Log.i(TAG, "IAB (simulación [$modeStr]): $subjectPkg sería bloqueado — $motivo")
            return true
        }

        // H-1: anti-bucle EXCLUSIVO para WEBVIEW_BLOQUEADO_ESTRICTO sin Custom Tab ni URL visible.
        // Para NAVEGADOR_EMBEBIDO persistente, escalar a GLOBAL_ACTION_HOME en lugar de aflojar.
        val nowMs = SystemClock.elapsedRealtime()
        val allowAntiLoop = EmbeddedBrowserDetector.isAntiLoopAllowed(veredicto, retrato)
        var forceImmediateHome = false
        if (allowAntiLoop) {
            val antiLoop = EmbeddedBrowserDetector.checkAndRecordAntiLoop(
                packageName = subjectPkg,
                activityClass = retrato.activityClass,
                nowMs = nowMs
            )
            if (!antiLoop.shouldBlock) {
                if (antiLoop.cooldownJustStarted) {
                    EmbeddedBrowserDetector.anotar(
                        packageName = subjectPkg,
                        motivo = "anti-bucle activado ($motivo)",
                        bloqueado = false,
                        activityClass = retrato.activityClass,
                        detectedUrl = detectedUrl,
                        effectiveMode = modeStr,
                        antiLoopTriggered = true
                    )
                    Log.w(TAG, "🛡️ IAB anti-bucle para $subjectPkg (${retrato.activityClass}): pausa temporal tras rebotes repetidos — $motivo")
                }
                return true
            }
        } else if (veredicto == EmbeddedBrowserDetector.Veredicto.NAVEGADOR_EMBEBIDO) {
            forceImmediateHome = EmbeddedBrowserDetector.shouldEscalateBrowserBlockToHome(subjectPkg, nowMs)
        }

        EmbeddedBrowserDetector.anotar(
            packageName = subjectPkg,
            motivo = motivo,
            bloqueado = true,
            activityClass = retrato.activityClass,
            detectedUrl = detectedUrl,
            effectiveMode = modeStr
        )
        Log.w(TAG, "🚫 IAB [$modeStr]: $subjectPkg — $motivo")
        triggerBlock(
            packageName = subjectPkg,
            motivo = "navegador embebido ($modeStr): $motivo",
            triggerPkg = if (windowPkg != subjectPkg) windowPkg else null,
            isFocused = isFocused,
            activityClass = retrato.activityClass,
            allowHomeStuckAntiLoop = allowAntiLoop,
            forceImmediateHome = forceImmediateHome
        )
        return true
    }

    /**
     * Recorre el árbol UNA vez y arma el retrato. Con los mismos topes que el resto
     * de los recorridos del archivo (`MAX_TREE_DEPTH`, `MAX_NODES_PER_SCAN`).
     */
    private fun buildIabRetrato(
        root: AccessibilityNodeInfo,
        subjectPkg: String,
        windowPkg: String,
        trackedActivityClass: String? = null,
        fromWebViewOrBrowserWindow: Boolean = false
    ): EmbeddedBrowserDetector.Retrato {
        nodeBudget = MAX_NODES_PER_SCAN
        val ids = ArrayList<String>(MAX_IAB_STRINGS)
        val editables = ArrayList<String>(MAX_IAB_STRINGS)
        val descripciones = ArrayList<String>(MAX_IAB_STRINGS)
        val urlsBarra = ArrayList<String>(MAX_IAB_STRINGS)
        val urlsTop = ArrayList<String>(MAX_IAB_STRINGS)
        val barraEditableEnfocada = booleanArrayOf(false)
        val titulosBarra = ArrayList<String>(12)
        val webViewTextosCortos = ArrayList<String>(MAX_WEBVIEW_FRAMELESS_TEXTS)
        val framelessBudget = intArrayOf(MAX_WEBVIEW_FRAMELESS_NODES)
        val pantalla = Rect()
        root.getBoundsInScreen(pantalla)
        val areaPantalla = (pantalla.width().toLong() * pantalla.height().toLong()).coerceAtLeast(1L)
        val topLimitY = pantalla.top + (pantalla.height().coerceAtLeast(1) / 4)
        val mayorWebView = longArrayOf(0L)

        val hayWebView = walkIab(
            node = root,
            depth = 0,
            ids = ids,
            editables = editables,
            descripciones = descripciones,
            urlsBarra = urlsBarra,
            urlsTop = urlsTop,
            barraEditableEnfocada = barraEditableEnfocada,
            titulosBarra = titulosBarra,
            webViewTextosCortos = webViewTextosCortos,
            framelessBudget = framelessBudget,
            areaPantalla = areaPantalla,
            pantallaTop = pantalla.top,
            topLimitY = topLimitY,
            mayorWebView = mayorWebView
        )

        val resolvedActivityClass = trackedActivityClass?.takeIf { it.isNotBlank() }
            ?: currentActivityClass(root)
        val esCustomTab = fromWebViewOrBrowserWindow &&
            EmbeddedBrowserDetector.isCustomTabOrEmbeddedBrowserWindow(
                windowPkg = windowPkg,
                activityClass = resolvedActivityClass,
                idsDeVista = ids,
                descripciones = descripciones
            )
        val rootCls = root.className?.toString()
        val esPortalCautivo = (captiveCustomTabActive && windowPkg == captivePortalPkg) ||
            (captiveOpenedAt != 0L && windowPkg == captivePortalPkg) ||
            CaptivePortalPolicy.isCaptivePortalWindow(subjectPkg, resolvedActivityClass) ||
            CaptivePortalPolicy.isCaptivePortalWindow(subjectPkg, rootCls) ||
            CaptivePortalPolicy.isCaptivePortalWindow(windowPkg, resolvedActivityClass)
        return EmbeddedBrowserDetector.Retrato(
            packageName = subjectPkg,
            activityClass = resolvedActivityClass,
            esPortalCautivo = esPortalCautivo,
            tieneWebView = hayWebView,
            fraccionWebView = (mayorWebView[0].toDouble() / areaPantalla.toDouble()).toFloat(),
            idsDeVista = ids,
            textosEditables = editables,
            descripciones = descripciones,
            esCustomTab = esCustomTab,
            urlsBarraDireccion = urlsBarra,
            urlsVisiblesTop = urlsTop,
            barraEditableEnfocada = barraEditableEnfocada[0],
            titulosBarra = titulosBarra,
            webViewTextosCortos = webViewTextosCortos
        )
    }

    private fun walkIab(
        node: AccessibilityNodeInfo,
        depth: Int,
        ids: ArrayList<String>,
        editables: ArrayList<String>,
        descripciones: ArrayList<String>,
        urlsBarra: ArrayList<String>,
        urlsTop: ArrayList<String>,
        barraEditableEnfocada: BooleanArray,
        titulosBarra: ArrayList<String>,
        webViewTextosCortos: ArrayList<String>,
        framelessBudget: IntArray,
        areaPantalla: Long,
        pantallaTop: Int,
        topLimitY: Int,
        mayorWebView: LongArray
    ): Boolean {
        if (depth > MAX_TREE_DEPTH) return false
        if (nodeBudget-- <= 0) return false

        val clase = node.className?.toString() ?: ""
        if (EmbeddedBrowserDetector.isWebViewClassName(clase)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val area = r.width().toLong() * r.height().toLong()
            if (area > mayorWebView[0]) mayorWebView[0] = area
            // H-4 / H-5: NO descender al DOM del WebView para ids/editables/descripciones/urlsTop
            // (evita spoofing de URL y truncado de barras nativas). Solo recolectar textos cortos
            // aislados si el WebView ocupa ≥35 % para detectar escapes frameless hacia web abierta.
            if (area >= (areaPantalla * 35L) / 100L &&
                webViewTextosCortos.size < MAX_WEBVIEW_FRAMELESS_TEXTS &&
                framelessBudget[0] > 0
            ) {
                collectWebViewFramelessTexts(node, 0, webViewTextosCortos, framelessBudget)
            }
            return true
        }

        val viewIdLower = node.viewIdResourceName?.lowercase()
        val isAddrBar = viewIdLower != null && EmbeddedBrowserDetector.isAddressBarViewId(viewIdLower)
        val isTitleBar = viewIdLower != null && (
            viewIdLower.endsWith(":id/title_bar") ||
                viewIdLower.endsWith(":id/title") ||
                viewIdLower.contains("customtab_title") ||
                viewIdLower.contains("toolbar_title")
            )
        if (viewIdLower != null) {
            if (isAddrBar || ids.size < MAX_IAB_STRINGS) {
                ids.add(viewIdLower)
            }
            if (isAddrBar && urlsBarra.size < MAX_IAB_STRINGS) {
                node.text?.toString()?.let { if (it.isNotBlank()) urlsBarra.add(it) }
            }
            if (isTitleBar && titulosBarra.size < 12) {
                node.text?.toString()?.trim()?.take(160)?.let {
                    if (it.isNotBlank()) titulosBarra.add(it)
                }
            }
        }
        val esContenedorNoInteractivo = (clase.endsWith("Layout") || clase.endsWith("ViewGroup")) &&
            !node.isClickable && !node.isFocusable
        if (!esContenedorNoInteractivo && descripciones.size < MAX_IAB_STRINGS) {
            node.contentDescription?.toString()?.let { if (it.isNotBlank()) descripciones.add(it.lowercase()) }
        }
        if (node.isEditable) {
            if (isAddrBar) {
                // H-3 #3: en navegadores cuya barra URL es EditText (Samsung/Opera/Edge), ya se leyó
                // en urlsBarra; solo marcar foco si el usuario la enfocó para escribir.
                if (node.isFocused) {
                    barraEditableEnfocada[0] = true
                }
            } else if (editables.size < MAX_IAB_STRINGS) {
                node.text?.toString()?.let { if (it.isNotBlank()) editables.add(it) }
            }
        } else if (urlsTop.size < MAX_IAB_STRINGS) {
            val txt = node.text?.toString()
            if (!txt.isNullOrBlank() && txt.length in 4..300 && EmbeddedBrowserDetector.pareceUrl(txt)) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top >= pantallaTop && r.bottom <= topLimitY) {
                    urlsTop.add(txt)
                }
            }
        }

        var hayWebView = false
        for (i in 0 until node.childCount) {
            val hijo = childOf(node, i) ?: continue
            try {
                if (walkIab(
                        node = hijo,
                        depth = depth + 1,
                        ids = ids,
                        editables = editables,
                        descripciones = descripciones,
                        urlsBarra = urlsBarra,
                        urlsTop = urlsTop,
                        barraEditableEnfocada = barraEditableEnfocada,
                        titulosBarra = titulosBarra,
                        webViewTextosCortos = webViewTextosCortos,
                        framelessBudget = framelessBudget,
                        areaPantalla = areaPantalla,
                        pantallaTop = pantallaTop,
                        topLimitY = topLimitY,
                        mayorWebView = mayorWebView
                    )
                ) {
                    hayWebView = true
                }
            } finally {
                hijo.recycle()
            }
        }
        return hayWebView
    }

    private fun collectWebViewFramelessTexts(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: ArrayList<String>,
        remainingNodes: IntArray
    ) {
        if (depth > MAX_WEBVIEW_FRAMELESS_DEPTH || remainingNodes[0] <= 0 || out.size >= MAX_WEBVIEW_FRAMELESS_TEXTS) {
            return
        }
        remainingNodes[0]--
        if (node.isVisibleToUser) {
            node.text?.toString()?.trim()?.let { txt ->
                if (txt.length in 2..MAX_WEBVIEW_FRAMELESS_TEXT_LEN && !out.contains(txt)) {
                    out.add(txt)
                }
            }
            if (out.size < MAX_WEBVIEW_FRAMELESS_TEXTS) {
                node.contentDescription?.toString()?.trim()?.let { desc ->
                    if (desc.length in 2..MAX_WEBVIEW_FRAMELESS_TEXT_LEN && !out.contains(desc)) {
                        out.add(desc)
                    }
                }
            }
        }
        if (out.size >= MAX_WEBVIEW_FRAMELESS_TEXTS || remainingNodes[0] <= 0) return
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_WEBVIEW_FRAMELESS_TEXTS || remainingNodes[0] <= 0) break
            val child = childOf(node, i) ?: continue
            try {
                collectWebViewFramelessTexts(child, depth + 1, out, remainingNodes)
            } finally {
                child.recycle()
            }
        }
    }

    /** Clase de la actividad en pantalla, si se puede saber. Cadena vacía si no. */
    private fun currentActivityClass(root: AccessibilityNodeInfo): String =
        try {
            // `root.className` de la ventana suele ser la clase de la actividad o del
            // layout raíz. No siempre está, y por eso el detector nunca depende SOLO
            // de esto: las exclusiones tienen además su propia señal (el flag de
            // portal cautivo, y el nombre de paquete).
            root.className?.toString() ?: ""
        } catch (e: Exception) {
            ""
        }

    private val webViewRetryRunnables = mutableListOf<Runnable>()
    private var lastRetryArmPkg: String? = null
    private var lastWvScanPkg: String? = null
    private var lastWvScanAt = 0L

    /**
     * @param onlyOwnWindow la llama la revisión de cierre de una ráfaga (ver `trailingCheckRunnable`):
     * mira únicamente la ventana de [packageName] y no arma la escalera de reintentos.
     */
    private fun checkAndBlockWebViewInTree(
        packageName: String,
        eventType: Int,
        onlyOwnWindow: Boolean = false
    ) {
        val now = SystemClock.elapsedRealtime()
        val windowChanged = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val pkgChanged = lastWvScanPkg != packageName
        if (!windowChanged && !pkgChanged && now - lastWvScanAt < WEBVIEW_CONTENT_SCAN_MIN_MS) {
            if (wantsWebViewTrailing(packageName)) {
                scheduleTrailingCheck(packageName, WEBVIEW_CONTENT_SCAN_MIN_MS - (now - lastWvScanAt))
            }
            return
        }
        lastWvScanPkg = packageName
        lastWvScanAt = now

        val targetPkgs = if (onlyOwnWindow) setOf(packageName) else setOf(packageName) + WEBVIEW_PROVIDER_PACKAGES
        // Verificación inmediata sobre la ventana actual o en pantalla dividida.
        val match = findWindowRootForPackages(targetPkgs)
        if (match != null) {
            val root = match.first
            val isFocused = match.second
            val found = try {
                isWindowFromPackage(root, packageName) && containsWebView(root)
            } finally {
                root.recycle()
            }
            if (VERBOSE) Log.d(TAG, "Verificación inmediata pkg=$packageName webViewFound=$found")
            if (found) {
                triggerBlock(packageName, isFocused = isFocused)
                return
            }
        }

        if (onlyOwnWindow) return

        // La escalera de reintentos existe para atrapar WebViews que cargan tarde.
        // Solo se arma en cambio de ventana o cambio de paquete, no en ráfagas de CONTENT_CHANGED.
        val retryPkgChanged = lastRetryArmPkg != packageName
        if (!windowChanged && !retryPkgChanged) return

        lastRetryArmPkg = packageName

        // Cancelar reintentos previos acumulados para no sobrecargar la CPU con escaneos redundantes
        //
        // 30/12/2026 (B.173): acá había además un `mainHandler.removeCallbacksAndMessages(null)`
        // (entró en B.158). Ese Handler es el de TODO el servicio: borraba también los avisos
        // pendientes que vuelven a `false` a `webViewBlockInProgress`, `waBlockInProgress`,
        // `mpBlockInProgress`, `accBounceInProgress`… y los relojes del portal cautivo, de la
        // actualización y de la guardia de ficha. Si caía justo en los ~700 ms de un rebote en
        // curso, esa protección quedaba muda hasta reiniciar el servicio. Se cancela solo lo propio.
        webViewRetryRunnables.forEach { mainHandler.removeCallbacks(it) }
        webViewRetryRunnables.clear()

        listOf(250L, 800L, 1800L).forEach { delay ->
            val retryRunnable = object : Runnable {
                override fun run() {
                    // 7/11/2026 (B.112): hilo principal; una excepción acá mataba el proceso con el servicio enlazado.
                    com.ejemplo.locksuite.util.Safe.guard("a11y.webViewRetry") {
                        webViewRetryRunnables.remove(this)
                        if (webViewBlockInProgress) return
                        val retryMatch = findWindowRootForPackages(targetPkgs) ?: return
                        val current = retryMatch.first
                        val isFocused = retryMatch.second
                        val found = try {
                            val currentPkg = current.packageName?.toString() ?: ""
                            val relevantPkg = currentPkg == packageName ||
                                (WEBVIEW_PROVIDER_PACKAGES.contains(currentPkg) && getOriginApp() == packageName)
                            relevantPkg && containsWebView(current)
                        } finally {
                            current.recycle()
                        }
                        if (found) {
                            Log.w(TAG, "🚫 WebView detectado con retraso de ${delay}ms para $packageName")
                            triggerBlock(packageName, isFocused = isFocused)
                        }
                    }
                }
            }
            webViewRetryRunnables.add(retryRunnable)
            mainHandler.postDelayed(retryRunnable, delay)
        }
    }

    private fun isWindowFromPackage(root: AccessibilityNodeInfo, packageName: String): Boolean {
        val windowPkg = root.packageName?.toString() ?: return false
        return windowPkg == packageName || WEBVIEW_PROVIDER_PACKAGES.contains(windowPkg)
    }

    private fun triggerBlock(
        packageName: String,
        motivo: String = "se detectó un WebView en la app",
        triggerPkg: String? = null,
        isFocused: Boolean = true,
        activityClass: String? = null,
        allowHomeStuckAntiLoop: Boolean = false,
        forceImmediateHome: Boolean = false
    ) {
        if (webViewBlockInProgress) return
        val nowWebViewBlock = SystemClock.elapsedRealtime()
        if (nowWebViewBlock < webViewHomeBackoffUntil) return
        webViewBlockInProgress = true

        Log.w(TAG, "🛑 triggerBlock para $packageName — $motivo")
        Layer3Audit.anotar(applicationContext, "webview", packageName, null, motivo, true)
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.webViewToast") {
                Toast.makeText(
                    applicationContext,
                    "Navegador interno bloqueado por políticas del MDM",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused || forceImmediateHome) {
            val razonHome = if (forceImmediateHome) "navegador persistente" else "ventana sin foco"
            Log.w(TAG, "🏠 WebView ($razonHome: $packageName), forzando HOME directo")
            performGlobalAction(GLOBAL_ACTION_HOME)
            webViewHomeBackoffUntil = SystemClock.elapsedRealtime() + 1_000L
            webViewBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.webViewPostBack") {
                    val candidatePkgs = buildSet {
                        add(packageName)
                        if (triggerPkg != null) add(triggerPkg)
                        addAll(WEBVIEW_PROVIDER_PACKAGES)
                        addAll(KNOWN_BROWSER_PACKAGES)
                        addAll(browserPackages())
                    }
                    val postMatch = findWindowRootForPackages(candidatePkgs)
                    if (postMatch != null) {
                        val current = postMatch.first
                        val postFocused = postMatch.second
                        val currentPkg: String
                        val hasWebView: Boolean
                        try {
                            currentPkg = current.packageName?.toString() ?: ""
                            hasWebView = containsWebView(current)
                        } finally {
                            current.recycle()
                        }
                        val originMatches = getOriginApp() == packageName
                        val isBrowser = isBrowserPackage(currentPkg)
                        val stillThere = currentPkg == packageName ||
                            (triggerPkg != null && currentPkg == triggerPkg) ||
                            ((WEBVIEW_PROVIDER_PACKAGES.contains(currentPkg) || isBrowser) && originMatches)

                        if (VERBOSE) {
                            Log.d(TAG, "PostBack check: currentPkg=$currentPkg stillThere=$stillThere hasWebView=$hasWebView focused=$postFocused")
                        }

                        if (stillThere && (!postFocused || hasWebView || (isBrowser && originMatches) || currentPkg == triggerPkg)) {
                            Log.w(TAG, "🏠 WebView persiste, forzando HOME")
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            webViewHomeBackoffUntil = SystemClock.elapsedRealtime() + 1_000L
                            if (allowHomeStuckAntiLoop && activityClass != null) {
                                mainHandler.postDelayed({
                                    com.ejemplo.locksuite.util.Safe.guard("a11y.iabHomeStuckCheck") {
                                        val checkPkg = triggerPkg ?: packageName
                                        val stillStuck = findWindowRootForPackages(setOf(checkPkg))
                                        if (stillStuck != null) {
                                            val stuckFocused = stillStuck.second
                                            val stuckPkg = stillStuck.first.packageName?.toString() ?: ""
                                            stillStuck.first.recycle()
                                            if (stuckFocused && stuckPkg == checkPkg && !isSystemOrInputPackage(stuckPkg)) {
                                                EmbeddedBrowserDetector.markHomeFallbackStuck(
                                                    packageName,
                                                    activityClass,
                                                    SystemClock.elapsedRealtime()
                                                )
                                            }
                                        }
                                    }
                                }, 900L)
                            }
                        }
                    }
                }
            } finally {
                webViewBlockInProgress = false
            }
        }, 700)
    }

    private fun containsWebView(node: AccessibilityNodeInfo): Boolean {
        nodeBudget = MAX_NODES_PER_SCAN
        return containsWebViewInternal(node, depth = 0)
    }

    private fun containsWebViewInternal(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 30) return false
        if (nodeBudget-- <= 0) return false

        val className = node.className?.toString()
        val nodePkg   = node.packageName?.toString()

        val isWebView =
            EmbeddedBrowserDetector.isWebViewClassName(className) ||
            "com.google.android.webview".equals(nodePkg, ignoreCase = true) ||
            "com.android.webview".equals(nodePkg, ignoreCase = true) ||
            "com.android.chrome".equals(nodePkg, ignoreCase = true)

        if (isWebView) {
            if (VERBOSE) Log.i(TAG, "  🔍 WebView encontrado: class=$className pkg=$nodePkg depth=$depth")
            return true
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = childOf(node, i) ?: continue
            val found = try {
                containsWebViewInternal(child, depth + 1)
            } finally {
                child.recycle()
            }
            if (found) return true
        }
        return false
    }

    // ──────────────────────────────────────────────
    // Anti-evasión en Ajustes
    //
    // Antes se recorría el árbol DOS veces enteras: una buscando "locksuite" y otra
    // buscando las 17 acciones peligrosas. Ahora es un solo recorrido que junta las
    // dos señales y corta apenas tiene ambas.
    // ──────────────────────────────────────────────
    private val dangerousSettingsActions = listOf(
        "desactivar", "turn off", "disable",
        "forzar detencion", "force stop", "deshabilitar",
        "quitar administrador", "quitar admin", "desinstalar", "uninstall",
        "הסר", "אלץ עצירה", "עצירה כפויה", "השבת", "ביטול", "הסרת התקנה",
        // La última palabra en yiddish tenía una "n" latina suelta al final
        // ("אומאינסטאלירn") en vez de la nun final hebrea ("ן"): como la coincidencia
        // es por substring sobre texto real de pantalla, esa entrada nunca podía
        // matchear nada y quedaba muerta.
        "אפשטעלן", "דעאקטיקירן", "אומאינסטאלירן"
    )

    private val lockSuiteSettingsMarkers = listOf("locksuite", "lock suite", LOCKSUITE_PKG)

    private class SettingsScanResult {
        var inLockSuite = false
        var dangerous = false
        val done: Boolean get() = inLockSuite && dangerous
    }

    // ──────────────────────────────────────────────
    // Rebote del menú de Accesibilidad de Ajustes  (switch: acc_protect_bounce_settings)
    //
    // Qué es y qué NO es. Esto NO impide desactivar la Accesibilidad: es la primera
    // barrera, no la última. Alguien que reinicie el equipo y corra a Ajustes tiene
    // una ventana en la que este servicio todavía no está levantado y por lo tanto no
    // puede rebotar nada. Por eso va acompañado de las otras tres protecciones (aviso
    // insistente, suspensión de apps y arranque protegido), que sí cubren esa ventana.
    // Lo que sí logra: que el usuario común no llegue nunca a la pantalla del
    // interruptor, y que llegar ahí sea molesto a propósito.
    //
    // Detección, en orden de costo:
    //   1. Nombre de clase de la ventana con "accessibilit" — gratis. Cubre a los
    //      fabricantes que usan una actividad dedicada (Samsung, Xiaomi, etc.).
    //   2. Título de pantalla contra una lista de palabras en 10 idiomas, con tildes
    //      normalizadas y coincidencia por palabra completa. Hace falta porque el
    //      Android puro mete casi todas las sub-pantallas de Ajustes dentro de una
    //      única clase genérica (`com.android.settings.SubSettings`), así que el
    //      nombre de clase no alcanza. El recorrido está topeado a 12 niveles y 400
    //      nodos: los títulos están arriba de todo, no hace falta bajar más.
    //
    // Con sesión de administrador abierta (PIN ingresado hace menos de 5 minutos) no
    // rebota: si no, el propio administrador no podría apagar el servicio a propósito.
    // ──────────────────────────────────────────────
    // ⚠️ RESCRITO EL 18/8/2026 — la versión anterior TAPABA MUCHÍSIMO DE MÁS.
    //
    // Qué hacía mal: recorría TODO el árbol de la ventana buscando la palabra
    // "Accesibilidad" contra una lista en diez idiomas. Pero la pantalla PRINCIPAL de
    // Ajustes tiene "Accesibilidad" como una fila más de su menú... igual que la
    // pantalla de búsqueda, y que varias sub-pantallas. Resultado: rebotaba al usuario
    // de casi cualquier pantalla de Ajustes. Reporte textual del dueño: *"rebota mucho
    // más cosas, casi no se puede abrir la app de ajustes"*. Exacto.
    //
    // Y además la lista de palabras era inútil justo en el caso que importa: el dueño
    // señaló que *"si el usuario cambia el idioma a uno raro se evade todo"*. Una lista
    // de diez idiomas no cubre los ciento y pico que soporta Android.
    //
    // Ahora la detección NO LEE PALABRAS NUESTRAS. Tres señales, todas independientes
    // del idioma, de más barata a más cara:
    //
    //   1. COMPONENTE EXACTO. Se le pregunta al sistema qué actividad atiende
    //      `Settings.ACTION_ACCESSIBILITY_SETTINGS`. Devuelve el nombre de clase real
    //      de ESTE equipo (AOSP, Samsung, Xiaomi, el que sea) y no cambia con el
    //      idioma. Comparar `ev.className` contra eso es exacto y gratis.
    //
    //   2. TÍTULO LOCALIZADO PEDIDO A LA PROPIA APP DE AJUSTES. Se leen sus recursos
    //      (`getResourcesForApplication` + `getIdentifier("accessibility_settings")`) y
    //      se obtiene el título EXACTO en el idioma que el equipo tenga puesto ahora,
    //      sea el que sea. Es la respuesta al problema del idioma: en vez de que
    //      nosotros traduzcamos, le preguntamos a Ajustes cómo se dice en su idioma.
    //      Y se compara SOLO contra el título de la ventana, nunca contra el árbol.
    //
    //   3. NUESTRA PROPIA ETIQUETA + UN INTERRUPTOR. La pantalla donde realmente se
    //      apaga el servicio muestra el nombre de nuestra app junto a un `Switch`.
    //      Nuestro nombre no se traduce, así que esa combinación identifica la pantalla
    //      en cualquier idioma sin depender de Ajustes.
    //
    // La primera línea de defensa real contra el cambio de idioma, igual, es el
    // interruptor "Bloquear cambio de idioma" (`DISALLOW_CONFIG_LOCALE`) que se agregó
    // el 18/8. Esto es la segunda.

    private var accBounceInProgress = false
    private var accBounceBackoffUntil = 0L
    private var pendingAccPkg: String? = null
    private val accTempRect = Rect()

    /** Contexto de navegación dentro de Accesibilidad de Ajustes (permite menú principal y otras apps). */
    private var inAccessibilityContext = false
    private var lastSettingsClass = ""
    private var lastSettingsWindowTitleFolded = ""

    private val accBounceDeferredRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.accBounceDeferred") {
            val f = flags()
            if (f.suspended || !f.accSettingsBounce || accBounceInProgress) return@guard
            if (com.ejemplo.locksuite.security.SessionManager.isActive()) return@guard
            val pkg = pendingAccPkg ?: SETTINGS_PKG
            val match = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG)) ?: return@guard
            val root = match.first
            val isFocused = match.second
            val cls = lastSettingsClass
            val titleFolded = lastSettingsWindowTitleFolded
            val action = try {
                val snap = buildAccessibilityBounceSnapshot(root, cls, titleFolded)
                AccessibilityBouncePolicy.classify(snap)
            } finally {
                root.recycle()
            }
            handleAccessibilityBounceAction(action, pkg, cls, isFocused)
        }
    }

    /** Cache de las señales que dependen del equipo y del idioma actual. */
    private var accSettingsClasses: Set<String> = emptySet()
    private var accSettingsTitles: Set<String> = emptySet()
    private var accOwnLabelFolded: String = ""
    private var accOwnDescriptionPrefixFolded: String = ""
    private var accSignalsAt = 0L

    /** Cada cuánto se vuelven a resolver componente y título localizado. */
    private val ACC_SIGNALS_TTL_MS = 10 * 60 * 1000L
    private val ACC_WHITESPACE_REGEX = Regex("\\s+")

    private fun isSettingsPackage(pkg: String): Boolean =
        pkg == SETTINGS_PKG || pkg.endsWith(".settings")

    private fun normalizeSpaces(raw: String): String =
        foldAccents(raw).trim().replace(ACC_WHITESPACE_REGEX, " ")

    private fun matchesOwnLabelFolded(folded: String): Boolean {
        if (folded.isEmpty()) return false
        if (accOwnLabelFolded.isNotEmpty() && containsWholeWord(folded, accOwnLabelFolded)) return true
        return containsWholeWord(folded, "locksuite")
    }

    /**
     * Resuelve —y cachea— el nombre de clase de la pantalla de Accesibilidad y su
     * título en el idioma actual del equipo, además de la descripción propia de
     * `accessibility_description` (exclusiva de la pantalla de LockSuite en Accesibilidad).
     */
    private fun refreshAccessibilitySignals(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && accSignalsAt != 0L && now - accSignalsAt < ACC_SIGNALS_TTL_MS) return
        accSignalsAt = now

        val classes = HashSet<String>(4)
        val titles = HashSet<String>(4)

        // 1. ¿Qué actividad atiende "abrir los ajustes de accesibilidad"?
        try {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.resolveActivity(intent, 0)
            }
            info?.activityInfo?.let { ai ->
                classes.add(ai.name)
                ai.targetActivity?.let { classes.add(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo resolver la actividad de Accesibilidad: ${e.message}")
        }

        // 2. El título, en el idioma actual, pedido a la app de Ajustes (para detectar el
        //    menú principal de Accesibilidad y distinguirlo sin rebotarlo).
        for (pkg in listOf(SETTINGS_PKG, "com.samsung.android.settings")) {
            try {
                val res = packageManager.getResourcesForApplication(pkg)
                for (name in listOf("accessibility_settings", "accessibility_settings_title")) {
                    val id = res.getIdentifier(name, "string", pkg)
                    if (id != 0) {
                        val value = res.getString(id)
                        if (!value.isNullOrBlank()) titles.add(normalizeSpaces(value))
                    }
                }
            } catch (e: Exception) {
                // Normal: ese paquete puede no existir en este equipo.
            }
        }

        // 3. Nuestra propia etiqueta y nuestra descripción exclusiva del servicio de Accesibilidad.
        accOwnLabelFolded = try {
            val label = packageManager.getApplicationLabel(applicationInfo)?.toString() ?: ""
            normalizeSpaces(label)
        } catch (e: Exception) {
            "locksuite"
        }

        accOwnDescriptionPrefixFolded = try {
            val full = normalizeSpaces(getString(com.ejemplo.locksuite.R.string.accessibility_description))
            if (full.length > 48) full.substring(0, 48).trim() else full
        } catch (e: Exception) {
            ""
        }

        accSettingsClasses = classes
        accSettingsTitles = titles
        if (VERBOSE) {
            Log.d(TAG, "Señales A11y: clases=$classes titulos=$titles etiqueta=$accOwnLabelFolded")
        }
    }

    /**
     * El usuario cambió el idioma (o el tamaño de fuente, o rotó). Lo que importa acá
     * es el idioma: los títulos cacheados quedaron en el idioma anterior.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshAccessibilitySignals(force = true)
    }

    /**
     * Rebote selectivo: permite recorrer el menú general de Accesibilidad y sus demás
     * opciones (TalkBack, lupa, tamaño de fuente, etc.), y rebota ÚNICAMENTE si entra en la
     * ficha propia de LockSuite dentro de Accesibilidad o su diálogo de detención.
     */
    private fun handleAccessibilitySettingsBounce(
        pkg: String,
        ev: AccessibilityEvent?,
        eventType: Int
    ): Boolean {
        val isWindowChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val isContentChange = eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (!isWindowChange && !isContentChange) return false

        if (isWindowChange) {
            val evTitle = ev?.text?.firstOrNull()?.toString()
            lastSettingsWindowTitleFolded = if (!evTitle.isNullOrBlank()) normalizeSpaces(evTitle) else ""
            lastSettingsClass = ev?.className?.toString() ?: ""
        } else {
            // En CONTENT_CHANGED solo inspeccionamos si estamos navegando Accesibilidad o el título
            // reciente nombra a LockSuite: costo cero en el resto de Ajustes.
            if (!AccessibilityBouncePolicy.shouldScanOnContentChanged(
                    inAccessibilityContext,
                    matchesOwnLabelFolded(lastSettingsWindowTitleFolded)
                )
            ) {
                return false
            }
        }

        if (com.ejemplo.locksuite.security.SessionManager.isActive()) return false

        val now = SystemClock.elapsedRealtime()
        if (now < accBounceBackoffUntil) {
            if (isWindowChange) {
                pendingAccPkg = pkg
                mainHandler.removeCallbacks(accBounceDeferredRunnable)
                mainHandler.postDelayed(accBounceDeferredRunnable, (accBounceBackoffUntil - now).coerceAtLeast(50L))
            }
            return false
        }
        if (accBounceInProgress) return false

        refreshAccessibilitySignals()

        val cls = if (isWindowChange) lastSettingsClass else lastSettingsClass.ifEmpty { ev?.className?.toString() ?: "" }
        // Camino rápido sin tocar el árbol de nodos para pantallas fuera de Accesibilidad.
        if (isWindowChange &&
            AccessibilityBouncePolicy.isExplicitlyNonAccessibilityClass(cls) &&
            !matchesOwnLabelFolded(lastSettingsWindowTitleFolded)
        ) {
            inAccessibilityContext = false
            return false
        }

        val match = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG)) ?: run {
            if (isWindowChange &&
                AccessibilityBouncePolicy.isMainAccessibilityMenu(
                    AccessibilityBouncePolicy.ScreenSnapshot(
                        className = cls,
                        windowTitleFolded = lastSettingsWindowTitleFolded,
                        inAccessibilityContext = inAccessibilityContext,
                        knownAccMenuClasses = accSettingsClasses,
                        knownAccMenuTitles = accSettingsTitles,
                        hasOwnDescription = false,
                        hasOwnLabelInHeader = matchesOwnLabelFolded(lastSettingsWindowTitleFolded),
                        hasOwnLabelInBody = false,
                        hasSwitch = false,
                        hasAccessibilityViewHints = false,
                        hasExcludedSettingsHints = false,
                        isDialog = cls.contains("Dialog", ignoreCase = true)
                    )
                )
            ) {
                inAccessibilityContext = true
            }
            return false
        }
        val root = match.first
        val isFocused = match.second

        val action = try {
            val snapshot = buildAccessibilityBounceSnapshot(root, cls, lastSettingsWindowTitleFolded)
            AccessibilityBouncePolicy.classify(snapshot)
        } finally {
            root.recycle()
        }

        return handleAccessibilityBounceAction(action, pkg, cls, isFocused)
    }

    private fun handleAccessibilityBounceAction(
        action: AccessibilityBouncePolicy.Action,
        pkg: String,
        cls: String,
        isFocused: Boolean
    ): Boolean {
        when (action) {
            AccessibilityBouncePolicy.Action.ENTER_ACCESSIBILITY_CONTEXT -> {
                inAccessibilityContext = true
                return false
            }
            AccessibilityBouncePolicy.Action.LEAVE_ACCESSIBILITY_CONTEXT -> {
                inAccessibilityContext = false
                return false
            }
            AccessibilityBouncePolicy.Action.IGNORE -> {
                return false
            }
            AccessibilityBouncePolicy.Action.BOUNCE -> {
                inAccessibilityContext = true
                accBounceInProgress = true
                mainHandler.removeCallbacks(accBounceDeferredRunnable)
                Log.w(TAG, "🚫 Pantalla de LockSuite en Accesibilidad ($cls): rebotando al usuario.")
                Layer3Audit.anotar(
                    applicationContext, "menu-accesibilidad", SETTINGS_PKG,
                    cls.ifBlank { null }, "pantalla de LockSuite en Accesibilidad", true
                )
                if (!isFocused) {
                    Log.w(TAG, "🏠 Accesibilidad en ventana sin foco: forzando HOME directo.")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    accBounceBackoffUntil = SystemClock.elapsedRealtime() + ACC_BOUNCE_BACKOFF_MS
                    accBounceInProgress = false
                    return true
                }
                performGlobalAction(GLOBAL_ACTION_BACK)

                mainHandler.postDelayed({
                    try {
                        com.ejemplo.locksuite.util.Safe.guard("a11y.accBounceVerify") {
                            var stillThere = false
                            val postMatch = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG))
                            if (postMatch != null) {
                                val current = postMatch.first
                                try {
                                    val curPkg = current.packageName?.toString() ?: ""
                                    if (isSettingsPackage(curPkg)) {
                                        val currentSnap = buildAccessibilityBounceSnapshot(
                                            current,
                                            lastSettingsClass,
                                            lastSettingsWindowTitleFolded
                                        )
                                        stillThere = AccessibilityBouncePolicy.classify(currentSnap) ==
                                            AccessibilityBouncePolicy.Action.BOUNCE
                                    }
                                } finally {
                                    current.recycle()
                                }
                            }
                            if (stillThere) {
                                Log.w(TAG, "🏠 La pantalla de LockSuite en Accesibilidad persiste: forzando HOME.")
                                performGlobalAction(GLOBAL_ACTION_HOME)
                                accBounceBackoffUntil = SystemClock.elapsedRealtime() + ACC_BOUNCE_BACKOFF_MS
                            }
                        }
                    } finally {
                        accBounceInProgress = false
                    }
                }, 600)

                return true
            }
        }
    }

    private class BounceTreeScan {
        var hasOwnDescription = false
        var hasOwnLabelInHeader = false
        var hasOwnLabelInBody = false
        var hasSwitch = false
        var hasAccessibilityViewHints = false
        var hasExcludedSettingsHints = false
        var hasDialogStructure = false
        var hasInlineOwnSwitchRow = false
    }

    private val FLAG_ROW_LABEL = 1
    private val FLAG_ROW_SWITCH = 2

    private fun buildAccessibilityBounceSnapshot(
        root: AccessibilityNodeInfo,
        cls: String,
        windowTitleFolded: String
    ): AccessibilityBouncePolicy.ScreenSnapshot {
        val scan = BounceTreeScan()
        if (matchesOwnLabelFolded(windowTitleFolded)) {
            scan.hasOwnLabelInHeader = true
        }
        root.getBoundsInScreen(accTempRect)
        val screenHeight = if (accTempRect.height() > 0) accTempRect.height() else resources.displayMetrics.heightPixels
        nodeBudget = 600
        scanBounceTree(root, 0, inHeader = false, parentIsList = false, screenHeight = screenHeight, out = scan)

        return AccessibilityBouncePolicy.ScreenSnapshot(
            className = cls,
            windowTitleFolded = windowTitleFolded,
            inAccessibilityContext = inAccessibilityContext,
            knownAccMenuClasses = accSettingsClasses,
            knownAccMenuTitles = accSettingsTitles,
            hasOwnDescription = scan.hasOwnDescription,
            hasOwnLabelInHeader = scan.hasOwnLabelInHeader,
            hasOwnLabelInBody = scan.hasOwnLabelInBody,
            hasSwitch = scan.hasSwitch,
            hasAccessibilityViewHints = scan.hasAccessibilityViewHints,
            hasExcludedSettingsHints = scan.hasExcludedSettingsHints,
            isDialog = cls.contains("Dialog", ignoreCase = true),
            hasDialogStructure = scan.hasDialogStructure,
            hasInlineOwnSwitchRow = scan.hasInlineOwnSwitchRow
        )
    }

    private fun scanBounceTree(
        node: AccessibilityNodeInfo,
        depth: Int,
        inHeader: Boolean,
        parentIsList: Boolean,
        screenHeight: Int,
        out: BounceTreeScan
    ): Int {
        if (depth > 14 || nodeBudget-- <= 0) return 0

        val viewIdLower = node.viewIdResourceName?.lowercase()
        var currentInHeader = inHeader
        var selfHasSwitch = false
        var selfHasOwnLabel = false
        if (viewIdLower != null) {
            if (!out.hasExcludedSettingsHints &&
                AccessibilityBouncePolicy.EXCLUDED_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                out.hasExcludedSettingsHints = true
            }
            if (!out.hasAccessibilityViewHints &&
                AccessibilityBouncePolicy.ACCESSIBILITY_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                out.hasAccessibilityViewHints = true
            }
            if (!out.hasDialogStructure &&
                AccessibilityBouncePolicy.DIALOG_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                out.hasDialogStructure = true
            }
            if (!currentInHeader &&
                AccessibilityBouncePolicy.HEADER_VIEW_ID_HINTS.any { viewIdLower.contains(it) }
            ) {
                currentInHeader = true
            }
            if (viewIdLower.contains("switch_bar") ||
                viewIdLower.contains("main_switch_bar") ||
                viewIdLower.contains("switchwidget") ||
                viewIdLower.contains("switch_widget")
            ) {
                out.hasSwitch = true
                selfHasSwitch = true
            }
        }

        val cn = node.className?.toString() ?: ""
        if (cn.endsWith("Switch") || cn.endsWith("ToggleButton") ||
            cn.endsWith("SwitchCompat") || cn.endsWith("MaterialSwitch") ||
            (node.isCheckable && (cn.contains("Switch", ignoreCase = true) ||
                cn.contains("Toggle", ignoreCase = true) ||
                cn.contains("Check", ignoreCase = true)))
        ) {
            out.hasSwitch = true
            selfHasSwitch = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !out.hasOwnLabelInHeader) {
            val pane = node.paneTitle
            if (pane != null && pane.isNotEmpty() && matchesOwnLabelFolded(normalizeSpaces(pane.toString()))) {
                out.hasOwnLabelInHeader = true
                out.hasOwnLabelInBody = true
                selfHasOwnLabel = true
            }
        }

        val text = node.text
        if (text != null && text.isNotEmpty()) {
            val folded = normalizeSpaces(text.toString())
            if (!out.hasOwnDescription &&
                accOwnDescriptionPrefixFolded.length >= 20 &&
                folded.contains(accOwnDescriptionPrefixFolded)
            ) {
                out.hasOwnDescription = true
            }
            if (matchesOwnLabelFolded(folded)) {
                out.hasOwnLabelInBody = true
                selfHasOwnLabel = true
                if (currentInHeader) out.hasOwnLabelInHeader = true
            }
        }

        val desc = node.contentDescription
        if (desc != null && desc.isNotEmpty()) {
            val foldedDesc = normalizeSpaces(desc.toString())
            if (!out.hasOwnDescription &&
                accOwnDescriptionPrefixFolded.length >= 20 &&
                foldedDesc.contains(accOwnDescriptionPrefixFolded)
            ) {
                out.hasOwnDescription = true
            }
            if (matchesOwnLabelFolded(foldedDesc)) {
                out.hasOwnLabelInBody = true
                selfHasOwnLabel = true
                if (currentInHeader) out.hasOwnLabelInHeader = true
            }
        }

        // Parada temprana únicamente con señal inequívoca máxima (`hasOwnDescription`),
        // ya que `hasOwnDescription` tiene prioridad sobre `hasExcludedSettingsHints`.
        if (out.hasOwnDescription) return 0

        val isListOrPage = depth <= 1 ||
            node.isScrollable ||
            cn.endsWith("RecyclerView") ||
            cn.endsWith("ListView") ||
            cn.endsWith("ScrollView") ||
            cn.endsWith("NestedScrollView") ||
            cn.endsWith("GridView") ||
            cn.endsWith("ViewPager") ||
            cn.endsWith("ViewPager2")

        val childParentIsList = cn.endsWith("RecyclerView") ||
            cn.endsWith("ListView") ||
            cn.endsWith("GridView") ||
            (node.isScrollable && !cn.endsWith("ScrollView") && !cn.endsWith("NestedScrollView")) ||
            viewIdLower == "android:id/list"

        var subtreeBits = (if (selfHasOwnLabel) FLAG_ROW_LABEL else 0) or
            (if (selfHasSwitch) FLAG_ROW_SWITCH else 0)

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (nodeBudget <= 0 || out.hasOwnDescription) break
            val child = childOf(node, i) ?: continue
            val childBits = try {
                scanBounceTree(child, depth + 1, currentInHeader, childParentIsList, screenHeight, out)
            } finally {
                child.recycle()
            }
            if (!isListOrPage) {
                subtreeBits = subtreeBits or childBits
            }
        }

        if (!out.hasInlineOwnSwitchRow &&
            !isListOrPage &&
            !currentInHeader &&
            (subtreeBits and (FLAG_ROW_LABEL or FLAG_ROW_SWITCH)) == (FLAG_ROW_LABEL or FLAG_ROW_SWITCH)
        ) {
            val looksLikeRowContainer = parentIsList || node.isClickable ||
                (viewIdLower != null && (viewIdLower.contains("preference") ||
                    viewIdLower.contains("row") || viewIdLower.contains("item")))
            if (looksLikeRowContainer) {
                val rowHeightOk = if (screenHeight <= 0) true else {
                    node.getBoundsInScreen(accTempRect)
                    accTempRect.isEmpty || accTempRect.height() <= (screenHeight * 0.28f).toInt()
                }
                if (rowHeightOk) {
                    out.hasInlineOwnSwitchRow = true
                }
            }
        }

        return if (isListOrPage) 0 else subtreeBits
    }

    /**
     * Detección de pantallas de Licencias de Código Abierto y Términos Legales (Punto D).
     * Evita que el usuario abra las listas de licencias con hipervínculos web.
     */
    private var legalBounceBackoffUntil = 0L
    private val LEGAL_BOUNCE_BACKOFF_MS = 3_000L
    private var lastLegalEventPkg: String? = null
    private var lastLegalEventCls: String? = null
    private var pendingLegalPkg: String? = null
    private var pendingLegalCls: String = ""
    private val legalDeferredRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.legalDeferred") {
            val f = flags()
            if (f.suspended || com.ejemplo.locksuite.security.SessionManager.isActive()) return@guard
            val pkg = pendingLegalPkg ?: return@guard
            val cls = pendingLegalCls
            val match = findWindowRootForPackages(setOf(pkg)) ?: return@guard
            val activePkg = try {
                match.first.packageName?.toString() ?: ""
            } finally {
                match.first.recycle()
            }
            val effectiveCls = if (activePkg == lastLegalEventPkg && !lastLegalEventCls.isNullOrBlank()) {
                lastLegalEventCls!!
            } else {
                cls
            }
            if (activePkg == pkg && isLegalOrLicenseScreen(activePkg, effectiveCls)) {
                performLegalLicenseBounce(activePkg, effectiveCls)
            }
        }
    }

    private fun scheduleDeferredLegalRecheck(packageName: String, cls: String, delayMs: Long) {
        pendingLegalPkg = packageName
        pendingLegalCls = cls
        mainHandler.removeCallbacks(legalDeferredRunnable)
        mainHandler.postDelayed(legalDeferredRunnable, delayMs.coerceAtLeast(50L))
    }

    private fun performLegalLicenseBounce(packageName: String, cls: String): Boolean {
        val match = findWindowRootForPackages(setOf(packageName))
        val isFocused = if (match != null) {
            match.first.recycle()
            match.second
        } else {
            true
        }
        legalBounceBackoffUntil = SystemClock.elapsedRealtime() + LEGAL_BOUNCE_BACKOFF_MS
        mainHandler.removeCallbacks(legalDeferredRunnable)
        Log.w(TAG, "🚫 Pantalla legal/licencias detectada: rebotando al usuario ($packageName / $cls).")
        Layer3Audit.anotar(
            applicationContext, "legales", packageName, cls.ifBlank { null },
            "pantalla de licencias o términos legales", true
        )
        performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
        return true
    }

    private fun isLegalOrLicenseScreen(packageName: String, cls: String): Boolean {
        if (packageName == PKG_HTML_VIEWER) return true
        return isLegalOrLicenseScreen(cls)
    }

    private fun isLegalOrLicenseScreen(cls: String): Boolean {
        if (cls.isEmpty()) return false
        val lower = cls.lowercase()
        return lower.contains("license") ||
               lower.contains("legalsettings") ||
               lower.contains("opensource") ||
               lower.contains("copyright")
    }

    // ──────────────────────────────────────────────
    // Ajustes de la cuenta de Google  (switch: block_google_account_web)   [4/9/2026]
    //
    // Hallazgo del dueño: Ajustes → Google → Gestionar tu cuenta → Datos y privacidad
    // → Historial de YouTube muestra los videos vistos, con miniatura, DENTRO de
    // Ajustes. El porqué completo y los límites están en `mdm/GoogleAccountWebPolicy.kt`.
    //
    // Esta es la mitad de Capa 3: rebota antes de que la pantalla se vea. La mitad que
    // de verdad cierra es la de Capa 2 (los dominios), porque no depende ni del idioma,
    // ni del fabricante, ni de que este servicio esté prendido.
    //
    // Detección por NOMBRE DE CLASE de la ventana y nada más. Ni un solo texto de
    // pantalla: cambiar el idioma del equipo (B.19) no evade esto. Es la regla de B.19
    // punto 3 — "si hay una señal estructural, usarla antes que una palabra".
    // ──────────────────────────────────────────────

    private var gAccBounceInProgress = false
    private var gAccBounceBackoffUntil = 0L
    private val gAccBounceBackoffMs = 4_000L
    private var lastGAccWindowPkg: String? = null
    private var lastGAccWindowCls: String? = null
    private var pendingGAccPkg: String? = null
    private var pendingGAccCls: String? = null
    private val gAccDeferredRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.gAccDeferred") {
            val f = flags()
            if (f.suspended || !f.googleAccountWeb || gAccBounceInProgress) return@guard
            if (com.ejemplo.locksuite.security.SessionManager.isActive()) return@guard
            val pkg = pendingGAccPkg ?: return@guard
            val match = findWindowRootForPackages(setOf(pkg, GoogleAccountWebPolicy.PKG_GMS)) ?: return@guard
            val activePkg = try {
                match.first.packageName?.toString() ?: ""
            } finally {
                match.first.recycle()
            }
            val activeCls = if (activePkg == lastGAccWindowPkg && !lastGAccWindowCls.isNullOrBlank()) {
                lastGAccWindowCls
            } else {
                pendingGAccCls
            }
            if (GoogleAccountWebPolicy.isCandidatePackage(activePkg) &&
                GoogleAccountWebPolicy.isAccountWebClass(activeCls, f.googleAccountStrict)
            ) {
                triggerGoogleAccountWebBounce(activePkg, activeCls, f.googleAccountStrict, match.second)
            }
        }
    }

    /** Clases de Play services ya anotadas, para no reescribir la preferencia. */
    private val gAccSeenClasses = HashSet<String>(16)
    private val gAccMaxSeen = 12

    /** Devuelve true si rebotó (y por lo tanto el evento ya está atendido). */
    private fun handleGoogleAccountWebBounce(
        ev: AccessibilityEvent,
        packageName: String,
        strict: Boolean
    ): Boolean {
        val cls = ev.className?.toString()
        if (!GoogleAccountWebPolicy.isAccountWebClass(cls, strict)) {
            recordUnknownGoogleClass(packageName, cls)
            return false
        }

        // El administrador con sesión abierta entra a propósito (mismo criterio que el
        // rebote del menú de Accesibilidad): si no, no podría ni revisar la cuenta del
        // equipo que administra.
        if (com.ejemplo.locksuite.security.SessionManager.isActive()) return false

        val now = SystemClock.elapsedRealtime()
        if (now < gAccBounceBackoffUntil) {
            pendingGAccPkg = packageName
            pendingGAccCls = cls
            mainHandler.removeCallbacks(gAccDeferredRunnable)
            mainHandler.postDelayed(gAccDeferredRunnable, (gAccBounceBackoffUntil - now).coerceAtLeast(50L))
            return false
        }
        if (gAccBounceInProgress) return false

        val isFocused = isPackageWindowFocused(packageName)
        return triggerGoogleAccountWebBounce(packageName, cls, strict, isFocused)
    }

    private fun triggerGoogleAccountWebBounce(
        packageName: String,
        cls: String?,
        strict: Boolean,
        isFocused: Boolean
    ): Boolean {
        gAccBounceInProgress = true
        mainHandler.removeCallbacks(gAccDeferredRunnable)
        Log.w(TAG, "🚫 Ajustes/actividad de la cuenta de Google ($cls): rebotando al usuario.")
        Layer3Audit.anotar(
            applicationContext, "cuenta-google", packageName, cls,
            if (strict) "pantalla de la cuenta de Google (modo estricto)"
            else "historial / actividad de la cuenta de Google",
            true
        )
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.gAccToast") {
                Toast.makeText(
                    applicationContext,
                    "🚫 Ajustes de la cuenta de Google restringidos por LockSuite",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused) {
            Log.w(TAG, "🏠 Cuenta de Google en ventana sin foco: forzando HOME directo.")
            performGlobalAction(GLOBAL_ACTION_HOME)
            gAccBounceBackoffUntil = SystemClock.elapsedRealtime() + gAccBounceBackoffMs
            gAccBounceInProgress = false
            return true
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.gAccBounceVerify") {
                    // Verificación, igual que en Mercado Pago: un "atrás" a ciegas encadena
                    // rebotes. Y acá hay un motivo extra — esta pantalla es un WebView, así
                    // que "atrás" puede navegar DENTRO de la página en vez de cerrarla.
                    //
                    // Solo se escala a HOME si seguimos en la Activity de cuenta web restringida.
                    val strictNow = flags().googleAccountStrict
                    var stillBlocked = false
                    val postMatch = findWindowRootForPackages(
                        setOf(packageName, GoogleAccountWebPolicy.PKG_GMS)
                    )
                    if (postMatch != null) {
                        val current = postMatch.first
                        val curPkg = try {
                            current.packageName?.toString() ?: ""
                        } finally {
                            current.recycle()
                        }
                        val trackedCls = if (curPkg == lastGAccWindowPkg && !lastGAccWindowCls.isNullOrBlank()) {
                            lastGAccWindowCls
                        } else {
                            null
                        }
                        stillBlocked = GoogleAccountWebPolicy.isCandidatePackage(curPkg) &&
                            GoogleAccountWebPolicy.isAccountWebClass(trackedCls, strictNow)
                    }
                    if (stillBlocked) {
                        Log.w(TAG, "🏠 La pantalla de la cuenta persiste: forzando HOME.")
                        performGlobalAction(GLOBAL_ACTION_HOME)
                        gAccBounceBackoffUntil = SystemClock.elapsedRealtime() + gAccBounceBackoffMs
                    }
                }
            } finally {
                gAccBounceInProgress = false
            }
        }, 700)

        return true
    }

    /**
     * Anota las clases de Play services que se vieron y no se supieron clasificar.
     *
     * Play services reparte sus pantallas en módulos que se actualizan solos (Chimera),
     * así que el nombre de clase de hoy puede no ser el de mañana. Sin este dato, un
     * equipo donde el rebote no dispare es una sesión entera de adivinanza — que es
     * exactamente lo que pasó con `debugLabels` en B.41.
     *
     * Acotado a propósito: solo Play services (la app de Ajustes tiene cientos de
     * clases y no aportan nada), solo hasta `gAccMaxSeen` clases nuevas por proceso, y
     * con un HashSet en memoria adelante para que a partir de la segunda vez sea un
     * lookup y no una escritura.
     */
    private fun recordUnknownGoogleClass(packageName: String, className: String?) {
        if (packageName != GoogleAccountWebPolicy.PKG_GMS) return
        if (className.isNullOrEmpty()) return
        if (gAccSeenClasses.size >= gAccMaxSeen) return
        if (!gAccSeenClasses.add(className)) return
        try {
            mdmPrefs.edit()
                .putString("google_account_web_seen", gAccSeenClasses.joinToString(","))
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo anotar la clase de Play services: ${e.message}")
        }
    }

    // ──────────────────────────────────────────────
    // Selector de fotos e ilustraciones de contactos (switch: block_contact_photo_picker)
    //
    // Permite bloquear el selector de fotos de Google Contacts y Google Profile Photo Picker
    // que da acceso a Google Fotos y al catálogo abierto de Google Illustrations.
    // Viene ENCENDIDO de fábrica.
    // ──────────────────────────────────────────────

    private var contactPhotoBounceInProgress = false
    private var contactPhotoBounceBackoffUntil = 0L
    private val contactPhotoBounceBackoffMs = 1_200L
    private var lastPhotoEventPkg: String? = null
    private var lastPhotoEventCls: String? = null
    private var pendingPhotoPkg: String? = null
    private var pendingPhotoCls: String? = null
    private val contactPhotoDeferredRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.photoPickerDeferred") {
            val f = flags()
            if (f.suspended || !f.contactPhotoPicker || contactPhotoBounceInProgress) return@guard
            val pkg = pendingPhotoPkg ?: return@guard
            val match = findWindowRootForPackages(setOf(pkg)) ?: return@guard
            val activePkg = try {
                match.first.packageName?.toString() ?: ""
            } finally {
                match.first.recycle()
            }
            val activeCls = if (activePkg == lastPhotoEventPkg && !lastPhotoEventCls.isNullOrBlank()) {
                lastPhotoEventCls
            } else {
                pendingPhotoCls
            }
            if (PhotoPickerPolicy.shouldBounce(activePkg, activeCls, cameFromContacts(activePkg))) {
                handleContactPhotoPickerBounce(activeCls, activePkg)
            }
        }
    }

    /**
     * ¿La app inmediatamente anterior al selector fue una app de contactos?
     * Usa [PhotoPickerPolicy.cameFromContactsImmediate] para no bloquear adjuntar fotos
     * en apps legítimas (ej. WhatsApp) solo porque el usuario abrió Contactos antes.
     */
    private fun cameFromContacts(currentPkg: String?): Boolean =
        PhotoPickerPolicy.cameFromContactsImmediate(appPackageStack.toList(), currentPkg)

    /**
     * Devuelve true si rebotó (y por lo tanto el evento ya está atendido).
     *
     * ⚠️ NO tiene excepción por sesión de administrador, y es a propósito: esa era la
     * causa número uno del "a veces no rebota" que reportó el dueño. La sesión dura
     * 5 minutos desde que se ingresa el PIN, que es exactamente lo que hay que hacer
     * para encender el interruptor y después ir a probarlo — o sea que el rebote se
     * apagaba solo justo mientras alguien lo probaba. Es el mismo bug que B.15
     * primera corrección puntos 3 y 4 ("no estaban rotas: estaban calladas"). Y acá
     * no hace falta la excepción: un administrador no necesita abrir un selector de
     * fotos. **No volver a agregarla.**
     */
    private fun handleContactPhotoPickerBounce(className: String?, packageName: String): Boolean {
        if (!PhotoPickerPolicy.shouldBounce(packageName, className, cameFromContacts(packageName))) {
            recordUnmatchedPickerClass(packageName, className)
            return false
        }

        val now = SystemClock.elapsedRealtime()
        if (now < contactPhotoBounceBackoffUntil) {
            pendingPhotoPkg = packageName
            pendingPhotoCls = className
            mainHandler.removeCallbacks(contactPhotoDeferredRunnable)
            mainHandler.postDelayed(
                contactPhotoDeferredRunnable,
                (contactPhotoBounceBackoffUntil - now).coerceAtLeast(50L)
            )
            return false
        }
        if (contactPhotoBounceInProgress) return false

        contactPhotoBounceInProgress = true
        contactPhotoBounceBackoffUntil = now + contactPhotoBounceBackoffMs
        mainHandler.removeCallbacks(contactPhotoDeferredRunnable)
        Log.w(TAG, "🚫 Selector de foto detectado ($className en $packageName): rebotando.")
        // ⚠️ Acá es donde se cerraba Tefilon sin que nadie pudiera saberlo desde el
        // panel: `recordUnmatchedPickerClass` solo anota paquetes "relevantes", y una
        // app cualquiera que caiga por un marcador mal puesto no lo es. Esto anota lo
        // que efectivamente se rebotó, sin filtro previo. Ver `Layer3Audit`.
        Layer3Audit.anotar(
            applicationContext, "selector-de-foto", packageName, className,
            "coincidió un marcador de selector de foto de perfil", true
        )
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.photoPickerToast") {
                Toast.makeText(
                    applicationContext,
                    "🚫 Selección de foto bloqueada por LockSuite",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val isFocused = isPackageWindowFocused(packageName)
        if (!isFocused) {
            Log.w(TAG, "🏠 Selector de foto en ventana sin foco: forzando HOME directo.")
            performGlobalAction(GLOBAL_ACTION_HOME)
            contactPhotoBounceInProgress = false
            return true
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        val bouncedPkg = packageName
        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.photoPickerVerify") {
                    val postMatch = findWindowRootForPackages(setOf(bouncedPkg))
                    if (postMatch != null) {
                        val root = postMatch.first
                        val activePkg = try {
                            root.packageName?.toString() ?: ""
                        } finally {
                            root.recycle()
                        }
                        val activeCls = if (activePkg == lastPhotoEventPkg && !lastPhotoEventCls.isNullOrBlank()) {
                            lastPhotoEventCls
                        } else {
                            null
                        }
                        if (PhotoPickerPolicy.shouldBounce(activePkg, activeCls, cameFromContacts(activePkg))) {
                            performGlobalAction(GLOBAL_ACTION_HOME)
                        }
                    }
                }
            } finally {
                contactPhotoBounceInProgress = false
            }
        }, 700L)
        return true
    }

    /**
     * Anota las clases que se vieron en paquetes de selector/contactos y NO se
     * clasificaron. Es el dato con el que se calibra en un equipo donde el rebote no
     * dispare, en vez de adivinar — la misma idea que `debugLabels` de B.41 y que
     * `googleAccountWebSeenClasses` de B.43. **Sin esto, "a veces no rebota" es una
     * sesión entera de adivinanza**, que es exactamente lo que pasó.
     */
    private val pickerSeenClasses = HashSet<String>(16)
    private val pickerMaxSeen = 12

    private fun recordUnmatchedPickerClass(packageName: String, className: String?) {
        if (className.isNullOrEmpty()) return
        if (!PhotoPickerPolicy.isRelevantPackage(packageName)) return
        if (pickerSeenClasses.size >= pickerMaxSeen) return
        if (!pickerSeenClasses.add(className)) return
        try {
            mdmPrefs.edit()
                .putString("photo_picker_seen", pickerSeenClasses.joinToString(","))
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo anotar la clase del selector: ${e.message}")
        }
    }

    // ──────────────────────────────────────────────
    // Portal cautivo  (switch: captive_portal_guard)   [5/9/2026]
    //
    // Leer primero el comentario de cabecera de `mdm/CaptivePortalPolicy.kt`: esa
    // ventana llama a `bindProcessToNetwork()` y esquiva la VPN por diseño, así que
    // la Capa 2 no puede filtrar NADA ahí. Esto es lo único que sí puede.
    // ──────────────────────────────────────────────

    /** elapsedRealtime en que se vio la ventana del portal por primera vez, o 0. */
    private var captiveOpenedAt = 0L
    /** Paquete activo de la ventana del portal cautivo (soporta NetworkStack y variantes OEM). */
    private var captivePortalPkg: String? = null
    private var lastCaptivePortalSeenAt = 0L
    private var captiveCustomTabActive = false

    /**
     * elapsedRealtime del último cambio de contenido DENTRO de la ventana del portal.
     *
     * Es la señal de "el usuario está trabajando acá". El tope de tiempo cuenta contra
     * esto y no contra `captiveOpenedAt`: ver la nota del 8/9 en `CaptivePortalPolicy`.
     */
    private var captiveLastActivityAt = 0L

    /**
     * elapsedRealtime en que la red se detectó validada por primera vez durante la sesión, o 0.
     */
    private var captiveValidatedAt = 0L
    private var captiveBounceInProgress = false

    private val captiveTickRunnable = object : Runnable {
        override fun run() {
            if (captiveOpenedAt == 0L) return  // sin re-encolar: la ventana ya no está
            // Se re-encola ANTES de mirar (30/12/2026): si algo fallaba en el medio, la ventana —que no
            // pasa por el filtro— se quedaba sin límite de tiempo. Al cerrarla, finishCaptivePortalSession()
            // lo saca de la cola. Un cierre "en curso" a esta altura es uno que falló: se reintenta.
            mainHandler.postDelayed(this, CaptivePortalPolicy.TICK_MS)
            captiveBounceInProgress = false
            // 7/11/2026 (B.112): hilo principal; una excepción acá mataba el proceso con el servicio enlazado.
            com.ejemplo.locksuite.util.Safe.guard("a11y.captiveTick") {
                val ahora = SystemClock.elapsedRealtime()
                val abierta = ahora - captiveOpenedAt
                val inactiva = ahora - captiveLastActivityAt

                // 1. La red validó: la ventana ya no tiene razón de existir.
                //
                //    Nota para quien venga después: Android hace esto solo. El propio
                //    `CaptivePortalLoginActivity` registra un NetworkCallback y en
                //    `onCapabilitiesChanged`, si la red tiene NET_CAPABILITY_VALIDATED,
                //    llama a `done(Result.DISMISSED)` y se cierra. Esta palanca es un
                //    respaldo, no el mecanismo principal — no le agregues agresividad.
                //
                //    En portales de aviones (KLM, Viasat, etc.) la red puede validar antes de
                //    que el usuario termine de aceptar términos o completar el formulario
                //    de la segunda página ("se abre otra página"). Por eso:
                //    - Medimos la gracia DESDE que validó (captiveValidatedAt), no desde que abrió.
                //    - Exigimos además que el usuario no esté interactuando activamente
                //      (al menos 10 segundos sin tocar la pantalla).
                val validada = isNetworkValidated()
                if (validada) {
                    if (captiveValidatedAt == 0L) {
                        captiveValidatedAt = ahora
                    }
                    val validadaTiempo = ahora - captiveValidatedAt
                    val tiempoSinInteraccion = ahora - captiveLastActivityAt
                    if (validadaTiempo >= CaptivePortalPolicy.VALIDATED_GRACE_MS && tiempoSinInteraccion >= 10_000L) {
                        closeCaptivePortal("la red ya está conectada")
                        return
                    }
                } else {
                    captiveValidatedAt = 0L
                }
                // 2. Ventana abandonada: nadie la tocó en todo ese rato.
                if (inactiva >= CaptivePortalPolicy.IDLE_CLOSE_MS) {
                    closeCaptivePortal("la ventana quedó abierta sin usarse")
                    return
                }
                // 3. Techo absoluto, pase lo que pase.
                if (abierta >= CaptivePortalPolicy.MAX_OPEN_MS) {
                    closeCaptivePortal("se agotó el tiempo de inicio de sesión")
                }
            }
        }
    }

    private fun hasActiveCaptivePortalWindow(): Boolean {
        val trackedPkg = captivePortalPkg
        if (trackedPkg != null) {
            val match = findWindowRootForPackages(setOf(trackedPkg))
            if (match != null) {
                match.first.recycle()
                return true
            }
        }
        try {
            for (w in windowList()) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                    w.type != AccessibilityWindowInfo.TYPE_SYSTEM
                ) continue
                val wRoot = rootOf(w) ?: continue
                val wPkg = wRoot.packageName?.toString()
                val wCls = wRoot.className?.toString()
                val matches = wPkg != "com.android.systemui" &&
                    ((trackedPkg != null && wPkg == trackedPkg) ||
                        CaptivePortalPolicy.isCaptivePortalWindow(wPkg, wCls))
                wRoot.recycle()
                if (matches) return true
            }
        } catch (_: Exception) {
        }
        val fallback = try { frontRoot() } catch (_: Exception) { null } ?: return false
        return try {
            val fPkg = fallback.packageName?.toString()
            val fCls = fallback.className?.toString()
            fPkg != "com.android.systemui" &&
                ((trackedPkg != null && fPkg == trackedPkg) ||
                    CaptivePortalPolicy.isCaptivePortalWindow(fPkg, fCls))
        } finally {
            fallback.recycle()
        }
    }

    private fun updateCaptivePortalState(packageName: String, className: String?) {
        val now = SystemClock.elapsedRealtime()
        val esPortal = CaptivePortalPolicy.isCaptivePortalWindow(packageName, className)
        if (esPortal) {
            lastCaptivePortalSeenAt = now
            captiveCustomTabActive = false
            captivePortalPkg = packageName
            if (captiveOpenedAt == 0L) {
                captiveOpenedAt = now
                captiveLastActivityAt = captiveOpenedAt
                captiveValidatedAt = 0L
                captiveBounceInProgress = false
                if (flags().captivePortalCoverImages) {
                    setScrollEventsEnabled(true)
                }
                try {
                    val p = mdmPrefs
                    p.edit()
                        .putInt("captive_portal_opens", p.getInt("captive_portal_opens", 0) + 1)
                        .putLong("captive_portal_last_open_at", System.currentTimeMillis())
                        .apply()
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo anotar la apertura del portal: ${e.message}")
                }
                Log.i(
                    TAG,
                    "Portal cautivo abierto ($packageName): vigilando (inactividad " +
                        "${CaptivePortalPolicy.IDLE_CLOSE_MS} ms, techo " +
                        "${CaptivePortalPolicy.MAX_OPEN_MS} ms)."
                )
                mainHandler.removeCallbacks(captiveTickRunnable)
                mainHandler.postDelayed(captiveTickRunnable, CaptivePortalPolicy.TICK_MS)
            }
        } else {
            if (captiveCustomTabActive && packageName == captivePortalPkg) {
                captiveLastActivityAt = now
                return
            }
            // H-6: en Android 12+, CaptivePortalLoginActivity puede derivar el login Wi-Fi a un
            // Chrome Custom Tab. Si acabamos de ver el portal y el Wi-Fi sigue sin validar o en
            // estado cautivo, mantener viva la sesión de CaptivePortalPolicy sobre ese Custom Tab.
            if ((isBrowserPackage(packageName) || WEBVIEW_PROVIDER_PACKAGES.contains(packageName)) &&
                (captiveOpenedAt != 0L || (lastCaptivePortalSeenAt != 0L && now - lastCaptivePortalSeenAt <= 6_000L)) &&
                isWifiCaptiveOrUnvalidated()
            ) {
                captiveCustomTabActive = true
                captivePortalPkg = packageName
                captiveLastActivityAt = now
                if (captiveOpenedAt == 0L) {
                    captiveOpenedAt = now
                    captiveValidatedAt = 0L
                    captiveBounceInProgress = false
                    if (flags().captivePortalCoverImages) {
                        setScrollEventsEnabled(true)
                    }
                    mainHandler.removeCallbacks(captiveTickRunnable)
                    mainHandler.postDelayed(captiveTickRunnable, CaptivePortalPolicy.TICK_MS)
                }
                Log.i(TAG, "Portal cautivo en Custom Tab ($packageName): manteniendo vigilancia de CaptivePortalPolicy")
                return
            }
            if (captiveOpenedAt != 0L && !isSystemOrInputPackage(packageName)) {
                // Si el portal cautivo sigue abierto en pantalla dividida, mantener la sesión y su cobertura.
                if (!hasActiveCaptivePortalWindow()) {
                    finishCaptivePortalSession()
                }
            }
        }
    }

    private fun finishCaptivePortalSession() {
        val abierta = if (captiveOpenedAt == 0L) 0L else SystemClock.elapsedRealtime() - captiveOpenedAt
        captiveOpenedAt = 0L
        captivePortalPkg = null
        captiveCustomTabActive = false
        captiveLastActivityAt = 0L
        captiveValidatedAt = 0L
        captiveBounceInProgress = false
        if (!PlayStoreSurgicalManager.shouldMonitorOverlay(applicationContext)) {
            setScrollEventsEnabled(false)
        }
        mainHandler.removeCallbacks(captiveTickRunnable)
        if (::overlayManager.isInitialized && overlayManager.hasRegions("captive:")) {
            overlayManager.clearStaleRegions("captive:", emptySet())
        }
        if (abierta <= 0L) return
        try {
            val p = mdmPrefs
            p.edit()
                .putLong("captive_portal_total_ms", p.getLong("captive_portal_total_ms", 0L) + abierta)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo anotar el tiempo del portal: ${e.message}")
        }
    }

    private fun closeCaptivePortal(motivo: String) {
        if (captiveBounceInProgress) return
        captiveBounceInProgress = true
        Log.w(TAG, "🚫 Cerrando la ventana del portal cautivo: $motivo.")
        Layer3Audit.anotar(
            applicationContext, "portal-cautivo", "(ventana de inicio de sesión de red)",
            null, motivo, true
        )
        // Visibilidad (8/9): un cierre forzado es la forma que tiene este guard de
        // dejar a alguien sin poder conectarse. Si el contador sube en un equipo, hay
        // que ir a mirar POR QUÉ antes de que el usuario lo reporte desde un aeropuerto.
        try {
            val p = mdmPrefs
            p.edit()
                .putInt("captive_portal_forced_closes", p.getInt("captive_portal_forced_closes", 0) + 1)
                .putString("captive_portal_last_close_reason", motivo)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo anotar el cierre forzado del portal: ${e.message}")
        }
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.captiveToast") {
                Toast.makeText(
                    applicationContext,
                    "🚫 Ventana de la red cerrada por LockSuite: $motivo",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        performGlobalAction(GLOBAL_ACTION_HOME)
        finishCaptivePortalSession()
    }

    /**
     * ¿La red Wi-Fi ya está validada (o sea, el login del portal funcionó)?
     *
     * Se recorren las redes y se descartan las de transporte VPN. **No se usa
     * `cm.activeNetwork` a secas, a propósito:** con la VPN levantada eso devuelve la
     * red del propio túnel, que es exactamente la trampa que causó la causa 1 de B.18
     * (el resolutor terminaba siendo `fd00::1` y todo daba timeout). La señal buena
     * son dos banderas del sistema sobre la red física: VALIDATED puesta y
     * CAPTIVE_PORTAL sacada.
     */
    private fun isNetworkValidated(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                val validada = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                )
                val siguePortal = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                )
                if (validada && !siguePortal) return true
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar el estado de la red: ${e.message}")
            false
        }
    }

    /** H-6: ¿Hay una red Wi-Fi física marcada como portal cautivo o aún no validada? */
    private fun isWifiCaptiveOrUnvalidated(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                val validada = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
                )
                val portal = caps.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                )
                if (portal || !validada) return true
            }
            false
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar si Wi-Fi tiene portal cautivo: ${e.message}")
            false
        }
    }

    private fun handleSettingsAntiEvasion(pkg: String = SETTINGS_PKG) {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs < settingsAntiEvasionBackoffUntil) return
        val match = findWindowRootForPackages(setOf(pkg, SETTINGS_PKG)) ?: return
        val root = match.first
        val isFocused = match.second
        val result = SettingsScanResult()
        try {
            nodeBudget = MAX_NODES_PER_SCAN
            scanSettingsNode(root, 0, result)
        } finally {
            root.recycle()
        }

        if (result.inLockSuite && result.dangerous) {
            settingsAntiEvasionBackoffUntil = nowMs + 1_500L
            Layer3Audit.anotar(
                applicationContext, "anti-evasion", SETTINGS_PKG, null,
                "pantalla de Ajustes sobre LockSuite con una acción peligrosa a la vista", true
            )
            performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
            Toast.makeText(this, "Acción denegada por políticas de seguridad de LockSuite MDM", Toast.LENGTH_LONG).show()
            val loginIntent = Intent(this, com.ejemplo.locksuite.ui.auth.LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(loginIntent)
        }
    }

    private fun scanSettingsNode(node: AccessibilityNodeInfo, depth: Int, out: SettingsScanResult) {
        if (out.done || depth > MAX_TREE_DEPTH) return
        if (nodeBudget-- <= 0) return

        val text = node.text?.let { foldAccents(it) }
        val desc = node.contentDescription?.let { foldAccents(it) }

        if (text != null || desc != null) {
            if (!out.inLockSuite) {
                out.inLockSuite = lockSuiteSettingsMarkers.any {
                    (text != null && text.contains(it)) || (desc != null && desc.contains(it))
                }
            }
            if (!out.dangerous) {
                out.dangerous = dangerousSettingsActions.any {
                    (text != null && text.contains(it)) || (desc != null && desc.contains(it))
                }
            }
            if (out.done) return
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = childOf(node, i) ?: continue
            try {
                scanSettingsNode(child, depth + 1, out)
            } finally {
                child.recycle()
            }
            if (out.done) return
        }
    }

    // ──────────────────────────────────────────────
    // Interceptor del marcador (códigos secretos)
    // ──────────────────────────────────────────────
    private var lastDialerScanAt = 0L
    private val dialerTrailingScanRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.dialerTrailingScan") {
            if (!cachedScreenInteractive) return@guard
            val root = try { frontRoot() } catch (_: Exception) { null } ?: return@guard
            val pkg = try { root.packageName?.toString() ?: "" } finally { root.recycle() }
            if (isDialerLikePackage(pkg)) {
                lastDialerScanAt = SystemClock.elapsedRealtime()
                handleDialerInterceptNow()
            }
        }
    }

    private fun handleDialerIntercept(eventType: Int) {
        val now = SystemClock.elapsedRealtime()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            now - lastDialerScanAt >= DIALER_SCAN_MIN_MS
        ) {
            mainHandler.removeCallbacks(dialerTrailingScanRunnable)
            lastDialerScanAt = now
            handleDialerInterceptNow()
        } else {
            mainHandler.removeCallbacks(dialerTrailingScanRunnable)
            mainHandler.postDelayed(
                dialerTrailingScanRunnable,
                (DIALER_SCAN_MIN_MS - (now - lastDialerScanAt)).coerceAtLeast(1L)
            )
        }
    }

    private fun handleDialerInterceptNow() {
        val root = frontRoot() ?: return
        // 27/9/2026 (batería): UN recorrido para los dos códigos y sin pasar cada texto a
        // minúscula. Antes eran dos recorridos completos por evento, y esto corre en cada
        // evento de la pantalla de llamada (el cronómetro cambia una vez por segundo). Mismo
        // resultado, probado contra la versión vieja: ver mdm/DialerCodeScan.kt.
        val resultado = try {
            com.ejemplo.locksuite.mdm.DialerCodeScan.buscar(
                root,
                maxProfundidad = MAX_TREE_DEPTH,
                maxNodos = MAX_NODES_PER_SCAN,
                cantidadHijos = { it.childCount },
                hijo = { nodo, i -> childOf(nodo, i) },
                soltar = { it.recycle() },
                texto = { it.text },
                descripcion = { it.contentDescription }
            )
        } finally {
            root.recycle()
        }
        val isOpenCode = resultado == com.ejemplo.locksuite.mdm.DialerCodeScan.Resultado.ABRIR
        val isEmergencyCode = resultado == com.ejemplo.locksuite.mdm.DialerCodeScan.Resultado.EMERGENCIA

        if (isOpenCode) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intent = Intent(this, com.ejemplo.locksuite.ui.auth.LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(intent)
        } else if (isEmergencyCode) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intent = Intent(this, com.ejemplo.locksuite.ui.emergency.EmergencyActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(intent)
        }
    }

    private fun Int.toEventName(): String = when (this) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED   -> "STATE_CHANGED"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "CONTENT_CHANGED"
        AccessibilityEvent.TYPE_VIEW_SCROLLED          -> "SCROLLED"
        AccessibilityEvent.TYPE_VIEW_SELECTED          -> "VIEW_SELECTED"
        else -> "OTHER($this)"
    }

    private var lastWaWindowClassName: String? = null
    private var lastWaPkgName: String = PKG_WHATSAPP
    private var waBackoffUntil = 0L
    private var waFailedBounces = 0
    private var lastWaRedirectAt = 0L
    private val waTempRect = Rect()

    private class WaTreeScanState(val rootHeight: Int) {
        val viewIds = HashSet<String>(32)
        val tabs = ArrayList<com.ejemplo.locksuite.mdm.WhatsAppPolicy.TabCandidate>(6)
        var conversationSubtitle: String? = null
        var remainingBudget = 220
    }

    private fun handleWhatsAppBlocking(
        eventType: Int,
        event: AccessibilityEvent,
        pkg: String,
        blockStatus: Boolean,
        blockChannels: Boolean,
        blockMediaBalanced: Boolean = false
    ) {
        lastWaPkgName = pkg
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val eventCls = event.className?.toString()
            if (!eventCls.isNullOrBlank() && eventCls.startsWith("com.whatsapp", ignoreCase = true)) {
                lastWaWindowClassName = eventCls
            }
            val effectiveCls = eventCls?.takeIf { it.startsWith("com.whatsapp", ignoreCase = true) }
                ?: lastWaWindowClassName

            // Paso 1 (costo cero): decisión rápida por nombre de Activity sin recorrer el árbol.
            val actCat = com.ejemplo.locksuite.mdm.WhatsAppPolicy.classifyActivity(effectiveCls)
            when (actCat) {
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.ActivityCategory.SAFE -> {
                    if (blockMediaBalanced) {
                        scanWhatsAppTree(blockStatus, blockChannels, pkg, effectiveCls, blockMediaBalanced = true)
                    }
                    return
                }
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.ActivityCategory.STATUS -> {
                    if (blockStatus) {
                        triggerWhatsAppBlock(
                            pkg, effectiveCls,
                            com.ejemplo.locksuite.mdm.WhatsAppPolicy.Decision(
                                com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_STATUS,
                                "activity:status"
                            ),
                            isFocused = isPackageWindowFocused(pkg)
                        )
                        return
                    }
                }
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.ActivityCategory.CHANNEL -> {
                    if (blockChannels) {
                        triggerWhatsAppBlock(
                            pkg, effectiveCls,
                            com.ejemplo.locksuite.mdm.WhatsAppPolicy.Decision(
                                com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL,
                                "activity:channel"
                            ),
                            isFocused = isPackageWindowFocused(pkg)
                        )
                        return
                    }
                }
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.ActivityCategory.CHANNEL_STATUS -> {
                    if (blockChannels || blockStatus) {
                        val action = if (blockChannels) {
                            com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL
                        } else {
                            com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_STATUS
                        }
                        triggerWhatsAppBlock(
                            pkg, effectiveCls,
                            com.ejemplo.locksuite.mdm.WhatsAppPolicy.Decision(action, "activity:channel_status"),
                            isFocused = isPackageWindowFocused(pkg)
                        )
                        return
                    }
                }
                else -> Unit
            }

            // Paso 2: evaluación estructural acotada (Novedades, Canales en Conversation, visores de video/GIF).
            scanWhatsAppTree(blockStatus, blockChannels, pkg, effectiveCls, blockMediaBalanced)
            return
        }

        if (eventType == AccessibilityEvent.TYPE_VIEW_SELECTED) {
            scanWhatsAppTree(blockStatus, blockChannels, pkg, lastWaWindowClassName, blockMediaBalanced)
            return
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            postCoalesced(whatsappScanRunnable, whatsappScanDelay)
        }
    }

    private fun scanWhatsAppTree(
        blockStatus: Boolean,
        blockChannels: Boolean,
        pkg: String,
        activityClass: String?,
        blockMediaBalanced: Boolean = false
    ) {
        val isSafeForStatusOrChannel = com.ejemplo.locksuite.mdm.WhatsAppPolicy.classifyActivity(activityClass) ==
            com.ejemplo.locksuite.mdm.WhatsAppPolicy.ActivityCategory.SAFE
        if (isSafeForStatusOrChannel && !blockMediaBalanced) {
            return
        }

        val match = findWindowRootForPackages(setOf(PKG_WHATSAPP, PKG_WHATSAPP_BUSINESS)) ?: return
        val root = match.first
        val isFocused = match.second
        try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg != PKG_WHATSAPP && rootPkg != PKG_WHATSAPP_BUSINESS) return

            val snapshot = buildWhatsAppSnapshot(root, activityClass)
            if (blockMediaBalanced &&
                com.ejemplo.locksuite.mdm.WhatsAppMediaPolicy.isBlockedVideoOrGifScreen(activityClass, snapshot.viewIds)
            ) {
                triggerWhatsAppMediaBounce(rootPkg, activityClass, isFocused)
                return
            }
            if (isSafeForStatusOrChannel) return

            val decision = com.ejemplo.locksuite.mdm.WhatsAppPolicy.evaluate(
                snapshot, blockStatus, blockChannels
            )
            when (decision.action) {
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.ALLOW -> {
                    waFailedBounces = 0
                }
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.REDIRECT_TO_CHATS -> {
                    redirectAwayFromUpdatesTab(root, rootPkg, decision.reason, isFocused)
                }
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_STATUS,
                com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL -> {
                    triggerWhatsAppBlock(rootPkg, activityClass, decision, isFocused)
                }
            }
        } finally {
            root.recycle()
        }
    }

    private fun buildWhatsAppSnapshot(
        root: AccessibilityNodeInfo,
        activityClass: String?
    ): com.ejemplo.locksuite.mdm.WhatsAppPolicy.ScreenSnapshot {
        root.getBoundsInScreen(waTempRect)
        val rootHeight = if (waTempRect.height() > 0) waTempRect.height() else resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val state = WaTreeScanState(rootHeight)
        collectWhatsAppNode(root, 0, inNavChrome = false, insideList = false, inSelectedNavTab = false, state = state)
        return com.ejemplo.locksuite.mdm.WhatsAppPolicy.ScreenSnapshot(
            activityClass = activityClass,
            viewIds = state.viewIds,
            tabs = state.tabs,
            conversationSubtitle = state.conversationSubtitle
        )
    }

    private fun collectWhatsAppNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        inNavChrome: Boolean,
        insideList: Boolean,
        inSelectedNavTab: Boolean,
        state: WaTreeScanState
    ) {
        if (depth > 18 || state.remainingBudget-- <= 0) return
        if (depth > 0 && !node.isVisibleToUser) return

        val shortId = com.ejemplo.locksuite.mdm.WhatsAppPolicy.normalizeViewId(node.viewIdResourceName)
        if (shortId.isNotEmpty() && state.viewIds.size < 64) {
            state.viewIds.add(shortId)
        }

        if (shortId == com.ejemplo.locksuite.mdm.WhatsAppPolicy.ID_CONVERSATION_SUBTITLE_RAW &&
            state.conversationSubtitle == null
        ) {
            val sub = node.text?.toString()?.trim()
            if (!sub.isNullOrEmpty()) state.conversationSubtitle = sub
        }

        // Una vez dentro de un ítem del feed (RecyclerView/ListView), recolectar su ID directo
        // y cortar el descenso profundo para no quemar el presupuesto de 220 nodos en filas de chat/estados.
        if (insideList) return

        val cls = node.className?.toString() ?: ""
        val isFeedListNode = cls.endsWith("RecyclerView") ||
            cls.endsWith("ListView") ||
            (node.isScrollable && (shortId == "list" ||
                shortId == com.ejemplo.locksuite.mdm.WhatsAppPolicy.normalizeViewId("updates_list")))
        val nowInsideList = isFeedListNode

        val isNavContainer = shortId in com.ejemplo.locksuite.mdm.WhatsAppPolicy.NAV_CONTAINER_IDS ||
            shortId.startsWith("tabbarbutton_") ||
            shortId.startsWith("navigation_bar_item_")
        val nowInNav = inNavChrome || (!nowInsideList && isNavContainer)

        var nowSelectedNavTab = inSelectedNavTab && nowInNav
        if (!nowInsideList && state.tabs.size < 16) {
            val selected = node.isSelected
            val labelText = node.text?.toString()?.trim().orEmpty()
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (nowInNav) {
                if (selected) nowSelectedNavTab = true
                if (selected || shortId.startsWith("tabbarbutton_") || (nowSelectedNavTab && labelText.isNotEmpty())) {
                    state.tabs.add(
                        com.ejemplo.locksuite.mdm.WhatsAppPolicy.TabCandidate(
                            viewId = shortId,
                            label = labelText,
                            isSelected = selected || nowSelectedNavTab,
                            inNavChrome = true
                        )
                    )
                }
            } else if (selected) {
                node.getBoundsInScreen(waTempRect)
                val inChromeBand = !waTempRect.isEmpty && (
                    waTempRect.bottom >= (state.rootHeight * 0.84f).toInt() ||
                        waTempRect.top <= (state.rootHeight * 0.20f).toInt()
                    )
                if (inChromeBand) {
                    nowSelectedNavTab = true
                    if (labelText.isNotEmpty()) {
                        state.tabs.add(
                            com.ejemplo.locksuite.mdm.WhatsAppPolicy.TabCandidate(
                                viewId = shortId,
                                label = labelText,
                                isSelected = true,
                                inNavChrome = true
                            )
                        )
                    }
                }
            }
        }

        val childCount = node.childCount
        val limit = if (isFeedListNode) minOf(childCount, 12) else childCount
        for (i in 0 until limit) {
            if (state.remainingBudget <= 0) return
            val child = childOf(node, i) ?: continue
            try {
                collectWhatsAppNode(child, depth + 1, nowInNav, nowInsideList, nowSelectedNavTab, state)
            } finally {
                child.recycle()
            }
        }
    }

    private fun clickNodeOrClickableParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var depth = 0
        while (current != null && depth < 5) {
            val parent = parentOf(current)
            var clicked = false
            if (current.isClickable) {
                clicked = act(current, AccessibilityNodeInfo.ACTION_CLICK)
            }
            current.recycle()
            if (clicked) {
                parent?.recycle()
                return true
            }
            current = parent
            depth++
        }
        current?.recycle()
        return false
    }

    private fun findChatsButtonInNav(node: AccessibilityNodeInfo, depth: Int, inNav: Boolean, insideList: Boolean): AccessibilityNodeInfo? {
        if (depth > 14 || nodeBudget-- <= 0) return null
        val shortId = com.ejemplo.locksuite.mdm.WhatsAppPolicy.normalizeViewId(node.viewIdResourceName)
        val cls = node.className?.toString() ?: ""
        val nowList = insideList || cls.endsWith("RecyclerView") || cls.endsWith("ListView")
        if (nowList) return null

        val nowNav = inNav ||
            shortId in com.ejemplo.locksuite.mdm.WhatsAppPolicy.NAV_CONTAINER_IDS ||
            shortId.startsWith("tabbarbutton_") ||
            shortId.startsWith("navigation_bar_item_")

        if (nowNav) {
            val label = node.text?.toString() ?: node.contentDescription?.toString()
            if (com.ejemplo.locksuite.mdm.WhatsAppPolicy.isChatsTabLabel(label)) {
                return AccessibilityNodeInfo.obtain(node)
            }
        }

        val count = node.childCount
        for (i in 0 until count) {
            if (nodeBudget <= 0) return null
            val child = childOf(node, i) ?: continue
            val hit = try {
                findChatsButtonInNav(child, depth + 1, nowNav, nowList)
            } finally {
                child.recycle()
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun redirectAwayFromUpdatesTab(
        root: AccessibilityNodeInfo,
        pkg: String,
        reason: String,
        isFocused: Boolean = true
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWaRedirectAt < 500L) return
        lastWaRedirectAt = now

        Layer3Audit.anotar(
            applicationContext, "whatsapp", pkg, "Novedades",
            "pestaña Novedades restringida ($reason)", true
        )

        var chatsNode: AccessibilityNodeInfo? = null
        val byId = try {
            ask(root.windowId, emptyList()) {
                root.findAccessibilityNodeInfosByViewId("$pkg:id/${com.ejemplo.locksuite.mdm.WhatsAppPolicy.ID_TAB_CHATS_RAW}")
            }
        } catch (_: Exception) {
            emptyList()
        }
        for (n in byId) {
            if (chatsNode == null) chatsNode = n else n.recycle()
        }
        if (chatsNode == null) {
            nodeBudget = 180
            chatsNode = findChatsButtonInNav(root, 0, inNav = false, insideList = false)
        }

        val clickOk = clickNodeOrClickableParent(chatsNode)
        if (!clickOk) {
            performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
        }
    }

    private fun triggerWhatsAppBlock(
        pkg: String,
        activityClass: String?,
        decision: com.ejemplo.locksuite.mdm.WhatsAppPolicy.Decision,
        isFocused: Boolean = true
    ) {
        val now = SystemClock.elapsedRealtime()
        if (waBlockInProgress || now < waBackoffUntil) return
        waBlockInProgress = true

        val tipoLabel = when (decision.action) {
            com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL -> "Canal"
            else -> "Estado"
        }
        val detail = activityClass?.substringAfterLast('.')?.takeIf { it.isNotEmpty() } ?: tipoLabel
        Layer3Audit.anotar(
            applicationContext, "whatsapp", pkg, detail,
            "sección restringida de WhatsApp ($tipoLabel · ${decision.reason})", true
        )
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.waToast") {
                Toast.makeText(applicationContext, "$tipoLabel bloqueado por políticas del MDM", Toast.LENGTH_SHORT).show()
            }
        }
        if (!isFocused) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            waFailedBounces = 0
            waBackoffUntil = now + 2_500L
            waBlockInProgress = false
            return
        }
        lastWaWindowClassName = null
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.waPostBack") {
                    val f = flags()
                    val postMatch = findWindowRootForPackages(setOf(PKG_WHATSAPP, PKG_WHATSAPP_BUSINESS))
                    var postFocused = true
                    val stillBlocked = if (postMatch == null) {
                        false
                    } else {
                        val currentRoot = postMatch.first
                        postFocused = postMatch.second
                        try {
                            val currentPkg = currentRoot.packageName?.toString() ?: ""
                            if (currentPkg != PKG_WHATSAPP && currentPkg != PKG_WHATSAPP_BUSINESS) {
                                false
                            } else {
                                val currentCls = lastWaWindowClassName
                                val snap = buildWhatsAppSnapshot(currentRoot, currentCls)
                                val postDec = com.ejemplo.locksuite.mdm.WhatsAppPolicy.evaluate(
                                    snap, f.waStatus, f.waChannels
                                )
                                postDec.action == com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_STATUS ||
                                    postDec.action == com.ejemplo.locksuite.mdm.WhatsAppPolicy.Action.BLOCK_CHANNEL
                            }
                        } finally {
                            currentRoot.recycle()
                        }
                    }

                    if (stillBlocked) {
                        waFailedBounces++
                        if (!postFocused || waFailedBounces >= 2) {
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            waFailedBounces = 0
                            waBackoffUntil = SystemClock.elapsedRealtime() + 2_500L
                        } else if (waFailedBounces == 1) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        waFailedBounces = 0
                    }
                }
            } finally {
                waBlockInProgress = false
            }
        }, 500)
    }

    // ──────────────────────────────────────────────
    // Bloqueo de Asistente / Gemini / Circle to Search (B.163-A)
    // ──────────────────────────────────────────────
    private var lastAssistantBounceAt = 0L

    private fun triggerAssistantBounce(pkg: String, cls: String?): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAssistantBounceAt < 700L) return true
        lastAssistantBounceAt = now
        val detail = cls?.substringAfterLast('.')?.takeIf { it.isNotEmpty() } ?: "overlay"
        Layer3Audit.anotar(
            applicationContext, "assistant", pkg, detail,
            "Asistente / Gemini / Circle to Search bloqueado por políticas del MDM", true
        )
        performGlobalAction(GLOBAL_ACTION_BACK)
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.assistantToast") {
                Toast.makeText(applicationContext, "Asistente bloqueado por políticas del MDM", Toast.LENGTH_SHORT).show()
            }
        }
        return true
    }

    // ──────────────────────────────────────────────
    // Bloqueo de video/GIF en WhatsApp Media equilibrado (B.163-B)
    // ──────────────────────────────────────────────
    private var lastWaMediaBounceAt = 0L

    private fun triggerWhatsAppMediaBounce(pkg: String, activityClass: String?, isFocused: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWaMediaBounceAt < 700L) return
        lastWaMediaBounceAt = now
        val detail = activityClass?.substringAfterLast('.')?.takeIf { it.isNotEmpty() } ?: "MediaView"
        Layer3Audit.anotar(
            applicationContext, "whatsapp_media", pkg, detail,
            "visor de video/GIF bloqueado (WhatsApp Media equilibrado)", true
        )
        performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.waMediaToast") {
                Toast.makeText(applicationContext, "Video/GIF de WhatsApp bloqueado por políticas del MDM", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ──────────────────────────────────────────────
    // Bloqueo de Clips / Mercado Play en Mercado Libre (B.163-C)
    // ──────────────────────────────────────────────
    private var mlClipsBackoffUntil = 0L
    private var lastMlWindowClass: String? = null

    private val mlClipsScanRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.mlClipsScan") {
            mlClipsScanDelay.reset()
            if (flags().mlClipsBlocked) {
                scanForMercadoLibreClips()
            }
        }
    }

    private fun handleMercadoLibreBlocking(eventType: Int) {
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SELECTED
        ) {
            cancelCoalesced(mlClipsScanRunnable, mlClipsScanDelay)
            scanForMercadoLibreClips()
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            postCoalesced(mlClipsScanRunnable, mlClipsScanDelay)
        }
    }

    private fun scanForMercadoLibreClips() {
        val now = SystemClock.elapsedRealtime()
        if (now < mlClipsBackoffUntil) return
        val pkg = com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.PKG_MERCADOLIBRE
        val match = findWindowRootForPackages(setOf(pkg)) ?: return
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg == pkg) buildMercadoLibreRetrato(root) else null
        } finally {
            root.recycle()
        } ?: return

        if (com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.evaluar(retrato) ==
            com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.Veredicto.CLIPS_O_PLAY
        ) {
            mlClipsBackoffUntil = now + 900L
            val motivo = com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.motivo(retrato)
            Layer3Audit.anotar(
                applicationContext, "mercadolibre", pkg,
                lastMlWindowClass?.substringAfterLast('.') ?: "MercadoLibre",
                "Clips / Mercado Play bloqueado ($motivo)", true
            )
            performGlobalAction(if (isFocused) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
            mainHandler.post {
                com.ejemplo.locksuite.util.Safe.guard("a11y.mlClipsToast") {
                    Toast.makeText(applicationContext, "Clips / Mercado Play bloqueado por políticas del MDM", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun buildMercadoLibreRetrato(root: AccessibilityNodeInfo): com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.Retrato {
        val ids = ArrayList<String>(24)
        val textos = ArrayList<String>(24)
        val tabs = ArrayList<com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.TabCandidate>(6)
        var hayEditable = false
        var budget = 160
        val rootRect = Rect()
        root.getBoundsInScreen(rootRect)
        val rootHeight = if (rootRect.height() > 0) rootRect.height() else resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val tmpRect = Rect()

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 14 || budget-- <= 0) return
            if (depth > 0 && !node.isVisibleToUser) return
            if (node.isEditable) hayEditable = true
            node.viewIdResourceName?.takeIf { it.isNotBlank() }?.let { if (ids.size < 48) ids.add(it) }
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = txt.ifEmpty { desc }
            if (label.isNotEmpty() && label.length <= com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.MAX_CARACTERES_TITULO && textos.size < 48) {
                textos.add(label)
            }
            if (node.isSelected && label.isNotEmpty() && tabs.size < 12) {
                node.getBoundsInScreen(tmpRect)
                val inBottomNav = !tmpRect.isEmpty && tmpRect.bottom >= (rootHeight * 0.84f).toInt()
                tabs.add(com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.TabCandidate(label, true, inBottomNav))
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (budget <= 0) return
                val child = childOf(node, i) ?: continue
                try {
                    walk(child, depth + 1)
                } finally {
                    child.recycle()
                }
            }
        }
        walk(root, 0)
        return com.ejemplo.locksuite.mdm.MercadoLibreClipsPolicy.Retrato(
            activityClass = lastMlWindowClass,
            idsDeVista = ids,
            textosCortos = textos,
            tabs = tabs,
            hayCampoEditable = hayEditable
        )
    }

    // ──────────────────────────────────────────────
    // Bloqueo de Ofertas en Mercado Pago
    // ──────────────────────────────────────────────
    private val mercadoPagoScanRunnable = Runnable {
        // 7/11/2026 (B.112): hilo principal; una excepción acá mataba el proceso con el servicio enlazado.
        com.ejemplo.locksuite.util.Safe.guard("a11y.mercadoPagoScan") {
            mercadoPagoScanDelay.reset()
            if (flags().mpOffers) {
                scanForMercadoPagoOffers()
            }
        }
    }

    private var mpFailedBounces = 0
    private var mpBackoffUntil = 0L

    private fun mpTargetPackages(): Set<String> =
        if (getOriginApp() == PKG_MERCADOPAGO) setOf(PKG_MERCADOPAGO) + WEBVIEW_PROVIDER_PACKAGES
        else setOf(PKG_MERCADOPAGO)

    private fun handleMercadoPagoBlocking(eventType: Int) {
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SELECTED) {
            cancelCoalesced(mercadoPagoScanRunnable, mercadoPagoScanDelay)
            scanForMercadoPagoOffers()
        }

        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            postCoalesced(mercadoPagoScanRunnable, mercadoPagoScanDelay)
        }
    }

    private fun scanForMercadoPagoOffers() {
        val now = SystemClock.elapsedRealtime()
        if (mpBlockInProgress || now < mpBackoffUntil) return
        val match = findWindowRootForPackages(mpTargetPackages()) ?: return
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg == PKG_MERCADOPAGO ||
                (WEBVIEW_PROVIDER_PACKAGES.contains(rootPkg) && getOriginApp() == PKG_MERCADOPAGO)
            ) {
                buildMpRetrato(root)
            } else {
                null
            }
        } finally {
            root.recycle()
        } ?: return

        val veredicto = MercadoPagoOffersPolicy.evaluar(retrato)
        anotarMpSiCambio(retrato, veredicto)

        if (veredicto == MercadoPagoOffersPolicy.Veredicto.OFERTAS) {
            triggerMercadoPagoBlock(MercadoPagoOffersPolicy.motivo(retrato), isFocused)
        }
    }

    /**
     * Arma el retrato de la pantalla en UN recorrido y deja la decisión en
     * `MercadoPagoOffersPolicy` (función pura, con banco de pruebas).
     *
     * Lo que este recorrido hace distinto de la versión anterior, y es el arreglo del
     * sobre-bloqueo del 16/9:
     *
     *  • **Solo junta textos CORTOS.** Un título de sección entra en un renglón; la
     *    respuesta del asistente, la descripción de un movimiento o la letra chica de
     *    una promoción, no. Antes cualquier nodo de texto contaba igual, así que una
     *    frase del asistente que nombrara un descuento valía lo mismo que el título
     *    "Ofertas y descuentos". Los textos largos no se guardan: solo se levanta la
     *    bandera `hayTextoLargo` para la auditoría. Eso además **achica** el trabajo
     *    del camino caliente en vez de agrandarlo.
     *  • **Anota si hay un campo editable.** Es el veto estructural que arregla el
     *    asistente sin depender de qué conteste (regla de B.19 punto 3).
     *
     * Topes: los mismos `MAX_TREE_DEPTH` / `MAX_NODES_PER_SCAN` que el resto de los
     * recorridos del archivo, más un tope propio de cadenas para que una pantalla con
     * doscientos nodos de texto no arme doscientas cadenas en el hilo principal.
     */
    private fun buildMpRetrato(root: AccessibilityNodeInfo): MercadoPagoOffersPolicy.Retrato {
        val estado = MpRetratoState()
        nodeBudget = MAX_NODES_PER_SCAN
        scanMercadoPagoNode(root, 0, estado)
        return MercadoPagoOffersPolicy.Retrato(
            idsDeVista = estado.ids,
            textosCortos = estado.textos,
            hayTextoLargo = estado.hayTextoLargo,
            hayCampoEditable = estado.hayCampoEditable,
            esPantallaWeb = estado.esPantallaWeb
        )
    }

    private class MpRetratoState {
        val ids = ArrayList<String>(MAX_MP_CADENAS)
        val textos = ArrayList<String>(MAX_MP_CADENAS)
        var hayTextoLargo = false
        var hayCampoEditable = false
        var esPantallaWeb = false
    }

    private fun scanMercadoPagoNode(node: AccessibilityNodeInfo, depth: Int, estado: MpRetratoState) {
        if (depth > MAX_TREE_DEPTH) return
        if (nodeBudget-- <= 0) return
        if (depth > 0 && !node.isVisibleToUser) return

        val className = node.className?.toString()
        if (className != null &&
            (className.contains("WebkitPageActivity", ignoreCase = true) ||
             className.contains("mlwebkit", ignoreCase = true))) {
            // ⚠️ Esto ya NO baja ningún umbral. Era la causa del sobre-bloqueo: casi
            // toda Mercado Pago es una pantalla web, así que "pantalla web + una
            // palabra débil" no era una red de seguridad, era la regla principal.
            // Queda solo como dato para la auditoría del panel.
            estado.esPantallaWeb = true
        }

        if (!estado.hayCampoEditable && node.isEditable) estado.hayCampoEditable = true

        val viewId = node.viewIdResourceName
        if (viewId != null && estado.ids.size < MAX_MP_CADENAS) {
            estado.ids.add(viewId.lowercase())
        }

        val rawText = node.text
        if (rawText != null && rawText.isNotEmpty()) agregarTextoMp(rawText, estado)
        val rawDesc = node.contentDescription
        if (rawDesc != null && rawDesc.isNotEmpty()) agregarTextoMp(rawDesc, estado)

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = childOf(node, i) ?: continue
            try {
                scanMercadoPagoNode(child, depth + 1, estado)
            } finally {
                child.recycle()
            }
        }
    }

    private fun agregarTextoMp(cs: CharSequence, estado: MpRetratoState) {
        // El corte por longitud se hace ANTES de plegar acentos: plegar cuesta una
        // asignación por cadena y no hace falta sobre algo que se va a descartar.
        if (cs.length > MercadoPagoOffersPolicy.MAX_CARACTERES_TITULO) {
            estado.hayTextoLargo = true
            return
        }
        if (estado.textos.size >= MAX_MP_CADENAS) return
        estado.textos.add(MercadoPagoOffersPolicy.plegarAcentos(cs))
    }

    /**
     * Publica al panel qué decidió la política y por qué — bloquee o no.
     *
     * **Es la pieza que faltaba y la razón por la que este reporte costó una sesión
     * entera.** Hasta hoy, "Mercado Pago me saca de una pantalla" no se podía
     * diagnosticar desde el panel: había que adivinar qué palabra la había disparado.
     * Ahora el motivo exacto (la frase, el id de vista o las dos palabras) queda
     * escrito, y agregar o sacar una entrada de las listas deja de ser una discusión.
     *
     * Solo se escribe cuando el motivo CAMBIA: `scanForMercadoPagoOffers()` puede
     * correr cada 350 ms, y escribir preferencias a ese ritmo sería justo la clase de
     * costo por evento que B.13 sacó de este archivo.
     */
    private var mpUltimoMotivo: String? = null

    private fun anotarMpSiCambio(
        retrato: MercadoPagoOffersPolicy.Retrato,
        veredicto: MercadoPagoOffersPolicy.Veredicto
    ) {
        val motivo = MercadoPagoOffersPolicy.motivo(retrato)
        if (motivo == mpUltimoMotivo) return
        mpUltimoMotivo = motivo
        val bloquea = veredicto == MercadoPagoOffersPolicy.Veredicto.OFERTAS
        Layer3Audit.anotar(
            applicationContext,
            origen = "mp-ofertas",
            paquete = PKG_MERCADOPAGO,
            detalle = if (retrato.esPantallaWeb) "pantalla web" else "pantalla nativa",
            motivo = motivo,
            bloqueado = bloquea
        )
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Helpers de texto.
    //
    // 16/9/2026: la implementación canónica se mudó a `MercadoPagoOffersPolicy`, que
    // es puro y tiene banco de pruebas. Acá quedan dos delegaciones de una línea
    // porque el resto del archivo (pestañas de WhatsApp, rebote del menú de
    // Accesibilidad) las usa. **Dos copias del mismo algoritmo es exactamente lo que
    // causó la causa 1 de B.18** (faltaba `fd00::1` en una de las dos listas de
    // exclusión del túnel) — por eso se delega en vez de duplicar.
    // ──────────────────────────────────────────────────────────────────────────

    /** Coincidencia por palabra completa. Ver `MercadoPagoOffersPolicy`. */
    private fun containsWholeWord(haystack: String, word: String): Boolean =
        MercadoPagoOffersPolicy.contienePalabraCompleta(haystack, word)

    /** Minúsculas sin tildes, en un solo recorrido. Ver `MercadoPagoOffersPolicy`. */
    private fun foldAccents(cs: CharSequence): String =
        MercadoPagoOffersPolicy.plegarAcentos(cs)

    /**
     * Rebote de la sección de ofertas.
     *
     * Antes esto era un GLOBAL_ACTION_BACK a ciegas: no se verificaba si había servido,
     * y como el escaneo vuelve a los 350 ms, si el "atrás" no salía de la sección se
     * encadenaban rebotes hasta sacar al usuario de Mercado Pago por completo. Ahora:
     * un "atrás", se verifica, un segundo intento, y recién entonces HOME — más una
     * pausa de MP_BACKOFF_MS para que no quede girando.
     */
    private fun triggerMercadoPagoBlock(motivo: String, isFocused: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (mpBlockInProgress || now < mpBackoffUntil) return
        mpBlockInProgress = true

        Log.w(TAG, "🚫 Ofertas de Mercado Pago: rebotando — $motivo")
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.mpToast") {
                Toast.makeText(applicationContext, "🚫 Sección de Ofertas restringida por LockSuite", Toast.LENGTH_SHORT).show()
            }
        }
        if (!isFocused) {
            Log.w(TAG, "🏠 Ofertas de Mercado Pago en ventana sin foco, forzando HOME directo")
            performGlobalAction(GLOBAL_ACTION_HOME)
            mpFailedBounces = 0
            mpBackoffUntil = now + MP_BACKOFF_MS
            mpBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.mpVerify") {
                    val postMatch = findWindowRootForPackages(mpTargetPackages())
                    var postFocused = true
                    val stillOnOffers = if (postMatch == null) {
                        false
                    } else {
                        val current = postMatch.first
                        postFocused = postMatch.second
                        try {
                            val pkg = current.packageName?.toString() ?: ""
                            val relevant = pkg == PKG_MERCADOPAGO ||
                                (WEBVIEW_PROVIDER_PACKAGES.contains(pkg) && getOriginApp() == PKG_MERCADOPAGO)
                            relevant &&
                                MercadoPagoOffersPolicy.evaluar(buildMpRetrato(current)) ==
                                    MercadoPagoOffersPolicy.Veredicto.OFERTAS
                        } finally {
                            current.recycle()
                        }
                    }

                    if (stillOnOffers) {
                        mpFailedBounces++
                        if (!postFocused || mpFailedBounces >= 2) {
                            Log.w(TAG, "🏠 La sección de ofertas persiste, forzando HOME")
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            mpFailedBounces = 0
                            mpBackoffUntil = SystemClock.elapsedRealtime() + MP_BACKOFF_MS
                        } else if (mpFailedBounces == 1) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        mpFailedBounces = 0
                    }
                }
            } finally {
                mpBlockInProgress = false
            }
        }, 700)
    }

    // ──────────────────────────────────────────────
    // Bloqueo de Gemini en Google Mensajes (Capa 3)
    // ──────────────────────────────────────────────
    private var geminiBlockInProgress = false
    private var geminiFailedBounces = 0
    private var geminiBackoffUntil = 0L
    private var lastGeminiMessagingWindowClass: String? = null
    private val GEMINI_BACKOFF_MS = 2500L

    private val geminiMessagesScanRunnable = Runnable {
        // 7/11/2026 (B.112): hilo principal; una excepción acá mataba el proceso con el servicio enlazado.
        com.ejemplo.locksuite.util.Safe.guard("a11y.geminiMessagesScan") {
            geminiMessagesScanDelay.reset()
            scanForGeminiMessages()
        }
    }

    private fun handleGeminiMessagesBlocking(eventType: Int) {
        if (eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SELECTED) {
            cancelCoalesced(geminiMessagesScanRunnable, geminiMessagesScanDelay)
            scanForGeminiMessages()
        }
        if (eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            postCoalesced(geminiMessagesScanRunnable, geminiMessagesScanDelay)
        }
    }

    private fun scanForGeminiMessages() {
        val now = SystemClock.elapsedRealtime()
        if (geminiBlockInProgress || now < geminiBackoffUntil) return
        val match = findWindowRootForPackages(setOf(com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING)) ?: return
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (rootPkg == com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING) {
                buildGeminiRetrato(root)
            } else {
                null
            }
        } finally {
            root.recycle()
        } ?: return

        val veredicto = com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.evaluar(retrato)
        if (veredicto == com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.Veredicto.GEMINI) {
            triggerGeminiMessagesBlock(
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.motivo(retrato),
                retrato.isConversationScreen,
                isFocused
            )
        }
    }

    private fun triggerGeminiMessagesBlock(
        motivo: String,
        isConversation: Boolean,
        isFocused: Boolean = true
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (geminiBlockInProgress || now < geminiBackoffUntil) return
        geminiBlockInProgress = true

        val windowTag = lastGeminiMessagingWindowClass
            ?: if (isConversation) "ConversationActivity" else "GeminiOnboarding"
        android.util.Log.w(TAG, "🚫 Gemini en Google Mensajes: rebotando ($windowTag) — $motivo")
        com.ejemplo.locksuite.mdm.Layer3Audit.anotar(
            applicationContext, "gemini-mensajes", com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING,
            windowTag, motivo, true
        )
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.geminiToast") {
                android.widget.Toast.makeText(
                    applicationContext,
                    "🚫 Gemini en Mensajes restringido por LockSuite",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused) {
            android.util.Log.w(TAG, "🏠 Gemini en ventana sin foco, forzando HOME directo")
            performGlobalAction(GLOBAL_ACTION_HOME)
            geminiFailedBounces = 0
            geminiBackoffUntil = now + GEMINI_BACKOFF_MS
            geminiBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.geminiMessagesVerify") {
                    val postMatch = findWindowRootForPackages(setOf(com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING))
                    var postFocused = true
                    val stillGemini = if (postMatch == null) {
                        false
                    } else {
                        val current = postMatch.first
                        postFocused = postMatch.second
                        try {
                            val pkg = current.packageName?.toString() ?: ""
                            pkg == com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING &&
                                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.evaluar(buildGeminiRetrato(current)) ==
                                    com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.Veredicto.GEMINI
                        } finally {
                            current.recycle()
                        }
                    }

                    if (stillGemini) {
                        geminiFailedBounces++
                        if (!postFocused || geminiFailedBounces >= 2) {
                            android.util.Log.w(TAG, "🏠 Gemini en Mensajes persiste, forzando HOME")
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            geminiFailedBounces = 0
                            geminiBackoffUntil = android.os.SystemClock.elapsedRealtime() + GEMINI_BACKOFF_MS
                        } else if (geminiFailedBounces == 1) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        geminiFailedBounces = 0
                    }
                }
            } finally {
                geminiBlockInProgress = false
            }
        }, 700)
    }

    private class GeminiRetratoState {
        var isInbox = false
        var isSettings = false
        var isAppWelcomeOrSignIn = false
        var isSystemOrDeleteDialog = false
        var isConversation = false
        var title: String? = null
        var hint: String? = null
        var hasCallButtons = false
        var hasWelcomeTitle = false
        var hasPrivacyDisclaimer = false
        var hasConsentButton = false
        var hasPenpalViewId = false
        var rootTop = 0
        var topBarMaxY = 0
        var composeMinY = 0
        var remainingBudget = MAX_NODES_PER_SCAN
        val tempRect = android.graphics.Rect()
    }

    private fun buildGeminiRetrato(root: android.view.accessibility.AccessibilityNodeInfo): com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.Retrato {
        val estado = GeminiRetratoState()
        val clsLower = lastGeminiMessagingWindowClass?.lowercase() ?: ""
        if (clsLower.contains("settingsactivity") || clsLower.contains("geminisettingsactivity")) {
            estado.isSettings = true
        }
        if (com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esPantallaBienvenidaAppMensajes(
                null, null, lastGeminiMessagingWindowClass
            )
        ) {
            estado.isAppWelcomeOrSignIn = true
        }
        if (com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esDialogoSistemaOBorrado(
                null, lastGeminiMessagingWindowClass
            )
        ) {
            estado.isSystemOrDeleteDialog = true
        }
        root.getBoundsInScreen(estado.tempRect)
        val dm = resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val fallbackHeight = dm.heightPixels.coerceAtLeast(1)
        val winTop = if (!estado.tempRect.isEmpty) estado.tempRect.top else 0
        val winHeight = if (estado.tempRect.height() > 0) estado.tempRect.height() else fallbackHeight
        val maxToolbarPx = (130f * density).toInt()
        val fracToolbarPx = (winHeight * 0.22f).toInt()
        estado.rootTop = winTop
        estado.topBarMaxY = winTop + minOf(maxToolbarPx, fracToolbarPx).coerceAtLeast((88f * density).toInt())
        estado.composeMinY = winTop + (winHeight * 0.25f).toInt()

        scanGeminiNode(root, 0, estado, insideMessageBubble = false, insideEditableBox = false)
        return com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.Retrato(
            packageName = com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.PKG_MESSAGING,
            isInboxScreen = estado.isInbox,
            isSettingsScreen = estado.isSettings,
            isAppWelcomeOrSignInScreen = estado.isAppWelcomeOrSignIn,
            isSystemOrDeleteDialog = estado.isSystemOrDeleteDialog,
            isConversationScreen = estado.isConversation,
            conversationTitle = estado.title,
            composerHint = estado.hint,
            hasCallButtons = estado.hasCallButtons,
            hasWelcomeTitle = estado.hasWelcomeTitle,
            hasPrivacyDisclaimer = estado.hasPrivacyDisclaimer,
            hasConsentButton = estado.hasConsentButton,
            hasPenpalViewId = estado.hasPenpalViewId
        )
    }

    private fun scanGeminiNode(
        node: android.view.accessibility.AccessibilityNodeInfo,
        depth: Int,
        estado: GeminiRetratoState,
        insideMessageBubble: Boolean,
        insideEditableBox: Boolean
    ) {
        if (depth > MAX_TREE_DEPTH) return
        if (estado.remainingBudget-- <= 0) return

        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        node.getBoundsInScreen(estado.tempRect)
        val nodeTop = estado.tempRect.top
        val inTopBar = estado.tempRect.isEmpty || nodeTop <= estado.topBarMaxY
        val inComposeArea = estado.tempRect.isEmpty || nodeTop >= estado.composeMinY

        val isBubbleNode = insideMessageBubble ||
            viewId.contains("message_text") ||
            viewId.contains("message_bubble")

        if (viewId.isNotEmpty()) {
            if (viewId.contains("penpal") || viewId.contains("gemini")) {
                estado.hasPenpalViewId = true
            }
            if (com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esMarcadorBandejaPorId(viewId)) {
                estado.isInbox = true
            }
            if (viewId.contains("compose_message_text") || viewId.contains("message_list")) {
                estado.isConversation = true
            }
            if (viewId.contains("conversation_title") && inTopBar && !isBubbleNode) {
                estado.isConversation = true
                val t = node.text?.toString() ?: node.contentDescription?.toString()
                if (!t.isNullOrBlank()) {
                    estado.title = t.trim()
                }
            } else if (viewId.contains("title_container") && inTopBar && !isBubbleNode) {
                val t = node.text?.toString() ?: node.contentDescription?.toString()
                if (!t.isNullOrBlank() && !com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(t.lowercase())) {
                    estado.title = t.trim()
                }
            }
        }

        val className = node.className?.toString() ?: ""
        if (className.endsWith("Switch") || className.endsWith("SwitchCompat") ||
            (node.isCheckable && className.contains("Switch", ignoreCase = true))) {
            estado.isSettings = true
        }

        val desc = node.contentDescription?.toString() ?: ""
        val descLower = desc.lowercase()
        val text = node.text?.toString() ?: ""
        val textLower = text.lowercase()

        if (!isBubbleNode && (
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esPantallaBienvenidaAppMensajes(viewId, text) ||
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esPantallaBienvenidaAppMensajes(null, desc)
            )
        ) {
            estado.isAppWelcomeOrSignIn = true
        }
        if (!isBubbleNode && (
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esDialogoSistemaOBorrado(text) ||
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esDialogoSistemaOBorrado(desc)
            )
        ) {
            estado.isSystemOrDeleteDialog = true
        }

        // 1. Compositor editable de mensajes (solo área inferior, nunca buscador ni destinatario,
        //    y nunca texto tipeado por el usuario para evitar falsos positivos con amigos).
        val isSearchOrRecipientInput = viewId.contains("search") ||
            viewId.contains("recipient") ||
            com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(textLower)

        val isComposerInput = !isBubbleNode && !isSearchOrRecipientInput &&
            (viewId.contains("compose_message_text") || (node.isEditable && inComposeArea))

        if (isComposerInput) {
            estado.isConversation = true
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val h = node.hintText?.toString()
                val resolvedHint = when {
                    !h.isNullOrBlank() -> h
                    node.isShowingHintText && text.isNotBlank() -> text
                    else -> null
                }
                if (!resolvedHint.isNullOrBlank() &&
                    !com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(resolvedHint.lowercase())
                ) {
                    estado.hint = resolvedHint
                }
            }
        }

        // Placeholder hijo dentro del nodo editable (Jetpack Compose BasicTextField decorationBox)
        if (insideEditableBox && !isBubbleNode && text.isNotBlank() &&
            com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esFraseComposerGemini(textLower)
        ) {
            estado.hint = text
            estado.isConversation = true
        }

        // 2. Botones de llamada / videollamada en barra superior o por viewId explícito
        if (!isBubbleNode) {
            val isCallById = com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBotonLlamadaToolbar(viewId, "")
            val isCallByToolbarDesc = inTopBar && (node.isClickable || descLower.isNotEmpty()) &&
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBotonLlamadaToolbar("", descLower)
            if (isCallById || isCallByToolbarDesc) {
                estado.hasCallButtons = true
            }
        }

        // 3. Señales de bandeja principal y ajustes de Mensajes
        if (!isBubbleNode) {
            val clickableOrFab = node.isClickable || viewId.contains("fab")
            if (clickableOrFab && (
                    com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esFabIniciarChat(textLower) ||
                        com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esFabIniciarChat(descLower)
                )
            ) {
                estado.isInbox = true
            }
            if (inTopBar && (
                    com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(textLower) ||
                        com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBarraBusquedaBandeja(descLower)
                )
            ) {
                estado.isInbox = true
            }
            if (com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esMarcadorAjustes(textLower) ||
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esMarcadorAjustes(descLower)
            ) {
                estado.isSettings = true
            }
        }

        // 4. Título en TopBar, bienvenida, disclaimer y consentimiento (NUNCA dentro de globos de chat)
        if (!isBubbleNode && text.isNotBlank()) {
            if (inTopBar && !isSearchOrRecipientInput &&
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esTituloTopBarCandidato(text) &&
                (estado.title == null || com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esTituloGemini(textLower))
            ) {
                estado.title = text.trim()
            }
            if (com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBienvenidaGemini(textLower)) {
                estado.hasWelcomeTitle = true
            }
            if (com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esDisclaimerGemini(textLower)) {
                estado.hasPrivacyDisclaimer = true
            }
            if (node.isClickable &&
                com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBotonConsentimientoGemini(textLower)
            ) {
                estado.hasConsentButton = true
            }
        } else if (!isBubbleNode && node.isClickable && descLower.isNotEmpty() &&
            com.ejemplo.locksuite.mdm.GeminiMessagesPolicy.esBotonConsentimientoGemini(descLower)
        ) {
            estado.hasConsentButton = true
        }

        val isConversationCtx = estado.isConversation ||
            (lastGeminiMessagingWindowClass?.contains("conversation", ignoreCase = true) == true)
        val isScrollableMessageList = viewId.contains("message_list") ||
            (!estado.isInbox && isConversationCtx && !inTopBar && !isSearchOrRecipientInput &&
                !viewId.contains("conversation_list") && !viewId.contains("settings") &&
                (node.isScrollable || className.endsWith("RecyclerView") || className.endsWith("ListView")))

        val childCount = node.childCount
        val nextInsideEditable = insideEditableBox || isComposerInput
        val nextInsideBubble = isBubbleNode || isScrollableMessageList
        for (i in 0 until childCount) {
            val child = childOf(node, i) ?: continue
            try {
                scanGeminiNode(child, depth + 1, estado, nextInsideBubble, nextInsideEditable)
            } finally {
                child.recycle()
            }
        }
    }

    // ──────────────────────────────────────────────
    // Bloqueo quirúrgico de navegación externa en Santander Argentina (Capa 3)
    // ──────────────────────────────────────────────
    private var santanderBlockInProgress = false
    private var santanderFailedBounces = 0
    private var santanderBackoffUntil = 0L
    private var lastSantanderWindowClass: String? = null
    private val SANTANDER_BACKOFF_MS = 2500L
    private val MAX_SANTANDER_CADENAS = 160

    private val santanderScanRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.santanderScan") {
            santanderScanDelay.reset()
            if (flags().santanderBlock) {
                scanForSantanderExternal()
            }
        }
    }

    private fun santanderTargetPackages(): Set<String> {
        val santander = com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER
        return if (getOriginApp() == santander) setOf(santander) + WEBVIEW_PROVIDER_PACKAGES
        else setOf(santander)
    }

    private fun handleSantanderBlocking(eventType: Int) {
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SELECTED) {
            cancelCoalesced(santanderScanRunnable, santanderScanDelay)
            scanForSantanderExternal()
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            postCoalesced(santanderScanRunnable, santanderScanDelay)
        }
    }

    private fun isSantanderOrChildWebView(pkg: String): Boolean =
        pkg == com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER ||
            (WEBVIEW_PROVIDER_PACKAGES.contains(pkg) &&
                getOriginApp() == com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER)

    private fun scanForSantanderExternal() {
        val now = SystemClock.elapsedRealtime()
        if (santanderBlockInProgress || now < santanderBackoffUntil) return
        val match = findWindowRootForPackages(santanderTargetPackages()) ?: return
        val root = match.first
        val isFocused = match.second
        val retrato = try {
            val rootPkg = root.packageName?.toString() ?: ""
            if (isSantanderOrChildWebView(rootPkg)) {
                buildSantanderRetrato(root)
            } else {
                null
            }
        } finally {
            root.recycle()
        } ?: return

        if (com.ejemplo.locksuite.mdm.SantanderBlockPolicy.evaluar(retrato) ==
            com.ejemplo.locksuite.mdm.SantanderBlockPolicy.Veredicto.BLOQUEAR
        ) {
            triggerSantanderBlock(
                com.ejemplo.locksuite.mdm.SantanderBlockPolicy.motivo(retrato),
                isFocused
            )
        }
    }

    private fun triggerSantanderBlock(motivo: String, isFocused: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (santanderBlockInProgress || now < santanderBackoffUntil) return
        santanderBlockInProgress = true

        val windowTag = lastSantanderWindowClass ?: "SantanderWebView"
        Log.w(TAG, "🚫 Santander navegación externa bloqueada ($windowTag): $motivo")
        com.ejemplo.locksuite.mdm.Layer3Audit.anotar(
            applicationContext,
            "santander",
            com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER,
            windowTag,
            motivo,
            true
        )
        mainHandler.post {
            com.ejemplo.locksuite.util.Safe.guard("a11y.santanderToast") {
                Toast.makeText(
                    applicationContext,
                    "🚫 Navegación externa bloqueada en Santander",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (!isFocused) {
            Log.w(TAG, "🏠 Santander externo en ventana sin foco, forzando HOME directo")
            performGlobalAction(GLOBAL_ACTION_HOME)
            santanderFailedBounces = 0
            santanderBackoffUntil = now + SANTANDER_BACKOFF_MS
            santanderBlockInProgress = false
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)

        mainHandler.postDelayed({
            try {
                com.ejemplo.locksuite.util.Safe.guard("a11y.santanderVerify") {
                    val postMatch = findWindowRootForPackages(santanderTargetPackages())
                    var postFocused = true
                    val stillBlocked = if (postMatch == null) {
                        false
                    } else {
                        val current = postMatch.first
                        postFocused = postMatch.second
                        try {
                            val pkg = current.packageName?.toString() ?: ""
                            isSantanderOrChildWebView(pkg) &&
                                com.ejemplo.locksuite.mdm.SantanderBlockPolicy.evaluar(
                                    buildSantanderRetrato(current)
                                ) == com.ejemplo.locksuite.mdm.SantanderBlockPolicy.Veredicto.BLOQUEAR
                        } finally {
                            current.recycle()
                        }
                    }

                    if (stillBlocked) {
                        santanderFailedBounces++
                        if (!postFocused || santanderFailedBounces >= 2) {
                            Log.w(TAG, "🏠 Santander externo persiste, forzando HOME")
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            santanderFailedBounces = 0
                            santanderBackoffUntil = SystemClock.elapsedRealtime() + SANTANDER_BACKOFF_MS
                        } else if (santanderFailedBounces == 1) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        santanderFailedBounces = 0
                    }
                }
            } finally {
                santanderBlockInProgress = false
            }
        }, 700)
    }

    private class SantanderRetratoState {
        var tieneWebView = false
        val ids = ArrayList<String>(48)
        val textos = ArrayList<String>(160)
        var remainingBudget = MAX_NODES_PER_SCAN
    }

    private fun buildSantanderRetrato(root: AccessibilityNodeInfo): com.ejemplo.locksuite.mdm.SantanderBlockPolicy.Retrato {
        val estado = SantanderRetratoState()
        scanSantanderNode(root, 0, estado)
        return com.ejemplo.locksuite.mdm.SantanderBlockPolicy.Retrato(
            packageName = com.ejemplo.locksuite.mdm.SantanderBlockPolicy.PKG_SANTANDER,
            windowClass = lastSantanderWindowClass ?: root.className?.toString() ?: "",
            tieneWebView = estado.tieneWebView,
            idsDeVista = estado.ids,
            textos = estado.textos
        )
    }

    private fun scanSantanderNode(node: AccessibilityNodeInfo, depth: Int, estado: SantanderRetratoState) {
        if (depth > MAX_TREE_DEPTH || estado.remainingBudget-- <= 0) return

        val classLower = node.className?.toString()?.lowercase() ?: ""
        val nodePkg = node.packageName?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        if (viewId.isNotEmpty() && estado.ids.size < 48) {
            estado.ids.add(viewId)
        }

        if (!estado.tieneWebView && (
                EmbeddedBrowserDetector.isWebViewClassName(classLower) ||
                viewId.contains("webview") ||
                viewId.contains("web_view") ||
                WEBVIEW_PROVIDER_PACKAGES.contains(nodePkg)
            )
        ) {
            estado.tieneWebView = true
        }

        node.text?.let { if (it.isNotEmpty()) agregarTextoSantander(it, estado) }
        node.contentDescription?.let { if (it.isNotEmpty()) agregarTextoSantander(it, estado) }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = childOf(node, i) ?: continue
            try {
                scanSantanderNode(child, depth + 1, estado)
            } finally {
                child.recycle()
            }
        }
    }

    private fun agregarTextoSantander(cs: CharSequence, estado: SantanderRetratoState) {
        if (cs.length > com.ejemplo.locksuite.mdm.SantanderBlockPolicy.MAX_CARACTERES_UI) return
        if (estado.textos.size >= MAX_SANTANDER_CADENAS) return
        val normalized = com.ejemplo.locksuite.mdm.SantanderBlockPolicy.normalizar(cs)
        if (normalized.isNotEmpty()) estado.textos.add(normalized)
    }

    // ──────────────────────────────────────────────
    // Automatización del flujo de actualización por Google Play
    //
    // Reescrito el 16/8/2026. Qué estaba mal antes (y por qué la app no se
    // actualizaba y la pantalla negra no se iba):
    //
    //  1. El emparejamiento de botones usaba `contains` sobre palabras muy
    //     cortas ("ok", "yes", "sí", "open", "install") y aceptaba CUALQUIER
    //     nodo con texto, clickeable o no. En una pantalla de Play Store eso
    //     matchea decenas de nodos que no son botones: el servicio subía al
    //     primer padre clickeable y hacía clic en cosas al azar. "Installing"
    //     contiene "install", así que mientras descargaba volvía a "hacer clic
    //     en Actualizar" sobre la fila de progreso, que es donde Play Store
    //     pone el botón de cancelar la descarga. Ahora el emparejamiento es por
    //     IGUALDAD exacta contra listas cerradas, con acentos normalizados.
    //
    //  2. No había ninguna detección de "ya está descargando": se seguía
    //     clickeando encima del progreso. Ahora, si se detecta progreso, el
    //     ciclo no toca nada y solo informa la etapa.
    //
    //  3. La única forma de terminar era el paso C (aparece "Abrir" y no hay
    //     "Actualizar"). Si Play Store mostraba cualquier otra cosa —un error,
    //     un pedido de iniciar sesión, una pantalla en blanco— no terminaba
    //     nunca y el overlay quedaba fijo hasta el watchdog de 10 minutos, que
    //     además no sacaba el overlay. Ahora hay tres salidas más: el
    //     versionCode del paquete cambió (la señal más confiable de todas),
    //     el freno por estancamiento de UPDATE_STALL_MS, y el botón Cancelar.
    // ──────────────────────────────────────────────

    private var updateSessionPkg: String? = null
    private var updateSessionStartTime = 0L
    private var updateSessionTreeSeenAt = 0L
    private var updateSessionLastClickAt = 0L
    private var updateSessionCandidatesTried = 0
    private var updateSessionDismissalsCount = 0
    private val updateSessionTriedKeys = HashSet<String>(8)
    private var lastStoreRelaunchAt = 0L
    /** Primera vez que la ficha tuvo contenido dibujado (no una pantalla en blanco). */
    private var updateSessionRenderedAt = 0L
    private var updateSessionScrolls = 0
    private var updateSessionLastScrollAt = 0L
    /** B.97 — desde cuándo el flujo espera con el celular bloqueado (0 = no está esperando). */
    private var updateSessionLockedSince = 0L
    /** B.97 — desde cuándo Google Play muestra la descarga sin sesión de instalación y sin avanzar. */
    private var updateSessionQueuedSince = 0L
    private var updateSessionBandPct = -1
    /** B.97 — los números de la pantalla la última vez que la descarga "se movió". */
    private var updateSessionProgressSig = ""
    /** B.97 — desde cuándo Google Play muestra "Esperando Wi-Fi" sin cortar (0 = no lo muestra). */
    private var updateSessionWaitNetSince = 0L
    private var updateSessionRelaunches = 0
    /** B.99 — veces SEGUIDAS que se abrió Google Play sin llegar a ver su ficha dibujada. */
    private var updateSessionStoreMisses = 0
    /** B.99 — se la reabrió (y por lo tanto se la destapó) desde la última medición. */
    private var updateSessionRelaunchedSinceCheck = false
    /** B.99 — veces que se la encontró bloqueada de nuevo después de destaparla. */
    private var updateSessionReblocks = 0
    private var updateSessionLastBlock: String? = null
    private var updateSessionLastFront: String? = null
    /** B.99 — el último porqué medido de que Google Play no aparezca, para el cierre por tiempo. */
    private var updateSessionAbsenceWhy: String? = null
    /** Paquete de la pantalla de inicio, para nombrarla en el registro. Se averigua una vez. */
    private var homePackageCache: String? = null
    private var homePackageCachedAt = 0L

    /** Invalida el snapshot de flags. La usa UpdateFlowManager al arrancar/terminar. */
    fun invalidateFlagsCache() {
        cachedFlags = null
    }

    fun resetUpdateSession() {
        mainHandler.removeCallbacks(playUpdateScanRunnable)
        pendingPlayUpdatePkg = null
        updateSessionPkg = null
        updateSessionStartTime = 0L
        updateSessionTreeSeenAt = 0L
        updateSessionLastClickAt = 0L
        updateSessionCandidatesTried = 0
        updateSessionDismissalsCount = 0
        updateSessionTriedKeys.clear()
        lastStoreRelaunchAt = 0L
        updateSessionRenderedAt = 0L
        updateSessionScrolls = 0
        updateSessionLastScrollAt = 0L
        updateSessionLockedSince = 0L
        updateSessionQueuedSince = 0L
        updateSessionBandPct = -1
        updateSessionProgressSig = ""
        updateSessionWaitNetSince = 0L
        updateSessionRelaunches = 0
        updateSessionStoreMisses = 0
        updateSessionRelaunchedSinceCheck = false
        updateSessionReblocks = 0
        updateSessionLastBlock = null
        updateSessionLastFront = null
        updateSessionAbsenceWhy = null
        releaseUpdateWakeLock()
    }

    /** El texto de un nodo para el registro ("Actualizar", "Update"…), corto. */
    private fun nodeLabel(node: AccessibilityNodeInfo?): String =
        PlayButtonFinder.describeNode(node, ::childOf)

    /**
     * Anota en el registro de la actualización que se volvió a abrir Play Store (B.97),
     * sin llenarlo: la primera vez y después una de cada cinco. Cada relanzamiento es una
     * pista ("el usuario se iba", "Play Store no aparecía") que antes no quedaba en ningún
     * lado.
     */
    private fun noteStoreRelaunch(motivo: String) {
        updateSessionRelaunches++
        if (updateSessionRelaunches == 1 || updateSessionRelaunches % 5 == 0) {
            UpdateFlowManager.step(
                applicationContext, UpdateStepLog.ACT,
                "Volví a abrir la ficha en Google Play ($motivo; vez $updateSessionRelaunches)."
            )
        }
    }

    /**
     * Vuelve a abrir la ficha en Google Play si ya pasó la espera que corresponde (28/10,
     * B.99). La espera es corta si Google Play se venía viendo (el usuario tocó Inicio) y
     * crece mientras no llegue a aparecer (UpdateRoutePlanner.storeRelaunchGapMs): abrirla
     * cada 1,5 s a una Play Store que algo cierra al instante era un bucle de cierres.
     *
     * @return true si la abrió.
     */
    private fun relaunchStoreIfDue(ctx: Context, updatingPkg: String, now: Long, motivo: String): Boolean {
        val espera = com.ejemplo.locksuite.mdm.UpdateRoutePlanner.storeRelaunchGapMs(updateSessionStoreMisses)
        if (lastStoreRelaunchAt != 0L && now - lastStoreRelaunchAt <= espera) return false
        lastStoreRelaunchAt = now
        updateSessionStoreMisses++
        updateSessionRelaunchedSinceCheck = true
        noteStoreRelaunch(motivo)
        UpdateFlowManager.openStore(ctx, updatingPkg)
        return true
    }

    /**
     * Qué app está al frente, mirando las ventanas de arriba hacia abajo (B.99). Se saltean
     * la pantalla negra propia (overlay de accesibilidad), el teclado, el divisor de pantalla
     * partida y las barras del sistema. Devuelve el paquete y si es una ventana del SISTEMA
     * (un cartel como "Google Play Store se detuvo" es del paquete "android"), o null.
     */
    private fun describeFrontApp(): Pair<String, Boolean>? {
        try {
            for (w in windowList()) {
                val tipo = w.type
                if (tipo == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    tipo == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    tipo == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
                ) continue
                val wRoot = rootOf(w) ?: continue
                val pkg = try {
                    wRoot.packageName?.toString()
                } finally {
                    wRoot.recycle()
                } ?: continue
                val esSistema = tipo == AccessibilityWindowInfo.TYPE_SYSTEM
                if (esSistema && pkg == "com.android.systemui") continue   // barras de estado y navegación
                return pkg to esSistema
            }
        } catch (e: Exception) {
            // sigue al camino de abajo
        }
        val activeRoot = try { frontRoot() } catch (e: Exception) { null } ?: return null
        val pkg = try {
            activeRoot.packageName?.toString()
        } finally {
            activeRoot.recycle()
        }
        return pkg?.let { it to false }
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val home = homePackage()
        return !home.isNullOrEmpty() && pkg == home
    }

    /** La pantalla de inicio puede cambiar (modo kiosco, lanzador de LockSuite): se recuerda un minuto. */
    private fun homePackage(): String? {
        val now = SystemClock.elapsedRealtime()
        homePackageCache?.let { if (now - homePackageCachedAt < 60_000L) return it }
        return try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }?.also {
            homePackageCache = it
            homePackageCachedAt = now
        }
    }

    /** "la pantalla de inicio", "un cartel del sistema", "«WhatsApp» (com.whatsapp)"… para el registro. */
    private fun frenteTexto(ctx: Context, pkg: String, esSistema: Boolean): String {
        if (pkg == LOCKSUITE_PKG) return "una pantalla de LockSuite"
        if (pkg == "android" || (esSistema && pkg != PKG_PLAY_STORE)) {
            return "un cartel del sistema (puede ser el de «Google Play se detuvo»)"
        }
        if (pkg == homePackage()) return "la pantalla de inicio"
        return "«${UpdateFlowManager.appLabel(ctx, pkg)}» ($pkg)"
    }

    /**
     * Google Play no aparece: ¿por qué? (28/10/2026, B.99). Se mide lo que se puede medir
     * —oculta, suspendida, bloqueada por el kiosco— y se dice, en vez de reabrirla a
     * ciegas. Si algo la vuelve a bloquear cada vez que se la destapa (lo que pasaba en el
     * QEMAY-QM01 hasta B.99), se cierra enseguida con ese motivo en vez de dar vueltas 75 s
     * y terminar en "Google Play no se abrió".
     *
     * @return true si cerró el flujo.
     */
    private fun diagnoseMissingStore(ctx: Context, updatingPkg: String): Boolean {
        val st = UpdateFlowManager.playStoreState(ctx)
        val bloqueo = com.ejemplo.locksuite.mdm.UpdateRoutePlanner.playStoreBlockReason(
            st.hidden, st.suspended, st.lockTaskBlocks
        )
        val despuesDeDestaparla = updateSessionRelaunchedSinceCheck
        updateSessionRelaunchedSinceCheck = false
        if (bloqueo != null) {
            if (despuesDeDestaparla) updateSessionReblocks++
            if (bloqueo != updateSessionLastBlock || despuesDeDestaparla) {
                updateSessionLastBlock = bloqueo
                UpdateFlowManager.step(
                    ctx, UpdateStepLog.WARN,
                    if (despuesDeDestaparla) {
                        "Google Play $bloqueo otra vez: algo del equipo la volvió a bloquear apenas se la destapó " +
                            "(vez $updateSessionReblocks). La vuelvo a destapar."
                    } else {
                        "Google Play $bloqueo: la destapo para poder abrirla."
                    }
                )
            }
            if (st.lockTaskBlocks) UpdateFlowManager.refreshKioskForUpdate(ctx)
            updateSessionAbsenceWhy = "Google Play $bloqueo"
            if (updateSessionReblocks >= com.ejemplo.locksuite.mdm.UpdateRoutePlanner.MAX_STORE_REBLOCKS) {
                val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                finishUpdateWithBestReason(
                    ctx, updatingPkg, null,
                    UpdateFlowManager.RESULT_STORE_ERROR,
                    "No se pudo abrir Google Play para actualizar $label: algo del equipo la vuelve a bloquear " +
                        "($bloqueo) apenas se la destapa. Probá con «Solo Tienda» desde el panel.",
                    "Google Play $bloqueo de nuevo $updateSessionReblocks veces después de destaparla"
                )
                return true
            }
        } else {
            updateSessionLastBlock = null
        }

        val frente = describeFrontApp()
        if (frente != null) {
            val texto = frenteTexto(ctx, frente.first, frente.second)
            if (frente.first != updateSessionLastFront) {
                updateSessionLastFront = frente.first
                UpdateFlowManager.step(ctx, UpdateStepLog.INFO, "Google Play no aparece; al frente está $texto.")
            }
            if (bloqueo == null) updateSessionAbsenceWhy = "al frente estaba $texto"
        }
        return false
    }

    /**
     * Firma estable de un nodo entre escaneos. Los AccessibilityNodeInfo se recrean
     * en cada escaneo, así que no sirve compararlos por identidad para saber si un
     * candidato ya se probó.
     */
    private fun candidateKey(c: PlayButtonFinder.Candidate): String {
        val id = c.node.viewIdResourceName ?: ""
        val txt = PlayButtonFinder.describeNode(c.node, ::childOf)
        return "$id|${c.top}|${c.left}|$txt"
    }

    /**
     * Busca la ventana de Play Store entre todas las interactivas.
     * `rootInActiveWindow` no sirve solo: con el overlay de accesibilidad arriba
     * puede devolver null o el árbol del overlay en vez del de la tienda.
     */
    private fun findPlayStoreRoot(): AccessibilityNodeInfo? {
        try {
            for (window in windowList()) {
                val windowRoot = rootOf(window) ?: continue
                if (windowRoot.packageName?.toString() == PKG_PLAY_STORE) return windowRoot
                windowRoot.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error buscando la ventana de Play Store: ${e.message}")
        }
        val root = try { frontRoot() } catch (_: Exception) { null } ?: return null
        if (root.packageName?.toString() == PKG_PLAY_STORE) return root
        root.recycle()
        return null
    }

    /**
     * Tamaño real de la ventana de Play Store.
     *
     * 3/9/2026: antes se usaba `resources.displayMetrics` del propio servicio, que
     * es lo que el documento de diseño del 16/8 (§1.3) ya marcaba como poco
     * confiable: desde un Service no siempre refleja el área utilizable, y en
     * pantallas raras (un flip de 2,8", una pantalla partida) puede no tener nada
     * que ver con la ventana que estamos escaneando. Las coordenadas de los nodos
     * vienen de `getBoundsInScreen()`, así que lo correcto es medir contra la
     * ventana misma.
     */
    private val storeBoundsRect = Rect()
    private fun playStoreBounds(root: AccessibilityNodeInfo): Pair<Int, Int> {
        try {
            root.getBoundsInScreen(storeBoundsRect)
            val w = storeBoundsRect.width()
            val h = storeBoundsRect.height()
            // Un tamaño absurdo (0, o una franja) significa que el nodo raíz no
            // representa la ventana: se cae a las métricas del sistema.
            if (w > 100 && h > 100) return w to h
        } catch (e: Exception) {
            // sigue al camino de abajo
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * Traduce lo que se reconoció en pantalla a un resultado con motivo.
     * Devuelve null si no hay nada anormal que reportar.
     *
     * Todo esto es nuevo el 3/9/2026: antes, cualquiera de estas pantallas caía en
     * el mismo saco de "no reconocí ningún botón" y el flujo cerraba con
     * RESULT_UP_TO_DATE, o sea informando que la app ya estaba actualizada. Es la
     * peor forma de fallar que puede tener este flujo, porque manda al dueño a
     * buscar el problema a otro lado.
     */
    private fun diagnosisResult(
        ctx: Context,
        updatingPkg: String,
        diagnosis: PlayButtonFinder.Diagnosis,
        evidence: String?
    ): Triple<String, String, String>? {
        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
        // B.101: el mismo flujo también instala (Tienda Play): "instalar" o "actualizar".
        val verbo = UpdateFlowManager.verb(ctx)
        val ev = if (evidence.isNullOrBlank()) "" else " [$evidence]"
        return when (diagnosis) {
            PlayButtonFinder.Diagnosis.NO_SPACE -> {
                val space = UpdateFlowManager.checkSpace(ctx, updatingPkg)
                val libres = if (space.freeMb == Long.MAX_VALUE) "?" else space.freeMb.toString()
                Triple(
                    UpdateFlowManager.RESULT_NO_SPACE,
                    "No hay espacio para $verbo $label. Quedan $libres MB libres. Liberá espacio y volvé a intentar.",
                    "Play Store informó falta de espacio (libres=${libres}MB)$ev"
                )
            }
            PlayButtonFinder.Diagnosis.NEED_SIGN_IN -> Triple(
                UpdateFlowManager.RESULT_NEEDS_ACCOUNT,
                "Google Play pide iniciar sesión. Este equipo no tiene una cuenta de Google configurada, así que no puede $verbo por la tienda.",
                "Play Store pidió iniciar sesión$ev"
            )
            PlayButtonFinder.Diagnosis.NOT_COMPATIBLE -> Triple(
                UpdateFlowManager.RESULT_NOT_AVAILABLE,
                "Google Play dice que $label no es compatible con este equipo.",
                "Play Store informó incompatibilidad$ev"
            )
            PlayButtonFinder.Diagnosis.NOT_FOUND -> Triple(
                UpdateFlowManager.RESULT_NOT_AVAILABLE,
                "Google Play no encuentra la ficha de $label en este equipo.",
                "Ficha inexistente en Play Store$ev"
            )
            PlayButtonFinder.Diagnosis.NETWORK_ERROR -> Triple(
                UpdateFlowManager.RESULT_STORE_ERROR,
                "Google Play no tiene conexión. Revisá la red y volvé a intentar.",
                "Play Store informó error de red$ev"
            )
            PlayButtonFinder.Diagnosis.WAITING_NETWORK -> Triple(
                UpdateFlowManager.RESULT_STORE_ERROR,
                "Google Play dejó la descarga esperando Wi-Fi. Conectá el equipo a Wi-Fi y volvé a intentar.",
                "Descarga en espera de Wi-Fi$ev"
            )
            PlayButtonFinder.Diagnosis.STORE_ERROR -> Triple(
                UpdateFlowManager.RESULT_STORE_ERROR,
                "Google Play devolvió un error. Probá de nuevo más tarde.",
                "Error de Play Store$ev"
            )
            PlayButtonFinder.Diagnosis.NONE -> null
        }
    }

    /**
     * Cierra el flujo con la mejor explicación disponible. El orden importa: se
     * mide el espacio ANTES de creerle a la pantalla, porque medir es concluyente
     * y leer la pantalla es una heurística.
     */
    private fun finishUpdateWithBestReason(
        ctx: Context,
        updatingPkg: String,
        scan: PlayButtonFinder.Result?,
        fallbackResult: String,
        fallbackMessage: String,
        fallbackReason: String
    ) {
        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)

        // 1. Medición dura: ¿alcanza el espacio? Es la causa que se confirmó en el
        //    equipo del 3/9 y la única que se puede afirmar sin leer la pantalla.
        val space = UpdateFlowManager.checkSpace(ctx, updatingPkg)
        if (!space.ok) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
            UpdateFlowManager.finish(
                ctx, UpdateFlowManager.RESULT_NO_SPACE,
                "No hay espacio para ${UpdateFlowManager.verb(ctx)} $label. Quedan ${space.freeMb} MB libres y hacen falta ${space.neededMb} MB.",
                "Espacio insuficiente medido al cerrar: libres=${space.freeMb}MB, necesarios=${space.neededMb}MB"
            )
            return
        }

        // 2. Lo que dijo la pantalla de Play Store.
        val diag = scan?.let { diagnosisResult(ctx, updatingPkg, it.diagnosis, it.diagnosisEvidence) }
        if (diag != null) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
            UpdateFlowManager.finish(ctx, diag.first, diag.second, diag.third)
            return
        }

        // 3. Lo que haya quedado. Se adjuntan las etiquetas vistas, que es lo que
        //    permite diagnosticar el equipo desde el panel sin pedir un ADB.
        val labels = scan?.debugLabels.orEmpty()
        val reason = if (labels.isEmpty()) fallbackReason
        else "$fallbackReason | botones vistos: ${labels.joinToString(" · ").take(200)}"
        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
        UpdateFlowManager.finish(ctx, fallbackResult, fallbackMessage, reason)
    }

    /**
     * Un ciclo del flujo. Lo llama el tick cada UPDATE_TICK_MS y también cada evento
     * de accesibilidad de Play Store (el evento es un despertador extra, no la única
     * fuente — ese era el bug).
     */
    private fun scanAndAct(updatingPkg: String) {
        val ctx = applicationContext
        val now = SystemClock.elapsedRealtime()

        if (updateSessionPkg != updatingPkg) {
            resetUpdateSession()
            updateSessionPkg = updatingPkg
            updateSessionStartTime = now
        }

        UpdateFlowManager.showOverlay(
            ctx, updatingPkg,
            UpdateFlowManager.currentStage(ctx)
        )

        // ── 1. ¿Ya se instaló? Señal concluyente, no depende de la pantalla ──
        if (UpdateFlowManager.targetAlreadyUpdated(ctx)) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING,
                if (UpdateFlowManager.isInstallMode(ctx)) "✓ Instalación completada." else "✓ Actualización completada.")
            UpdateFlowManager.finish(ctx, UpdateFlowManager.RESULT_UPDATED, null)
            return
        }

        // ── 2. ¿Play Store ya está descargando? (por PackageInstaller) ──
        //
        // ⚠️ CORREGIDO EL 3/9/2026 — ACÁ ESTABA EL CUELGUE DE 10 MINUTOS.
        //
        // Este bloque salía con `return` apenas `sawSession` valía true. Y
        // `sawSession` no vuelve nunca a false. O sea que si Play Store creaba la
        // sesión y el sistema después la abortaba —falta de espacio es la causa
        // clásica, y es la que se midió en el equipo el 3/9— el ciclo salía por acá
        // en CADA tick, mostrando "Descargando..." para siempre. El freno por
        // estancamiento del paso 7 está más abajo en esta misma función: no se
        // alcanzaba nunca. La única salida era el watchdog de 10 minutos, con un
        // mensaje genérico que no decía nada.
        //
        // Ahora el estado "descargando" tiene su propio reloj, y no puede quedarse
        // ahí sin avanzar.
        val livePct = PlayUpdateSessionWatcher.currentProgressFor(ctx, updatingPkg)
        val pct = if (livePct >= 0) livePct else PlayUpdateSessionWatcher.lastProgress
        if (pct >= 0 || PlayUpdateSessionWatcher.sawSession) {
            val sessionAlive = livePct >= 0 ||
                PlayUpdateSessionWatcher.hasActiveSessionFor(ctx, updatingPkg)
            val failedAt = PlayUpdateSessionWatcher.sessionFailedAt

            // (a) El sistema abortó la sesión y no hay ninguna otra viva. Se le dan
            //     unos segundos de gracia porque Play Store parte las descargas
            //     grandes en varias sesiones y descarta las intermedias.
            if (failedAt > 0L && !sessionAlive && now - failedAt > 6_000L) {
                Log.w(TAG, "Sesión de instalación abortada y sin reemplazo para $updatingPkg")
                val diagScan = safeScanPlayStore()
                try {
                    finishUpdateWithBestReason(
                        ctx, updatingPkg, diagScan,
                        UpdateFlowManager.RESULT_ERROR,
                        "La instalación de ${UpdateFlowManager.appLabel(ctx, updatingPkg)} fue interrumpida por el sistema.",
                        "PackageInstaller informó onFinished(success=false) y no quedó ninguna sesión activa"
                    )
                } finally {
                    diagScan?.recycle()
                }
                return
            }

            // (b) Arrancó pero no avanza. Cubre "esperando Wi-Fi", "descarga
            //     pausada" y el equipo que se quedó sin espacio a mitad de camino.
            val lastMove = maxOf(
                PlayUpdateSessionWatcher.lastProgressAt,
                PlayUpdateSessionWatcher.sawSessionAt
            )
            if (lastMove > 0L && now - lastMove > DOWNLOAD_STALL_MS) {
                Log.w(TAG, "Descarga sin avance por ${(now - lastMove) / 1000}s para $updatingPkg")
                val diagScan = safeScanPlayStore()
                try {
                    finishUpdateWithBestReason(
                        ctx, updatingPkg, diagScan,
                        UpdateFlowManager.RESULT_ERROR,
                        "La descarga de ${UpdateFlowManager.appLabel(ctx, updatingPkg)} no avanzó. Revisá la conexión y el espacio libre.",
                        "Descarga estancada en ${if (pct >= 0) "$pct%" else "sin progreso"} durante ${(now - lastMove) / 1000}s"
                    )
                } finally {
                    diagScan?.recycle()
                }
                return
            }

            val progressText = if (pct >= 0) "Descargando... $pct%" else
                (UpdateFlowManager.currentDetail(ctx)
                    ?: if (UpdateFlowManager.isInstallMode(ctx)) "Descargando la app..." else "Descargando actualización...")
            UpdateFlowManager.setStage(
                ctx, UpdateFlowManager.STAGE_DOWNLOADING, progressText,
                progress = if (pct >= 0) pct else null
            )
            return
        }

        // ── 2-bis. ¿El celular está bloqueado? (26/10/2026, B.97) ──
        //
        // Todo lo que sigue necesita VER y TOCAR la ficha de Google Play, y con la
        // pantalla de bloqueo puesta no se puede: Play Store queda detrás del keyguard.
        // Antes el flujo tapaba igual la pantalla —el overlay es una ventana de
        // accesibilidad y queda POR ENCIMA del keyguard y de la barra de navegación (capa
        // 31 contra 17, WindowManagerPolicy de AOSP)—, el usuario no podía desbloquear, y
        // a los 75 s se cerraba con "Google Play no se abrió". Una de las causas de "en
        // algunos celulares no actualiza": dependía de si el teléfono estaba bloqueado
        // cuando llegaba el pedido. Ahora se espera, sin tapar nada, con un aviso en la
        // pantalla de bloqueo, y lo esperado no cuenta para los frenos. Una descarga ya
        // empezada no pasa por acá: sigue sola con el celular bloqueado (paso 2).
        if (UpdateFlowManager.isKeyguardLocked(ctx)) {
            if (updateSessionLockedSince == 0L) {
                updateSessionLockedSince = now
                val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                UpdateFlowManager.step(
                    ctx, UpdateStepLog.WARN,
                    "El celular está bloqueado: espero a que lo desbloqueen para seguir con Google Play " +
                        "(la pantalla no se tapa, para que se pueda desbloquear)."
                )
                val gerundio = if (UpdateFlowManager.isInstallMode(ctx)) "Instalando" else "Actualizando"
                UpdateFlowManager.notifyUser(
                    ctx, "$gerundio $label",
                    "Desbloqueá el celular para que LockSuite termine de ${UpdateFlowManager.verb(ctx)} $label.", null, ongoing = true
                )
            }
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_WAITING_UNLOCK)
            return
        }
        if (updateSessionLockedSince != 0L) {
            val bloqueadoMs = (now - updateSessionLockedSince).coerceAtLeast(0L)
            updateSessionLockedSince = 0L
            updateSessionStartTime += bloqueadoMs
            if (updateSessionTreeSeenAt > 0L) updateSessionTreeSeenAt += bloqueadoMs
            if (updateSessionRenderedAt > 0L) updateSessionRenderedAt += bloqueadoMs
            if (updateSessionQueuedSince > 0L) updateSessionQueuedSince += bloqueadoMs
            UpdateFlowManager.cancelUserNotification(ctx)
            UpdateFlowManager.step(
                ctx, UpdateStepLog.INFO,
                "Desbloqueado después de ${bloqueadoMs / 1000} s: sigo con Google Play."
            )
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_WAITING_STORE, "Esperando a Google Play...")
            UpdateFlowManager.showOverlay(ctx, updatingPkg, UpdateFlowManager.STAGE_WAITING_STORE)
            lastStoreRelaunchAt = now
            updateSessionRelaunchedSinceCheck = true
            noteStoreRelaunch("se desbloqueó el celular")
            UpdateFlowManager.openStore(ctx, updatingPkg)
            return
        }

        // ── 3. Árbol de Play Store ──
        val root = findPlayStoreRoot()
        if (root == null) {
            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_WAITING_STORE,
                "Esperando a Google Play...")
            if (now - updateSessionStartTime > 6_000L) {
                // B.99: antes de reabrirla, medir por qué no está (y decirlo). Si algo la
                // vuelve a bloquear cada vez, esto cierra el flujo con ese motivo.
                if (diagnoseMissingStore(ctx, updatingPkg)) return
                relaunchStoreIfDue(ctx, updatingPkg, now, "Google Play no estaba al frente")
            }
            // Si Play Store nunca aparece, el freno por estancamiento tiene que
            // poder actuar igual. Antes este `return` también lo salteaba.
            if (now - updateSessionStartTime > UPDATE_STALL_MS) {
                val porQue = updateSessionAbsenceWhy
                finishUpdateWithBestReason(
                    ctx, updatingPkg, null,
                    UpdateFlowManager.RESULT_STORE_ERROR,
                    "Google Play no se abrió en este equipo." + (if (porQue != null) " ($porQue)" else ""),
                    "La ventana de Play Store nunca apareció en ${UPDATE_STALL_MS / 1000}s" +
                        (if (porQue != null) ": $porQue" else "")
                )
            }
            return
        }

        try {
            if (updateSessionTreeSeenAt == 0L) updateSessionTreeSeenAt = now

            // Escanear el árbol de nodos de Play Store, midiendo contra la ventana real
            val (screenW, screenH) = playStoreBounds(root)
            val unansweredBefore = frozenGuard.unanswered
            val scan = PlayButtonFinder.scan(root, screenW, screenH, resources.displayMetrics.density, ::childOf)
            try {
                // Google Play se colgó en medio de la lectura: con media ficha no se decide nada.
                if (frozenGuard.unanswered != unansweredBefore) return
                UpdateFlowManager.reportDebugLabels(ctx, scan.debugLabels)

                if (scan.rendered && updateSessionRenderedAt == 0L) updateSessionRenderedAt = now
                // B.99: con la ficha dibujada, Google Play está de verdad: la próxima vez que haya
                // que traerla de vuelta (el usuario tocó Inicio) es rápido otra vez.
                if (scan.rendered) {
                    updateSessionStoreMisses = 0
                    updateSessionLastFront = null
                    updateSessionAbsenceWhy = null
                }

                val hasDefiniteUpdate = scan.actions.any { it.score >= PlayButtonFinder.SCORE_WORD - 20 }
                val hasPositionalAction = scan.actions.any {
                    it.score < PlayButtonFinder.SCORE_WORD - 20 && candidateKey(it) !in updateSessionTriedKeys
                }
                val hasOpenButton = scan.opens.isNotEmpty()

                // ── 3-ter. ¿Google Play está descargando? (corregido el 26/10/2026, B.97) ──
                //
                // Antes CUALQUIER barra de progreso en pantalla se leía como "ya está
                // descargando": no se apretaba nada y se esperaba. Pero la ficha tiene barras que
                // no son descargas —las capturas y el video de la app mientras cargan, la ficha
                // misma mientras se dibuja—, y si una quedaba girando el flujo mostraba
                // "Descargando…" sin haber apretado nunca "Actualizar", hasta el watchdog de 10
                // minutos. Otra causa de "en algunos celulares no actualiza".
                //
                // Ahora: si hay un "Actualizar" a la vista, NO está descargando (mientras baja, en
                // su lugar está "Cancelar"), y se aprieta. Sin "Actualizar", cuenta como descarga
                // una barra después de haber apretado algo, o una en la fila de botones de una
                // ficha ya dibujada (Play Store actualizando la app por su cuenta). Y una descarga
                // que no avanza tiene su propio tope (QUEUED_STALL_MS), que antes no existía.
                val progresoDeDescarga = when {
                    !scan.sawProgressBar -> false
                    hasDefiniteUpdate -> false
                    updateSessionCandidatesTried > 0 -> true
                    else -> scan.progressInBand && scan.rendered
                }
                if (progresoDeDescarga) {
                    if (scan.diagnosis == PlayButtonFinder.Diagnosis.WAITING_NETWORK) {
                        // "Esperando Wi-Fi": no va a arrancar sola, así que se dice ahora y no en 4
                        // minutos. Pero recién cuando se SOSTIENE unos segundos: al cambiar de red,
                        // Google Play hace parpadear "esperando red" en una descarga que sigue sola.
                        if (updateSessionWaitNetSince == 0L) {
                            updateSessionWaitNetSince = now
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.WARN,
                                "Google Play muestra «${scan.diagnosisEvidence ?: "esperando red"}». Si sigue así unos segundos, cierro avisando."
                            )
                        } else if (now - updateSessionWaitNetSince > WAITING_NETWORK_CONFIRM_MS) {
                            val diag = diagnosisResult(ctx, updatingPkg, scan.diagnosis, scan.diagnosisEvidence)
                            if (diag != null) {
                                UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                                UpdateFlowManager.finish(ctx, diag.first, diag.second, diag.third)
                                return
                            }
                        }
                    } else {
                        updateSessionWaitNetSince = 0L
                    }
                    val pctFila = scan.bandProgressPct
                    // Los números de la pantalla ("12 MB de 30 MB"): hay versiones de Play Store
                    // cuya barra no informa el valor a la Accesibilidad, pero el texto avanza.
                    val numeros = scan.progressSignature
                    var seMovio = false
                    if (updateSessionQueuedSince == 0L) {
                        updateSessionQueuedSince = now
                        updateSessionBandPct = pctFila
                        updateSessionProgressSig = numeros
                        UpdateFlowManager.step(
                            ctx, UpdateStepLog.INFO,
                            if (updateSessionCandidatesTried > 0) "Después de apretar aparece una barra de progreso: espero la descarga."
                            else "Google Play ya está bajando esta app por su cuenta: espero."
                        )
                    } else if ((pctFila >= 0 && pctFila != updateSessionBandPct) ||
                        (numeros.isNotEmpty() && numeros != updateSessionProgressSig)
                    ) {
                        // Avanza (la barra o los números): es una descarga de verdad, no una cola
                        // trabada. Si algo de la pantalla cambió por otro motivo se espera de más
                        // (hasta el watchdog), nunca se corta una descarga que anda.
                        updateSessionBandPct = pctFila
                        updateSessionProgressSig = numeros
                        updateSessionQueuedSince = now
                        seMovio = true
                    }
                    if (pctFila >= 0) {
                        UpdateFlowManager.setStage(
                            ctx, UpdateFlowManager.STAGE_DOWNLOADING, "Descargando... $pctFila%", progress = pctFila
                        )
                    } else if (seMovio || UpdateFlowManager.currentStage(ctx) == UpdateFlowManager.STAGE_DOWNLOADING) {
                        // Se mueve pero sin porcentaje legible: se dice "descargando", no "en cola".
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_DOWNLOADING)
                    } else {
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_QUEUED)
                    }
                    if (now - updateSessionQueuedSince > QUEUED_STALL_MS) {
                        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                        finishUpdateWithBestReason(
                            ctx, updatingPkg, scan,
                            UpdateFlowManager.RESULT_STORE_ERROR,
                            "Google Play dejó la descarga de $label en espera y no arrancó (otra descarga en curso, " +
                                "sin Wi-Fi o pausada). Probá de nuevo más tarde.",
                            "Progreso ${if (pctFila >= 0) "detenido en $pctFila%" else "sin valor (en cola)"}, sin cambios en " +
                                "los números de la pantalla y sin sesión de instalación durante ${(now - updateSessionQueuedSince) / 1000}s"
                        )
                    }
                    return
                }
                if (updateSessionQueuedSince != 0L) {
                    updateSessionQueuedSince = 0L
                    updateSessionBandPct = -1
                    updateSessionProgressSig = ""
                }
                updateSessionWaitNetSince = 0L

                // ── 3-bis. Pantalla de error de Play Store reconocida ──
                //
                // Va antes de cualquier clic: en la pantalla de "sin espacio" el único
                // botón grande abre el administrador de almacenamiento del sistema, y
                // apretarlo saca al usuario de la tienda con la pantalla todavía tapada.
                //
                // B.101 — en una INSTALACIÓN, si la ficha muestra un "Instalar" claro y todavía no
                // se apretó nada, un texto corto suelto ("sign in", "not found", "something went
                // wrong") es casi seguro un comentario de otro usuario más abajo en la ficha, no
                // una pantalla de error: en una app nueva se ven opiniones y en una actualización
                // casi no. Una pantalla de error de verdad no tiene el botón Instalar en el
                // encabezado, y lo que aparece DESPUÉS de apretar (sin espacio, sin cuenta) se
                // sigue diagnosticando igual.
                val fichaNormalConInstalar = UpdateFlowManager.isInstallMode(ctx) &&
                    hasDefiniteUpdate && updateSessionCandidatesTried == 0
                if (scan.diagnosis != PlayButtonFinder.Diagnosis.NONE && !fichaNormalConInstalar) {
                    val diag = diagnosisResult(ctx, updatingPkg, scan.diagnosis, scan.diagnosisEvidence)
                    if (diag != null) {
                        Log.w(TAG, "Play Store: ${scan.diagnosis} para $updatingPkg (${scan.diagnosisEvidence})")
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                        UpdateFlowManager.finish(ctx, diag.first, diag.second, diag.third)
                        return
                    }
                }

                val cooledDown = now - updateSessionLastClickAt > CANDIDATE_WAIT_MS
                val renderedFor = if (updateSessionRenderedAt > 0L) now - updateSessionRenderedAt else 0L
                val waitedForCard = now - updateSessionTreeSeenAt
                val sinceLastClick = if (updateSessionLastClickAt > 0L) now - updateSessionLastClickAt else 0L

                val nextStep = PlayButtonFinder.decideNextStep(
                    hasDefiniteAction = hasDefiniteUpdate,
                    hasPositionalAction = hasPositionalAction,
                    hasDialog = scan.dialogs.isNotEmpty(),
                    hasDismissal = scan.dismissals.isNotEmpty(),
                    hasOpen = hasOpenButton,
                    rendered = scan.rendered,
                    hasScrollable = scan.scrollable != null,
                    sawProgress = scan.sawProgressBar,
                    cooledDown = cooledDown,
                    candidatesTried = updateSessionCandidatesTried,
                    maxCandidates = MAX_CANDIDATES,
                    dismissalsCount = updateSessionDismissalsCount,
                    maxDismissals = MAX_DISMISSALS,
                    scrolls = updateSessionScrolls,
                    maxScrolls = MAX_UPDATE_SCROLLS,
                    relaunches = updateSessionRelaunches,
                    maxRelaunches = 3,
                    waitedForCardMs = waitedForCard,
                    renderedForMs = renderedFor,
                    sinceLastClickMs = sinceLastClick,
                    elapsedMs = now - updateSessionStartTime,
                    cardGiveupMs = UPDATE_CARD_GIVEUP_MS,
                    cardRenderMs = UPDATE_CARD_RENDER_MS,
                    upToDateGraceMs = UPDATE_UP_TO_DATE_GRACE_MS,
                    stallMs = UPDATE_STALL_MS
                )

                when (nextStep) {
                    PlayButtonFinder.AutoStep.CLICK_DIALOG -> {
                        val d = scan.dialogs.first()
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_CONFIRMING, "Confirmando descarga...")
                        if (performClickOnNode(d.node)) {
                            updateSessionLastClickAt = now
                            Log.i(TAG, "Clic en diálogo: ${d.reason}")
                            UpdateFlowManager.step(ctx, UpdateStepLog.ACT, "Confirmé el diálogo de Google Play: «${nodeLabel(d.node)}» (${d.reason}).")
                        } else {
                            updateSessionLastClickAt = now - CANDIDATE_WAIT_MS + 1_200L
                            UpdateFlowManager.step(ctx, UpdateStepLog.WARN, "No pude apretar el botón del diálogo «${nodeLabel(d.node)}».")
                        }
                        return
                    }
                    PlayButtonFinder.AutoStep.DISMISS_OVERLAY -> {
                        val d = scan.dismissals.first()
                        updateSessionDismissalsCount++
                        if (performClickOnNode(d.node)) {
                            updateSessionLastClickAt = now
                            Log.i(TAG, "Cerrando aviso emergente de Google Play: ${d.reason}")
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.ACT,
                                "Cerré aviso emergente de Google Play: «${nodeLabel(d.node)}» (${d.reason})."
                            )
                            return
                        } else {
                            updateSessionLastClickAt = now - CANDIDATE_WAIT_MS + 1_200L
                            UpdateFlowManager.step(
                                ctx, UpdateStepLog.WARN,
                                "No pude cerrar aviso emergente «${nodeLabel(d.node)}»."
                            )
                        }
                    }
                    PlayButtonFinder.AutoStep.CLICK_DEFINITE_ACTION,
                    PlayButtonFinder.AutoStep.CLICK_POSITIONAL -> {
                        val minScore = if (nextStep == PlayButtonFinder.AutoStep.CLICK_DEFINITE_ACTION) {
                            PlayButtonFinder.SCORE_WORD - 20
                        } else {
                            0
                        }
                        val next = scan.actions.firstOrNull {
                            it.score >= minScore &&
                                PlayButtonFinder.shouldAllowCandidateWhenOpenVisible(it.score, hasOpenButton) &&
                                candidateKey(it) !in updateSessionTriedKeys
                        }
                        if (next != null) {
                            updateSessionTriedKeys.add(candidateKey(next))
                            updateSessionCandidatesTried++
                            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_LOOKING_BUTTON, "Iniciando descarga...")
                            if (performClickOnNode(next.node)) {
                                updateSessionLastClickAt = now
                                Log.i(TAG, "Candidato ${updateSessionCandidatesTried}/${MAX_CANDIDATES}: ${next.reason}")
                                UpdateFlowManager.step(
                                    ctx, UpdateStepLog.ACT,
                                    "Apreté «${nodeLabel(next.node)}» (intento $updateSessionCandidatesTried de $MAX_CANDIDATES: ${next.reason})."
                                )
                            } else {
                                updateSessionLastClickAt = now - CANDIDATE_WAIT_MS + 1_200L
                                UpdateFlowManager.step(
                                    ctx, UpdateStepLog.WARN,
                                    "No pude apretar «${nodeLabel(next.node)}» (intento $updateSessionCandidatesTried de $MAX_CANDIDATES)."
                                )
                            }
                            return
                        }
                    }
                    PlayButtonFinder.AutoStep.WAIT_RENDER -> {
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_WAITING_STORE, "Esperando a Google Play...")
                        return
                    }
                    PlayButtonFinder.AutoStep.SCROLL -> {
                        if (now - updateSessionLastScrollAt > SCROLL_COOLDOWN_MS) {
                            val scrollable = scan.scrollable
                            if (scrollable != null) {
                                updateSessionScrolls++
                                updateSessionLastScrollAt = now
                                UpdateFlowManager.setStage(
                                    ctx, UpdateFlowManager.STAGE_LOOKING_BUTTON,
                                    if (UpdateFlowManager.isInstallMode(ctx)) "Buscando el botón Instalar..." else "Buscando actualización..."
                                )
                                try {
                                    act(scrollable, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                                    Log.i(TAG, "Desplazando la ficha ($updateSessionScrolls/$MAX_UPDATE_SCROLLS) para encontrar el botón")
                                    UpdateFlowManager.step(
                                        ctx, UpdateStepLog.ACT,
                                        "No veo el botón: bajé la ficha para buscarlo ($updateSessionScrolls de $MAX_UPDATE_SCROLLS)."
                                    )
                                } catch (e: Exception) {
                                    Log.w(TAG, "No se pudo desplazar la ficha: ${e.message}")
                                }
                                return
                            }
                        }
                    }
                    PlayButtonFinder.AutoStep.UP_TO_DATE -> {
                        val label = UpdateFlowManager.appLabel(ctx, updatingPkg)
                        if (UpdateFlowManager.isInstallMode(ctx)) {
                            if (updateSessionCandidatesTried > 0 && updateSessionRelaunches < 2) {
                                noteStoreRelaunch("pantalla con 'Abrir' tras intentos de clic en modo instalación")
                                UpdateFlowManager.openStore(ctx, updatingPkg)
                                updateSessionTreeSeenAt = now
                                updateSessionRenderedAt = 0L
                                return
                            }
                            Log.w(TAG, "Instalando $updatingPkg: Google Play muestra 'Abrir' pero el sistema no ve el paquete")
                            UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                            UpdateFlowManager.finish(
                                ctx, UpdateFlowManager.RESULT_ERROR,
                                "Google Play dice que $label ya está instalada, pero el sistema no la encuentra (puede estar oculta por una regla).",
                                "Ficha con 'Abrir' y paquete no visible para el sistema"
                            )
                            return
                        }
                        Log.i(TAG, "App $updatingPkg ya está al día (botón Abrir visible, sin Actualizar)")
                        UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_FINISHING)
                        UpdateFlowManager.finish(
                            ctx, UpdateFlowManager.RESULT_UP_TO_DATE,
                            "$label ya está actualizada.", "Ficha con 'Abrir' y sin 'Actualizar'"
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.RELAUNCH_WRONG_SCREEN -> {
                        noteStoreRelaunch("sin progreso tras probar botones; reabro la ficha")
                        updateSessionTriedKeys.clear()
                        updateSessionCandidatesTried = 0
                        updateSessionScrolls = 0
                        updateSessionTreeSeenAt = now
                        updateSessionRenderedAt = 0L
                        updateSessionLastClickAt = now
                        UpdateFlowManager.openStore(ctx, updatingPkg)
                        return
                    }
                    PlayButtonFinder.AutoStep.NOT_AVAILABLE -> {
                        Log.w(TAG, "Ficha de $updatingPkg sin botones reconocibles. Labels: ${scan.debugLabels}")
                        finishUpdateWithBestReason(
                            ctx, updatingPkg, scan,
                            UpdateFlowManager.RESULT_NOT_AVAILABLE,
                            if (UpdateFlowManager.isInstallMode(ctx))
                                "No se encontró el botón Instalar de ${UpdateFlowManager.appLabel(ctx, updatingPkg)} en Google Play."
                            else
                                "No se encontró el botón de actualizar de ${UpdateFlowManager.appLabel(ctx, updatingPkg)} en Google Play.",
                            "Ficha dibujada (${scan.renderedNodes} nodos con texto) sin candidatos reconocibles"
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.STALLED -> {
                        Log.w(TAG, "Actualización estancada para $updatingPkg. Labels: ${scan.debugLabels}")
                        finishUpdateWithBestReason(
                            ctx, updatingPkg, scan,
                            UpdateFlowManager.RESULT_ERROR,
                            "No se pudo ${UpdateFlowManager.verb(ctx)} ${UpdateFlowManager.appLabel(ctx, updatingPkg)}.",
                            "Estancado ${UPDATE_STALL_MS / 1000}s tras probar $updateSessionCandidatesTried candidatos"
                        )
                        return
                    }
                    PlayButtonFinder.AutoStep.WAIT -> Unit
                }

                UpdateFlowManager.setStage(ctx, UpdateFlowManager.STAGE_LOOKING_BUTTON,
                    if (UpdateFlowManager.isInstallMode(ctx)) "Buscando el botón Instalar..." else "Buscando actualización...")
            } finally {
                scan.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    /**
     * Escaneo puntual de la pantalla de Play Store para adjuntar un diagnóstico a
     * un cierre. Devuelve null si la ventana ya no está: cerrar sin diagnóstico es
     * aceptable, quedarse colgado no. Quien llama debe reciclar el resultado.
     */
    private fun safeScanPlayStore(): PlayButtonFinder.Result? {
        val root = findPlayStoreRoot() ?: return null
        return try {
            val (w, h) = playStoreBounds(root)
            PlayButtonFinder.scan(root, w, h, resources.displayMetrics.density, ::childOf)
        } catch (e: Exception) {
            null
        } finally {
            root.recycle()
        }
    }

    private var pendingPlayUpdatePkg: String? = null
    private val playUpdateScanRunnable = Runnable {
        com.ejemplo.locksuite.util.Safe.guard("a11y.playUpdateScan") {
            val ctx = applicationContext
            val pkg = pendingPlayUpdatePkg ?: UpdateFlowManager.currentPackage(ctx)
            if (!pkg.isNullOrBlank() && UpdateFlowManager.isPlayStoreFlowRunning(ctx)) {
                scanAndAct(pkg)
            }
        }
    }

    private fun handlePlayStoreAutoUpdate(event: AccessibilityEvent, updatingPkg: String) {
        pendingPlayUpdatePkg = updatingPkg
        mainHandler.removeCallbacks(playUpdateScanRunnable)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            scanAndAct(updatingPkg)
        } else {
            mainHandler.postDelayed(playUpdateScanRunnable, PLAY_UPDATE_DEBOUNCE_MS)
        }
    }

    /**
     * Wake lock de la actualización. Antes se creaba uno NUEVO cada vez que llegaba un
     * evento con la pantalla apagada y nunca se liberaba a mano: quedaban wake locks
     * apilados venciendo solos a los 15 s. Ahora hay uno solo, reutilizado y liberado.
     */
    private var updateWakeLock: PowerManager.WakeLock? = null

    private fun ensureScreenOnForUpdate() {
        try {
            if (powerManager.isInteractive) return
            val existing = updateWakeLock
            if (existing != null && existing.isHeld) return

            @Suppress("DEPRECATION")
            val wakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "LockSuite:UpdateWakeLock"
            )
            wakeLock.acquire(15_000L)
            updateWakeLock = wakeLock
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo encender pantalla para actualización: ${e.message}")
        }
    }

    private fun releaseUpdateWakeLock() {
        try {
            updateWakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            // ignorado: el wake lock puede haber vencido solo
        }
        updateWakeLock = null
    }

    /**
     * Sube por el árbol buscando un nodo que acepte el clic.
     * El recorrido está topeado en CLICK_PARENT_DEPTH niveles: sin tope, un
     * texto suelto podía terminar clickeando el contenedor de toda la pantalla.
     */
    private fun performClickOnNode(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        var current: AccessibilityNodeInfo? = null
        try {
            try { ask(node.windowId, false) { node.refresh() } } catch (_: Exception) {}
            if (node.isClickable && node.isEnabled && act(node, AccessibilityNodeInfo.ACTION_CLICK)) return true

            current = parentOf(node)
            var level = 0
            while (current != null && level < CLICK_PARENT_DEPTH) {
                if (current.isClickable && current.isEnabled && act(current, AccessibilityNodeInfo.ACTION_CLICK)) return true
                val next = parentOf(current)
                current.recycle()
                current = next
                level++
            }

            if (node.isEnabled) {
                act(node, AccessibilityNodeInfo.ACTION_FOCUS)
                if (act(node, AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error en performClickOnNode: ${e.message}")
        } finally {
            try {
                current?.recycle()
            } catch (_: Exception) { }
        }
        return false
    }

    /** Que no quede el ciclo del portal cautivo girando si el servicio se va. */
    private fun stopCaptiveWatch() {
        mainHandler.removeCallbacks(captiveTickRunnable)
        captiveOpenedAt = 0L
        captivePortalPkg = null
        captiveCustomTabActive = false
        captiveLastActivityAt = 0L
        captiveValidatedAt = 0L
        setScrollEventsEnabled(false)
    }

    private fun statusBarHeightPx(): Int {
        if (surgicalStatusBarHeightPx >= 0) return surgicalStatusBarHeightPx
        val px = try {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        } catch (_: Exception) {
            0
        }
        surgicalStatusBarHeightPx = px
        return px
    }

    private fun inspectSurgicalWindows(realH: Int): Pair<Boolean, Boolean> {
        var hasOtherAppSplitWindow = false
        var hasBackingListingWindow = false
        var focusedVendingHeight = Int.MAX_VALUE
        var vendingWindowCount = 0
        try {
            val winList = windowList()
            for (w in winList) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val wRoot = try { rootOf(w) } catch (_: Exception) { null } ?: continue
                try {
                    val wPkg = wRoot.packageName?.toString().orEmpty()
                    if (wPkg == PKG_PLAY_STORE) {
                        vendingWindowCount++
                        if (w.isFocused) {
                            val r = Rect()
                            w.getBoundsInScreen(r)
                            if (!r.isEmpty) focusedVendingHeight = r.height()
                        }
                    } else if (wPkg != PlayStoreSurgicalPolicy.PKG_GMS &&
                        wPkg != PlayStoreSurgicalPolicy.PKG_GSF_LOGIN &&
                        !isSystemOrInputPackage(wPkg) &&
                        !isLauncherPackage(wPkg)
                    ) {
                        hasOtherAppSplitWindow = true
                    }
                } finally {
                    try { wRoot.recycle() } catch (_: Exception) {}
                }
            }
            if (vendingWindowCount >= 2 && focusedVendingHeight < (realH * 0.88f).toInt()) {
                hasBackingListingWindow = true
            }
        } catch (_: Exception) {
        }
        return hasOtherAppSplitWindow to hasBackingListingWindow
    }

    private fun evaluateSurgicalPlayStoreScreen(fromTicker: Boolean, fromScroll: Boolean) {
        val ctx = applicationContext
        if (!PlayStoreSurgicalManager.shouldMonitorOverlay(ctx) || !::overlayManager.isInitialized) return

        val now = SystemClock.elapsedRealtime()
        val minGap = if (fromScroll) 90L else 120L
        if (!fromTicker && now - lastSurgicalEvalAt < minGap) return
        lastSurgicalEvalAt = now

        val targetPkg = PlayStoreSurgicalManager.currentPackage(ctx) ?: return
        val phase = PlayStoreSurgicalManager.getPhase(ctx)
        val elapsed = if (surgicalSessionStartedAtMs > 0L) (now - surgicalSessionStartedAtMs).coerceAtLeast(0L) else 0L

        val match = findWindowRootForPackages(
            setOf(PKG_PLAY_STORE, PlayStoreSurgicalPolicy.PKG_GMS, PlayStoreSurgicalPolicy.PKG_GSF_LOGIN),
            allowActiveFallback = true
        )
        if (match == null) {
            val front = try { frontRoot() } catch (_: Exception) { null }
            val frontPkg = front?.packageName?.toString()
            if (front != null) try { front.recycle() } catch (_: Exception) {}
            if (frontPkg != null) {
                when {
                    frontPkg == targetPkg -> PlayStoreSurgicalManager.onTargetAppOpened(ctx)
                    frontPkg == LOCKSUITE_PKG && (phase != PlayStoreSurgicalPolicy.Phase.LAUNCHING || elapsed >= 1_500L) ->
                        PlayStoreSurgicalManager.exitPlayStore(ctx, "Usuario volvió a LockSuite", returnToStore = false)
                    isLauncherPackage(frontPkg) && (phase != PlayStoreSurgicalPolicy.Phase.LAUNCHING || elapsed >= 1_200L) ->
                        PlayStoreSurgicalManager.exitPlayStore(ctx, "Usuario salió al inicio", returnToStore = false)
                    isBrowserPackage(frontPkg) -> {
                        if (phase == PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        } else {
                            PlayStoreSurgicalManager.exitPlayStore(ctx, "Escape al navegador ($frontPkg)", returnToStore = true)
                        }
                    }
                    !isSystemOrInputPackage(frontPkg) &&
                        frontPkg != "com.android.systemui" &&
                        frontPkg != "com.google.android.packageinstaller" &&
                        frontPkg != "com.android.packageinstaller" &&
                        (phase != PlayStoreSurgicalPolicy.Phase.LAUNCHING || elapsed >= 1_200L) ->
                        PlayStoreSurgicalManager.exitPlayStore(ctx, "Cambio de app ($frontPkg)", returnToStore = false)
                }
            }
            return
        }

        val root = match.first
        val windowPkg = root.packageName?.toString() ?: ""
        try {
            val winBounds = Rect()
            root.getBoundsInScreen(winBounds)
            val realW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
            val realH = realScreenHeightPx().coerceAtLeast(1)
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            val (hasSplit, hasBackingListing) = inspectSurgicalWindows(realH)

            // Solo cuenta lo que quede sin contestar de Google Play: otra ventana colgada no apaga esta guardia.
            val unansweredBefore = frozenGuard.unanswered
            val nodes = ArrayList<PlayStoreSurgicalPolicy.NodeSnapshot>(128)
            val maxNodes = 350
            val maxDepth = 30
            val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            val obtained = ArrayList<AccessibilityNodeInfo>(96)
            val r = Rect()
            try {
                stack.add(root to 0)
                var visited = 0
                while (stack.isNotEmpty() && visited < maxNodes) {
                    val (n, depth) = stack.removeFirst()
                    visited++
                    try {
                        n.getBoundsInScreen(r)
                        val txt = n.text?.toString()?.trim().orEmpty()
                        val desc = n.contentDescription?.toString()?.trim().orEmpty()
                        val cls = n.className?.toString().orEmpty()
                        val vid = n.viewIdResourceName.orEmpty()
                        val isHeading = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            try { n.isHeading } catch (_: Exception) { false }
                        } else {
                            false
                        }
                        val interesting = txt.isNotEmpty() || desc.isNotEmpty() ||
                            n.isEditable || cls.endsWith("EditText", ignoreCase = true) ||
                            n.isClickable || n.isScrollable
                        if (interesting && !r.isEmpty) {
                            nodes.add(
                                PlayStoreSurgicalPolicy.NodeSnapshot(
                                    text = if (txt.length <= 160) txt else txt.substring(0, 160),
                                    contentDescription = if (desc.length <= 160) desc else desc.substring(0, 160),
                                    className = cls,
                                    viewId = vid,
                                    left = r.left,
                                    top = r.top,
                                    right = r.right,
                                    bottom = r.bottom,
                                    isClickable = n.isClickable,
                                    isEditable = n.isEditable,
                                    isScrollable = n.isScrollable,
                                    isSelected = n.isSelected,
                                    isHeading = isHeading
                                )
                            )
                        }
                        if (depth < maxDepth) {
                            val cc = n.childCount
                            for (i in 0 until cc) {
                                if (obtained.size >= maxNodes) break
                                val ch = childOf(n, i) ?: continue
                                obtained.add(ch)
                                stack.addLast(ch to (depth + 1))
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } finally {
                for (o in obtained) {
                    try { o.recycle() } catch (_: Exception) {}
                }
            }

            // Google Play se colgó en medio de la lectura: con media ficha no se decide nada (la próxima vuelta la relee).
            if (frozenGuard.unanswered != unansweredBefore) return

            val snapshot = PlayStoreSurgicalPolicy.ScreenSnapshot(
                packageName = windowPkg,
                windowLeft = if (!winBounds.isEmpty) winBounds.left else 0,
                windowTop = if (!winBounds.isEmpty) winBounds.top else 0,
                windowRight = if (!winBounds.isEmpty) winBounds.right else realW,
                windowBottom = if (!winBounds.isEmpty) winBounds.bottom else realH,
                screenWidthPx = realW,
                screenHeightPx = realH,
                density = density,
                statusBarHeightPx = statusBarHeightPx(),
                nodes = nodes,
                hasOtherAppSplitWindow = hasSplit,
                hasBackingListingWindow = hasBackingListing,
                fromScrollEvent = fromScroll || (now - lastSurgicalScrollAt in 0..250L)
            )

            val aliases = surgicalKnownAliases.ifEmpty { PlayStoreSurgicalManager.currentAliases(ctx) }
            val state = PlayStoreSurgicalPolicy.SessionState(
                targetPackage = targetPkg,
                knownAliases = aliases,
                phase = phase,
                anchoredTitle = surgicalAnchoredTitle,
                anchoredDeveloper = surgicalAnchoredDeveloper,
                anchoredHeaderTopPx = surgicalAnchoredHeaderTopPx,
                anchoredHeaderBottomPx = surgicalAnchoredHeaderBottomPx,
                anchoredWindowWidthPx = surgicalAnchoredWindowWidthPx,
                previousAnchoredTitle = surgicalPreviousAnchoredTitle,
                elapsedSinceLaunchMs = elapsed,
                missingHeaderSinceMs = surgicalMissingHeaderSinceMs,
                nowMs = now,
                userInteractedBeforeAnchor = surgicalUserInteractedBeforeAnchor,
                promoDismissAttempts = surgicalPromoDismissAttempts
            )

            val result = PlayStoreSurgicalPolicy.evaluateScreen(snapshot, state)
            when (result.decision) {
                PlayStoreSurgicalPolicy.ScreenDecision.ALLOW_LISTING -> {
                    surgicalMissingHeaderSinceMs = 0L
                    if (result.shouldAnchorNow && !result.observedTitle.isNullOrBlank()) {
                        surgicalAnchoredTitle = result.observedTitle
                        surgicalAnchoredDeveloper = result.observedDeveloper
                        surgicalAnchoredHeaderTopPx = result.observedHeaderTopPx
                        surgicalAnchoredHeaderBottomPx = result.observedHeaderBottomPx
                        surgicalAnchoredWindowWidthPx = snapshot.windowWidth
                        PlayStoreSurgicalManager.recordAnchor(targetPkg, result.observedTitle)
                        PlayStoreSurgicalManager.setPhase(ctx, PlayStoreSurgicalPolicy.Phase.LISTING)
                        com.ejemplo.locksuite.diag.DiagLog.i(
                            "play-guard",
                            "Anclado pkg=$targetPkg title=${result.observedTitle} top=${result.observedHeaderTopPx} reason=${result.reason}"
                        )
                    } else {
                        if (result.observedHeaderTopPx >= 0 &&
                            surgicalAnchoredHeaderTopPx >= 0 &&
                            snapshot.windowWidth == surgicalAnchoredWindowWidthPx &&
                            result.observedHeaderTopPx < surgicalAnchoredHeaderTopPx
                        ) {
                            surgicalAnchoredHeaderTopPx = result.observedHeaderTopPx
                            surgicalAnchoredHeaderBottomPx = result.observedHeaderBottomPx
                        }
                        if (phase == PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH &&
                            !surgicalAnchoredTitle.isNullOrBlank()
                        ) {
                            PlayStoreSurgicalManager.setPhase(ctx, PlayStoreSurgicalPolicy.Phase.LISTING)
                        }
                    }
                    if (result.hasDownloadProgress) {
                        PlayStoreSurgicalManager.noteUiDownloadProgress(ctx, result.detectedProgressPct)
                    }
                }
                PlayStoreSurgicalPolicy.ScreenDecision.ALLOW_DIALOG,
                PlayStoreSurgicalPolicy.ScreenDecision.ALLOW_ERROR_SCREEN -> {
                    surgicalMissingHeaderSinceMs = 0L
                }
                PlayStoreSurgicalPolicy.ScreenDecision.PASS_THROUGH_AUTH -> {
                    surgicalMissingHeaderSinceMs = 0L
                    PlayStoreSurgicalManager.setPhase(ctx, PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH)
                }
                PlayStoreSurgicalPolicy.ScreenDecision.PROMO_DISMISSABLE -> {
                    surgicalPromoDismissAttempts++
                    val clicked = clickPromoDismissButton(root, result.dismissButtonText)
                    if (!clicked && surgicalPromoDismissAttempts >= PlayStoreSurgicalPolicy.MAX_PROMO_DISMISS_ATTEMPTS) {
                        com.ejemplo.locksuite.diag.DiagLog.i("play-guard", "No se pudo cerrar promo Play ($targetPkg)")
                        Layer3Audit.anotar(ctx, "play-store", windowPkg, null, "Salida ficha Play: promo no descartada", true)
                        PlayStoreSurgicalManager.exitPlayStore(ctx, "promo_not_dismissed", returnToStore = true)
                    }
                }
                PlayStoreSurgicalPolicy.ScreenDecision.WAIT_LOADING -> {
                    if (phase == PlayStoreSurgicalPolicy.Phase.LISTING && surgicalMissingHeaderSinceMs == 0L) {
                        surgicalMissingHeaderSinceMs = now
                    }
                }
                PlayStoreSurgicalPolicy.ScreenDecision.EXIT_SCROLLED_PAST_HEADER,
                PlayStoreSurgicalPolicy.ScreenDecision.EXIT_WRONG_APP,
                PlayStoreSurgicalPolicy.ScreenDecision.EXIT_ESCAPE -> {
                    com.ejemplo.locksuite.diag.DiagLog.i(
                        "play-guard",
                        "Salida ficha Play pkg=$targetPkg phase=$phase elapsed=${elapsed}ms nodes=${nodes.size} decision=${result.decision} reason=${result.reason}"
                    )
                    Layer3Audit.anotar(
                        ctx, "play-store", windowPkg, null,
                        "Salida ficha Play (${result.decision}): ${result.reason}", true
                    )
                    PlayStoreSurgicalManager.exitPlayStore(ctx, result.reason, returnToStore = true)
                }
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun clickPromoDismissButton(root: AccessibilityNodeInfo, preferredText: String?): Boolean {
        val preferredFold = preferredText?.let { PlayStoreSurgicalPolicy.fold(it) }
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        val obtained = ArrayList<AccessibilityNodeInfo>(64)
        try {
            stack.add(root)
            var visited = 0
            while (stack.isNotEmpty() && visited < 220) {
                val n = stack.removeFirst()
                visited++
                val txt = n.text?.toString()?.trim().orEmpty()
                val desc = n.contentDescription?.toString()?.trim().orEmpty()
                val txtFold = PlayStoreSurgicalPolicy.fold(txt)
                val descFold = PlayStoreSurgicalPolicy.fold(desc)
                val matchesPreferred = !preferredFold.isNullOrEmpty() && (txtFold == preferredFold || descFold == preferredFold)
                val matchesAnyDismiss = PlayStoreSurgicalPolicy.isPromoDismissButton(txt) ||
                    PlayStoreSurgicalPolicy.isPromoDismissButton(desc)
                if (matchesPreferred || matchesAnyDismiss) {
                    if (performClickOnNode(n)) return true
                }
                val cc = n.childCount
                for (i in 0 until cc) {
                    if (obtained.size >= 220) break
                    val ch = childOf(n, i) ?: continue
                    obtained.add(ch)
                    stack.addLast(ch)
                }
            }
        } catch (_: Exception) {
        } finally {
            for (o in obtained) {
                try { o.recycle() } catch (_: Exception) {}
            }
        }
        return false
    }

    override fun onInterrupt() {
        Log.w(TAG, "⚠️ LockSuiteAccessibilityService interrumpido")
        com.ejemplo.locksuite.diag.DiagLog.w("a11y", "El sistema interrumpió el servicio de accesibilidad (onInterrupt)")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // 7/11/2026 (B.112): con red; el cuerpo original quedó en handleUnbind().
        return try {
            handleUnbind(intent)
        } catch (t: Throwable) {
            com.ejemplo.locksuite.util.Safe.report("a11y.onUnbind", t)
            false
        }
    }

    private fun handleUnbind(intent: Intent?): Boolean {
        com.ejemplo.locksuite.diag.DiagLog.w("a11y", "Servicio de accesibilidad desvinculado (onUnbind)")
        stopSurgicalMonitoring()
        PlayStoreSurgicalManager.onAccessibilityDisconnected(applicationContext)
        setScrollEventsEnabled(false)
        cancelIabRetries()
        clearActiveCustomTabWatch()
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        val appCtx = applicationContext
        try {
            Thread({
                try {
                    Thread.sleep(1200)
                    com.ejemplo.locksuite.util.AccessibilityEnforcer.reconcileNow(appCtx)
                } catch (e: Exception) {
                    Log.w(TAG, "Reconciliación al desvincular: ${e.message}")
                }
            }, "LockSuiteAccUnbind").start()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo lanzar la reconciliación de desvinculación: ${e.message}")
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        // 7/11/2026 (B.112): con red; el cuerpo original quedó en handleDestroy().
        com.ejemplo.locksuite.util.Safe.guard("a11y.onDestroy") { handleDestroy() }
    }

    private fun handleDestroy() {
        com.ejemplo.locksuite.diag.DiagLog.w("a11y", "Servicio de accesibilidad destruido (onDestroy)")
        if (instance === this) instance = null
        stopCaptiveWatch()
        stopSurgicalMonitoring()
        PlayStoreSurgicalManager.onAccessibilityDisconnected(applicationContext)

        if (keyguardReceiverRegistered) {
            try {
                unregisterReceiver(keyguardReceiver)
            } catch (_: Exception) { }
            keyguardReceiverRegistered = false
        }

        // Aviso INSTANTÁNEO de que la accesibilidad se cayó. Es la señal más confiable
        // que existe —la da el propio servicio que se está muriendo— y llega antes que
        // cualquier lectura de preferencias del sistema. Se hace en un hilo aparte
        // porque enumerar y suspender apps no puede correr en el hilo principal de un
        // servicio que se está destruyendo.
        val appCtx = applicationContext
        try {
            Thread({
                try {
                    // Una pausa corta antes de reconciliar. `onDestroy()` también se
                    // llama cuando el sistema simplemente re-vincula el servicio (por
                    // ejemplo al actualizar la app), y en ese caso vuelve solo en unos
                    // cientos de milisegundos. Sin esta pausa, cada re-vinculación
                    // suspendería todas las apps del equipo para liberarlas enseguida:
                    // otra fuente del vaivén, y de las peores. Con la pausa,
                    // `reconcileNow()` vuelve a preguntarle al sistema y, si el servicio
                    // ya volvió, no hace nada.
                    Thread.sleep(800)
                    com.ejemplo.locksuite.util.AccessibilityEnforcer.reconcileNow(appCtx)
                } catch (e: Exception) {
                    Log.w(TAG, "Reconciliación al destruir: ${e.message}")
                }
            }, "LockSuiteAccOff").start()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo lanzar la reconciliación de salida: ${e.message}")
        }
        try {
            mdmPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        } catch (e: Exception) {
            // ignorado
        }
        mainHandler.removeCallbacks(whatsappScanRunnable)
        mainHandler.removeCallbacks(mercadoPagoScanRunnable)
        mainHandler.removeCallbacks(geminiMessagesScanRunnable)
        mainHandler.removeCallbacks(santanderScanRunnable)
        mainHandler.removeCallbacks(mlClipsScanRunnable)
        cancelIabRetries()
        clearActiveCustomTabWatch()
        mainHandler.removeCallbacks(playUpdateScanRunnable)
        mainHandler.removeCallbacks(updateTickRunnable)
        mainHandler.removeCallbacks(accBounceDeferredRunnable)
        mainHandler.removeCallbacks(legalDeferredRunnable)
        mainHandler.removeCallbacks(gAccDeferredRunnable)
        mainHandler.removeCallbacks(contactPhotoDeferredRunnable)
        mainHandler.removeCallbacks(dialerTrailingScanRunnable)
        scrollEventsEnabled = false
        webViewRetryRunnables.forEach { mainHandler.removeCallbacks(it) }
        webViewRetryRunnables.clear()
        mainHandler.removeCallbacksAndMessages(null)
        releaseUpdateWakeLock()
        if (::overlayManager.isInitialized) {
            overlayManager.clearAll()
        }
    }
}
