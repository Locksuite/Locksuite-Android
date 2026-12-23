package com.ejemplo.locksuite.mdm

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure policy for the overlay-free Google Play Store listing guard (B.164, replacing B.157 curtains).
 *
 * Shows the full app listing (without images via DNS blocking in KosherVpnService) and exits
 * immediately whenever:
 *  - anything other than the target app's listing opens (Home, Search, Books, menus, sub-pages,
 *    developer page, another app, clone/companion, split-screen, browser, non-auth GMS pages), OR
 *  - the user scrolls down until the target app's header title below the toolbar is no longer
 *    visible (including when Play Store collapses a sticky mini copy into the top toolbar).
 *
 * Zero Android dependencies so standalone JVM checks compile this file + test file directly.
 */
object PlayStoreSurgicalPolicy {

    const val PKG_PLAY_STORE = "com.android.vending"
    const val PKG_GMS = "com.google.android.gms"
    const val PKG_GSF_LOGIN = "com.google.android.gsf.login"

    const val LAUNCH_TIMEOUT_MS = 15_000L
    const val LAUNCH_NAV_SHELL_GRACE_MS = 6_000L
    const val LAUNCH_TRANSIENT_HOME_GRACE_MS = 1_200L
    const val STALE_PREVIOUS_APP_GRACE_MS = 3_500L
    const val LOCALIZED_ANCHOR_SETTLE_MS = 900L
    const val MISSING_HEADER_GRACE_MS = 400L
    const val HANDED_OFF_NO_SESSION_TIMEOUT_MS = 45_000L
    const val HANDED_OFF_ABORT_GRACE_MS = 6_000L
    const val MAX_PROMO_DISMISS_ATTEMPTS = 2

    enum class Phase {
        IDLE,
        LAUNCHING,
        LISTING,
        PASS_THROUGH_AUTH,
        HANDED_OFF
    }

    enum class ScreenDecision {
        ALLOW_LISTING,
        ALLOW_DIALOG,
        ALLOW_ERROR_SCREEN,
        PASS_THROUGH_AUTH,
        PROMO_DISMISSABLE,
        WAIT_LOADING,
        EXIT_SCROLLED_PAST_HEADER,
        EXIT_WRONG_APP,
        EXIT_ESCAPE
    }

    data class NodeSnapshot(
        val text: String,
        val contentDescription: String = "",
        val className: String = "",
        val viewId: String = "",
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val isClickable: Boolean = false,
        val isEditable: Boolean = false,
        val isScrollable: Boolean = false,
        val isSelected: Boolean = false,
        val isHeading: Boolean = false
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val centerY: Int get() = top + height / 2
    }

    data class ScreenSnapshot(
        val packageName: String,
        val windowLeft: Int,
        val windowTop: Int,
        val windowRight: Int,
        val windowBottom: Int,
        val screenWidthPx: Int,
        val screenHeightPx: Int,
        val density: Float,
        val statusBarHeightPx: Int = 0,
        val nodes: List<NodeSnapshot>,
        val hasOtherAppSplitWindow: Boolean = false,
        val hasBackingListingWindow: Boolean = false,
        val fromScrollEvent: Boolean = false
    ) {
        val windowWidth: Int get() = (windowRight - windowLeft).coerceAtLeast(1)
        val windowHeight: Int get() = (windowBottom - windowTop).coerceAtLeast(1)
    }

    data class SessionState(
        val targetPackage: String,
        val knownAliases: Set<String>,
        val phase: Phase,
        val anchoredTitle: String? = null,
        val anchoredDeveloper: String? = null,
        val anchoredHeaderTopPx: Int = -1,
        val anchoredHeaderBottomPx: Int = -1,
        val anchoredWindowWidthPx: Int = -1,
        val previousAnchoredTitle: String? = null,
        val elapsedSinceLaunchMs: Long = 0L,
        val missingHeaderSinceMs: Long = 0L,
        val nowMs: Long = 0L,
        val userInteractedBeforeAnchor: Boolean = false,
        val promoDismissAttempts: Int = 0
    )

    data class EvaluationResult(
        val decision: ScreenDecision,
        val reason: String,
        val observedTitle: String? = null,
        val observedDeveloper: String? = null,
        val observedHeaderTopPx: Int = -1,
        val observedHeaderBottomPx: Int = -1,
        val shouldAnchorNow: Boolean = false,
        val hasDownloadProgress: Boolean = false,
        val detectedProgressPct: Int? = null,
        val dismissButtonText: String? = null
    )

    private data class VirtualLine(
        val rawText: String,
        val folded: String,
        val top: Int,
        val bottom: Int,
        val left: Int,
        val right: Int,
        val isFromContentDescOnly: Boolean,
        val isHeading: Boolean,
        val isClickable: Boolean,
        val viewId: String,
        val className: String
    ) {
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val centerY: Int get() = top + height / 2
    }

    // ── Session-only extra image/media hosts (keeps PlayStoreOpenModePolicy contract intact) ──

    private val EXTRA_SESSION_MEDIA_HOSTS: Set<String> = buildSet {
        add("play-lh.ggpht.com")
        for (i in 1..6) {
            add("lh$i.googleusercontent.com")
            add("lh$i.ggpht.com")
        }
        for (i in 3..6) {
            add("gp$i.googleusercontent.com")
        }
    }

