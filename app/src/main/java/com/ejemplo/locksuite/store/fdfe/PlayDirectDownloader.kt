package com.ejemplo.locksuite.store.fdfe

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.ejemplo.locksuite.util.UpdateFlowManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/**
 * Descargador multi-archivo en streaming directo desde el CDN de Google Play (`gvt1.com` / etc.).
 *
 * Seguridad y resiliencia:
 *   - Whitelist estricto [PlayDirectUrlPolicy] en la URL inicial y en cada redirección `Location`.
 *   - Envía `Cookie` (`downloadAuthCookie`) solo a hosts del whitelist de Google CDN.
 *   - Envía el `User-Agent` exacto devuelto por el Dispenser.
 *   - Verifica SHA-256 (o SHA-1 si es el único hash entregado por Play) antes de aprobar cada archivo;
 *     falla cerrado si no viene ningún hash.
 *   - Reanudación `Range` para descargas no comprimidas, `GZIPInputStream` para `compressedDownloadUrl`.
 *   - `WakeLock` + `WifiLock` + cancelación cooperativa con cierre inmediato del socket.
 */
object PlayDirectDownloader {

    private const val TAG = "PlayDirectDownloader"
    private const val DIR_NAME = "play_direct"
    private const val MAX_TOTAL_BYTES = 800L * 1024L * 1024L
    private const val MAX_REDIRECTS = 7
    private const val MAX_RETRIES = 4
    private const val STALE_MAX_AGE_MS = 6L * 60L * 60L * 1000L

    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()

    sealed class DownloadResult {
        data class Ok(val workDir: File, val files: List<Pair<String, File>>) : DownloadResult()
        object Cancelled : DownloadResult()
        data class NoSpace(val reason: String) : DownloadResult()
        data class Failed(val reason: String) : DownloadResult()
    }

