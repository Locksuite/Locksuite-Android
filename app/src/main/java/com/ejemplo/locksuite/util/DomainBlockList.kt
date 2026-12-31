package com.ejemplo.locksuite.util

import java.io.InputStream

/**
 * Lista grande de dominios en muy poca memoria.
 *
 * Las listas HaGeZi llegan a 320.000 dominios. Guardarlos como `String` en un `HashSet` costaba
 * unos 30 MB fijos y, al leerlos, varias veces eso en basura: en un equipo de gama baja alcanzaba
 * para que Android matara a LockSuite por memoria, y con ella al filtro. Acá se guarda solo un
 * número de 64 bits por dominio, ordenados: 2,5 MB en el peor caso y casi nada al cargar.
 *
 * Que dos dominios distintos den el mismo número es posible en teoría; con estas cantidades la
 * chance por consulta es de una en billones.
 */
internal class DomainBlockList private constructor(private val hashes: LongArray) {

    val size: Int get() = hashes.size

    /**
     * ¿Está [domain] en la lista, o alguno de los dominios de los que cuelga? Con `ads.com` en la
     * lista, coincide `x.y.ads.com`. La terminación sola (`com`) no cuenta nunca.
     *
     * El resumen se calcula de derecha a izquierda para tener el de cada sufijo en una pasada.
     */
    fun matches(domain: String): Boolean {
        val end = if (domain.endsWith('.')) domain.length - 1 else domain.length
        var hash = HASH_START
        var dots = 0
        for (i in end - 1 downTo 0) {
            val c = domain[i]
            if (c == '.') {
                if (dots > 0 && contains(hash)) return true
                dots++
            }
            hash = step(hash, lower(c.code))
        }
        return dots > 0 && contains(hash)
    }

    private fun contains(hash: Long): Boolean = hashes.binarySearch(mix(hash)) >= 0

    /** Junta los dominios de uno o más archivos, hasta [limit] distintos. */
    class Builder(private val limit: Int) {
        private var hashes = LongArray(minOf(limit, 64 * 1024))
        private var count = 0

        val isFull: Boolean get() = count >= limit

        /** Agrega las líneas de [input] (formato hosts, adblock o comodines). No lo cierra. */
        fun readFrom(input: InputStream) {
            val buffer = ByteArray(32 * 1024)
            val line = ByteArray(MAX_LINE)
            var length = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                for (i in 0 until read) {
                    val b = buffer[i]
                    if (b == NEW_LINE) {
                        addLine(line, length)
                        length = 0
                        if (isFull) return
                    } else if (length <= MAX_LINE) {
                        if (length < MAX_LINE) line[length] = b
                        length++ // pasado de MAX_LINE la línea se descarta entera
                    }
                }
            }
            addLine(line, length)
        }

        private fun addLine(line: ByteArray, length: Int) {
            if (length == 0 || length > MAX_LINE) return
            val hash = hashOfLine(line, length)
            if (hash == NOT_A_DOMAIN) return
            if (count == hashes.size) {
                if (count < limit) hashes = hashes.copyOf(minOf(limit, count * 2)) else return
            }
            hashes[count++] = mix(hash)
            // Las listas se pisan entre sí: antes de dar por llena la tabla, sacar repetidos.
            if (count == limit) compact()
        }

        private fun compact() {
            hashes.sort(0, count)
            var kept = 0
            for (i in 0 until count) {
                if (kept == 0 || hashes[i] != hashes[kept - 1]) hashes[kept++] = hashes[i]
            }
            count = kept
        }

        fun build(): DomainBlockList {
            compact()
            return DomainBlockList(hashes.copyOf(count))
        }
    }

    companion object {
        val EMPTY = DomainBlockList(LongArray(0))

        private const val MAX_LINE = 512
        private const val NOT_A_DOMAIN = 0L
        private const val NEW_LINE = '\n'.code.toByte()

        // FNV-1a de 64 bits.
        private const val HASH_START = -0x340d631b7bdddcdbL
        private const val HASH_PRIME = 0x100000001b3L

        private fun step(hash: Long, char: Int): Long = (hash xor char.toLong()) * HASH_PRIME

        /** Reparte los bits de FNV, que con textos cortos quedan amontonados. */
        private fun mix(hash: Long): Long {
            var h = hash
            h = (h xor (h ushr 30)) * -0x40a7b892e31b1a47L
            h = (h xor (h ushr 27)) * -0x6b2fb644ecceee15L
            return h xor (h ushr 31)
        }

        private fun lower(char: Int): Int = if (char in 'A'.code..'Z'.code) char + 32 else char

        private fun isLetterOrDigit(char: Int): Boolean = char in 'a'.code..'z'.code || char in '0'.code..'9'.code

        /**
         * Resumen del dominio que trae la línea, o [NOT_A_DOMAIN]. Son las mismas reglas que
         * [AdBlocker.parseHostLine], sin crear ni un objeto por línea.
         */
        private fun hashOfLine(line: ByteArray, length: Int): Long {
            fun at(i: Int) = line[i].toInt() and 0xFF
            fun isSpace(i: Int) = at(i) <= ' '.code

            var end = 0
            while (end < length && at(end) != '#'.code) end++
            while (end > 0 && isSpace(end - 1)) end--
            var first = 0
            while (first < end && isSpace(first)) first++
            if (first == end || at(first) == '!'.code) return NOT_A_DOMAIN

            // "0.0.0.0 dominio.com" → la última palabra.
            var start = end
            while (start > first && !isSpace(start - 1)) start--
            if (end - start >= 2 && at(start) == '|'.code && at(start + 1) == '|'.code) start += 2
            if (end - start >= 2 && at(start) == '*'.code && at(start + 1) == '.'.code) start += 2
            if (end > start && at(start) == '.'.code) start++
            for (i in start until end) {
                if (at(i) == '^'.code || at(i) == '/'.code) {
                    end = i
                    break
                }
            }
            if (end > start && at(end - 1) == '.'.code) end--

            var hash = HASH_START
            var dots = 0
            var previous = '.'.code // el final del dominio se trata como un borde de etiqueta
            for (i in end - 1 downTo start) {
                val c = lower(at(i))
                when {
                    c == '.'.code -> {
                        if (previous == '.'.code || previous == '-'.code) return NOT_A_DOMAIN
                        dots++
                    }
                    c == '-'.code -> if (previous == '.'.code) return NOT_A_DOMAIN
                    !isLetterOrDigit(c) -> return NOT_A_DOMAIN
                }
                hash = step(hash, c)
                previous = c
            }
            if (dots == 0 || previous == '.'.code || previous == '-'.code) return NOT_A_DOMAIN
            if (hash == LOCAL_V4 || hash == ANY_V4) return NOT_A_DOMAIN
            return if (hash == NOT_A_DOMAIN) 1L else hash
        }

        private fun hashOf(domain: String): Long =
            domain.foldRight(HASH_START) { c, hash -> step(hash, c.code) }

        private val LOCAL_V4 = hashOf("127.0.0.1")
        private val ANY_V4 = hashOf("0.0.0.0")
    }
}
