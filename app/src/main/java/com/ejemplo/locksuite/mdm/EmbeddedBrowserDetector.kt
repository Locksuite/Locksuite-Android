package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.dns.RuleType

/**
 * DETECTOR ESTRUCTURAL Y CONTROL DE NAVEGADORES EMBEBIDOS / WEBVIEWS (B.60 → B.154)
 * ═══════════════════════════════════════════════════════════════════════════════
 *
 * Evolución de la Capa 3 inspirada en MB Smart ("IAB Finder" + modos Estándar / Estricto +
 * lista de excepciones por app + lectura de URL visible + protección anti-bucle).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * POR QUÉ EXISTE Y CÓMO EVITA ROMPER APPS NUEVAS
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * El bloqueo duro por app (`WebViewBlockManager.isBlocked`) restringe también el tráfico DNS
 * de la app en `KosherVpnService` (`isDomainAllowedForGenericApp`), lo que rompe apps legítimas
 * cuyos servidores o CDNs no coinciden con su packageName.
 *
 * Este motor separa ambos mundos: la app conserva su red normal bajo el filtro DNS global, y
 * la Capa 3 controla los WebViews y Custom Tabs en tres modos (global + por app):
 *
 *   · `off` / `allow` (Permitir) — no bloquea WebViews de esa app (equivale a "No protection"
 *     en MB Smart; útil para apps híbridas/bancarias puntuales).
 *   · `standard` (Estándar) — bloquea Chrome Custom Tabs no técnicos, navegadores embebidos con
 *     barra de direcciones o controles de navegación, y WebViews con URL visible no autorizada.
 *     Respeta WebViews internos de contenido sin controles de navegación (no rompe apps híbridas).
 *   · `strict` (Estricto) — además de lo anterior, bloquea cualquier WebView grande (≥ 45% de
 *     pantalla) salvo que verifique una URL técnica/propia permitida o una exención del sistema
 *     o de la app. Incluye protección anti-bucle para no trabar apps híbridas.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * FUNCIÓN PURA (sin imports de Android)
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Todo lo que decide vive acá con tipos puros para poder probarse en JUnit sin emulador.
 */
object EmbeddedBrowserDetector {

    /** Interruptor global del detector. Ausente en prefs = apagado hasta aplicar perfil o activar. */
    const val KEY_ENABLED = "iab_finder_enabled"

    /** Modo simulación: no bloquea, solo anota. En perfiles operativos se aplica en `false`. */
    const val KEY_SIMULATION = "iab_finder_simulation"

    /** Modo global cuando el detector está activo (`standard` o `strict`). */
    const val KEY_MODE = "iab_finder_mode"

    const val MODE_OFF = "off"
    const val MODE_STANDARD = "standard"
    const val MODE_STRICT = "strict"

    /** Modos configurables por aplicación individual. */
    const val APP_MODE_INHERIT = "inherit"
    const val APP_MODE_ALLOW = "allow"
    const val APP_MODE_STANDARD = "standard"
    const val APP_MODE_STRICT = "strict"

    /**
     * Fracción mínima de la pantalla que tiene que ocupar el WebView. Por debajo de
     * esto es un banner, un mapa embebido, un anuncio o una tarjeta: no es una
     * pantalla de navegación y no se toca.
     */
    const val FRACCION_MINIMA = 0.45f

    /** Parámetros de protección anti-bucle para apps híbridas (Cordova / Ionic / bancos). */
    const val ANTI_LOOP_WINDOW_MS = 12_000L
    const val ANTI_LOOP_MAX_BOUNCES = 2
    const val ANTI_LOOP_COOLDOWN_MS = 20_000L
    const val ANTI_LOOP_HOME_STUCK_COOLDOWN_MS = 30_000L

    enum class Modo {
        OFF,
        STANDARD,
        STRICT
    }

    enum class Veredicto {
        /** No hay WebView, o está excluido, o es demasiado chico, o el modo efectivo es OFF. */
        NO_ES_NAVEGADOR,

        /** Hay un WebView grande permitido (contenido interno sin navegación libre o URL autorizada). */
        WEBVIEW_DE_CONTENIDO,

        /** Hay un navegador embebido / Custom Tab / barra de direcciones / URL prohibida. */
        NAVEGADOR_EMBEBIDO,

        /** En modo ESTRICTO, WebView grande sin URL verificada en whitelist técnica/reglas/app. */
        WEBVIEW_BLOQUEADO_ESTRICTO
    }

    fun Veredicto.esBloqueable(): Boolean =
        this == Veredicto.NAVEGADOR_EMBEBIDO || this == Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO

    data class EffectivePlan(
        val modo: Modo,
        val simulation: Boolean
    )

    data class UrlInfo(
        val host: String,
        val path: String,
        val sanitized: String
    )

    /**
     * Retrato del árbol de vistas. Lo arma el servicio en UN recorrido, con el tope
     * de profundidad y el presupuesto de nodos del archivo.
     */
    data class Retrato(
        val packageName: String,
        /** Clase de la actividad resuelta, si se conoce. Señal estructural (B.19 p.3). */
        val activityClass: String = "",
        /** ¿La ventana actual es la del portal cautivo? La decide el servicio. */
        val esPortalCautivo: Boolean = false,
        val tieneWebView: Boolean = false,
        /** Fracción de la pantalla que ocupa el WebView más grande, 0..1. */
        val fraccionWebView: Float = 0f,
        /** `viewIdResourceName` de los nodos, ya en minúsculas. */
        val idsDeVista: List<String> = emptyList(),
        /** Texto de los campos EDITABLES visibles. */
        val textosEditables: List<String> = emptyList(),
        /** `contentDescription` de los botones/imágenes, ya en minúsculas. */
        val descripciones: List<String> = emptyList(),
        /** Ventana abierta como Custom Tab / HTML Viewer / navegador auxiliar atribuido a esta app. */
        val esCustomTab: Boolean = false,
        /** Textos encontrados en barras de dirección (`IDS_BARRA_URL` o editables) o Custom Tabs. */
        val urlsBarraDireccion: List<String> = emptyList(),
        /** URLs/hosts de solo lectura visibles en el cuarto superior de la pantalla. */
        val urlsVisiblesTop: List<String> = emptyList(),
        /** Indica si la barra de direcciones editable tiene el foco del teclado en este instante. */
        val barraEditableEnfocada: Boolean = false,
        /** Títulos cortos de la barra nativa del Custom Tab (p. ej. `title_bar`). */
        val titulosBarra: List<String> = emptyList(),
        /** Textos cortos normalizados dentro de un WebView grande (solo para escapes frameless). */
        val webViewTextosCortos: List<String> = emptyList()
    )

    /**
     * Paquetes que nunca se miran, con el motivo al lado.
     */
    private val PAQUETES_EXENTOS = mapOf(
        "com.ejemplo.locksuite.admin" to "es el panel de administración",
        "com.ejemplo.locksuite" to "es LockSuite",
        "com.android.vending" to "su flujo lo maneja UpdateFlowManager",
        "com.android.captiveportallogin" to "portal cautivo AOSP",
        "com.google.android.captiveportallogin" to "portal cautivo Google / Samsung"
    )

