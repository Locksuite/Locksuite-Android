package com.ejemplo.locksuite.util

/**
 * Paciencia con las apps colgadas (31/12/2026, B.173).
 *
 * Para mirar la pantalla de otra app, el servicio de accesibilidad le pregunta a ESA app, y Android
 * espera su respuesta hasta 5 s por pregunta (`AccessibilityInteractionClient`, igual de Android 7 a
 * 16). Las preguntas salen del hilo principal de LockSuite: con una app colgada adelante, la ventana
 * eran 5 s, el plan B otros 5 y cada control que faltaba leer 5 más. Mientras tanto LockSuite entero
 * quedaba congelado con ella (la pantalla de inicio, la Tienda, el panel), hasta el cartel «LockSuite
 * no responde», cuyo botón «Cerrar app» deja el equipo sin filtro (B.125).
 *
 * La regla es una sola espera larga por vez. Después de una pregunta sin respuesta:
 *  - no se le pregunta nada a nadie por [breatherMs], para que el hilo principal atienda lo pendiente;
 *  - a esa ventana no se le pregunta por [firstRestMs], y el doble cada vez que vuelva a fallar, hasta
 *    [maxRestMs];
 *  - si la ventana emite un aviso después de eso, revivió: se le vuelve a preguntar en el acto.
 *
 * No afloja ningún bloqueo: una app que contesta, aunque sea lento, nunca entra acá; la que no contesta
 * ya devolvía "nada" (después de 5 s); y lo que se dejó sin mirar se mira de nuevo en [nextLookAt].
 *
 * Las horas son de `SystemClock.uptimeMillis()`, el reloj de los avisos. No usa Android para poder
 * probarla.
 */
class FrozenWindowGuard(
    private val timeoutMs: Long = 4_500L,
    private val breatherMs: Long = 250L,
    private val firstRestMs: Long = 3_000L,
    private val maxRestMs: Long = 24_000L,
    private val maxLooks: Int = 4,
    private val forgetMs: Long = 60_000L
) {
    private class Rest(val since: Long, val until: Long, val lengthMs: Long, val misses: Int)

    private val resting = HashMap<Int, Rest>(4)
    private var breatherUntil = 0L
    private var lookAt = NEVER

    /**
     * Cuántas preguntas quedaron sin respuesta desde siempre. Si cambió durante un recorrido, lo que se
     * juntó está incompleto: no alcanza para decidir "no está".
     */
    @get:Synchronized
    var unanswered = 0L
        private set

    @Synchronized
    fun anyResting(): Boolean = resting.isNotEmpty()

    /** ¿Se le puede preguntar algo a la ventana [windowId]? */
    @Synchronized
    fun mayAsk(windowId: Int, now: Long): Boolean {
        if (resting.isEmpty()) return true
        val rest = resting[windowId]
        if (rest != null && now < rest.until) {
            wantLook(rest)
        } else if (now < breatherUntil) {
            lookAt = minOf(lookAt, breatherUntil)
        } else {
            return true
        }
        unanswered++
        return false
    }

    /** Anota cómo terminó una pregunta. `true` si la ventana acaba de quedar descansando. */
    @Synchronized
    fun onAnswer(windowId: Int, askedAt: Long, now: Long, answered: Boolean): Boolean {
        if (answered) {
            if (resting.isNotEmpty()) {
                resting.remove(windowId)
                resting.values.removeAll { now - it.until > forgetMs } // ventanas que ya no existen
            }
            return false
        }
        if (now - askedAt < timeoutMs) return false
        unanswered++
        val before = resting[windowId]
        val length = if (before == null) firstRestMs else (before.lengthMs * 2).coerceAtMost(maxRestMs)
        val rest = Rest(now, now + length, length, (before?.misses ?: 0) + 1)
        resting[windowId] = rest
        breatherUntil = now + breatherMs
        wantLook(rest)
        return true
    }

    /** Llegó un aviso de [windowId], emitido a las [emittedAt]. */
    @Synchronized
    fun onEvent(windowId: Int, emittedAt: Long) {
        if (resting.isEmpty()) return
        val rest = resting[windowId] ?: return
        if (emittedAt >= rest.since) resting.remove(windowId)
    }

    /** Cuándo volver a mirar la pantalla porque algo quedó sin mirar; `null` si no hace falta. */
    @Synchronized
    fun nextLookAt(): Long? = lookAt.takeIf { it != NEVER }

    /** Empieza esa revisión. */
    @Synchronized
    fun startLook() {
        lookAt = NEVER
    }

    /** Con la app muerta para siempre no se insiste sin fin: después de [maxLooks], solo si da señales. */
    private fun wantLook(rest: Rest) {
        if (rest.misses <= maxLooks) lookAt = minOf(lookAt, rest.until)
    }

    private companion object {
        const val NEVER = Long.MAX_VALUE
    }
}
