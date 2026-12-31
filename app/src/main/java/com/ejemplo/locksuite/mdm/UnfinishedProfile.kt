package com.ejemplo.locksuite.mdm

/**
 * El perfil que se está aplicando en este momento, anotado en disco mientras dura (31/12/2026, B.173).
 *
 * Aplicar un perfil son unos 50 cambios, y en un equipo lento tarda 15 a 20 segundos. Si el proceso muere en
 * el medio (Android lo cierra, se apaga el celular) quedaba la mitad aplicada y no se enteraba nadie. Con esta
 * nota, el arranque siguiente lo termina: ver `PolicyManager.resumeInterruptedProfile`.
 */
internal data class UnfinishedProfile(
    /** El perfil maestro, o vacío si es uno importado. */
    val masterId: String = "",
    val withPostEnrollment: Boolean = true,
    /** El perfil entero, si es importado. */
    val json: String = "",
    val defaultWebViewBlocks: Boolean = true,
    /** Cuántas veces ya se retomó. */
    val resumed: Int = 0
) {
    /** El intento siguiente. `null` cuando ya fueron muchos: quizás aplicarlo es justo lo que cierra a LockSuite. */
    fun next(): UnfinishedProfile? = if (resumed < MAX_RESUMES) copy(resumed = resumed + 1) else null

    fun encode(): String =
        listOf(resumed, masterId, withPostEnrollment, defaultWebViewBlocks, json).joinToString("\n")

    companion object {
        const val KEY = "profile_in_progress"
        const val MAX_RESUMES = 2

        fun decode(text: String): UnfinishedProfile? {
            val parts = text.split("\n", limit = 5)
            if (parts.size != 5 || (parts[1].isEmpty() && parts[4].isEmpty())) return null
            return UnfinishedProfile(
                masterId = parts[1],
                withPostEnrollment = parts[2].toBoolean(),
                json = parts[4],
                defaultWebViewBlocks = parts[3].toBoolean(),
                resumed = parts[0].toIntOrNull() ?: return null
            )
        }
    }
}
