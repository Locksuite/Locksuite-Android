package com.ejemplo.locksuite.util

/**
 * Arma los paquetes que LockSuite escribe en el túnel (IPv4 e IPv6), con sus sumas de control.
 *
 * Un solo lugar para UDP (respuestas DNS), TCP e ICMP ([TunnelPacketResponder]). Puro: se prueba
 * en la JVM recalculando las sumas.
 */
internal object IpPacketBuilder {

    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17
    const val PROTO_ICMPV6 = 58

    private const val IPV4_HEADER = 20
    private const val IPV6_HEADER = 40

    /** Datagrama UDP completo de [sourceIp]:[sourcePort] a [destIp]:[destPort]. */
    fun udp(
        sourceIp: ByteArray,
        sourcePort: Int,
        destIp: ByteArray,
        destPort: Int,
        payload: ByteArray
    ): ByteArray {
        val segment = ByteArray(8 + payload.size)
        putU16(segment, 0, sourcePort)
        putU16(segment, 2, destPort)
        putU16(segment, 4, segment.size)
        System.arraycopy(payload, 0, segment, 8, payload.size)
        // En UDP una suma de 0 significa "sin calcular", así que el valor 0 se manda como 0xFFFF.
        val sum = transportChecksum(sourceIp, destIp, PROTO_UDP, segment)
        putU16(segment, 6, if (sum == 0) 0xFFFF else sum)
        return wrap(sourceIp, destIp, PROTO_UDP, segment)
    }

    /** Segmento TCP. [options] tiene que ser múltiplo de 4 bytes. */
    fun tcp(
        sourceIp: ByteArray,
        sourcePort: Int,
        destIp: ByteArray,
        destPort: Int,
        seq: Int,
        ack: Int,
        flags: Int,
        window: Int,
        options: ByteArray = EMPTY,
        payload: ByteArray = EMPTY,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size
    ): ByteArray {
        require(options.size % 4 == 0)
        val headerSize = 20 + options.size
        val segment = ByteArray(headerSize + payloadLength)
        putU16(segment, 0, sourcePort)
        putU16(segment, 2, destPort)
        putInt(segment, 4, seq)
        putInt(segment, 8, ack)
        segment[12] = ((headerSize / 4) shl 4).toByte()
        segment[13] = flags.toByte()
        putU16(segment, 14, window)
        System.arraycopy(options, 0, segment, 20, options.size)
        System.arraycopy(payload, payloadOffset, segment, headerSize, payloadLength)
        putU16(segment, 16, transportChecksum(sourceIp, destIp, PROTO_TCP, segment))
        return wrap(sourceIp, destIp, PROTO_TCP, segment)
    }

    /** Mensaje ICMP (IPv4) o ICMPv6 ya armado, con la suma en cero: acá se calcula y se envuelve. */
    fun icmp(sourceIp: ByteArray, destIp: ByteArray, message: ByteArray): ByteArray {
        val body = message.copyOf()
        putU16(body, 2, 0)
        if (sourceIp.size == 4) {
            // ICMP de IPv4 no lleva pseudo-cabecera; el de IPv6 sí.
            putU16(body, 2, fold(sum16(body, 0, body.size, 0L)))
            return wrap(sourceIp, destIp, PROTO_ICMP, body)
        }
        putU16(body, 2, transportChecksum(sourceIp, destIp, PROTO_ICMPV6, body))
        return wrap(sourceIp, destIp, PROTO_ICMPV6, body)
    }

    private fun wrap(sourceIp: ByteArray, destIp: ByteArray, protocol: Int, body: ByteArray): ByteArray {
        if (sourceIp.size == 4) {
            val packet = ByteArray(IPV4_HEADER + body.size)
            packet[0] = 0x45 // versión 4, cabecera de 20 bytes
            putU16(packet, 2, packet.size)
            packet[8] = 64 // TTL
            packet[9] = protocol.toByte()
            System.arraycopy(sourceIp, 0, packet, 12, 4)
            System.arraycopy(destIp, 0, packet, 16, 4)
            putU16(packet, 10, fold(sum16(packet, 0, IPV4_HEADER, 0L)))
            System.arraycopy(body, 0, packet, IPV4_HEADER, body.size)
            return packet
        }
        val packet = ByteArray(IPV6_HEADER + body.size)
        packet[0] = 0x60 // versión 6
        putU16(packet, 4, body.size)
        packet[6] = protocol.toByte()
        packet[7] = 64 // saltos
        System.arraycopy(sourceIp, 0, packet, 8, 16)
        System.arraycopy(destIp, 0, packet, 24, 16)
        System.arraycopy(body, 0, packet, IPV6_HEADER, body.size)
        return packet
    }

    /**
     * Suma de control de UDP/TCP/ICMPv6 sobre la pseudo-cabecera y [segment]. Con el campo de la
     * suma en cero devuelve el valor a escribir; sobre un paquete ya armado devuelve 0 si es válido.
     */
    fun transportChecksum(sourceIp: ByteArray, destIp: ByteArray, protocol: Int, segment: ByteArray): Int {
        var sum = sum16(sourceIp, 0, sourceIp.size, 0L)
        sum = sum16(destIp, 0, destIp.size, sum)
        sum += protocol
        sum += segment.size
        return fold(sum16(segment, 0, segment.size, sum))
    }

    private fun sum16(b: ByteArray, from: Int, length: Int, initial: Long): Long {
        var sum = initial
        var i = from
        val end = from + length
        while (i + 1 < end) {
            sum += ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xFF) shl 8
        return sum
    }

    private fun fold(value: Long): Int {
        var sum = value
        while (sum shr 16 != 0L) sum = (sum and 0xFFFFL) + (sum shr 16)
        return sum.toInt().inv() and 0xFFFF
    }

    private fun putU16(b: ByteArray, i: Int, value: Int) {
        b[i] = (value shr 8).toByte()
        b[i + 1] = value.toByte()
    }

    private fun putInt(b: ByteArray, i: Int, value: Int) {
        b[i] = (value ushr 24).toByte()
        b[i + 1] = (value ushr 16).toByte()
        b[i + 2] = (value ushr 8).toByte()
        b[i + 3] = value.toByte()
    }

    private val EMPTY = ByteArray(0)
}
