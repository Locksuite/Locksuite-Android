package com.ejemplo.locksuite.util

import android.app.Application
import android.os.Build

/**
 * En qué proceso está corriendo este código. LockSuite tiene tres, y solo el principal lleva la VPN, la
 * accesibilidad, el Watchdog y Firebase. Los otros dos abren páginas de internet con el motor de Chrome:
 * van aparte para que, si ese motor se cae o se queda sin memoria, se cierre la ventana y no el filtro.
 *
 * ⚠️ En los procesos aparte NO se abren las preferencias de `PrefsHelper`, ni para leer. Android no coordina
 * dos procesos sobre el mismo archivo: el que lee mientras el otro escribe borra lo nuevo y repone la copia
 * vieja. Lo que tengan que guardar se lo piden al principal (`VerificationBridgeReceiver`).
 */
object AppProcess {

    /** Compras seguras. */
    const val SHOPPING = ":shopping"

    /** Verificación Google. */
    const val VERIFICATION = ":verificacion"

    /** Lo que sigue al nombre del paquete: vacío en el principal. */
    val suffix: String by lazy { suffixOf(currentName()) }

    val isMain: Boolean get() = suffix.isEmpty()

    internal fun suffixOf(processName: String): String = when {
        processName.endsWith(SHOPPING) -> SHOPPING
        processName.endsWith(VERIFICATION) -> VERIFICATION
        else -> ""
    }

    private fun currentName(): String = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            java.io.File("/proc/self/cmdline").readText(Charsets.UTF_8).trim('\u0000', ' ', '\n', '\r')
        }
    } catch (_: Throwable) {
        ""
    }
}
