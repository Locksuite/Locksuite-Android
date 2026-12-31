package com.ejemplo.locksuite.util

import android.net.Network
import android.net.VpnService
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Socket
import java.nio.ByteBuffer

object NetworkForwarder {

    /** Tamaño máximo seguro de payload DNS sobre MTU 1500 con IPv6 (1500 - 40 - 8). */
    private const val DEFAULT_MAX_RESPONSE_BYTES = 1452

    /** Una respuesta por TCP lleva el largo en 16 bits. */
    private const val MAX_TCP_RESPONSE_BYTES = 0xFFFF

    /** La red física de salida y los servidores DNS que ella misma anuncia (hasta dos). */
    private data class Upstream(
        val servers: List<InetAddress>,
        val network: Network?,
        val hasPhysicalInternetNetwork: Boolean = true,
        val transportLabel: String = "Desconocida",
        /** Android comprobó que esta red llega a internet (no es un portal cautivo). */
        val validated: Boolean = false
    ) {
        val first: InetAddress get() = servers.first()
    }

    private class CachedUpstream(val upstream: Upstream, val cachedAtMs: Long, val epoch: Long)

    // ──────────────────────────────────────────────────────────────────────────
    // EL RESOLUTOR DE SALIDA  (reescrito el 17/8/2026, endurecido el 25/8/2026)
    //
    // ⚠️ ACÁ ESTABA LA CAUSA MÁS PROBABLE DEL SÍNTOMA "SE CAE INTERNET ENTERO Y
    //    VUELVE APAGANDO Y PRENDIENDO LA VPN".
    //
    // La versión anterior preguntaba `cm.activeNetwork` y se quedaba con el primer
    // DNS de esa red que no fuera loopback ni `10.0.0.1`. El problema: `10.0.0.1` es
    // el DNS virtual IPv4 del propio túnel, pero el túnel TAMBIÉN publica uno IPv6,
    // `fd00::1`, y ESE no estaba en la lista de exclusiones. Alcanzaba con que en
    // algún momento `activeNetwork` devolviera la red del propio VPN (pasa según el
    // fabricante, al reconectar, y en el instante posterior a establecer el túnel)
    // para que el bucle IPv6 de reserva devolviera `fd00::1`.
    //
    // A partir de ahí, cada consulta DNS se mandaba al DNS virtual del túnel desde un
    // socket protegido, o sea hacia afuera del túnel, o sea a ninguna parte. Nadie
    // contesta: 3,5 segundos de timeout por consulta, TODAS las consultas, todas las
    // apps. Para el usuario eso es exactamente "se cayó internet", aunque la red
    // estuviera perfecta — y como el valor se recalculaba igual en cada consulta, no
    // se arreglaba solo; apagar y prender la VPN lo arreglaba porque volvía a
    // consultar en un momento en que `activeNetwork` sí era la red física.
    //
    // Ahora:
    //   • Se elige explícitamente una red SIN `TRANSPORT_VPN`, en vez de confiar en
    //     cuál es "la activa".
    //   • Ninguna dirección del propio túnel puede salir elegida, ni v4 ni v6.
    //   • El resultado se cachea: antes cada consulta hacía tres llamadas al sistema
    //     (getSystemService + activeNetwork + getLinkProperties). Con 40 consultas por
    //     segundo abriendo una app, eso era CPU y batería tirada.
    //   • Se guarda también el objeto `Network` físico asociado y se invoca
    //     `network.bindSocket(socket)` en el socket de salida. Esto evita que
    //     conflictos de rutas entre Wi-Fi y datos móviles (ej. DNS privado de ISP en
    //     rango CGNAT 100.64/10 contra ruta celular 100.0.0.0/8) desvíen los paquetes
    //     hacia la interfaz equivocada causando timeouts.
    //   • KosherVpnService invalida el cache cuando cambia la red.
    // ──────────────────────────────────────────────────────────────────────────

