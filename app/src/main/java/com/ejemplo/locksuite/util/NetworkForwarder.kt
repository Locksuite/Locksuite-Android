package com.ejemplo.locksuite.util

import android.net.Network
import android.net.VpnService
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

object NetworkForwarder {

    private const val UPSTREAM_DNS_PORT = 53
    private const val TIMEOUT_MS = 2000
    /**
     * Paciencia de los reintentos. Más corta que la del primer intento a propósito: si el
     * resolutor de la red no contestó, lo que importa es darle una respuesta a la app
     * antes de que ELLA se dé por vencida, no agotar los 3,5 s con cada alternativa.
     */
    private const val RETRY_TIMEOUT_MS = 1500
    /** Tamaño máximo seguro de payload DNS sobre MTU 1500 con IPv6 (1500 - 40 - 8). */
    private const val DEFAULT_MAX_RESPONSE_BYTES = 1452

    private data class UpstreamResult(
        val address: InetAddress,
        val network: Network?,
        val hasPhysicalInternetNetwork: Boolean = true,
        val transportLabel: String = "Desconocida"
    )

    private data class CachedUpstream(
        val address: InetAddress,
        val network: Network?,
        val hasPhysicalInternetNetwork: Boolean,
        val transportLabel: String,
        val cachedAtMs: Long,
        val epoch: Long
    )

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

    /** Red de seguridad por si algo cambia sin avisar por el callback. */
    private const val UPSTREAM_TTL_MS = 5 * 60_000L
    private const val UPSTREAM_UNBOUND_TTL_MS = 1_500L

    private val cacheEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var cachedUpstream: CachedUpstream? = null

    /** La llama KosherVpnService ante cualquier cambio de red o al (re)establecer el túnel. */
    fun invalidateUpstreamCache() {
        cacheEpoch.incrementAndGet()
        cachedUpstream = null
    }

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

    private fun getUpstreamDnsAddress(vpnService: VpnService): UpstreamResult {
        val now = android.os.SystemClock.elapsedRealtime()
        val currentEpoch = cacheEpoch.get()
        val cached = cachedUpstream
        if (cached != null && cached.epoch == currentEpoch) {
            val ttl = if (cached.network != null) UPSTREAM_TTL_MS else UPSTREAM_UNBOUND_TTL_MS
            if (now - cached.cachedAtMs < ttl) {
                return UpstreamResult(cached.address, cached.network, cached.hasPhysicalInternetNetwork, cached.transportLabel)
            }
        }

        val resolved = resolveUpstreamDns(vpnService)
        // Solo publicar si no hubo una invalidación concurrente mientras consultábamos ConnectivityManager.
        if (cacheEpoch.get() == currentEpoch) {
            cachedUpstream = CachedUpstream(
                address = resolved.address,
                network = resolved.network,
                hasPhysicalInternetNetwork = resolved.hasPhysicalInternetNetwork,
                transportLabel = resolved.transportLabel,
                cachedAtMs = android.os.SystemClock.elapsedRealtime(),
                epoch = currentEpoch
            )
        }
        return resolved
    }

    internal fun transportLabelForCaps(caps: android.net.NetworkCapabilities): String = when {
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "Datos móviles"
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
        else -> "Otro"
    }