    fun isExtraSessionMediaDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        val clean = domain.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (clean.isEmpty()) return false
        for (host in EXTRA_SESSION_MEDIA_HOSTS) {
            if (clean == host || clean.endsWith(".$host")) return true
        }
        return false
    }

    // ── Known localized synonyms for common Google & kosher apps ─────────────────────────────

    private val PACKAGE_SYNONYMS: Map<String, List<String>> = mapOf(
        "com.google.android.apps.adm" to listOf(
            "Localizador", "Encontrar mi dispositivo", "Find My Device",
            "Google Find Hub", "Find Hub", "איתור המכשיר"
        ),
        "com.google.android.apps.translate" to listOf(
            "Traductor", "Google Translate", "Translate", "תרגום"
        ),
        "com.google.android.apps.maps" to listOf(
            "Google Maps", "Maps", "Mapas", "מפות"
        ),
        "com.whatsapp" to listOf(
            "WhatsApp", "WhatsApp Messenger", "וואטסאפ"
        ),
        "com.whatsapp.w4b" to listOf(
            "WhatsApp Business", "וואטסאפ ביזנס"
        ),
        "com.waze" to listOf(
            "Waze", "וייז"
        ),
        "org.telegram.messenger" to listOf(
            "Telegram", "טלגרם"
        ),
        "com.google.android.gm" to listOf(
            "Gmail", "ג׳ימייל", "ג'ימייל"
        ),
        "com.google.android.calendar" to listOf(
            "Calendar", "Calendario", "Google Calendar", "יומן"
        ),
        "com.google.android.apps.docs" to listOf(
            "Drive", "Google Drive"
        ),
        "com.google.android.contacts" to listOf(
            "Contacts", "Contactos", "אנשי קשר"
        ),
        "com.google.android.apps.messaging" to listOf(
            "Messages", "Mensajes", "Google Messages", "Mensajes de Google", "הודעות"
        ),
        "com.google.android.apps.tachyon" to listOf(
            "Meet", "Google Meet", "Duo"
        ),
        "com.google.android.apps.walletnfcrel" to listOf(
            "Wallet", "Google Wallet", "Billetera", "Billetera de Google", "ארנק"
        ),
        "com.google.android.apps.nbu.files" to listOf(
            "Files", "Files by Google", "Files de Google", "Archivos"
        ),
        "com.google.android.dialer" to listOf(
            "Phone", "Teléfono", "Telefono", "טלפון"
        ),
        "com.google.android.deskclock" to listOf(
            "Clock", "Reloj", "שעון"
        ),
        "com.google.android.calculator" to listOf(
            "Calculator", "Calculadora", "מחשבון"
        ),
        "com.google.android.keep" to listOf(
            "Keep", "Google Keep", "Keep Notes"
        ),
        "com.google.android.apps.authenticator2" to listOf(
            "Authenticator", "Autenticador", "Google Authenticator"
        )
    )

    private val NAME_SYNONYMS: List<Set<String>> = listOf(
        setOf("tefilon", "tfilon", "תפילון"),
        setOf("siddur", "sidur", "סידור"),
        setOf("clima", "weather", "מזג אוויר", "מרכז המידע"),
        setOf("whatsapp", "וואטסאפ"),
        setOf("waze", "וייז"),
        setOf("telegram", "טלגרם")
    )

    private val PACKAGE_GENERIC_SEGMENTS = setOf(
        "com", "org", "net", "io", "app", "apps", "android", "google",
        "mobile", "client", "official", "lite", "pro", "free",
        "ar", "il", "us", "es", "co", "inc", "llc", "ltd", "dev", "adm", "www",
        "messenger", "maps", "store", "play", "services", "service", "main", "ui"
    )

    private val GENERIC_STOPWORDS = setOf(
        "google", "android", "app", "apps", "mobile", "banco", "bank",
        "official", "oficial", "pro", "lite", "plus", "free", "gratis",
        "new", "nuevo", "for", "para", "de", "la", "el", "los", "las",
        "the", "and", "y", "by", "con", "with", "messenger", "chat",
        "mail", "maps", "store", "play", "manager", "viewer", "browser",
        "client", "service", "services", "inc", "llc", "ltd", "my", "mi",
        "of", "in", "en", "on", "a"
    )

    private val COMPANION_MARKERS = listOf(
        "stickers for", "stickers para", "status saver", "guide for", "guia para",
        "tips for", "consejos para", "theme for", "tema para", "wallpaper",
        "fondos de", "ringtones", "emojis for", "mods for", "mod for",
        "cleaner for", "whatscan", "web scanner", "toolkit for", "helper for",
        "companion for", "shortcut for", "unofficial", "no oficial",
        "מדבקות ל", "מדריך ל"
    )

    private val NON_AUTH_GMS_MARKERS = listOf(
        "my activity", "mi actividad", "web & app activity", "actividad web",
        "youtube history", "historial de youtube", "manage your google account",
        "administra tu cuenta de google", "privacy checkup", "data & privacy",
        "datos y privacidad", "personal info", "informacion personal",
        "security checkup", "payments & subscriptions", "pagos y suscripciones",
        "הפעילות שלי", "היסטוריית youtube", "ניהול חשבון google", "תשלומים ומנויים"
    )

    private val GMS_AUTH_KEYWORDS = listOf(
        "iniciar sesion", "sign in", "acceder",
        "verifica que eres tu", "verify it's you", "verify your identity",
        "ingresa tu contrasena", "enter your password", "contrasena", "password",
        "olvidaste tu contrasena", "forgot password",
        "cuenta de google", "google account",
        "agrega tu cuenta", "add your account", "agregar cuenta", "add account",
        "elige una cuenta", "choose an account",
        "aceptar condiciones", "condiciones del servicio", "terms of service",
        "i agree", "acepto", "verificacion en dos pasos", "2-step verification",
        "permiso de tus padres", "ask your parent", "supervisor",
        "היכנס", "התחבר", "כניסה", "אימות", "אשר את זהותך", "הזן את הסיסמה",
        "סיסמה", "חשבון google", "הוסף חשבון", "בחר חשבון", "תנאי שימוש", "אני מסכים"
    )

    private val VENDING_AUTH_PHRASES = listOf(
        "iniciar sesion", "sign in",
        "agrega tu cuenta", "add your account", "agregar cuenta", "add account",
        "verifica que eres tu", "verify it's you",
        "elige una cuenta", "choose an account",
        "היכנס", "התחבר", "הוסף חשבון", "בחר חשבון"
    )

    // Canonical nav tab buckets so 2+ distinct tabs reliably indicate Home/Browse/Search
    private val NAV_TAB_BUCKETS: List<Pair<String, Set<String>>> = listOf(
        "games" to setOf("games", "juegos", "משחקים"),
        "apps" to setOf("apps", "aplicaciones", "אפליקציות"),
        "books" to setOf("books", "libros", "ספרים"),
        "offers" to setOf("offers", "ofertas", "הצעות"),
        "search" to setOf("search", "buscar", "חיפוש"),
        "foryou" to setOf("for you", "para ti", "בשבילך"),
        "topcharts" to setOf("top charts", "listas de exitos", "מצעדים"),
        "children" to setOf("children", "kids", "ninos", "ילדים"),
        "categories" to setOf("categories", "categorias", "קטגוריות")
    )

    // Strict escape sections (never bare "play protect", never bare "play points", never global "similar apps"/"more by")
    private val ESCAPE_SECTION_PHRASES = listOf(
        "search apps & games", "search apps and games",
        "buscar apps y juegos", "buscar aplicaciones y juegos",
        "חיפוש אפליקציות ומשחקים",
        "manage apps & device", "manage apps and device",
        "administrar dispositivos y apps", "gestionar apps y dispositivo",
        "ניהול אפליקציות ומכשיר",
        "payments & subscriptions", "payments and subscriptions",
        "pagos y suscripciones", "תשלומים ומנויים",
        "budget & order history", "presupuesto e historial", "היסטוריית הזמנות",
        "notifications & offers", "notificaciones y ofertas", "התראות והצעות",
        "redeem gift card", "canjear tarjeta", "מימוש כרטיס מתנה",
        "my apps & games", "mis apps y juegos", "האפליקציות והמשחקים שלי",
        "family library", "biblioteca familiar",
        "general settings", "configuracion general", "הגדרות כלליות"
    )

    private val PLAY_POINTS_SCREEN_MARKERS = listOf(
        "earn", "ganar", "perks", "beneficios",
        "join for free", "unirse gratis",
        "bronze", "silver", "gold", "platinum",
        "bronce", "plata", "oro", "platino",
        "הצטרפות בחינם", "הטבות"
    )

    private val HOME_FEED_MARKERS = listOf(
        "for you", "para ti", "בשבילך",
        "top charts", "listas de exitos", "מצעדים",
        "categories", "categorias", "קטגוריות",
        "recommended for you", "recomendado para ti",
        "suggested for you", "sugerencias para ti",
        "popular apps", "apps populares",
        "events", "eventos",
        "sponsored", "patrocinado",
        "search apps", "buscar apps"
    )

    private val TOP_BAR_CHROME_DESC_MARKERS = listOf(
        "account", "cuenta", "חשבון",
        "notification", "notificacion", "התראות",
        "play points",
        "profile", "perfil", "פרופיל",
        "close", "cerrar", "סגור"
    )

    private val SHEET_CLOSE_MARKERS = setOf(
        "close sheet", "cerrar hoja", "סגור גיליון"
    )

    private val MORE_DETAILS_PHRASES = setOf(
        "more details", "mas detalles", "see more details", "ver mas detalles", "פרטים נוספים"
    )

    private val ESCAPE_SECTION_EXACT_SHORT = setOf(
        "library", "biblioteca", "ספרייה",
        "wishlist", "lista de deseos", "רשימת המשאלות"
    )

    private val OVERFLOW_STRONG_MARKERS = listOf(
        "flag as inappropriate", "marcar como inadecuado", "סימון כבלתי הולם",
        "enable auto update", "enable auto-update",
        "habilitar actualizacion automatica", "הפעלת עדכון אוטומטי"
    )

    private val OVERFLOW_SHARE_EXACT = setOf("share", "compartir", "שתף")

    private val SUBPAGE_TOOLBAR_TITLES = setOf(
        "about this app", "acerca de esta app", "מידע על האפליקציה",
        "data safety", "seguridad de los datos", "בטיחות נתונים",
        "ratings and reviews", "calificaciones y opiniones", "דירוגים וביקורות",
        "what's new", "whats new", "novedades", "מה חדש",
        "similar apps", "apps similares", "אפליקציות דומות",
        "more by", "mas de", "עוד מבית",
        "app support", "asistencia de la app", "תמיכה באפליקציה",
        "developer contact", "contacto del desarrollador", "פרטי המפתח",
        "settings", "configuracion", "הגדרות",
        "search", "buscar", "חיפוש",
        "top charts", "listas de exitos", "מצעדים",
        "categories", "categorias", "קטגוריות",
        "play points"
    )

    private val BODY_SECTION_HEADERS = listOf(
        "about this app", "acerca de esta app", "מידע על האפליקציה",
        "data safety", "seguridad de los datos", "בטיחות נתונים",
        "ratings and reviews", "calificaciones y opiniones", "דירוגים וביקורות",
        "what's new", "whats new", "novedades", "מה חדש",
        "similar apps", "apps similares", "אפליקציות דומות",
        "more by", "mas de", "עוד מבית",
        "app support", "asistencia de la app", "תמיכה באפליקציה",
        "related to this app", "relacionado con esta app", "קשור לאפליקציה זו"
    )

    private val DEVELOPER_PAGE_MARKERS = listOf(
        "all apps", "todas las apps", "כל האפליקציות",
        "more apps", "mas apps", "עוד אפליקציות",
        "visit website", "visitar sitio web", "ביקור באתר",
        "about this developer", "acerca de este desarrollador", "אודות המפתח",
        "featured"
    )

    private val PRODUCT_QUALIFIERS = setOf(
        "business", "kids", "go", "tv", "wear", "studio", "beta", "canary",
        "driver", "partner", "merchant", "seller", "admin"
    )

    private val DIALOG_PHRASES = listOf(
        "download over wi-fi", "descargar por wi-fi", "solo por wi-fi",
        "wait for wi-fi", "esperar a tener wi-fi", "download now", "descargar ahora",
        "use mobile data to download", "usar datos moviles para descargar",
        "when wi-fi is available", "cuando haya wi-fi",
        "complete account setup", "completar la configuracion",
        "not enough space", "no hay suficiente espacio", "free up space", "liberar espacio",
        "uninstall this app", "desinstalar esta app", "do you want to uninstall",
        "quieres desinstalar", "להסיר את האפליקציה",
        "הורדה באמצעות wi-fi", "אין מספיק מקום"
    )

    private val DIALOG_ACTION_BUTTONS = setOf(
        "ok", "aceptar", "accept", "skip", "omitir",
        "continue", "continuar", "cancel", "cancelar",
        "uninstall", "desinstalar", "download now", "descargar ahora",
        "wait for wi-fi", "esperar a tener wi-fi", "free up space", "liberar espacio",
        "got it", "entendido", "אישור", "דלג", "המשך", "ביטול", "הסרה"
    )

    private val ERROR_SCREEN_PHRASES = listOf(
        "item not found", "no se encontro el elemento", "הפריט לא נמצא",
        "no connection", "sin conexion", "אין חיבור",
        "something went wrong", "algo salio mal", "משהו השתבש",
        "server error", "error del servidor", "שגיאת שרת",
        "you're offline", "youre offline", "estas sin conexion", "אין חיבור לאינטרנט"
    )

    private val PROMO_SHEET_MARKERS = listOf(
        "play pass", "join play points", "unete a play points",
        "ask play", "preguntale a play",
        "try it free", "try free", "probar gratis", "subscribe", "suscribirse",
        "turn on notifications", "activar notificaciones", "הפעל התראות",
        "נסה בחינם"
    )

    private val PROMO_DISMISS_BUTTONS = setOf(
        "no thanks", "no, thanks", "no gracias", "no, gracias",
        "not now", "ahora no", "maybe later", "quizas mas tarde", "mas adelante",
        "לא תודה", "לא, תודה", "לא עכשיו", "אולי אחר כך"
    )

    private val NON_UNINSTALL_PRIMARY_WORDS = setOf(
        "install", "instalar", "update", "actualizar", "open", "abrir",
        "התקנה", "התקן", "עדכון", "עדכן", "פתיחה", "פתח"
    )

    private val PRIMARY_ACTION_WORDS = setOf(
        "install", "instalar", "update", "actualizar", "open", "abrir",
        "uninstall", "desinstalar", "enable", "habilitar", "activar",
        "play", "jugar", "try now", "probar", "get", "obtener",
        "התקנה", "התקן", "עדכון", "עדכן", "פתיחה", "פתח", "הסרה", "הסר", "הפעל"
    )

    private val INSTALL_BUTTON_WORDS = setOf("install", "instalar", "התקנה", "התקן")

    private val CANCEL_WORDS = setOf("cancel", "cancelar", "ביטול")

    private val ACTUAL_PROGRESS_PHRASES = listOf(
        "downloading", "descargando", "מוריד",
        "installing", "instalando", "מתקין",
        "pending", "pendiente", "ממתין",
        "waiting for", "esperando"
    )

    private val VERIFIED_PROTECT_PHRASES = listOf(
        "verified by play protect", "verificado por play protect", "מאומת על ידי play protect"
    )

    private val PLAY_PROTECT_SCAN_MARKERS = listOf(
        "no harmful apps", "no se encontraron apps", "לא נמצאו אפליקציות",
        "recently scanned", "escaneadas recientemente", "נסרקו לאחרונה",
        "scan", "analizar", "סריקה"
    )

    private val BOILERPLATE_BADGES = setOf(
        "contains ads", "contiene anuncios", "כולל מודעות",
        "in-app purchases", "compras en la app", "רכישות מתוך האפליקציה",
        "editors' choice", "editors choice", "eleccion del editor", "בחירת העורכים",
        "sponsored", "patrocinado", "ממומן",
        "early access", "acceso anticipado", "גישה מוקדמת",
        "beta", "google play", "verified by play protect", "verificado por play protect",
        "מאומת על ידי play protect", "icon image", "imagen del icono", "תמונת סמל",
        "app icon", "icono de la app", "סמל אפליקציה", "image", "imagen", "תמונה",
        "navigate up", "back", "atras", "search", "buscar", "more options", "mas opciones",
        "cancel", "cancelar", "ביטול", "ok", "got it", "entendido", "skip", "omitir", "דלג",
        "try again", "volver a intentar", "reintentar", "retry",
        "available on more devices", "disponible en mas dispositivos",
        "install on more devices", "instalar en mas dispositivos", "התקנה במכשירים נוספים",
        "editor's choice", "government", "gobierno",
        "official government app", "app oficial del gobierno",
        "teacher approved", "aprobada por profesores",
        "top free", "trending",
        "close sheet", "cerrar hoja", "סגור גיליון",
        "more details", "mas detalles", "see more details", "ver mas detalles", "פרטים נוספים",
        "view in play store", "ver en google play"
    )

    private val METRICS_REGEX = Regex(
        """^(?:\d+(?:[.,]\d+)?\s*(?:★|mb|gb|kb|m\+|k\+|b\+|\+)?|\d+\s*(?:reviews?|resenas|opiniones|ביקורות)|pegi\s*\d+|everyone(?:\s*\d+\+)?|todos|rated for \d+\+|para mayores de \d+|#\d+.*|\d+\s*(?:mil|millones|m|k)\s*(?:descargas|downloads|הורדות)?|\d+(?:[.,]\d+)?\s*★?)$""",
        RegexOption.IGNORE_CASE
    )
    private val PROGRESS_PCT_REGEX = Regex("""(\d{1,3})\s*%""")
    private val COMBINING_MARKS_REGEX = Regex("""\p{Mn}+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val TOKEN_SPLIT_REGEX = Regex("""[^\p{L}\p{N}+]+""")

    private val TOOLBAR_DESC_MARKERS = setOf(
        "navigate up", "back", "atras", "חזרה", "ניווט למעלה",
        "search", "buscar", "חיפוש",
        "more options", "mas opciones", "עוד אפשרויות", "more", "mas",
        "close sheet", "cerrar hoja", "סגור גיליון",
        "close", "cerrar", "סגור"
    )

    // ── Text normalization & Unicode script helpers ──────────────────────────────────────────

    fun fold(raw: String): String {
        if (raw.isBlank()) return ""
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val stripped = COMBINING_MARKS_REGEX.replace(decomposed, "")
        return WHITESPACE_REGEX.replace(stripped.lowercase(Locale.ROOT), " ").trim()
    }

    private fun tokenize(folded: String, dropStopwords: Boolean): List<String> {
        if (folded.isEmpty()) return emptyList()
        val rawTokens = TOKEN_SPLIT_REGEX.split(folded).filter { it.isNotEmpty() }
        if (!dropStopwords) return rawTokens
        val filtered = rawTokens.filter { it !in GENERIC_STOPWORDS }
        // Preserve short 1-2 char app names like "X", "MI", "BB" if all tokens were dropped
        return if (filtered.isNotEmpty()) filtered else rawTokens
    }

    private fun scriptsOf(text: String): Set<Character.UnicodeScript> {
        val out = HashSet<Character.UnicodeScript>(2)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            val sc = Character.UnicodeScript.of(cp)
            if (sc != Character.UnicodeScript.COMMON && sc != Character.UnicodeScript.INHERITED) {
                out.add(sc)
            }
        }
        return out
    }

    private fun hasCommonScript(a: String, b: String): Boolean {
        val sa = scriptsOf(a)
        val sb = scriptsOf(b)
        if (sa.isEmpty() || sb.isEmpty()) {
            // Pure digits/symbols (e.g. "123", "+") must match exactly via caller
            return sa.isEmpty() && sb.isEmpty()
        }
        return sa.any { it in sb }
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (abs(a.length - b.length) > 1) return 2
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = min(min(curr[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            for (j in prev.indices) prev[j] = curr[j]
        }
        return prev[b.length]
    }

    private fun tokenMatches(a: String, b: String): Boolean {
        if (a == b) return true
        // Fuzzy distance 1 ONLY on distinctive words >= 5 chars with same initial letter
        if (a.length >= 5 && b.length >= 5 && a[0] == b[0]) {
            return levenshtein(a, b) == 1
        }
        return false
    }

    // ── Alias building & identity matching ───────────────────────────────────────────────────

    fun buildKnownAliases(packageName: String, labels: Collection<String>): Set<String> {
        val out = LinkedHashSet<String>()
        val cleanPkg = packageName.trim().lowercase(Locale.ROOT)
        for (label in labels) {
            val trimmed = label.trim()
            if (trimmed.isNotEmpty()) out.add(trimmed)
        }
        PACKAGE_SYNONYMS[cleanPkg]?.let { out.addAll(it) }

        val foldedLabels = out.map { fold(it) }.toSet()
        val hasProductQualifier = foldedLabels.any { lbl ->
            tokenize(lbl, dropStopwords = false).any { it in PRODUCT_QUALIFIERS }
        }
        for (group in NAME_SYNONYMS) {
            val foldedGroup = group.map { fold(it) }.toSet()
            if (foldedLabels.any { lbl -> lbl in foldedGroup }) {
                out.addAll(group)
            }
        }

        // Distinctive package segments (avoid generic vendor/suffix segments, and skip bare base
        // segment when the app is a qualified variant like "WhatsApp Business" / "Uber Driver")
        if (!hasProductQualifier && cleanPkg.contains('.')) {
            val parts = cleanPkg.split('.')
            for (part in parts) {
                val p = part.trim()
                if (p.length >= 4 && p !in PACKAGE_GENERIC_SEGMENTS && p.any { it.isLetter() }) {
                    out.add(p)
                }
            }
        }
        return out
    }

    fun isCompanionOrCloneMismatch(observed: String, aliases: Collection<String>): Boolean {
        val obs = fold(observed)
        if (obs.isEmpty()) return false
        val foldedAliases = aliases.map { fold(it) }.filter { it.isNotEmpty() }
        // Exact match to an official alias is never a clone
        if (foldedAliases.any { it == obs }) return false

        for (marker in COMPANION_MARKERS) {
            if (obs.contains(marker) && foldedAliases.none { it.contains(marker) }) {
                return true
            }
        }
        // "Something for WhatsApp" / "Guia para Waze" when alias itself doesn't say "for ..." / "para ..."
        for (alias in foldedAliases) {
            if (alias.length < 3) continue
            val patterns = listOf(" for $alias", " para $alias", " ל$alias")
            for (p in patterns) {
                if (obs.contains(p) && !alias.contains(" for ") && !alias.contains(" para ")) {
                    return true
                }
            }
        }
        // "Dual" prefix/word clone apps (e.g. "Dual Space", "WhatsApp Dual")
        val obsTokens = tokenize(obs, dropStopwords = false)
        if ("dual" in obsTokens && foldedAliases.none { "dual" in tokenize(it, dropStopwords = false) }) {
            return true
        }
        return false
    }

    fun matchesKnownAlias(observedTitle: String, aliases: Collection<String>): Boolean {
        val obs = fold(observedTitle)
        if (obs.isEmpty() || aliases.isEmpty()) return false
        if (isCompanionOrCloneMismatch(observedTitle, aliases)) return false

        val obsTruncated = observedTitle.trimEnd().endsWith("…") || observedTitle.trimEnd().endsWith("...")
        val obsClean = obs.removeSuffix("…").removeSuffix("...").trim()
        if (obsClean.isEmpty()) return false

        val obsAllTokens = tokenize(obsClean, dropStopwords = false)
        val obsDistinct = tokenize(obsClean, dropStopwords = true)
        if (obsAllTokens.isEmpty()) return false

        for (rawAlias in aliases) {
            val alias = fold(rawAlias)
            if (alias.isEmpty()) continue
            if (obsClean == alias) return true
            if (!hasCommonScript(obsClean, alias)) continue

            // Truncated headline prefix match
            if (obsTruncated && obsClean.length >= 4 && alias.startsWith(obsClean)) return true

            val aliasAllTokens = tokenize(alias, dropStopwords = false)
            val aliasDistinct = tokenize(alias, dropStopwords = true)
            if (aliasAllTokens.isEmpty()) continue

            // Short 1-2 char names (e.g. "X", "MI", "BB"): exact single-token match only
            if (alias.length <= 2 || (aliasAllTokens.size == 1 && aliasAllTokens[0].length <= 2)) {
                if (obsAllTokens.size == 1 && obsAllTokens[0] == aliasAllTokens[0]) return true
                continue
            }

            // Require ALL distinctive alias tokens to match observed distinctive tokens
            if (aliasDistinct.isNotEmpty() && obsDistinct.isNotEmpty()) {
                val allAliasFound = aliasDistinct.all { at ->
                    obsDistinct.any { ot -> tokenMatches(at, ot) }
                }
                if (allAliasFound) return true

                // Allow observed subtitle-less exact match when observed is shorter and all obs tokens are in alias,
                // EXCEPT when the alias carries a product variant qualifier (e.g. "WhatsApp Business" vs "WhatsApp").
                val missingQualifier = aliasDistinct.any { it in PRODUCT_QUALIFIERS && it !in obsDistinct }
                val allObsFound = obsDistinct.all { ot ->
                    aliasDistinct.any { at -> tokenMatches(ot, at) }
                }
                if (!missingQualifier && allObsFound && obsDistinct.size >= 1 && obsDistinct.all { it.length >= 4 }) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Strict identity matcher for Phase 2 (after the listing header has been anchored).
     * No fuzzy Levenshtein, no disjoint-script bypass, no single-stopword overlap.
     */
    fun matchesAnchoredTitle(anchoredTitle: String, observedTitle: String): Boolean {
        val anchor = fold(anchoredTitle).removeSuffix("…").removeSuffix("...").trim()
        val obs = fold(observedTitle).removeSuffix("…").removeSuffix("...").trim()
        if (anchor.isEmpty() || obs.isEmpty()) return false
        if (anchor == obs) return true
        if (!hasCommonScript(anchor, obs)) return false

        val minLen = min(anchor.length, obs.length)
        val maxLen = max(anchor.length, obs.length)
        if (minLen >= 6 && minLen.toFloat() / maxLen.toFloat() >= 0.60f) {
            if (anchor.startsWith(obs) || obs.startsWith(anchor)) return true
        }

        val aTokens = tokenize(anchor, dropStopwords = false).toSet()
        val bTokens = tokenize(obs, dropStopwords = false).toSet()
        if (aTokens.isEmpty() || bTokens.isEmpty()) return false
        val inter = aTokens.intersect(bTokens).size
        val union = aTokens.union(bTokens).size
        return union > 0 && inter.toFloat() / union.toFloat() >= 0.80f
    }

    fun isPromoDismissButton(text: String): Boolean {
        val f = fold(text)
        return f.isNotEmpty() && f in PROMO_DISMISS_BUTTONS
    }

    /**
     * Returns true for clicks that are expected before the listing header is anchored
     * (e.g. fast tap on Install/Update/More details/dialog buttons) so we don't treat
     * them as a user escape before localized anchoring.
     */
    fun isSafePreAnchorClick(texts: Collection<String>): Boolean {
        for (raw in texts) {
            val f = fold(raw)
            if (f.isEmpty()) continue
            if (f in PRIMARY_ACTION_WORDS || f in CANCEL_WORDS || f in DIALOG_ACTION_BUTTONS || f in MORE_DETAILS_PHRASES) {
                return true
            }
        }
        return false
    }

    // ── Main policy evaluation ───────────────────────────────────────────────────────────────

    fun evaluateScreen(snapshot: ScreenSnapshot, state: SessionState): EvaluationResult {
        if (snapshot.hasOtherAppSplitWindow) {
            return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "split_screen")
        }

        val d = snapshot.density.coerceAtLeast(1f)
        fun dp(v: Float): Int = (v * d).toInt()

        val allLines = decomposeLines(snapshot.nodes)
        val foldedTexts = allLines.map { it.folded }.filter { it.isNotEmpty() }

        // Non-Play Store packages (GMS / GSF login)
        if (snapshot.packageName != PKG_PLAY_STORE) {
            return evaluateNonVending(snapshot, state, foldedTexts)
        }

        // 1. Hard escape: editable input (Search, Redeem, Review)
        if (snapshot.nodes.any { it.isEditable || it.className.endsWith("EditText", ignoreCase = true) }) {
            return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "editable_input")
        }

        // 2. Hard escape: >= 2 distinct Play Store navigation tabs
        // During cold-start LAUNCHING, Play Store briefly renders its empty bottom-nav shell
        // (Games | Apps | Search | Books | You + spinner) or warm Home before pushing the listing.
        val matchedTabBuckets = HashSet<String>()
        for (line in allLines) {
            if (line.folded.length > 26) continue
            for ((bucket, labels) in NAV_TAB_BUCKETS) {
                if (line.folded in labels) {
                    matchedTabBuckets.add(bucket)
                }
            }
            if (matchedTabBuckets.size >= 2) {
                if (state.phase != Phase.LAUNCHING || state.userInteractedBeforeAnchor) {
                    return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "play_nav_tabs")
                }
                val hasInstallBtn = allLines.any { it.folded in INSTALL_BUTTON_WORDS }
                val hasHomeFeedContent = hasInstallBtn ||
                    foldedTexts.any { txt -> HOME_FEED_MARKERS.any { txt.contains(it) } }
                return if (hasHomeFeedContent) {
                    if (state.elapsedSinceLaunchMs < LAUNCH_TRANSIENT_HOME_GRACE_MS) {
                        EvaluationResult(ScreenDecision.WAIT_LOADING, "launching_transient_home")
                    } else {
                        EvaluationResult(ScreenDecision.EXIT_ESCAPE, "play_nav_tabs")
                    }
                } else {
                    if (state.elapsedSinceLaunchMs < LAUNCH_NAV_SHELL_GRACE_MS) {
                        EvaluationResult(ScreenDecision.WAIT_LOADING, "launching_nav_shell")
                    } else {
                        EvaluationResult(ScreenDecision.EXIT_ESCAPE, "play_nav_tabs")
                    }
                }
            }
        }

        // 3. Hard escape: overflow menu (⋮)
        val isOverflowStrong = foldedTexts.any { txt -> OVERFLOW_STRONG_MARKERS.any { txt.contains(it) } }
        if (isOverflowStrong) {
            return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "overflow_menu")
        }
        val hasDialogPhrase = foldedTexts.any { txt -> DIALOG_PHRASES.any { txt.contains(it) } }
        val isFloatingMenu = snapshot.hasBackingListingWindow &&
            snapshot.windowHeight < (snapshot.screenHeightPx * 0.88f).toInt()
        if (isFloatingMenu && !hasDialogPhrase &&
            foldedTexts.any { it in OVERFLOW_SHARE_EXACT }
        ) {
            return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "overflow_menu_share")
        }

        // 4. Hard escape: disallowed sections (never bare "play protect")
        for (txt in foldedTexts) {
            if (txt.length <= 22 && txt in ESCAPE_SECTION_EXACT_SHORT) {
                return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "escape_section:$txt")
            }
            for (phrase in ESCAPE_SECTION_PHRASES) {
                if (txt.contains(phrase)) {
                    return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "escape_section:$phrase")
                }
            }
        }
        val hasVerifiedProtect = foldedTexts.any { txt -> VERIFIED_PROTECT_PHRASES.any { txt.contains(it) } }
        if (!hasVerifiedProtect && foldedTexts.any { it.contains("play protect") } &&
            foldedTexts.any { txt -> PLAY_PROTECT_SCAN_MARKERS.any { txt.contains(it) } }
        ) {
            return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "play_protect_screen")
        }
        if (foldedTexts.any { it.contains("play points") } &&
            foldedTexts.any { txt -> PLAY_POINTS_SCREEN_MARKERS.any { txt == it || txt.contains(it) } }
        ) {
            return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "play_points_screen")
        }

        // 5. Dynamic toolbar or inline details bottom-sheet header measurement
        val (toolbarBottomPx, isInlineDetailsSheet) = measureToolbarAndSheet(snapshot, d)
        val toolbarTitleLines = allLines.filter { line ->
            val isAvatarInitial = line.rawText.length == 1 &&
                line.width <= dp(52f) &&
                line.isClickable &&
                (state.anchoredTitle.isNullOrBlank() || fold(state.anchoredTitle) != line.folded)
            val isTopBarChromeDesc = line.isFromContentDescOnly &&
                TOP_BAR_CHROME_DESC_MARKERS.any { line.folded.contains(it) }
            line.bottom <= toolbarBottomPx + dp(8f) &&
                line.centerY <= toolbarBottomPx &&
                !isToolbarIconOrControl(line, dp(6f)) &&
                !isTopBarChromeDesc &&
                !isAvatarInitial &&
                !isMetricText(line.rawText, line.folded) &&
                !isActionOrCancelButton(line.folded) &&
                !isBoilerplateNoise(line.folded) &&
                line.rawText.length in 1..75
        }
        for (tbLine in toolbarTitleLines) {
            if (isSubpageToolbarTitle(tbLine.folded)) {
                return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "subpage_toolbar:${tbLine.rawText}")
            }
        }

        // 6. Check action buttons, metrics, and download progress
        val primaryActions = allLines.filter { it.folded in PRIMARY_ACTION_WORDS && it.top >= toolbarBottomPx - dp(8f) }
        val hasNonUninstallPrimaryAction = primaryActions.any { it.folded in NON_UNINSTALL_PRIMARY_WORDS }
        val installButtonsCount = allLines.count { it.folded in INSTALL_BUTTON_WORDS && it.top >= toolbarBottomPx - dp(8f) }
        val hasPrimaryListingAction = primaryActions.isNotEmpty()
        val metricsMaxTop = toolbarBottomPx + max(dp(380f), (snapshot.windowHeight * 0.55f).toInt())
        val hasListingMetrics = allLines.any {
            it.top >= toolbarBottomPx - dp(8f) &&
                it.top <= metricsMaxTop &&
                isMetricText(it.rawText, it.folded)
        }
        val (hasDownloadProgress, progressPct) = detectDownloadProgress(allLines, toolbarBottomPx, dp(8f))

        // 7. Bare Play Store Sign-In prompt (PASS_THROUGH_AUTH)
        if (!hasPrimaryListingAction && !hasListingMetrics && !hasDownloadProgress &&
            foldedTexts.any { txt -> VENDING_AUTH_PHRASES.any { txt.contains(it) } }
        ) {
            return EvaluationResult(ScreenDecision.PASS_THROUGH_AUTH, "vending_sign_in")
        }

        // 8. Legitimate promo / AI assistant bottom sheet
        val isPromoSheet = foldedTexts.any { txt -> PROMO_SHEET_MARKERS.any { txt.contains(it) } }
        val dismissLine = allLines.firstOrNull { isPromoDismissButton(it.rawText) || isPromoDismissButton(it.folded) }
        if (isPromoSheet && dismissLine != null && !hasPrimaryListingAction) {
            return if (state.promoDismissAttempts >= MAX_PROMO_DISMISS_ATTEMPTS) {
                EvaluationResult(ScreenDecision.EXIT_ESCAPE, "promo_not_dismissed")
            } else {
                EvaluationResult(
                    decision = ScreenDecision.PROMO_DISMISSABLE,
                    reason = "promo_sheet",
                    dismissButtonText = dismissLine.rawText.ifBlank { dismissLine.folded }
                )
            }
        }
        if (isFloatingMenu && isPromoSheet && dismissLine != null) {
            return if (state.promoDismissAttempts >= MAX_PROMO_DISMISS_ATTEMPTS) {
                EvaluationResult(ScreenDecision.EXIT_ESCAPE, "promo_not_dismissed")
            } else {
                EvaluationResult(
                    decision = ScreenDecision.PROMO_DISMISSABLE,
                    reason = "floating_promo_sheet",
                    dismissButtonText = dismissLine.rawText.ifBlank { dismissLine.folded }
                )
            }
        }

        // 9. Legitimate confirmation dialogs (never confuse inline details bottom sheet with a dialog)
        val hasDialogButton = allLines.any { it.folded in DIALOG_ACTION_BUTTONS }
        val isFloatingDialog = snapshot.hasBackingListingWindow &&
            snapshot.windowHeight < (snapshot.screenHeightPx * 0.75f).toInt() &&
            !isInlineDetailsSheet &&
            !isPromoSheet &&
            !hasListingMetrics &&
            !hasNonUninstallPrimaryAction &&
            hasDialogButton
        if (isFloatingDialog ||
            (hasDialogPhrase && !hasListingMetrics && hasDialogButton)
        ) {
            return EvaluationResult(ScreenDecision.ALLOW_DIALOG, "confirmation_dialog")
        }

        // 10. Detect scrolled body section headers near the top
        val bodySectionLines = allLines.filter { line ->
            line.top >= toolbarBottomPx - dp(8f) &&
                BODY_SECTION_HEADERS.any { hdr ->
                    line.folded == hdr || (line.folded.startsWith(hdr) && line.folded.length <= hdr.length + 28)
                }
        }
        val minBodySectionTopPx = bodySectionLines.minOfOrNull { it.top } ?: Int.MAX_VALUE
        val scrolledBodySectionAtTop = minBodySectionTopPx <= toolbarBottomPx + dp(110f)

        // 11. Detect developer page (even when Developer Name == App Name, e.g., Waze)
        if (!isInlineDetailsSheet) {
            val devCutoffY = toolbarBottomPx + (snapshot.windowHeight * 0.48f).toInt()
            val hasDeveloperMarker = allLines.any { line ->
                line.top >= toolbarBottomPx - dp(8f) &&
                    line.top <= devCutoffY &&
                    DEVELOPER_PAGE_MARKERS.any { m -> line.folded == m }
            }
            if (hasDeveloperMarker && (!hasListingMetrics || installButtonsCount >= 2)) {
                return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "developer_page")
            }
            if (installButtonsCount >= 2 && !hasListingMetrics) {
                return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "multi_install_list")
            }
        }

        // 12. Extract header candidates strictly BELOW toolbar
        val headerBandMaxTop = toolbarBottomPx + max(dp(320f), (snapshot.windowHeight * 0.45f).toInt())
        val windowBottomSafe = snapshot.windowBottom - dp(40f)
        val candidates = extractHeaderCandidates(
            allLines = allLines,
            toolbarBottomPx = toolbarBottomPx,
            headerBandMaxTop = headerBandMaxTop,
            windowBottomSafe = windowBottomSafe,
            minBodySectionTopPx = minBodySectionTopPx,
            dp6 = dp(6f)
        )

        // 13. Legitimate error screens when there are no listing actions or metrics
        if (!hasPrimaryListingAction && !hasListingMetrics &&
            foldedTexts.any { txt -> ERROR_SCREEN_PHRASES.any { txt.contains(it) } }
        ) {
            return EvaluationResult(ScreenDecision.ALLOW_ERROR_SCREEN, "play_error_screen")
        }

        // 14. Collapsed sticky toolbar title extraction
        val stickyToolbarTitles = toolbarTitleLines.filter { line ->
            !isGenericPlayBranding(line.folded) && line.rawText.length >= 1
        }
        val stickyToolbarTitle = stickyToolbarTitles.firstOrNull()

        // ── Phase 2: Anchored listing verification & scroll detection ────────────────────────
        if (state.phase == Phase.LISTING && !state.anchoredTitle.isNullOrBlank()) {
            val anchored = state.anchoredTitle
            val rotated = state.anchoredWindowWidthPx > 0 &&
                abs(snapshot.windowWidth - state.anchoredWindowWidthPx) > dp(24f)
            val maxAllowedTopPx = if (!rotated && state.anchoredHeaderTopPx >= 0) {
                state.anchoredHeaderTopPx + dp(72f)
            } else {
                headerBandMaxTop
            }

            val inRangeCandidates = candidates.filter { it.top <= maxAllowedTopPx }
            val matchingHeader = inRangeCandidates.firstOrNull { cand ->
                matchesAnchoredTitle(anchored, cand.rawText)
            }

            if (matchingHeader != null &&
                !(stickyToolbarTitle != null && matchingHeader.top < toolbarBottomPx + dp(10f))
            ) {
                return EvaluationResult(
                    decision = ScreenDecision.ALLOW_LISTING,
                    reason = "anchored_header_visible",
                    observedTitle = matchingHeader.rawText,
                    observedHeaderTopPx = matchingHeader.top,
                    observedHeaderBottomPx = matchingHeader.bottom,
                    hasDownloadProgress = hasDownloadProgress,
                    detectedProgressPct = progressPct
                )
            }

            // Immediate exits on positive scroll/escape signals (0 ms)
            if (stickyToolbarTitle != null) {
                return if (matchesAnchoredTitle(anchored, stickyToolbarTitle.rawText)) {
                    EvaluationResult(
                        ScreenDecision.EXIT_SCROLLED_PAST_HEADER,
                        "sticky_collapsed_toolbar:${stickyToolbarTitle.rawText}"
                    )
                } else {
                    EvaluationResult(
                        ScreenDecision.EXIT_WRONG_APP,
                        "sticky_toolbar_other_app:${stickyToolbarTitle.rawText}"
                    )
                }
            }
            if (scrolledBodySectionAtTop) {
                return EvaluationResult(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, "body_section_at_top")
            }
            val topCand = candidates.firstOrNull()
            if (topCand != null && !state.anchoredDeveloper.isNullOrBlank() &&
                fold(topCand.rawText) == fold(state.anchoredDeveloper)
            ) {
                return EvaluationResult(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, "developer_only_at_top")
            }
            if (topCand != null && !matchesAnchoredTitle(anchored, topCand.rawText)) {
                return EvaluationResult(ScreenDecision.EXIT_WRONG_APP, "header_mismatch:${topCand.rawText}")
            }
            if (snapshot.fromScrollEvent) {
                return EvaluationResult(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, "scroll_hid_header")
            }
            // Anti-flicker hysteresis only when nothing positive indicates scroll or wrong app
            return if (state.missingHeaderSinceMs > 0L &&
                state.nowMs - state.missingHeaderSinceMs >= MISSING_HEADER_GRACE_MS
            ) {
                EvaluationResult(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, "header_missing_sustained")
            } else {
                EvaluationResult(ScreenDecision.WAIT_LOADING, "header_missing_grace")
            }
        }

        // ── Phase 1: Initial listing launch / returning from PASS_THROUGH_AUTH ───────────────
        val topCandidate = candidates.firstOrNull()
        if (topCandidate == null) {
            if (stickyToolbarTitle != null && state.elapsedSinceLaunchMs >= 1_000L) {
                return EvaluationResult(
                    ScreenDecision.EXIT_SCROLLED_PAST_HEADER,
                    "launch_sticky_toolbar:${stickyToolbarTitle.rawText}"
                )
            }
            if (scrolledBodySectionAtTop) {
                return EvaluationResult(ScreenDecision.EXIT_SCROLLED_PAST_HEADER, "launch_body_section_at_top")
            }
            return if (state.elapsedSinceLaunchMs >= LAUNCH_TIMEOUT_MS) {
                EvaluationResult(ScreenDecision.EXIT_ESCAPE, "launch_timeout")
            } else {
                EvaluationResult(ScreenDecision.WAIT_LOADING, "waiting_for_header")
            }
        }

        val devCandidate = candidates.firstOrNull { cand ->
            cand !== topCandidate &&
                cand.top >= topCandidate.top &&
                cand.top <= topCandidate.bottom + dp(56f) &&
                fold(cand.rawText) != fold(topCandidate.rawText)
        }

        if (isCompanionOrCloneMismatch(topCandidate.rawText, state.knownAliases)) {
            return EvaluationResult(ScreenDecision.EXIT_WRONG_APP, "companion_or_clone:${topCandidate.rawText}")
        }

        if (matchesKnownAlias(topCandidate.rawText, state.knownAliases)) {
            return EvaluationResult(
                decision = ScreenDecision.ALLOW_LISTING,
                reason = "alias_matched",
                observedTitle = topCandidate.rawText,
                observedDeveloper = devCandidate?.rawText,
                observedHeaderTopPx = topCandidate.top,
                observedHeaderBottomPx = topCandidate.bottom,
                shouldAnchorNow = true,
                hasDownloadProgress = hasDownloadProgress,
                detectedProgressPct = progressPct
            )
        }

        if (!state.previousAnchoredTitle.isNullOrBlank() &&
            matchesAnchoredTitle(state.previousAnchoredTitle, topCandidate.rawText)
        ) {
            return if (state.elapsedSinceLaunchMs < STALE_PREVIOUS_APP_GRACE_MS) {
                EvaluationResult(ScreenDecision.WAIT_LOADING, "stale_previous_app:${topCandidate.rawText}")
            } else {
                EvaluationResult(ScreenDecision.EXIT_WRONG_APP, "stale_previous_app_timeout:${topCandidate.rawText}")
            }
        }

        // Unknown / localized title fallback: only anchor if user has NOT interacted yet,
        // settle window has elapsed, and screen has clean single-app listing signals.
        if (state.userInteractedBeforeAnchor) {
            return EvaluationResult(ScreenDecision.EXIT_WRONG_APP, "interacted_before_anchor:${topCandidate.rawText}")
        }
        if (state.elapsedSinceLaunchMs < LOCALIZED_ANCHOR_SETTLE_MS) {
            return EvaluationResult(ScreenDecision.WAIT_LOADING, "localized_settle:${topCandidate.rawText}")
        }
        val cleanListingSignals = hasPrimaryListingAction || hasListingMetrics || devCandidate != null
        return if (cleanListingSignals) {
            EvaluationResult(
                decision = ScreenDecision.ALLOW_LISTING,
                reason = "localized_anchored",
                observedTitle = topCandidate.rawText,
                observedDeveloper = devCandidate?.rawText,
                observedHeaderTopPx = topCandidate.top,
                observedHeaderBottomPx = topCandidate.bottom,
                shouldAnchorNow = true,
                hasDownloadProgress = hasDownloadProgress,
                detectedProgressPct = progressPct
            )
        } else if (state.elapsedSinceLaunchMs >= LAUNCH_TIMEOUT_MS) {
            EvaluationResult(ScreenDecision.EXIT_ESCAPE, "launch_timeout_unrecognized")
        } else {
            EvaluationResult(ScreenDecision.WAIT_LOADING, "waiting_listing_signals")
        }
    }

    // ── Internal helpers ─────────────────────────────────────────────────────────────────────

    private fun evaluateNonVending(
        snapshot: ScreenSnapshot,
        state: SessionState,
        foldedTexts: List<String>
    ): EvaluationResult {
        if (snapshot.packageName == PKG_GSF_LOGIN || snapshot.packageName == PKG_GMS) {
            if (foldedTexts.any { txt -> NON_AUTH_GMS_MARKERS.any { txt.contains(it) } }) {
                return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "gms_non_auth")
            }
            val hasAuthSignal = snapshot.packageName == PKG_GSF_LOGIN ||
                state.phase == Phase.PASS_THROUGH_AUTH ||
                foldedTexts.any { txt -> GMS_AUTH_KEYWORDS.any { txt.contains(it) } } ||
                snapshot.nodes.any { it.isEditable || it.className.endsWith("EditText", ignoreCase = true) }
            return if (hasAuthSignal) {
                EvaluationResult(ScreenDecision.PASS_THROUGH_AUTH, "gms_auth")
            } else {
                EvaluationResult(ScreenDecision.EXIT_ESCAPE, "gms_unknown")
            }
        }
        return EvaluationResult(ScreenDecision.EXIT_ESCAPE, "other_package:${snapshot.packageName}")
    }

    private fun measureToolbarAndSheet(snapshot: ScreenSnapshot, density: Float): Pair<Int, Boolean> {
        fun dp(v: Float): Int = (v * density).toInt()
        val effectiveStatusBar = if (snapshot.windowTop >= snapshot.statusBarHeightPx / 2) {
            0
        } else {
            snapshot.statusBarHeightPx
        }
        val maxControlTop = snapshot.windowTop + max(snapshot.statusBarHeightPx, dp(48f)) + dp(56f)
        val maxControlBottom = snapshot.windowTop + dp(128f)
        var maxBottom = -1
        for (n in snapshot.nodes) {
            if (n.top > maxControlTop || n.bottom > maxControlBottom) continue
            if (n.height !in dp(16f)..dp(72f) || n.width > dp(96f)) continue
            val descFold = fold(n.contentDescription)
            val isToolbarClass = n.className.endsWith("ImageButton", ignoreCase = true) ||
                n.className.endsWith("ImageView", ignoreCase = true) ||
                n.className.endsWith("Button", ignoreCase = true)
            val isToolbarDesc = descFold.isNotEmpty() && TOOLBAR_DESC_MARKERS.any { descFold.contains(it) }
            if ((n.isClickable && isToolbarClass) || isToolbarDesc) {
                if (n.bottom > maxBottom) maxBottom = n.bottom
            }
        }
        if (maxBottom > snapshot.windowTop) {
            return maxBottom.coerceIn(snapshot.windowTop + dp(36f), snapshot.windowTop + dp(124f)) to false
        }

        // Check for inline details bottom-sheet header ("Google Play | ⋮ | ✕ Close sheet")
        val sheetMaxTop = snapshot.windowTop + (snapshot.windowHeight * 0.65f).toInt()
        var sheetTop = Int.MAX_VALUE
        var sheetBottom = -1
        for (n in snapshot.nodes) {
            if (n.top < snapshot.windowTop || n.top > sheetMaxTop) continue
            val txtFold = fold(n.text)
            val descFold = fold(n.contentDescription)
            val isSheetHeaderNode = (txtFold.isNotEmpty() && isGenericPlayBranding(txtFold)) ||
                (descFold.isNotEmpty() && (isGenericPlayBranding(descFold) || descFold in SHEET_CLOSE_MARKERS))
            if (isSheetHeaderNode) {
                if (n.top < sheetTop) sheetTop = n.top
                if (n.bottom > sheetBottom) sheetBottom = n.bottom
            }
        }
        if (sheetTop != Int.MAX_VALUE && sheetBottom > sheetTop) {
            for (n in snapshot.nodes) {
                if (n.height > dp(72f)) continue
                if (abs(n.top - sheetTop) <= dp(32f) && n.bottom > sheetBottom) {
                    sheetBottom = n.bottom
                }
            }
            val clamped = sheetBottom.coerceIn(
                snapshot.windowTop + dp(36f),
                snapshot.windowTop + (snapshot.windowHeight * 0.72f).toInt()
            )
            return clamped to true
        }

        return (snapshot.windowTop + effectiveStatusBar + dp(56f))
            .coerceIn(snapshot.windowTop + dp(36f), snapshot.windowTop + dp(124f)) to false
    }

    private fun decomposeLines(nodes: List<NodeSnapshot>): List<VirtualLine> {
        val out = ArrayList<VirtualLine>(nodes.size)
        for (n in nodes) {
            val hasText = n.text.isNotBlank()
            val rawSource = if (hasText) n.text else n.contentDescription
            if (rawSource.isBlank()) continue
            val parts = rawSource.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            if (parts.size == 1) {
                out.add(
                    VirtualLine(
                        rawText = parts[0],
                        folded = fold(parts[0]),
                        top = n.top,
                        bottom = n.bottom,
                        left = n.left,
                        right = n.right,
                        isFromContentDescOnly = !hasText,
                        isHeading = n.isHeading,
                        isClickable = n.isClickable,
                        viewId = n.viewId,
                        className = n.className
                    )
                )
            } else {
                val totalH = (n.bottom - n.top).coerceAtLeast(parts.size)
                val step = totalH.toFloat() / parts.size.toFloat()
                for (i in parts.indices) {
                    val lt = n.top + (i * step).toInt()
                    val lb = if (i == parts.lastIndex) n.bottom else n.top + ((i + 1) * step).toInt()
                    out.add(
                        VirtualLine(
                            rawText = parts[i],
                            folded = fold(parts[i]),
                            top = lt,
                            bottom = max(lb, lt + 1),
                            left = n.left,
                            right = n.right,
                            isFromContentDescOnly = !hasText,
                            isHeading = n.isHeading && i == 0,
                            isClickable = n.isClickable,
                            viewId = n.viewId,
                            className = n.className
                        )
                    )
                }
            }
        }
        return out
    }

    private fun extractHeaderCandidates(
        allLines: List<VirtualLine>,
        toolbarBottomPx: Int,
        headerBandMaxTop: Int,
        windowBottomSafe: Int,
        minBodySectionTopPx: Int,
        dp6: Int
    ): List<VirtualLine> {
        val raw = allLines.filter { line ->
            line.bottom > toolbarBottomPx + dp6 &&
                line.centerY >= toolbarBottomPx &&
                line.top <= headerBandMaxTop &&
                line.top < windowBottomSafe &&
                line.top < minBodySectionTopPx &&
                line.rawText.length in 1..75 &&
                !isBoilerplateNoise(line.folded) &&
                !isActionOrCancelButton(line.folded) &&
                !isMetricText(line.rawText, line.folded) &&
                !isProgressLine(line.folded) &&
                !isBodySectionTitle(line.folded) &&
                !isGenericPlayBranding(line.folded)
        }
        return raw.sortedWith(
            compareBy<VirtualLine>(
                { it.isFromContentDescOnly },
                { !(it.viewId.contains("title", ignoreCase = true) && it.top <= toolbarBottomPx + dp6 * 32) },
                { it.top },
                { it.left }
            )
        )
    }

    private fun detectDownloadProgress(
        allLines: List<VirtualLine>,
        toolbarBottomPx: Int,
        dp8: Int
    ): Pair<Boolean, Int?> {
        var foundPct: Int? = null
        var hasCancel = false
        var hasProgressWord = false
        for (line in allLines) {
            if (line.top < toolbarBottomPx - dp8) continue
            if (line.folded in CANCEL_WORDS) hasCancel = true
            if (ACTUAL_PROGRESS_PHRASES.any { line.folded.contains(it) }) hasProgressWord = true
            if (foundPct == null) {
                val m = PROGRESS_PCT_REGEX.find(line.rawText)
                if (m != null) {
                    val v = m.groupValues[1].toIntOrNull()
                    if (v != null && v in 0..100) foundPct = v
                }
            }
        }
        val active = foundPct != null || (hasCancel && hasProgressWord)
        return active to foundPct
    }

    private fun isToolbarIconOrControl(line: VirtualLine, dp6: Int): Boolean {
        if (line.isFromContentDescOnly && TOOLBAR_DESC_MARKERS.any { line.folded.contains(it) }) return true
        return line.width <= dp6 * 12 && line.folded.isEmpty()
    }

    private fun isSubpageToolbarTitle(folded: String): Boolean {
        if (folded in SUBPAGE_TOOLBAR_TITLES) return true
        return SUBPAGE_TOOLBAR_TITLES.any { it.length >= 6 && folded.startsWith("$it ") }
    }

    private fun isBodySectionTitle(folded: String): Boolean {
        return BODY_SECTION_HEADERS.any { folded == it }
    }

    private fun isActionOrCancelButton(folded: String): Boolean {
        return folded in PRIMARY_ACTION_WORDS || folded in CANCEL_WORDS
    }

    private fun isBoilerplateNoise(folded: String): Boolean {
        if (folded.isEmpty()) return true
        if (folded in BOILERPLATE_BADGES) return true
        if (VERIFIED_PROTECT_PHRASES.any { folded.contains(it) }) return true
        if (folded.contains("icon image") || folded.contains("imagen del icono")) return true
        return false
    }

    private fun isGenericPlayBranding(folded: String): Boolean {
        return folded == "google play" || folded == "play store" || folded == "google play store"
    }

    private fun isMetricText(raw: String, folded: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (PROGRESS_PCT_REGEX.matches(trimmed)) return true
        return METRICS_REGEX.matches(folded)
    }

    private fun isProgressLine(folded: String): Boolean {
        if (ACTUAL_PROGRESS_PHRASES.any { folded.startsWith(it) }) return true
        if (folded.contains(" of ") && (folded.contains(" mb") || folded.contains(" gb"))) return true
        if (folded.contains(" de ") && (folded.contains(" mb") || folded.contains(" gb"))) return true
        return false
    }

    private val VirtualLine.width: Int get() = (right - left).coerceAtLeast(0)
}