    /** Direcciones del propio túnel: nunca pueden ser el resolutor de salida. */
    // 6/9/2026: esta lista estaba escrita a mano y duplicaba las direcciones que declara
    // KosherVpnService.buildTunnel(). Ese duplicado FUE la causa 1 de B.18: acá figuraba
    // `10.0.0.1` pero faltaba `fd00::1`, así que el resolutor de salida podía terminar
    // siendo el DNS virtual del propio túnel y todas las consultas del equipo daban
    // timeout. Ahora se deriva de la fuente única de verdad: si alguien cambia una
    // dirección del túnel, esta lista lo sigue sola.
    /**
     * Direcciones del propio túnel comparadas por BYTES crudos (no por `hostAddress` string).
     * Comparar strings fallaba en IPv6 cuando Android devolvía formato expandido
     * (`fd00:0:0:0:0:0:0:1`) o con scope id (`fd00::1%tun0`).
     */
    private val TUNNEL_ADDRESS_BYTES: List<ByteArray> = listOfNotNull(
        parseAddressBytes(com.ejemplo.locksuite.service.KosherVpnService.TUNNEL_DNS_V4),
        parseAddressBytes(com.ejemplo.locksuite.service.KosherVpnService.TUNNEL_ADDR_V4),
        parseAddressBytes(com.ejemplo.locksuite.service.KosherVpnService.TUNNEL_DNS_V6),
        parseAddressBytes(com.ejemplo.locksuite.service.KosherVpnService.TUNNEL_ADDR_V6)
    )

    private fun parseAddressBytes(ip: String): ByteArray? = try {
        InetAddress.getByName(ip).address
    } catch (_: Exception) {
        null
    }

    internal fun isTunnelAddress(dns: InetAddress): Boolean {
        val bytes = dns.address
        return TUNNEL_ADDRESS_BYTES.any { java.util.Arrays.equals(it, bytes) }
    }

    /**
     * Cada cuánto se vuelve a mirar por qué red se sale, aunque nadie haya avisado un cambio. Es corto
     * porque el aviso puede no llegar (ver [NetworkFacts]) y son dos o tres consultas al sistema.
     */
    private const val UPSTREAM_TTL_MS = 15_000L
    private const val UPSTREAM_UNBOUND_TTL_MS = 1_500L

    private val cacheEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cachedUpstream: CachedUpstream? = null

    /** La llama KosherVpnService ante cualquier cambio de red o al (re)establecer el túnel. */
    fun invalidateUpstreamCache() {
        cacheEpoch.incrementAndGet()
        cachedUpstream = null
    }

    /** Red física por la que salió la última consulta (0: todavía ninguna). */
    private val exitNetwork = java.util.concurrent.atomic.AtomicLong(0L)

    /** Si la salida pasó a otra red, lo aprendido sobre los DNS de la anterior ya no sirve. */
    private fun noteExitNetwork(upstream: Upstream) {
        val handle = upstream.network?.networkHandle ?: return
        val previous = exitNetwork.getAndSet(handle)
        if (previous == handle) return
        slowServers.clear()
        if (previous != 0L) {
            android.util.Log.i("KosherVPN", "Ahora se sale por ${upstream.transportLabel}; el túnel sigue en pie.")
        }
    }

    /**
     * Servidores que hace un momento no contestaron mientras otro sí: por un rato se les pregunta
     * al final. Sin esto, con el DNS del router caído CADA consulta pagaba la espera completa.
     */
    private val slowServers = SlowServerMemory()

    private const val DNS_FAILURE_DIAG_INTERVAL_MS = 60_000L
    private val lastUpstreamFailureDiagAtMs = java.util.concurrent.atomic.AtomicLong(0L)

