package com.ejemplo.locksuite.mdm

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import androidx.core.content.ContextCompat
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.util.PrefsHelper
import java.io.File

/**
 * Borra videos y GIFs de WhatsApp apenas llegan, vigilando ÚNICAMENTE las carpetas
 * "WhatsApp Video" y "WhatsApp Animated Gifs" (incluidas subcarpetas `Sent` y `Private`).
 * Nunca toca Documentos, Imágenes, Notas de voz ni Audios.
 *
 * Acoplado al switch existente `whatsappMediaBalancedBlocked` (`B.163-B`).
 */
object WhatsAppMediaCleaner {

    private val observersByPath = LinkedHashMap<String, FileObserver>()

    @JvmOverloads
    fun hasAllFilesAccess(context: Context? = null): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }
        } else {
            if (context == null) true
            else try {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** Inicia/actualiza o detiene los observadores según el switch y el permiso de archivos. */
    @Synchronized
    fun sync(context: Context) {
        val enabled = try {
            val mdm = PrefsHelper.getMdmPrefs(context)
            LockSuiteApplication.isStorageUnlocked(context) &&
                !mdm.getBoolean("locksuite_suspended", false) &&
                !mdm.getBoolean("locksuite_purged", false) &&
                mdm.getBoolean(WhatsAppMediaPolicy.PREF_BALANCED, WhatsAppMediaPolicy.DEFAULT_BALANCED)
        } catch (_: Throwable) {
            false
        }
        val on = enabled && hasAllFilesAccess(context)
        if (on) ensureWatchingAndSweep() else stop()
    }

    @Synchronized
    private fun ensureWatchingAndSweep() {
        val folders = WhatsAppMediaPolicy.mediaFolders()
        val currentPaths = HashSet<String>(folders.size)
        for (dir in folders) {
            val path = dir.absolutePath
            currentPaths.add(path)
            sweep(dir)
            if (!observersByPath.containsKey(path)) {
                try {
                    val obs = makeObserver(dir)
                    obs.startWatching()
                    observersByPath[path] = obs
                } catch (_: Throwable) {}
            }
        }
        val stale = observersByPath.keys.filter { it !in currentPaths }
        for (path in stale) {
            try { observersByPath.remove(path)?.stopWatching() } catch (_: Throwable) {}
        }
    }

    @Synchronized
    fun stop() {
        for (o in observersByPath.values) {
            try { o.stopWatching() } catch (_: Throwable) {}
        }
        observersByPath.clear()
    }

    private fun sweep(dir: File) {
        val files = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
        for (f in files) {
            if (f.isDirectory && (f.name.equals("Sent", true) || f.name.equals("Private", true))) {
                val subFiles = try { f.listFiles() } catch (_: Throwable) { null } ?: continue
                for (sf in subFiles) deleteIfVideoGif(sf)
            } else {
                deleteIfVideoGif(f)
            }
        }
    }

    private fun deleteIfVideoGif(f: File) {
        try {
            if (!f.isFile) return
            if (WhatsAppMediaPolicy.isVideoOrGifFileName(f.name)) f.delete()
        } catch (_: Throwable) {}
    }

    private fun makeObserver(dir: File): FileObserver {
        val mask = FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    val target = File(dir, path)
                    if (target.isDirectory) sweep(target) else deleteIfVideoGif(target)
                }
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null) return
                    val target = File(dir, path)
                    if (target.isDirectory) sweep(target) else deleteIfVideoGif(target)
                }
            }
        }
    }
}
