package com.ejemplo.locksuite.mdm

object WebViewPolicy {

    /**
     * Paquetes cuyo WebView queda bloqueado automáticamente al activar cualquier perfil
     * (personalizado o maestro operativo). Se persiste por packageName aunque aún no estén
     * instalados, de modo que rige tanto si ya están presentes como si se instalan después.
     */
    val DEFAULT_PROFILE_BLOCKED_PACKAGES: Set<String> = setOf(
        "com.waze",
        "com.didiglobal.passenger"
    )

    // Whitelist estricta: Dominios esenciales ("core") de apps conocidas.
    // Si la app está en esta lista, se bloquea TODO excepto lo que declare aquí.
    private val CORE_DOMAINS: Map<String, Set<String>> = mapOf(
        "com.waze" to setOf(
            "waze.com",          // API principal de Waze
            "wazestatic.com",    // Assets estáticos de Waze
            "waze-cdn.com",      // Servidores de CDN
            "googleapis.com",    // Carga de mapas
            "gstatic.com"        // Recursos de Google
            // Bloqueado: support.waze.com, help.waze.com, etc. (Zendesk / Ayuda)
        ),
        "com.didiglobal.passenger" to setOf(
            "didiglobal.com",    // API principal
            "xiaojukeji.com",    // Backend DiDi
            "diditaxi.com.cn",   // Servidores de taxi
            "didistatic.com"     // Recursos estáticos de DiDi
            // Bloqueado: game.diditaxi.com.cn, minigame.didiglobal.com, drama.didiglobal.com, etc.
        ),
        "com.thetransitapp.droid" to setOf(
            "transitapp.com",
            "thetransitapp.com",
            "transit.land",
            "mapbox.com",
            "googleapis.com",
            "gstatic.com"
        ),
        "com.irlox" to setOf(
            "api.irlox.com",
            "tile.openstreetmap.org",
            "torrezmartin-9c34d.firebaseio.com",
            "torrezmartin-9c34d.firebasestorage.app",
            "googleapis.com",
            "gstatic.com"
        )
    )

