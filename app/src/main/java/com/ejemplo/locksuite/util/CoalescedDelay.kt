package com.ejemplo.locksuite.util

/**
 * 30/12/2026 (B.173) — reloj de un re-escaneo diferido: junta una ráfaga de eventos en UNA sola
 * revisión, pero **no deja que una ráfaga que no termina nunca la postergue para siempre**.
 *
 * El problema que resuelve: el patrón `removeCallbacks(r); postDelayed(r, 300)` espera a que la
 * pantalla se quede quieta 300 ms. Con un video, una cuenta regresiva o una animación a la vista la
 * pantalla no se queda quieta NUNCA (llega un aviso cada 100 ms), así que la revisión se corría
 * siempre para adelante y no se hacía. Justo las pantallas que hay que bloquear —los Clips de
 * Mercado Libre, un canal de WhatsApp con video— son las que se mueven sin parar.
 *
 * Ahora la espera es la misma cuando la pantalla se queda quieta, y si no se queda quieta la
 * revisión se hace igual al llegar a [maxWaitMs] desde el primer aviso.
 *
 * Es aritmética pura (el reloj entra como parámetro) para poder probarla sin Android. No es
 * segura entre hilos a propósito: se usa solo desde el hilo principal.
 */
class CoalescedDelay(private val quietMs: Long, private val maxWaitMs: Long) {

    private var firstEventAt = NONE

    /** Llegó un aviso: cuántos ms hay que esperar, desde [nowMs], para hacer la revisión. */
    fun onEvent(nowMs: Long): Long {
        if (firstEventAt == NONE || nowMs < firstEventAt) firstEventAt = nowMs
        val leftUntilDeadline = maxWaitMs - (nowMs - firstEventAt)
        return minOf(quietMs, leftUntilDeadline).coerceAtLeast(0L)
    }

    /** La revisión se hizo (o se canceló): el próximo aviso empieza una ráfaga nueva. */
    fun reset() {
        firstEventAt = NONE
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}
