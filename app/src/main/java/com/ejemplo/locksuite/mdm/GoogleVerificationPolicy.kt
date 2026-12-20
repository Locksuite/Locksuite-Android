package com.ejemplo.locksuite.mdm

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * GoogleVerificationPolicy — Motor de confinamiento hermético para el Microvisor
 * de Verificaciones de Google (B.92, 20/10/2026; revisado el 22/10/2026; video selfie B.147).
 *
 * ═════════════════════════════════════════════════════════════════════════════
 * QUÉ PROBLEMA RESUELVE
 * ═════════════════════════════════════════════════════════════════════════════
 * En un celular kosher administrado por LockSuite, los navegadores están
 * suspendidos para impedir la navegación libre por internet.
 *
 * Cuando el usuario inicia sesión o crea una cuenta en una computadora, Google puede
 * exigir un desafío escaneando un código QR con el teléfono para validar la línea:
 *   `https://accounts.google.com/devicephoneverification/begin?flow=browser&plt=...`
 * o una verificación por video selfie:
 *   `https://selfie.app.google/<id>` → `https://myaccount.google.com/video-verification/...`
 *
 * Esta clase es una FUNCIÓN PURA (sin dependencias del framework de Android)
 * que garantiza que el WebView del microvisor solo pueda cargar y navegar en
 * pantallas legítimas de verificación de Google, bloqueando de forma absoluta
 * cualquier intento de escape hacia búsquedas, YouTube, Mi Actividad, creación
 * de cuentas, gestión general de cuenta o la web abierta.
 *
 * ═════════════════════════════════════════════════════════════════════════════
 * ⚠️ DOS COSAS QUE HAY QUE SABER ANTES DE TOCAR ESTO (22/10/2026)
 * ═════════════════════════════════════════════════════════════════════════════
 * 1. **Este WebView NO pasa por la Capa 2.** La VPN de DNS excluye a LockSuite de su
 *    propio túnel (`addDisallowedApplication(packageName)` en `KosherVpnService`), y
 *    la Capa 3 ignora los eventos del propio paquete. O sea que lo que decide esta
 *    clase es la ÚNICA barrera del microvisor. Ante la duda, se bloquea.
 *
 * 2. **El flujo del QR por SMS TERMINA EN UN SMS.** La página de Google lo dice textual:
 *    *"Your phone will open an SMS message with a code you need to send to verify your
 *    phone"* (`/devicephoneverification/consent`, botón "Send SMS"). El botón navega a
 *    un `sms:` con el número de Google y el código. La versión del 20/10 bloqueaba
 *    todo `sms:` como "navegación externa", así que **la verificación no podía
 *    terminar nunca**. Ahora el `sms:` NO es una navegación (sigue siendo `false` en
 *    [isNavigationAllowed]): es un pedido aparte, que solo se acepta desde una página
 *    de `/devicephoneverification` ([isSmsHandoffContext]), se valida entero
 *    ([parseSmsHandoff]) y se entrega a la app de Mensajes con el borrador armado. El
 *    usuario lo envía él mismo desde Mensajes: nada sale sin que lo vea.
 */
object GoogleVerificationPolicy {

    /** Paquete oficial de Google Play Services (único receptor permitido para handoff FIDO2/Passkeys). */
    const val GMS_PACKAGE = "com.google.android.gms"

    /** Host principal de autenticación y desafíos QR por SMS */
    const val ALLOWED_NAV_HOST = "accounts.google.com"

    /** Host de verificación por video selfie y aprobación web (solo rutas confinadas) */
    const val VIDEO_VERIFICATION_HOST = "myaccount.google.com"

    /** Host del acortador oficial de Google para QR de video selfie */
    const val SELFIE_SHORTLINK_HOST = "selfie.app.google"

    /** Host de pantallas intermedias post-2SV de Google (Digital Guide: `/web/...`, nunca entrada). */
    const val GDS_HOST = "gds.google.com"

    /** Acortador oficial de Google (`g.co`), admitido SOLO para `/verifyaccount` y `/verify`. */
    const val G_CO_HOST = "g.co"

    /** `www.google.com` / `google.com`: admitidos SOLO para `/accounts/SetOSID` (salto SSO) y `/device` (código). */
    const val WWW_GOOGLE_HOST = "www.google.com"
    private const val APEX_GOOGLE_HOST = "google.com"

    /** Destino oficial de `g.co/verifyaccount` para aprobar inicios de sesión desde otro equipo. */
    const val WEB_APPROVAL_URL = "https://myaccount.google.com/webapproval"

    /** Destino oficial de `google.com/device` para ingresar códigos de verificación de otro equipo. */
    const val DEVICE_CODE_URL = "https://accounts.google.com/device"

    /** Host de cookies SSO de Google para cuentas (solo el redirector exacto `/accounts/SetSID`). */
    private const val YOUTUBE_ACCOUNTS_HOST = "accounts.youtube.com"

    /** Redirectores exactos de cookies SSO (solo saltos en WebView, nunca entrada ni subrecurso). */
    private const val SET_OSID_PATH = "/accounts/setosid"
    private const val SET_SID_PATH = "/accounts/setsid"

    /**
     * Lista oficial de 186 sufijos ccTLD de Google (`google.com/supported_domains`, sin `com`).
     * Solo se usan para el salto exacto `https://accounts.google.<ccTLD>/accounts/SetSID`
     * durante el login internacional (ej. `com.ar`, `co.il`, `com.br`, `co.uk`).
     */
    private val GOOGLE_CCTLD_SUFFIXES = setOf(
        "ad", "ae", "al", "am", "as", "at", "az", "ba", "be", "bf", "bg", "bi", "bj", "bs", "bt",
        "by", "ca", "cat", "cd", "cf", "cg", "ch", "ci", "cl", "cm", "cn", "co.ao", "co.bw",
        "co.ck", "co.cr", "co.id", "co.il", "co.in", "co.jp", "co.ke", "co.kr", "co.ls", "co.ma",
        "co.mz", "co.nz", "co.th", "co.tz", "co.ug", "co.uk", "co.uz", "co.ve", "co.vi", "co.za",
        "co.zm", "co.zw", "com.af", "com.ag", "com.ar", "com.au", "com.bd", "com.bh", "com.bn",
        "com.bo", "com.br", "com.bz", "com.co", "com.cu", "com.cy", "com.do", "com.ec", "com.eg",
        "com.et", "com.fj", "com.gh", "com.gi", "com.gt", "com.hk", "com.jm", "com.kh", "com.kw",
        "com.lb", "com.ly", "com.mm", "com.mt", "com.mx", "com.my", "com.na", "com.ng", "com.ni",
        "com.np", "com.om", "com.pa", "com.pe", "com.pg", "com.ph", "com.pk", "com.pr", "com.py",
        "com.qa", "com.sa", "com.sb", "com.sg", "com.sl", "com.sv", "com.tj", "com.tr", "com.tw",
        "com.ua", "com.uy", "com.vc", "com.vn", "cv", "cz", "de", "dj", "dk", "dm", "dz", "ee",
        "es", "fi", "fm", "fr", "ga", "ge", "gg", "gl", "gm", "gr", "gy", "hn", "hr", "ht", "hu",
        "ie", "im", "iq", "is", "it", "je", "jo", "kg", "ki", "kz", "la", "li", "lk", "lt", "lu",
        "lv", "md", "me", "mg", "mk", "ml", "mn", "mu", "mv", "mw", "ne", "nl", "no", "nr", "nu",
        "pl", "pn", "ps", "pt", "ro", "rs", "ru", "rw", "sc", "se", "sh", "si", "sk", "sm", "sn",
        "so", "sr", "st", "td", "tg", "tl", "tm", "tn", "to", "tt", "vu", "ws"
    )

