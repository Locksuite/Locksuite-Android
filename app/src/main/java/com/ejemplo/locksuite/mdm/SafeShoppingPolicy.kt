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

    const val FIELD_ENABLED = "safeShoppingEnabled"
    const val FIELD_ML = "safeShoppingMercadoLibre"
    const val FIELD_SHEIN = "safeShoppingShein"
    const val FIELD_ALIEXPRESS = "safeShoppingAliExpress"

    const val CMD_ENABLE = "ENABLE_SAFE_SHOPPING"
    const val CMD_DISABLE = "DISABLE_SAFE_SHOPPING"
    const val CMD_ENABLE_ML = "ENABLE_SAFE_SHOPPING_ML"
    const val CMD_DISABLE_ML = "DISABLE_SAFE_SHOPPING_ML"
    const val CMD_ENABLE_SHEIN = "ENABLE_SAFE_SHOPPING_SHEIN"
    const val CMD_DISABLE_SHEIN = "DISABLE_SAFE_SHOPPING_SHEIN"
    const val CMD_ENABLE_ALIEXPRESS = "ENABLE_SAFE_SHOPPING_ALIEXPRESS"
    const val CMD_DISABLE_ALIEXPRESS = "DISABLE_SAFE_SHOPPING_ALIEXPRESS"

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

    private val SHARED_CAPTCHA_FONT_DOMAINS = setOf(
        "www.recaptcha.net",
        "www.gstatic.com",
        "challenges.cloudflare.com",
        "hcaptcha.com",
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
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if (scheme != "https") return null
            val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
            if (host.isEmpty() || uri.rawUserInfo != null) return null
            uri
        } catch (_: Exception) {
            null
        }
    }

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
        if (host.startsWith("video") && (host.endsWith(".mlstatic.com") ||
                host.endsWith(".ltwebstatic.com") ||
                host.endsWith(".shein.com") ||
                host.endsWith(".aliexpress-media.com") ||
                host.endsWith(".aliexpress.com") ||
                host.endsWith(".aliexpress.us"))
        ) {
            return true
        }
        if (host.contains(".brightcove.")) return true
        return matchesAnyDomain(host, VIDEO_BLOCKED_DOMAINS)
    }

    fun isVideoUrl(rawUrl: String?): Boolean {
        val uri = parseHttpsUri(rawUrl) ?: return false
        val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
        if (isBlockedStoreVideoHost(host)) return true
        val path = normalizedPathLower(uri)
        return VIDEO_EXTENSIONS.any { path.endsWith(it) }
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
        if (VIDEO_EXTENSIONS.any { path.endsWith(it) }) return false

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
        }
    }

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
