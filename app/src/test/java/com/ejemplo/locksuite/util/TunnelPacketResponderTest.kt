package com.ejemplo.locksuite.util

import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelPacketResponderTest {

    private companion object {
        const val FIN = 0x01
        const val SYN = 0x02
        const val RST = 0x04
        const val ACK = 0x10
    }

    private class Segment(val seq: Int, val ack: Int, val flags: Int, val window: Int, val data: ByteArray)

    /** El teléfono de este lado del túnel: arma paquetes, valida los que vuelven. */
    private inner class Phone(clientText: String = "10.0.0.2", serverText: String = "8.8.8.8", val port: Int = 41000) {
        val client: ByteArray = InetAddress.getByName(clientText).address
        val server: ByteArray = InetAddress.getByName(serverText).address
        val header = if (client.size == 4) 20 else 40
        var seq = 1000
        var ack = 0

        fun send(flags: Int, data: ByteArray = ByteArray(0), window: Int = 60_000, to: Int = 53, at: Int = seq, mss: Int? = null): Boolean {
            val options = if (mss != null) byteArrayOf(2, 4, (mss shr 8).toByte(), mss.toByte()) else ByteArray(0)
            val p = IpPacketBuilder.tcp(client, port, server, to, at, ack, flags, window, options, data)
            return responder.handle(p, p.size)
        }

        fun read(packet: ByteArray): Segment {
            assertArrayEquals("viene del servidor", server, packet.copyOfRange(if (header == 20) 12 else 8, if (header == 20) 16 else 24))
            assertArrayEquals("va al teléfono", client, packet.copyOfRange(if (header == 20) 16 else 24, if (header == 20) 20 else 40))
            val tcp = packet.copyOfRange(header, packet.size)
            assertEquals("suma de control TCP", 0, IpPacketBuilder.transportChecksum(server, client, 6, tcp))
            assertEquals(port, DnsWire.u16(tcp, 2))
            val dataAt = ((tcp[12].toInt() and 0xFF) shr 4) * 4
            fun i32(i: Int) = (DnsWire.u16(tcp, i) shl 16) or DnsWire.u16(tcp, i + 2)
            return Segment(i32(4), i32(8), tcp[13].toInt() and 0xFF, DnsWire.u16(tcp, 14), tcp.copyOfRange(dataAt, tcp.size))
        }

        fun connect(mss: Int? = 1400, window: Int = 60_000) {
            send(SYN, mss = mss, window = window)
            val synAck = read(sent.removeAt(0))
            assertEquals(SYN or ACK, synAck.flags)
            assertEquals(seq + 1, synAck.ack)
            seq += 1
            ack = synAck.seq + 1
            send(ACK, window = window)
            assertTrue(sent.isEmpty())
        }

        fun framed(message: ByteArray) = byteArrayOf((message.size shr 8).toByte(), message.size.toByte()) + message
    }

    private val sent = mutableListOf<ByteArray>()
    private val queries = mutableListOf<IpPacketParser.ParsedPacket>()
    private var networkUp = true
    private var clock = 1_000L
    private val responder = TunnelPacketResponder(
        mtu = 4000,
        write = { sent += it },
        isNetworkUsable = { networkUp },
        onDnsQuery = { queries += it },
        clockMs = { clock },
        random = java.util.Random(3)
    )
    private val query = DnsWireTest.query("ejemplo.com")

    @Test
    fun laPruebaDeConexionA8888PasaSoloSiHayInternet() {
        Phone().connect()

        networkUp = false
        val otro = Phone(port = 41001)
        assertTrue(otro.send(SYN))
        assertTrue("sin red no se miente", sent.isEmpty())
    }

    @Test
    fun dnsPorTcpPasaPorElFiltroYVuelveEntero() {
        for (phone in listOf(Phone(), Phone("fd00::2", "2001:4860:4860::8888"))) {
            queries.clear(); sent.clear()
            phone.connect()
            phone.send(ACK, phone.framed(query))
            phone.seq += query.size + 2
            assertEquals(1, queries.size)
            assertArrayEquals(query, queries[0].payload)
            assertEquals(53, queries[0].destPort)
            assertEquals(phone.seq, phone.read(sent.removeAt(0)).ack)

            val grande = DnsWireTest.addressResponse(query, 600) // ~9,6 KB: varios segmentos
            queries[0].reply!!(grande)
            var got = ByteArray(0)
            while (sent.isNotEmpty()) {
                val s = phone.read(sent.removeAt(0))
                assertEquals("en orden y sin huecos", phone.ack + got.size, s.seq)
                assertTrue("respeta el segmento del cliente", s.data.size <= 1400)
                got += s.data
            }
            assertArrayEquals(phone.framed(grande), got)
        }
    }

    @Test
    fun unaConsultaPartidaEnPedazosSeArmaSola() {
        val phone = Phone()
        phone.connect()
        val bytes = phone.framed(query) + phone.framed(DnsWireTest.query("segunda.com"))
        bytes.forEach { b ->
            phone.send(ACK, byteArrayOf(b))
            phone.seq += 1
        }
        assertEquals(listOf("ejemplo.com", "segunda.com"), queries.map { DnsPacketParser.extractQueriedDomain(it.payload) })
    }

    @Test
    fun respetaLaVentanaDelCliente() {
        val phone = Phone()
        phone.connect(window = 1000)
        phone.send(ACK, phone.framed(query), window = 1000)
        phone.seq += query.size + 2
        sent.clear()
        val respuesta = DnsWireTest.addressResponse(query, 200)
        queries[0].reply!!(respuesta)
        assertEquals("solo lo que entra en la ventana", 1000, sent.sumOf { phone.read(it).data.size })
        var got = ByteArray(0)
        while (sent.isNotEmpty()) {
            sent.forEach { got += phone.read(it).data }
            sent.clear()
            phone.ack += got.size - (phone.ack - firstAck(phone))
            phone.send(ACK, window = 1000)
        }
        assertArrayEquals(phone.framed(respuesta), got)
    }

    private var firstAckValue: Int? = null
    private fun firstAck(phone: Phone): Int = firstAckValue ?: phone.ack.also { firstAckValue = it }

    @Test
    fun repetidosYFueraDeOrdenNoDuplicanConsultas() {
        val phone = Phone()
        phone.connect()
        val framed = phone.framed(query)
        phone.send(ACK, framed)
        phone.send(ACK, framed) // el mismo segmento otra vez
        phone.send(ACK, framed, at = phone.seq + 5_000) // del futuro
        assertEquals(1, queries.size)
        assertTrue(sent.map { phone.read(it) }.all { it.ack == phone.seq + framed.size })
    }

    @Test
    fun cierraProlijoDespuesDeContestar() {
        val phone = Phone()
        phone.connect()
        phone.send(ACK or FIN, phone.framed(query)) // manda la consulta y avisa que no manda más
        phone.seq += query.size + 3
        assertEquals("espera la respuesta antes de cerrar", 1, responder.openConnections())
        sent.clear()
        queries[0].reply!!(DnsWireTest.addressResponse(query, 1))
        val last = phone.read(sent.last())
        assertEquals(FIN or ACK, last.flags)
        assertEquals(phone.seq, last.ack)
        assertEquals(0, responder.openConnections())
        sent.clear()
        phone.send(ACK) // la confirmación final no despierta nada
        assertTrue(sent.isEmpty())
    }

    @Test
    fun dnsCifradoSeRechazaEnElActo() {
        for (puerto in listOf(443, 853, 80)) {
            sent.clear()
            val phone = Phone()
            assertTrue(phone.send(SYN, to = puerto))
            val p = sent.single()
            val s = phone.read(p)
            assertTrue(s.flags and RST != 0)
            assertEquals(phone.seq + 1, s.ack)
        }
        assertEquals(0, responder.openConnections())
        assertTrue(queries.isEmpty())
    }

    @Test
    fun datosParaUnaConexionOlvidadaAvisanQueSeCorto() {
        val phone = Phone()
        phone.send(ACK, phone.framed(query))
        assertTrue(phone.read(sent.single()).flags and RST != 0)
        assertTrue(queries.isEmpty())
        sent.clear()
        phone.send(RST)
        assertTrue("a un corte no se le contesta", sent.isEmpty())
    }

    @Test
    fun noCreceSinLimite() {
        repeat(500) { Phone(port = 20_000 + it).send(SYN); clock += 1 }
        assertTrue(responder.openConnections() <= 64)
        clock += 60_000
        Phone(port = 30_000).send(SYN)
        assertEquals("las viejas se van", 1, responder.openConnections())
    }

    @Test
    fun contestaElPingSoloConInternet() {
        val client = InetAddress.getByName("10.0.0.2").address
        val server = InetAddress.getByName("8.8.8.8").address
        val echo = byteArrayOf(8, 0, 0, 0, 0x12, 0x34, 0, 1, 1, 2, 3, 4, 5)
        val ping = IpPacketBuilder.icmp(client, server, echo)
        assertTrue(responder.handle(ping, ping.size))
        val back = sent.single()
        assertArrayEquals(server, back.copyOfRange(12, 16))
        assertEquals("respuesta de eco", 0, back[20].toInt())
        assertArrayEquals("mismo identificador, secuencia y datos", echo.copyOfRange(4, echo.size), back.copyOfRange(24, back.size))

        val client6 = InetAddress.getByName("fd00::2").address
        val server6 = InetAddress.getByName("2606:4700:4700::1111").address
        sent.clear()
        val ping6 = IpPacketBuilder.icmp(client6, server6, echo.copyOf().also { it[0] = 128.toByte() })
        assertTrue(responder.handle(ping6, ping6.size))
        val back6 = sent.single().let { it.copyOfRange(40, it.size) }
        assertEquals(129, back6[0].toInt() and 0xFF)
        assertEquals(0, IpPacketBuilder.transportChecksum(server6, client6, 58, back6))

        sent.clear()
        networkUp = false
        assertTrue(responder.handle(ping, ping.size))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun soportaBasuraSinExcepciones() {
        val random = java.util.Random(11)
        repeat(50_000) {
            val junk = ByteArray(random.nextInt(120)).also { random.nextBytes(it) }
            if (junk.size > 10) {
                junk[0] = if (random.nextBoolean()) 0x45 else 0x60
                if (random.nextBoolean()) junk[9] = 6
                if (random.nextBoolean()) junk[6] = if (random.nextBoolean()) 6 else 0
                junk[2] = 0; junk[3] = junk.size.toByte()
            }
            responder.handle(junk, junk.size)
        }
        assertTrue(responder.openConnections() <= 64)
    }

    @Test
    fun losDatagramasUdpSalenConSumasValidas() {
        for ((a, b) in listOf("8.8.8.8" to "10.0.0.2", "fd00::1" to "fd00::2")) {
            for (size in listOf(12, 13, 512, 3001)) {
                val from = InetAddress.getByName(a)
                val to = InetAddress.getByName(b)
                val data = ByteArray(size) { (it * 7).toByte() }
                val packet = IpPacketBuilder.udp(from.address, 53, to.address, 40_000, data)
                val parsed = IpPacketParser.parse(packet, packet.size)
                assertNotNull(parsed)
                assertEquals(from, parsed!!.sourceIp)
                assertEquals(to, parsed.destIp)
                assertArrayEquals(data, parsed.payload)
                val header = if (from.address.size == 4) 20 else 40
                assertEquals(0, IpPacketBuilder.transportChecksum(from.address, to.address, 17, packet.copyOfRange(header, packet.size)))
                if (header == 20) {
                    var sum = 0
                    for (i in 0 until 20 step 2) sum += DnsWire.u16(packet, i)
                    while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
                    assertEquals("suma de la cabecera IPv4", 0xFFFF, sum)
                }
            }
        }
        assertFalse(responder.handle(ByteArray(10), 10))
    }
}
