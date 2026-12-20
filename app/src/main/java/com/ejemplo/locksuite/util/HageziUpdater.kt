package com.ejemplo.locksuite.util

import android.content.Context
import android.util.Log
import com.ejemplo.locksuite.mdm.HageziListsPolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Descarga y verifica (SHA-256 de `.txt.gz` y `.txt`) las listas DNS HaGeZi
 * publicadas en `ota.locksuite.download/hagezi/` sin recompilar el APK (B.162).
 */
object HageziUpdater {

    private const val TAG = "HageziUpdater"
    private const val DIR_NAME = "hagezi"
    private val syncing = AtomicBoolean(false)

    data class SyncResult(
        val ok: Boolean,
        val updatedLists: Int = 0,
        val skipped: Boolean = false,
        val error: String? = null
    )

    fun listsDir(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME)

    fun localListFile(context: Context, listId: String): File = File(listsDir(context), "$listId.txt")

    fun syncAsync(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        val t = Thread({
            try {
                syncIfDue(appCtx, force = force)
            } catch (e: Throwable) {
                Log.w(TAG, "syncAsync falló: ${e.message}")
            }
        }, "LockSuite-HageziSync")
        t.isDaemon = true
        t.start()
    }

    fun syncIfDue(context: Context, force: Boolean = false): SyncResult {
        val appCtx = context.applicationContext
        if (com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
            return SyncResult(ok = true, skipped = true)
        }
        val pm = PolicyManager(appCtx)
        if (pm.isLockSuiteSuspended()) {
            return SyncResult(ok = true, skipped = true)
        }
        val activeIds = HageziListsPolicy.activeListIds(
            adBlocking = pm.isAdBlockingEnabled(),
            dohBypass = pm.isHageziDohBypassBlocked(),
            nsfw = pm.isHageziNsfwBlocked(),
            gamblingFake = pm.isHageziGamblingFakeBlocked()
        )
        if (activeIds.isEmpty()) {
            return SyncResult(ok = true, skipped = true)
        }

        val prefs = PrefsHelper.getMdmPrefs(appCtx)
        val now = System.currentTimeMillis()
        val hasMissingLocalFile = activeIds.any { !localListFile(appCtx, it).exists() }
        if (!force && !hasMissingLocalFile) {
            val lastSync = prefs.getLong(HageziListsPolicy.PREF_LAST_SYNC_AT, 0L)
            if (!HageziListsPolicy.isSyncDue(lastSync, now)) {
                return SyncResult(ok = true, skipped = true)
            }
        }
        if (!force) {
            val lastFailed = prefs.getLong(HageziListsPolicy.PREF_LAST_FAILED_AT, 0L)
            if (HageziListsPolicy.isInErrorCooldown(lastFailed, now)) {
                return SyncResult(ok = true, skipped = true)
            }
        }

        if (!syncing.compareAndSet(false, true)) {
            return SyncResult(ok = true, skipped = true)
        }

        try {
            val dir = listsDir(appCtx)
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("No se pudo crear el directorio ${dir.absolutePath}")
            }

            val manifest = fetchManifest()
                ?: throw IOException("No se pudo obtener un manifiesto HaGeZi válido")

            var updated = 0
            val editor = prefs.edit()
            for (id in activeIds) {
                val entry = manifest.lists[id] ?: continue
                val destFile = localListFile(appCtx, id)
                val savedSha = prefs.getString(HageziListsPolicy.PREF_SHA_PREFIX + id, "") ?: ""
                if (!force && destFile.exists() && destFile.length() > 0L && savedSha.equals(entry.sha256, ignoreCase = true)) {
                    continue
                }
                downloadAndVerifyList(dir, entry)
                editor.putString(HageziListsPolicy.PREF_SHA_PREFIX + id, entry.sha256)
                updated++
                Log.i(TAG, "Lista HaGeZi actualizada: $id (${entry.domains} dominios)")
            }

            editor
                .putLong(HageziListsPolicy.PREF_LAST_SYNC_AT, System.currentTimeMillis())
                .putLong(HageziListsPolicy.PREF_LAST_FAILED_AT, 0L)
                .remove(HageziListsPolicy.PREF_LAST_ERROR)
                .apply()

            if (updated > 0 || hasMissingLocalFile) {
                AdBlocker.reloadAsync(appCtx)
            }
            return SyncResult(ok = true, updatedLists = updated)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            prefs.edit()
                .putLong(HageziListsPolicy.PREF_LAST_FAILED_AT, System.currentTimeMillis())
                .putString(HageziListsPolicy.PREF_LAST_ERROR, msg.take(200))
                .apply()
            Log.w(TAG, "Error sincronizando listas HaGeZi: $msg")
            return SyncResult(ok = false, error = msg)
        } finally {
            syncing.set(false)
        }
    }

    private fun fetchManifest(): HageziListsPolicy.Manifest? {
        for (baseUrl in HageziListsPolicy.MANIFEST_URLS) {
            val url = "$baseUrl?t=${System.currentTimeMillis()}"
            var conn: HttpURLConnection? = null
            try {
                conn = openHttps(url, connectTimeoutMs = 10_000, readTimeoutMs = 15_000)
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IOException("HTTP ${conn.responseCode} en $baseUrl")
                }
                val raw = conn.inputStream.use { input ->
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > HageziListsPolicy.MAX_MANIFEST_BYTES) {
                            throw IOException("Manifiesto HaGeZi excede tamaño máximo")
                        }
                        baos.write(buf, 0, read)
                    }
                    baos.toString(Charsets.UTF_8.name())
                }
                HageziListsPolicy.parseManifest(raw)?.let { return it }
            } catch (e: Exception) {
                Log.w(TAG, "Fallo manifiesto $baseUrl: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun downloadAndVerifyList(dir: File, entry: HageziListsPolicy.ListEntry) {
        val gzTmp = File(dir, "${entry.id}.txt.gz.tmp")
        val txtTmp = File(dir, "${entry.id}.txt.tmp")
        val finalFile = File(dir, "${entry.id}.txt")
        var conn: HttpURLConnection? = null
        try {
            conn = openHttps(entry.url, connectTimeoutMs = 15_000, readTimeoutMs = 45_000)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${conn.responseCode} al bajar ${entry.id}")
            }
            conn.inputStream.use { input ->
                FileOutputStream(gzTmp, false).use { out ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > HageziListsPolicy.MAX_GZ_BYTES) {
                            throw IOException("Archivo ${entry.id}.txt.gz excede tamaño máximo")
                        }
                        out.write(buf, 0, read)
                    }
                }
            }

            val actualGzSha = ApkChecksum.sha256Of(gzTmp)
            if (actualGzSha == null || !actualGzSha.equals(entry.gzSha256, ignoreCase = true)) {
                throw IOException("SHA-256 gzip inválido para ${entry.id}")
            }

            GZIPInputStream(FileInputStream(gzTmp)).use { gzipIn ->
                FileOutputStream(txtTmp, false).use { out ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val read = gzipIn.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > HageziListsPolicy.MAX_TXT_BYTES) {
                            throw IOException("Archivo ${entry.id}.txt descomprimido excede tamaño máximo")
                        }
                        out.write(buf, 0, read)
                    }
                }
            }

            val actualTxtSha = ApkChecksum.sha256Of(txtTmp)
            if (actualTxtSha == null || !actualTxtSha.equals(entry.sha256, ignoreCase = true)) {
                throw IOException("SHA-256 de texto inválido para ${entry.id}")
            }

            if (finalFile.exists() && !txtTmp.renameTo(finalFile)) {
                txtTmp.copyTo(finalFile, overwrite = true)
                txtTmp.delete()
            } else if (!finalFile.exists() && !txtTmp.renameTo(finalFile)) {
                txtTmp.copyTo(finalFile, overwrite = true)
                txtTmp.delete()
            }
        } finally {
            conn?.disconnect()
            if (gzTmp.exists()) gzTmp.delete()
            if (txtTmp.exists()) txtTmp.delete()
        }
    }

    private fun openHttps(
        initialUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): HttpURLConnection {
        if (!initialUrl.startsWith("https://", ignoreCase = true)) {
            throw IOException("Solo HTTPS permitido para listas HaGeZi")
        }
        val conn = URL(initialUrl).openConnection() as HttpURLConnection
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", "LockSuite-HaGeZi/1.0")
        conn.setRequestProperty("Accept-Encoding", "identity")
        conn.connect()
        return conn
    }
}
