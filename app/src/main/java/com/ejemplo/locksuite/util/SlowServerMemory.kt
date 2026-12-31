package com.ejemplo.locksuite.util

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Recuerda por un rato qué servidores DNS no contestaron a tiempo mientras otro sí.
 *
 * El castigo empieza en un minuto y se duplica si vuelve a pasar (tope: diez), y se borra en
 * cuanto el servidor contesta o cambia la red. Nunca se deja de preguntarle: solo va al final.
 */
internal class SlowServerMemory(
    private val firstPenaltyMs: Long = 60_000L,
    private val maxPenaltyMs: Long = 600_000L
) {
    private class Entry(val untilMs: Long, val penaltyMs: Long)

    private val entries = ConcurrentHashMap<InetAddress, Entry>()

    fun isSlow(server: InetAddress, nowMs: Long): Boolean {
        val entry = entries[server] ?: return false
        return nowMs < entry.untilMs
    }

    fun silent(server: InetAddress, nowMs: Long) {
        val previous = entries[server]
        // Varias consultas en paralelo descubren lo mismo: cuentan como una sola vez.
        if (previous != null && nowMs < previous.untilMs) return
        val penalty = if (previous == null) firstPenaltyMs else (previous.penaltyMs * 2).coerceAtMost(maxPenaltyMs)
        entries[server] = Entry(nowMs + penalty, penalty)
    }

    fun answered(server: InetAddress) {
        entries.remove(server)
    }

    fun clear() = entries.clear()
}