    /**
     * Apps que cuentan con su propia política quirúrgica de Capa 3 para WebViews internos.
     * En modo `STRICT`, sus pantallas de WebView de contenido (sin barra URL ni Custom Tab)
     * delegan a su política dedicada (`MercadoPagoOffersPolicy`, `SantanderBlockPolicy`) para
     * no romper pagos ni operatoria bancaria legítima. Si abren un navegador embebido o URL
     * prohibida, sí se bloquean.
     */
    private val PAQUETES_POLITICA_QUIRURGICA = setOf(
        "com.mercadopago.wallet",
        SantanderBlockPolicy.PKG_SANTANDER
    )

    /**
     * Paquetes críticos del sistema y autenticadores cuya UI propia no debe ser bloqueada a
     * ciegas en modo `STRICT` cuando carecen de URL visible o controles de navegador (evita
     * romper Ajustes, cuenta Google, Passkeys, instaladores o teléfono). Si abren un navegador
     * embebido con barra URL o controles, igual se bloquea (salvo actividades exentas).
     */
    private val PAQUETES_SISTEMA_SEGUROS_ESTRICTO = setOf(
        "com.google.android.gms",
        "com.android.settings",
        "com.android.systemui",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.phone",
        "com.android.incallui",
        "com.samsung.android.incallui",
        "com.android.contacts",
        "com.google.android.contacts",
        "com.samsung.android.contacts",
        "com.osp.app.signin",
        "com.samsung.android.mobileservice",
        "com.samsung.android.kgclient",
        "com.xiaomi.account",
        "com.miui.securitycenter",
        "com.google.android.gsf",
        "com.android.settings.intelligence",
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.android.providers.downloads.ui",
        "com.android.apps.work.clouddpc",
        "com.google.android.apps.work.clouddpc",
        "com.google.android.setupwizard"
    )

    /**
     * Aplicaciones cuyo WebView interno muestra contenido propio legítimo (correo, productividad,
     * billeteras/catálogo kosher), donde el usuario lee contenido propio y los enlaces externos
     * abren Custom Tabs o URLs visibles. En `STRICT` no se bloquean por el mero hecho de tener
     * WebView grande sin barra URL, pero siguen sujetas a Custom Tabs, barras URL, controles de
     * navegación y URLs prohibidas.
     */
    private val PAQUETES_WEBVIEW_INTERNO_CONOCIDO = setOf(
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.samsung.android.email.provider",
        "net.thunderbird.android",
        "com.fsck.k9",
        "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.docs",
        "com.google.android.apps.docs.editors.docs",
        "com.google.android.apps.docs.editors.sheets",
        "com.google.android.apps.docs.editors.slides",
        "com.google.android.calendar",
        "com.google.android.keep",
        "com.google.android.apps.chromecast.app",
        "com.beatmobile.ak",
        "life.channel.accurate.local.weather.forecast",
        "com.tuya.smartlife",
        "ar.com.personalpay",
        "com.ubercab"
    )

    /** Apps de correo/mensajería excluidas de detección frameless por texto (pueden citar enlaces). */
    private val PAQUETES_SIN_DETECCION_FRAMELESS = setOf(
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.samsung.android.email.provider",
        "net.thunderbird.android",
        "com.fsck.k9",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.google.android.apps.messaging",
        "com.google.android.apps.dynamite"
    )

    /**
     * Fragmentos de clase de actividad que marcan un flujo del sistema que nunca se rebota.
     */
    private val ACTIVIDADES_EXENTAS = listOf(
        "minutemaid",
        "auth.uiflows",
        "authzen",
        "signin.ui",
        "fido.u2f",
        "hybridauthenticate",
        "setupwizard",
        "com.android.settings.suggested",
        "captiveportal"
    )

    /**
     * `viewIdResourceName` que identifican una barra de direcciones real.
     * Acá NO va `search_box` ni `search_bar` para no romper buscadores propios de apps de compras.
     */
    private val IDS_BARRA_URL = listOf(
        "url_bar", "urlbar", "url_field", "url_input", "edit_url",
        "omnibox", "address_bar", "addressbar", "location_bar", "toolbar_url",
        "customtab_url", "sbrowser_url", "mozac_browser_toolbar_origin_view",
        "webview_url", "iab_url", "browser_url", "browser_address",
        "url_text", "url_view"
    )

    private val REFRESH_CONTAINER_EXCLUDES = listOf(
        "swipe_refresh", "swiperefresh", "pull_to_refresh", "pulltorefresh",
        "refresh_layout", "refreshlayout", "refresh_container"
    )

    private val FORWARD_EXCLUDES = listOf(
        "forward_message", "fast_forward", "fastforward", "reenviar",
        "forward_email", "forward_mail"
    )

    private val FORWARD_ID_MARKERS = listOf(
        "go_forward", "nav_forward", "web_forward", "browser_forward",
        "menu_forward", "btn_forward", "action_forward", "forward_button", "forward_btn"
    )

    private val FORWARD_DESC_EXACT = setOf(
        "forward", "go forward", "navigate forward",
        "adelante", "ir adelante", "navegar hacia adelante",
        "avançar", "avancar",
        "קדימה", "הבא בדפדפן"
    )

    private val RELOAD_MARKERS = listOf(
        "reload", "recargar", "volver a cargar",
        "רענון", "טען מחדש", "טעינה מחדש",
        "recarregar", "refresh"
    )

    private val OPEN_EXTERNAL_MARKERS = listOf(
        "open_in_browser", "abrir en el navegador", "open in browser",
        "open_in_new", "abrir en chrome",
        "פתח בדפדפן", "פתיחה בדפדפן", "פתח ב-chrome", "פתיחה ב-chrome",
        "abrir no navegador", "abrir no chrome"
    )

    private val STOP_LOADING_MARKERS = listOf(
        "stop_loading", "detener carga", "עצור טעינה", "parar carregamento"
    )

    private val BOOKMARK_WEB_MARKERS = listOf(
        "add_bookmark", "browser_bookmark", "bookmark_this_page", "bookmark_page",
        "agregar a marcadores", "añadir a marcadores",
        "הוסף לסימניות", "adicionar aos favoritos"
    )

    private val COPY_LINK_MARKERS = listOf(
        "copy_link", "copiar enlace", "copy_url", "copiar dirección", "copiar direccion",
        "העתק קישור", "העתקת קישור", "העתקת הקישור", "copiar link"
    )

    /** Marcadores de clase de motor Web embebido (WebView, Chromium, Crosswalk, GeckoView, Tencent X5/SMTT). */
    private val WEBVIEW_CLASS_MARKERS = listOf(
        "webview", "webkit", "chromium", "renderframe", "xwalk", "geckoview", "smtt"
    )

    /** Tokens genéricos de packageName que no identifican el dominio propio de una app. */
    private val GENERIC_PKG_TOKENS = setOf(
        "com", "org", "net", "io", "ar", "co", "il", "br", "mx", "uy", "cl", "pe", "es", "uk",
        "android", "apps", "app", "client", "passenger", "mobile", "movil", "user", "play",
        "mbanking", "wallet", "official", "free", "pro", "lite", "beta",
        "google", "samsung", "microsoft", "apple", "meta", "amazon", "xiaomi", "miui", "sec",
        "system", "application", "banking", "bank", "pay", "payment", "payments", "mail", "email",
        "chat", "music", "video", "news", "info", "life", "channel", "local", "weather",
        "forecast", "accurate", "home", "smart", "shop", "store", "market", "cloud", "digital",
        "online", "portal", "web", "browser", "search", "view", "viewer", "player", "live",
        "plus", "world", "today", "work", "business", "admin", "panel", "global", "latam",
        "arg", "esp", "isr", "usa", "dev", "gov", "gob", "edu", "site", "tech", "media"
    )

