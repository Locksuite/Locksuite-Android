package com.ejemplo.locksuite.util

/**
 * Lectura, validación y recorte de mensajes DNS (RFC 1035 y 6891).
 *
 * Puro a propósito: no usa nada de Android, así que se prueba entero en la JVM
 * (`DnsWireTest`). Lo usan [NetworkForwarder] (consultas al servidor de afuera) y
 * [TunnelPacketResponder] (DNS por TCP dentro del túnel).
 */
internal object DnsWire {

    const val HEADER_SIZE = 12
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    private const val TYPE_OPT = 41
    const val RCODE_SERVFAIL = 2

    /** Tope de una respuesta por UDP cuando el cliente no anuncia EDNS (RFC 1035 §4.2.1). */
    const val CLASSIC_UDP_LIMIT = 512

    fun u16(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

    private fun putU16(b: ByteArray, i: Int, value: Int) {
        b[i] = (value shr 8).toByte()
        b[i + 1] = value.toByte()
    }

    /** Posición que sigue al nombre que empieza en [start], o -1 si la estructura no es válida. */
    fun skipName(b: ByteArray, start: Int, end: Int = b.size): Int {
        var pos = start
        while (pos < end) {
            val len = b[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            // Puntero de compresión: ocupa 2 bytes y da por terminado el nombre.
            if ((len and 0xC0) == 0xC0) return if (pos + 2 <= end) pos + 2 else -1
            if ((len and 0xC0) != 0) return -1
            pos += 1 + len
        }
        return -1
    }

    /** Dónde termina la primera pregunta (QNAME + QTYPE + QCLASS), o -1 si no se puede leer. */
    fun questionEnd(message: ByteArray, end: Int = message.size): Int {
        if (end < HEADER_SIZE) return -1
        val nameEnd = skipName(message, HEADER_SIZE, end)
        if (nameEnd < 0) return -1
        return if (nameEnd + 4 <= end) nameEnd + 4 else -1
    }

    /** Tipo de registro preguntado (A = 1, AAAA = 28…), o -1. */
    fun questionType(message: ByteArray): Int {
        val end = questionEnd(message)
        return if (end < 0) -1 else u16(message, end - 4)
    }

    fun rcode(message: ByteArray): Int = message[3].toInt() and 0x0F

    fun isTruncated(message: ByteArray): Boolean = (message[2].toInt() and 0x02) != 0

    /**
     * ¿[response] contesta de verdad a [query]?
     *
     * Se exige el mismo identificador, que sea una respuesta (QR = 1) y que repita la misma
     * pregunta. Comparar solo el identificador —16 bits— deja pasar la respuesta atrasada de
     * otra consulta o una inventada por alguien en la misma Wi-Fi.
     *
     * Las mayúsculas no cuentan: hay servidores que devuelven el nombre con otra caja.
     */
    fun isResponseTo(query: ByteArray, response: ByteArray, length: Int = response.size): Boolean {
        if (query.size < HEADER_SIZE || length < HEADER_SIZE || length > response.size) return false
        if (response[0] != query[0] || response[1] != query[1]) return false
        if ((response[2].toInt() and 0x80) == 0) return false
        val questions = u16(response, 4)
        // Algunos servidores contestan los errores (FORMERR, REFUSED) sin repetir la pregunta.
        if (questions == 0) return rcode(response) != 0
        if (questions != 1) return false
        val end = questionEnd(query)
        if (end < 0 || end > length) return false
        for (i in HEADER_SIZE until end) {
            if (asciiLower(response[i]) != asciiLower(query[i])) return false
        }
        return true
    }

    private fun asciiLower(b: Byte): Int {
        val v = b.toInt() and 0xFF
        return if (v in 0x41..0x5A) v + 0x20 else v
    }

    /** Tamaño de respuesta UDP que el cliente dice aceptar (EDNS0), o `null` si no lo anuncia. */
    fun ednsPayloadSize(query: ByteArray): Int? {
        var pos = questionEnd(query)
        if (pos < 0) return null
        val records = u16(query, 6) + u16(query, 8) + u16(query, 10)
        for (i in 0 until records) {
            val nameEnd = skipName(query, pos)
            if (nameEnd < 0 || nameEnd + 10 > query.size) return null
            if (u16(query, nameEnd) == TYPE_OPT) {
                return u16(query, nameEnd + 2).coerceAtLeast(CLASSIC_UDP_LIMIT)
            }
            pos = nameEnd + 10 + u16(query, nameEnd + 8)
        }
        return null
    }

    /**
     * Recorta una respuesta A/AAAA para que entre en [limit] bytes conservando direcciones
     * utilizables, o `null` si no queda ninguna.
     *
     * Se tira de atrás para adelante: primero las secciones de autoridad y adicionales, después
     * las últimas direcciones. Los nombres comprimidos apuntan siempre hacia atrás, así que un
     * mensaje cortado al final de un registro sigue siendo legible. Una lista de direcciones
     * incompleta le sirve igual a la app; una respuesta marcada como truncada la obliga a
     * repetir todo por TCP.
     */
    fun shrinkAddressResponse(response: ByteArray, limit: Int): ByteArray? {
        if (response.size < HEADER_SIZE || u16(response, 4) != 1) return null
        val questionEnd = questionEnd(response)
        if (questionEnd < 0) return null
        val wanted = u16(response, questionEnd - 4)
        if (wanted != TYPE_A && wanted != TYPE_AAAA) return null

        var pos = questionEnd
        var kept = 0
        var usable = 0
        val answers = u16(response, 6)
        for (i in 0 until answers) {
            val nameEnd = skipName(response, pos)
            if (nameEnd < 0 || nameEnd + 10 > response.size) break
            val recordEnd = nameEnd + 10 + u16(response, nameEnd + 8)
            if (recordEnd > response.size || recordEnd > limit) break
            if (u16(response, nameEnd) == wanted) usable++
            kept++
            pos = recordEnd
        }
        if (usable == 0) return null

        val out = response.copyOf(pos)
        out[2] = (out[2].toInt() and 0xFD).toByte() // TC = 0
        putU16(out, 6, kept)
        putU16(out, 8, 0)
        putU16(out, 10, 0)
        return out
    }

    /** Respuesta de error (por ejemplo SERVFAIL) para [query], o `null` si no se puede leer. */
    fun buildErrorResponse(query: ByteArray, rcode: Int): ByteArray? {
        val end = questionEnd(query)
        if (end < 0) return null
        val out = query.copyOf(end)
        val recursionDesired = query[2].toInt() and 0x01
        out[2] = (0x80 or recursionDesired).toByte()          // QR = 1, RD como vino
        out[3] = (0x80 or (rcode and 0x0F)).toByte()          // RA = 1
        putU16(out, 4, 1)
        putU16(out, 6, 0)
        putU16(out, 8, 0)
        putU16(out, 10, 0)
        return out
    }
}
