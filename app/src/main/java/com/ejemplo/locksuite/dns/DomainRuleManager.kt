package com.ejemplo.locksuite.dns

import android.content.Context
import com.ejemplo.locksuite.util.PrefsHelper

class DomainRuleManager(
    private val context: Context,
    private val engine: DomainRuleEngine
) {
    constructor(context: Context) : this(
        context,
        try {
            com.ejemplo.locksuite.LockSuiteApplication.domainRuleEngine
        } catch (_: Throwable) {
            DomainRuleEngine()
        }
    )

    companion object {
        private const val KEY_BLOCKED = "dns_custom_blocked_domains"
        private const val KEY_ALLOWED = "dns_custom_allowed_domains"
        private const val KEY_FORCE_BLOCKED = "dns_custom_force_blocked_domains"
        private const val KEY_FORCE_ALLOWED = "dns_custom_force_allowed_domains"

        private val KEY_BY_TYPE = mapOf(
            RuleType.BLOCK to KEY_BLOCKED,
            RuleType.ALLOW to KEY_ALLOWED,
            RuleType.FORCE_BLOCK to KEY_FORCE_BLOCKED,
            RuleType.FORCE_ALLOW to KEY_FORCE_ALLOWED
        )

        /**
         * Extrae en un único paso ligero los conjuntos de dominios permitidos y bloqueados
         * desde `SharedPreferences` (para Capa 3 IAB/WebView sin allocar en cada evento).
         */
        fun splitRulesFromPrefs(prefs: android.content.SharedPreferences): Pair<Set<String>, Set<String>> {
            val allowed = LinkedHashSet<String>()
            val blocked = LinkedHashSet<String>()
            for (d in prefs.getStringSet(KEY_ALLOWED, emptySet()) ?: emptySet()) {
                val n = normalizeDomain(d)
                if (n.isNotEmpty()) allowed.add(n)
            }
            for (d in prefs.getStringSet(KEY_FORCE_ALLOWED, emptySet()) ?: emptySet()) {
                val n = normalizeDomain(d)
                if (n.isNotEmpty()) allowed.add(n)
            }
            for (d in prefs.getStringSet(KEY_BLOCKED, emptySet()) ?: emptySet()) {
                val n = normalizeDomain(d)
                if (n.isNotEmpty()) blocked.add(n)
            }
            for (d in prefs.getStringSet(KEY_FORCE_BLOCKED, emptySet()) ?: emptySet()) {
                val n = normalizeDomain(d)
                if (n.isNotEmpty()) blocked.add(n)
            }
            return allowed to blocked
        }

        /**
         * Construye un [DomainRuleTrie] desde `SharedPreferences` preservando la precedencia
         * exacta (`FORCE_BLOCK` / `FORCE_ALLOW` sobre reglas normales y más específico gana).
         */
        fun buildRuleTrieFromPrefs(prefs: android.content.SharedPreferences): DomainRuleTrie {
            val map = LinkedHashMap<String, RuleType>()
            for ((type, key) in KEY_BY_TYPE) {
                for (d in prefs.getStringSet(key, emptySet()) ?: emptySet()) {
                    val n = normalizeDomain(d)
                    if (n.isNotEmpty()) map[n] = type
                }
            }
            return DomainRuleTrie.build(map)
        }
    }

    private fun prefs() = PrefsHelper.getMdmPrefs(context)

    private fun readSet(key: String): MutableSet<String> =
        (prefs().getStringSet(key, emptySet()) ?: emptySet()).toMutableSet()

    /** Carga las reglas desde SharedPreferences y actualiza el engine. */
    fun loadRules() {
        // ── Saneamiento B.71 / B.72 ──
        // Si versiones anteriores guardaron los hosts de autenticación o captcha
        // de Mercado Pago en la lista de bloqueados personalizados, removerlos del disco
        val staleBlocked = listOf(
            "mobile.mercadolibre.com", "mobile.mercadolibre.com.ar",
            "login-mobile.mercadolibre.com",
            "www.mercadolibre.com", "www.mercadolibre.com.ar"
        )
        val currentBlocked = readSet(KEY_BLOCKED)
        var changed = false
        for (stale in staleBlocked) {
            if (currentBlocked.remove(normalizeDomain(stale))) {
                changed = true
            }
        }
        if (changed) {
            prefs().edit().putStringSet(KEY_BLOCKED, currentBlocked).apply()
        }

        val map = mutableMapOf<String, RuleType>()
        for ((type, key) in KEY_BY_TYPE) {
            for (d in readSet(key)) map[normalizeDomain(d)] = type
        }
        engine.updateRules(map)
    }

    /**
     * Fija una regla para el dominio. Un dominio solo puede tener UNA regla
     * activa a la vez: al fijarla se lo saca de los otros 3 conjuntos (normal
     * bloqueado/permitido, forzado bloqueado/permitido) para que no queden
     * estados contradictorios guardados en simultaneo. Tambien se asegura de
     * que la VPN este corriendo: antes, si esta era la UNICA politica activa
     * (sin webview bloqueado, sin adblock, sin gifs), la regla quedaba
     * guardada pero nunca se aplicaba hasta el proximo reinicio del equipo.
     */
    fun setRule(domain: String, rule: RuleType) {
        val normalized = normalizeDomain(domain)
        val editor = prefs().edit()
        for ((type, key) in KEY_BY_TYPE) {
            val set = readSet(key)
            if (type == rule) set.add(normalized) else set.remove(normalized)
            editor.putStringSet(key, set)
        }
        editor.apply()
        loadRules() // Recarga atomica del Trie
        refreshVpnState()
        syncChromePolicy()
    }

    fun clearRule(domain: String) {
        val normalized = normalizeDomain(domain)
        val editor = prefs().edit()
        for (key in KEY_BY_TYPE.values) {
            val set = readSet(key)
            set.remove(normalized)
            editor.putStringSet(key, set)
        }
        editor.apply()
        loadRules()
        refreshVpnState()
        syncChromePolicy()
    }

    private fun syncChromePolicy() {
        try {
            com.ejemplo.locksuite.mdm.PolicyManager(context).syncChromeManagedRestrictions()
        } catch (_: Exception) {
        }
    }

    private fun refreshVpnState() {
        try {
            if (com.ejemplo.locksuite.receiver.BootReceiver.shouldVpnBeRunning(context)) {
                // 6/9/2026 (B.49): antes acá iba "RESTART_VPN", o sea que tocar UNA regla
                // DNS tiraba abajo el túnel entero. Rehacer el túnel para recargar un Trie
                // que se lee en memoria no aporta nada y sí cuesta: unos segundos sin que
                // ninguna app del equipo pueda resolver, más el riesgo de la carrera de
                // reestablecimiento que dejaba al equipo sin DNS (ver scheduleRestart()
                // en KosherVpnService). "RELOAD_RULES" recarga en caliente, y si la VPN
                // no estaba corriendo la arranca igual.
                val vpnIntent = android.content.Intent(context, com.ejemplo.locksuite.service.KosherVpnService::class.java).apply {
                    action = "RELOAD_RULES"
                }
                com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, vpnIntent)
            } else {
                // Usar stopService() en lugar de startForegroundService("STOP_VPN") evita
                // ForegroundServiceDidNotStartInTimeException en Android 8+ cuando el servicio
                // no estaba activo o termina antes de promoverse a primer plano.
                context.stopService(
                    android.content.Intent(
                        context,
                        com.ejemplo.locksuite.service.KosherVpnService::class.java
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getAllRules(): Map<String, RuleType> {
        val map = mutableMapOf<String, RuleType>()
        for ((type, key) in KEY_BY_TYPE) {
            for (d in readSet(key)) map[normalizeDomain(d)] = type
        }
        return map
    }
}