    // Blacklist global de dominios que suelen cargar los WebViews (ayuda, juegos, navegación, anuncios).
    // Si una app común (no registrada en CORE_DOMAINS) tiene el bloqueo de WebView activo,
    // interceptamos sus consultas y bloqueamos si coinciden con estos sufijos de dominios.
    private val GLOBAL_BLACKLIST: Set<String> = setOf(
        // Helpdesks y Soporte
        "zendesk.com",
        "zdassets.com",
        "ekr.zdassets.com",
        "freshdesk.com",
        "intercom.io",
        "salesforce.com",
        "zoho.com",

        // Portales y Buscadores (para evitar navegación libre en WebViews ocultos)
        "google.com",
        "google.com.ar",
        "google.co.il",
        "google.co.uk",
        "google.es",
        "google.com.br",
        "google.com.mx",
        "google.com.uy",
        "google.cl",
        "google.com.co",
        "google.fr",
        "google.de",
        "google.it",
        "google.ca",
        "bing.com",
        "yahoo.com",
        "duckduckgo.com",
        "wikipedia.org",
        "startpage.com",
        "ecosia.org",
        "search.brave.com",
        "qwant.com",
        "yandex.com",
        "yandex.ru",
        "baidu.com",
        "perplexity.ai",

        // Redes Sociales, Video y Foros abiertos
        "facebook.com",
        "facebook.net",
        "instagram.com",
        "twitter.com",
        "x.com",
        "t.co",
        "youtube.com",
        "youtu.be",
        "vimeo.com",
        "tiktok.com",
        "reddit.com",
        "redd.it",
        "twitch.tv",
        "pinterest.com",
        "snapchat.com",
        "threads.net",
        "dailymotion.com",
        "rumble.com",
        "vk.com",
        "9gag.com",
        "imgur.com",
        "tumblr.com",
        "discord.com",
        "web.telegram.org",
        "t.me",
        "apps.apple.com",

        // Juegos y Entretenimiento
        "game.diditaxi.com.cn",
        "minigame.didiglobal.com",
        "play.didiglobal.com",
        "game.xiaojukeji.com",
        "drama.didiglobal.com",
        "webcast.didiglobal.com",

        // Anuncios y Trackers comunes en WebViews
        "doubleclick.net",
        "googleadservices.com",
        "admob.com",
        "app-measurement.com",
        "crashlytics.com",
        "rides.sng.link",

        // Caché web, traductores-proxy, proxies web y endpoints embebidos de YouTube
        "webcache.googleusercontent.com",
        "translate.googleusercontent.com",
        "translate.goog",
        "yt3.ggpht.com",
        "youtubeembeddedplayer.googleapis.com",
        "youtubeanalytics.googleapis.com",
        "youtubereporting.googleapis.com",
        "croxyproxy.com",
        "proxysite.com",
        "torproject.org",

        // Dominios bootstrap de DNS sobre HTTPS/TLS (DoH/DoT) y Private Relay
        "dns.google",
        "dns.google.com",
        "dns64.dns.google",
        "cloudflare-dns.com",
        "mozilla.cloudflare-dns.com",
        "chrome.cloudflare-dns.com",
        "family.cloudflare-dns.com",
        "security.cloudflare-dns.com",
        "odoh.cloudflare-dns.com",
        "dns.cloudflare.com",
        "one.one.one.one",
        "1dot1dot1dot1.cloudflare-dns.com",
        "dns.quad9.net",
        "dns9.quad9.net",
        "dns10.quad9.net",
        "dns11.quad9.net",
        "doh.opendns.com",
        "doh.familyshield.opendns.com",
        "dns.adguard.com",
        "dns.adguard-dns.com",
        "dns-unfiltered.adguard.com",
        "dns.nextdns.io",
        "doh.cleanbrowsing.org",
        "dns.mullvad.net",
        "doh.dns.sb",
        "dns.alidns.com",
        "doh.pub",
        "freedns.controld.com",
        "wikimedia-dns.org",
        "doh.dns.apple.com",
        "use-application-dns.net",
        "mask.icloud.com",
        "mask-h2.icloud.com",

        // Enlaces externos, donaciones y redes de anuncios / SDKs no kosher de Irlox
        "parodebondis.com.ar",
        "torrezm.dev",
        "itunes.apple.com",
        "googlesyndication.com",
        "imasdk.googleapis.com",
        "fundingchoicesmessages.google.com",
        "mediation.goog",
        "admob-gmats.uc.r.appspot.com",
        "unityads.unity3d.com",
        "unity3dusercontent.com"
    )

    // Subdominios específicos de apps de Google (Gmail, Drive, Meet, Chat, Messages, Wallet,
    // Calendar, Contacts, Keep, Home, Login) que NO son buscadores web y deben seguir
    // funcionando aunque el sufijo general "google.com" (Google Search, www.google.com,
    // translate.google.com, news.google.com) esté en GLOBAL_BLACKLIST.
    private val ALLOWED_GOOGLE_SUBDOMAINS: Set<String> = setOf(
        "accounts.google.com",
        "myaccount.google.com",
        "mail.google.com",
        "inbox.google.com",
        "drive.google.com",
        "docs.google.com",
        "drive.usercontent.google.com",
        "usercontent.google.com",
        "meet.google.com",
        "chat.google.com",
        "messages.google.com",
        "jibe.google.com",
        "wallet.google.com",
        "pay.google.com",
        "payments.google.com",
        "calendar.google.com",
        "contacts.google.com",
        "keep.google.com",
        "home.google.com",
        "mtalk.google.com",
        "play.google.com",
        "dl.google.com",
        "time.google.com",
        "clients3.google.com",
        "clients4.google.com",
        "android.clients.google.com",
        // Mapas y teselas para Google Maps SDK / Localizador (com.google.android.apps.adm) / Transit (com.thetransitapp.droid)
        "maps.google.com",
        "khm.google.com",
        "khms.google.com",
        "khm0.google.com",
        "khm1.google.com",
        "khm2.google.com",
        "khm3.google.com",
        "khms0.google.com",
        "khms1.google.com",
        "khms2.google.com",
        "khms3.google.com",
        "mt.google.com",
        "mt0.google.com",
        "mt1.google.com",
        "mt2.google.com",
        "mt3.google.com",
        "mts.google.com",
        "mts0.google.com",
        "mts1.google.com",
        "mts2.google.com",
        "mts3.google.com"
    )

