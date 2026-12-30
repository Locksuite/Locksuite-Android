package com.ejemplo.locksuite.util

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer

class NetworkForwarderTest {

    // Helper to build a DNS question for "test.com"
    // Format: \x04test\x03com\x00 (total 10 bytes)
    // QTYPE: 2 bytes
    // QCLASS: 2 bytes (0x0001)
    private fun buildDnsPayload(qtype: Short, addEdns: Boolean = false): ByteArray {
        val domainBytes = byteArrayOf(
            4, 't'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0
        )
        val questionSize = domainBytes.size + 4 // domain + qtype (2) + qclass (2)
        val ednsSize = if (addEdns) 11 else 0 // OPT RR size is 11 bytes

        val buffer = ByteBuffer.allocate(12 + questionSize + ednsSize)
        
        // Transaction ID: 0x1234
        buffer.putShort(0x1234.toShort())
        // Flags: Standard query, recursion desired (0x0100)
        buffer.putShort(0x0100.toShort())
        // QDCOUNT = 1
        buffer.putShort(1.toShort())
        // ANCOUNT, NSCOUNT, ARCOUNT = 0
        buffer.putShort(0.toShort())
        buffer.putShort(0.toShort())
        
        // We set ARCOUNT to 1 if EDNS is present (header offset 10)
        buffer.putShort(10, (if (addEdns) 1 else 0).toShort())

        // Question name
        buffer.put(12, domainBytes)
        // QTYPE
        buffer.putShort(12 + domainBytes.size, qtype)
        // QCLASS
        buffer.putShort(12 + domainBytes.size + 2, 1.toShort()) // IN

        if (addEdns) {
            val optOffset = 12 + questionSize
            // OPT pseudo-RR: name = 0 (root)
            buffer.put(optOffset, 0.toByte())
            // type = 41 (OPT)
            buffer.putShort(optOffset + 1, 41.toShort())
            // class = 4096 (UDP payload size)
            buffer.putShort(optOffset + 3, 4096.toShort())
            // TTL / Ext RCODE & flags = 0
            buffer.putInt(optOffset + 5, 0)
            // RD_LEN = 0
            buffer.putShort(optOffset + 9, 0.toShort())
        }

        return buffer.array()
    }

