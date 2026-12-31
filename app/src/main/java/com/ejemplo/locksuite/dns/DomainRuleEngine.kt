package com.ejemplo.locksuite.dns

import com.ejemplo.locksuite.mdm.WebViewPolicy
import java.util.concurrent.atomic.AtomicReference

class DomainRuleEngine {
    private val trieRef = AtomicReference(DomainRuleTrie.build(emptyMap()))
    private val rulesRef = AtomicReference<Map<String, RuleType>>(emptyMap())
    private val exactRulesRef = AtomicReference<Map<String, RuleType>>(emptyMap())

    /** Llamar desde el hilo de procesamiento de paquetes DNS. NO usa locks. */
    fun effectiveRule(domain: String): RuleType? {
        val norm = normalizeDomain(domain)
        val exactRule = exactRulesRef.get()[norm]
        val trieRule = trieRef.get().resolve(norm)
        if (exactRule == null) return trieRule
        if (trieRule == null) return exactRule
        return if (trieRule.isForce && !exactRule.isForce) trieRule else exactRule
    }

    /** Regla explícita puesta a mano SOLO para este dominio exacto (sin heredar). */
    fun explicitRule(domain: String): RuleType? =
        rulesRef.get()[normalizeDomain(domain)]

    /** Reconstruye el Trie atómicamente al cambiar reglas. */
    fun updateRules(rules: Map<String, RuleType>) {
        val normalized = rules.mapKeys { normalizeDomain(it.key) }
        val exactOnly = HashMap<String, RuleType>()
        val trieRules = HashMap<String, RuleType>(normalized.size)
        for ((host, rule) in normalized) {
            if (host in WebViewPolicy.EXACT_ALLOWED_GOOGLE_HOSTS && rule.isAllowRule) {
                // Mantener las reglas de permiso exactas para google.com / www.google.com
                // fuera del Trie por sufijos para no heredar portales *.google.com.
                exactOnly[host] = rule
            } else {
                trieRules[host] = rule
            }
        }
        rulesRef.set(normalized)
        exactRulesRef.set(exactOnly)
        trieRef.set(DomainRuleTrie.build(trieRules))
    }
}