    fun abortActiveDownload(packageName: String) {
        val conn = activeConnections.remove(packageName) ?: return
        try {
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    fun cleanupStaleDirs(cacheDir: File) {
        try {
            val base = File(cacheDir, DIR_NAME)
            if (!base.exists()) return
            val cutoff = System.currentTimeMillis() - STALE_MAX_AGE_MS
            base.listFiles()?.forEach { child ->
                if (child.isDirectory && child.lastModified() < cutoff) {
                    child.deleteRecursively()
                }
            }
        } catch (_: Exception) {
        }
    }

    fun downloadParts(
        context: Context,
        packageName: String,
        delivery: FdfeDeliveryResult,
        userAgent: String,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ): DownloadResult {
        val parts = delivery.allParts()
        if (parts.isEmpty()) return DownloadResult.Failed("Google Play no devolvió archivos APK.")

        for (p in parts) {
            val url = p.effectiveUrl()
            if (PlayDirectUrlPolicy.validateDownloadUrl(url) == null) {
                return DownloadResult.Failed("URL de descarga no permitida para ${p.name}.")
            }
            if (!p.hasValidHash()) {
                return DownloadResult.Failed("Google Play no entregó firma de integridad para ${p.name}.")
            }
        }

        val totalEstimated = delivery.totalSizeBytes()
        if (totalEstimated > MAX_TOTAL_BYTES) {
            return DownloadResult.Failed("El paquete excede el tamaño máximo permitido (800 MB).")
        }
        val neededMb = maxOf(350L, ((totalEstimated * 22L) / 10L) / (1024L * 1024L) + 150L)
        val freeMb = UpdateFlowManager.freeSpaceMb(context)
        if (freeMb in 0L until neededMb) {
            return DownloadResult.NoSpace(
                "Espacio insuficiente: quedan $freeMb MB libres y hacen falta ~$neededMb MB."
            )
        }

        cleanupStaleDirs(context.cacheDir)
        val safePkg = packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val workDir = File(File(context.cacheDir, DIR_NAME), "${safePkg}_${System.currentTimeMillis()}")
        if (!workDir.mkdirs() && !workDir.exists()) {
            return DownloadResult.Failed("No se pudo crear carpeta temporal de descarga.")
        }

        val appCtx = context.applicationContext
        val wakeLock = try {
            (appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LockSuite:PlayDirectDl")
        } catch (_: Throwable) {
            null
        }
        val wifiLock = try {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            (appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createWifiLock(mode, "LockSuite:PlayDirectWifi")
        } catch (_: Throwable) {
            null
        }

        try { wakeLock?.acquire(15L * 60L * 1000L) } catch (_: Throwable) {}
        try { wifiLock?.acquire() } catch (_: Throwable) {}

        val downloadedFiles = ArrayList<Pair<String, File>>(parts.size)
        val cookieHeader = delivery.cookieHeaderValue()
        val aggregateTotal = totalEstimated.coerceAtLeast(1L)
        var bytesDoneBeforePart = 0L
        var lastPct = -1

        fun reportPct(currentPartBytes: Long) {
            val done = (bytesDoneBeforePart + currentPartBytes).coerceAtLeast(0L)
            val pct = if (totalEstimated > 0L) ((done * 99L) / aggregateTotal).toInt().coerceIn(0, 99) else 0
            if (pct != lastPct) {
                lastPct = pct
                onProgress(pct)
            }
        }

        try {
            for ((idx, part) in parts.withIndex()) {
                if (isCancelled()) {
                    workDir.deleteRecursively()
                    return DownloadResult.Cancelled
                }
                val cleanName = part.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "part_$idx.apk" }
                val destFile = File(workDir, "${String.format(Locale.ROOT, "%02d", idx)}_$cleanName")
                val err = downloadSinglePart(
                    packageName = packageName,
                    part = part,
                    destFile = destFile,
                    userAgent = userAgent,
                    cookieHeader = cookieHeader,
                    isCancelled = isCancelled,
                    onBytes = { reportPct(it) }
                )
                if (err != null) {
                    workDir.deleteRecursively()
                    return if (isCancelled() || err == "CANCELLED") {
                        DownloadResult.Cancelled
                    } else {
                        DownloadResult.Failed(err)
                    }
                }
                val actualLen = destFile.length()
                bytesDoneBeforePart += if (part.effectiveSizeBytes() > 0L) part.effectiveSizeBytes() else actualLen
                downloadedFiles.add(part.name to destFile)
            }
            onProgress(99)
            return DownloadResult.Ok(workDir, downloadedFiles)
        } finally {
            activeConnections.remove(packageName)
            try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Throwable) {}
            try { if (wifiLock?.isHeld == true) wifiLock.release() } catch (_: Throwable) {}
        }
    }

    private fun downloadSinglePart(
        packageName: String,
        part: FdfeApkPart,
        destFile: File,
        userAgent: String,
        cookieHeader: String,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): String? {
        val url = part.effectiveUrl()
        val isGzipped = part.isGzipped()

        for (attempt in 1..MAX_RETRIES) {
            if (isCancelled()) return "CANCELLED"
            if (attempt > 1) {
                val delayMs = 800L * attempt
                val end = System.currentTimeMillis() + delayMs
                while (System.currentTimeMillis() < end) {
                    if (isCancelled()) return "CANCELLED"
                    try { Thread.sleep(100L) } catch (_: InterruptedException) { return "CANCELLED" }
                }
            }

            if (isGzipped && destFile.exists()) {
                destFile.delete()
            }
            var offset = if (!isGzipped && destFile.exists()) destFile.length().coerceAtLeast(0L) else 0L
            val extraHeaders = LinkedHashMap<String, String>()
            if (offset > 0L) extraHeaders["Range"] = "bytes=$offset-"

            var conn: HttpURLConnection? = null
            try {
                conn = openGoogleCdnConnection(url, userAgent, cookieHeader, extraHeaders, packageName, isCancelled)
                val code = conn.responseCode
                if (code == 416) {
                    if (verifyIntegrity(destFile, part)) return null
                    destFile.delete()
                    continue
                }
                if (code in listOf(400, 401, 403, 404, 410)) {
                    return "Google CDN respondió HTTP $code para ${part.name}."
                }
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    Log.w(TAG, "HTTP $code en intento $attempt para ${part.name}")
                    continue
                }

                val append = !isGzipped && code == HttpURLConnection.HTTP_PARTIAL && offset > 0L
                if (!append) offset = 0L

                val rawIn = conn.inputStream
                val input = if (isGzipped) GZIPInputStream(rawIn) else rawIn
                input.use { stream ->
                    FileOutputStream(destFile, append).use { out ->
                        val buf = ByteArray(65536)
                        var read: Int
                        while (stream.read(buf).also { read = it } != -1) {
                            if (isCancelled()) return "CANCELLED"
                            offset += read
                            if (offset > MAX_TOTAL_BYTES) {
                                return "El archivo ${part.name} excede el tamaño máximo permitido."
                            }
                            out.write(buf, 0, read)
                            onBytes(offset)
                        }
                        out.flush()
                    }
                }

                if (!verifyIntegrity(destFile, part)) {
                    destFile.delete()
                    return "La verificación de integridad falló para ${part.name}."
                }
                return null
            } catch (e: IOException) {
                if (isCancelled()) return "CANCELLED"
                Log.w(TAG, "Reintento $attempt/$MAX_RETRIES (${part.name}): ${e.message}")
                if (attempt == MAX_RETRIES) return e.message ?: "Error descargando ${part.name}."
            } finally {
                if (conn != null) {
                    activeConnections.remove(packageName, conn)
                    try { conn.disconnect() } catch (_: Exception) {}
                }
            }
        }
        return "No se pudo completar la descarga de ${part.name}."
    }

    private fun openGoogleCdnConnection(
        initialUrl: String,
        userAgent: String,
        cookieHeader: String,
        extraHeaders: Map<String, String>,
        trackingKey: String,
        isCancelled: () -> Boolean
    ): HttpURLConnection {
        var currentUrl = PlayDirectUrlPolicy.validateDownloadUrl(initialUrl)
            ?: throw IOException("Host no permitido en URL de Google Play.")
        for (hop in 0 until MAX_REDIRECTS) {
            if (isCancelled()) throw IOException("CANCELLED")
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (cookieHeader.isNotBlank() && PlayDirectUrlPolicy.isCookieSafeHost(currentUrl)) {
                conn.setRequestProperty("Cookie", cookieHeader)
            }
            extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            activeConnections[trackingKey] = conn
            if (isCancelled()) {
                activeConnections.remove(trackingKey, conn)
                conn.disconnect()
                throw IOException("CANCELLED")
            }
            conn.connect()
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                activeConnections.remove(trackingKey, conn)
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Redirección sin cabecera Location.")
                val nextUrl = URL(URL(currentUrl), loc).toString()
                currentUrl = PlayDirectUrlPolicy.validateDownloadUrl(nextUrl)
                    ?: throw IOException("Redirección hacia host no permitido.")
                continue
            }
            return conn
        }
        throw IOException("Demasiadas redirecciones descargando desde Google Play.")
    }

    private fun verifyIntegrity(file: File, part: FdfeApkPart): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        val expectedSha256 = part.sha256Hex.lowercase(Locale.ROOT)
        val expectedSha1 = part.sha1Hex.lowercase(Locale.ROOT)
        val (algo, expected) = when {
            expectedSha256.length == 64 -> "SHA-256" to expectedSha256
            expectedSha1.length == 40 -> "SHA-1" to expectedSha1
            else -> return false
        }
        return try {
            val md = MessageDigest.getInstance(algo)
            FileInputStream(file).use { fis ->
                val buf = ByteArray(65536)
                var n: Int
                while (fis.read(buf).also { n = it } != -1) {
                    md.update(buf, 0, n)
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            actual.equals(expected, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }
}
