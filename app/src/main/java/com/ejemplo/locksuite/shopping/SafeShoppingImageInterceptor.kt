package com.ejemplo.locksuite.shopping

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.ejemplo.locksuite.mdm.SafeShoppingPolicy
import com.ejemplo.locksuite.mdm.SafeShoppingStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Interceptor de imágenes para `WebViewClient.shouldInterceptRequest` dentro de `:shopping`.
 *
 * - Descarga cada imagen candidata con redirecciones manuales validadas contra [SafeShoppingPolicy].
 * - Pide `image/webp,image/jpeg,image/png` (excluye `image/avif` para compatibilidad segura).
 * - Pasa toda imagen rasterizada por [BodyCensorEngine] antes de entregarla al WebView.
 * - Guarda el resultado YA censurado en caché en disco LRU (máx 30 MB) para carga instantánea.
 * - Devuelve cabeceras CORS correctas para no romper `<img crossorigin="anonymous">`.
 */
class SafeShoppingImageInterceptor(private val context: Context) {

    companion object {
        private const val TAG = "SafeShopImg"
        private const val CACHE_VERSION = "v1_"
        private const val MAX_CACHE_BYTES = 30L * 1024L * 1024L
        private const val MAX_IMAGE_BODY_BYTES = 6 * 1024 * 1024
        private const val MAX_REDIRECTS = 4
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val SAFE_ACCEPT = "image/webp,image/jpeg,image/png,*/*;q=0.8"
    }

    private val cacheDir: File = SafeShoppingModelManager.imageCacheDir(context).apply {
        if (!exists()) mkdirs()
    }
    private val cacheLock = Any()

    fun interceptImage(
        store: SafeShoppingStore,
        request: WebResourceRequest,
        pageUserAgent: String,
        onCensored: () -> Unit
    ): WebResourceResponse {
        val rawUrl = request.url?.toString().orEmpty()
        val reqHeaders = request.requestHeaders.orEmpty()
        val origin = headerIgnoreCase(reqHeaders, "Origin")
        val referer = headerIgnoreCase(reqHeaders, "Referer")

        if (!SafeShoppingPolicy.isResourceAllowed(store, rawUrl)) {
            return emptyResponse(403, "Forbidden", origin)
        }

        // 1. Revisar caché local de imágenes ya procesadas
        val cacheKey = sha256Hex("$CACHE_VERSION${store.id}_$rawUrl")
        readFromCache(cacheKey)?.let { cached ->
            return WebResourceResponse(
                cached.mimeType,
                null,
                200,
                "OK",
                buildHeaders(origin, "private, max-age=3600"),
                ByteArrayInputStream(cached.bytes)
            )
        }

        // 2. Descargar con redirecciones manuales validadas
        val fetched = fetchWithValidatedRedirects(store, rawUrl, pageUserAgent, referer)
            ?: return emptyResponse(504, "Gateway Timeout", origin)

        if (SafeShoppingPolicy.isVideoContentType(fetched.contentType)) {
            return emptyResponse(403, "Video Blocked", origin)
        }

        // 3. SVG: permitir solo si es liviano y no embebe imágenes rasterizadas/data URI
        if (SafeShoppingPolicy.isSvgContentType(fetched.contentType)) {
            val svgText = fetched.bytes.toString(Charsets.UTF_8)
            return if (SafeShoppingPolicy.isSvgSuspicious(svgText, fetched.bytes.size)) {
                Log.i(TAG, "SVG sospechoso bloqueado: ${SafeShoppingPolicy.describeForLog(rawUrl)}")
                emptyResponse(403, "Blocked SVG", origin)
            } else {
                WebResourceResponse(
                    "image/svg+xml",
                    "utf-8",
                    200,
                    "OK",
                    buildHeaders(origin, "private, max-age=3600"),
                    ByteArrayInputStream(fetched.bytes)
                )
            }
        }

        // 4. Imagen rasterizada (por Content-Type o por firma de bytes mágicos)
        val looksLikeRaster = SafeShoppingPolicy.isImageContentType(fetched.contentType) ||
            sniffRasterMime(fetched.bytes) != null

        if (looksLikeRaster) {
            val effectiveMime = if (SafeShoppingPolicy.isImageContentType(fetched.contentType)) {
                fetched.contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
            } else {
                sniffRasterMime(fetched.bytes) ?: "image/jpeg"
            }

            val result = BodyCensorEngine.processImage(fetched.bytes, effectiveMime)
            if (result.wasCensored) {
                onCensored()
            }
            writeToCache(cacheKey, result.bytes, result.mimeType)
            return WebResourceResponse(
                result.mimeType,
                null,
                200,
                "OK",
                buildHeaders(origin, "private, max-age=3600"),
                ByteArrayInputStream(result.bytes)
            )
        }

        // 5. No era imagen (ej. JSON/JS/CSS devuelto desde un host CDN compartido)
        val passthroughMime = fetched.contentType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
        val passthroughCharset = extractCharset(fetched.contentType)
        return WebResourceResponse(
            passthroughMime,
            passthroughCharset,
            200,
            "OK",
            buildHeaders(origin, "private, max-age=300"),
            ByteArrayInputStream(fetched.bytes)
        )
    }

    private class FetchedPayload(
        val bytes: ByteArray,
        val contentType: String
    )

