package com.ejemplo.locksuite.dns

import java.util.Locale

/**
 * Resultado de analizar un archivo `.txt` de reglas DNS importado.
 */
data class ParsedDomainRules(
    val allowed: Set<String>,
    val blocked: Set<String>,
    val skippedLines: Int,
    val warnings: List<String> = emptyList()
)

/**
 * Serializador/analizador puro JVM para reglas DNS personalizadas de permitir/bloquear (`.txt`).
 *
 * Formato soportado:
 * ```
 * # LockSuite DNS rules
 *
 * [ALLOW]
 * example.com
 *
 * [BLOCK]
 * blocked.example.org
 * ```
 * También acepta prefijos en línea (`allow:example.com`, `block:example.com`, `allow example.com`,
 * `block example.com`, `+example.com`, `-example.com`), BOM UTF-8, comentarios (`#`, `//`, `;`),
 * líneas vacías, mayúsculas mixtas y URLs (se limpia esquema/ruta/query/fragmento/puerto), y deduplica.
 *
 * Reglas de seguridad:
 *  - Los wildcards (`*`) y hostnames inválidos se omiten y se cuentan en [ParsedDomainRules.skippedLines].
 *  - Los hosts permitidos se validan con [DomainSafety.cleanAndValidateExactOrSafeAllow] (rechaza
 *    bases multi-inquilino de hosting/CDN mientras admite los hosts exactos `google.com` / `www.google.com`).
 *  - Si un mismo dominio aparece tanto en permitir como en bloquear, bloquear gana (fail-closed).
 */
object DomainRuleIo {

    const val HEADER = "# LockSuite DNS rules"
    const val SECTION_ALLOW = "[ALLOW]"
    const val SECTION_BLOCK = "[BLOCK]"

    private val DOMAIN_LABEL_REGEX =
        Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")

    private enum class Section { NONE, ALLOW, BLOCK }

    /** Exporta [allowed] y [blocked] a un texto `.txt` determinista y legible. */
    fun export(allowed: Set<String>, blocked: Set<String>): String {
        val cleanAllowed = allowed.mapNotNull(::cleanHostForExport).toSortedSet()
        val cleanBlocked = blocked.mapNotNull(::cleanHostForExport).toSortedSet()
        cleanAllowed.removeAll(cleanBlocked)

        return buildString {
            append(HEADER).append('\n')
            append('\n')
            append(SECTION_ALLOW).append('\n')
            for (domain in cleanAllowed) {
                append(domain).append('\n')
            }
            append('\n')
            append(SECTION_BLOCK).append('\n')
            for (domain in cleanBlocked) {
                append(domain).append('\n')
            }
        }
    }

    /** Analiza un archivo `.txt` de reglas, validando hosts y devolviendo omitidos + advertencias. */
    fun parse(text: String): ParsedDomainRules {
        val withoutBom = text.removePrefix("\uFEFF")
        val allowed = LinkedHashSet<String>()
        val blocked = LinkedHashSet<String>()
        val warnings = mutableListOf<String>()
        var skipped = 0
        var section = Section.NONE

        withoutBom.lineSequence().forEachIndexed { idx, rawLine ->
            val lineNum = idx + 1
            val stripped = stripInlineComment(rawLine).trim()
            if (stripped.isEmpty()) return@forEachIndexed

            when (stripped.lowercase(Locale.ROOT)) {
                "[allow]", "[allowed]", "allow:" -> {
                    section = Section.ALLOW
                    return@forEachIndexed
                }
                "[block]", "[blocked]", "block:" -> {
                    section = Section.BLOCK
                    return@forEachIndexed
                }
            }

            val (targetSection, rawValue) = parsePrefix(stripped, section)
            if (targetSection == Section.NONE) {
                skipped++
                warnings.add("Línea $lineNum: falta sección [ALLOW]/[BLOCK] o prefijo allow:/block:")
                return@forEachIndexed
            }

            if (rawValue.isEmpty()) {
                skipped++
                warnings.add("Línea $lineNum: dominio vacío")
                return@forEachIndexed
            }

            when (targetSection) {
                Section.ALLOW -> {
                    val validated = validateAllowHost(rawValue)
                    if (validated == null) {
                        skipped++
                        warnings.add("Línea $lineNum: dominio permitido rechazado '$rawValue'")
                    } else {
                        allowed.add(validated)
                    }
                }
                Section.BLOCK -> {
                    val validated = validateBlockHost(rawValue)
                    if (validated == null) {
                        skipped++
                        warnings.add("Línea $lineNum: dominio bloqueado inválido '$rawValue'")
                    } else {
                        blocked.add(validated)
                    }
                }
                Section.NONE -> {
                    skipped++
                }
            }
        }

        val conflicts = allowed.intersect(blocked)
        if (conflicts.isNotEmpty()) {
            allowed.removeAll(conflicts)
            for (host in conflicts.sorted()) {
                warnings.add("Conflicto: '$host' estaba en ALLOW y BLOCK; se mantuvo en BLOCK")
            }
        }

        return ParsedDomainRules(
            allowed = allowed,
            blocked = blocked,
            skippedLines = skipped,
            warnings = warnings
        )
    }

