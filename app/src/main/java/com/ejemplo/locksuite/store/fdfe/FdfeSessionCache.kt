package com.ejemplo.locksuite.store.fdfe

import android.content.Context
import org.json.JSONObject

/**
 * Caché local persistente para la sesión temporal FDFE y para metadatos `/fdfe/bulkDetails`.
 */
object FdfeSessionCache {

    private const val PREFS_NAME = "locksuite_fdfe_session_v1"
    private const val KEY_SESSION_JSON = "session_json"
    private const val KEY_PROFILE_FP = "profile_fp"
    private const val KEY_BULK_CACHE_JSON = "bulk_cache_v1"
    private const val BULK_CACHE_TTL_MS = 2L * 60L * 60L * 1000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSession(context: Context, profile: FdfeDeviceProfile, nowMs: Long = System.currentTimeMillis()): FdfeSession? {
        return try {
            val p = prefs(context)
            val savedFp = p.getString(KEY_PROFILE_FP, null) ?: return null
            if (savedFp != profile.profileFingerprint()) return null
            val raw = p.getString(KEY_SESSION_JSON, null) ?: return null
            val o = JSONObject(raw)
            val s = FdfeSession(
                authToken = o.optString("authToken"),
                gsfId = o.optString("gsfId"),
                consistencyToken = o.optString("consistencyToken"),
                deviceConfigToken = o.optString("deviceConfigToken"),
                dfeCookie = o.optString("dfeCookie"),
                userAgent = o.optString("userAgent"),
                locale = o.optString("locale", "es-AR"),
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                accountSlot = o.optString("accountSlot")
            )
            if (s.isValid(nowMs)) s else null
        } catch (_: Exception) {
            null
        }
    }

    fun saveSession(context: Context, profile: FdfeDeviceProfile, session: FdfeSession) {
        try {
            val o = JSONObject().apply {
                put("authToken", session.authToken)
                put("gsfId", session.gsfId)
                put("consistencyToken", session.consistencyToken)
                put("deviceConfigToken", session.deviceConfigToken)
                put("dfeCookie", session.dfeCookie)
                put("userAgent", session.userAgent)
                put("locale", session.locale)
                put("expiresAtMs", session.expiresAtMs)
                put("accountSlot", session.accountSlot)
            }
            prefs(context).edit()
                .putString(KEY_PROFILE_FP, profile.profileFingerprint())
                .putString(KEY_SESSION_JSON, o.toString())
                .apply()
        } catch (_: Exception) {
        }
    }

    fun clearSession(context: Context) {
        try {
            prefs(context).edit()
                .remove(KEY_SESSION_JSON)
                .remove(KEY_PROFILE_FP)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun loadBulkDetails(context: Context, nowMs: Long = System.currentTimeMillis()): Map<String, FdfeAppDetails> {
        return try {
            val raw = prefs(context).getString(KEY_BULK_CACHE_JSON, null) ?: return emptyMap()
            val root = JSONObject(raw)
            val out = LinkedHashMap<String, FdfeAppDetails>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val o = root.optJSONObject(pkg) ?: continue
                val at = o.optLong("at", 0L)
                if (nowMs - at > BULK_CACHE_TTL_MS) continue
                out[pkg] = FdfeAppDetails(
                    packageName = pkg,
                    title = o.optString("title", pkg),
                    versionCode = o.optLong("vc", 0L),
                    versionName = o.optString("vn", ""),
                    downloadSizeBytes = o.optLong("sz", 0L),
                    isFree = o.optBoolean("free", true),
                    offerType = o.optInt("ot", 1)
                )
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun saveBulkDetails(
        context: Context,
        items: Map<String, FdfeAppDetails>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (items.isEmpty()) return
        try {
            val existingRaw = prefs(context).getString(KEY_BULK_CACHE_JSON, null)
            val root = if (!existingRaw.isNullOrBlank()) JSONObject(existingRaw) else JSONObject()
            for ((pkg, d) in items) {
                if (d.versionCode <= 0L) continue
                root.put(
                    pkg,
                    JSONObject().apply {
                        put("title", d.title)
                        put("vc", d.versionCode)
                        put("vn", d.versionName)
                        put("sz", d.downloadSizeBytes)
                        put("free", d.isFree)
                        put("ot", d.offerType)
                        put("at", nowMs)
                    }
                )
            }
            // Limpiar entradas vencidas para mantener SharedPreferences compacto
            val stale = ArrayList<String>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = root.optJSONObject(k)
                if (o == null || nowMs - o.optLong("at", 0L) > BULK_CACHE_TTL_MS * 3L) {
                    stale.add(k)
                }
            }
            stale.forEach { root.remove(it) }
            prefs(context).edit().putString(KEY_BULK_CACHE_JSON, root.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun bulkCacheFresh(context: Context, maxAgeMs: Long = 15L * 60_000L, nowMs: Long = System.currentTimeMillis()): Boolean {
        return try {
            val raw = prefs(context).getString(KEY_BULK_CACHE_JSON, null) ?: return false
            val root = JSONObject(raw)
            var newest = 0L
            val keys = root.keys()
            while (keys.hasNext()) {
                val at = root.optJSONObject(keys.next())?.optLong("at", 0L) ?: 0L
                if (at > newest) newest = at
            }
            newest > 0L && (nowMs - newest) < maxAgeMs
        } catch (_: Exception) {
            false
        }
    }
}
