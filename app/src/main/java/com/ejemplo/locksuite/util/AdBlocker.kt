package com.ejemplo.locksuite.util

import android.content.Context
import com.ejemplo.locksuite.mdm.HageziListsPolicy
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object AdBlocker {

    @Volatile private var blocked: DomainBlockList = DomainBlockList.EMPTY
    @Volatile var isReady: Boolean = false
        private set
    val loadedDomainCount: Int get() = blocked.size
    @Volatile private var loadDone = CountDownLatch(0)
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
     *
     * Es la referencia legible de las reglas: la carga usa [DomainBlockList], que hace lo mismo
     * sin crear objetos. `DomainBlockListTest` comprueba que coincidan línea por línea.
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
                blocked = DomainBlockList.EMPTY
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
            val done = CountDownLatch(1)
            loadDone = done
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
                    done.countDown()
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
                blocked = DomainBlockList.EMPTY
                isReady = true
                lastFailedLoadAtMs = 0L
                return
            }

            val builder = DomainBlockList.Builder(HageziListsPolicy.MAX_TOTAL_DOMAINS)
            val loadedSources = ArrayList<String>(activeIds.size)

            for (id in activeIds) {
                if (builder.isFull) break
                val input: InputStream = openList(appContext, id) ?: continue
                input.use { builder.readFrom(it) }
                loadedSources.add(id)
            }

            val loaded = builder.build()
            blocked = loaded
            isReady = true
            lastFailedLoadAtMs = 0L
            android.util.Log.i(
                "AdBlocker",
                "Listas HaGeZi cargadas ($loadedSources): ${loaded.size} dominios únicos."
            )
        } catch (t: Throwable) {
            // Throwable y no Exception: quedarse sin memoria acá no puede tirar abajo la app.
            lastFailedLoadAtMs = monotonicNowMs()
            android.util.Log.e("AdBlocker", "Error cargando listas HaGeZi: ${t.message}")
        }
    }

    private fun openList(appContext: Context, id: String): InputStream? {
        val downloaded = HageziUpdater.localListFile(appContext, id)
        if (downloaded.length() > 0L) return downloaded.inputStream()
        if (id != HageziListsPolicy.LIST_LIGHT) return null
        val legacyLocal = File(appContext.filesDir, LOCAL_FILENAME)
        if (legacyLocal.length() > 0L) return legacyLocal.inputStream()
        return appContext.assets.open(ASSET_FILENAME)
    }

    /**
     * Espera hasta [maxMs] a que termine la PRIMERA carga. Sin esto, las consultas de los
     * segundos siguientes a prender el equipo salían sin pasar por las listas, y lo que Android
     * guarda en su memoria de DNS en ese rato queda permitido por horas.
     */
    fun awaitFirstLoad(maxMs: Long): Boolean {
        if (!isReady) {
            try {
                loadDone.await(maxMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return isReady
    }

    private fun monotonicNowMs(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    /** ¿Está el dominio, o alguno de los que lo contienen, en las listas activas? */
    fun isBlocked(domain: String): Boolean = isReady && blocked.matches(domain)
}