    internal fun validateAllowHost(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains('*')) return null
        val cleaned = cleanUrlOrHost(trimmed) ?: return null
        val (safe, _) = DomainSafety.cleanAndValidateExactOrSafeAllow(cleaned)
        if (safe == null) return null
        return if (isValidHostname(safe)) safe else null
    }

    internal fun validateBlockHost(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains('*')) return null
        val cleaned = cleanUrlOrHost(trimmed) ?: return null
        return if (isValidHostname(cleaned)) cleaned else null
    }

    private fun isValidHostname(host: String): Boolean {
        if (host.length < 4 || host.length > 253) return false
        if (!DOMAIN_LABEL_REGEX.matches(host)) return false
        val tld = host.substringAfterLast('.')
        return tld.any { it in 'a'..'z' }
    }

    private fun cleanHostForExport(raw: String): String? {
        val cleaned = cleanUrlOrHost(raw) ?: return null
        return if (isValidHostname(cleaned)) cleaned else null
    }

    private fun cleanUrlOrHost(raw: String): String? {
        var d = raw.trim().lowercase(Locale.ROOT)
        if (d.isEmpty() || d.contains('*')) return null
        val schemeIdx = d.indexOf("://")
        if (schemeIdx >= 0) d = d.substring(schemeIdx + 3)
        d = d.substringBefore('/').substringBefore('?').substringBefore('#')
        if ('@' in d) d = d.substringAfterLast('@')
        d = d.substringBefore(':')
        while (d.startsWith('.')) d = d.substring(1)
        d = d.trimEnd('.')
        if (d.isEmpty()) return null
        return d
    }

    private fun stripInlineComment(line: String): String {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("#") || trimmed.startsWith(";") || trimmed.startsWith("//")) {
            return ""
        }
        var out = line
        val hashIdx = out.indexOf('#')
        if (hashIdx >= 0 && (hashIdx == 0 || out[hashIdx - 1].isWhitespace())) {
            out = out.substring(0, hashIdx)
        }
        val slashIdx = out.indexOf(" //")
        if (slashIdx >= 0) {
            out = out.substring(0, slashIdx)
        }
        val tabSlashIdx = out.indexOf("\t//")
        if (tabSlashIdx >= 0) {
            out = out.substring(0, tabSlashIdx)
        }
        return out
    }

    private fun parsePrefix(line: String, currentSection: Section): Pair<Section, String> {
        val lower = line.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("allow:") -> Section.ALLOW to line.substring(6).trim()
            lower.startsWith("block:") -> Section.BLOCK to line.substring(6).trim()
            lower.startsWith("allow ") || lower.startsWith("allow\t") ->
                Section.ALLOW to line.substring(5).trim()
            lower.startsWith("block ") || lower.startsWith("block\t") ->
                Section.BLOCK to line.substring(5).trim()
            line.startsWith("+") && line.length > 1 && !line[1].isWhitespace() ->
                Section.ALLOW to line.substring(1).trim()
            line.startsWith("-") && line.length > 1 && !line[1].isWhitespace() ->
                Section.BLOCK to line.substring(1).trim()
            else -> currentSection to line
        }
    }
}