    private fun resolveUpstreamDns(vpnService: VpnService): UpstreamResult {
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
                fun esUsable(net: Network, exigirValidada: Boolean): UpstreamResult? {
                    val caps = cm.getNetworkCapabilities(net) ?: return null
                    if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return null
                    if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
                    sawInternetCap = true
                    val label = transportLabelForCaps(caps)
                    if (sawTransportLabel == null) sawTransportLabel = label
                    val isValidated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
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

                    val dnsList = lp?.dnsServers ?: return null
                    var v6: InetAddress? = null
                    for (dns in dnsList) {
                        if (!isUsableResolver(dns)) continue
                        if (dns is Inet4Address) return UpstreamResult(dns, net, true, label)
                        if (v6 == null) v6 = dns
                    }
                    return v6?.let { UpstreamResult(it, net, true, label) }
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
        return UpstreamResult(
            fallbackAddress,
            fallbackNetwork,
            hasPhysicalInternet,
            fallbackTransportLabel ?: sawTransportLabel ?: "Desconocida"
        )
    }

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

    /** Reintenta otro resolutor si el actual respondió con error operativo (FORMERR/SERVFAIL/NOTIMP/REFUSED). */
    internal fun shouldRetryDnsResponse(
        responseBytes: ByteArray,
        length: Int,
        hasMoreResolvers: Boolean
    ): Boolean {
        if (!hasMoreResolvers || length < 12 || responseBytes.size < 12) return false
        val rcode = responseBytes[3].toInt() and 0x0F
        return rcode == 1 || rcode == 2 || rcode == 4 || rcode == 5
    }

    /** Detecta fallos de ruta/red caída donde re-vincular a la misma `Network` empeora el reintento. */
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
     * Decide si el siguiente reintento debe seguir usando `bindSocket(physicalNetwork)`:
     * - Ante error de red/ruta inalcanzable (`ENETUNREACH`, `EHOSTUNREACH`, `ENETDOWN`,
     *   `NoRouteToHostException`), se suelta de inmediato (B.40 #7).
     * - Ante timeout en el intento 0 (DNS del operador caído), se mantiene el vínculo en el
     *   intento 1 (`8.8.8.8` / `2001:4860:4860::8888`) para cubrir datos móviles sin validar.
     * - Si un intento ya reintentado (`attemptIndex >= 1`) vuelve a fallar con IOException
     *   (ej. Wi-Fi "agujero negro" sin salida que solo da timeout), se suelta el vínculo para
     *   que el siguiente resolutor (`1.1.1.1`) salga por la ruta por defecto del sistema.
     */
    internal fun shouldKeepBindingAfterFailure(
        currentlyBound: Boolean,
        attemptIndex: Int,
        error: Throwable
    ): Boolean {
        if (!currentlyBound) return false
        if (isUnreachableNetworkError(error)) return false
        return attemptIndex == 0
    }

    fun forwardDnsQuery(
        packet: IpPacketParser.ParsedPacket,
        output: FileOutputStream,
        vpnService: VpnService,
        maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES
    ) {
        val safeMaxResponseBytes = maxResponseBytes.coerceIn(512, 4096)
        var socket: DatagramSocket? = null
        try {
            if (Thread.currentThread().isInterrupted) return

            val upstreamResult = getUpstreamDnsAddress(vpnService)
            if (upstreamResult.network == null && !upstreamResult.hasPhysicalInternetNetwork) {
                return
            }
            var sock: DatagramSocket = DatagramSocket().also {
                socket = it
                vpnService.protect(it) // CRÍTICO: Evita bucle infinito de reentrada de red
                it.soTimeout = TIMEOUT_MS
            }
            val initialUpstream = upstreamResult.address
            var boundSuccessfully = false

            // Vincular el socket a la red física de donde sale el DNS.
            // Esto evita que el kernel elija la interfaz equivocada cuando
            // hay varias redes activas (Wi-Fi + datos móviles). Sin esto,
            // una ruta más específica de otra interfaz puede "robar" el
            // paquete y mandarlo a una red que no conoce el servidor DNS.
            upstreamResult.network?.let { physicalNetwork ->
                try {
                    physicalNetwork.bindSocket(sock)
                    boundSuccessfully = true
                } catch (e: Exception) {
                    android.util.Log.w("KosherVPN", "bindSocket a red física falló: ${e.message}")
                }
            }

            // Si el DNS está en riesgo de conflicto CGNAT (100.x.x.x) y bindSocket no tuvo éxito,
            // evitamos mandar el paquete a 100.x.x.x (el kernel lo desviaría al módem celular).
            var activeResolver = if (!boundSuccessfully && isCgnatConflictRisk(initialUpstream)) {
                android.util.Log.w("KosherVPN", "DNS $initialUpstream en rango CGNAT sin bindSocket; usando fallback $FALLBACK_DNS_PRIMARY")
                FALLBACK_DNS_PRIMARY
            } else {
                initialUpstream
            }

            val responseBuffer = ByteArray(4096)
            val responsePacket = DatagramPacket(responseBuffer, responseBuffer.size)
            var acceptedResponse: ByteArray? = null
            var fallbackErrorBytes: ByteArray? = null
            var lastFailureSummary: String? = null
            var keepBindingOnRetry = boundSuccessfully

            // ⚠️ ARREGLO 1/9/2026 (V-1). Antes esta cadena de reintentos colgaba de
            // `catch (e: SocketTimeoutException)`. Capturar IOException cubre timeouts,
            // ENETUNREACH/EHOSTUNREACH y PortUnreachableException.
            //
            // El orden importa: primero el resolutor de la red, después los fallbacks de
            // su misma familia IP y luego la familia alterna (cubre redes móviles IPv6 puras).
            val resolverList = LinkedHashSet<InetAddress>().apply {
                add(activeResolver)
                if (activeResolver is java.net.Inet6Address) {
                    add(FALLBACK_DNS_V6_PRIMARY)
                    add(FALLBACK_DNS_V6_SECONDARY)
                    add(FALLBACK_DNS_PRIMARY)
                    add(FALLBACK_DNS_SECONDARY)
                } else {
                    add(FALLBACK_DNS_PRIMARY)
                    add(FALLBACK_DNS_SECONDARY)
                    add(FALLBACK_DNS_V6_PRIMARY)
                    add(FALLBACK_DNS_V6_SECONDARY)
                }
            }.toList()

            for ((intento, resolver) in resolverList.withIndex()) {
                if (Thread.currentThread().isInterrupted) return
                try {
                    if (intento > 0) {
                        // Socket nuevo por intento: uno que ya falló con ENETUNREACH
                        // puede quedar asociado a la red muerta. Si el fallo previo NO
                        // fue de ruta/red caída (ej. timeout o RCODE de error del DNS del
                        // operador móvil), mantenemos bindSocket a la red física para no
                        // depender de la ruta por defecto antes de que Android valide datos.
                        sock.close()
                        sock = DatagramSocket()
                        socket = sock
                        vpnService.protect(sock)
                        if (keepBindingOnRetry) {
                            upstreamResult.network?.let { physicalNetwork ->
                                try {
                                    physicalNetwork.bindSocket(sock)
                                } catch (e: Exception) {
                                    keepBindingOnRetry = false
                                    android.util.Log.w("KosherVPN", "bindSocket en reintento falló: ${e.message}")
                                    sock.close()
                                    sock = DatagramSocket()
                                    socket = sock
                                    vpnService.protect(sock)
                                }
                            }
                        }
                        // Los reintentos van con menos paciencia que el primero: el
                        // objetivo es responderle rápido a la app, no insistir.
                        sock.soTimeout = RETRY_TIMEOUT_MS
                        android.util.Log.w("KosherVPN", "DNS $activeResolver no respondió o rechazó; reintentando con $resolver")
                    }
                    activeResolver = resolver
                    sock.send(DatagramPacket(packet.payload, packet.payload.size, resolver, UPSTREAM_DNS_PORT))
                    responsePacket.length = responseBuffer.size
                    sock.receive(responsePacket)

                    // Verificación 1: la respuesta tiene que venir del resolutor al que le
                    // preguntamos (comparando origen a mano sin connect(), ver B.18).
                    if (responsePacket.address != resolver) {
                        android.util.Log.w("KosherVPN", "Respuesta DNS descartada: vino de ${responsePacket.address}, no del resolutor consultado ($resolver).")
                        lastFailureSummary = "origen inesperado"
                        continue
                    }

                    // Verificación 2: el ID de transacción de la respuesta tiene que
                    // coincidir con el de la consulta.
                    if (responsePacket.length < 12 || packet.payload.size < 2 ||
                        responseBuffer[0] != packet.payload[0] ||
                        responseBuffer[1] != packet.payload[1]
                    ) {
                        android.util.Log.w("KosherVPN", "Respuesta DNS descartada: no coincide el ID de transacción.")
                        lastFailureSummary = "txid no coincide"
                        continue
                    }

                    val hasMoreResolvers = intento < resolverList.lastIndex
                    if (shouldRetryDnsResponse(responseBuffer, responsePacket.length, hasMoreResolvers)) {
                        val rcode = responseBuffer[3].toInt() and 0x0F
                        fallbackErrorBytes = responseBuffer.copyOfRange(0, responsePacket.length)
                        lastFailureSummary = "RCODE=$rcode"
                        android.util.Log.w("KosherVPN", "DNS $resolver devolvió RCODE=$rcode; probando siguiente resolutor")
                        continue
                    }

                    acceptedResponse = responseBuffer.copyOfRange(0, responsePacket.length)
                    break
                } catch (e: java.io.IOException) {
                    if (Thread.currentThread().isInterrupted) return
                    val unreachable = isUnreachableNetworkError(e)
                    if (intento == 0 || unreachable) {
                        invalidateUpstreamCache()
                    }
                    keepBindingOnRetry = shouldKeepBindingAfterFailure(
                        currentlyBound = keepBindingOnRetry,
                        attemptIndex = intento,
                        error = e
                    )
                    lastFailureSummary = "${e.javaClass.simpleName}: ${e.message}"
                    // Timeout, red inalcanzable, puerto cerrado: los tres se tratan igual
                    // y se pasa al siguiente resolutor. Se registra el motivo porque la
                    // diferencia entre "timeout" y "ENETUNREACH" es la que dice si el
                    // problema es el servidor o la ruta.
                    android.util.Log.w("KosherVPN", "Consulta a $resolver falló (${e.javaClass.simpleName}: ${e.message})")
                }
            }

            if (Thread.currentThread().isInterrupted) return

            // Contabilizar el intento upstream ya concluido (evita falsos positivos con consultas en vuelo).
            com.ejemplo.locksuite.service.KosherVpnService.noteUpstreamQuery()

            val rawResponse = acceptedResponse ?: fallbackErrorBytes
            if (rawResponse == null) {
                if (upstreamResult.hasPhysicalInternetNetwork) {
                    maybeLogTotalDnsFailure(upstreamResult.transportLabel, initialUpstream, lastFailureSummary)
                }
                return
            }

            // Respetar el MTU activo del túnel: si una respuesta upstream supera `safeMaxResponseBytes`,
            // el kernel la descartaría en silencio al escribirla en TUN. Se devuelve una respuesta
            // DNS válida con bit TC=1 (truncada) para que quepa holgadamente dentro del MTU.
            val responseBytes = if (rawResponse.size <= safeMaxResponseBytes) {
                rawResponse
            } else {
                android.util.Log.w(
                    "KosherVPN",
                    "Respuesta DNS (${rawResponse.size} B) excede límite MTU ($safeMaxResponseBytes B); enviando respuesta TC=1."
                )
                buildTruncatedDnsResponse(packet.payload, rawResponse) ?: return
            }

            val ipResponse = if (packet.isIpv6) {
                buildResponseIpPacketV6(packet, responseBytes)
            } else {
                buildResponseIpPacket(packet, responseBytes)
            }
            synchronized(output) {
                output.write(ipResponse)
            }
            // Señal de salud: prueba que el camino upstream + vuelta funciona.
            com.ejemplo.locksuite.service.KosherVpnService.noteUpstreamResponse()

        } catch (e: SocketTimeoutException) {
            // Sin respuesta, la app original recibirá timeout nativo.
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "Fallo reenviando consulta DNS: ${e.message}")
        } catch (e: java.lang.Error) {
            android.util.Log.e("KosherVPN", "Error crítico en envío de red: ${e.message}")
        } finally {
            socket?.close()
        }
    }

    /**
     * Construye una respuesta DNS mínima válida con bit TC=1 (Truncated) cuando una
     * respuesta upstream supera el MTU del túnel.
     */
    internal fun buildTruncatedDnsResponse(originalQuery: ByteArray, upstreamHeader: ByteArray): ByteArray? {
        if (originalQuery.size < 12 || upstreamHeader.size < 4) return null
        val questionEnd = findQuestionEnd(originalQuery)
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
     * Calcula dónde termina la PRIMERA pregunta del payload DNS (QNAME + QTYPE +
     * QCLASS), empezando en el byte 12. Devuelve -1 si la estructura no es válida.
     *
     * Hace falta para no copiar de más al armar la respuesta de bloqueo: ver el
     * comentario largo en sendBlockedDnsResponse().
     */
    private fun findQuestionEnd(payload: ByteArray): Int {
        var pos = 12
        while (pos < payload.size) {
            val len = payload[pos].toInt() and 0xFF
            if (len == 0) {
                pos += 1
                return if (pos + 4 <= payload.size) pos + 4 else -1
            }
            if ((len and 0xC0) == 0xC0) {
                // Puntero de compresión: ocupa 2 bytes y da por terminado el nombre.
                pos += 2
                return if (pos + 4 <= payload.size) pos + 4 else -1
            }
            pos += 1 + len
        }
        return -1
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

            val questionEnd = findQuestionEnd(originalPayload)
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

            val ipResponse = if (packet.isIpv6) {
                buildResponseIpPacketV6(packet, dnsResponse.array())
            } else {
                buildResponseIpPacket(packet, dnsResponse.array())
            }
            synchronized(output) {
                output.write(ipResponse)
            }
            // Contabilizar aparte de las respuestas upstream para que bloqueos locales
            // nunca oculten una caída del resolutor de salida en tunnelHealth().
            com.ejemplo.locksuite.service.KosherVpnService.noteBlockedResponse()
        } catch (e: Exception) {
            android.util.Log.w("KosherVPN", "Fallo enviando respuesta DNS bloqueada: ${e.message}")
        }
    }

    /**
     * Reconstruye un paquete IPv4 y UDP invertido con los datos reales de la respuesta.
     */
    private fun buildResponseIpPacket(
        original: IpPacketParser.ParsedPacket,
        dnsResponsePayload: ByteArray
    ): ByteArray {
        val udpLength = 8 + dnsResponsePayload.size
        val totalLength = 20 + udpLength

        val buffer = ByteBuffer.allocate(totalLength)

        // Header IPv4 (20 bytes)
        buffer.put((4 shl 4 or 5).toByte())
        buffer.put(0)
        buffer.putShort(totalLength.toShort())
        buffer.putShort(0)
        buffer.putShort(0)
        buffer.put(64.toByte())
        buffer.put(IpPacketParser.PROTO_UDP.toByte())
        buffer.putShort(0) // Checksum IP temporal
        buffer.put(original.destIp.address)
        buffer.put(original.sourceIp.address)

        // Header UDP (8 bytes)
        buffer.putShort(original.destPort.toShort())
        buffer.putShort(original.sourcePort.toShort())
        buffer.putShort(udpLength.toShort())
        buffer.putShort(0) // Checksum UDP temporal

        buffer.put(dnsResponsePayload)

        val result = buffer.array()
        insertIpChecksum(result)

        // Checksum UDP IPv4 opcional pero recomendado
        val udpChecksum = calculateUdpChecksumV4(original.destIp.address, original.sourceIp.address, udpLength, result)
        result[26] = (udpChecksum shr 8).toByte()
        result[27] = (udpChecksum and 0xFF).toByte()

        return result
    }

    /**
     * Reconstruye un paquete IPv6 y UDP invertido con checksum RFC 2460 válido.
     */
    private fun buildResponseIpPacketV6(
        original: IpPacketParser.ParsedPacket,
        dnsResponsePayload: ByteArray
    ): ByteArray {
        val udpLength = 8 + dnsResponsePayload.size
        val totalLength = 40 + udpLength

        val buffer = ByteBuffer.allocate(totalLength)

        // Header IPv6 (40 bytes)
        buffer.put(0x60.toByte()) // Version 6, Traffic Class 0
        buffer.put(0.toByte())
        buffer.putShort(0.toShort()) // Flow label
        buffer.putShort(udpLength.toShort()) // Payload length
        buffer.put(IpPacketParser.PROTO_UDP.toByte()) // Next Header
        buffer.put(64.toByte()) // Hop Limit
        buffer.put(original.destIp.address)
        buffer.put(original.sourceIp.address)

        // Header UDP (8 bytes)
        buffer.putShort(original.destPort.toShort())
        buffer.putShort(original.sourcePort.toShort())
        buffer.putShort(udpLength.toShort())
        buffer.putShort(0) // Checksum UDP temporal

        buffer.put(dnsResponsePayload)

        val result = buffer.array()
        // Checksum UDP IPv6 OBLIGATORIO (RFC 2460 / RFC 8200)
        val udpChecksum = calculateUdpChecksumV6(original.destIp.address, original.sourceIp.address, udpLength, result)
        result[46] = (udpChecksum shr 8).toByte()
        result[47] = (udpChecksum and 0xFF).toByte()

        return result
    }

    private fun calculateUdpChecksumV4(
        srcIp: ByteArray,
        dstIp: ByteArray,
        udpLength: Int,
        packet: ByteArray
    ): Int {
        var sum = 0L

        for (i in 0 until 4 step 2) {
            sum += ((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)
        }
        for (i in 0 until 4 step 2) {
            sum += ((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)
        }
        sum += IpPacketParser.PROTO_UDP
        sum += udpLength and 0xFFFF

        val udpStart = 20
        var i = 0
        while (i < udpLength - 1) {
            val word = ((packet[udpStart + i].toInt() and 0xFF) shl 8) or (packet[udpStart + i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < udpLength) {
            val word = (packet[udpStart + i].toInt() and 0xFF) shl 8
            sum += word
        }

        while (sum shr 16 != 0L) {
            sum = (sum and 0xFFFFL) + (sum shr 16)
        }

        var checksum = sum.toInt().inv() and 0xFFFF
        if (checksum == 0) checksum = 0xFFFF
        return checksum
    }

    private fun calculateUdpChecksumV6(
        srcIp: ByteArray,
        dstIp: ByteArray,
        udpLength: Int,
        packet: ByteArray
    ): Int {
        var sum = 0L

        for (i in 0 until 16 step 2) {
            sum += ((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)
        }
        for (i in 0 until 16 step 2) {
            sum += ((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)
        }
        sum += (udpLength shr 16) and 0xFFFF
        sum += udpLength and 0xFFFF
        sum += IpPacketParser.PROTO_UDP

        val udpStart = 40
        var i = 0
        while (i < udpLength - 1) {
            val word = ((packet[udpStart + i].toInt() and 0xFF) shl 8) or (packet[udpStart + i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < udpLength) {
            val word = (packet[udpStart + i].toInt() and 0xFF) shl 8
            sum += word
        }

        while (sum shr 16 != 0L) {
            sum = (sum and 0xFFFFL) + (sum shr 16)
        }

        var checksum = sum.toInt().inv() and 0xFFFF
        if (checksum == 0) checksum = 0xFFFF
        return checksum
    }

    /**
     * Calcula e inyecta el checksum obligatorio para la cabecera de IPv4 (RFC 791).
     */
    private fun insertIpChecksum(packet: ByteArray) {
        packet[10] = 0
        packet[11] = 0

        var sum = 0
        var i = 0
        while (i < 20) {
            val word = ((packet[i].toInt() and 0xFF) shl 8) or (packet[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        while (sum shr 16 != 0) {
            sum = (sum and 0xFFFF) + (sum shr 16)
        }
        val checksum = sum.inv() and 0xFFFF
        packet[10] = (checksum shr 8).toByte()
        packet[11] = (checksum and 0xFF).toByte()
    }
}
