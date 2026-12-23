package com.ejemplo.locksuite.store.fdfe

import java.io.ByteArrayOutputStream

/**
 * Codificador/decodificador Protobuf wire-format mínimo, en Kotlin puro.
 * Sin reflexión, sin dependencias externas, seguro para R8 (`isMinifyEnabled = true`)
 * y compatible desde Android API 24.
 */
object ProtoWire {

    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    const val MAX_DEPTH = 16

    class Reader(
        private val data: ByteArray,
        start: Int = 0,
        private val end: Int = data.size
    ) {
        var pos: Int = start
            private set

        init {
            require(start >= 0 && end >= start && end <= data.size) {
                "Rango inválido para ProtoWire.Reader"
            }
        }

        fun hasRemaining(): Boolean = pos < end

        /** Lee el siguiente tag o devuelve 0 al alcanzar el final del rango. */
        fun readTag(): Int {
            if (pos >= end) return 0
            val v = readVarint()
            if (v == 0L) return 0
            return v.toInt()
        }

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            var count = 0
            while (count < 10) {
                if (pos >= end) {
                    throw IllegalArgumentException("Varint truncado en ProtoWire")
                }
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                count++
            }
            throw IllegalArgumentException("Varint excede 10 bytes en ProtoWire")
        }

        fun readBool(): Boolean = readVarint() != 0L

        fun readInt32(): Int = readVarint().toInt()

        fun readInt64(): Long = readVarint()

        fun readBytes(): ByteArray {
            val lenLong = readVarint()
            if (lenLong < 0L || lenLong > (end - pos).toLong()) {
                throw IllegalArgumentException("Longitud inválida en ProtoWire: $lenLong")
            }
            val len = lenLong.toInt()
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        fun readString(): String = String(readBytes(), Charsets.UTF_8)

        fun skip(wireType: Int) {
            when (wireType) {
                WIRE_VARINT -> readVarint()
                WIRE_FIXED64 -> {
                    if (end - pos < 8) throw IllegalArgumentException("fixed64 truncado en ProtoWire")
                    pos += 8
                }
                WIRE_LENGTH_DELIMITED -> {
                    val lenLong = readVarint()
                    if (lenLong < 0L || lenLong > (end - pos).toLong()) {
                        throw IllegalArgumentException("Longitud truncada al saltar campo: $lenLong")
                    }
                    pos += lenLong.toInt()
                }
                WIRE_FIXED32 -> {
                    if (end - pos < 4) throw IllegalArgumentException("fixed32 truncado en ProtoWire")
                    pos += 4
                }
                else -> throw IllegalArgumentException("Wire type no soportado en ProtoWire: $wireType")
            }
        }
    }

    class Writer {
        private val out = ByteArrayOutputStream()

        fun writeVarint(value: Long) {
            var v = value
            while ((v and 0x7FL.inv()) != 0L) {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
            out.write(v.toInt() and 0x7F)
        }

        fun writeTag(fieldNumber: Int, wireType: Int) {
            require(fieldNumber > 0) { "fieldNumber inválido: $fieldNumber" }
            writeVarint(((fieldNumber shl 3) or (wireType and 0x07)).toLong())
        }

        fun writeBool(fieldNumber: Int, value: Boolean) {
            writeTag(fieldNumber, WIRE_VARINT)
            writeVarint(if (value) 1L else 0L)
        }

        fun writeBytes(fieldNumber: Int, bytes: ByteArray) {
            writeTag(fieldNumber, WIRE_LENGTH_DELIMITED)
            writeVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun writeString(fieldNumber: Int, value: String) {
            writeBytes(fieldNumber, value.toByteArray(Charsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    fun fieldNumber(tag: Int): Int = tag ushr 3

    fun wireType(tag: Int): Int = tag and 0x07

    /**
     * Codifica `BulkDetailsRequest` para `POST /fdfe/bulkDetails`:
     *   1: repeated string docid
     *   2: optional bool includeChildDocs
     *   3: optional bool includeDetails
     */
    fun encodeBulkDetailsRequest(packages: List<String>): ByteArray {
        val w = Writer()
        for (pkg in packages) {
            val clean = pkg.trim()
            if (clean.isNotEmpty()) {
                w.writeString(1, clean)
            }
        }
        w.writeBool(2, false)
        w.writeBool(3, true)
        return w.toByteArray()
    }
}
