package com.ejemplo.locksuite.util

import android.content.Context
import com.ejemplo.locksuite.mdm.HageziListsPolicy
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.InputStreamReader

object AdBlocker {

    @Volatile private var blockedSet: Set<String> = emptySet()
    @Volatile var isReady: Boolean = false
        private set
    @Volatile var loadedDomainCount: Int = 0
        private set
    @Volatile private var isLoading: Boolean = false
    @Volatile private var reloadRequested: Boolean = false
    @Volatile private var lastFailedLoadAtMs: Long = 0L
    private const val RETRY_COOLDOWN_MS = 60_000L
    private val WS_REGEX = Regex("\\s+")
    // Permite etiquetas válidas con guiones internos y TLDs punycode (ej. xn--p1ai)
    private val DOMAIN_REGEX =
        Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")

    private const val ASSET_FILENAME = "hagezi-light.txt"
    private const val LOCAL_FILENAME = "adblock_list.txt" // Compatibilidad legacy

    /**
     * Parsea una línea de archivo hosts / blocklist.
     * Elimina comentarios en línea `#`, prefijos de sintaxis adblock y valida el dominio
     * incluyendo TLDs con guiones/punycode (`xn--...`).
     */
    internal fun parseHostLine(rawLine: String): String? {
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty() || line.startsWith("!")) return null

        // Si la línea contiene espacios (ej. "0.0.0.0 adserver.com"), extraemos el dominio (la última parte)
        var domain = line.split(WS_REGEX).lastOrNull()?.lowercase(java.util.Locale.ROOT)?.trim()
        if (domain.isNullOrEmpty()) return null

        domain = domain
            .removePrefix("||")
            .removePrefix("*.")
            .removePrefix(".")
            .substringBefore("^")
            .substringBefore("/")
            .removeSuffix(".")

