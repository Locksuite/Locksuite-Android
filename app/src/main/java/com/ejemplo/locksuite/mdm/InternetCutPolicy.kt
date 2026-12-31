package com.ejemplo.locksuite.mdm

import java.util.Locale

/**
 * «Bloquear Todo el Internet», también a nivel DNS.
 *
 * 30/12/2026 (B.173): el interruptor solo ponía un proxy global que apunta a la nada. Eso corta a
 * los navegadores y a casi todas las apps, pero las que arman sus conexiones por su cuenta
 * (mensajería, llamadas, juegos) no miran el proxy y seguían conectadas con el bloqueo encendido.
 *
 * Quedan afuera del corte únicamente:
 *  - los nombres por donde llega la orden del panel de DEVOLVER internet (sin eso habría que tener
 *    el celular en la mano para destrabarlo);
 *  - la hora, porque con el reloj corrido fallan todas las conexiones seguras al volver;
 *  - las llamadas por Wi-Fi de la telefónica, que son teléfono y no internet.
 *
 * Una regla «Forzar permitir» puesta a mano le sigue ganando, como a todo lo demás.
 */
object InternetCutPolicy {

    const val PREF_KEY = "internet_blocked"

    private val RESCUE: List<String> = buildList {
        add("mtalk.google.com")
        add("mtalk4.google.com")
        for (i in 1..8) add("alt$i-mtalk.google.com")
        add("connectivitycheck.gstatic.com")
        add("connectivitycheck.android.com")
        add("time.android.com")
        add("time.google.com")
        add("ntp.org")
        add("3gppnetwork.org")
    }

    fun isRescueDomain(domain: String?): Boolean {
        val norm = domain?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        if (norm.isEmpty()) return false
        return RESCUE.any { norm == it || norm.endsWith(".$it") }
    }
}