    private fun isOfficialGoogleCcTldAccountsHost(host: String): Boolean {
        if (!host.startsWith("accounts.google.")) return false
        return host.substring("accounts.google.".length) in GOOGLE_CCTLD_SUFFIXES
    }

    /** Acortador de selfie: exactamente un segmento corto (`/8p6kt`), nunca subrutas arbitrarias. */
    private val SELFIE_SHORTLINK_PATH_REGEX = Regex("^/[A-Za-z0-9_-]{3,64}$")

    /** Solo `/video-verification` (o `/u/0/video-verification`) y sus subrutas. */
    private val VIDEO_VERIFICATION_PATH_REGEX = Regex("^(/u/[0-9]+)?/video-verification(/.*)?$")

    /** Solo `/webapproval` (o `/u/0/webapproval`) — destino oficial de `g.co/verifyaccount`. */
    private val WEB_APPROVAL_PATH_REGEX = Regex("^(/u/[0-9]+)?/webapproval(/.*)?$")

    /** Intersticiales obligatorios post-2SV en `myaccount.google.com/interstitials/...` (nunca entrada ni cámara). */
    private val MYACCOUNT_INTERSTITIAL_PATH_REGEX = Regex("^(/u/[0-9]+)?/interstitials(/.*)?$")

    /** Verificación de edad oficial en `myaccount.google.com/age-verification...` (destino de `g.co/verifyage`, nunca cámara). */
    private val AGE_VERIFICATION_PATH_REGEX = Regex("^(/u/[0-9]+)?/age-verification(/.*)?$")

    /** Código de seguridad offline 2SV en `myaccount.google.com/signinoptions/two-step-verification/security-code...` (destino de `g.co/sc`, nunca `/signinoptions` general). */
    private val SECURITY_CODE_PATH_REGEX = Regex("^(/u/[0-9]+)?/signinoptions/two-step-verification/security-code(/.*)?$")

    /** Pantallas intermedias post-2SV en `gds.google.com/web/...` (`/web/chip`, `/web/passkey`, `/web/recoveryoptions`, etc.). */
    private val GDS_WEB_PATH_REGEX = Regex("^/web(/.*)?$")

    /** Rutas exactas de verificación en `g.co` (nunca otros acortadores arbitrarios de `g.co`). */
    private val G_CO_VERIFY_PATHS = setOf(
        "/verifyaccount",
        "/verifyaccount/",
        "/verify",
        "/verify/",
        "/signin-selfie",
        "/signin-selfie/",
        "/sc",
        "/sc/",
        "/recover",
        "/recover/",
        "/verifyage",
        "/verifyage/"
    )

    /** Acortador con código de verificación emitido por Google (`g.co/verify/<código>` → `accounts.google.com/shorturl?ns=1&sc=<código>`). */
    private val G_CO_VERIFY_TOKEN_PATH_REGEX = Regex("^/verify/[A-Za-z0-9_-]{3,64}/?$", RegexOption.IGNORE_CASE)

    /** Acortador de verificación en `accounts.google.com/shorturl?ns=1&sc=...` y su pantalla de enlace vencido. */
    private const val SHORTURL_PATH = "/shorturl"
    private const val SHORTURL_ERROR_PATH = "/shorturl/error"
    private val SHORTURL_CODE_REGEX = Regex("^[A-Za-z0-9_-]{3,128}$")
    private val SHORTURL_NS_REGEX = Regex("^[A-Za-z0-9_-]{1,16}$")

    /** Rutas exactas de verificación por código de dispositivo en `google.com` / `www.google.com`. */
    private val GOOGLE_DEVICE_PATHS = setOf(
        "/device",
        "/device/"
    )

    /** Subrecursos Boq/Wiz internos de `myaccount.google.com` necesarios para renderizar pantallas confinadas. */
    private val MYACCOUNT_RESOURCE_BOQ_REGEX = Regex("^(/u/[0-9]+)?/_/.*$")

    private fun isVideoVerificationPath(pathLower: String): Boolean =
        VIDEO_VERIFICATION_PATH_REGEX.matches(pathLower)

    private fun isWebApprovalPath(pathLower: String): Boolean =
        WEB_APPROVAL_PATH_REGEX.matches(pathLower)

    private fun isMyAccountInterstitialPath(pathLower: String): Boolean =
        MYACCOUNT_INTERSTITIAL_PATH_REGEX.matches(pathLower)

    private fun isAgeVerificationPath(pathLower: String): Boolean =
        AGE_VERIFICATION_PATH_REGEX.matches(pathLower)

    private fun isSecurityCodePath(pathLower: String): Boolean =
        SECURITY_CODE_PATH_REGEX.matches(pathLower)

    private fun isAllowedGCoPath(canonicalPath: String, pathLower: String): Boolean =
        pathLower in G_CO_VERIFY_PATHS || G_CO_VERIFY_TOKEN_PATH_REGEX.matches(canonicalPath)

