package com.ejemplo.locksuite.mdm

/**
 * Pure policy for deciding where app downloads come from in LockSuite Store
 * (global default + per-app overrides). Zero Android dependencies.
 */
object PlayStoreDownloadSourcePolicy {

    const val PREF_GLOBAL_SOURCE = "store_download_source_global"
    const val PREF_APP_OVERRIDES = "store_download_source_per_app"

    enum class GlobalSource(val key: String) {
        SERVERS_FIRST("servers_first"),
        PLAY_SURGICAL("play_surgical");

        companion object {
            fun fromKey(raw: String?): GlobalSource =
                entries.firstOrNull { it.key == raw } ?: SERVERS_FIRST
        }
    }

    enum class AppSourceOverride(val key: String) {
        INHERIT("inherit"),
        SERVERS_FIRST("servers_first"),
        PLAY_SURGICAL("play_surgical");

        companion object {
            fun fromKey(raw: String?): AppSourceOverride =
                entries.firstOrNull { it.key == raw } ?: INHERIT
        }
    }

    enum class EffectiveSource {
        SERVERS_FIRST,
        PLAY_SURGICAL
    }

    fun resolveEffectiveSource(
        global: GlobalSource,
        appOverride: AppSourceOverride = AppSourceOverride.INHERIT
    ): EffectiveSource = when (appOverride) {
        AppSourceOverride.SERVERS_FIRST -> EffectiveSource.SERVERS_FIRST
        AppSourceOverride.PLAY_SURGICAL -> EffectiveSource.PLAY_SURGICAL
        AppSourceOverride.INHERIT -> when (global) {
            GlobalSource.SERVERS_FIRST -> EffectiveSource.SERVERS_FIRST
            GlobalSource.PLAY_SURGICAL -> EffectiveSource.PLAY_SURGICAL
        }
    }

    fun decodeOverrides(raw: String?): Map<String, AppSourceOverride> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, AppSourceOverride>()
        raw.split('\n', ';').forEach { entry ->
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) return@forEach
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@forEach
            val pkg = trimmed.substring(0, eq).trim()
            val value = AppSourceOverride.fromKey(trimmed.substring(eq + 1).trim())
            if (pkg.isNotEmpty() && value != AppSourceOverride.INHERIT) {
                result[pkg] = value
            }
        }
        return result
    }

    fun encodeOverrides(overrides: Map<String, AppSourceOverride>): String =
        overrides.entries
            .asSequence()
            .filter { it.key.isNotBlank() && it.value != AppSourceOverride.INHERIT }
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key.trim()}=${it.value.key}" }

    fun withAppOverride(
        current: Map<String, AppSourceOverride>,
        packageName: String,
        override: AppSourceOverride
    ): Map<String, AppSourceOverride> {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return current
        val next = LinkedHashMap(current)
        if (override == AppSourceOverride.INHERIT) {
            next.remove(pkg)
        } else {
            next[pkg] = override
        }
        return next
    }

    /**
     * Packages whose effective download source resolves to Google Play (surgical mode).
     */
    fun resolvePlayForcedPackages(
        packages: Iterable<String>,
        global: GlobalSource,
        overrides: Map<String, AppSourceOverride>
    ): Set<String> {
        val result = LinkedHashSet<String>()
        for (pkg in packages) {
            val override = overrides[pkg] ?: AppSourceOverride.INHERIT
            if (resolveEffectiveSource(global, override) == EffectiveSource.PLAY_SURGICAL) {
                result.add(pkg)
            }
        }
        return result
    }

    /**
     * Packages whose effective download source resolves to servers-first mode.
     */
    fun resolveServersForcedPackages(
        packages: Iterable<String>,
        global: GlobalSource,
        overrides: Map<String, AppSourceOverride>
    ): Set<String> {
        val result = LinkedHashSet<String>()
        for (pkg in packages) {
            val override = overrides[pkg] ?: AppSourceOverride.INHERIT
            if (resolveEffectiveSource(global, override) == EffectiveSource.SERVERS_FIRST) {
                result.add(pkg)
            }
        }
        return result
    }
}
