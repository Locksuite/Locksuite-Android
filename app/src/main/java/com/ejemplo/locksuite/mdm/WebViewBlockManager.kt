package com.ejemplo.locksuite.mdm

import android.content.Context

object WebViewBlockManager {

    private const val PREFS_NAME = "webview_block_prefs"
    private const val KEY_PREFIX = "wv_block_"
    private const val KEY_APP_MODE_PREFIX = "wv_iab_mode_"

    val DEFAULT_PROFILE_BLOCKED_PACKAGES: Set<String>
        get() = WebViewPolicy.DEFAULT_PROFILE_BLOCKED_PACKAGES

    @Volatile private var cachedBlockedSet: Set<String>? = null
    @Volatile private var cachedAppModes: Map<String, String>? = null

    fun setBlocked(context: Context, packageName: String, blocked: Boolean): Boolean {
        prefs(context).edit().putBoolean(KEY_PREFIX + packageName, blocked).apply()
        synchronized(this) { cachedBlockedSet = null } // Invalida caché
        if (blocked) {
            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(context)
        }
        return true
    }

    fun isBlocked(context: Context, packageName: String): Boolean {
        return getBlockedSet(context).contains(packageName)
    }

    fun setAppMode(context: Context, packageName: String, mode: String): Boolean {
        val normalized = EmbeddedBrowserDetector.normalizeAppModeOrNull(mode) ?: return false
        val edit = prefs(context).edit()
        if (normalized == EmbeddedBrowserDetector.APP_MODE_INHERIT) {
            edit.remove(KEY_APP_MODE_PREFIX + packageName)
        } else {
            edit.putString(KEY_APP_MODE_PREFIX + packageName, normalized)
        }
        edit.apply()
        synchronized(this) { cachedAppModes = null }
        return true
    }

    fun getAppMode(context: Context, packageName: String): String {
        return getAppModesMap(context)[packageName] ?: EmbeddedBrowserDetector.APP_MODE_INHERIT
    }

    fun getAllAppModes(context: Context): Map<String, String> {
        return getAppModesMap(context)
    }

    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
        synchronized(this) {
            cachedBlockedSet = null
            cachedAppModes = null
        }
    }

    fun getBlockedPackages(context: Context): Set<String> {
        return getBlockedSet(context)
    }

    private fun getBlockedSet(context: Context): Set<String> {
        cachedBlockedSet?.let { return it }
        synchronized(this) {
            cachedBlockedSet?.let { return it }
            val fresh = prefs(context).all
                .filterKeys { it.startsWith(KEY_PREFIX) }
                .filterValues { it == true }
                .keys.map { it.removePrefix(KEY_PREFIX) }
                .toSet()
            cachedBlockedSet = fresh
            return fresh
        }
    }

    private fun getAppModesMap(context: Context): Map<String, String> {
        cachedAppModes?.let { return it }
        synchronized(this) {
            cachedAppModes?.let { return it }
            val fresh = LinkedHashMap<String, String>()
            for ((key, value) in prefs(context).all) {
                if (!key.startsWith(KEY_APP_MODE_PREFIX)) continue
                val pkg = key.removePrefix(KEY_APP_MODE_PREFIX)
                val normalized = EmbeddedBrowserDetector.normalizeAppModeOrNull(value as? String)
                if (pkg.isNotBlank() && normalized != null && normalized != EmbeddedBrowserDetector.APP_MODE_INHERIT) {
                    fresh[pkg] = normalized
                }
            }
            cachedAppModes = fresh
            return fresh
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