    @Test
    fun testBlockedDnsResponseIPv4_A_Record() {
        val payload = buildDnsPayload(1) // QTYPE = 1 (A)
        val parsedPacket = IpPacketParser.ParsedPacket(
            protocol = IpPacketParser.PROTO_UDP,
            sourceIp = InetAddress.getByName("192.168.1.5"),
            sourcePort = 12345,
            destIp = InetAddress.getByName("8.8.8.8"),
            destPort = 53,
            payload = payload,
            isIpv6 = false
        )

        val tempFile = File.createTempFile("dns_test_ipv4_a", ".bin")
        tempFile.deleteOnExit()
        
        val fos = FileOutputStream(tempFile)
        NetworkForwarder.sendBlockedDnsResponse(
            parsedPacket,
            fos
        )
        fos.close()

        val responseBytes = tempFile.readBytes()
        assertTrue("Response should not be empty", responseBytes.isNotEmpty())

        val parsedResponse = IpPacketParser.parse(responseBytes, responseBytes.size)
        assertNotNull("Response should be a valid UDP packet", parsedResponse)
        
        // Check IPs and ports (they should be swapped)
        assertEquals(InetAddress.getByName("8.8.8.8"), parsedResponse!!.sourceIp)
        assertEquals(InetAddress.getByName("192.168.1.5"), parsedResponse.destIp)
        assertEquals(53, parsedResponse.sourcePort)
        assertEquals(12345, parsedResponse.destPort)

        val dnsResponsePayload = parsedResponse.payload
        val dnsBuffer = ByteBuffer.wrap(dnsResponsePayload)

        // Transaction ID
        assertEquals(0x1234.toShort(), dnsBuffer.getShort())
        // Flags: Response, No Error, RD=1, RA=1 (0x8180)
        val flags = dnsBuffer.getShort().toInt() and 0xFFFF
        assertEquals(0x8180, flags)
        // QDCOUNT = 1
        assertEquals(1.toShort(), dnsBuffer.getShort())
        // ANCOUNT = 1
        assertEquals(1.toShort(), dnsBuffer.getShort())
        // NSCOUNT, ARCOUNT = 0
        assertEquals(0.toShort(), dnsBuffer.getShort())
        assertEquals(0.toShort(), dnsBuffer.getShort())

        // Question: name (10 bytes) + qtype (2) + qclass (2) = 14 bytes
        val questionName = ByteArray(10)
        dnsBuffer.get(questionName)
        assertArrayEquals(byteArrayOf(
            4, 't'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0
        ), questionName)
        assertEquals(1.toShort(), dnsBuffer.getShort()) // QTYPE = A
        assertEquals(1.toShort(), dnsBuffer.getShort()) // QCLASS = IN

        // Answer Section: Name (pointer 0xC00C) + TYPE (2) + CLASS (2) + TTL (4) + RDLENGTH (2) + RDATA (4 bytes of 0.0.0.0)
        assertEquals(0xC00C.toShort(), dnsBuffer.getShort()) // Pointer to name
        assertEquals(1.toShort(), dnsBuffer.getShort()) // TYPE = A
        assertEquals(1.toShort(), dnsBuffer.getShort()) // CLASS = IN
        assertEquals(60, dnsBuffer.getInt()) // TTL = 60
        assertEquals(4.toShort(), dnsBuffer.getShort()) // RDLENGTH = 4
        
        val ipAddress = ByteArray(4)
        dnsBuffer.get(ipAddress)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), ipAddress) // IP = 0.0.0.0
    }

    @Test
    fun testBlockedDnsResponseIPv6_AAAA_Record_With_EDNS() {
        // Query for AAAA (28) with EDNS (addEdns = true)
        val payload = buildDnsPayload(28, addEdns = true)
        val parsedPacket = IpPacketParser.ParsedPacket(
            protocol = IpPacketParser.PROTO_UDP,
            sourceIp = InetAddress.getByName("2001:db8::1"),
            sourcePort = 12345,
            destIp = InetAddress.getByName("2001:4860:4860::8888"),
            destPort = 53,
            payload = payload,
            isIpv6 = true
        )

        val tempFile = File.createTempFile("dns_test_ipv6_aaaa", ".bin")
        tempFile.deleteOnExit()
        
        val fos = FileOutputStream(tempFile)
        NetworkForwarder.sendBlockedDnsResponse(
            parsedPacket,
            fos
        )
        fos.close()

        val responseBytes = tempFile.readBytes()
        assertTrue("Response should not be empty", responseBytes.isNotEmpty())

        val parsedResponse = IpPacketParser.parse(responseBytes, responseBytes.size)
        assertNotNull("Response should be parsed as a valid UDP packet", parsedResponse)
        assertTrue("Response should be IPv6", parsedResponse!!.isIpv6)
        
        // Check IPs and ports
        assertEquals(InetAddress.getByName("2001:4860:4860::8888"), parsedResponse.sourceIp)
        assertEquals(InetAddress.getByName("2001:db8::1"), parsedResponse.destIp)

        val dnsResponsePayload = parsedResponse.payload
        val dnsBuffer = ByteBuffer.wrap(dnsResponsePayload)

        // Transaction ID
        assertEquals(0x1234.toShort(), dnsBuffer.getShort())
        // Flags
        val flags = dnsBuffer.getShort().toInt() and 0xFFFF
        assertEquals(0x8180, flags)
        // QDCOUNT = 1
        assertEquals(1.toShort(), dnsBuffer.getShort())
        // ANCOUNT = 1
        assertEquals(1.toShort(), dnsBuffer.getShort())
        // NSCOUNT, ARCOUNT = 0 (EDNS OPT should be stripped from response)
        assertEquals(0.toShort(), dnsBuffer.getShort())
        assertEquals(0.toShort(), dnsBuffer.getShort())

        // Question Name & QTYPE & QCLASS
        val questionName = ByteArray(10)
        dnsBuffer.get(questionName)
        assertEquals(28.toShort(), dnsBuffer.getShort()) // QTYPE = AAAA (28)
        assertEquals(1.toShort(), dnsBuffer.getShort()) // QCLASS = IN

        // Answer Section: Name (pointer 0xC00C) + TYPE (28) + CLASS (1) + TTL (60) + RDLENGTH (16) + RDATA (16 bytes of ::)
        assertEquals(0xC00C.toShort(), dnsBuffer.getShort())
        assertEquals(28.toShort(), dnsBuffer.getShort()) // TYPE = AAAA
        assertEquals(1.toShort(), dnsBuffer.getShort()) // CLASS = IN
        assertEquals(60, dnsBuffer.getInt())
        assertEquals(16.toShort(), dnsBuffer.getShort()) // RDLENGTH = 16
        
        val ipAddress = ByteArray(16)
        dnsBuffer.get(ipAddress)
        assertArrayEquals(ByteArray(16), ipAddress) // IP = :: (all zeros)
        
        // Verify that there are no remaining bytes in the buffer (meaning the EDNS OPT record was completely stripped)
        assertFalse("Should have no extra bytes", dnsBuffer.hasRemaining())
    }

    @Test
    fun isTunnelAddress_handlesStandardAndExpandedIpv6() {
        assertTrue(NetworkForwarder.isTunnelAddress(InetAddress.getByName("10.0.0.1")))
        assertTrue(NetworkForwarder.isTunnelAddress(InetAddress.getByName("10.0.0.2")))
        assertTrue(NetworkForwarder.isTunnelAddress(InetAddress.getByName("fd00::1")))
        assertTrue(NetworkForwarder.isTunnelAddress(InetAddress.getByName("fd00::2")))
        assertTrue(NetworkForwarder.isTunnelAddress(InetAddress.getByName("fd00:0:0:0:0:0:0:1")))
        assertTrue(NetworkForwarder.isTunnelAddress(InetAddress.getByName("fd00:0000:0000:0000:0000:0000:0000:0002")))

        assertFalse(NetworkForwarder.isTunnelAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(NetworkForwarder.isTunnelAddress(InetAddress.getByName("10.0.0.3")))
        assertFalse(NetworkForwarder.isTunnelAddress(InetAddress.getByName("fd00::3")))
        assertFalse(NetworkForwarder.isTunnelAddress(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun isUsableResolver_rejectsSpecialAndTunnelAddresses() {
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("127.0.0.1")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("::1")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("0.0.0.0")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("::")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("169.254.1.1")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("fe80::1")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("fd00:0:0:0:0:0:0:1")))

        assertTrue(NetworkForwarder.isUsableResolver(InetAddress.getByName("8.8.8.8")))
        assertTrue(NetworkForwarder.isUsableResolver(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun buildTruncatedDnsResponse_setsTcBitAndClearsAnswers() {
        val query = buildDnsPayload(1, addEdns = true)
        val upstreamHeader = byteArrayOf(
            0x12, 0x34, 0x81.toByte(), 0x80.toByte(),
            0x00, 0x01, 0x00, 0x10, 0x00, 0x00, 0x00, 0x01
        )
        val truncated = NetworkForwarder.buildTruncatedDnsResponse(query, upstreamHeader)
        assertNotNull(truncated)
        val buf = ByteBuffer.wrap(truncated!!)
        assertEquals(0x1234.toShort(), buf.getShort()) // Transaction ID preserved
        val flags = buf.getShort().toInt() and 0xFFFF
        assertTrue("QR bit must be 1", (flags and 0x8000) != 0)
        assertTrue("TC bit must be 1", (flags and 0x0200) != 0)
        assertEquals(1.toShort(), buf.getShort()) // QDCOUNT = 1
        assertEquals(0.toShort(), buf.getShort()) // ANCOUNT = 0
        assertEquals(0.toShort(), buf.getShort()) // NSCOUNT = 0
        assertEquals(0.toShort(), buf.getShort()) // ARCOUNT = 0
        assertEquals("test.com", DnsPacketParser.extractQueriedDomain(query))
        // Question bytes (14 bytes for test.com + qtype + qclass) follow 12-byte header
        assertEquals(12 + 14, truncated.size)
    }

    @Test
    fun isUsableResolver_rejectsIpv6SiteLocalDummyAndAllowsPrivateIpv4() {
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("fec0:0:0:ffff::1")))
        assertFalse(NetworkForwarder.isUsableResolver(InetAddress.getByName("fec0::1")))

        assertTrue(NetworkForwarder.isUsableResolver(InetAddress.getByName("192.168.1.1")))
        assertTrue(NetworkForwarder.isUsableResolver(InetAddress.getByName("10.0.0.53")))
        assertTrue(NetworkForwarder.isUsableResolver(InetAddress.getByName("172.16.0.1")))
    }

    @Test
    fun isUnreachableNetworkError_detectsRouteFailuresAndIgnoresTimeout() {
        assertTrue(NetworkForwarder.isUnreachableNetworkError(java.net.NoRouteToHostException("No route to host")))
        assertTrue(
            NetworkForwarder.isUnreachableNetworkError(
                java.net.SocketException("sendto failed: ENETUNREACH (Network is unreachable)")
            )
        )
        assertTrue(
            NetworkForwarder.isUnreachableNetworkError(
                java.io.IOException("outer", java.net.SocketException("sendto failed: EHOSTUNREACH"))
            )
        )
        assertFalse(NetworkForwarder.isUnreachableNetworkError(java.net.SocketTimeoutException("Receive timed out")))
    }

    @Test
    fun isIpv6OnlyAddresses_detectsPureIpv6AndExcludesDualStackOrLinkLocal() {
        assertTrue(NetworkForwarder.isIpv6OnlyAddresses(listOf(InetAddress.getByName("2800:810:123::4"))))
        assertTrue(
            NetworkForwarder.isIpv6OnlyAddresses(
                listOf(InetAddress.getByName("fe80::1"), InetAddress.getByName("2001:db8::1"))
            )
        )
        assertTrue(
            NetworkForwarder.isIpv6OnlyAddresses(
                listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("fd12::1"))
            )
        )

        assertFalse(NetworkForwarder.isIpv6OnlyAddresses(emptyList()))
        assertFalse(NetworkForwarder.isIpv6OnlyAddresses(listOf(InetAddress.getByName("192.168.1.5"))))
        assertFalse(
            NetworkForwarder.isIpv6OnlyAddresses(
                listOf(InetAddress.getByName("10.0.0.5"), InetAddress.getByName("2800:810:123::4"))
            )
        )
        assertFalse(NetworkForwarder.isIpv6OnlyAddresses(listOf(InetAddress.getByName("fe80::1"))))
        assertFalse(NetworkForwarder.isIpv6OnlyAddresses(listOf(InetAddress.getByName("fec0::1"))))
    }

    private fun ip(text: String) = InetAddress.getByName(text)

    @Test
    fun pickNetworkServers_usaHastaDosDeLaRedConIpv4Adelante() {
        assertEquals(
            listOf(ip("200.42.0.111"), ip("200.42.0.112")),
            NetworkForwarder.pickNetworkServers(
                listOf(ip("2800:810::53"), ip("200.42.0.111"), ip("200.42.0.111"), ip("200.42.0.112"))
            )
        )
        assertEquals(
            "nunca el DNS del propio túnel ni direcciones locales",
            listOf(ip("192.168.1.1")),
            NetworkForwarder.pickNetworkServers(
                listOf(ip("10.0.0.1"), ip("fd00::1"), ip("127.0.0.1"), ip("fe80::1"), ip("192.168.1.1"))
            )
        )
        assertTrue(NetworkForwarder.pickNetworkServers(emptyList()).isEmpty())
    }

    @Test
    fun planAttempts_primeroLaRedDespuesLosPublicosYLosLentosAlFinal() {
        val router = ip("192.168.1.1")
        val normal = NetworkForwarder.planAttempts(listOf(router), canBind = true) { false }
        assertEquals(router, normal.first().server)
        assertTrue("el DNS de la red sale atado a la red", normal.first().bound)
        assertEquals(ip("8.8.8.8"), normal[1].server)
        assertTrue(normal[1].bound)
        assertFalse("del tercero en adelante, por la ruta del sistema", normal[2].bound)
        assertEquals("sin repetidos", normal.size, normal.map { it.server }.distinct().size)

        val conRouterLento = NetworkForwarder.planAttempts(listOf(router), canBind = true) { it == router }
        assertEquals(ip("8.8.8.8"), conRouterLento.first().server)
        assertEquals("no se lo descarta, va al final", router, conRouterLento.last().server)
        assertTrue("y sigue atado a su red", conRouterLento.last().bound)

        val soloIpv6 = NetworkForwarder.planAttempts(listOf(ip("2800:810::53")), canBind = true) { false }
        assertEquals(ip("2001:4860:4860::8888"), soloIpv6[1].server)
    }

    @Test
    fun planAttempts_sinAtarNoUsaElDnsCgnat() {
        val cgnat = ip("100.72.3.101")
        assertEquals(cgnat, NetworkForwarder.planAttempts(listOf(cgnat), canBind = true) { false }.first().server)
        val suelto = NetworkForwarder.planAttempts(listOf(cgnat), canBind = false) { false }
        assertTrue(suelto.none { it.server == cgnat })
        assertTrue(suelto.none { it.bound })
    }

    private fun queryTo(dest: String, edns: Boolean) = IpPacketParser.ParsedPacket(
        protocol = IpPacketParser.PROTO_UDP,
        sourceIp = ip("10.0.0.2"), sourcePort = 40000,
        destIp = ip(dest), destPort = 53,
        payload = buildDnsPayload(1, addEdns = edns)
    )

    @Test
    fun udpResponseLimit_segunQuienPregunta() {
        // El resolutor de Android (le habla al DNS virtual) no anuncia EDNS pero lee hasta 8 KB.
        assertEquals(3952, NetworkForwarder.udpResponseLimit(queryTo("10.0.0.1", edns = false), 3952))
        // Una app con su propio resolutor: lo que anuncie, o los 512 bytes clásicos.
        assertEquals(512, NetworkForwarder.udpResponseLimit(queryTo("8.8.8.8", edns = false), 3952))
        assertEquals(3952, NetworkForwarder.udpResponseLimit(queryTo("8.8.8.8", edns = true), 3952))
        assertEquals("nunca más que el MTU", 1452, NetworkForwarder.udpResponseLimit(queryTo("8.8.8.8", edns = true), 1452))
    }

    @Test
    fun completeResponse_truncadaSePideEnteraPorTcp() {
        val query = buildDnsPayload(1)
        val truncada = query.copyOf().also { it[2] = 0x83.toByte(); it[3] = 0x80.toByte() }
        val entera = DnsWireTest.addressResponse(query, count = 40)

        assertArrayEquals(entera, NetworkForwarder.completeResponse(query, truncada, 3952) { entera })

        val recortada = NetworkForwarder.completeResponse(query, truncada, 512) { entera }!!
        assertTrue(recortada.size <= 512)
        assertFalse("con direcciones adentro ya no hace falta repetir por TCP", DnsWire.isTruncated(recortada))
        assertTrue(DnsWire.u16(recortada, 6) > 0)

        val sinTcp = NetworkForwarder.completeResponse(query, truncada, 3952) { null }!!
        assertTrue("si nadie la da entera, se avisa que está truncada", DnsWire.isTruncated(sinTcp))
    }

    @Test
    fun completeResponse_normalPasaIntactaSinTocarLaRed() {
        val query = buildDnsPayload(1)
        val chica = DnsWireTest.addressResponse(query, count = 2)
        assertSame(chica, NetworkForwarder.completeResponse(query, chica, 512) { error("no debía ir por TCP") })
    }
}