    private fun fetchWithValidatedRedirects(
        store: SafeShoppingStore,
        initialUrl: String,
        userAgent: String,
        referer: String?
    ): FetchedPayload? {
        var currentUrl = initialUrl
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                if (!SafeShoppingPolicy.isResourceAllowed(store, currentUrl)) {
                    return null
                }
                conn?.disconnect()
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("Accept", SAFE_ACCEPT)
                    if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                    if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                    try {
                        val cookie = CookieManager.getInstance().getCookie(currentUrl)
                        if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                    } catch (_: Throwable) {}
                }

                val code = conn.responseCode
                if (code in 301..308 && redirects < MAX_REDIRECTS) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    val nextUrl = try {
                        URL(URL(currentUrl), loc).toString()
                    } catch (_: Exception) {
                        return null
                    }
                    if (!SafeShoppingPolicy.isResourceAllowed(store, nextUrl)) {
                        Log.i(TAG, "Redirección bloqueada: ${SafeShoppingPolicy.describeForLog(nextUrl)}")
                        return null
                    }
                    currentUrl = nextUrl
                    redirects++
                    continue
                }

                if (code != HttpURLConnection.HTTP_OK) {
                    return null
                }

                val contentType = conn.contentType.orEmpty()
                if (SafeShoppingPolicy.isVideoContentType(contentType)) {
                    return FetchedPayload(ByteArray(0), contentType)
                }

                val contentLen = conn.contentLengthLong
                if (contentLen > MAX_IMAGE_BODY_BYTES) {
                    return null
                }

                val baos = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                conn.inputStream.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_IMAGE_BODY_BYTES) {
                            return null
                        }
                        baos.write(buf, 0, read)
                    }
                }
                return FetchedPayload(baos.toByteArray(), contentType)
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Error descargando recurso ${SafeShoppingPolicy.describeForLog(currentUrl)}: ${t.message}")
            return null
        } finally {
            conn?.disconnect()
        }
    }

    private class CachedEntry(val bytes: ByteArray, val mimeType: String)

    private fun readFromCache(key: String): CachedEntry? {
        synchronized(cacheLock) {
            return try {
                val dataFile = File(cacheDir, "$key.bin")
                val metaFile = File(cacheDir, "$key.mime")
                if (!dataFile.isFile || !metaFile.isFile) return null
                val mime = metaFile.readText(Charsets.UTF_8).trim().ifEmpty { "image/jpeg" }
                val bytes = dataFile.readBytes()
                val now = System.currentTimeMillis()
                dataFile.setLastModified(now)
                metaFile.setLastModified(now)
                CachedEntry(bytes, mime)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun writeToCache(key: String, bytes: ByteArray, mimeType: String) {
        if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return
        synchronized(cacheLock) {
            try {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val dataTmp = File(cacheDir, "$key.bin.tmp")
                val dataFile = File(cacheDir, "$key.bin")
                val metaFile = File(cacheDir, "$key.mime")
                dataTmp.writeBytes(bytes)
                if (!dataTmp.renameTo(dataFile)) {
                    dataFile.writeBytes(bytes)
                    dataTmp.delete()
                }
                metaFile.writeText(mimeType, Charsets.UTF_8)
                evictIfOverLimitLocked()
            } catch (_: Throwable) {}
        }
    }

    private fun evictIfOverLimitLocked() {
        val files = cacheDir.listFiles() ?: return
        var total = 0L
        for (f in files) total += f.length()
        if (total <= MAX_CACHE_BYTES) return

        val bins = files.filter { it.name.endsWith(".bin") }.sortedBy { it.lastModified() }
        for (bin in bins) {
            val mime = File(cacheDir, bin.name.removeSuffix(".bin") + ".mime")
            val removed = bin.length() + (if (mime.exists()) mime.length() else 0L)
            bin.delete()
            mime.delete()
            total -= removed
            if (total <= MAX_CACHE_BYTES * 0.8) break
        }
    }

    private fun buildHeaders(origin: String?, cacheControl: String): Map<String, String> {
        val map = LinkedHashMap<String, String>(4)
        map["Cache-Control"] = cacheControl
        if (!origin.isNullOrBlank() && origin != "null") {
            map["Access-Control-Allow-Origin"] = origin
            map["Access-Control-Allow-Credentials"] = "true"
            map["Vary"] = "Origin"
        } else {
            map["Access-Control-Allow-Origin"] = "*"
        }
        return map
    }

    private fun emptyResponse(code: Int, reason: String, origin: String?): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            code,
            reason,
            buildHeaders(origin, "no-store"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun headerIgnoreCase(headers: Map<String, String>, key: String): String? {
        headers[key]?.let { return it }
        for ((k, v) in headers) {
            if (k.equals(key, ignoreCase = true)) return v
        }
        return null
    }

    private fun extractCharset(contentType: String): String? {
        val lower = contentType.lowercase(Locale.ROOT)
        val idx = lower.indexOf("charset=")
        if (idx < 0) return null
        return contentType.substring(idx + 8).substringBefore(';').trim().trim('"').ifEmpty { null }
    }

    private fun sniffRasterMime(bytes: ByteArray): String? {
        if (bytes.size < 12) return null
        // JPEG
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "image/jpeg"
        }
        // PNG
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return "image/png"
        }
        // GIF
        if (bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()) {
            return "image/gif"
        }
        // WebP
        if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        return null
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
