package com.ejemplo.locksuite.mdm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Historial local de respaldos del catálogo de lista blanca por dispositivo.
 * Guarda el texto `lockfox-dominios-v1` en `filesDir/whitelist_backups/` junto con un
 * índice JSON de metadatos. Las copias no favoritas expiran automáticamente a los 30 días.
 */
class WhitelistBackupStore(context: Context) {

    companion object {
        const val BACKUP_TTL_MS = 30L * 24 * 60 * 60 * 1000L
        private const val DIR_NAME = "whitelist_backups"
        private const val INDEX_FILE = "index.json"
        private val storeLock = Any()
        private val SAFE_ID_RE = Regex("^[A-Za-z0-9_-]{1,80}$")

        /**
         * El motivo de una copia, dicho para una persona. Internamente son códigos
         * (`toggle_com.waze`, `import_txt_docx`), y así se veían en la lista de respaldos: no se
         * podía saber cuál restaurar (30/12/2026, B.173).
         *
         * @param labelOf nombre visible de un paquete, o `null` si no se conoce.
         */
        fun describeReason(reason: String, labelOf: (String) -> String? = { null }): String {
            fun app(prefix: String): String {
                val pkg = reason.removePrefix(prefix)
                return labelOf(pkg)?.takeIf { it.isNotBlank() } ?: pkg
            }
            return when {
                reason == "manual" -> "Copia hecha a mano"
                reason == "manual_edit" || reason.isBlank() -> "Antes de un cambio"
                reason == "reset_default" -> "Antes de volver al catálogo de fábrica"
                reason == "remote_sync" -> "Antes de un cambio hecho desde el panel web"
                reason == "import_txt_docx" -> "Antes de importar un archivo"
                reason == "import_global_allow" -> "Antes de reemplazar los permitidos del celular"
                reason == "import_global_block" -> "Antes de reemplazar los prohibidos del celular"
                reason == "add_global_allow" || reason == "audit_global_allow" -> "Antes de permitir dominios"
                reason == "add_global_block" || reason == "audit_global_block" -> "Antes de prohibir dominios"
                reason == "remove_global_allow" -> "Antes de quitar un permitido"
                reason == "remove_global_block" -> "Antes de quitar un prohibido"
                reason.startsWith("toggle_") -> "Antes de encender o apagar ${app("toggle_")}"
                reason.startsWith("edit_app_") -> "Antes de editar ${app("edit_app_")}"
                reason.startsWith("delete_app_") -> "Antes de quitar ${app("delete_app_")}"
                reason.startsWith("audit_add_") -> "Antes de agregar un dominio a ${app("audit_add_")}"
                reason.startsWith("restore_") -> "Antes de restaurar otra copia"
                else -> reason
            }
        }
    }

    data class BackupMeta(
        val id: String,
        val createdAt: Long,
        val reason: String,
        val note: String,
        val favorite: Boolean,
        val appCount: Int,
        val appAllow: Int,
        val appBlock: Int,
        val globalAllow: Int,
        val globalBlock: Int
    )

