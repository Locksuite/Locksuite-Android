package com.ejemplo.locksuite.util

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Una consulta DNS a varios servidores, escalonada.
 *
 * POR QUÉ NO "UNO ATRÁS DEL OTRO". Antes se esperaban 2 segundos al servidor de la red, se
 * descartaba su socket y recién ahí se le preguntaba al siguiente: hasta 8 segundos por consulta
 * cuando el router estaba lento, más que lo que espera Android (5 s) antes de dar el nombre por
 * inexistente. Y si el router contestaba a los 2,1 segundos, esa respuesta buena se tiraba.
 *
 * Ahora, si el primero no contestó en [staggerMs], se le pregunta también al segundo **sin dejar
 * de escuchar al primero**, y así con los que siguen; gana la primera respuesta válida. Todo entra
 * en [budgetMs], que es menos de lo que espera Android.
 *
 * Puro (sockets de `java.net`, sin Android): se prueba en la JVM con servidores de mentira.
 */
internal class DnsUpstreamExchange(
    /** Socket ya atado a la red física, o `null` si no se pudo atar. Lo cierra esta clase. */
    private val boundSocket: DatagramSocket?,
    /** Socket sin atar (sale por la ruta por omisión del sistema). Se abre solo si hace falta. */
    private val openFreeSocket: () -> DatagramSocket,
    private val clockMs: () -> Long,
    private val port: Int = DNS_PORT,
    private val staggerMs: Long = STAGGER_MS,
    private val budgetMs: Long = BUDGET_MS
) {

    /** A quién preguntar. [bound] = usar el socket atado a la red física. */
    data class Attempt(val server: InetAddress, val bound: Boolean)

    class Outcome(
        /** Respuesta a devolver, o `null` si nadie contestó. */
        val response: ByteArray?,
        /** Quién mandó [response]. */
        val answeredBy: Attempt?,
        /** [response] es un error del servidor (SERVFAIL, REFUSED…): nadie dio una mejor. */
        val isError: Boolean,
        /** Servidores que tuvieron al menos [staggerMs] para contestar y no lo hicieron. */
        val silentServers: List<InetAddress>,
        val lastFailure: String?,
        /** Algún envío falló porque la red no tiene salida (ENETUNREACH y similares). */
        val sawUnreachable: Boolean
    )

    fun run(query: ByteArray, attempts: List<Attempt>): Outcome {
        var freeSocket: DatagramSocket? = null
        var liveBound: DatagramSocket? = boundSocket
        val sentAt = LinkedHashMap<InetAddress, Long>()
        val waiting = LinkedHashMap<InetAddress, Attempt>()
        var firstError: ByteArray? = null
        var firstErrorBy: Attempt? = null
        var errorCount = 0
        var lastFailure: String? = null
        var sawUnreachable = false
        val buffer = ByteArray(RECEIVE_BUFFER)
        val incoming = DatagramPacket(buffer, buffer.size)

        fun silentAt(now: Long): List<InetAddress> =
            waiting.keys.filter { now - (sentAt[it] ?: now) >= staggerMs }

        try {
            var deadline = clockMs() + budgetMs
            var next = 0
            var nextSendAt = clockMs()

            while (true) {
                if (Thread.currentThread().isInterrupted) break
                var now = clockMs()
                if (now >= deadline) break

                while (next < attempts.size && now >= nextSendAt) {
                    val attempt = attempts[next++]
                    if (sentAt.containsKey(attempt.server)) continue
                    try {
                        val viaBound = liveBound.takeIf { attempt.bound }
                        val socket = viaBound ?: freeSocket ?: openFreeSocket().also { freeSocket = it }
                        socket.send(DatagramPacket(query, query.size, attempt.server, port))
                        sentAt[attempt.server] = now
                        waiting[attempt.server] = attempt.copy(bound = viaBound != null)
                        nextSendAt = now + staggerMs
                    } catch (e: IOException) {
                        // Sin ruta hacia ese servidor: esperar no sirve, se pasa al siguiente ya.
                        if (isUnreachable(e)) sawUnreachable = true
                        lastFailure = "${e.javaClass.simpleName}: ${e.message}"
                        nextSendAt = now
                    }
                    now = clockMs()
                }
                if (waiting.isEmpty() && next >= attempts.size) break

                val until = if (next < attempts.size) minOf(deadline, nextSendAt) else deadline
                val received = try {
                    receive(listOfNotNull(liveBound, freeSocket), incoming, until)
                } catch (e: SocketDied) {
                    // El socket atado puede morir en medio de un cambio de red: se sigue con el
                    // otro y se les pregunta ya a los servidores que faltan.
                    val reason = e.reason
                    lastFailure = "${reason.javaClass.simpleName}: ${reason.message}"
                    if (isUnreachable(reason)) sawUnreachable = true
                    e.socket.close()
                    val boundDied = e.socket === liveBound
                    if (boundDied) liveBound = null else freeSocket = null
                    waiting.values.removeAll { it.bound == boundDied }
                    nextSendAt = clockMs()
                    false
                }
                if (!received) continue

                // Solo vale lo que venga de un servidor al que se le preguntó, desde su puerto,
                // con el mismo identificador y la misma pregunta. Cualquier otra cosa se ignora
                // y se sigue escuchando: antes un paquete suelto alcanzaba para abandonar al
                // servidor que estaba por contestar bien.
                val attempt = waiting[incoming.address] ?: continue
                if (incoming.port != port) continue
                if (!DnsWire.isResponseTo(query, buffer, incoming.length)) continue

                val response = buffer.copyOf(incoming.length)
                if (isServerError(response)) {
                    waiting.remove(attempt.server)
                    lastFailure = "RCODE=${DnsWire.rcode(response)}"
                    errorCount++
                    if (firstError == null) {
                        firstError = response
                        firstErrorBy = attempt
                    }
                    // Dos servidores distintos dicen que no pueden: el problema es del dominio.
                    if (errorCount >= 2) break
                    // Ya hay algo para devolver: a los demás se les da un rato corto, no todo.
                    nextSendAt = clockMs()
                    deadline = minOf(deadline, nextSendAt + ERROR_GRACE_MS)
                    continue
                }
                return Outcome(response, attempt, false, silentAt(clockMs()), lastFailure, sawUnreachable)
            }
            return Outcome(firstError, firstErrorBy, firstError != null, silentAt(clockMs()), lastFailure, sawUnreachable)
        } finally {
            liveBound?.close()
            boundSocket?.close()
            freeSocket?.close()
        }
    }

    private class SocketDied(val socket: DatagramSocket, val reason: IOException) : Exception(reason)

    /**
     * Espera un paquete en cualquiera de los sockets abiertos hasta [until]. Con uno solo —el caso
     * normal— es una espera común; con dos se turna en tramos cortos, y eso solo pasa cuando la
     * red ya está fallando.
     */
    private fun receive(sockets: List<DatagramSocket>, packet: DatagramPacket, until: Long): Boolean {
        while (true) {
            for (socket in sockets) {
                val left = until - clockMs()
                if (left <= 0) return false
                packet.length = RECEIVE_BUFFER
                try {
                    socket.soTimeout = (if (sockets.size == 1) left else minOf(left, SLICE_MS)).toInt().coerceAtLeast(1)
                    socket.receive(packet)
                    return true
                } catch (_: SocketTimeoutException) {
                    // Nada todavía.
                } catch (e: IOException) {
                    throw SocketDied(socket, e)
                }
            }
            if (sockets.isEmpty() || Thread.currentThread().isInterrupted) return false
        }
    }

    companion object {
        const val DNS_PORT = 53

        /** Cuánto se le da a un servidor antes de preguntarle también al siguiente. */
        const val STAGGER_MS = 700L

        /** Tope de toda la consulta: menos que los 5 s que espera el resolutor de Android. */
        const val BUDGET_MS = 4_500L

        /** Con un error en la mano, cuánto más se espera por una respuesta mejor. */
        private const val ERROR_GRACE_MS = 1_500L

        private const val SLICE_MS = 40L

        /** Más grande que cualquier respuesta UDP real: así nunca se recorta una en silencio. */
        private const val RECEIVE_BUFFER = 8_192

        /** FORMERR, SERVFAIL, NOTIMP y REFUSED: el servidor no pudo, otro quizás sí. */
        fun isServerError(response: ByteArray): Boolean = when (DnsWire.rcode(response)) {
            1, 2, 4, 5 -> true
            else -> false
        }

        fun isUnreachable(error: Throwable): Boolean = NetworkForwarder.isUnreachableNetworkError(error)

        /**
         * La misma consulta por TCP (RFC 1035 §4.2.2), para respuestas que no entran por UDP.
         * Devuelve el mensaje completo o `null`. [openSocket] entrega un socket sin conectar.
         */
        fun queryOverTcp(
            query: ByteArray,
            server: InetAddress,
            openSocket: () -> Socket,
            port: Int = DNS_PORT,
            connectTimeoutMs: Int = 1_200,
            readTimeoutMs: Int = 1_500
        ): ByteArray? = try {
            openSocket().use { socket ->
                socket.connect(InetSocketAddress(server, port), connectTimeoutMs)
                socket.soTimeout = readTimeoutMs
                socket.tcpNoDelay = true
                val framed = ByteArray(query.size + 2)
                framed[0] = (query.size shr 8).toByte()
                framed[1] = query.size.toByte()
                System.arraycopy(query, 0, framed, 2, query.size)
                socket.getOutputStream().apply {
                    write(framed)
                    flush()
                }
                val input = DataInputStream(socket.getInputStream())
                val size = input.readUnsignedShort()
                val response = ByteArray(size)
                input.readFully(response)
                response.takeIf { DnsWire.isResponseTo(query, it) }
            }
        } catch (_: IOException) {
            null
        }
    }
}
