package com.ejemplo.locksuite.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import com.ejemplo.locksuite.diag.DiagLog
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.receiver.BootReceiver

/**
 * 30/12/2026 (B.173) — UN PROXY PUESTO A MANO EN LA RED NO SALTEA EL FILTRO (Android 7, 8 y 9).
 *
 * En los ajustes avanzados de un Wi-Fi cualquiera puede escribir un proxy. En Android 7, 8 y 9 ese
 * proxy vale para todas las apps **aunque haya una VPN prendida**: el navegador le pide cada sitio
 * por su nombre al proxy, el celular no hace ninguna consulta DNS y el filtro no se entera. Desde
 * Android 10 cada app recibe el proxy de SU red, que es el túnel y no tiene ninguno (comprobado en
 * `ConnectivityService.getProxyForNetwork` de 7.1, 8.1, 9 y 10).
 *
 * La salida es el proxy general del Device Owner, que le gana al de la red, con TODOS los sitios
 * exceptuados: las apps lo leen, ven que no les toca usarlo para nada y salen directo, o sea por el
 * DNS del túnel. Se pone solo mientras la red conectada tenga un proxy, y se saca solo.
 *
 * No confundirlo con el proxy a puerto muerto de [BootGate], que CORTA internet. Este usa otro
 * puerto para que cada uno reconozca el suyo en los ajustes del sistema y no se pisen.
 */
object NetworkProxyGuard {

    private const val TAG = "LockSuite_NetProxy"
    private const val HOST = "127.0.0.1"
    private const val PORT = 9998
    private const val EVERY_SITE = "*"

    private val lock = Any()

    internal enum class Action { NONE, PUT, REMOVE }

    fun neutralProxy(): ProxyInfo = ProxyInfo.buildDirectProxy(HOST, PORT, listOf(EVERY_SITE))

    /** Idempotente y barato: sin proxy en la red son un par de lecturas y sale. Nunca lanza. */
    fun reconcile(context: Context) = synchronized(lock) {
        try {
            val present = BootGate.isGlobalProxy(context, HOST, PORT.toString())
            val networkHasProxy = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && connectedNetworkHasProxy(context)
            if (!present && !networkHasProxy) return@synchronized

            val policy = PolicyManager(context)
            val action = decide(
                wanted = networkHasProxy && BootReceiver.shouldVpnBeRunning(context),
                internetCut = policy.isInternetBlocked() || BootGate.isActive(context),
                present = present
            )
            if (action == Action.NONE) return@synchronized
            if (policy.setNetworkProxyNeutralized(action == Action.PUT)) {
                DiagLog.i(
                    "vpn",
                    if (action == Action.PUT) "La red tiene un proxy puesto a mano: anulado para que no saltee el filtro"
                    else "La red ya no tiene proxy: se sacó el que lo anulaba"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo revisar el proxy de la red: ${e.message}")
        }
    }

    /** Con internet cortado a propósito manda el proxy a puerto muerto, y no se lo toca. */
    internal fun decide(wanted: Boolean, internetCut: Boolean, present: Boolean): Action = when {
        internetCut -> Action.NONE
        wanted && !present -> Action.PUT
        !wanted && present -> Action.REMOVE
        else -> Action.NONE
    }

    private fun connectedNetworkHasProxy(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { network ->
            val proxy = cm.getLinkProperties(network)?.httpProxy ?: return@any false
            val caps = cm.getNetworkCapabilities(network) ?: return@any false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && skipsFilter(
                cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                host = proxy.host,
                hasScript = proxy.pacFileUrl != null && proxy.pacFileUrl != Uri.EMPTY
            )
        }
    }

    /**
     * En un Wi-Fi se anula cualquier proxy. En datos móviles, solo si es una dirección pública: algunas
     * telefónicas traen uno propio en su red interna, y anularlo dejaría el celular sin datos.
     */
    internal fun skipsFilter(cellular: Boolean, host: String?, hasScript: Boolean): Boolean = when {
        cellular -> isPublicIpv4(host)
        else -> hasScript || !host.isNullOrBlank()
    }

    internal fun isPublicIpv4(host: String?): Boolean {
        val parts = host?.trim()?.split('.') ?: return false
        if (parts.size != 4) return false
        val o = parts.map { p -> p.toIntOrNull()?.takeIf { it in 0..255 && p.length <= 3 } ?: return false }
        return !(
            o[0] == 0 || o[0] == 10 || o[0] == 127 || o[0] >= 224 ||
                (o[0] == 100 && o[1] in 64..127) ||
                (o[0] == 169 && o[1] == 254) ||
                (o[0] == 172 && o[1] in 16..31) ||
                (o[0] == 192 && o[1] == 168)
            )
    }
}