    private val dir = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }
    private val indexFile = File(dir, INDEX_FILE)

    private fun safeBackupFile(id: String): File? {
        if (!SAFE_ID_RE.matches(id)) return null
        return try {
            val dirCanon = dir.canonicalPath + File.separator
            val f = File(dir, "$id.txt")
            if (f.canonicalPath.startsWith(dirCanon)) f else null
        } catch (_: Exception) {
            null
        }
    }

    private fun writeFileAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun pruneExpired(nowMs: Long = System.currentTimeMillis()): Int = synchronized(storeLock) {
        val all = readIndex()
        val kept = mutableListOf<BackupMeta>()
        var removed = 0
        for (m in all) {
            if (!m.favorite && m.createdAt > 0L && (nowMs - m.createdAt) >= BACKUP_TTL_MS) {
                safeBackupFile(m.id)?.delete()
                removed++
            } else {
                kept.add(m)
            }
        }
        if (removed > 0) writeIndex(kept)
        removed
    }

    fun saveSnapshot(
        catalog: WhitelistCatalogIo.DeviceWhitelistCatalog,
        reason: String,
        note: String = "",
        favorite: Boolean = false,
        deviceLabel: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): BackupMeta = synchronized(storeLock) {
        pruneExpired(nowMs)
        val id = "${nowMs}_${UUID.randomUUID().toString().take(8)}"
        val st = WhitelistCatalogIo.stats(catalog)
        val text = WhitelistCatalogIo.formatCatalogText(
            catalog = catalog,
            deviceLabel = deviceLabel,
            reason = reason,
            note = note,
            nowMs = nowMs
        )
        val target = safeBackupFile(id) ?: throw IllegalArgumentException("Invalid backup id")
        writeFileAtomic(target, text)
        val meta = BackupMeta(
            id = id,
            createdAt = nowMs,
            reason = reason,
            note = note,
            favorite = favorite,
            appCount = st.appCount,
            appAllow = st.appAllow,
            appBlock = st.appBlock,
            globalAllow = st.globalAllow,
            globalBlock = st.globalBlock
        )
        val list = readIndex().toMutableList()
        list.add(0, meta)
        writeIndex(list)
        meta
    }

    fun list(nowMs: Long = System.currentTimeMillis()): List<BackupMeta> = synchronized(storeLock) {
        pruneExpired(nowMs)
        readIndex().sortedByDescending { it.createdAt }
    }

    fun readText(id: String): String? = synchronized(storeLock) {
        val f = safeBackupFile(id) ?: return@synchronized null
        if (f.exists()) f.readText(Charsets.UTF_8) else null
    }

    fun setFavorite(id: String, favorite: Boolean): Boolean = synchronized(storeLock) {
        if (safeBackupFile(id) == null) return@synchronized false
        val list = readIndex().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        list[idx] = list[idx].copy(favorite = favorite)
        writeIndex(list)
        true
    }

    fun setNote(id: String, note: String): Boolean = synchronized(storeLock) {
        if (safeBackupFile(id) == null) return@synchronized false
        val list = readIndex().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        list[idx] = list[idx].copy(note = note.trim())
        writeIndex(list)
        true
    }

    fun delete(id: String): Boolean = synchronized(storeLock) {
        val f = safeBackupFile(id) ?: return@synchronized false
        val list = readIndex().toMutableList()
        val removed = list.removeAll { it.id == id }
        f.delete()
        if (removed) writeIndex(list)
        removed
    }

    private fun readIndex(): List<BackupMeta> {
        if (!indexFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            val out = mutableListOf<BackupMeta>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                out.add(
                    BackupMeta(
                        id = id,
                        createdAt = o.optLong("createdAt", 0L),
                        reason = o.optString("reason", ""),
                        note = o.optString("note", ""),
                        favorite = o.optBoolean("favorite", false),
                        appCount = o.optInt("appCount", 0),
                        appAllow = o.optInt("appAllow", 0),
                        appBlock = o.optInt("appBlock", 0),
                        globalAllow = o.optInt("globalAllow", 0),
                        globalBlock = o.optInt("globalBlock", 0)
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeIndex(list: List<BackupMeta>) {
        val arr = JSONArray()
        for (m in list) {
            val o = JSONObject()
            o.put("id", m.id)
            o.put("createdAt", m.createdAt)
            o.put("reason", m.reason)
            o.put("note", m.note)
            o.put("favorite", m.favorite)
            o.put("appCount", m.appCount)
            o.put("appAllow", m.appAllow)
            o.put("appBlock", m.appBlock)
            o.put("globalAllow", m.globalAllow)
            o.put("globalBlock", m.globalBlock)
            arr.put(o)
        }
        writeFileAtomic(indexFile, arr.toString())
    }
}