    // Servicios de infraestructura globales indispensables que permitimos para que las apps no se rompan
    private val SHARED_INFRASTRUCTURE_DOMAINS: Set<String> = setOf(
        "googleapis.com",
        "gstatic.com",
        "firebaseio.com",
        "firebase.com",
        "firebaseinstallations.googleapis.com",
        "app-measurement.com",
        "crashlytics.com",
        "cloudfront.net",
        "akamaized.net",
        "akamaihd.net",
        "cloudflare.com",
        "fastly.net",
        "amazonaws.com",
        "sentry.io",
        "branch.io",
        "adjust.com",
        "appsflyer.com",
        "mapbox.com",
        "googleusercontent.com"
    )

    /**
     * Obtiene los dominios core autorizados para una app específica.
     * Retorna null si la app no tiene una whitelist estricta definida.
     */
    fun getCoreDomainsFor(packageName: String): Set<String>? {
        return CORE_DOMAINS[packageName]
    }

    /**
     * Retorna la blacklist global de dominios no-kosher comúnmente cargados en WebViews.
     */
    fun getGlobalBlacklist(): Set<String> {
        return GLOBAL_BLACKLIST
    }

    /**
     * Lista exacta para `google.com` y `www.google.com` (necesarios para mapas en Transit / Find Hub).
     * NUNCA se compara por sufijo, así que los portales `*.google.com` siguen bloqueados.
     */
    val EXACT_ALLOWED_GOOGLE_HOSTS: Set<String> = setOf(
        "google.com",
        "www.google.com"
    )

    /** Devuelve `true` solo para `google.com` o `www.google.com` exactos (sin distinguir mayúsculas ni punto final). */
    fun isExactAllowedGoogleHost(queriedDomain: String): Boolean =
        queriedDomain.lowercase(java.util.Locale.ROOT).trimEnd('.') in EXACT_ALLOWED_GOOGLE_HOSTS

    /**
     * Evalúa si un dominio cae en la lista negra global de WebViews, respetando:
     *  - los hosts exactos `google.com` y `www.google.com` ([EXACT_ALLOWED_GOOGLE_HOSTS], sin sufijos),
     *  - los subdominios dedicados de apps de Google (Gmail, Drive, Meet, Messages, Wallet, Login,
     *    Mapas, Teselas vectoriales e infraestructura GMS).
     */
    fun isGloballyBlacklisted(queriedDomain: String): Boolean {
        val lower = queriedDomain.lowercase(java.util.Locale.ROOT).trimEnd('.')
        if (lower in EXACT_ALLOWED_GOOGLE_HOSTS) {
            return false
        }
        if (ALLOWED_GOOGLE_SUBDOMAINS.any { lower == it || lower.endsWith(".$it") }) {
            return false
        }
        if (isGoogleMapOrInfraSubdomain(lower)) {
            return false
        }
        return GLOBAL_BLACKLIST.any { lower == it || lower.endsWith(".$it") }
    }

    private val GOOGLE_MAP_OR_INFRA_HOST_REGEX =
        Regex("^(mt|mts|khm|khms|lh|clients|beacons)\\d*$")

    private val IGNORED_APP_TOKENS: Set<String> = setOf(
        "com", "android", "apps", "client", "passenger", "mobile", "user", "app", "play"
    )

    /**
     * Identifica subdominios dedicados de mapas, teselas vectoriales, capas satelitales,
     * recursos estáticos y sincronización de servicios de Google (mt*, mts*, khm*, khms*, lh*, clients*, geo*).
     * Estos servidores solo entregan datos binarios (tiles, protobuf, coordenadas) y NO permiten
     * navegación web ni búsquedas, por lo que su apertura es 100% segura.
     */
    fun isGoogleMapOrInfraSubdomain(lower: String): Boolean {
        if (!lower.endsWith(".google.com")) return false
        val prefix = lower.removeSuffix(".google.com")
        val host = prefix.substringAfterLast('.')
        if (host == "maps" || host == "geo" || host == "geocoding" || host == "location" || host == "safebrowsing") {
            return true
        }
        return host.matches(GOOGLE_MAP_OR_INFRA_HOST_REGEX)
    }

