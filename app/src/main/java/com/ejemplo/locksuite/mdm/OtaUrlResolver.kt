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
     * Ante empate de versión, prioriza el orden de [SELF_MANIFEST_URLS].
     */
    fun pickHighestManifest(candidates: List<ManifestCandidate>): ManifestCandidate? {
        val valid = candidates.filter { it.versionCode > 0 && it.rawJson.isNotBlank() }
        if (valid.isEmpty()) return null
        return valid.maxWithOrNull(
            compareBy<ManifestCandidate> { it.versionCode }
                .thenByDescending { c ->
                    val idx = SELF_MANIFEST_URLS.indexOf(c.sourceUrl)
                    if (idx >= 0) idx else Int.MAX_VALUE
                }
        )
    }

    /**
     * Construye la lista ordenada de URLs candidatas para descargar un APK sin duplicados:
     * primero [primaryUrl], luego [explicitFallbacks] válidas y finalmente espejos equivalentes
     * derivados automáticamente entre `locksuite.download` (Cloudflare) y Google/GitHub.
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

        val cleanPrimary = primaryUrl.trim()
        addIfSafe(cleanPrimary)
        for (fb in explicitFallbacks) addIfSafe(fb)

        val seeds = ordered.toList()
        for (seed in seeds) {
            for (prefix in OTA_HOSTING_PREFIXES) {
                if (seed.startsWith(prefix)) {
                    val rel = seed.removePrefix(prefix)
                    if (rel.isNotEmpty()) {
                        for (mirror in OTA_HOSTING_PREFIXES) {
                            // panel.locksuite.download se usa solo si aparece explícito o para panel;
                            // los archivos OTA/assets viven en ota.locksuite.download, web.app y firebaseapp.com.
                            if (mirror != "https://panel.locksuite.download/") {
                                addIfSafe(mirror + rel)
                            }
                        }
                    }
                    break
                }
            }
            for (prefix in STORE_BUCKET_PREFIXES) {
                if (seed.startsWith(prefix)) {
                    val rel = seed.removePrefix(prefix)
                    if (rel.isNotEmpty()) {
                        for (mirror in STORE_BUCKET_PREFIXES) {
                            addIfSafe(mirror + rel)
                        }
                    }
                    break
                }
            }
            if (seed.startsWith(GITHUB_CLASSIC_PREFIX)) {
                val fileName = seed.removePrefix(GITHUB_CLASSIC_PREFIX)
                if (fileName.isNotEmpty()) {
                    addIfSafe("https://ota.locksuite.download/classic/$fileName")
                    addIfSafe("https://store.locksuite.download/classic/$fileName")
                }
            }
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
