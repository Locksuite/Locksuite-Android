package com.ejemplo.locksuite.util

import java.net.InetAddress
import java.security.SecureRandom
import java.util.Random

/**
 * Contesta, dentro del túnel, lo que no es DNS por UDP.
 *
 * El túnel captura las direcciones de los servidores DNS públicos (8.8.8.8, 1.1.1.1…) para que
 * nadie los use por afuera del filtro. Hasta el 30/12/2026 todo lo que llegaba a esas direcciones
 * y no era una consulta UDP se descartaba en silencio, y eso rompía cosas legítimas:
 *
 *  - **DNS por TCP.** Cuando una respuesta no entra en UDP, el sistema repite la consulta por TCP.
 *    Sin nadie del otro lado, ese dominio no abría nunca.
 *  - **"¿Hay internet?".** Muchísimas apps lo averiguan conectándose a `8.8.8.8:53` o haciéndole
 *    un ping. Con el paquete descartado decían "sin conexión" con la red andando perfecto.
 *  - **Intentos de DNS cifrado** (puertos 443 y 853): esperaban el timeout entero en vez de
 *    rendirse y usar el DNS normal, que es el filtrado.
 *
 * Ahora: TCP al puerto 53 se atiende y cada consulta pasa por **el mismo filtro** que las de UDP;
 * TCP a cualquier otro puerto se rechaza al instante (RST); el ping se contesta. Solo se dice
 * "hay conexión" si [isNetworkUsable], o sea si el sistema validó la red física.
 *
 * NO ES UN AGUJERO: nada de lo que llega acá sale a internet. Las conexiones terminan en LockSuite
 * y lo único que se reenvía son consultas DNS que ya pasaron por [onDnsQuery].
 *
 * Es un TCP mínimo —sin retransmisiones ni escalado de ventana— porque del otro lado está el
 * propio teléfono, por una interfaz que no pierde paquetes. Puro: se prueba en la JVM.
 */
