package com.ejemplo.locksuite.mdm

/**
 * Resolución pura y multi-servidor de URLs para autoactualizaciones (OTA) y descargas de la Tienda.
 *
 * Evita que LockSuite dependa de un único proveedor (Firebase Hosting, GCS o GitHub): si un
 * dominio falla, devuelve HTTP 4xx/5xx, está bloqueado por un filtro o quedó congelado con una
 * versión vieja, las descargas y manifiestos prueban automáticamente los servidores espejo en
 * `locksuite.download` (Cloudflare) y Google.
 */
object OtaUrlResolver {

    val SELF_MANIFEST_URLS: List<String> = listOf(
        "https://ota.locksuite.download/version.json",
        "https://locksuite-nueva.web.app/version.json",
        "https://locksuite-nueva.firebaseapp.com/version.json"
    )

    val SELF_BETA_MANIFEST_URLS: List<String> = listOf(
        "https://ota.locksuite.download/version-beta.json",
        "https://locksuite-nueva.web.app/version-beta.json",
        "https://locksuite-nueva.firebaseapp.com/version-beta.json"
    )

    fun manifestUrlsForChannel(channel: String): List<String> =
        if (BetaUpdatePolicy.isBetaChannel(channel)) SELF_BETA_MANIFEST_URLS else SELF_MANIFEST_URLS

    private val OTA_HOSTING_PREFIXES: List<String> = listOf(
        "https://ota.locksuite.download/",
        "https://locksuite-nueva.web.app/",
        "https://locksuite-nueva.firebaseapp.com/",
        "https://panel.locksuite.download/"
    )

    private val STORE_BUCKET_PREFIXES: List<String> = listOf(
        "https://store.locksuite.download/",
        "https://storage.googleapis.com/locksuite-nueva-store-apks/"
    )

    private const val GITHUB_CLASSIC_PREFIX =
        "https://github.com/Locksuite/Locksuite-Android/releases/download/store-apks-v1/"

    data class ManifestCandidate(
        val sourceUrl: String,
        val rawJson: String,
        val versionCode: Int
    )

    fun isSafeHttpsUrl(rawUrl: String?): Boolean {
        if (rawUrl == null) return false
        for (ch in rawUrl) {
            if (ch.code < 0x20 || ch.code == 0x7f || ch.isWhitespace()) return false
        }
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        if (trimmed.contains("..")) return false
        val afterScheme = trimmed.substring(8)
        val slashIdx = afterScheme.indexOf('/')
        val host = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
        return host.isNotEmpty() && !host.contains('@')
    }

    /**
     * Elige el manifiesto OTA con el `versionCode` más alto entre los servidores accesibles.
     * Ante empate de versión, prioriza el orden de [preferredOrder].
     */
    @JvmOverloads
    fun pickHighestManifest(
        candidates: List<ManifestCandidate>,
        preferredOrder: List<String> = SELF_MANIFEST_URLS
    ): ManifestCandidate? {
        val valid = candidates.filter { it.versionCode > 0 && it.rawJson.isNotBlank() }
        if (valid.isEmpty()) return null
        return valid.maxWithOrNull(
            compareBy<ManifestCandidate> { it.versionCode }
                .thenByDescending { c ->
                    val idx = preferredOrder.indexOf(c.sourceUrl)
                    if (idx >= 0) idx else Int.MAX_VALUE
                }
        )
    }

    /**
     * Construye la lista ordenada de URLs candidatas para descargar un APK sin duplicados:
     * prioriza los espejos Cloudflare R2 (`ota.locksuite.download` / `store.locksuite.download`)
     * para mantener el tráfico en cuota gratuita y usa Google/GitHub como respaldo automático.
     */
    fun expandDownloadUrls(
        primaryUrl: String,
        explicitFallbacks: List<String> = emptyList()
    ): List<String> {
        val ordered = LinkedHashSet<String>()

        fun addIfSafe(url: String?) {
            val trimmed = url?.trim() ?: return
            if (isSafeHttpsUrl(trimmed)) ordered.add(trimmed)
        }

        val seeds = LinkedHashSet<String>().apply {
            val cleanPrimary = primaryUrl.trim()
            if (isSafeHttpsUrl(cleanPrimary)) add(cleanPrimary)
            for (fb in explicitFallbacks) {
                val trimmed = fb.trim()
                if (isSafeHttpsUrl(trimmed)) add(trimmed)
            }
        }

        fun expandSeed(seed: String) {
            for (prefix in OTA_HOSTING_PREFIXES) {
                if (seed.startsWith(prefix)) {
                    val rel = seed.removePrefix(prefix)
                    if (rel.isNotEmpty()) {
                        addIfSafe("https://ota.locksuite.download/$rel")
                        if (seed.startsWith("https://panel.locksuite.download/")) {
                            addIfSafe(seed)
                        }
                        addIfSafe("https://locksuite-nueva.web.app/$rel")
                        addIfSafe("https://locksuite-nueva.firebaseapp.com/$rel")
                        return
                    }
                }
            }
            for (prefix in STORE_BUCKET_PREFIXES) {
                if (seed.startsWith(prefix)) {
                    val rel = seed.removePrefix(prefix)
                    if (rel.isNotEmpty()) {
                        for (mirror in STORE_BUCKET_PREFIXES) {
                            addIfSafe(mirror + rel)
                        }
                        return
                    }
                }
            }
            if (seed.startsWith(GITHUB_CLASSIC_PREFIX)) {
                val fileName = seed.removePrefix(GITHUB_CLASSIC_PREFIX)
                if (fileName.isNotEmpty()) {
                    addIfSafe("https://store.locksuite.download/classic/$fileName")
                    addIfSafe("https://ota.locksuite.download/classic/$fileName")
                    addIfSafe(seed)
                    return
                }
            }
            addIfSafe(seed)
        }

        for (seed in seeds) {
            expandSeed(seed)
        }
        return ordered.toList()
    }

    /**
     * Los paquetes versionados de Aurora (`/aurora/...`) son inmutables por ruta y versión:
     * evitar `?t=...` preserva Range resume y caché de borde en Cloudflare/GCS.
     */
    fun shouldAppendCacheBuster(url: String): Boolean {
        val trimmed = url.trim()
        val isAuroraObject = STORE_BUCKET_PREFIXES.any { trimmed.startsWith(it + "aurora/") }
        return !isAuroraObject
    }
}
