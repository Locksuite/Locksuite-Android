package com.ejemplo.locksuite.util

/**
 * Cuándo creerle a la lectura «¿corre la accesibilidad?». Lógica pura, con pruebas; el candado lo pone
 * [AccessibilityEnforcer]. Separada de ahí el 31/12/2026 (B.173).
 */
class AccessibilityDebounce {

    companion object {
        /**
         * Es el antirrebote que mata el vaivén. Activar o desactivar un servicio de accesibilidad pasa por estados
         * intermedios de decenas o cientos de milisegundos; sin esto, cada uno de esos estados disparaba una
         * suspensión o una des-suspensión de todas las apps del equipo.
         */
        const val CONFIRM_MS = 1_200L

        /**
         * Recién arrancado el proceso, «habilitada en Ajustes pero sin enlazar» es lo normal: Android la está
         * enlazando, y en un celular lento eso tarda varios segundos. Sin esta paciencia, en cada encendido y en cada
         * actualización asomaba la pantalla roja y se suspendían apps para soltarlas enseguida.
         */
        const val START_GRACE_MS = 30_000L
    }

    private var raw: Boolean? = null
    private var since = 0L

    /** Lo último que se dio por cierto. Null: en este proceso todavía no se sabe. */
    var confirmed: Boolean? = null
        private set

    /** Hay una lectura distinta de lo confirmado: conviene volver a mirar enseguida. */
    val unconfirmed: Boolean get() = raw != null && raw != confirmed

    /**
     * Una lectura más. Devuelve lo confirmado, que puede ser todavía null.
     * [enabled]: habilitada en Ajustes. Solo importa si no corre.
     */
    fun read(running: Boolean, enabled: Boolean, now: Long): Boolean? {
        if (raw != running) {
            raw = running
            since = now
            return confirmed   // Cambió recién: todavía no se le cree.
        }
        if (now - since >= if (starting(running, enabled)) START_GRACE_MS else CONFIRM_MS) confirmed = running
        return confirmed
    }

    /** Un aviso certero (el propio servicio al conectarse o caerse): se cree en el acto, salvo que recién esté arrancando. */
    fun certain(running: Boolean, enabled: Boolean, now: Long) {
        if (starting(running, enabled)) {
            read(running, enabled, now)
            return
        }
        raw = running
        since = now
        confirmed = running
    }

    fun reset() {
        raw = null
        since = 0L
    }

    private fun starting(running: Boolean, enabled: Boolean) = !running && enabled && confirmed == null
}
