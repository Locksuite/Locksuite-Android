package com.ejemplo.locksuite.dns

/**
 * Convierte lo que una persona escribe (o pega) en el casillero de reglas DNS en un dominio.
 *
 * 30/12/2026 (B.173): la regla se guardaba tal cual. Con `https://ejemplo.com/pagina`, con un
 * puerto o con una palabra sin terminación, quedaba en la lista como si estuviera puesta y no
 * coincidía nunca con nada: el administrador creía haber cerrado (o abierto) un sitio que seguía
 * igual. Ahora se limpia lo que se puede limpiar y, si no es un dominio, se dice por qué.
 *
 * Función pura sin dependencias de Android: se prueba directo en JVM.
 */
object DomainRuleInput {

    /** Exactamente uno de los dos viene con valor. */
    data class Result(val domain: String?, val error: String?)

    private const val MAX_DOMAIN = 253
    private const val MAX_LABEL = 63

    /**
     * @param typedByHand `true` cuando lo escribió una persona en la pantalla: ahí una sola palabra
     *   sin punto se toma como un dominio incompleto. Con `false` (un perfil importado, una orden
     *   del panel) se acepta, porque así es como queda guardada una terminación entera ya limpia.
     */
    fun clean(raw: String?, rule: RuleType, typedByHand: Boolean = false): Result {
        var d = (raw ?: "").trim().lowercase(java.util.Locale.ROOT)
        if (d.isEmpty()) return error("Escribí un dominio, por ejemplo ejemplo.com.")

        val scheme = d.indexOf("://")
        if (scheme >= 0) d = d.substring(scheme + 3)
        d = d.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore('\\')
        if ('@' in d) d = d.substringAfterLast('@')
        d = d.substringBefore(':').trim()

        // ".xyz" o "*.xyz" es la manera de decir "toda la terminación": solo así se acepta una
        // sola palabra. "ejemplo" a secas es, casi siempre, un dominio al que le falta el final.
        val wroteWholeTld = d.startsWith(".") || d.startsWith("*.")
        d = normalizeDomain(d)
        if (d.isEmpty()) return error("Escribí un dominio, por ejemplo ejemplo.com.")
        if (d.any { it.isWhitespace() || it == ',' || it == ';' }) {
            return error("Escribí un solo dominio por vez.")
        }

        // Dominios con acentos o en otro alfabeto: en la red viajan en su forma "xn--".
        if (d.any { it.code > 127 }) {
            d = try {
                java.net.IDN.toASCII(d).lowercase(java.util.Locale.ROOT)
            } catch (_: Exception) {
                return error("Ese nombre de dominio no es válido.")
            }
        }

        if (d.length > MAX_DOMAIN) return error("Ese nombre de dominio es demasiado largo.")
        val labels = d.split('.')
        val malformed = labels.any { label ->
            label.isEmpty() || label.length > MAX_LABEL ||
                label.startsWith("-") || label.endsWith("-") ||
                label.any { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_') }
        }
        if (malformed) return error("Eso no es un dominio. Escribilo como ejemplo.com.")
        if (labels.last().none { it in 'a'..'z' }) {
            return error("Eso es una dirección numérica: las reglas DNS funcionan con nombres, como ejemplo.com.")
        }

        if (labels.size == 1) {
            if (rule.isAllowRule) {
                return error("Permitir una terminación entera abriría miles de sitios. Escribí el dominio completo, como ejemplo.com.")
            }
            if (typedByHand && !wroteWholeTld) {
                return error("Falta la terminación (.com, .net…). Para cerrar una terminación entera escribila con punto, por ejemplo .$d")
            }
        } else if (rule.isAllowRule && DomainSafety.isGenericPublicSuffix(d)) {
            return error("Permitir «$d» abriría todos los sitios que terminan así. Escribí el dominio completo.")
        }
        return Result(d, null)
    }

    private fun error(message: String) = Result(null, message)
}
