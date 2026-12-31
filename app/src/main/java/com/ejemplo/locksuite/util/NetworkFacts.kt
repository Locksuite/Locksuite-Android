package com.ejemplo.locksuite.util

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * Por dónde va una red y si llega a internet.
 *
 * Existe por una falla de Android 11. El `ConnectivityManager` es uno solo por proceso, y si el
 * sistema avisa un cambio de proxy mientras el proceso está naciendo, queda creado a nombre de
 * «android» hasta que el proceso muera. Le toca justo a LockSuite: cada VPN que se baja dispara ese
 * aviso, y cuando LockSuite se cae y vuelve, la que se acaba de bajar es la suya. Desde ahí
 * `getNetworkCapabilities` tira `SecurityException: Package android does not belong to…` y el filtro
 * no sabía si había red ni cuál. Las consultas viejas no miran ese nombre. Android 12 lo corrigió.
 */
internal data class NetworkFacts(
    val transport: Transport,
    val hasInternet: Boolean,
    /** Android comprobó que llega a internet (no es un portal cautivo sin pasar). */
    val validated: Boolean
) {
    enum class Transport(val label: String) {
        CELLULAR("Datos móviles"),
        WIFI("Wi-Fi"),
        ETHERNET("Ethernet"),
        VPN("VPN"),
        OTHER("Otro")
    }

    val isVpn: Boolean get() = transport == Transport.VPN

    companion object {
        /** `null` si la red ya no existe. */
        fun of(cm: ConnectivityManager, network: Network): NetworkFacts? = try {
            cm.getNetworkCapabilities(network)?.let { fromCapabilities(it) }
        } catch (_: SecurityException) {
            fromNetworkInfo(cm, network)
        }

        private fun fromCapabilities(caps: NetworkCapabilities) = NetworkFacts(
            transport = when {
                // Primero la VPN: desde Android 9 lleva también el transporte de la red de abajo.
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Transport.VPN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
                else -> Transport.OTHER
            },
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        )

        @Suppress("DEPRECATION")
        private fun fromNetworkInfo(cm: ConnectivityManager, network: Network): NetworkFacts? {
            val info = cm.getNetworkInfo(network) ?: return null
            // La telefónica tiene redes conectadas que no dan internet (llamadas por 4G), y acá no se
            // distinguen: solo se cree la que Android está usando.
            val inUse = info.isConnected && network == cm.activeNetwork
            return NetworkFacts(transportOfType(info.type), hasInternet = inUse, validated = inUse)
        }

        @Suppress("DEPRECATION")
        internal fun transportOfType(type: Int): Transport = when (type) {
            ConnectivityManager.TYPE_VPN -> Transport.VPN
            ConnectivityManager.TYPE_MOBILE -> Transport.CELLULAR
            ConnectivityManager.TYPE_WIFI -> Transport.WIFI
            ConnectivityManager.TYPE_ETHERNET -> Transport.ETHERNET
            else -> Transport.OTHER
        }
    }
}
