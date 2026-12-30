package com.ejemplo.locksuite.util

import com.ejemplo.locksuite.util.DnsUpstreamExchange.Attempt
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Servidores DNS de mentira en 127.0.0.x, todos en el mismo puerto. */
class DnsUpstreamExchangeTest {

    private val query = DnsWireTest.query("ejemplo.com")
    private val servers = mutableListOf<DatagramSocket>()
    private val port: Int = DatagramSocket(0, address(2)).use { it.localPort }

    private fun address(n: Int): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, n.toByte()))

    /** Levanta un servidor que contesta [replies] a cada consulta, cada una tras su demora. */
    private fun server(n: Int, vararg replies: Pair<Long, ByteArray>): InetAddress {
        val socket = DatagramSocket(InetSocketAddress(address(n), port))
        servers += socket
        Thread {
            val buffer = ByteArray(1500)
            try {
                while (true) {
                    val p = DatagramPacket(buffer, buffer.size)
                    socket.receive(p)
                    for ((delay, reply) in replies) {
                        Thread.sleep(delay)
                        socket.send(DatagramPacket(reply, reply.size, p.socketAddress))
                    }
                }
            } catch (_: SocketException) {
            }
        }.apply { isDaemon = true }.start()
        return address(n)
    }

    @After
    fun cerrar() = servers.forEach { it.close() }

    private fun now() = System.nanoTime() / 1_000_000

    private fun ask(vararg attempts: Attempt, stagger: Long = 150, budget: Long = 1_200, bound: DatagramSocket? = null) =
        DnsUpstreamExchange(
            boundSocket = bound,
            openFreeSocket = { DatagramSocket() },
            clockMs = ::now,
            port = port, staggerMs = stagger, budgetMs = budget
        ).run(query, attempts.toList())

    private fun error(rcode: Int) = DnsWire.buildErrorResponse(query, rcode)!!

    @Test
    fun contestaElPrimeroSinMolestarAlSegundo() {
        val buena = DnsWireTest.addressResponse(query, 1)
        val a = server(2, 0L to buena)
        val out = ask(Attempt(a, false), Attempt(address(3), false))
        assertArrayEquals(buena, out.response)
        assertEquals(a, out.answeredBy?.server)
        assertTrue(out.silentServers.isEmpty())
    }

    @Test
    fun conElPrimeroMudoContestaElSegundoEnMenosDeUnSegundo() {
        val mudo = server(2)
        val buena = DnsWireTest.addressResponse(query, 1)
        val b = server(3, 0L to buena)
        val start = now()
        val out = ask(Attempt(mudo, false), Attempt(b, false))
        assertArrayEquals(buena, out.response)
        assertEquals("se recuerda que estaba mudo", listOf(mudo), out.silentServers)
        assertTrue("tardó ${now() - start} ms", now() - start < 700)
    }

    /** La consulta vieja descartaba esta respuesta: dejaba de escuchar al primero al pasar al segundo. */
    @Test
    fun aprovechaLaRespuestaTardiaDelPrimero() {
        val buena = DnsWireTest.addressResponse(query, 2)
        val lento = server(2, 400L to buena)
        val mudo = server(3)
        val out = ask(Attempt(lento, false), Attempt(mudo, false))
        assertArrayEquals(buena, out.response)
        assertEquals(lento, out.answeredBy?.server)
    }

    @Test
    fun ignoraRespuestasFalsasYSigueEsperandoLaBuena() {
        val buena = DnsWireTest.addressResponse(query, 1)
        val ajena = DnsWireTest.addressResponse(DnsWireTest.query("otro.com"), 1)
        val otroId = buena.copyOf().also { it[0] = 0x55 }
        val a = server(2, 0L to ajena, 0L to otroId, 0L to byteArrayOf(1, 2, 3), 50L to buena)
        val out = ask(Attempt(a, false), stagger = 1_000)
        assertArrayEquals(buena, out.response)
    }

    @Test
    fun ignoraAQuienNoSeLePregunto() {
        val a = server(2)
        val intruso = DatagramSocket(InetSocketAddress(address(9), port)).also { servers += it }
        val free = DatagramSocket()
        Thread {
            repeat(5) {
                Thread.sleep(40)
                val falsa = DnsWireTest.addressResponse(query, 1)
                try {
                    intruso.send(DatagramPacket(falsa, falsa.size, address(1), free.localPort))
                } catch (_: Exception) {
                }
            }
        }.start()
        val out = DnsUpstreamExchange(null, { free }, ::now, port, 100, 400).run(query, listOf(Attempt(a, false)))
        assertNull(out.response)
    }

    @Test
    fun conErrorDelPrimeroPruebaElSegundoEnElActo() {
        val a = server(2, 0L to error(5)) // REFUSED
        val buena = DnsWireTest.addressResponse(query, 1)
        val b = server(3, 0L to buena)
        val start = now()
        val out = ask(Attempt(a, false), Attempt(b, false), stagger = 1_000, budget = 3_000)
        assertArrayEquals(buena, out.response)
        assertFalse(out.isError)
        assertTrue("no esperó el escalón: ${now() - start} ms", now() - start < 600)
    }

    @Test
    fun siDosDicenQueNoPuedenSeDevuelveElError() {
        val a = server(2, 0L to error(2))
        val b = server(3, 0L to error(2))
        val mudo = server(4)
        val start = now()
        val out = ask(Attempt(a, false), Attempt(b, false), Attempt(mudo, false), stagger = 1_000, budget = 3_000)
        assertTrue(out.isError)
        assertEquals(2, DnsWire.rcode(out.response!!))
        assertTrue("tardó ${now() - start} ms", now() - start < 600)
    }

    @Test
    fun dominioInexistenteEsUnaRespuestaValida() {
        val a = server(2, 0L to error(3)) // NXDOMAIN
        val out = ask(Attempt(a, false), Attempt(address(3), false))
        assertFalse(out.isError)
        assertEquals(3, DnsWire.rcode(out.response!!))
    }

    @Test
    fun sinNadieDelOtroLadoTerminaDentroDelTope() {
        val a = server(2)
        val b = server(3)
        val start = now()
        val out = ask(Attempt(a, false), Attempt(b, false), stagger = 100, budget = 500)
        assertNull(out.response)
        assertEquals(listOf(a, b), out.silentServers)
        assertTrue("tardó ${now() - start} ms", now() - start in 450..900)
    }

    @Test
    fun escuchaALaVezElSocketAtadoYElLibre() {
        val buena = DnsWireTest.addressResponse(query, 3)
        val lento = server(2, 350L to buena)
        val mudo = server(3)
        val out = ask(Attempt(lento, true), Attempt(mudo, false), bound = DatagramSocket())
        assertArrayEquals("la contestó el atado mientras se esperaba al libre", buena, out.response)
        assertTrue(out.answeredBy!!.bound)
    }

    @Test
    fun siElSocketAtadoMurioSigueConElLibre() {
        val buena = DnsWireTest.addressResponse(query, 1)
        val a = server(2, 0L to buena)
        val b = server(3, 0L to buena)
        val muerto = DatagramSocket().also { it.close() }
        val out = ask(Attempt(a, true), Attempt(b, false), bound = muerto)
        assertArrayEquals(buena, out.response)
        assertEquals(b, out.answeredBy?.server)
    }

    @Test
    fun cierraTodosLosSockets() {
        val abiertos = mutableListOf<DatagramSocket>()
        val bound = DatagramSocket()
        DnsUpstreamExchange(bound, { DatagramSocket().also { abiertos += it } }, ::now, port, 50, 200)
            .run(query, listOf(Attempt(server(2), true), Attempt(server(3), false)))
        assertTrue(bound.isClosed)
        assertEquals(1, abiertos.size)
        assertTrue(abiertos.all { it.isClosed })
    }

    @Test
    fun porTcpDevuelveLaRespuestaEntera() {
        val entera = DnsWireTest.addressResponse(query, 200)
        ServerSocket(0, 1, address(2)).use { listener ->
            Thread {
                listener.accept().use { s ->
                    val input = DataInputStream(s.getInputStream())
                    val asked = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
                    if (asked.contentEquals(query)) {
                        val out = s.getOutputStream()
                        out.write(byteArrayOf((entera.size shr 8).toByte(), entera.size.toByte()))
                        out.write(entera, 0, 100) // en dos tandas, como llega de verdad
                        out.flush()
                        Thread.sleep(50)
                        out.write(entera, 100, entera.size - 100)
                        out.flush()
                    }
                }
            }.apply { isDaemon = true }.start()
            val got = DnsUpstreamExchange.queryOverTcp(query, address(2), { Socket() }, port = listener.localPort)
            assertNotNull(got)
            assertArrayEquals(entera, got)
        }
    }

    @Test
    fun porTcpSinNadieDevuelveNull() {
        val libre = ServerSocket(0, 1, address(2)).use { it.localPort }
        assertNull(DnsUpstreamExchange.queryOverTcp(query, address(2), { Socket() }, port = libre, connectTimeoutMs = 300))
    }

    @Test
    fun recuerdaLosLentosPorUnRatoCadaVezMasLargo() {
        val memory = SlowServerMemory(firstPenaltyMs = 60, maxPenaltyMs = 200)
        val a = address(2)
        assertFalse(memory.isSlow(a, 0))
        memory.silent(a, 1_000)
        memory.silent(a, 1_001) // otra consulta en paralelo descubrió lo mismo
        assertTrue(memory.isSlow(a, 1_059))
        assertFalse(memory.isSlow(a, 1_060))
        memory.silent(a, 1_100) // volvió a fallar: 120
        assertTrue(memory.isSlow(a, 1_219))
        assertFalse(memory.isSlow(a, 1_220))
        memory.silent(a, 2_000) // tope: 200
        assertFalse(memory.isSlow(a, 2_200))
        memory.answered(a)
        memory.silent(a, 3_000) // contestó en el medio: arranca de nuevo
        assertFalse(memory.isSlow(a, 3_060))
    }
}