    private fun maybeLogTotalDnsFailure(
        transportLabel: String,
        initialResolver: InetAddress,
        lastFailure: String?
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastUpstreamFailureDiagAtMs.get()
        if (prev != 0L && now - prev < DNS_FAILURE_DIAG_INTERVAL_MS) return
        if (!lastUpstreamFailureDiagAtMs.compareAndSet(prev, now)) return
        com.ejemplo.locksuite.diag.DiagLog.w(
            "vpn",
            "Sin respuesta DNS upstream en $transportLabel (inicial=${initialResolver.hostAddress}, error=${lastFailure ?: "sin respuesta"})"
        )
    }

    internal fun isUsableResolver(dns: InetAddress): Boolean =
        !dns.isLoopbackAddress &&
        !dns.isAnyLocalAddress &&
        !dns.isLinkLocalAddress &&
        !isTunnelAddress(dns) &&
        !(dns is java.net.Inet6Address && dns.isSiteLocalAddress)

    /**
     * Devuelve true si las direcciones de una red física incluyen al menos una IPv6 utilizable
     * (global o ULA, descartando loopback/any/link-local/site-local) y ninguna IPv4 utilizable.
     * Permite arrancar con DNS de respaldo IPv6 en redes móviles IPv6 puras sin DNS válidos.
     */
    internal fun isIpv6OnlyAddresses(addresses: Collection<InetAddress>): Boolean {
        var hasV4 = false
        var hasUsableV6 = false
        for (addr in addresses) {
            if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress) continue
            if (addr is Inet4Address) {
                hasV4 = true
            } else if (addr is java.net.Inet6Address && !addr.isSiteLocalAddress) {
                hasUsableV6 = true
            }
        }
        return !hasV4 && hasUsableV6
    }

    private fun currentUpstream(vpnService: VpnService): Upstream {
        val now = android.os.SystemClock.elapsedRealtime()
        val currentEpoch = cacheEpoch.get()
        val cached = cachedUpstream
        if (cached != null && cached.epoch == currentEpoch) {
            val ttl = if (cached.upstream.network != null) UPSTREAM_TTL_MS else UPSTREAM_UNBOUND_TTL_MS
            if (now - cached.cachedAtMs < ttl) return cached.upstream
        }

        val resolved = resolveUpstreamDns(vpnService)
        noteExitNetwork(resolved)
        // Solo publicar si no hubo una invalidación concurrente mientras consultábamos ConnectivityManager.
        if (cacheEpoch.get() == currentEpoch) {
            cachedUpstream = CachedUpstream(resolved, android.os.SystemClock.elapsedRealtime(), currentEpoch)
        }
        return resolved
    }

    private fun resolveUpstreamDns(vpnService: VpnService): Upstream {
        var hasPhysicalInternet = true
        var sawTransportLabel: String? = null
        var fallbackNetwork: Network? = null
        var fallbackTransportLabel: String? = null
        var fallbackNetworkValidated = false
        var fallbackNetworkIpv6Only = false
        try {
            val cm = vpnService.getSystemService(android.net.ConnectivityManager::class.java)
            if (cm != null) {
                var sawInternetCap = false
                fun esUsable(net: Network, exigirValidada: Boolean): Upstream? {
                    val facts = NetworkFacts.of(cm, net) ?: return null
                    if (facts.isVpn || !facts.hasInternet) return null
                    sawInternetCap = true
                    val label = facts.transport.label
                    if (sawTransportLabel == null) sawTransportLabel = label
                    val isValidated = facts.validated
                    val lp = cm.getLinkProperties(net)
                    if (fallbackNetwork == null || (!fallbackNetworkValidated && isValidated)) {
                        fallbackNetwork = net
                        fallbackTransportLabel = label
                        fallbackNetworkValidated = isValidated
                        fallbackNetworkIpv6Only = lp?.linkAddresses
                            ?.mapNotNull { it.address }
                            ?.let { isIpv6OnlyAddresses(it) } == true
                    }
                    if (exigirValidada && !isValidated) return null

                    val servers = pickNetworkServers(lp?.dnsServers.orEmpty())
                    if (servers.isEmpty()) return null
                    return Upstream(servers, net, true, label, isValidated)
                }

                // 1º — la red activa validada.
                cm.activeNetwork?.let { activa ->
                    esUsable(activa, exigirValidada = true)?.let { return it }
                }
                // 2º — cualquier red validada.
                @Suppress("DEPRECATION")
                for (network in cm.allNetworks) {
                    esUsable(network, exigirValidada = true)?.let { return it }
                }
                // 3º — la red activa aunque aún no esté validada.
                cm.activeNetwork?.let { activa ->
                    esUsable(activa, exigirValidada = false)?.let { return it }
                }
                // 4º — comportamiento anterior, como último recurso.
                @Suppress("DEPRECATION")
                for (network in cm.allNetworks) {
                    esUsable(network, exigirValidada = false)?.let { return it }
                }
                hasPhysicalInternet = sawInternetCap
            }
        } catch (e: Exception) {
            hasPhysicalInternet = true
            android.util.Log.w("KosherVPN", "No se pudo resolver el DNS de salida: ${e.message}")
        }

        val customIp = PrefsHelper.getMdmPrefs(vpnService).getString("upstream_dns_ip", "8.8.8.8") ?: "8.8.8.8"
        val fallbackAddress = if (fallbackNetworkIpv6Only && customIp == "8.8.8.8") {
            FALLBACK_DNS_V6_PRIMARY
        } else {
            try {
                val fallback = InetAddress.getByName(customIp)
                if (isUsableResolver(fallback)) fallback else FALLBACK_DNS_PRIMARY
            } catch (e: Exception) {
                FALLBACK_DNS_PRIMARY
            }
        }
        return Upstream(
            listOf(fallbackAddress),
            fallbackNetwork,
            hasPhysicalInternet,
            fallbackTransportLabel ?: sawTransportLabel ?: "Desconocida",
            fallbackNetworkValidated
        )
    }

    /**
     * De los DNS que anuncia una red, los dos primeros que sirven, con los IPv4 adelante.
     * Antes se usaba uno solo: si el operador o el router tenía caído el primero, se saltaba
     * directo a 8.8.8.8, que en algunas redes está bloqueado.
     */
    internal fun pickNetworkServers(announced: List<InetAddress>): List<InetAddress> =
        announced.filter { isUsableResolver(it) }
            .distinct()
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .take(2)

    private val FALLBACK_DNS_PRIMARY: InetAddress by lazy { InetAddress.getByName("8.8.8.8") }
    private val FALLBACK_DNS_SECONDARY: InetAddress by lazy { InetAddress.getByName("1.1.1.1") }
    // Fallbacks IPv6 para redes móviles IPv6 puras (NAT64/DNS64) donde ningún upstream IPv4 tiene ruta
    private val FALLBACK_DNS_V6_PRIMARY: InetAddress by lazy { InetAddress.getByName("2001:4860:4860::8888") }
    private val FALLBACK_DNS_V6_SECONDARY: InetAddress by lazy { InetAddress.getByName("2606:4700:4700::1111") }

    /**
     * Verifica si una dirección IPv4 está en el bloque 100.0.0.0/8 (especialmente CGNAT 100.64.0.0/10).
     * En dispositivos con módem celular (ej. MediaTek/Qualcomm), la interfaz de datos móviles suele
     * registrar una ruta amplia 100.0.0.0/8. Si la red Wi-Fi provee un DNS de ISP en ese rango (como
     * Telecentro 100.72.3.101) y no se logra hacer bindSocket a la interfaz Wi-Fi, el kernel desviará
     * el paquete a la red móvil y fallará.
     */
    private fun isCgnatConflictRisk(dns: InetAddress): Boolean {
        val bytes = dns.address
        return bytes.size == 4 && (bytes[0].toInt() and 0xFF) == 100
    }

    /** ¿El envío falló porque la red no tiene salida? Ahí esperar no sirve: hay que probar otro camino. */
    internal fun isUnreachableNetworkError(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 5) {
            if (current is java.net.NoRouteToHostException) return true
            val msg = current.message?.lowercase()
            if (msg != null && (
                    msg.contains("enetunreach") ||
                    msg.contains("ehostunreach") ||
                    msg.contains("enetdown") ||
                    msg.contains("network is unreachable") ||
                    msg.contains("network unreachable") ||
                    msg.contains("no route to host")
                )
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * A quién preguntarle y en qué orden: primero los DNS de la propia red, después los públicos
     * de su misma familia IP y al final los de la otra (cubre redes móviles IPv6 puras).
     *
     * Los DNS de la red y los dos primeros intentos salen atados a la red física: con Wi-Fi y
     * datos prendidos a la vez, el kernel puede elegir la interfaz equivocada para el DNS del
     * operador. Los demás públicos van sin atar, por si esa red resultó ser un agujero negro y
     * el sistema ya tiene una salida mejor.
     *
     * Los servidores que figuran como lentos quedan al final, salvo que no haya otros.
     */
    internal fun planAttempts(
        networkServers: List<InetAddress>,
        canBind: Boolean,
        isSlow: (InetAddress) -> Boolean
    ): List<DnsUpstreamExchange.Attempt> {
        // Un DNS en 100.x.x.x (CGNAT) sin socket atado se iría por los datos móviles: no sirve.
        val own = if (canBind) networkServers else networkServers.filterNot { isCgnatConflictRisk(it) }
        val public = if (own.firstOrNull() is java.net.Inet6Address) {
            listOf(FALLBACK_DNS_V6_PRIMARY, FALLBACK_DNS_V6_SECONDARY, FALLBACK_DNS_PRIMARY, FALLBACK_DNS_SECONDARY)
        } else {
            listOf(FALLBACK_DNS_PRIMARY, FALLBACK_DNS_SECONDARY, FALLBACK_DNS_V6_PRIMARY, FALLBACK_DNS_V6_SECONDARY)
        }
        val (slow, healthy) = (own + public).distinct().partition(isSlow)
        return (healthy + slow).mapIndexed { index, server ->
            DnsUpstreamExchange.Attempt(server, bound = canBind && (index < 2 || server in own))
        }
    }

    /**
     * Cuántos bytes de respuesta se le pueden mandar por UDP a quien preguntó.
     *
     * El resolutor de Android no anuncia EDNS, pero lee hasta 8 KB: a él —le habla al DNS virtual
     * del túnel— se le da todo lo que entre en el MTU. A una app que arma sus propias consultas a
     * un DNS público se le respeta lo que dice aceptar, o los 512 bytes clásicos.
     */
    internal fun udpResponseLimit(packet: IpPacketParser.ParsedPacket, tunnelLimit: Int): Int {
        val mtuLimit = tunnelLimit.coerceIn(DnsWire.CLASSIC_UDP_LIMIT, 4096)
        val announced = DnsWire.ednsPayloadSize(packet.payload)
            ?: if (isTunnelAddress(packet.destIp)) mtuLimit else DnsWire.CLASSIC_UDP_LIMIT
        return minOf(mtuLimit, announced)
    }

    fun forwardDnsQuery(
        packet: IpPacketParser.ParsedPacket,
        output: FileOutputStream,
        vpnService: VpnService,
        maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES
    ) {
        try {
            if (Thread.currentThread().isInterrupted) return
            val query = packet.payload

            var upstream = currentUpstream(vpnService)
            if (upstream.network == null && !upstream.hasPhysicalInternetNetwork) {
                // No hay ninguna red. Se contesta "no se pudo" en el acto: callarse dejaba a cada
                // app esperando 5 a 20 segundos para enterarse de que está en modo avión.
                sendFailure(packet, output)
                return
            }

            var boundSocket = openBoundSocket(vpnService, upstream.network)
            if (boundSocket == null && upstream.network != null) {
                // La red anotada ya no existe (cambio de red en curso): se vuelve a mirar una vez.
                invalidateUpstreamCache()
                upstream = currentUpstream(vpnService)
                boundSocket = openBoundSocket(vpnService, upstream.network)
            }

            val attempts = planAttempts(upstream.servers, canBind = boundSocket != null) { server ->
                slowServers.isSlow(server, android.os.SystemClock.elapsedRealtime())
            }
            val outcome = DnsUpstreamExchange(
                boundSocket = boundSocket,
                openFreeSocket = { openFreeSocket(vpnService) },
                clockMs = android.os.SystemClock::elapsedRealtime
            ).run(query, attempts)

            if (Thread.currentThread().isInterrupted) return
            // Contabilizar el intento upstream ya concluido (evita falsos positivos con consultas en vuelo).
            com.ejemplo.locksuite.service.KosherVpnService.noteUpstreamQuery()

            val received = outcome.response
            if (received == null) {
                invalidateUpstreamCache()
                maybeLogTotalDnsFailure(upstream.transportLabel, upstream.first, outcome.lastFailure)
                sendFailure(packet, output)
                return
            }
            if (outcome.sawUnreachable) invalidateUpstreamCache()
            rememberSpeed(outcome, upstream)

            val limit = if (packet.reply != null) MAX_TCP_RESPONSE_BYTES else udpResponseLimit(packet, maxResponseBytes)
            val response = completeResponse(query, received, limit) {
                retryOverTcp(query, outcome.answeredBy, upstream, vpnService)
            } ?: return
            deliver(packet, output, response)
            // Señal de salud: prueba que el camino upstream + vuelta funciona.
            com.ejemplo.locksuite.service.KosherVpnService.noteUpstreamResponse()
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "Fallo reenviando consulta DNS: ${e.message}")
        } catch (e: java.lang.Error) {
            android.util.Log.e("KosherVPN", "Error crítico en envío de red: ${e.message}")
        }
    }

    /**
     * Deja [received] en algo que el cliente pueda usar dentro de [limit] bytes.
     *
     * Si el servidor la mandó truncada —o no entra— se pide completa por TCP con [fetchOverTcp].
     * Antes se devolvía marcada como truncada, el sistema la repetía por TCP hacia el túnel y ahí
     * se descartaba: esos dominios no abrían nunca con LockSuite puesto.
     */
    internal fun completeResponse(
        query: ByteArray,
        received: ByteArray,
        limit: Int,
        fetchOverTcp: () -> ByteArray?
    ): ByteArray? {
        if (!DnsWire.isTruncated(received) && received.size <= limit) return received
        val full = if (DnsWire.isTruncated(received)) fetchOverTcp() ?: received else received
        if (!DnsWire.isTruncated(full) && full.size <= limit) return full
        return DnsWire.shrinkAddressResponse(full, limit)
            ?: buildTruncatedDnsResponse(query, full)
    }

    private fun retryOverTcp(
        query: ByteArray,
        answeredBy: DnsUpstreamExchange.Attempt?,
        upstream: Upstream,
        vpnService: VpnService
    ): ByteArray? {
        // Muchos routers domésticos no atienden DNS por TCP: si el que contestó no puede, los públicos.
        val servers = listOfNotNull(answeredBy?.server, FALLBACK_DNS_PRIMARY, FALLBACK_DNS_SECONDARY).distinct()
        for (server in servers) {
            if (Thread.currentThread().isInterrupted) return null
            val network = upstream.network.takeIf { answeredBy?.bound != false }
            DnsUpstreamExchange.queryOverTcp(query, server, { openTcpSocket(vpnService, network) })?.let { return it }
        }
        return null
    }

    private fun rememberSpeed(outcome: DnsUpstreamExchange.Outcome, upstream: Upstream) {
        if (outcome.isError) return
        val now = android.os.SystemClock.elapsedRealtime()
        outcome.answeredBy?.let { slowServers.answered(it.server) }
        for (server in outcome.silentServers) {
            // En un portal cautivo (red sin validar) el DNS propio es el único que sabe llevar a
            // la página de ingreso: no se lo posterga aunque tarde.
            if (!upstream.validated && server in upstream.servers) continue
            slowServers.silent(server, now)
        }
    }

    private fun openFreeSocket(vpnService: VpnService): DatagramSocket =
        DatagramSocket().also { vpnService.protect(it) } // protect: que no vuelva a entrar al túnel

    /** Socket atado a [network], o `null` si no hay red anotada o ya no acepta conexiones. */
    private fun openBoundSocket(vpnService: VpnService, network: Network?): DatagramSocket? {
        if (network == null) return null
        val socket = openFreeSocket(vpnService)
        return try {
            network.bindSocket(socket)
            socket
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "bindSocket a red física falló: ${e.message}")
            socket.close()
            null
        }
    }

    private fun openTcpSocket(vpnService: VpnService, network: Network?): Socket {
        val socket = Socket()
        try {
            socket.reuseAddress // obliga a crear el descriptor: protect() lo necesita
            vpnService.protect(socket)
            network?.bindSocket(socket)
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    private fun sendFailure(packet: IpPacketParser.ParsedPacket, output: FileOutputStream) {
        val response = DnsWire.buildErrorResponse(packet.payload, DnsWire.RCODE_SERVFAIL) ?: return
        try {
            deliver(packet, output, response)
        } catch (e: java.io.IOException) {
            android.util.Log.w("KosherVPN", "No se pudo avisar el fallo de DNS: ${e.message}")
        }
    }

    /** Devuelve la respuesta por donde llegó la consulta: datagrama UDP, o la conexión TCP. */
    private fun deliver(packet: IpPacketParser.ParsedPacket, output: FileOutputStream, response: ByteArray) {
        val replyOverTcp = packet.reply
        if (replyOverTcp != null) {
            replyOverTcp(response)
            return
        }
        val datagram = IpPacketBuilder.udp(
            sourceIp = packet.destIp.address,
            sourcePort = packet.destPort,
            destIp = packet.sourceIp.address,
            destPort = packet.sourcePort,
            payload = response
        )
        synchronized(output) {
            output.write(datagram)
        }
    }

    /**
     * Construye una respuesta DNS mínima válida con bit TC=1 (Truncated) cuando una
     * respuesta upstream supera el MTU del túnel.
     */
    internal fun buildTruncatedDnsResponse(originalQuery: ByteArray, upstreamHeader: ByteArray): ByteArray? {
        if (originalQuery.size < 12 || upstreamHeader.size < 4) return null
        val questionEnd = DnsWire.questionEnd(originalQuery)
        if (questionEnd < 0) return null
        val questionPayload = originalQuery.copyOfRange(12, questionEnd)
        val upstreamFlags = ((upstreamHeader[2].toInt() and 0xFF) shl 8) or
            (upstreamHeader[3].toInt() and 0xFF)
        val flags = upstreamFlags or 0x8200 // QR=1, TC=1
        val out = ByteBuffer.allocate(12 + questionPayload.size)
        out.put(originalQuery[0])
        out.put(originalQuery[1])
        out.putShort(flags.toShort())
        out.putShort(1.toShort()) // QDCOUNT = 1
        out.putShort(0.toShort()) // ANCOUNT = 0
        out.putShort(0.toShort()) // NSCOUNT = 0
        out.putShort(0.toShort()) // ARCOUNT = 0
        out.put(questionPayload)
        return out.array()
    }

    /**
     * Responde inmediatamente con una dirección "nula" para bloquear la consulta DNS
     * en 0ms a nivel de red VPN.
     *
     * Se corrigieron dos defectos que hacían que la respuesta de bloqueo fuera
     * malformada en buena parte de los casos reales:
     *
     *  1) Se copiaba desde el byte 12 hasta el FINAL del paquete y se declaraba todo
     *     eso como "la pregunta", con ARCOUNT=0. Pero el resolutor de Android manda
     *     EDNS(0) en casi todas las consultas, o sea un registro OPT extra al final:
     *     ese OPT terminaba metido en la respuesta donde el cliente esperaba el
     *     registro A. Resultado: el cliente no encontraba la dirección, daba la
     *     respuesta por inválida y reintentaba hasta agotar el timeout, en vez de
     *     descartar el dominio al instante. Es exactamente el síntoma de "se traba /
     *     tarda un montón" al abrir algo bloqueado. Ahora se copia SOLO la pregunta.
     *
     *  2) Se devolvía siempre un registro A (IPv4) aunque la consulta fuera AAAA
     *     (IPv6), que es lo que preguntan primero muchas apps y navegadores modernos.
     *     Un tipo de registro distinto al preguntado también se interpreta como
     *     respuesta inválida. Ahora se responde con el mismo tipo que se preguntó
     *     (A -> 0.0.0.0, AAAA -> ::) y, para cualquier otro tipo, con una respuesta
     *     vacía correcta (NOERROR sin registros).
     */
    fun sendBlockedDnsResponse(
        packet: IpPacketParser.ParsedPacket,
        output: FileOutputStream
    ) {
        try {
            val originalPayload = packet.payload
            if (originalPayload.size < 12) return

            val id0 = originalPayload[0]
            val id1 = originalPayload[1]

            val questionEnd = DnsWire.questionEnd(originalPayload)
            // Si no podemos leer la pregunta, no inventamos una respuesta: no responder
            // hace que la consulta falle, que es el lado seguro para un filtro.
            if (questionEnd < 0) return

            val questionPayload = originalPayload.copyOfRange(12, questionEnd)
            val qtype = ((originalPayload[questionEnd - 4].toInt() and 0xFF) shl 8) or
                        (originalPayload[questionEnd - 3].toInt() and 0xFF)

            val answerRecord: ByteArray? = when (qtype) {
                1 -> byteArrayOf( // A -> 0.0.0.0
                    0xC0.toByte(), 0x0C,
                    0x00, 0x01,
                    0x00, 0x01,
                    0x00, 0x00, 0x00, 0x3C,
                    0x00, 0x04,
                    0x00, 0x00, 0x00, 0x00
                )
                28 -> byteArrayOf( // AAAA -> ::
                    0xC0.toByte(), 0x0C,
                    0x00, 0x1C,
                    0x00, 0x01,
                    0x00, 0x00, 0x00, 0x3C,
                    0x00, 0x10,
                    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
                )
                else -> null // NOERROR sin registros (NODATA): correcto para el resto de tipos
            }

            // Conservar el bit RD (recursión pedida) tal como venía en la consulta.
            val originalFlags = ((originalPayload[2].toInt() and 0xFF) shl 8) or
                                (originalPayload[3].toInt() and 0xFF)
            val responseFlags = 0x8000 or (originalFlags and 0x0100) or 0x0080

            val answerSize = answerRecord?.size ?: 0
            val dnsResponse = ByteBuffer.allocate(12 + questionPayload.size + answerSize)
            dnsResponse.put(id0)
            dnsResponse.put(id1)
            dnsResponse.putShort(responseFlags.toShort()) // Response, No Error
            dnsResponse.putShort(1.toShort()) // QDCOUNT = 1
            dnsResponse.putShort((if (answerRecord != null) 1 else 0).toShort()) // ANCOUNT
            dnsResponse.putShort(0.toShort()) // NSCOUNT = 0
            dnsResponse.putShort(0.toShort()) // ARCOUNT = 0
            dnsResponse.put(questionPayload)
            if (answerRecord != null) dnsResponse.put(answerRecord)

            deliver(packet, output, dnsResponse.array())
            // Contabilizar aparte de las respuestas upstream para que bloqueos locales
            // nunca oculten una caída del resolutor de salida en tunnelHealth().
            com.ejemplo.locksuite.service.KosherVpnService.noteBlockedResponse()
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "Fallo enviando respuesta DNS bloqueada: ${e.message}")
        }
    }
}
