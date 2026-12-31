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
         * Leer los cuatro conjuntos, cambiarlos y guardarlos es una sola operación. Dos órdenes del
         * panel que entran juntas (una por FCM y otra por el buzón) corren en hilos distintos y cada
         * una con su propio `DomainRuleManager`: sin este candado la segunda pisaba a la primera.
         */
        private val writeLock = Any()

        /**
         * Hosts que Mercado Pago usa para iniciar sesión y para su captcha (B.71 / B.72). Un BLOCK
         * normal sobre ellos se retira solo en cada carga, porque deja la app sin poder entrar y
         * diciendo «No hay internet».
         */
        internal val LOGIN_HOSTS_NOT_BLOCKABLE = setOf(
            "mobile.mercadolibre.com", "mobile.mercadolibre.com.ar",
            "login-mobile.mercadolibre.com",
            "www.mercadolibre.com", "www.mercadolibre.com.ar"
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
    fun loadRules() = synchronized(writeLock) {
        repairStoredRules()

        val map = mutableMapOf<String, RuleType>()
        for ((type, key) in KEY_BY_TYPE) {
            for (d in readSet(key)) map[normalizeDomain(d)] = type
        }
        // Dentro del candado: si dos cargas se cruzan, la que publica última tiene que ser la que
        // leyó última. Si no, el motor podía quedarse sin la regla recién guardada.
        engine.updateRules(map)
    }

    /**
     * Arregla lo que versiones anteriores dejaron guardado:
     *  - los hosts de autenticación o captcha de Mercado Pago en la lista de bloqueados (B.71 / B.72);
     *  - reglas pegadas como dirección entera (`https://ejemplo.com/x`), que figuraban puestas y no
     *    coincidían con nada (B.173). Pasan a ser la regla del dominio que se quiso poner, salvo
     *    que ese dominio ya tenga una propia, que es la que vale.
     */
    private fun repairStoredRules() {
        val sets = KEY_BY_TYPE.mapValues { (_, key) -> readSet(key) }
        val touched = HashSet<RuleType>()
        for ((type, set) in sets) {
            for (entry in set.toList()) {
                val fixed = DomainRuleInput.clean(entry, type).domain ?: continue
                if (fixed == entry) continue
                set.remove(entry)
                if (sets.values.none { fixed in it }) set.add(fixed)
                touched.add(type)
            }
        }
        if (sets.getValue(RuleType.BLOCK).removeAll(LOGIN_HOSTS_NOT_BLOCKABLE)) touched.add(RuleType.BLOCK)
        if (touched.isNotEmpty()) {
            val editor = prefs().edit()
            for (type in touched) editor.putStringSet(KEY_BY_TYPE.getValue(type), sets.getValue(type))
            editor.apply()
        }
    }

    /** Qué pasó con una regla: o quedó guardada (y con qué dominio), o por qué no. */
    sealed class RuleResult {
        data class Saved(val domain: String) : RuleResult()
        data class Rejected(val reason: String) : RuleResult()
    }

    /**
     * Fija una regla para el dominio. Un dominio solo puede tener UNA regla
     * activa a la vez: al fijarla se lo saca de los otros 3 conjuntos (normal
     * bloqueado/permitido, forzado bloqueado/permitido) para que no queden
     * estados contradictorios guardados en simultaneo. Tambien se asegura de
     * que la VPN este corriendo: antes, si esta era la UNICA politica activa
     * (sin webview bloqueado, sin adblock, sin gifs), la regla quedaba
     * guardada pero nunca se aplicaba hasta el proximo reinicio del equipo.
     *
     * 30/12/2026 (B.173): el dominio se limpia acá, para todos los que llaman, y la función
     * contesta. Una regla que no se guardó ya no puede pasar por una regla puesta.
     */
    fun setRule(domain: String, rule: RuleType, typedByHand: Boolean = false): RuleResult {
        val cleaned = DomainRuleInput.clean(domain, rule, typedByHand)
        val normalized = cleaned.domain
            ?: return RuleResult.Rejected(cleaned.error ?: "Ese dominio no es válido.")
        if (rule == RuleType.BLOCK && normalized in LOGIN_HOSTS_NOT_BLOCKABLE) {
            return RuleResult.Rejected(
                "$normalized lo usa Mercado Pago para iniciar sesión: con un bloqueo normal la app deja de entrar. " +
                    "Si igual lo querés cerrar, usá «Forzar bloqueo»."
            )
        }
        synchronized(writeLock) {
            val editor = prefs().edit()
            for ((type, key) in KEY_BY_TYPE) {
                val set = readSet(key)
                if (type == rule) set.add(normalized) else set.remove(normalized)
                editor.putStringSet(key, set)
            }
            editor.apply()
        }
        loadRules() // Recarga atomica del Trie
        refreshVpnState()
        syncChromePolicy()
        return RuleResult.Saved(normalized)
    }

    fun clearRule(domain: String) {
        val normalized = normalizeDomain(domain)
        synchronized(writeLock) {
            val editor = prefs().edit()
            for (key in KEY_BY_TYPE.values) {
                val set = readSet(key)
                set.removeAll { normalizeDomain(it) == normalized }
                editor.putStringSet(key, set)
            }
            editor.apply()
        }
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

    data class ImportResult(
        val addedAllowed: Int,
        val addedBlocked: Int,
        val skipped: Int
    )

    /** Exporta las reglas actuales (permitidas + forzadas permitidas, bloqueadas + forzadas bloqueadas) a texto `.txt`. */
    fun exportRules(): String {
        val (allowed, blocked) = synchronized(writeLock) {
            val allowSet = LinkedHashSet<String>()
            val blockSet = LinkedHashSet<String>()
            allowSet.addAll(readSet(KEY_ALLOWED))
            allowSet.addAll(readSet(KEY_FORCE_ALLOWED))
            blockSet.addAll(readSet(KEY_BLOCKED))
            blockSet.addAll(readSet(KEY_FORCE_BLOCKED))
            allowSet to blockSet
        }
        return DomainRuleIo.export(allowed, blocked)
    }

    /**
     * Importa reglas [allowed] y [blocked] validadas desde un archivo `.txt`.
     * Si [replace] es `true`, reemplaza los conjuntos normales y forzados previos;
     * si es `false`, fusiona (y `blocked` siempre gana sobre `allowed` en conflicto).
     * Respeta [LOGIN_HOSTS_NOT_BLOCKABLE] para bloqueos normales.
     */
    fun importRules(allowed: Set<String>, blocked: Set<String>, replace: Boolean): ImportResult {
        var addedAllowed = 0
        var addedBlocked = 0
        var skipped = 0

        synchronized(writeLock) {
            val allowSet = if (replace) mutableSetOf() else readSet(KEY_ALLOWED)
            val blockSet = if (replace) mutableSetOf() else readSet(KEY_BLOCKED)
            val forceAllowSet = if (replace) mutableSetOf() else readSet(KEY_FORCE_ALLOWED)
            val forceBlockSet = if (replace) mutableSetOf() else readSet(KEY_FORCE_BLOCKED)

            val safeBlocked = LinkedHashSet<String>()
            for (raw in blocked) {
                val cleaned = DomainRuleInput.clean(raw, RuleType.BLOCK, typedByHand = false).domain
                if (cleaned == null || cleaned in LOGIN_HOSTS_NOT_BLOCKABLE) {
                    skipped++
                } else {
                    safeBlocked.add(cleaned)
                }
            }

            val safeAllowed = LinkedHashSet<String>()
            for (raw in allowed) {
                val (cleaned, _) = DomainSafety.cleanAndValidateExactOrSafeAllow(raw)
                if (cleaned == null || cleaned in safeBlocked) {
                    skipped++
                } else {
                    safeAllowed.add(cleaned)
                }
            }

            for (d in safeAllowed) {
                forceBlockSet.remove(d)
                blockSet.remove(d)
                if (allowSet.add(d)) addedAllowed++
            }
            for (d in safeBlocked) {
                allowSet.remove(d)
                forceAllowSet.remove(d)
                if (blockSet.add(d)) addedBlocked++
            }

            prefs().edit()
                .putStringSet(KEY_ALLOWED, allowSet)
                .putStringSet(KEY_BLOCKED, blockSet)
                .putStringSet(KEY_FORCE_ALLOWED, forceAllowSet)
                .putStringSet(KEY_FORCE_BLOCKED, forceBlockSet)
                .apply()
        }
        loadRules()
        refreshVpnState()
        syncChromePolicy()
        return ImportResult(
            addedAllowed = addedAllowed,
            addedBlocked = addedBlocked,
            skipped = skipped
        )
    }

    fun getAllRules(): Map<String, RuleType> {
        val map = mutableMapOf<String, RuleType>()
        for ((type, key) in KEY_BY_TYPE) {
            for (d in readSet(key)) map[normalizeDomain(d)] = type
        }
        return map
    }
}