    /**
     * Determina si un dominio consultado está permitido para una aplicación genérica
     * que no tiene una whitelist estricta configurada.
     *
     * Implementa "Auto-Whitelist": Permite dominios que contienen la palabra clave de la app
     * y servicios globales de infraestructura de Android. Bloquea todo lo demás (Zendesk, webs, etc.).
     */
    fun isDomainAllowedForGenericApp(packageName: String, queriedDomain: String): Boolean {
        val lowerDomain = queriedDomain.lowercase(java.util.Locale.ROOT).trimEnd('.')

        // 1. Si es un dominio de infraestructura global indispensable, permitir
        val isSharedInfra = SHARED_INFRASTRUCTURE_DOMAINS.any {
            lowerDomain == it || lowerDomain.endsWith(".$it")
        }
        if (isSharedInfra) return true

        // 2. Extraer palabras clave del packageName (ej: "com.cabify.passenger" -> ["cabify"])
        // Ignoramos palabras genéricas como "com", "android", "apps", "client", "passenger", "mobile", "user"
        val tokens = packageName.split(".")
            .map { it.lowercase(java.util.Locale.ROOT) }
            .filter { it.length > 2 && !IGNORED_APP_TOKENS.contains(it) }

        // Fail-closed: si el paquete no aporta ningún token identificable, no abrimos el WebView.
        if (tokens.isEmpty()) return false

        // 3. Si el dominio consultado contiene al menos una palabra clave de la app, permitir.
        // ANTES: queriedDomain.contains(token) hacía un "contains" sobre el string
        // completo del dominio. Esto permitía que un dominio que no tiene relación
        // real con la app (por casualidad, o armado a propósito para evadir el
        // filtro, ej. "evilmercadopagoscam.ru") quedara autorizado en el filtro
        // DNS real solo por contener el token en cualquier parte del nombre —
        // justo el tipo de hueco que rompe "imposible de evadir". Ahora se exige
        // que el token sea una etiqueta completa del dominio (mercadopago.com,
        // api.mercadopago.com) o un segmento delimitado por guiones dentro de una
        // etiqueta (mercadopago-cdn.example.com, api-mercadopago.example.com),
        // que son los patrones reales de nombres de backend/CDN, sin permitir que
        // el token quede "escondido" dentro de una palabra más larga.
        val domainLabels = lowerDomain.split(".")
        val isAppSpecific = tokens.any { token ->
            domainLabels.any { label -> label == token || label.split("-").contains(token) }
        }
        if (isAppSpecific) return true

        // 4. Si no es infraestructura ni contiene el nombre de la app, bloqueamos (Zendesk, búsquedas libres, etc.)
        return false
    }

    private val MP_AUTH_EXEMPT_REGEX = Regex("^(?:[a-z0-9-]+\\.)*(?:mobile|login-mobile|www|api)\\.mercadolibre\\.(?:com|com\\.[a-z]{2}|cl)$")
    private val MLSTATIC_EXEMPT_REGEX = Regex("^(?:[a-z0-9-]+\\.)*mlstatic\\.(?:com|com\\.[a-z]{2}|cl)$")

    /**
     * Verifica si un dominio pertenece a la sección de ofertas/comercio de Mercado Libre / Mercado Pago.
     * ⚠️ NO bloquear mobile.mercadolibre.* (login), login-mobile.*, www.mercadolibre.* (captcha /mla/lgz/captcha)
     * ni mlstatic.* (recursos visuales de la app). Ver B.71 y B.72.
     */
    fun isMercadoPagoOffersDomain(queriedDomain: String): Boolean {
        val lower = queriedDomain.trim().lowercase(java.util.Locale.ROOT).trimEnd('.')
        // Excepciones explícitas de infraestructura/login/captcha (ancladas por etiqueta, no contains)
        if (MP_AUTH_EXEMPT_REGEX.matches(lower) || MLSTATIC_EXEMPT_REGEX.matches(lower)) {
            return false
        }

        // Subdominios de marketplace de Mercado Libre
        if (PolicyManager.MERCADO_LIBRE_MP_DOMAINS.any { lower == it || lower.endsWith(".$it") }) {
            return true
        }

        if (lower.contains("ofertas.mercadopago") || 
            lower.contains("promociones.mercadopago") || 
            lower.contains("deals.mercadopago") ||
            lower.contains("beneficios.mercadopago") ||
            lower.contains("descuentos.mercadopago") ||
            lower.contains("loyalty.mercadopago") ||
            lower.contains("matt.mercadopago")) return true
        return false
    }
}