        if (domain == "0.0.0.0" || domain == "127.0.0.1" || domain == "localhost") return null
        return if (DOMAIN_REGEX.matches(domain)) domain else null
    }

    /**
     * Carga las listas activas de HaGeZi en segundo plano de forma perezosa.
     * Si ninguna lista está activa, no consume memoria ni lee archivos.
     */
    fun loadAsync(context: Context) {
        if (isReady || isLoading) return
        startLoad(context.applicationContext, force = false)
    }

    /**
     * Fuerza una recarga limpia tras descargar nuevas listas desde R2 o cambiar
     * cualquiera de los interruptores de HaGeZi.
     */
    fun reloadAsync(context: Context) {
        startLoad(context.applicationContext, force = true)
    }

    private fun startLoad(appContext: Context, force: Boolean) {
        synchronized(this) {
            if (isLoading) {
                if (force) reloadRequested = true
                return
            }
            if (!force && isReady) return

            val prefs = try {
                PrefsHelper.getMdmPrefs(appContext)
            } catch (_: Exception) {
                return
            }
            val activeIds = HageziListsPolicy.activeListIds(
                adBlocking = prefs.getBoolean("global_ad_blocking", false),
                dohBypass = prefs.getBoolean(HageziListsPolicy.PREF_DOH_BYPASS, HageziListsPolicy.DEFAULT_DOH_BYPASS),
                nsfw = prefs.getBoolean(HageziListsPolicy.PREF_NSFW, HageziListsPolicy.DEFAULT_NSFW),
                gamblingFake = prefs.getBoolean(HageziListsPolicy.PREF_GAMBLING_FAKE, HageziListsPolicy.DEFAULT_GAMBLING_FAKE)
            )
            if (activeIds.isEmpty()) {
                blockedSet = emptySet()
                loadedDomainCount = 0
                isReady = true
                lastFailedLoadAtMs = 0L
                return
            }

            if (!force) {
                val now = monotonicNowMs()
                if (lastFailedLoadAtMs != 0L && now - lastFailedLoadAtMs < RETRY_COOLDOWN_MS) return
            }

            isLoading = true
            reloadRequested = false
            Thread({
                var keepGoing = true
                while (keepGoing) {
                    loadNow(appContext)
                    synchronized(this@AdBlocker) {
                        if (reloadRequested) {
                            reloadRequested = false
                            keepGoing = true
                        } else {
                            isLoading = false
                            keepGoing = false
                        }
                    }
                }
            }, "LockSuiteAdBlockerLoad").start()
        }
    }

    private fun loadNow(appContext: Context) {
        try {
            val prefs = PrefsHelper.getMdmPrefs(appContext)
            val activeIds = HageziListsPolicy.activeListIds(
                adBlocking = prefs.getBoolean("global_ad_blocking", false),
                dohBypass = prefs.getBoolean(HageziListsPolicy.PREF_DOH_BYPASS, HageziListsPolicy.DEFAULT_DOH_BYPASS),
                nsfw = prefs.getBoolean(HageziListsPolicy.PREF_NSFW, HageziListsPolicy.DEFAULT_NSFW),
                gamblingFake = prefs.getBoolean(HageziListsPolicy.PREF_GAMBLING_FAKE, HageziListsPolicy.DEFAULT_GAMBLING_FAKE)
            )
            if (activeIds.isEmpty()) {
                blockedSet = emptySet()
                loadedDomainCount = 0
                isReady = true
                lastFailedLoadAtMs = 0L
                return
            }

            val parsed = HashSet<String>(65_000)
            val loadedSources = ArrayList<String>(activeIds.size)

            for (id in activeIds) {
                if (parsed.size >= HageziListsPolicy.MAX_TOTAL_DOMAINS) break
                val reader: BufferedReader? = when (id) {
                    HageziListsPolicy.LIST_LIGHT -> {
                        val r2Light = HageziUpdater.localListFile(appContext, id)
                        val legacyLocal = File(appContext.filesDir, LOCAL_FILENAME)
                        when {
                            r2Light.exists() && r2Light.length() > 0L -> BufferedReader(FileReader(r2Light))
                            legacyLocal.exists() && legacyLocal.length() > 0L -> BufferedReader(FileReader(legacyLocal))
                            else -> BufferedReader(InputStreamReader(appContext.assets.open(ASSET_FILENAME)))
                        }
                    }
                    else -> {
                        val f = HageziUpdater.localListFile(appContext, id)
                        if (f.exists() && f.length() > 0L) BufferedReader(FileReader(f)) else null
                    }
                }
                if (reader == null) continue
                reader.useLines { lines ->
                    for (rawLine in lines) {
                        if (parsed.size >= HageziListsPolicy.MAX_TOTAL_DOMAINS) break
                        parseHostLine(rawLine)?.let { parsed.add(it) }
                    }
                }
                loadedSources.add(id)
            }

            blockedSet = parsed
            loadedDomainCount = parsed.size
            isReady = true
            lastFailedLoadAtMs = 0L
            android.util.Log.i(
                "AdBlocker",
                "Listas HaGeZi cargadas ($loadedSources): ${parsed.size} dominios únicos."
            )
        } catch (e: Exception) {
            lastFailedLoadAtMs = monotonicNowMs()
            android.util.Log.e("AdBlocker", "Error cargando listas HaGeZi: ${e.message}")
        }
    }

    private fun monotonicNowMs(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    /**
     * Comprueba en tiempo de ejecución si un dominio de consulta DNS debe ser bloqueado.
     * Implementa la búsqueda eficiente de sufijos en HashSet (O(1)) para no ralentizar el celular.
     */
    fun isBlocked(domain: String): Boolean {
        if (!isReady) return false

        val clean = domain.lowercase(java.util.Locale.ROOT).removeSuffix(".")
        if (clean.length < 3 || !clean.contains('.')) return false

        // 1. Comprobación directa del dominio completo
        if (blockedSet.contains(clean)) return true

        // 2. Comprobar sufijos progresivamente sin instanciar colecciones ni joinToString
        var dotIndex = clean.indexOf('.')
        while (dotIndex != -1) {
            val suffix = clean.substring(dotIndex + 1)
            // Excluimos si solo queda el TLD (sin ningún otro punto, ej: "com")
            if (!suffix.contains('.')) {
                break
            }
            if (blockedSet.contains(suffix)) {
                return true
            }
            dotIndex = clean.indexOf('.', dotIndex + 1)
        }
        return false
    }
}