    private fun isValidAccountsShortUrl(parsed: ParsedUri): Boolean {
        if (parsed.canonicalPath.lowercase(Locale.ROOT) != SHORTURL_PATH) return false
        val query = parsed.rawQuery ?: return false
        var hasValidCode = false
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = (if (eq >= 0) pair.substring(0, eq) else pair).lowercase(Locale.ROOT)
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            when (key) {
                "sc" -> {
                    if (!SHORTURL_CODE_REGEX.matches(value)) return false
                    hasValidCode = true
                }
                "ns" -> {
                    if (!SHORTURL_NS_REGEX.matches(value)) return false
                }
            }
        }
        return hasValidCode
    }

    /**
     * Prefijos de ruta de ENTRADA en [ALLOWED_NAV_HOST] que se aceptan al iniciar una
     * sesión desde el escáner QR, ingreso manual o Intent externo.
     * Los pasos intermedios de login (`ServiceLogin`, `CheckCookie`, `SetOSID`, `SetSID`,
     * `gds.google.com/web`, intersticiales post-2SV) NO están aquí: solo se permiten como
     * saltos dentro del WebView en [isNavigationAllowed].
     */
    private val ENTRY_PATH_PREFIXES = listOf(
        // Desafío IAP / QR de verificación de dispositivo y número de teléfono
        "/devicephoneverification",
        // Desafíos modernos v3 de inicio de sesión (prompt, sms, totp, passkey, select)
        "/v3/signin/challenge",
        // Desafíos clásicos v2 de inicio de sesión
        "/signin/challenge",
        "/signin/v2/challenge",
        // Desafíos de recuperación de cuenta legítimos
        "/signin/recovery",
        "/signin/recovery/challenge",
        "/v3/signin/recovery/challenge",
        // Flujos de configuración embebidos de Google Play Services
        "/embedded/setup",
        // Verificación de seguridad intermedia
        "/speedbump/gapverify",
        // Verificación por código de otro equipo (`google.com/device`)
        "/device",
        "/o/oauth2/device"
    )

    /**
     * Prefijos de ruta canónicos permitidos en [ALLOWED_NAV_HOST] durante la navegación.
     * Se evalúan sobre la ruta normalizada y exigen límite de segmento ('/' o '?').
     */
    private val ALLOWED_PATH_PREFIXES = ENTRY_PATH_PREFIXES + listOf(
        // Flujo mínimo de inicio de sesión exigido antes de video-verification / webapproval
        "/servicelogin",
        "/accounts/servicelogin",
        "/serviceloginauth",
        "/accounts/serviceloginauth",
        "/interactivelogin",
        "/accountchooser",
        "/addsession",
        "/accounts/addsession",
        "/v3/signin/identifier",
        "/v3/signin/continue",
        "/v3/signin/confirmidentifier",
        "/v3/signin/accountchooser",
        "/v3/signin/signinchooser",
        "/v3/signin/recoveryidentifier",
        "/v3/signin/reauth",
        "/v3/signin/sl/pwd",
        "/v3/signin/recovery",
        // Intersticiales y pantallas de resultado post-2SV (evita trabarse al tocar Siguiente)
        "/v3/signin/speedbump",
        "/v3/signin/interstitial",
        "/v3/signin/rejected",
        "/v3/signin/disabled",
        "/v3/signin/deletedaccount",
        "/v3/signin/unknownerror",
        "/v3/signin/error",
        "/signin/v2/identifier",
        "/signin/v2/sl/pwd",
        "/signin/v2/continue",
        "/signin/v2/speedbump",
        "/signin/v2/rejected",
        "/signin/v2/disabled",
        "/signin/v2/recoveryidentifier",
        "/signin/v2/signinchooser",
        "/signin/v2/reauth",
        "/signin/v2/recovery",
        "/signin/v2/usernamerecovery",
        "/signin/usernamerecovery",
        "/signin/continue",
        "/signin/newfeatures",
        "/speedbump",
        // Consentimiento de código de dispositivo (`accounts.google.com/o/oauth2/device/usercode`)
        "/signin/oauth/id",
        "/signin/oauth/consent",
        "/signin/oauth/approval",
        "/signin/oauth/v2/consentsummary",
        "/signin/oauth/error",
        "/setosid",
        SET_OSID_PATH,
        "/setsid",
        SET_SID_PATH,
        // Handlers de sesión y validación de cookies de Google Auth
        "/checkcookie",
        "/accounts/checkcookie"
    )

    /** Rutas exactas permitidas en [ALLOWED_NAV_HOST] (sin abrir todo el subárbol `/v3/signin/...`). */
    private val ALLOWED_EXACT_PATHS = setOf(
        "/v3/signin"
    )

    /** La raíz de la verificación por QR: es el único lugar desde donde se acepta un `sms:`. */
    private const val DEVICE_PHONE_VERIFICATION_ROOT = "/devicephoneverification"

    /**
     * Rutas expresamente PROHIBIDAS dentro de [ALLOWED_NAV_HOST], aunque
     * coincidieran con algo general.
     */
    private val FORBIDDEN_PATH_PREFIXES = listOf(
        "/signup",          // Creación de nuevas cuentas
        "/createaccount",   // Creación de nuevas cuentas alternativa
        "/v3/signin/signup",
        "/signin/v2/signup",
        "/lifecycle",       // Flujos de registro/alta alternativos
        "/manageaccount",   // Gestión de cuenta / datos personales
        "/myaccount",       // Redirección a myaccount
        "/tos",             // Términos externos (redirige a policies.google.com)
        "/logout",          // Cierre externo no controlado
        "/b"                // Selector multi-cuenta que conduce a gestión general (/b/0/...)
    )

    /**
     * Hosts de subrecursos indispensables para renderizar la UI de Google
     * (scripts de cierre/Wiz, hojas de estilo, fuentes, APIs de autenticación).
     */
    private val ALLOWED_RESOURCE_HOSTS = setOf(
        "accounts.google.com",
        "www.gstatic.com",
        "ssl.gstatic.com",
        "fonts.gstatic.com",
        "apis.google.com"
    )

    /**
     * Sufijos de dominio para subrecursos (nunca para navegación).
     */
    private val ALLOWED_RESOURCE_SUFFIXES = listOf(
        ".gstatic.com",
        ".googleapis.com",
        ".googleusercontent.com"
    )

    /**
     * Dominios de contenido explícitamente bloqueados como subrecursos
     * (cierran imágenes de YouTube, videos, publicidad e historial).
     */
    private val FORBIDDEN_RESOURCE_DOMAINS = listOf(
        "youtube.com",
        "youtu.be",
        "ytimg.com",
        "googlevideo.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "google-analytics.com",
        "myactivity.google.com",
        "ogs.google.com",
        "support.google.com",
        "policies.google.com",
        "photos.google.com",
        "mail.google.com",
        "drive.google.com",
        "maps.google.com",
        "news.google.com",
        "search.google.com",
        "timeline.google.com",
        "takeout.google.com",
        "webcache.googleusercontent.com",
        "translate.googleusercontent.com",
        "storage.googleapis.com",
        "firebasestorage.googleapis.com"
    )

    /**
     * Subrecursos (XHR, scripts, estilos, imágenes) que la página puede pedirle a
     * `accounts.google.com`. NO son navegación: la barra principal sigue atada a
     * [ALLOWED_PATH_PREFIXES].
     *
     * 22/10: la lista del 20/10 solo dejaba `/_/mss/`, `/_/js/` y los prefijos de
     * página. Pero las apps de Google (Wiz/boq) hablan con su servidor por
     * `<raíz de la app>/_/<App>/data/batchexecute`: el desafío v3 llama a
     * `/v3/signin/_/AccountsSignInUi/data/batchexecute`, que NO empieza con
     * `/v3/signin/challenge`, y recibía un 403 — la pantalla se dibujaba y no podía
     * responder. Ahora se permite la raíz de cada app confinada y el árbol `/_/`
     * (estáticos y RPC de Google). `/checkcookie` y `/servicelogin` quedan fuera de
     * esta lista: son redirectores (`continue=`) y como subrecurso no hacen falta.
     */
    private val ALLOWED_ACCOUNTS_RESOURCE_ROOTS = listOf(
        "/_/",
        "/devicephoneverification/",
        "/v3/signin/",
        "/signin/v2/",
        "/signin/challenge/",
        "/signin/recovery/",
        "/signin/oauth/",
        "/embedded/setup/",
        "/speedbump/",
        "/o/oauth2/device/"
    )

    /** Rutas exactas de servicio (en minúscula) que la UI de sesión pide como subrecurso. */
    private val ALLOWED_ACCOUNTS_RESOURCE_EXACT = setOf(
        "/devicephoneverification",
        "/device",
        "/o/oauth2/device",
        "/generate_204",
        "/favicon.ico",
        "/listaccounts",
        "/rotatecookies",
        "/accounts/checkconnection",
        "/accounts/getsessionstate",
        "/accounts/listaccounts",
        "/cspreport"
    )

    /** Nombres de cookies de sesión autenticada de Google (solo se detecta presencia, nunca se registra valor). */
    private val GOOGLE_AUTH_COOKIE_NAMES = setOf(
        "SID",
        "HSID",
        "SSID",
        "OSID",
        "__Secure-1PSID",
        "__Secure-3PSID",
        "__Secure-OSID"
    )

    data class ParsedUri(
        val scheme: String,
        val host: String?,
        val port: Int,
        val canonicalPath: String,
        val rawQuery: String?
    )

    /**
     * Parsea y valida de forma estricta según RFC 3986 sin fallbacks ambiguos.
     * Rechaza terminantemente:
     * - Caracteres de control o espacios en blanco
     * - Presencia de '@' (userinfo / credenciales en autoridad)
     * - Barras invertidas '\'
     * - Caracteres de escape de traversal '%2e' / '%2E' o separadores '%2f' / '%2F'
     */
    fun parseStrictUri(url: String?): ParsedUri? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()

        // 1. Rechazar caracteres de control o espacios no codificados
        for (ch in trimmed) {
            if (ch <= ' ' || ch == '\\') return null
        }

        // 2. about:blank estricto
        if (trimmed == "about:blank") {
            return ParsedUri("about", null, -1, "blank", null)
        }

        // 3. Prohibir userinfo en la autoridad (ej. https://user:pass@evil.com)
        // El caracter '@' antes de la barra del path indica userinfo malicioso.
        val doubleSlashIdx = trimmed.indexOf("://")
        if (doubleSlashIdx > 0) {
            val authorityStart = doubleSlashIdx + 3
            val slashIdx = trimmed.indexOf('/', authorityStart)
            val questionIdx = trimmed.indexOf('?', authorityStart)
            val authorityEnd = listOf(slashIdx, questionIdx)
                .filter { it >= 0 }
                .minOrNull() ?: trimmed.length
            val authority = trimmed.substring(authorityStart, authorityEnd)
            if (authority.contains("@")) {
                return null // Rechazo estricto de P1-01
            }
        }

        // 4. Parseo estricto con java.net.URI
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https") return null // Único esquema permitido además de about:blank

        if (uri.userInfo != null) return null // Doble verificación de userinfo

        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val port = uri.port // -1 si no fue especificado

        // 5. Normalizar la ruta y validar traversal
        val rawPath = uri.rawPath ?: "/"
        val lowerRawPath = rawPath.lowercase(Locale.ROOT)

        // Rechazar codificaciones sospechosas de traversal o backslashes
        if (lowerRawPath.contains("%2e") || lowerRawPath.contains("%2f") || lowerRawPath.contains("%5c")) {
            return null
        }

        // Rechazar segmentos de traversal (/.. o /.)
        val segments = rawPath.split('/')
        if (segments.any { it == ".." || it == "." }) {
            return null
        }

        // Normalización canónica (resuelve . y ..)
        val normalizedUri = uri.normalize()
        val canonicalPath = normalizedUri.rawPath ?: "/"

        if (!canonicalPath.startsWith("/")) {
            return null
        }

        return ParsedUri(scheme, host, port, canonicalPath, uri.rawQuery)
    }

    /**
     * ¿Puede el WebView NAVEGAR a esta URL?
     *
     * Reglas de máxima hermeticidad:
     * - Esquema https:// o exacto about:blank
     * - Host canónico exacto: `accounts.google.com` (desafíos, código de dispositivo y login mínimo),
     *   `selfie.app.google/<id>` (shortlink QR de video selfie),
     *   `g.co/verifyaccount` o `g.co/verify` (aprobación web en otro equipo),
     *   `myaccount.google.com` SOLO en `/video-verification...`, `/webapproval...`,
     *   `/interstitials...` o `/accounts/SetOSID`,
     *   `gds.google.com/web...` (intersticiales post-2SV de Google Digital Guide),
     *   `www.google.com` SOLO en `/accounts/SetOSID` o `/device` (y `google.com/device`),
     *   o salto exacto `/accounts/SetSID` en `accounts.youtube.com` / `accounts.google.<ccTLD>`
     * - Puerto estándar 443 o no especificado (-1)
     * - Sin userinfo ni ambigüedad de autoridad
     * - Ruta normalizada que coincida con un prefijo autorizado con delimitador de segmento
     * - No coincidir con ninguna ruta prohibida (creación de cuenta, gestión, etc.)
     *
     * `sms:` y `blob:` devuelven `false` a propósito: no son navegaciones del WebView.
     */
    fun isNavigationAllowed(url: String?): Boolean {
        if (url == null) return false
        val parsed = parseStrictUri(url) ?: return false

        if (parsed.scheme == "about") {
            return parsed.canonicalPath == "blank"
        }

        if (parsed.scheme != "https") return false
        if (parsed.port != -1 && parsed.port != 443) return false

        val host = parsed.host ?: return false
        val pathLower = parsed.canonicalPath.lowercase(Locale.ROOT)

        return when {
            host == ALLOWED_NAV_HOST -> {
                // 1. Verificar límites de segmentos en rutas prohibidas
                for (forbidden in FORBIDDEN_PATH_PREFIXES) {
                    if (pathLower == forbidden || pathLower.startsWith("$forbidden/") || pathLower.startsWith("$forbidden?")) {
                        return false
                    }
                }

                // 2. Shortlink QR de verificación (`accounts.google.com/shorturl?ns=1&sc=...`) y su error
                if (isValidAccountsShortUrl(parsed) || pathLower == SHORTURL_ERROR_PATH) return true

                // 3. Rutas exactas permitidas (ej. /v3/signin)
                if (pathLower in ALLOWED_EXACT_PATHS) return true

                // 4. Verificar límites de segmentos en rutas permitidas
                ALLOWED_PATH_PREFIXES.any { allowed ->
                    pathLower == allowed || pathLower.startsWith("$allowed/") || pathLower.startsWith("$allowed?")
                }
            }
            host == SELFIE_SHORTLINK_HOST -> SELFIE_SHORTLINK_PATH_REGEX.matches(parsed.canonicalPath)
            // g.co: exclusivamente los enlaces oficiales de verificación de cuenta (`verify/<código>`, `verifyaccount`, `sc`, `recover`, `signin-selfie`, `verifyage`).
            host == G_CO_HOST -> isAllowedGCoPath(parsed.canonicalPath, pathLower)
            // myaccount.google.com: video-verification, webapproval, age-verification, security-code, intersticiales post-2SV o /accounts/SetOSID.
            host == VIDEO_VERIFICATION_HOST -> isVideoVerificationPath(pathLower) ||
                    isWebApprovalPath(pathLower) ||
                    isAgeVerificationPath(pathLower) ||
                    isSecurityCodePath(pathLower) ||
                    isMyAccountInterstitialPath(pathLower) ||
                    pathLower == SET_OSID_PATH
            // gds.google.com: pantallas intermedias post-2SV (chip, passkey, recoveryoptions).
            host == GDS_HOST -> GDS_WEB_PATH_REGEX.matches(pathLower)
            // www.google.com / google.com: SOLO salto exacto /accounts/SetOSID o /device (jamás búsqueda ni inicio).
            host == WWW_GOOGLE_HOST -> pathLower == SET_OSID_PATH || pathLower in GOOGLE_DEVICE_PATHS
            host == APEX_GOOGLE_HOST -> pathLower in GOOGLE_DEVICE_PATHS
            // Saltos binarios de cookie SSO internacional (solo ruta exacta /accounts/SetSID; nunca páginas ni videos).
            host == YOUTUBE_ACCOUNTS_HOST || isOfficialGoogleCcTldAccountsHost(host) -> pathLower == SET_SID_PATH
            else -> false
        }
    }

    /**
     * ¿Es esta URL un punto de ENTRADA legítimo para iniciar el microvisor
     * (escáner QR, ingreso manual o Intent externo)?
     *
     * Más estricto que [isNavigationAllowed]: rechaza `about:blank` y todos los pasos
     * intermedios de inicio de sesión, intersticiales post-2SV o cookie SSO
     * (`ServiceLogin`, `/v3/signin`, `CheckCookie`, `SetOSID`, `SetSID`, `gds.google.com`,
     * `myaccount.google.com/interstitials`), que solo pueden recorrerse como saltos
     * internos del WebView tras abrir una verificación genuina.
     */
    fun isEntryUrlAllowed(url: String?): Boolean {
        if (url == null) return false
        if (!isNavigationAllowed(url)) return false
        val parsed = parseStrictUri(url) ?: return false
        if (parsed.scheme != "https") return false
        val host = parsed.host ?: return false
        val pathLower = parsed.canonicalPath.lowercase(Locale.ROOT)

        return when (host) {
            ALLOWED_NAV_HOST -> isValidAccountsShortUrl(parsed) || ENTRY_PATH_PREFIXES.any { allowed ->
                pathLower == allowed || pathLower.startsWith("$allowed/") || pathLower.startsWith("$allowed?")
            }
            SELFIE_SHORTLINK_HOST -> SELFIE_SHORTLINK_PATH_REGEX.matches(parsed.canonicalPath)
            VIDEO_VERIFICATION_HOST -> isVideoVerificationPath(pathLower) ||
                    isWebApprovalPath(pathLower) ||
                    isAgeVerificationPath(pathLower) ||
                    isSecurityCodePath(pathLower)
            G_CO_HOST -> isAllowedGCoPath(parsed.canonicalPath, pathLower)
            WWW_GOOGLE_HOST, APEX_GOOGLE_HOST -> pathLower in GOOGLE_DEVICE_PATHS
            else -> false
        }
    }

    /**
     * ¿Puede un submarco (`iframe`) navegar a esta URL?
     * Permite las mismas navegaciones confinadas de [isNavigationAllowed] más únicamente
     * los marcos internos de reCAPTCHA (`https://www.google.com/recaptcha/...`), manteniendo
     * bloqueados sus enlaces externos (Privacidad/Condiciones → `policies.google.com`).
     */
    fun isSubframeNavigationAllowed(url: String?): Boolean {
        if (isNavigationAllowed(url)) return true
        val parsed = parseStrictUri(url) ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.port != -1 && parsed.port != 443) return false
        if (parsed.host != WWW_GOOGLE_HOST) return false
        return parsed.canonicalPath.lowercase(Locale.ROOT).startsWith("/recaptcha/")
    }

    // Solo imágenes raster base64 explícitas (rechaza data:image/svg+xml, data:text/html, etc.)
    private val ALLOWED_RASTER_DATA_IMAGE_REGEX = Regex(
        "^data:image/(png|jpeg|webp|gif);base64,[A-Za-z0-9+/]+={0,2}$",
        RegexOption.IGNORE_CASE
    )

    /**
     * ¿Puede la página descargar este subrecurso (JS, CSS, fuentes, imágenes de UI, workers)?
     *
     * Restricciones:
     * - Solo HTTPS en puerto 443 (o imágenes raster data:image/(png|jpeg|webp|gif);base64,...,
     *   o blob: estrictamente originados en accounts.google.com / myaccount.google.com / gds.google.com)
     * - No se permite WSS (WebSockets innecesarios para esta pantalla)
     * - Hosts exactos o sufijos estrictamente autorizados
     * - Bloqueo absoluto de dominios de video, tracking y publicidad
     */
    fun isResourceAllowed(url: String?): Boolean {
        if (url == null) return false
        val trimmed = url.trim()

        if (trimmed == "about:blank") return true

        // Permitir únicamente imágenes raster base64 embebidas (nunca SVG ni HTML)
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            return ALLOWED_RASTER_DATA_IMAGE_REGEX.matches(trimmed)
        }

        // Workers blob: usados por la UI de Google (CSP worker-src 'self' blob:)
        if (trimmed.startsWith("blob:", ignoreCase = true)) {
            for (ch in trimmed) {
                if (ch <= ' ' || ch == '\\') return false
            }
            val inner = parseStrictUri(trimmed.substring(5)) ?: return false
            if (inner.scheme != "https") return false
            if (inner.port != -1 && inner.port != 443) return false
            if (inner.canonicalPath.length <= 1) return false
            return inner.host == VIDEO_VERIFICATION_HOST ||
                    inner.host == ALLOWED_NAV_HOST ||
                    inner.host == GDS_HOST
        }

        // Parseo estricto
        val parsed = parseStrictUri(trimmed) ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.port != -1 && parsed.port != 443) return false

        val host = parsed.host ?: return false
        val path = parsed.canonicalPath.lowercase(Locale.ROOT)

        // Bloqueo explícito de dominios prohibidos (YouTube, publicidad, analytics)
        if (FORBIDDEN_RESOURCE_DOMAINS.any { host == it || host.endsWith(".$it") }) {
            return false
        }

        // accounts.google.com: solo las raíces de las apps confinadas y el árbol `/_/`.
        if (host == ALLOWED_NAV_HOST) {
            for (forbidden in FORBIDDEN_PATH_PREFIXES) {
                if (path == forbidden || path.startsWith("$forbidden/") || path.startsWith("$forbidden?")) {
                    return false
                }
            }
            if (path in ALLOWED_ACCOUNTS_RESOURCE_EXACT) return true
            return ALLOWED_ACCOUNTS_RESOURCE_ROOTS.any { path.startsWith(it) }
        }

        // myaccount.google.com: únicamente pantallas confinadas, `/_/` y utilidades mínimas.
        if (host == VIDEO_VERIFICATION_HOST) {
            return path == "/generate_204" ||
                    path == "/favicon.ico" ||
                    isVideoVerificationPath(path) ||
                    isWebApprovalPath(path) ||
                    isAgeVerificationPath(path) ||
                    isSecurityCodePath(path) ||
                    isMyAccountInterstitialPath(path) ||
                    MYACCOUNT_RESOURCE_BOQ_REGEX.matches(path)
        }

        // gds.google.com: subrecursos Boq/Wiz de las pantallas intermedias post-2SV (`/web/...`, `/_/`).
        if (host == GDS_HOST) {
            return path.startsWith("/_/") ||
                    GDS_WEB_PATH_REGEX.matches(path) ||
                    path == "/generate_204" ||
                    path == "/favicon.ico"
        }

        // selfie.app.google: solo estáticos `/_/` y utilidades mínimas (nunca el shortlink 302 como subrecurso).
        if (host == SELFIE_SHORTLINK_HOST) {
            return path.startsWith("/_/") ||
                    path == "/generate_204" ||
                    path == "/favicon.ico"
        }

        // g.co: solo estáticos `/_/` y utilidades mínimas (nunca los redirectores 302 como subrecurso).
        if (host == G_CO_HOST) {
            return path.startsWith("/_/") ||
                    path == "/generate_204" ||
                    path == "/favicon.ico"
        }

        // www.google.com: únicamente BotGuard / reCAPTCHA necesario durante el login (nunca /device ni búsqueda).
        if (host == WWW_GOOGLE_HOST) {
            return path.startsWith("/recaptcha/") ||
                    path.startsWith("/js/bg/")
        }

        // google.com: bloqueado completamente como subrecurso.
        if (host == APEX_GOOGLE_HOST) {
            return false
        }

        // play.google.com: únicamente telemetría `/log` que dispara la UI de Google (nunca `/store`).
        if (host == "play.google.com") {
            return path == "/log" || path.startsWith("/log/")
        }

        // Host exacto permitido
        if (host in ALLOWED_RESOURCE_HOSTS) return true

        // Sufijos permitidos
        return ALLOWED_RESOURCE_SUFFIXES.any { host.endsWith(it) }
    }

    /** ¿Es una URL autorizada de verificación por video selfie en `myaccount.google.com`? */
    fun isVideoVerificationUrl(url: String?): Boolean {
        if (!isNavigationAllowed(url)) return false
        val parsed = parseStrictUri(url) ?: return false
        if (parsed.host != VIDEO_VERIFICATION_HOST) return false
        return isVideoVerificationPath(parsed.canonicalPath.lowercase(Locale.ROOT))
    }

    /**
     * ¿Puede la página actual pedir acceso a la cámara (`RESOURCE_VIDEO_CAPTURE`) en el WebView?
     *
     * Exige simultáneamente:
     * - Origen exacto `https://myaccount.google.com` (puerto -1 o 443)
     * - Página actual en `/video-verification...` dentro de `myaccount.google.com`
     */
    fun isVideoCaptureAllowed(originUrl: String?, pageUrl: String?): Boolean {
        if (originUrl.isNullOrBlank()) return false
        val trimmedOrigin = originUrl.trim()
        val normalizedOrigin = if (trimmedOrigin.endsWith("/")) trimmedOrigin else "$trimmedOrigin/"
        val parsedOrigin = parseStrictUri(normalizedOrigin) ?: return false
        if (parsedOrigin.scheme != "https") return false
        if (parsedOrigin.port != -1 && parsedOrigin.port != 443) return false
        if (parsedOrigin.host != VIDEO_VERIFICATION_HOST) return false
        if (parsedOrigin.canonicalPath != "/" || parsedOrigin.rawQuery != null) return false
        return isVideoVerificationUrl(pageUrl)
    }

    /**
     * Normaliza un enlace ingresado manualmente en el microvisor.
     * Google suele mostrar enlaces cortos sin esquema (`selfie.app.google/8p6kt`,
     * `g.co/verifyaccount`, `google.com/device` o `myaccount.google.com/video-verification/...`),
     * así que si falta `://` para uno de los hosts permitidos se antepone `https://`.
     * Devuelve `null` si no pasa [isEntryUrlAllowed].
     */
    fun normalizeManualInputUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val candidate = if ("://" !in trimmed) {
            val lower = trimmed.lowercase(Locale.ROOT)
            when {
                lower.startsWith("$SELFIE_SHORTLINK_HOST/") ||
                        lower.startsWith("$VIDEO_VERIFICATION_HOST/") ||
                        lower.startsWith("$ALLOWED_NAV_HOST/") ||
                        lower.startsWith("$G_CO_HOST/") ||
                        lower.startsWith("$WWW_GOOGLE_HOST/") -> "https://$trimmed"
                lower == "$APEX_GOOGLE_HOST/device" ||
                        lower == "$APEX_GOOGLE_HOST/device/" ||
                        lower.startsWith("$APEX_GOOGLE_HOST/device?") ->
                    "https://$WWW_GOOGLE_HOST" + trimmed.substring(APEX_GOOGLE_HOST.length)
                else -> trimmed
            }
        } else {
            trimmed
        }
        return candidate.takeIf { isEntryUrlAllowed(it) }
    }

    /**
     * Detecta si un encabezado `Cookie` (ej. de `CookieManager.getCookie(...)`) contiene
     * cookies reales de sesión autenticada de Google (`SID`, `OSID`, `__Secure-1PSID`, etc.),
     * ignorando cookies anónimas como `NID` o `__Host-GAPS`. Nunca registra ni devuelve valores.
     */
    fun hasGoogleAuthSessionCookie(cookieHeader: String?): Boolean {
        if (cookieHeader.isNullOrBlank()) return false
        for (pair in cookieHeader.split(';')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (value.isNotEmpty() && name in GOOGLE_AUTH_COOKIE_NAMES) {
                return true
            }
        }
        return false
    }

    /**
     * ¿La URL indica que la verificación terminó con éxito?
     *
     * ⚠️ SEGURIDAD CRÍTICA (P1-02):
     * Debe pertenecer OBLIGATORIAMENTE a una navegación permitida.
     * Jamás evalúa subcadenas sueltas en URLs externas.
     */
    fun isVerificationSuccess(url: String?): Boolean {
        if (url == null) return false
        // 1. Debe ser una URL de navegación permitida
        if (!isNavigationAllowed(url)) return false

        val parsed = parseStrictUri(url) ?: return false
        val pathLower = parsed.canonicalPath.lowercase(Locale.ROOT)
        val queryLower = parsed.rawQuery?.lowercase(Locale.ROOT) ?: ""

        return pathLower.endsWith("/success") ||
                pathLower.contains("/success/") ||
                pathLower.contains("/challenge/iap/success") ||
                queryLower.contains("flowcomplete=true") ||
                queryLower.contains("status=success")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SMS de verificación (22/10/2026)
    // ─────────────────────────────────────────────────────────────────────────

    /** Un SMS ya armado por Google, listo para dejarlo como borrador en Mensajes. */
    data class SmsHandoff(val recipient: String, val body: String)

    /** Un código de verificación entra holgado; un texto largo no es un código. */
    private const val SMS_MAX_BODY_CHARS = 320

    /** E.164 admite hasta 15 dígitos; los números cortos de servicio tienen 3 o más. */
    private const val SMS_MIN_DIGITS = 3
    private const val SMS_MAX_DIGITS = 15

    /**
     * ¿Se puede aceptar un `sms:` estando el WebView en esta página?
     *
     * Solo desde la verificación por QR (`/devicephoneverification` y lo que cuelga de
     * ahí), y solo si la página misma es una navegación permitida. Cualquier otra
     * pantalla —un desafío de inicio de sesión, `about:blank`, lo que sea— no puede
     * abrir Mensajes.
     */
    fun isSmsHandoffContext(pageUrl: String?): Boolean {
        if (!isNavigationAllowed(pageUrl)) return false
        val parsed = parseStrictUri(pageUrl) ?: return false
        if (parsed.host != ALLOWED_NAV_HOST) return false
        val path = parsed.canonicalPath.lowercase(Locale.ROOT)
        return path == DEVICE_PHONE_VERIFICATION_ROOT ||
                path.startsWith("$DEVICE_PHONE_VERIFICATION_ROOT/")
    }

    /**
     * Valida un `sms:`/`smsto:` (RFC 5724) y devuelve destinatario y texto, o `null`.
     *
     * Formatos aceptados: `sms:+15551234567?body=ABC`, `smsto:+1555…?body=…`,
     * `sms:+1555…;?&body=…` y `sms:+1555…&body=…` (los de iOS), `sms://+1555…?body=…`
     * y `intent://+1555…#Intent;scheme=smsto;S.sms_body=…;end` (de ese intent se usan
     * solo número y texto). Cómo arma Google el suyo no se pudo observar desde acá: por
     * eso se aceptan todas las formas conocidas, con las mismas reglas.
     *
     * Reglas, todas a propósito:
     * - **Un solo destinatario** de 3 a 15 dígitos (con `+` adelante opcional; los
     *   separadores visuales `-`, `.`, `(`, `)` se sacan). Una lista con comas se rechaza.
     * - El texto se decodifica por porcentaje **sin** convertir `+` en espacio
     *   (`URLDecoder` sí lo hace, y un código con `+` llegaría cambiado a Google, que
     *   entonces no verifica nada).
     * - Texto de hasta [SMS_MAX_BODY_CHARS] caracteres y sin caracteres de control.
     * - Cualquier escape mal formado o UTF-8 inválido: `null`.
     */
    fun parseSmsHandoff(url: String?): SmsHandoff? {
        if (url.isNullOrBlank()) return null
        val s = url.trim()
        if (s.length > 2048) return null
        for (ch in s) {
            if (ch < ' ' || ch == '\u007f') return null
        }

        val colon = s.indexOf(':')
        if (colon <= 0) return null
        val scheme = s.substring(0, colon).lowercase(Locale.ROOT)
        if (scheme == "intent") return parseIntentSmsHandoff(s.substring(colon + 1))
        if (scheme != "sms" && scheme != "smsto") return null

        var rest = s.substring(colon + 1)
        if (rest.startsWith("//")) rest = rest.substring(2)
        return parseSmsParts(rest, extraBody = null)
    }

    /**
     * `intent:` que en realidad es un SMS (`…#Intent;scheme=smsto;S.sms_body=…;end`):
     * algunas páginas abren Mensajes así en Android. Del intent se usan SOLO el número y
     * el texto; paquete, componente, acción y cualquier otro extra se descartan, y lo que
     * se abre después es el mismo borrador en la app de SMS predeterminada.
     */
    private fun parseIntentSmsHandoff(afterScheme: String): SmsHandoff? {
        val hash = afterScheme.indexOf("#Intent;")
        if (hash < 0 || !afterScheme.endsWith(";end")) return null
        var ssp = afterScheme.substring(0, hash)
        if (ssp.startsWith("//")) ssp = ssp.substring(2)
        val fields = afterScheme.substring(hash + "#Intent;".length, afterScheme.length - ";end".length)
        var innerScheme: String? = null
        var body: String? = null
        for (field in fields.split(';')) {
            when {
                field.startsWith("scheme=") -> innerScheme = field.substring("scheme=".length).lowercase(Locale.ROOT)
                field.startsWith("S.sms_body=") -> body = percentDecode(field.substring("S.sms_body=".length)) ?: return null
            }
        }
        if (innerScheme != "sms" && innerScheme != "smsto") return null
        return parseSmsParts(ssp, extraBody = body)
    }

    /** Destinatario + query de un `sms:` ya sin el esquema. */
    private fun parseSmsParts(rest: String, extraBody: String?): SmsHandoff? {
        // `?body=` es lo estándar; `&body=` sin `?` es la variante de iOS 8+.
        val q = rest.indexOf('?').let { if (it >= 0) it else rest.indexOf('&') }
        val recipientPart = if (q >= 0) rest.substring(0, q) else rest
        val query = if (q >= 0) rest.substring(q + 1) else ""

        // `;via=...` / `;?&body=` (iOS): todo lo que va después de ';' no es el número.
        val semi = recipientPart.indexOf(';')
        val rawRecipient = if (semi >= 0) recipientPart.substring(0, semi) else recipientPart

        val decodedRecipient = percentDecode(rawRecipient) ?: return null
        if (decodedRecipient.contains(',')) return null
        val recipient = normalizeRecipient(decodedRecipient) ?: return null

        var body = extraBody ?: ""
        if (extraBody == null && query.isNotEmpty()) {
            for (param in query.split('&')) {
                if (param.isEmpty()) continue
                val eq = param.indexOf('=')
                val key = (if (eq >= 0) param.substring(0, eq) else param).lowercase(Locale.ROOT)
                if (key == "body" || key == "sms_body") {
                    body = percentDecode(if (eq >= 0) param.substring(eq + 1) else "") ?: return null
                    break
                }
            }
        }

        if (body.length > SMS_MAX_BODY_CHARS) return null
        for (ch in body) {
            if (ch < ' ' || ch == '\u007f') return null
        }

        return SmsHandoff(recipient, body)
    }

    private fun normalizeRecipient(raw: String): String? {
        val compact = StringBuilder()
        for (ch in raw.trim()) {
            when (ch) {
                ' ', '-', '.', '(', ')' -> continue
                else -> compact.append(ch)
            }
        }
        val s = compact.toString()
        val digits = if (s.startsWith("+")) s.substring(1) else s
        if (digits.length < SMS_MIN_DIGITS || digits.length > SMS_MAX_DIGITS) return null
        if (!digits.all { it in '0'..'9' }) return null
        return s
    }

    /** Decodificación `%XX` estricta, en UTF-8, que deja el `+` como `+`. */
    private fun percentDecode(s: String): String? {
        if (s.indexOf('%') < 0) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '%') {
                if (i + 2 >= s.length) return null
                val hi = hexValue(s[i + 1])
                val lo = hexValue(s[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
                out.write(bytes, 0, bytes.size)
                i++
            }
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** Solo ASCII: `Character.digit` acepta también dígitos de otros alfabetos. */
    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Passkey / FIDO2 Hybrid (caBLE v2) por Bluetooth: el estándar CTAP 2.2 codifica el
     * payload CBOR en dígitos decimales bajo `FIDO:/<dígitos>` (sin host, slashes ni query).
     * Se entrega exclusivamente a Google Play Services (`com.google.android.gms`), nunca al WebView.
     */
    private val FIDO_HYBRID_URI_REGEX = Regex("^fido:/([0-9]{20,1024})$", RegexOption.IGNORE_CASE)

    /**
     * Valida y normaliza un QR de Passkey Bluetooth (`FIDO:/<dígitos>`) devolviendo
     * `fido:/<dígitos>` en minúsculas (para coincidir con el `intent-filter` de GMS),
     * o `null` si contiene hosts, letras, parámetros u otra forma no válida.
     */
    fun parseFidoHybridUri(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        for (ch in trimmed) {
            if (ch <= ' ' || ch == '\\') return null
        }
        val match = FIDO_HYBRID_URI_REGEX.matchEntire(trimmed) ?: return null
        return "fido:/${match.groupValues[1]}"
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Utilidades (22/10/2026)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * La FORMA de un pedido de SMS rechazado, sin su contenido: dígitos → `9`, letras →
     * `x`, el resto (`:`, `?`, `=`, `&`, `;`, `%`, `#`…) tal cual. Ejemplo:
     * `sms:+16505550123?body=G-123` → `sms:+99999999999?xxxx=x-999`. Alcanza para ver en
     * `logcat` qué formato usó Google si alguna vez no se reconoce, sin anotar el código.
     */
    fun describeSmsShapeForLog(url: String?): String {
        if (url.isNullOrBlank()) return "(vacía)"
        val s = url.trim()
        val colon = s.indexOf(':')
        if (colon <= 0) return "(inválida)"
        val out = StringBuilder(s.substring(0, colon).lowercase(Locale.ROOT)).append(':')
        for (ch in s.substring(colon + 1).take(160)) {
            out.append(
                when {
                    ch in '0'..'9' -> '9'
                    ch.isLetter() -> 'x'
                    ch < ' ' -> '?'
                    else -> ch
                }
            )
        }
        return out.toString()
    }

    /** Versión de Chrome que se usa si el WebView no publica la suya. */
    private const val FALLBACK_CHROME_MAJOR = 130

    /** Versión mayor de Chrome del WebView del equipo (o [FALLBACK_CHROME_MAJOR]). */
    fun extractChromeMajorVersion(defaultWebViewUa: String?): Int =
        defaultWebViewUa
            ?.let { Regex("Chrome/(\\d{2,4})\\.").find(it)?.groupValues?.getOrNull(1) }
            ?.toIntOrNull()
            ?.takeIf { it in 60..999 }
            ?: FALLBACK_CHROME_MAJOR

    /**
     * User-Agent de Chrome para Android, con el formato "reducido" que manda Chrome
     * desde la versión 110 (`Linux; Android 10; K`), y con la versión REAL del
     * WebView del equipo.
     *
     * Antes estaba fijo en `Chrome/120.0.0.0 … LockSuiteVerification`: cada mes más
     * viejo (Google empieza a avisar "navegador desactualizado"), y con una marca
     * propia que ningún navegador real lleva. Se le saca a la versión del WebView el
     * `; wv` y el `Version/4.0`, que son justamente lo que delata un WebView.
     */
    fun chromeLikeUserAgent(defaultWebViewUa: String?): String {
        val major = extractChromeMajorVersion(defaultWebViewUa)
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    /**
     * `esquema://host/ruta`, sin query ni fragmento, para logcat y para el registro
     * que ve el panel. **Nunca** se anota la query: ahí viajan los tokens de Google
     * (`plt`, `TL`, `dsh`) y el código del SMS.
     */
    fun describeForLog(url: String?): String {
        if (url.isNullOrBlank()) return "(vacía)"
        val s = url.trim()
        val colon = s.indexOf(':')
        if (colon <= 0) return "(inválida)"
        val scheme = s.substring(0, colon).lowercase(Locale.ROOT)
        if (scheme == "sms" || scheme == "smsto" || scheme == "tel" || scheme == "mailto" ||
            scheme == "data" || scheme == "javascript" || scheme == "blob" || scheme == "fido"
        ) {
            return "$scheme:(oculto)"
        }
        val cut = s.indexOfAny(charArrayOf('?', '#')).let { if (it >= 0) s.substring(0, it) else s }
        return cut.take(120)
    }
}