    private val NON_URL_FILE_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "txt", "rtf", "odt",
        "jpg", "jpeg", "png", "gif", "webp", "svg", "heic", "bmp", "ico",
        "mp3", "wav", "ogg", "m4a", "aac", "flac", "mp4", "mkv", "mov", "avi", "webm",
        "zip", "rar", "7z", "tar", "gz", "apk", "aab", "xapk", "apks", "apkm", "exe", "dmg",
        "json", "xml", "yaml", "yml", "log", "bak", "tmp", "vcf", "ics", "eml", "locksuite",
        "kt", "java", "js", "ts", "py", "html", "htm", "css", "php", "sh", "bat", "ps1"
    )

    private val ANDROID_PACKAGE_ROOTS = setOf(
        "com", "org", "net", "android", "androidx", "java", "kotlin"
    )

    private val INVALID_TWO_LETTER_TLDS = setOf(
        "kt", "js", "ts", "db", "gz", "xz", "jr", "dr", "mr", "ms", "sr", "st", "nd", "rd", "th"
    )

    private val COMMON_VALID_GTLDS = setOf(
        "com", "org", "net", "edu", "gov", "gob", "mil", "int", "info", "biz", "io", "app", "dev",
        "web", "site", "online", "store", "shop", "cloud", "tech", "media", "news", "blog", "live",
        "tv", "me", "ai", "co", "gg", "xyz", "top", "pro", "page", "link", "google", "goog",
        "bank", "pay", "aero", "travel", "health", "club", "fun", "world", "today", "digital",
        "agency", "studio", "email", "chat", "social", "video", "music", "games", "game", "wiki",
        "tube", "porn", "xxx", "adult", "sex", "name", "mobi", "asia", "jobs", "tel", "cat",
        "coop", "museum", "post", "onion", "local", "download", "stream", "click", "work",
        "space", "vip", "win", "bid", "loan", "men", "date", "faith", "review", "party",
        "racing", "trade", "science", "network", "services", "solutions", "systems", "support",
        "center", "group", "company", "finance", "money", "cash", "bet", "casino", "poker",
        "dating", "cam", "cams", "sexy", "webcam", "goo"
    )

    private val SECOND_LEVEL_PUBLIC_SUFFIX_LABELS = setOf(
        "com", "co", "org", "net", "edu", "gov", "gob", "ac", "mil"
    )

    private val BLOCK_ALWAYS_SET: Set<String> by lazy {
        WhitelistCatalog.BLOCK_ALWAYS.map { it.lowercase().trimEnd('.') }.toSet()
    }

    private val ML_MP_AUTH_REGEX =
        Regex("^(auth|checkout|login)\\.mercadopago\\.(com|com\\.(ar|br|mx|uy|co|pe|ve|ec)|cl)$")
    private val ML_AUTH_REGEX =
        Regex("^(auth|login-mobile|mobile)\\.mercadolibre\\.(com|com\\.(ar|br|mx|uy|co|pe|ve|ec)|cl)$")

    /** Dominios técnicos permitidos en IAB / Custom Tabs (OAuth, pagos/3DS, captcha, portales). */
    private val TECHNICAL_ALLOWED_EXACT_HOSTS = setOf(
        // OAuth / SSO
        "accounts.google.com",
        "gds.google.com",
        "appleid.apple.com",
        "idmsa.apple.com",
        "login.microsoftonline.com",
        "login.live.com",
        "account.live.com",
        "login.microsoft.com",
        "login.windows.net",
        "sts.windows.net",
        // Captcha
        "recaptcha.net",
        "www.recaptcha.net",
        "hcaptcha.com",
        "newassets.hcaptcha.com",
        "challenges.cloudflare.com",
        "turnstile.cloudflare.com",
        // Pagos / 3DS
        "checkout.stripe.com",
        "js.stripe.com",
        "hooks.stripe.com",
        "m.stripe.network",
        "checkout.paypal.com",
        "auth.paypal.com",
        "sandbox.paypal.com",
        "pay.google.com",
        "payments.google.com",
        "secure.payu.com",
        "checkout.payu.com",
        "visacheckout.com",
        "src.mastercard.com",
        "checkout.square.site",
        "connect.squareup.com",
        // Conectividad del sistema
        "captive.apple.com",
        "connectivitycheck.gstatic.com",
        "connectivitycheck.android.com",
        "msftconnecttest.com",
        "detectportal.firefox.com"
    )

    private val TECHNICAL_ALLOWED_SUFFIXES = setOf(
        "auth0.com",
        "okta.com",
        "oktapreview.com",
        "onelogin.com",
        "pingidentity.com",
        "b2clogin.com",
        "amazoncognito.com",
        "cardinalcommerce.com",
        "arcot.com",
        "adyen.com",
        "braintreegateway.com",
        "decidir.com",
        "payway.com.ar",
        "prisma.com.ar",
        "todopago.com.ar",
        "tranzila.com",
        "cardcom.co.il",
        "meshulam.co.il",
        "bitpay.co.il",
        "hyp.co.il",
        "yaad.net",
        "pelecard.com",
        "creditguard.co.il"
    )

    /** Prefijos simbólicos inocuos que algunos navegadores/Custom Tabs anteponen a la URL. */
    private val URL_LEADING_PREFIXES = listOf("🔒", "🔓", "ⓘ", "ℹ", "⚠", "•")

    fun normalizeGlobalMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        MODE_STRICT, "estricto" -> MODE_STRICT
        else -> MODE_STANDARD
    }

    fun normalizeGlobalModeOrNull(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        MODE_STANDARD, "estandar", "estándar" -> MODE_STANDARD
        MODE_STRICT, "estricto" -> MODE_STRICT
        else -> null
    }

    fun normalizeAppMode(raw: String?): String = normalizeAppModeOrNull(raw) ?: APP_MODE_INHERIT

    fun normalizeAppModeOrNull(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        APP_MODE_INHERIT, "perfil", "default", "global" -> APP_MODE_INHERIT
        APP_MODE_ALLOW, "permitir", "exempt", "exento", "off", "no_protection" -> APP_MODE_ALLOW
        APP_MODE_STANDARD, "estandar", "estándar" -> APP_MODE_STANDARD
        APP_MODE_STRICT, "estricto" -> APP_MODE_STRICT
        else -> null
    }

    /**
     * Resuelve el modo efectivo y si está en simulación para una app concreta:
     *  - `allow` -> OFF (permitido, sin simulación)
     *  - `standard` / `strict` -> aplica ese modo directamente (enforce)
     *  - `inherit` -> hereda `globalEnabled`, `globalSimulation` y `globalMode`
     */
    fun resolveEffectivePlan(
        globalEnabled: Boolean,
        globalSimulation: Boolean,
        globalMode: String?,
        appMode: String?
    ): EffectivePlan {
        return when (normalizeAppMode(appMode)) {
            APP_MODE_ALLOW -> EffectivePlan(Modo.OFF, simulation = false)
            APP_MODE_STANDARD -> EffectivePlan(Modo.STANDARD, simulation = false)
            APP_MODE_STRICT -> EffectivePlan(Modo.STRICT, simulation = false)
            else -> {
                if (!globalEnabled) {
                    EffectivePlan(Modo.OFF, simulation = false)
                } else {
                    val m = if (normalizeGlobalMode(globalMode) == MODE_STRICT) Modo.STRICT else Modo.STANDARD
                    EffectivePlan(m, simulation = globalSimulation)
                }
            }
        }
    }

    fun modeLabel(modo: Modo): String = when (modo) {
        Modo.OFF -> MODE_OFF
        Modo.STANDARD -> MODE_STANDARD
        Modo.STRICT -> MODE_STRICT
    }

    fun isAddressBarViewId(viewIdLower: String?): Boolean {
        if (viewIdLower.isNullOrEmpty()) return false
        return IDS_BARRA_URL.any { viewIdLower.contains(it) }
    }

    /**
     * Identifica si una ventana de navegador/proveedor es un Custom Tab o visor HTML embebido
     * (y NO un navegador independiente completo como `ChromeTabbedActivity`).
     */
    fun isCustomTabOrEmbeddedBrowserWindow(
        windowPkg: String,
        activityClass: String?,
        idsDeVista: List<String> = emptyList(),
        descripciones: List<String> = emptyList()
    ): Boolean {
        if (windowPkg == "com.google.android.webview" ||
            windowPkg == "com.android.webview" ||
            windowPkg == "com.android.htmlviewer"
        ) {
            return true
        }
        val act = activityClass?.lowercase() ?: ""
        // Evaluar primero marcadores positivos de Custom Tab (p. ej. Firefox ExternalAppBrowserActivity
        // contiene "browseractivity" y es Custom Tab).
        if (act.contains("customtab") ||
            act.contains("customtabs") ||
            act.contains("authtab") ||
            act.contains("externalappbrowser") ||
            act.contains("webappactivity") ||
            act.contains("webviewactivity") ||
            act.contains("inappbrowser")
        ) {
            return true
        }
        if (act.contains("chrometabbed") ||
            act.contains("sbrowsermain") ||
            act.contains("fenix.homeactivity")
        ) {
            return false
        }
        val hasTabSwitcher = idsDeVista.any {
            it.contains("tab_switcher") || it.contains("tabs_button") || it.contains("new_tab_button")
        }
        if (hasTabSwitcher) return false
        val hasCustomTabUi = idsDeVista.any {
            it.contains("custom_tabs") || it.contains("customtab") ||
                it.contains("customtab_close") || it.contains("close_btn") || it.contains("close_button")
        } || descripciones.any {
            it.contains("cerrar pestaña") || it.contains("close tab") ||
                it == "סגור" || it.contains("סגירת הכרטיסייה") || it.contains("סגירת כרטיסייה") ||
                it.contains("fechar guia") || it.contains("fechar aba")
        }
        val hasUrlBar = contieneAlguno(idsDeVista, IDS_BARRA_URL)
        return hasCustomTabUi && hasUrlBar
    }

    /**
     * Extrae host, ruta y texto saneado (sin query ni tokens) de un candidato a URL visible.
     * Devuelve `null` si el texto es prosa normal, correo electrónico, nombre de archivo,
     * packageName Android o abreviatura (p.ej. `"israel@gmail.com"`, `"factura.pdf"`, `"com.whatsapp"`, `"Dr.Perez"`).
     */
    fun extractUrlInfo(raw: String?): UrlInfo? {
        var t = raw?.trim() ?: return null
        if (t.isEmpty() || t.length > 2048) return null
        // Quitar íconos de candado/info opcionales al principio (ej. "🔒 accounts.google.com")
        while (t.isNotEmpty()) {
            val prefix = URL_LEADING_PREFIXES.firstOrNull { t.startsWith(it) } ?: break
            t = t.removePrefix(prefix).trimStart()
        }
        val lower = t.lowercase()
        if (lower.startsWith("about:") || lower.startsWith("javascript:") ||
            lower.startsWith("data:") || lower.startsWith("file:") ||
            lower.startsWith("mailto:") || lower.startsWith("tel:")
        ) {
            return null
        }
        val hadExplicitScheme = lower.startsWith("https://") || lower.startsWith("http://")
        val withoutScheme = when {
            lower.startsWith("https://") -> lower.removePrefix("https://")
            lower.startsWith("http://") -> lower.removePrefix("http://")
            else -> lower
        }
        if (withoutScheme.isEmpty() || withoutScheme.any { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) {
            return null
        }
        val authorityAndPath = withoutScheme.substringBefore('?').substringBefore('#')
        val authority = authorityAndPath.substringBefore('/')
        if (!hadExplicitScheme && authority.contains('@')) {
            return null
        }
        if (!hadExplicitScheme && ':' in authority) {
            val portStr = authority.substringAfterLast(':')
            val port = portStr.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        val host = authority.substringAfterLast('@').substringBefore(':').trimEnd('.')
        if (host.isEmpty()) return null

        val pathPart = if ('/' in authorityAndPath) "/" + authorityAndPath.substringAfter('/') else ""
        if (!isValidHostOrLocalIp(host, hadExplicitScheme, pathPart)) return null

        val sanitized = (host + pathPart).take(120)
        return UrlInfo(host = host, path = pathPart, sanitized = sanitized)
    }

    private fun isValidHostOrLocalIp(
        host: String,
        hadExplicitScheme: Boolean,
        pathPart: String
    ): Boolean {
        if (host == "localhost") return hadExplicitScheme
        if (isPrivateIpv4(host)) return true
        if (!host.contains('.')) return false
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { it.isEmpty() }) return false
        val tld = labels.last()
        if (tld.length < 2 || tld.length > 24 || !tld.all { it in 'a'..'z' }) return false
        val validLabels = labels.dropLast(1).all { e ->
            e.isNotEmpty() && e.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        }
        if (!validLabels) return false

        if (!hadExplicitScheme) {
            if (tld in NON_URL_FILE_EXTENSIONS) return false
            if (pathPart.isEmpty()) {
                if (labels.first() in ANDROID_PACKAGE_ROOTS) return false
                if (labels.size >= 3 && labels[0].length == 2 &&
                    labels[1] in setOf("com", "org", "net", "co", "gov", "edu")
                ) {
                    return false
                }
            }
            if (tld.length == 2) {
                if (tld in INVALID_TWO_LETTER_TLDS) return false
            } else if (tld !in COMMON_VALID_GTLDS) {
                return false
            }
        }
        return true
    }

    private fun isPrivateIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 10 ||
            nums[0] == 127 ||
            (nums[0] == 192 && nums[1] == 168) ||
            (nums[0] == 172 && nums[1] in 16..31)
    }

    /**
     * ¿Este texto parece una dirección web? Pura y separada para poder afirmarla sola.
     */
    fun pareceUrl(texto: String?): Boolean = extractUrlInfo(texto) != null

    private val BLOCKED_GOOGLE_ACCOUNTS_PREFIXES = listOf(
        "/signup",
        "/createaccount",
        "/manageaccount",
        "/myaccount",
        "/b",
        "/v3/signin/signup",
        "/signin/v2/signup",
        "/lifecycle",
        "/tos",
        "/logout"
    )

    private fun isBlockedGoogleAccountsPath(path: String): Boolean {
        val p = path.lowercase(java.util.Locale.ROOT)
        return BLOCKED_GOOGLE_ACCOUNTS_PREFIXES.any { pref ->
            p == pref || p.startsWith("$pref/") || p.startsWith("$pref?")
        }
    }

    /**
     * Whitelist técnica acotada para IAB / Custom Tabs: OAuth/SSO, Captcha, pasarelas de pago/3DS
     * y portales cautivos locales. Nunca habilita buscadores ni redes sociales.
     */
    fun isTechnicalAllowedUrl(url: UrlInfo): Boolean {
        val h = url.host
        if (h == "localhost" || isPrivateIpv4(h)) return true
        if (h == "accounts.google.com") {
            if (isBlockedGoogleAccountsPath(url.path)) {
                return false
            }
            return true
        }
        if (h == "www.google.com") {
            return url.path.startsWith("/recaptcha") || url.path.startsWith("/accounts/setosid")
        }
        if (h in TECHNICAL_ALLOWED_EXACT_HOSTS) return true
        if (TECHNICAL_ALLOWED_SUFFIXES.any { h == it || h.endsWith(".$it") }) return true
        // Mercado Pago / Mercado Libre login y checkout (jamás ofertas, marketplace ni dominios proxy)
        if ((ML_MP_AUTH_REGEX.matches(h) || ML_AUTH_REGEX.matches(h)) &&
            !WebViewPolicy.isMercadoPagoOffersDomain(h)
        ) {
            return true
        }
        return false
    }

    @JvmOverloads
    fun isBlacklistedUrl(url: UrlInfo, googleAccountStrict: Boolean = false): Boolean {
        val h = url.host
        if (h == "www.google.com" && (url.path.startsWith("/recaptcha") || url.path.startsWith("/accounts/setosid"))) {
            return false
        }
        if (h == "accounts.google.com" && isBlockedGoogleAccountsPath(url.path)) {
            return true
        }
        if (WebViewPolicy.isGloballyBlacklisted(h)) return true
        if (GoogleAccountWebPolicy.isBlockedHost(h, strict = googleAccountStrict)) return true
        if (WebViewPolicy.isMercadoPagoOffersDomain(h)) return true
        return false
    }

    private fun registrableLabel(host: String): String? {
        val labels = host.lowercase().trimEnd('.').split('.').filter { it.isNotEmpty() }
        if (labels.size < 2) return null
        if (labels.size >= 3 &&
            labels.last().length == 2 &&
            labels[labels.size - 2] in SECOND_LEVEL_PUBLIC_SUFFIX_LABELS
        ) {
            return labels[labels.size - 3]
        }
        return labels[labels.size - 2]
    }

    /**
     * Coincidencia estricta del host contra el catálogo real (`WhitelistCatalog`, `WebViewPolicy.CORE_DOMAINS`)
     * o la etiqueta registrable (eTLD+1) derivada del `packageName`, sin confiar en CDNs ni subdominios falsos.
     */
    fun isAppOwnDomain(packageName: String, host: String): Boolean {
        val lowerHost = host.lowercase().trimEnd('.')
        if (lowerHost.isEmpty()) return false
        if (matchesDomainRule(lowerHost, BLOCK_ALWAYS_SET)) return false

        WhitelistCatalog.entryFor(packageName)?.let { entry ->
            if (matchesDomainRule(lowerHost, entry.block.toSet())) return false
            if (matchesDomainRule(lowerHost, entry.allow.toSet())) return true
        }
        WebViewPolicy.getCoreDomainsFor(packageName)?.let { core ->
            val specificCore = core.filterNot { it == "googleapis.com" || it == "gstatic.com" }.toSet()
            if (matchesDomainRule(lowerHost, specificCore)) return true
        }

        val tokens = packageName.split('.')
            .map { it.lowercase() }
            .filter { it.length >= 4 && it !in GENERIC_PKG_TOKENS }
        if (tokens.isEmpty()) return false
        val regLabel = registrableLabel(lowerHost) ?: return false
        return tokens.any { token ->
            regLabel == token || regLabel.split('-').contains(token)
        }
    }

    private fun matchesDomainRule(host: String, domains: Set<String>): Boolean {
        if (domains.isEmpty()) return false
        val lower = host.lowercase().trimEnd('.')
        return domains.any { d ->
            val clean = d.lowercase().trimEnd('.')
            clean.isNotEmpty() && (lower == clean || lower.endsWith(".$clean"))
        }
    }

    /** ¿Alguno de estos textos, o de los ids, contiene alguno de esos fragmentos? */
    private fun contieneAlguno(donde: List<String>, que: List<String>): Boolean =
        donde.any { d -> que.any { q -> d.contains(q) } }

    private fun contarFuncionesDeNavegacion(r: Retrato): Int {
        var count = 0
        val hasForward = r.idsDeVista.any { id ->
            FORWARD_EXCLUDES.none { id.contains(it) } &&
                FORWARD_ID_MARKERS.any { id.contains(it) }
        } || r.descripciones.any { desc ->
            val clean = desc.trim()
            FORWARD_EXCLUDES.none { clean.contains(it) } &&
                (clean in FORWARD_DESC_EXACT || clean.contains("ir adelante") || clean.contains("הבא בדפדפן"))
        }
        if (hasForward) count++

        val hasReload = r.idsDeVista.any { id ->
            REFRESH_CONTAINER_EXCLUDES.none { id.contains(it) } &&
                RELOAD_MARKERS.any { id.contains(it) }
        } || r.descripciones.any { desc ->
            val clean = desc.trim()
            REFRESH_CONTAINER_EXCLUDES.none { clean.contains(it) } &&
                !clean.contains("desliza") && !clean.contains("pull to refresh") &&
                RELOAD_MARKERS.any { clean == it || clean.contains(it) }
        }
        if (hasReload) count++

        if (contieneAlguno(r.idsDeVista, OPEN_EXTERNAL_MARKERS) ||
            contieneAlguno(r.descripciones, OPEN_EXTERNAL_MARKERS)
        ) {
            count++
        }
        if (contieneAlguno(r.idsDeVista, STOP_LOADING_MARKERS) ||
            contieneAlguno(r.descripciones, STOP_LOADING_MARKERS)
        ) {
            count++
        }
        if (contieneAlguno(r.idsDeVista, BOOKMARK_WEB_MARKERS) ||
            contieneAlguno(r.descripciones, BOOKMARK_WEB_MARKERS)
        ) {
            count++
        }
        if (contieneAlguno(r.idsDeVista, COPY_LINK_MARKERS) ||
            contieneAlguno(r.descripciones, COPY_LINK_MARKERS)
        ) {
            count++
        }
        return count
    }

    private val FORBIDDEN_CUSTOM_TAB_TITLES = listOf(
        "crear una cuenta de google",
        "create your google account",
        "צור חשבון google",
        "condiciones del servicio",
        "terms of service",
        "politica de privacidad",
        "privacy policy"
    )

    private fun hasForbiddenCustomTabTitle(r: Retrato): Boolean {
        if (!r.esCustomTab || r.titulosBarra.isEmpty()) return false
        return r.titulosBarra.any { raw ->
            val norm = MercadoPagoOffersPolicy.plegarAcentos(raw)
            FORBIDDEN_CUSTOM_TAB_TITLES.any { norm.contains(it) }
        }
    }

    private val PLAY_WEB_MARKERS = listOf(
        "juegos", "aplicaciones", "libros", "ninos",
        "games", "apps", "books", "kids",
        "acerca de esta app", "seguridad de los datos", "mil resenas", "esrb"
    )

    private val APP_STORE_WEB_MARKERS = listOf(
        "arcade", "iphone", "ipad", "mac", "age rating",
        "clasificacion por edad", "compras dentro de la app",
        "vista previa de app store", "app store preview", "tienda de apps"
    )

    private val YOUTUBE_WEB_MARKERS = listOf(
        "shorts", "suscripciones", "subscriptions", "tendencias", "trending",
        "biblioteca", "tu biblioteca", "reproduccion automatica", "ver mas tarde", "watch later"
    )

    private val SEARCH_ENGINE_BRAND_MARKERS = listOf(
        "buscar en google", "google search", "voy a tener suerte", "i'm feeling lucky",
        "duckduckgo", "privacy, simplified", "bing"
    )

    private val SEARCH_TAB_MARKERS = listOf(
        "imagenes", "images", "videos", "noticias", "news",
        "shopping", "todo", "todos", "maps", "preferencias", "herramientas", "tools"
    )

    private fun matchesFramelessGroup(
        textos: List<String>,
        hasAnchor: Boolean,
        markers: List<String>,
        requiredHits: Int = 2
    ): Boolean {
        if (!hasAnchor) return false
        var hits = 0
        val seen = HashSet<String>(4)
        for (t in textos) {
            for (m in markers) {
                if (m in seen) continue
                val ok = if (' ' in m) t.contains(m) else MercadoPagoOffersPolicy.contienePalabraCompleta(t, m)
                if (ok) {
                    seen.add(m)
                    hits++
                    if (hits >= requiredHits) return true
                }
            }
        }
        return false
    }

    /**
     * Detecta escapes inequívocos hacia la web abierta dentro de un WebView sin barra URL
     * (tanto en `STANDARD` como en `STRICT`), exigiendo marca + múltiples señales de navegación.
     */
    fun detectarEscapeFrameless(r: Retrato): String? {
        if (!r.tieneWebView || r.fraccionWebView < FRACCION_MINIMA) return null
        if (r.packageName in PAQUETES_SIN_DETECCION_FRAMELESS || r.packageName in PAQUETES_POLITICA_QUIRURGICA) {
            return null
        }
        if (r.webViewTextosCortos.isEmpty()) return null
        val textos = r.webViewTextosCortos.map { MercadoPagoOffersPolicy.plegarAcentos(it) }

        if (matchesFramelessGroup(
                textos,
                textos.any { it.contains("google play") || it.contains("play.google.com") },
                PLAY_WEB_MARKERS
            )
        ) {
            return "Google Play web en WebView"
        }
        if (matchesFramelessGroup(
                textos,
                textos.any { it.contains("app store") || it.contains("apps.apple.com") },
                APP_STORE_WEB_MARKERS
            )
        ) {
            return "App Store web en WebView"
        }
        if (matchesFramelessGroup(
                textos,
                textos.any {
                    MercadoPagoOffersPolicy.contienePalabraCompleta(it, "youtube") ||
                        it.contains("youtube.com")
                },
                YOUTUBE_WEB_MARKERS
            )
        ) {
            return "YouTube web en WebView"
        }
        if (matchesFramelessGroup(
                textos,
                textos.any { t ->
                    SEARCH_ENGINE_BRAND_MARKERS.any { m ->
                        if (' ' in m) t.contains(m) else MercadoPagoOffersPolicy.contienePalabraCompleta(t, m)
                    }
                },
                SEARCH_TAB_MARKERS
            )
        ) {
            return "buscador web en WebView"
        }
        return null
    }

    fun isWebViewClassName(className: String?): Boolean {
        val lower = className?.lowercase() ?: return false
        return WEBVIEW_CLASS_MARKERS.any { lower.contains(it) }
    }

    fun isExempt(r: Retrato): Boolean {
        if (r.esPortalCautivo || r.packageName.contains("captiveportal")) return true
        if (PAQUETES_EXENTOS.containsKey(r.packageName)) return true
        val actividad = r.activityClass.lowercase()
        return ACTIVIDADES_EXENTAS.any { actividad.contains(it) }
    }

    fun isSystemSafeForStrict(packageName: String): Boolean {
        if (packageName in PAQUETES_SISTEMA_SEGUROS_ESTRICTO) return true
        if (packageName.endsWith(".settings")) return true
        if (packageName.startsWith("com.samsung.android.knox.")) return true
        return false
    }

    fun isKnownInternalWebViewApp(packageName: String): Boolean =
        packageName in PAQUETES_WEBVIEW_INTERNO_CONOCIDO

    private fun isUrlExplicitlyBlocked(
        url: UrlInfo,
        reglasBloqueadas: Set<String>,
        resolveDnsRule: ((String) -> RuleType?)?,
        googleAccountStrict: Boolean
    ): Boolean {
        val trieRule = resolveDnsRule?.invoke(url.host)
        if (trieRule == RuleType.FORCE_BLOCK) return true
        if (trieRule == RuleType.FORCE_ALLOW) return false
        if (isBlacklistedUrl(url, googleAccountStrict)) return true
        if (trieRule == RuleType.BLOCK) return true
        if (trieRule == RuleType.ALLOW) return false
        return matchesDomainRule(url.host, reglasBloqueadas)
    }

    private fun isUrlExplicitlyAllowed(
        url: UrlInfo,
        packageName: String,
        reglasPermitidas: Set<String>,
        allowOwnDomain: Boolean,
        resolveDnsRule: ((String) -> RuleType?)?
    ): Boolean {
        val trieRule = resolveDnsRule?.invoke(url.host)
        if (trieRule == RuleType.FORCE_BLOCK || trieRule == RuleType.BLOCK) return false
        if (trieRule == RuleType.FORCE_ALLOW || trieRule == RuleType.ALLOW) return true
        if (isTechnicalAllowedUrl(url)) return true
        if (matchesDomainRule(url.host, reglasPermitidas)) return true
        if (allowOwnDomain && isAppOwnDomain(packageName, url.host)) return true
        return false
    }

    private fun collectParsedUrls(rawList: List<String>): List<UrlInfo> =
        rawList.mapNotNull { extractUrlInfo(it) }

    /**
     * Evalúa qué hacer con la pantalla representada por [r].
     */
    @JvmOverloads
    fun evaluar(
        r: Retrato,
        modo: Modo = Modo.STANDARD,
        reglasPermitidas: Set<String> = emptySet(),
        reglasBloqueadas: Set<String> = emptySet(),
        resolveDnsRule: ((String) -> RuleType?)? = null,
        googleAccountStrict: Boolean = false
    ): Veredicto {
        // 1. Exclusiones duras
        if (isExempt(r)) return Veredicto.NO_ES_NAVEGADOR

        // 2. Modo apagado / app exenta explícitamente
        if (modo == Modo.OFF) return Veredicto.NO_ES_NAVEGADOR

        // 3. Sin WebView ni Custom Tab
        if (!r.tieneWebView && !r.esCustomTab) return Veredicto.NO_ES_NAVEGADOR

        // 4. WebView chico (banner / mapa / tarjeta) salvo Custom Tab
        if (!r.esCustomTab && r.fraccionWebView < FRACCION_MINIMA) return Veredicto.NO_ES_NAVEGADOR

        val editableUrls = collectParsedUrls(r.textosEditables)
        val barUrls = collectParsedUrls(r.urlsBarraDireccion)
        val topUrls = collectParsedUrls(r.urlsVisiblesTop)
        val allVisibleUrls = editableUrls + barUrls + topUrls

        // 5. URL explícitamente en lista negra / reglas bloqueadas (respetando FORCE_ALLOW y Trie)
        if (allVisibleUrls.any { isUrlExplicitlyBlocked(it, reglasBloqueadas, resolveDnsRule, googleAccountStrict) }) {
            return Veredicto.NAVEGADOR_EMBEBIDO
        }

        // 6. Campo editable fuera de barra permitida o barra editable enfocada -> navegador libre
        if (editableUrls.isNotEmpty() || r.barraEditableEnfocada) {
            return Veredicto.NAVEGADOR_EMBEBIDO
        }

        val hasAddressBarId = contieneAlguno(r.idsDeVista, IDS_BARRA_URL)
        val navCount = contarFuncionesDeNavegacion(r)

        // 7. Barra de direcciones por view-id, URL en barra, Custom Tab o ≥ 2 controles de navegación
        if (hasAddressBarId || barUrls.isNotEmpty() || r.esCustomTab || navCount >= 2) {
            if (hasForbiddenCustomTabTitle(r)) return Veredicto.NAVEGADOR_EMBEBIDO
            val candidateUrls = if (barUrls.isNotEmpty()) barUrls else topUrls
            val allowedByUrl = candidateUrls.isNotEmpty() && candidateUrls.all {
                isUrlExplicitlyAllowed(it, r.packageName, reglasPermitidas, allowOwnDomain = false, resolveDnsRule = resolveDnsRule)
            }
            return if (allowedByUrl) Veredicto.WEBVIEW_DE_CONTENIDO else Veredicto.NAVEGADOR_EMBEBIDO
        }

        // 8. En Estándar y Estricto: URL superior no autorizada acompañada de al menos 1 control
        if (topUrls.isNotEmpty() && navCount >= 1) {
            val allAllowed = topUrls.all {
                isUrlExplicitlyAllowed(it, r.packageName, reglasPermitidas, allowOwnDomain = true, resolveDnsRule = resolveDnsRule)
            }
            if (!allAllowed) return Veredicto.NAVEGADOR_EMBEBIDO
        }

        // 8b. Escape frameless hacia web abierta sin barra de direcciones
        if (detectarEscapeFrameless(r) != null) {
            return Veredicto.NAVEGADOR_EMBEBIDO
        }

        if (modo == Modo.STANDARD) {
            return Veredicto.WEBVIEW_DE_CONTENIDO
        }

        // 9. Modo ESTRICTO sobre WebView grande de contenido
        if (isSystemSafeForStrict(r.packageName) ||
            r.packageName in PAQUETES_POLITICA_QUIRURGICA ||
            isKnownInternalWebViewApp(r.packageName)
        ) {
            return Veredicto.WEBVIEW_DE_CONTENIDO
        }
        val checkUrls = if (barUrls.isNotEmpty()) barUrls else topUrls
        if (checkUrls.isNotEmpty() && checkUrls.all {
                isUrlExplicitlyAllowed(it, r.packageName, reglasPermitidas, allowOwnDomain = true, resolveDnsRule = resolveDnsRule)
            }
        ) {
            return Veredicto.WEBVIEW_DE_CONTENIDO
        }
        return Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO
    }

    /** URL principal saneada detectada para mostrar en auditoría/motivo, o cadena vacía. */
    fun primeraUrlSaneada(r: Retrato): String {
        val candidates = r.urlsBarraDireccion + r.textosEditables + r.urlsVisiblesTop
        for (raw in candidates) {
            extractUrlInfo(raw)?.let { return it.sanitized }
        }
        return ""
    }

    @JvmOverloads
    fun motivo(
        r: Retrato,
        modo: Modo = Modo.STANDARD,
        reglasPermitidas: Set<String> = emptySet(),
        reglasBloqueadas: Set<String> = emptySet(),
        resolveDnsRule: ((String) -> RuleType?)? = null,
        googleAccountStrict: Boolean = false
    ): String {
        if (r.esPortalCautivo || r.packageName.contains("captiveportal")) return "portal cautivo"
        PAQUETES_EXENTOS[r.packageName]?.let { return "exento: $it" }
        val actividad = r.activityClass.lowercase()
        ACTIVIDADES_EXENTAS.firstOrNull { actividad.contains(it) }?.let { return "exento: actividad $it" }
        if (modo == Modo.OFF) return "permitido para esta app"
        if (!r.tieneWebView && !r.esCustomTab) return "sin WebView"
        if (!r.esCustomTab && r.fraccionWebView < FRACCION_MINIMA) {
            return "WebView chico (${(r.fraccionWebView * 100).toInt()}%)"
        }

        val veredicto = evaluar(r, modo, reglasPermitidas, reglasBloqueadas, resolveDnsRule, googleAccountStrict)
        val firstUrl = primeraUrlSaneada(r)
        val suffixUrl = if (firstUrl.isNotEmpty()) " ($firstUrl)" else ""

        if (veredicto == Veredicto.WEBVIEW_DE_CONTENIDO) {
            if (firstUrl.isNotEmpty()) return "URL autorizada$suffixUrl"
            return "WebView de contenido"
        }
        if (veredicto == Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO) {
            return "WebView grande (${(r.fraccionWebView * 100).toInt()}%) en modo estricto$suffixUrl"
        }

        val editableUrls = collectParsedUrls(r.textosEditables)
        val barUrls = collectParsedUrls(r.urlsBarraDireccion)
        val topUrls = collectParsedUrls(r.urlsVisiblesTop)
        val allVisible = editableUrls + barUrls + topUrls
        val blockedUrl = allVisible.firstOrNull {
            isUrlExplicitlyBlocked(it, reglasBloqueadas, resolveDnsRule, googleAccountStrict)
        }
        if (blockedUrl != null) return "URL prohibida (${blockedUrl.sanitized})"
        if (hasForbiddenCustomTabTitle(r)) return "título de página prohibida en Custom Tab$suffixUrl"
        if (editableUrls.isNotEmpty() || r.barraEditableEnfocada) {
            return "campo editable con una dirección$suffixUrl"
        }
        if (r.esCustomTab) return "Custom Tab no autorizado$suffixUrl"
        if (contieneAlguno(r.idsDeVista, IDS_BARRA_URL) || barUrls.isNotEmpty()) {
            return "barra de direcciones por view-id$suffixUrl"
        }
        val controles = contarFuncionesDeNavegacion(r)
        if (controles >= 2) return "$controles funciones de navegación$suffixUrl"
        if (topUrls.isNotEmpty() && controles >= 1) return "WebView con enlace externo$suffixUrl"
        detectarEscapeFrameless(r)?.let { return "$it$suffixUrl" }
        return "navegador embebido$suffixUrl"
    }

    /**
     * Filtro puro para reconciliadores de tiendas / lista blanca (H-9): conserva fuera del
     * bloqueo duro DNS+WebView a toda app a la que el administrador marcó explícitamente `allow`.
     */
    fun filterOutAllowedWebViewApps(
        desired: Set<String>,
        appModes: Map<String, String>
    ): Set<String> {
        if (desired.isEmpty() || appModes.isEmpty()) return desired
        return desired.filterTo(LinkedHashSet()) { pkg ->
            normalizeAppMode(appModes[pkg]) != APP_MODE_ALLOW
        }
    }

    /**
     * Parsea entradas `"paquete=modo"` (formato seguro para arrays en Firebase RTDB, donde las
     * claves no admiten puntos `.`). Descarta entradas vacías, malformadas o `inherit`.
     */
    fun parseAppWebViewModeEntries(entries: Iterable<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in entries) {
            val sep = raw.indexOf('=')
            if (sep <= 0 || sep >= raw.lastIndex) continue
            val pkg = raw.substring(0, sep).trim()
            val mode = normalizeAppModeOrNull(raw.substring(sep + 1)) ?: continue
            if (pkg.isNotEmpty() && mode != APP_MODE_INHERIT) {
                out[pkg] = mode
            }
        }
        return out
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PROTECCIÓN ANTI-BUCLE PARA APPS HÍBRIDAS (B.154)
    // ─────────────────────────────────────────────────────────────────────────

    private data class BounceRecord(
        val timestampsMs: ArrayDeque<Long> = ArrayDeque(),
        var cooldownUntilMs: Long = 0L,
        var triggeredCount: Int = 0
    )

    data class AntiLoopDecision(
        val shouldBlock: Boolean,
        val inCooldown: Boolean,
        val cooldownJustStarted: Boolean
    )

    private val antiLoopLock = Any()
    private val bounceHistory = HashMap<String, BounceRecord>()
    private val browserEscalationHistory = HashMap<String, ArrayDeque<Long>>()

    const val BROWSER_ESCALATE_WINDOW_MS = 6_000L
    const val BROWSER_ESCALATE_THRESHOLD = 2

    /**
     * El anti-bucle (pausa temporal) aplica **únicamente** a `WEBVIEW_BLOQUEADO_ESTRICTO` sin
     * Custom Tab ni URL visible, para no trabar apps híbridas legítimas. Jamás debe liberar
     * un navegador embebido, Custom Tab, barra URL ni URL prohibida (H-1).
     */
    fun isAntiLoopAllowed(veredicto: Veredicto, r: Retrato): Boolean =
        veredicto == Veredicto.WEBVIEW_BLOQUEADO_ESTRICTO &&
            !r.esCustomTab &&
            primeraUrlSaneada(r).isEmpty()

    /**
     * Si un navegador embebido o Custom Tab persiste y reaparece ≥ 2 veces en 6 s tras
     * `GLOBAL_ACTION_BACK`, escala directo a `GLOBAL_ACTION_HOME` en vez de aflojar el filtro.
     */
    fun shouldEscalateBrowserBlockToHome(packageName: String, nowMs: Long): Boolean {
        synchronized(antiLoopLock) {
            val q = browserEscalationHistory.getOrPut(packageName) { ArrayDeque() }
            while (q.isNotEmpty() && nowMs - q.first() > BROWSER_ESCALATE_WINDOW_MS) {
                q.removeFirst()
            }
            q.addLast(nowMs)
            return q.size >= BROWSER_ESCALATE_THRESHOLD
        }
    }

    private fun antiLoopKey(packageName: String, activityClass: String?): String {
        val act = activityClass?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "*"
        return "$packageName|$act"
    }

    /**
     * Evalúa si corresponde ejecutar otro rebote (`BACK` / `HOME`) sobre `(packageName, activityClass)`
     * o si la app entró en bucle rápido (típico de apps híbridas cuya raíz es un WebView).
     * Nunca deshabilita la protección de forma permanente: aplica un enfriamiento temporal
     * y avisa en la auditoría para que el admin decida (`Permitir` o `Estándar`).
     */
    fun checkAndRecordAntiLoop(
        packageName: String,
        activityClass: String?,
        nowMs: Long
    ): AntiLoopDecision {
        val key = antiLoopKey(packageName, activityClass)
        synchronized(antiLoopLock) {
            val rec = bounceHistory.getOrPut(key) { BounceRecord() }
            if (nowMs < rec.cooldownUntilMs) {
                return AntiLoopDecision(
                    shouldBlock = false,
                    inCooldown = true,
                    cooldownJustStarted = false
                )
            }
            while (rec.timestampsMs.isNotEmpty() && nowMs - rec.timestampsMs.first() > ANTI_LOOP_WINDOW_MS) {
                rec.timestampsMs.removeFirst()
            }
            if (rec.timestampsMs.size >= ANTI_LOOP_MAX_BOUNCES) {
                rec.cooldownUntilMs = nowMs + ANTI_LOOP_COOLDOWN_MS
                rec.triggeredCount++
                rec.timestampsMs.clear()
                return AntiLoopDecision(
                    shouldBlock = false,
                    inCooldown = true,
                    cooldownJustStarted = true
                )
            }
            rec.timestampsMs.addLast(nowMs)
            return AntiLoopDecision(
                shouldBlock = true,
                inCooldown = false,
                cooldownJustStarted = false
            )
        }
    }

    /**
     * Registra que incluso `GLOBAL_ACTION_HOME` no pudo sacar la ventana bloqueada (la app
     * híbrida retuvo el foco). Activa enfriamiento inmediato para evitar bucle de HOME/Toast.
     */
    fun markHomeFallbackStuck(packageName: String, activityClass: String?, nowMs: Long) {
        val key = antiLoopKey(packageName, activityClass)
        synchronized(antiLoopLock) {
            val rec = bounceHistory.getOrPut(key) { BounceRecord() }
            rec.cooldownUntilMs = nowMs + ANTI_LOOP_HOME_STUCK_COOLDOWN_MS
            rec.triggeredCount++
            rec.timestampsMs.clear()
        }
    }

    fun resetAntiLoop() {
        synchronized(antiLoopLock) {
            bounceHistory.clear()
            browserEscalationHistory.clear()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // AUDITORÍA — visible en el panel para decidir excepciones por app
    // ─────────────────────────────────────────────────────────────────────────

    const val MAX_AUDITORIA = 60

    private val auditLock = Any()
    private val auditoria = LinkedHashMap<String, Anotacion>()
    @Volatile private var auditDescartadas = 0

    data class Anotacion(
        val packageName: String,
        val motivo: String,
        /** false = se vio en simulación y NO se bloqueó. */
        val bloqueado: Boolean,
        val veces: Int,
        val activityClass: String = "",
        val detectedUrl: String = "",
        val effectiveMode: String = MODE_STANDARD,
        val antiLoopTriggered: Boolean = false
    )

    /** Anota una detección. La llama el servicio de accesibilidad. */
    @JvmOverloads
    fun anotar(
        packageName: String,
        motivo: String,
        bloqueado: Boolean,
        activityClass: String = "",
        detectedUrl: String = "",
        effectiveMode: String = MODE_STANDARD,
        antiLoopTriggered: Boolean = false
    ) {
        synchronized(auditLock) {
            val previa = auditoria[packageName]
            if (previa == null && auditoria.size >= MAX_AUDITORIA) {
                auditDescartadas++
                return
            }
            auditoria[packageName] = Anotacion(
                packageName = packageName,
                motivo = motivo,
                bloqueado = bloqueado || (previa?.bloqueado ?: false),
                veces = (previa?.veces ?: 0) + 1,
                activityClass = activityClass.ifBlank { previa?.activityClass ?: "" },
                detectedUrl = detectedUrl.ifBlank { previa?.detectedUrl ?: "" },
                effectiveMode = effectiveMode.ifBlank { previa?.effectiveMode ?: MODE_STANDARD },
                antiLoopTriggered = antiLoopTriggered || (previa?.antiLoopTriggered ?: false)
            )
        }
    }

    /** Lo anotado, de más visto a menos. Orden estable para que la prueba sea fiable. */
    fun instantanea(): List<Anotacion> = synchronized(auditLock) {
        auditoria.values.sortedWith(compareByDescending<Anotacion> { it.veces }.thenBy { it.packageName })
    }

    /** Cuántas apps distintas no entraron por el tope. */
    fun descartadas(): Int = auditDescartadas

    fun limpiarAuditoria() {
        synchronized(auditLock) {
            auditoria.clear()
            auditDescartadas = 0
        }
    }
}
