package com.ejemplo.locksuite.util

/**
 * Qué hacer con la pantalla roja («la accesibilidad está apagada») en cada vuelta del Watchdog, que es cada 5 s mientras
 * dure. Lógica pura, con pruebas. 31/12/2026 (B.173).
 */
object RedScreenPolicy {

    /** Evita dos aperturas pegadas cuando, además de la vuelta normal, llega un aviso inmediato. */
    const val MIN_GAP_MS = 3_000L
    /** Una llamada no suena más que esto. Si «sigue sonando», es que el aviso de Android quedó trabado: no se le cree. */
    const val MAX_RING_MS = 90_000L

    enum class Action {
        NONE,
        /** No se ve: abrirla. */
        OPEN,
        /**
         * Ya se ve: traerla adelante igual, porque otra app puede estar en una ventana flotante por encima, pero sin
         * armarla de cero. Se armaba cada 5 s: parpadeaba y el texto volvía arriba, y en una pantalla chica no se
         * llegaba a los botones.
         */
        BRING_FORWARD,
    }

    /** [ringingForMs]: hace cuánto que suena una llamada, o null si no suena ninguna. */
    fun decide(
        adminSession: Boolean,
        paused: Boolean,
        sinceLastMs: Long,
        screenOn: Boolean,
        ringingForMs: Long?,
        visible: Boolean,
    ): Action = when {
        adminSession || paused || sinceLastMs <= MIN_GAP_MS -> Action.NONE
        // Con la pantalla apagada no hay nada que tapar, y abrirla la prende: el celular no dormía nunca.
        !screenOn -> Action.NONE
        // Quedaba encima del botón de atender. Cuando deja de sonar, vuelve.
        ringingForMs != null && ringingForMs < MAX_RING_MS -> Action.NONE
        visible -> Action.BRING_FORWARD
        else -> Action.OPEN
    }
}
