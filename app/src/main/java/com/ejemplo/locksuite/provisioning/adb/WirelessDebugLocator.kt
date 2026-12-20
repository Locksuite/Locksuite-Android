package com.ejemplo.locksuite.provisioning.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Descubre mediante mDNS (`NsdManager`) los servicios locales de Depuración inalámbrica
 * (`_adb-tls-pairing._tcp` y `_adb-tls-connect._tcp`) introducidos en Android 11 (API 30).
 *
 * Todos los anuncios mDNS se filtran estrictamente contra las direcciones de red locales de
 * este dispositivo para evitar intentar conectarse a otro teléfono en el mismo Wi-Fi.
 */
object WirelessDebugLocator {

    const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp"
    const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp"

    data class DiscoveredService(
        val serviceName: String,
        val serviceType: String,
        val host: String,
        val port: Int
    )

    fun isSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.R

    /**
     * Inicia descubrimiento continuo mDNS para [serviceType] invocando [onResolved] cuando
     * aparece un servicio que pertenece a este mismo dispositivo, y [onLost] si desaparece.
     */
    fun startDiscovery(
        context: Context,
        serviceType: String,
        onResolved: (DiscoveredService) -> Unit,
        onLost: (String) -> Unit = {},
        onFailure: (String) -> Unit = {}
    ): Closeable {
        if (!isSupported()) {
            onFailure("La depuración inalámbrica mDNS requiere Android 11 o superior.")
            return Closeable { }
        }
        val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            onFailure("NsdManager no disponible en este dispositivo.")
            return Closeable { }
        }

        val stopped = AtomicBoolean(false)
        val pendingQueue = ArrayDeque<NsdServiceInfo>()
        var resolving = false
        val lock = Any()

        fun pumpNext() {
            val nextInfo: NsdServiceInfo?
            synchronized(lock) {
                if (stopped.get() || resolving || pendingQueue.isEmpty()) return
                resolving = true
                nextInfo = pendingQueue.removeFirst()
            }
            if (nextInfo == null) return

            try {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(
                    nextInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            synchronized(lock) { resolving = false }
                            pumpNext()
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            synchronized(lock) { resolving = false }
                            val port = serviceInfo.port
                            val addresses = extractAddresses(serviceInfo)
                            val localHosts = localDeviceAddresses()
                            val matchingAddr = findLocalMatchingAddress(addresses, localHosts)
                            if (port in 1..65535 && matchingAddr != null) {
                                onResolved(
                                    DiscoveredService(
                                        serviceName = serviceInfo.serviceName ?: "",
                                        serviceType = serviceType,
                                        host = matchingAddr,
                                        port = port
                                    )
                                )
                            }
                            pumpNext()
                        }
                    }
                )
            } catch (_: Exception) {
                synchronized(lock) { resolving = false }
                pumpNext()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (stopped.get()) return
                synchronized(lock) {
                    if (pendingQueue.size < 16) {
                        pendingQueue.addLast(serviceInfo)
                    }
                }
                pumpNext()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!stopped.get()) {
                    onLost(serviceInfo.serviceName ?: "")
                }
            }

            override fun onDiscoveryStopped(regType: String) = Unit

            override fun onStartDiscoveryFailed(regType: String, errorCode: Int) {
                if (stopped.compareAndSet(false, true)) {
                    onFailure("No se pudo iniciar búsqueda mDNS ($regType, código $errorCode).")
                }
            }

            override fun onStopDiscoveryFailed(regType: String, errorCode: Int) {
                stopped.set(true)
            }
        }

        try {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            stopped.set(true)
            onFailure("Error al iniciar descubrimiento mDNS: ${e.message}")
            return Closeable { }
        }

        return Closeable {
            if (stopped.compareAndSet(false, true)) {
                synchronized(lock) { pendingQueue.clear() }
                try {
                    nsdManager.stopServiceDiscovery(discoveryListener)
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Espera hasta [timeoutMs] al primer servicio local válido del tipo [serviceType]. */
    suspend fun discoverFirstLocalService(
        context: Context,
        serviceType: String,
        timeoutMs: Long = 10_000L
    ): DiscoveredService? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            val closed = AtomicBoolean(false)
            val sessionRef = java.util.concurrent.atomic.AtomicReference<Closeable?>(null)
            fun closeSession() {
                if (closed.compareAndSet(false, true)) {
                    try {
                        sessionRef.getAndSet(null)?.close()
                    } catch (_: Exception) {
                    }
                }
            }
            val created = startDiscovery(
                context = context,
                serviceType = serviceType,
                onResolved = { found ->
                    if (completed.compareAndSet(false, true)) {
                        closeSession()
                        if (cont.isActive) cont.resume(found)
                    }
                },
                onFailure = {
                    if (completed.compareAndSet(false, true)) {
                        closeSession()
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
            sessionRef.set(created)
            if (closed.get() || completed.get()) {
                try {
                    sessionRef.getAndSet(null)?.close()
                } catch (_: Exception) {
                }
            }
            cont.invokeOnCancellation {
                completed.set(true)
                closeSession()
            }
        }
    }

    private fun extractAddresses(serviceInfo: NsdServiceInfo): List<InetAddress> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val multi = serviceInfo.hostAddresses
            if (multi.isNotEmpty()) return multi
        }
        @Suppress("DEPRECATION")
        val legacy = serviceInfo.host
        return if (legacy != null) listOf(legacy) else emptyList()
    }

    internal fun findLocalMatchingAddress(
        candidates: List<InetAddress>,
        localHosts: Set<String>
    ): String? {
        // Priorizar IPv4 o loopback primero cuando el daemon escucha dual-stack, evitando zonas IPv6 frágiles.
        val sorted = candidates.sortedBy { if (it.address.size == 4) 0 else 1 }
        for (addr in sorted) {
            val normalized = normalizeIpHost(addr.hostAddress) ?: continue
            if (addr.isLoopbackAddress || normalized in localHosts) {
                // Para conectar localmente cuando el daemon pertenece a este equipo, devolvemos 127.0.0.1 si es IPv4 local
                // o la IP resuelta literal (para TLS pairing/connect de Android).
                return normalized
            }
        }
        return null
    }

    internal fun matchesLocalAddress(
        candidateHosts: Collection<String>,
        localHosts: Set<String>
    ): Boolean {
        return candidateHosts.any { raw ->
            val norm = normalizeIpHost(raw) ?: return@any false
            norm == "127.0.0.1" || norm == "::1" || norm in localHosts
        }
    }

    internal fun normalizeIpHost(rawHost: String?): String? {
        if (rawHost.isNullOrBlank()) return null
        val cleaned = rawHost
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
            .substringBefore('%')
            .lowercase(Locale.ROOT)
        return cleaned.ifEmpty { null }
    }

    internal fun localDeviceAddresses(): Set<String> {
        val out = linkedSetOf("127.0.0.1", "::1")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    normalizeIpHost(addrs.nextElement().hostAddress)?.let { out.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }
}
