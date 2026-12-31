package com.ejemplo.locksuite.util

import java.net.InetAddress

object IpPacketParser {
    const val PROTO_UDP = 17

    data class ParsedPacket(
        val protocol: Int,
        val sourceIp: InetAddress,
        val sourcePort: Int,
        val destIp: InetAddress,
        val destPort: Int,
        val payload: ByteArray,
        val isIpv6: Boolean = false,
        /**
         * Por dónde contestar cuando la consulta no llegó por UDP (DNS por TCP, ver
         * [TunnelPacketResponder]). `null` = lo normal: un datagrama UDP de vuelta al túnel.
         */
        val reply: ((ByteArray) -> Unit)? = null
    )

    /**
     * Parsea un paquete binario IPv4 o IPv6 UDP.
     * Ignora cualquier otro protocolo (ej. TCP) para mayor eficiencia del túnel.
     */
    fun parse(buffer: ByteArray, length: Int): ParsedPacket? {
        val safeLen = length.coerceAtMost(buffer.size)
        if (safeLen < 20) return null

        val versionAndIhl = buffer[0].toInt() and 0xFF
        val version = versionAndIhl shr 4

        if (version == 4) {
            val ihl = versionAndIhl and 0x0F
            val ipHeaderLength = ihl * 4
            if (ipHeaderLength < 20 || safeLen < ipHeaderLength) return null

            val protocol = buffer[9].toInt() and 0xFF
            if (protocol != PROTO_UDP) return null // Solo UDP

            // Rechazar fragmentos IPv4 (MF=1 o offset != 0): no contienen datagrama UDP completo
            val flagsAndFragOffset = ((buffer[6].toInt() and 0xFF) shl 8) or (buffer[7].toInt() and 0xFF)
            if ((flagsAndFragOffset and 0x3FFF) != 0) return null

            val sourceIp = InetAddress.getByAddress(buffer.copyOfRange(12, 16))
            val destIp = InetAddress.getByAddress(buffer.copyOfRange(16, 20))

            val udpHeaderLength = 8
            if (safeLen < ipHeaderLength + udpHeaderLength) return null

            val sourcePort = ((buffer[ipHeaderLength].toInt() and 0xFF) shl 8) or
                              (buffer[ipHeaderLength + 1].toInt() and 0xFF)
            val destPort = ((buffer[ipHeaderLength + 2].toInt() and 0xFF) shl 8) or
                            (buffer[ipHeaderLength + 3].toInt() and 0xFF)
            val udpLength = ((buffer[ipHeaderLength + 4].toInt() and 0xFF) shl 8) or
                             (buffer[ipHeaderLength + 5].toInt() and 0xFF)
            if (udpLength < udpHeaderLength) return null

            val payloadStart = ipHeaderLength + udpHeaderLength
            if (payloadStart > safeLen) return null
            if (ipHeaderLength + udpLength > safeLen) return null
            val payloadEnd = ipHeaderLength + udpLength
            if (payloadEnd < payloadStart) return null
            val payload = buffer.copyOfRange(payloadStart, payloadEnd)

            return ParsedPacket(protocol, sourceIp, sourcePort, destIp, destPort, payload, isIpv6 = false)
        } else if (version == 6) {
            if (safeLen < 40) return null

            val nextHeader = buffer[6].toInt() and 0xFF
            if (nextHeader != PROTO_UDP) return null // Solo UDP

            val sourceIp = InetAddress.getByAddress(buffer.copyOfRange(8, 24))
            val destIp = InetAddress.getByAddress(buffer.copyOfRange(24, 40))

            val ipHeaderLength = 40
            val udpHeaderLength = 8
            if (safeLen < ipHeaderLength + udpHeaderLength) return null

            val sourcePort = ((buffer[ipHeaderLength].toInt() and 0xFF) shl 8) or
                              (buffer[ipHeaderLength + 1].toInt() and 0xFF)
            val destPort = ((buffer[ipHeaderLength + 2].toInt() and 0xFF) shl 8) or
                            (buffer[ipHeaderLength + 3].toInt() and 0xFF)
            val udpLength = ((buffer[ipHeaderLength + 4].toInt() and 0xFF) shl 8) or
                             (buffer[ipHeaderLength + 5].toInt() and 0xFF)
            if (udpLength < udpHeaderLength) return null

            val payloadStart = ipHeaderLength + udpHeaderLength
            if (payloadStart > safeLen) return null
            if (ipHeaderLength + udpLength > safeLen) return null
            val payloadEnd = ipHeaderLength + udpLength
            if (payloadEnd < payloadStart) return null
            val payload = buffer.copyOfRange(payloadStart, payloadEnd)

            return ParsedPacket(PROTO_UDP, sourceIp, sourcePort, destIp, destPort, payload, isIpv6 = true)
        }

        return null
    }
}

