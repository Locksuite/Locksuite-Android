package com.ejemplo.locksuite.mdm

import java.net.URI
import java.util.Locale

/**
 * Políticas puras (sin dependencias de Android) para las 3 Tiendas Seguras con IA
 * en WebView confinado: Mercado Libre, SHEIN y AliExpress.
 *
 * Cada tienda corre en su propia Activity e ícono independiente dentro del proceso
 * aislado `:shopping`, con:
 * - Lista estricta de navegación HTTPS (sin escapes hacia navegador ni web abierta)
 * - Bloqueo duro de videos, Clips, Mercado Play, Lives y Feeds
 * - Clasificación de subrecursos e imágenes para el interceptor local TFLite
 */
enum class SafeShoppingStore(
    val id: String,
    val displayName: String,
    val componentClassName: String,
    val prefKey: String,
    val brandColorArgb: Long,
    val darkStatusBarIcons: Boolean
) {
    MERCADO_LIBRE(
        id = "ml",
        displayName = "Mercado Libre",
        componentClassName = "com.ejemplo.locksuite.ui.shopping.MercadoLibreShopActivity",
        prefKey = SafeShoppingPolicy.PREF_ML,
        brandColorArgb = 0xFFFFE600L,
        darkStatusBarIcons = true
    ),
    SHEIN(
        id = "shein",
        displayName = "SHEIN",
        componentClassName = "com.ejemplo.locksuite.ui.shopping.SheinShopActivity",
        prefKey = SafeShoppingPolicy.PREF_SHEIN,
        brandColorArgb = 0xFF111111L,
        darkStatusBarIcons = false
    ),
    ALIEXPRESS(
        id = "aliexpress",
        displayName = "AliExpress",
        componentClassName = "com.ejemplo.locksuite.ui.shopping.AliExpressShopActivity",
        prefKey = SafeShoppingPolicy.PREF_ALIEXPRESS,
        brandColorArgb = 0xFFE62E04L,
        darkStatusBarIcons = false
    ),
    AMAZON(
        id = "amazon",
        displayName = "Amazon",
        componentClassName = "com.ejemplo.locksuite.ui.shopping.AmazonShopActivity",
        prefKey = SafeShoppingPolicy.PREF_AMAZON,
        brandColorArgb = 0xFF232F3EL,
        darkStatusBarIcons = false
    ),
    AIRBNB(
        id = "airbnb",
        displayName = "Airbnb",
        componentClassName = "com.ejemplo.locksuite.ui.shopping.AirbnbShopActivity",
        prefKey = SafeShoppingPolicy.PREF_AIRBNB,
        brandColorArgb = 0xFFFF385CL,
        darkStatusBarIcons = false
    ),
    BOOKING(
        id = "booking",
        displayName = "Booking",
        componentClassName = "com.ejemplo.locksuite.ui.shopping.BookingShopActivity",
        prefKey = SafeShoppingPolicy.PREF_BOOKING,
        brandColorArgb = 0xFF003580L,
        darkStatusBarIcons = false
    );

    companion object {
        fun fromId(id: String?): SafeShoppingStore? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

object SafeShoppingPolicy {

    const val PREF_ENABLED = "safe_shopping_enabled"
    const val PREF_ML = "safe_shopping_ml"
    const val PREF_SHEIN = "safe_shopping_shein"
    const val PREF_ALIEXPRESS = "safe_shopping_aliexpress"
    const val PREF_AMAZON = "safe_shopping_amazon"
    const val PREF_AIRBNB = "safe_shopping_airbnb"
    const val PREF_BOOKING = "safe_shopping_booking"

    const val FIELD_ENABLED = "safeShoppingEnabled"
    const val FIELD_ML = "safeShoppingMercadoLibre"
    const val FIELD_SHEIN = "safeShoppingShein"
    const val FIELD_ALIEXPRESS = "safeShoppingAliExpress"
    const val FIELD_AMAZON = "safeShoppingAmazon"
    const val FIELD_AIRBNB = "safeShoppingAirbnb"
    const val FIELD_BOOKING = "safeShoppingBooking"

    const val CMD_ENABLE = "ENABLE_SAFE_SHOPPING"
    const val CMD_DISABLE = "DISABLE_SAFE_SHOPPING"
    const val CMD_ENABLE_ML = "ENABLE_SAFE_SHOPPING_ML"
    const val CMD_DISABLE_ML = "DISABLE_SAFE_SHOPPING_ML"
    const val CMD_ENABLE_SHEIN = "ENABLE_SAFE_SHOPPING_SHEIN"
    const val CMD_DISABLE_SHEIN = "DISABLE_SAFE_SHOPPING_SHEIN"
    const val CMD_ENABLE_ALIEXPRESS = "ENABLE_SAFE_SHOPPING_ALIEXPRESS"
    const val CMD_DISABLE_ALIEXPRESS = "DISABLE_SAFE_SHOPPING_ALIEXPRESS"
    const val CMD_ENABLE_AMAZON = "ENABLE_SAFE_SHOPPING_AMAZON"
    const val CMD_DISABLE_AMAZON = "DISABLE_SAFE_SHOPPING_AMAZON"
    const val CMD_ENABLE_AIRBNB = "ENABLE_SAFE_SHOPPING_AIRBNB"
    const val CMD_DISABLE_AIRBNB = "DISABLE_SAFE_SHOPPING_AIRBNB"
    const val CMD_ENABLE_BOOKING = "ENABLE_SAFE_SHOPPING_BOOKING"
    const val CMD_DISABLE_BOOKING = "DISABLE_SAFE_SHOPPING_BOOKING"

    const val DEFAULT_ENABLED = false
    const val MAX_SVG_BYTES = 64 * 1024

    fun isStoreEffectivelyAllowed(
        masterEnabled: Boolean,
        storeEnabled: Boolean,
        purged: Boolean,
        suspended: Boolean
    ): Boolean = !purged && !suspended && masterEnabled && storeEnabled

    fun homeUrlForCountry(store: SafeShoppingStore, countryIso: String?): String {
        val cc = countryIso?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return when (store) {
            SafeShoppingStore.MERCADO_LIBRE -> when (cc) {
                "AR" -> "https://www.mercadolibre.com.ar/"
                "MX" -> "https://www.mercadolibre.com.mx/"
                "UY" -> "https://www.mercadolibre.com.uy/"
                "CL" -> "https://www.mercadolibre.cl/"
                "CO" -> "https://www.mercadolibre.com.co/"
                "PE" -> "https://www.mercadolibre.com.pe/"
                "BR" -> "https://www.mercadolivre.com.br/"
                "EC" -> "https://www.mercadolibre.com.ec/"
                "VE" -> "https://www.mercadolibre.com.ve/"
                "PY" -> "https://www.mercadolibre.com.py/"
                "BO" -> "https://www.mercadolibre.com.bo/"
                "PA" -> "https://www.mercadolibre.com.pa/"
                "CR" -> "https://www.mercadolibre.co.cr/"
                "DO" -> "https://www.mercadolibre.com.do/"
                "GT" -> "https://www.mercadolibre.com.gt/"
                "HN" -> "https://www.mercadolibre.com.hn/"
                "NI" -> "https://www.mercadolibre.com.ni/"
                "SV" -> "https://www.mercadolibre.com.sv/"
                else -> "https://www.mercadolibre.com.ar/"
            }
            SafeShoppingStore.SHEIN -> "https://m.shein.com/"
            SafeShoppingStore.ALIEXPRESS -> when (cc) {
                "ES", "AR", "MX", "CL", "CO", "PE", "UY", "EC", "VE",
                "PY", "BO", "PA", "CR", "DO", "GT", "HN", "NI", "SV" -> "https://es.aliexpress.com/"
                "BR", "PT" -> "https://pt.aliexpress.com/"
                else -> "https://m.aliexpress.com/"
            }
            SafeShoppingStore.AMAZON -> when (cc) {
                "MX" -> "https://www.amazon.com.mx/"
                "BR" -> "https://www.amazon.com.br/"
                "ES" -> "https://www.amazon.es/"
                "GB" -> "https://www.amazon.co.uk/"
                "CA" -> "https://www.amazon.ca/"
                "DE" -> "https://www.amazon.de/"
                "FR" -> "https://www.amazon.fr/"
                "IT" -> "https://www.amazon.it/"
                else -> "https://www.amazon.com/"
            }
            SafeShoppingStore.AIRBNB -> when (cc) {
                "AR" -> "https://www.airbnb.com.ar/"
                "MX" -> "https://www.airbnb.mx/"
                "ES" -> "https://www.airbnb.es/"
                "BR" -> "https://www.airbnb.com.br/"
                "CO" -> "https://www.airbnb.com.co/"
                "CL" -> "https://www.airbnb.cl/"
                "IL" -> "https://he.airbnb.com/"
                else -> "https://www.airbnb.com/"
            }
            SafeShoppingStore.BOOKING -> "https://www.booking.com/"
        }
    }

    private val ML_REGIONAL_DOMAINS = setOf(
        "mercadolibre.com",
        "mercadolibre.com.ar",
        "mercadolibre.com.mx",
        "mercadolibre.com.co",
        "mercadolibre.com.uy",
        "mercadolibre.com.pe",
        "mercadolibre.com.ec",
        "mercadolibre.com.ve",
        "mercadolibre.com.py",
        "mercadolibre.com.bo",
        "mercadolibre.com.pa",
        "mercadolibre.com.do",
        "mercadolibre.com.gt",
        "mercadolibre.com.hn",
        "mercadolibre.com.ni",
        "mercadolibre.com.sv",
        "mercadolibre.cl",
        "mercadolibre.co.cr",
        "mercadolivre.com.br",
        "meli.com"
    )

    private val MP_REGIONAL_DOMAINS = setOf(
        "mercadopago.com",
        "mercadopago.com.ar",
        "mercadopago.com.mx",
        "mercadopago.com.co",
        "mercadopago.com.uy",
        "mercadopago.com.pe",
        "mercadopago.com.br",
        "mercadopago.com.ec",
        "mercadopago.com.ve",
        "mercadopago.cl"
    )

    private val SHEIN_NAV_DOMAINS = setOf(
        "shein.com",
        "shein.com.mx",
        "shein.co.uk",
        "shein.tw",
        "shein.com.hk",
        "shein.com.vn",
        "shein.in",
        "shein.se",
        "sheincorp.com"
    )

    private val ALIEXPRESS_NAV_DOMAINS = setOf(
        "aliexpress.com",
        "aliexpress.us",
        "aliexpress.ru",
        "alipay.com"
    )

    private val ALIEXPRESS_NAV_EXACT = setOf(
        "passport.alibaba.com",
        "login.alibaba.com",
        "havanalogin.alibaba.com",
        "pay.alipay.com",
        "intl.alipay.com"
    )

    private val AMAZON_NAV_DOMAINS = setOf(
        "amazon.com",
        "amazon.com.mx",
        "amazon.com.br",
        "amazon.es",
        "amazon.co.uk",
        "amazon.ca",
        "amazon.de",
        "amazon.fr",
        "amazon.it",
        "amazon.co.jp",
        "amazon.in",
        "amazon.com.au",
        "amazon.nl",
        "amazon.se",
        "amazon.pl",
        "amazon.sg",
        "amazon.ae",
        "amazon.sa",
        "amazon.eg",
        "amazon.com.tr"
    )

    private val AIRBNB_NAV_DOMAINS = setOf(
        "airbnb.com",
        "airbnb.com.ar",
        "airbnb.mx",
        "airbnb.es",
        "airbnb.com.br",
        "airbnb.com.co",
        "airbnb.cl",
        "airbnb.com.pe",
        "airbnb.com.ec",
        "airbnb.co.uk",
        "airbnb.ca",
        "airbnb.fr",
        "airbnb.de",
        "airbnb.it",
        "airbnb.co.il",
        "airbnbpayments.com"
    )

    private val BOOKING_NAV_DOMAINS = setOf(
        "booking.com"
    )

    private val SHARED_CAPTCHA_FONT_DOMAINS = setOf(
        "www.recaptcha.net",
        "www.gstatic.com",
        "challenges.cloudflare.com",
        "hcaptcha.com",
        "awswaf.com",
        "fonts.googleapis.com",
        "fonts.gstatic.com"
    )

    private val VIDEO_BLOCKED_DOMAINS = setOf(
        "mms.mlstatic.com",
        "clips.mlstatic.com",
        "video.ltwebstatic.com",
        "video.shein.com",
        "video.aliexpress-media.com",
        "cloud.video.taobao.com",
        "video.alibaba.com",
        "media.muscache.com",
        "primevideo.com",
        "amazonvideo.com",
        "media-imdb.com",
        "twitch.tv",
        "atv-ps.amazon.com",
        "atv-ext.amazon.com",
        "youtube.com",
        "youtu.be",
        "googlevideo.com",
        "vimeo.com",
        "tiktok.com",
        "jwplatform.com"
    )

    private val VIDEO_EXTENSIONS = listOf(
        ".mp4", ".m3u8", ".mpd", ".webm", ".mov", ".mkv", ".avi",
        ".flv", ".m4v", ".m4s", ".ogv", ".3gp"
    )

    private val IMAGE_EXTENSIONS = listOf(
        ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif", ".jfif"
    )

    private val NON_IMAGE_EXTENSIONS = listOf(
        ".js", ".mjs", ".css", ".woff", ".woff2", ".ttf", ".otf", ".eot",
        ".json", ".xml", ".map", ".html", ".htm"
    )

    private val ML_BLOCKED_PATH_PREFIXES = listOf("/clips", "/mercado-play", "/play")
    private val SHEIN_BLOCKED_PATH_PREFIXES = listOf("/live", "/shein-live", "/video", "/videos")
    private val ALIEXPRESS_BLOCKED_PATH_PREFIXES = listOf("/live", "/feed", "/feeds", "/video", "/videos")
    private val AMAZON_BLOCKED_PATH_PREFIXES = listOf(
        "/gp/video", "/primevideo", "/prime-video", "/live", "/amazonlive",
        "/video", "/videos", "/watch", "/music", "/salp/video", "/vdp",
        "/inspire", "/shopthelook", "/finds"
    )
    private val AIRBNB_BLOCKED_PATH_PREFIXES = listOf("/live", "/video", "/videos", "/reels")
    private val BOOKING_BLOCKED_PATH_PREFIXES = listOf("/video", "/videos", "/live")

    private val MAP_TILE_EXACT_HOSTS = setOf(
        "maps.googleapis.com",
        "maps.gstatic.com",
        "mt0.google.com",
        "mt1.google.com",
        "mt2.google.com",
        "mt3.google.com"
    )

    private val SHEIN_IMAGE_CDN_HOSTS = setOf(
        "img.ltwebstatic.com",
        "imgholder.ltwebstatic.com",
        "img.shein.com"
    )

    private val ALIEXPRESS_IMAGE_CDN_HOSTS = setOf(
        "img.alicdn.com",
        "gw.alicdn.com",
        "ae01.alicdn.com",
        "ae02.alicdn.com",
        "ae03.alicdn.com",
        "ae04.alicdn.com",
        "ae05.alicdn.com",
        "sc01.alicdn.com",
        "sc02.alicdn.com",
        "sc03.alicdn.com",
        "sc04.alicdn.com",
        "cbu01.alicdn.com"
    )

    private fun parseHttpsUri(rawUrl: String?): URI? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        return try {
            val uri = URI(encodeAfterHost(trimmed) ?: return null)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "https") return null
            val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
            if (host.isEmpty() || uri.rawUserInfo != null) return null
            uri
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Codifica, SOLO después del dominio, los caracteres que los navegadores dejan pasar tal cual y
     * `java.net.URI` rechaza (`|`, `{`, `` ` ``, un `%` suelto…). El dominio no se toca: ahí se decide.
     *
     * 30/12/2026 (B.173): con uno de esos caracteres en el enlace, un producto de la propia tienda
     * se rechazaba con «Enlace no permitido» y sus fotos no cargaban.
     */
    private fun encodeAfterHost(url: String): String? {
        val authorityStart = "https://".length
        val end = url.indexOfAny(charArrayOf('/', '?', '#', '\\'), authorityStart)
        if (end < 0) return url
        if (url[end] == '\\') return null
        val out = StringBuilder(url.length + 16).append(url, 0, end)
        var inFragment = false
        for (i in end until url.length) {
            val c = url[i]
            val literal = when (c) {
                '%' -> i + 2 < url.length && isHex(url[i + 1]) && isHex(url[i + 2])
                '#' -> !inFragment.also { inFragment = true }
                '`', '|', '{', '}', '^', '[', ']', '"', '<', '>', '\\' -> false
                else -> c > ' '
            }
            if (literal) out.append(c) else out.append('%').append("%02X".format(Locale.ROOT, c.code))
        }
        return out.toString()
    }

    private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun matchesDomainOrSubdomain(host: String, root: String): Boolean =
        host == root || host.endsWith(".$root")

    private fun matchesAnyDomain(host: String, roots: Set<String>): Boolean =
        roots.any { matchesDomainOrSubdomain(host, it) }

    private fun hasBlockedPathPrefix(pathLower: String, prefixes: List<String>): Boolean {
        for (prefix in prefixes) {
            if (pathLower == prefix || pathLower.startsWith("$prefix/")) return true
        }
        return false
    }

    private fun normalizedPathLower(uri: URI): String {
        val raw = uri.path?.lowercase(Locale.ROOT).orEmpty()
        return raw.replace(Regex("/+"), "/")
    }

    private fun isBlockedStoreVideoHost(host: String): Boolean {
        if (host.startsWith("play.mercadolibre.") || host.startsWith("play.mercadolivre.")) return true
        if (host.startsWith("live.amazon.") ||
            host.startsWith("music.amazon.") ||
            host.startsWith("luna.amazon.") ||
            host.startsWith("gaming.amazon.")
        ) {
            return true
        }
        if (host.startsWith("video") && (host.endsWith(".mlstatic.com") ||
                host.endsWith(".ltwebstatic.com") ||
                host.endsWith(".shein.com") ||
                host.endsWith(".aliexpress-media.com") ||
                host.endsWith(".aliexpress.com") ||
                host.endsWith(".aliexpress.us") ||
                host.endsWith(".bstatic.com") ||
                host.endsWith(".muscache.com") ||
                host.endsWith(".media-amazon.com"))
        ) {
            return true
        }
        if (host.contains(".brightcove.")) return true
        return matchesAnyDomain(host, VIDEO_BLOCKED_DOMAINS)
    }

    private fun hasVideoPathMarker(pathLower: String): Boolean =
        VIDEO_EXTENSIONS.any { pathLower.endsWith(it) || pathLower.contains("$it/") } ||
            pathLower.contains("/productvideo")

    fun isVideoUrl(rawUrl: String?): Boolean {
        val uri = parseHttpsUri(rawUrl) ?: return false
        val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
        if (isBlockedStoreVideoHost(host)) return true
        val path = normalizedPathLower(uri)
        return hasVideoPathMarker(path)
    }

    fun isVideoContentType(contentType: String?): Boolean {
        if (contentType.isNullOrBlank()) return false
        val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime.startsWith("video/") ||
            mime == "application/vnd.apple.mpegurl" ||
            mime == "application/x-mpegurl" ||
            mime == "application/dash+xml"
    }

    fun isNavigationAllowed(store: SafeShoppingStore, rawUrl: String?): Boolean {
        val uri = parseHttpsUri(rawUrl) ?: return false
        val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
        val path = normalizedPathLower(uri)

        if (isBlockedStoreVideoHost(host)) return false
        if (hasVideoPathMarker(path)) return false

        return when (store) {
            SafeShoppingStore.MERCADO_LIBRE -> {
                val hostOk = matchesAnyDomain(host, ML_REGIONAL_DOMAINS) ||
                    matchesAnyDomain(host, MP_REGIONAL_DOMAINS)
                hostOk && !hasBlockedPathPrefix(path, ML_BLOCKED_PATH_PREFIXES)
            }
            SafeShoppingStore.SHEIN -> {
                if (host == "live.shein.com" || host.endsWith(".live.shein.com")) return false
                val hostOk = matchesAnyDomain(host, SHEIN_NAV_DOMAINS)
                hostOk && !hasBlockedPathPrefix(path, SHEIN_BLOCKED_PATH_PREFIXES)
            }
            SafeShoppingStore.ALIEXPRESS -> {
                if (host == "live.aliexpress.com" || host.endsWith(".live.aliexpress.com")) return false
                val hostOk = matchesAnyDomain(host, ALIEXPRESS_NAV_DOMAINS) || host in ALIEXPRESS_NAV_EXACT
                hostOk && !hasBlockedPathPrefix(path, ALIEXPRESS_BLOCKED_PATH_PREFIXES)
            }
            SafeShoppingStore.AMAZON -> {
                val hostOk = matchesAnyDomain(host, AMAZON_NAV_DOMAINS)
                hostOk && !hasBlockedPathPrefix(path, AMAZON_BLOCKED_PATH_PREFIXES)
            }
            SafeShoppingStore.AIRBNB -> {
                val hostOk = matchesAnyDomain(host, AIRBNB_NAV_DOMAINS)
                hostOk && !hasBlockedPathPrefix(path, AIRBNB_BLOCKED_PATH_PREFIXES)
            }
            SafeShoppingStore.BOOKING -> {
                val hostOk = matchesAnyDomain(host, BOOKING_NAV_DOMAINS)
                hostOk && !hasBlockedPathPrefix(path, BOOKING_BLOCKED_PATH_PREFIXES)
            }
        }
    }

    fun isResourceAllowed(store: SafeShoppingStore, rawUrl: String?): Boolean {
        val uri = parseHttpsUri(rawUrl) ?: return false
        val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
        if (isBlockedStoreVideoHost(host)) return false
        if (isVideoUrl(rawUrl)) return false

        if (isNavigationAllowed(store, rawUrl)) return true
        if (matchesAnyDomain(host, SHARED_CAPTCHA_FONT_DOMAINS)) return true

        return when (store) {
            SafeShoppingStore.MERCADO_LIBRE -> {
                matchesDomainOrSubdomain(host, "mlstatic.com") &&
                    !matchesDomainOrSubdomain(host, "mms.mlstatic.com") &&
                    !matchesDomainOrSubdomain(host, "clips.mlstatic.com") &&
                    !host.startsWith("video")
            }
            SafeShoppingStore.SHEIN -> {
                (matchesDomainOrSubdomain(host, "ltwebstatic.com") &&
                    !matchesDomainOrSubdomain(host, "video.ltwebstatic.com") &&
                    !host.startsWith("video")) ||
                    matchesDomainOrSubdomain(host, "sheincdn.com") ||
                    matchesDomainOrSubdomain(host, "sheinwebstatic.com") ||
                    matchesDomainOrSubdomain(host, "geetest.com")
            }
            SafeShoppingStore.ALIEXPRESS -> {
                (matchesDomainOrSubdomain(host, "aliexpress-media.com") &&
                    !host.startsWith("video")) ||
                    matchesDomainOrSubdomain(host, "alicdn.com") ||
                    matchesDomainOrSubdomain(host, "alibaba.com") ||
                    matchesDomainOrSubdomain(host, "alibabacdn.com") ||
                    matchesDomainOrSubdomain(host, "alipayobjects.com") ||
                    matchesDomainOrSubdomain(host, "mmstat.com")
            }
            SafeShoppingStore.AMAZON -> {
                matchesDomainOrSubdomain(host, "media-amazon.com") ||
                    matchesDomainOrSubdomain(host, "ssl-images-amazon.com") ||
                    matchesDomainOrSubdomain(host, "images-amazon.com") ||
                    matchesDomainOrSubdomain(host, "assoc-amazon.com")
            }
            SafeShoppingStore.AIRBNB -> {
                (matchesDomainOrSubdomain(host, "muscache.com") &&
                    !matchesDomainOrSubdomain(host, "media.muscache.com") &&
                    !host.startsWith("stream.") &&
                    !host.startsWith("video")) ||
                    matchesDomainOrSubdomain(host, "airbnb-aws.com") ||
                    matchesDomainOrSubdomain(host, "airbnbpayments.com") ||
                    matchesDomainOrSubdomain(host, "mapbox.com") ||
                    host in MAP_TILE_EXACT_HOSTS
            }
            SafeShoppingStore.BOOKING -> {
                (matchesDomainOrSubdomain(host, "bstatic.com") &&
                    !host.startsWith("video")) ||
                    host in MAP_TILE_EXACT_HOSTS
            }
        }
    }

    fun isLikelyImageRequest(
        store: SafeShoppingStore,
        rawUrl: String?,
        acceptHeader: String? = null,
        secFetchDest: String? = null
    ): Boolean {
        val uri = parseHttpsUri(rawUrl) ?: return false
        val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
        val path = normalizedPathLower(uri)

        if (NON_IMAGE_EXTENSIONS.any { path.endsWith(it) }) return false
        if (secFetchDest?.trim()?.equals("image", ignoreCase = true) == true) return true
        if (IMAGE_EXTENSIONS.any { path.endsWith(it) }) return true

        val acceptLower = acceptHeader?.lowercase(Locale.ROOT).orEmpty()
        if (acceptLower.contains("image/") && !acceptLower.contains("text/html")) {
            return true
        }

        return when (store) {
            SafeShoppingStore.MERCADO_LIBRE -> {
                host == "http2.mlstatic.com" && (path.startsWith("/d_") || path.contains("/d_nq_"))
            }
            SafeShoppingStore.SHEIN -> {
                matchesAnyDomain(host, SHEIN_IMAGE_CDN_HOSTS)
            }
            SafeShoppingStore.ALIEXPRESS -> {
                (host.startsWith("ae-pic-") && host.endsWith(".aliexpress-media.com")) ||
                    matchesAnyDomain(host, ALIEXPRESS_IMAGE_CDN_HOSTS)
            }
            SafeShoppingStore.AMAZON -> {
                (matchesDomainOrSubdomain(host, "media-amazon.com") ||
                    matchesDomainOrSubdomain(host, "ssl-images-amazon.com") ||
                    matchesDomainOrSubdomain(host, "images-amazon.com")) &&
                    path.startsWith("/images/")
            }
            SafeShoppingStore.AIRBNB -> {
                matchesDomainOrSubdomain(host, "muscache.com") &&
                    (path.startsWith("/im/") || path.startsWith("/pictures/"))
            }
            SafeShoppingStore.BOOKING -> {
                matchesDomainOrSubdomain(host, "bstatic.com") &&
                    (path.startsWith("/xdata/images/") ||
                        path.startsWith("/images/") ||
                        path.startsWith("/mobile/images/") ||
                        path.startsWith("/design-assets/"))
            }
        }
    }

    /**
     * ¿Se vuelve a abrir la tienda sola después de que se cerró la página por falta de memoria?
     * Hasta 2 veces en 2 minutos; después se avisa, en vez de abrir y cerrar sin parar.
     */
    fun shouldReopenAfterCrash(previousCrashesMs: List<Long>, nowMs: Long): Boolean =
        previousCrashesMs.count { nowMs - it in 0L..CRASH_WINDOW_MS } < MAX_AUTO_REOPENS

    private const val CRASH_WINDOW_MS = 2 * 60 * 1000L
    private const val MAX_AUTO_REOPENS = 2

    fun isImageContentType(contentType: String?): Boolean {
        if (contentType.isNullOrBlank()) return false
        val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime.startsWith("image/") && mime != "image/svg+xml"
    }

    fun isSvgContentType(contentType: String?): Boolean {
        if (contentType.isNullOrBlank()) return false
        val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime == "image/svg+xml"
    }

    fun isSvgSuspicious(svgText: String, rawByteSize: Int): Boolean {
        if (rawByteSize > MAX_SVG_BYTES) return true
        val lower = svgText.lowercase(Locale.ROOT)
        return lower.contains("<image") || lower.contains("data:image/")
    }

    fun describeForLog(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return "(vacía)"
        return try {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: "?"
            val host = uri.host?.lowercase(Locale.ROOT) ?: "?"
            val path = uri.path.orEmpty()
            "$scheme://$host$path"
        } catch (_: Exception) {
            rawUrl.substringBefore('?').substringBefore('#').take(80)
        }
    }
}