internal class TunnelPacketResponder(
    private val mtu: Int,
    private val write: (ByteArray) -> Unit,
    private val isNetworkUsable: () -> Boolean,
    /** Recibe cada consulta DNS que llegó por TCP. No puede bloquear: tiene que encolarla. */
    private val onDnsQuery: (IpPacketParser.ParsedPacket) -> Unit,
    private val clockMs: () -> Long,
    private val random: Random = SecureRandom()
) {

    private data class Key(
        val clientIp: InetAddress,
        val clientPort: Int,
        val serverIp: InetAddress,
        val serverPort: Int
    )

    private class Connection(val key: Key, val isIpv6: Boolean, val initialSeq: Int, val clientInitialSeq: Int) {
        /** Próximo byte que se espera del cliente. */
        var expected = clientInitialSeq + 1
        /** Próximo byte a mandar, y el primero que el cliente todavía no confirmó. */
        var nextSeq = initialSeq + 1
        var unacked = initialSeq + 1
        var clientWindow = 0
        var segmentSize = 536
        var received = ByteArray(0)
        val outgoing = ArrayDeque<ByteArray>()
        var outgoingOffset = 0
        var pendingQueries = 0
        var clientClosed = false
        var closed = false
        var lastActivityMs = 0L
    }

    private val lock = Any()
    private val connections = LinkedHashMap<Key, Connection>()

    /** Procesa un paquete leído del túnel. Devuelve `false` si no era de los que atiende. */
    fun handle(buffer: ByteArray, length: Int): Boolean {
        val total = length.coerceAtMost(buffer.size)
        if (total < 20) return false
        return when ((buffer[0].toInt() and 0xFF) shr 4) {
            4 -> handleIpv4(buffer, total)
            6 -> handleIpv6(buffer, total)
            else -> false
        }
    }

    fun openConnections(): Int = synchronized(lock) { connections.size }

    private fun handleIpv4(b: ByteArray, length: Int): Boolean {
        val header = (b[0].toInt() and 0x0F) * 4
        if (header < 20 || length < header) return false
        if ((DnsWire.u16(b, 6) and 0x3FFF) != 0) return false // fragmentos
        val end = DnsWire.u16(b, 2).takeIf { it in header..length } ?: return false
        val source = b.copyOfRange(12, 16)
        val dest = b.copyOfRange(16, 20)
        return when (b[9].toInt() and 0xFF) {
            IpPacketBuilder.PROTO_TCP -> handleTcp(b, header, end, source, dest, isIpv6 = false)
            IpPacketBuilder.PROTO_ICMP -> handleEcho(b, header, end, source, dest, request = 8, reply = 0)
            else -> false
        }
    }

    private fun handleIpv6(b: ByteArray, length: Int): Boolean {
        if (length < 40) return false
        val end = (40 + DnsWire.u16(b, 4)).takeIf { it <= length } ?: return false
        val source = b.copyOfRange(8, 24)
        val dest = b.copyOfRange(24, 40)
        return when (b[6].toInt() and 0xFF) {
            IpPacketBuilder.PROTO_TCP -> handleTcp(b, 40, end, source, dest, isIpv6 = true)
            IpPacketBuilder.PROTO_ICMPV6 -> handleEcho(b, 40, end, source, dest, request = 128, reply = 129)
            else -> false
        }
    }

    private fun handleEcho(
        b: ByteArray, from: Int, end: Int, source: ByteArray, dest: ByteArray, request: Int, reply: Int
    ): Boolean {
        if (end - from < 8 || (b[from].toInt() and 0xFF) != request || b[from + 1].toInt() != 0) return false
        if (!isNetworkUsable()) return true
        val message = b.copyOfRange(from, end)
        message[0] = reply.toByte()
        write(IpPacketBuilder.icmp(dest, source, message))
        return true
    }

    private fun handleTcp(
        b: ByteArray, from: Int, end: Int, source: ByteArray, dest: ByteArray, isIpv6: Boolean
    ): Boolean {
        if (end - from < 20) return false
        val headerSize = ((b[from + 12].toInt() and 0xFF) shr 4) * 4
        if (headerSize < 20 || from + headerSize > end) return false
        val clientPort = DnsWire.u16(b, from)
        val serverPort = DnsWire.u16(b, from + 2)
        val seq = int32(b, from + 4)
        val ack = int32(b, from + 8)
        val flags = b[from + 13].toInt() and 0xFF
        val window = DnsWire.u16(b, from + 14)
        val dataStart = from + headerSize
        val dataLength = end - dataStart

        // El otro lado cortó: olvidarse y no contestar (contestar un RST con otro es un bucle).
        val key = Key(InetAddress.getByAddress(source), clientPort, InetAddress.getByAddress(dest), serverPort)
        if (flags and RST != 0) {
            synchronized(lock) { connections.remove(key)?.closed = true }
            return true
        }

        if (flags and SYN != 0) {
            if (serverPort != DNS_PORT) {
                reset(source, clientPort, dest, serverPort, seq + 1)
                return true
            }
            if (!isNetworkUsable()) return true
            synchronized(lock) { accept(key, isIpv6, b, from, headerSize, seq, window) }
            return true
        }

        synchronized(lock) {
            val conn = connections[key]
            if (conn == null) {
                // Una conexión que ya no existe (se venció, o el túnel se rehízo). Con datos se
                // avisa para que la app reconecte; una confirmación suelta no necesita respuesta.
                if (dataLength > 0 || flags and FIN != 0) {
                    reset(source, clientPort, dest, serverPort, seq + dataLength + (if (flags and FIN != 0) 1 else 0))
                }
                return true
            }
            conn.lastActivityMs = clockMs()
            conn.clientWindow = window
            if (flags and ACK != 0 && ack - conn.unacked > 0 && conn.nextSeq - ack >= 0) {
                conn.unacked = ack
            }
            if (dataLength > 0) {
                if (seq != conn.expected) {
                    // Repetido o fuera de orden: se recuerda hasta dónde se recibió.
                    send(conn, ACK)
                    return true
                }
                if (conn.received.size + dataLength > MAX_REQUEST_BYTES) {
                    abort(conn)
                    return true
                }
                conn.expected += dataLength
                conn.received = conn.received + b.copyOfRange(dataStart, end)
                send(conn, ACK)
                extractQueries(conn)
            }
            if (flags and FIN != 0 && !conn.clientClosed && seq + dataLength == conn.expected) {
                conn.expected += 1
                conn.clientClosed = true
                send(conn, ACK)
            }
            flush(conn)
        }
        return true
    }

    private fun accept(key: Key, isIpv6: Boolean, b: ByteArray, from: Int, headerSize: Int, seq: Int, window: Int) {
        val now = clockMs()
        val existing = connections[key]
        val conn = if (existing != null && existing.clientInitialSeq == seq) {
            existing // el cliente repitió el pedido de conexión: misma respuesta
        } else {
            connections.remove(key)?.closed = true
            purge(now)
            Connection(key, isIpv6, initialSeq = random.nextInt(), clientInitialSeq = seq).also { connections[key] = it }
        }
        conn.lastActivityMs = now
        conn.clientWindow = window
        val ownMss = mtu - (if (isIpv6) 60 else 40)
        conn.segmentSize = minOf(ownMss, clientMss(b, from + 20, from + headerSize)).coerceAtLeast(64)
        write(
            IpPacketBuilder.tcp(
                key.serverIp.address, key.serverPort, key.clientIp.address, key.clientPort,
                seq = conn.initialSeq, ack = conn.expected, flags = SYN or ACK, window = WINDOW,
                options = byteArrayOf(2, 4, (ownMss shr 8).toByte(), ownMss.toByte())
            )
        )
    }

    /** Saca las vencidas y, si igual no hay lugar, la que hace más que no se usa. */
    private fun purge(now: Long) {
        val it = connections.values.iterator()
        while (it.hasNext()) {
            val conn = it.next()
            if (now - conn.lastActivityMs > IDLE_MS) {
                conn.closed = true
                it.remove()
            }
        }
        while (connections.size >= MAX_CONNECTIONS) {
            val oldest = connections.values.minByOrNull { it.lastActivityMs } ?: return
            abort(oldest)
        }
    }

    /** DNS por TCP: cada mensaje viene precedido por su largo en 2 bytes. */
    private fun extractQueries(conn: Connection) {
        while (conn.received.size >= 2) {
            val size = DnsWire.u16(conn.received, 0)
            if (conn.received.size < 2 + size) return
            val query = conn.received.copyOfRange(2, 2 + size)
            conn.received = conn.received.copyOfRange(2 + size, conn.received.size)
            if (size < DnsWire.HEADER_SIZE) {
                abort(conn)
                return
            }
            conn.pendingQueries++
            onDnsQuery(
                IpPacketParser.ParsedPacket(
                    protocol = IpPacketBuilder.PROTO_TCP,
                    sourceIp = conn.key.clientIp,
                    sourcePort = conn.key.clientPort,
                    destIp = conn.key.serverIp,
                    destPort = conn.key.serverPort,
                    payload = query,
                    isIpv6 = conn.isIpv6,
                    reply = { response -> reply(conn, response) }
                )
            )
        }
    }

    private fun reply(conn: Connection, response: ByteArray) {
        synchronized(lock) {
            if (conn.pendingQueries > 0) conn.pendingQueries--
            if (conn.closed || response.size > 0xFFFF) return
            val framed = ByteArray(response.size + 2)
            framed[0] = (response.size shr 8).toByte()
            framed[1] = response.size.toByte()
            System.arraycopy(response, 0, framed, 2, response.size)
            conn.outgoing.addLast(framed)
            conn.lastActivityMs = clockMs()
            flush(conn)
        }
    }

    /** Manda lo pendiente hasta llenar la ventana del cliente; el resto sale con su próxima confirmación. */
    private fun flush(conn: Connection) {
        while (!conn.closed && conn.outgoing.isNotEmpty()) {
            val room = conn.clientWindow - (conn.nextSeq - conn.unacked)
            if (room <= 0) return
            val chunk = conn.outgoing.first()
            val size = minOf(chunk.size - conn.outgoingOffset, conn.segmentSize, room)
            send(conn, PSH or ACK, chunk, conn.outgoingOffset, size)
            conn.nextSeq += size
            conn.outgoingOffset += size
            if (conn.outgoingOffset == chunk.size) {
                conn.outgoing.removeFirst()
                conn.outgoingOffset = 0
            }
        }
        if (!conn.closed && conn.clientClosed && conn.pendingQueries == 0) {
            send(conn, FIN or ACK)
            conn.closed = true
            connections.remove(conn.key)
        }
    }

    private fun abort(conn: Connection) {
        conn.closed = true
        connections.remove(conn.key)
        send(conn, RST or ACK)
    }

    private fun send(conn: Connection, flags: Int, data: ByteArray = NO_DATA, offset: Int = 0, size: Int = 0) {
        write(
            IpPacketBuilder.tcp(
                conn.key.serverIp.address, conn.key.serverPort, conn.key.clientIp.address, conn.key.clientPort,
                seq = conn.nextSeq, ack = conn.expected, flags = flags, window = WINDOW,
                payload = data, payloadOffset = offset, payloadLength = size
            )
        )
    }

    private fun reset(client: ByteArray, clientPort: Int, server: ByteArray, serverPort: Int, ack: Int) {
        write(
            IpPacketBuilder.tcp(
                server, serverPort, client, clientPort,
                seq = 0, ack = ack, flags = RST or ACK, window = 0
            )
        )
    }

    /** Tamaño máximo de segmento que anuncia el cliente en su pedido de conexión. */
    private fun clientMss(b: ByteArray, from: Int, end: Int): Int {
        var pos = from
        while (pos < end) {
            when (b[pos].toInt() and 0xFF) {
                0 -> return DEFAULT_MSS
                1 -> pos++
                else -> {
                    if (pos + 1 >= end) return DEFAULT_MSS
                    val size = b[pos + 1].toInt() and 0xFF
                    if (size < 2 || pos + size > end) return DEFAULT_MSS
                    if (b[pos].toInt() == 2 && size == 4) return DnsWire.u16(b, pos + 2)
                    pos += size
                }
            }
        }
        return DEFAULT_MSS
    }

    private fun int32(b: ByteArray, i: Int): Int = (DnsWire.u16(b, i) shl 16) or DnsWire.u16(b, i + 2)

    companion object {
        private const val DNS_PORT = 53
        private const val FIN = 0x01
        private const val SYN = 0x02
        private const val RST = 0x04
        private const val PSH = 0x08
        private const val ACK = 0x10
        private const val WINDOW = 65_535
        private const val DEFAULT_MSS = 536
        private const val MAX_CONNECTIONS = 64
        private const val IDLE_MS = 30_000L
        /** Una consulta DNS nunca pasa de unos cientos de bytes; el resto es abuso. */
        private const val MAX_REQUEST_BYTES = 16_384
        private val NO_DATA = ByteArray(0)
    }
}
