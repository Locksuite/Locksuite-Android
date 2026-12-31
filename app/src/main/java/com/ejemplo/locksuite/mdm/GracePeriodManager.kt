package com.ejemplo.locksuite.mdm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * GracePeriodManager — PERÍODO DE GRACIA CON CIERRE AUTOMÁTICO (10/9/2026).
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * QUÉ PIDIÓ EL DUEÑO, TEXTUAL
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * *"tiene que haber un perfil de auto personalización, donde se bloqueará todo lo no
 * kosher, y lo que no es tan claro quedará a decisión del usuario por un tiempo que yo
 * especifique, y lo mismo la tienda de apps quedará abierta, y yo pondré que por ejemplo
 * después de 2 días se cierre todo"*.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * POR QUÉ ESTO VALE MUCHO MÁS QUE UN TEMPORIZADOR
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * Lo interesante no es que se cierre solo a los dos días: es **qué pasa durante esos dos
 * días**. Con el modo lista blanca en SIMULACIÓN (B.53), el equipo va anotando cada
 * dominio que quedaría afuera y lo publica al panel agregado por dominio y cantidad. O
 * sea que el período de gracia **es el mecanismo que llena el catálogo**.
 *
 * Sin esto, pasar un equipo a estricto es adivinar qué apps y qué dominios necesita esa
 * persona — y B.53 ya dejó anotado que ninguna lista escrita de antemano puede estar
 * completa (los backends cambian sin aviso y varían por país). Con esto, se le da el
 * equipo, se lo usa normal dos días, y al cerrar se cierra **con la lista de lo que esa
 * persona realmente usó**.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * LOS TRES PROBLEMAS REALES, Y CÓMO SE RESUELVE CADA UNO
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * **1. El reloj del equipo se puede atrasar, y entonces el vencimiento no llega nunca.**
 *
 * No es hipotético: este proyecto ya lo pagó dos veces. B.26 causa 3 — un equipo sin SIM
 * ni hora de red rechazaba TODOS los comandos para siempre porque el reloj estaba corrido.
 * Y B.29 — el latido no avanzaba en sueño profundo porque `Handler.postDelayed` cuenta con
 * `SystemClock.uptimeMillis()`.
 *
 * Acá hay **dos relojes y se cierra con el que primero venza**:
 *
 *   · **Reloj de pared** (`System.currentTimeMillis()`): cuenta aunque el equipo esté
 *     apagado, que es el caso normal. Lo puede mover el usuario.
 *   · **Acumulador de tiempo real** (`SystemClock.elapsedRealtime()`): avanza con el
 *     equipo encendido incluso en sueño profundo, y **no lo puede tocar nadie** — pero se
 *     reinicia en cada arranque, así que se acumula a mano en cada vuelta del Watchdog.
 *
 * Ninguno alcanza solo: el de pared se puede atrasar, y el acumulador no cuenta el tiempo
 * con el equipo apagado. Juntos, atrasar el reloj solo consigue que el cierre lo dispare
 * el otro. Y encima el perfil enciende `DISALLOW_CONFIG_DATE_TIME`, así que el usuario ni
 * siquiera puede tocar la hora — esa es la defensa de adelante; estos dos relojes son la
 * red de atrás.
 *
 * **2. Si el cierre no dispara, el equipo queda abierto para siempre.**
 *
 * Es literal el riesgo que B.11 dejó anotado para la suspensión: *"un equipo que quede
 * suspendido por olvido es un equipo sin ninguna protección — no hay expiración
 * automática"*. Acá el cierre lo fuerza el **`WatchdogWorker`**, que corre cada 15 minutos
 * y es **lo único del proyecto que sobrevive a que muera el proceso** (así lo describe el
 * mapa de archivos de la sección A). Se chequea además en el ciclo de 20 s del servicio de
 * primer plano y al arrancar el equipo, pero el Worker es el que garantiza que pase.
 *
 * **3. Al cerrar NO se pasa la lista blanca a "bloquear de verdad".**
 *
 * Sería tentador —el catálogo ya está lleno— y sería exactamente lo que B.53 pidió evitar:
 * ese paso *"va en UN equipo de prueba"*, con una persona mirando, después de revisar la
 * auditoría. El cierre aplica el perfil destino y deja la lista blanca donde estaba. Que
 * el catálogo esté completo es el REGALO del período de gracia; usarlo es una decisión.
 */
object GracePeriodManager {

    private const val TAG = "GracePeriod"

    /** Momento (reloj de pared) en que vence. 0 = no hay período activo. */
    private const val KEY_DEADLINE_WALL = "grace_deadline_wall"

    /** Cuánto dura en total, en ms. Se guarda para poder comparar contra el acumulador. */
    private const val KEY_DURATION_MS = "grace_duration_ms"

    /** Tiempo real acumulado con el equipo encendido, en ms. Nadie lo puede mover. */
    private const val KEY_ELAPSED_ACCUM = "grace_elapsed_accum"

    /** Valor de `elapsedRealtime()` en el último chequeo, para calcular el delta. */
    private const val KEY_LAST_REALTIME = "grace_last_realtime"

    /** Qué perfil se aplica al cerrar. */
    private const val KEY_TARGET_PROFILE = "grace_target_profile"

    /** Cuándo arrancó (reloj de pared). Solo informativo, para el panel. */
    private const val KEY_STARTED_AT = "grace_started_at"

    /** Por qué se cerró la última vez. Visibilidad, igual que B.46/B.50. */
    private const val KEY_LAST_CLOSE_REASON = "grace_last_close_reason"

    /**
     * Duraciones que ofrece el panel. Se cierran acá en vez de aceptar un número libre
     * porque un valor mal tipeado —"2" interpretado como 2 ms, o como 2 años— no da error
     * en ningún lado: simplemente el equipo se cierra al instante o no se cierra nunca.
     */
    val DURACIONES: List<Pair<String, Long>> = listOf(
        "2 horas" to 2L * 60 * 60 * 1000,
        "12 horas" to 12L * 60 * 60 * 1000,
        "1 día" to 24L * 60 * 60 * 1000,
        "2 días" to 2L * 24 * 60 * 60 * 1000,
        "3 días" to 3L * 24 * 60 * 60 * 1000,
        "1 semana" to 7L * 24 * 60 * 60 * 1000,
        "2 semanas" to 14L * 24 * 60 * 60 * 1000,
        "1 mes" to 30L * 24 * 60 * 60 * 1000
    )

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context)

    /** ¿Hay un período de gracia corriendo? */
    fun isActive(context: Context): Boolean =
        prefs(context).getLong(KEY_DEADLINE_WALL, 0L) > 0L

    /** Perfil que se va a aplicar al cerrar. */
    fun targetProfile(context: Context): String =
        prefs(context).getString(KEY_TARGET_PROFILE, EnrollmentProfiles.LEVEL_STRICT)
            ?: EnrollmentProfiles.LEVEL_STRICT

    fun startedAt(context: Context): Long = prefs(context).getLong(KEY_STARTED_AT, 0L)

    fun deadline(context: Context): Long = prefs(context).getLong(KEY_DEADLINE_WALL, 0L)

    fun lastCloseReason(context: Context): String =
        prefs(context).getString(KEY_LAST_CLOSE_REASON, "") ?: ""

    /**
     * Cuánto falta, en ms, según el reloj que esté MÁS ADELANTADO de los dos.
     *
     * Se devuelve el mínimo a propósito: si el usuario atrasó el reloj de pared, el que
     * manda pasa a ser el acumulador, y lo que se muestra tiene que ser el que va a
     * disparar de verdad. Mostrar el otro sería mentirle al administrador.
     */
    fun remainingMs(context: Context): Long {
        val p = prefs(context)
        val deadline = p.getLong(KEY_DEADLINE_WALL, 0L)
        if (deadline <= 0L) return 0L
        val porPared = deadline - System.currentTimeMillis()
        val duracion = p.getLong(KEY_DURATION_MS, 0L)
        val porAcumulador = duracion - p.getLong(KEY_ELAPSED_ACCUM, 0L)
        return maxOf(0L, minOf(porPared, porAcumulador))
    }

    /**
     * Arranca el período de gracia. Lo llama `PolicyManager.applyMasterProfile()` justo antes de
     * aplicar el perfil de gracia; por eso queda en disco antes de volver.
     *
     * @param durationMs cuánto dura.
     * @param targetProfile qué perfil se aplica al cerrar (por omisión, Kosher estricto).
     */
    private const val KEY_LAST_WALL = "grace_last_wall"
    private const val KEY_LAST_BOOT_COUNT = "grace_last_boot_count"
    private const val MIN_VALID_WALL_MS = 1_700_000_000_000L
    private const val NTP_JUMP_THRESHOLD_MS = 10L * 60 * 1000L
    private val lock = Any()
    @Volatile private var lastDiskSaveRealtime = 0L

    /**
     * `true` mientras [checkAndHarden] está aplicando el perfil de cierre. 30/12/2026 (B.173).
     * Lo leen y lo escriben solo funciones que ya tienen tomado [lock]. Sirve para que el
     * `cancel()` que hace `applyMasterProfile()` al empezar no borre el período ANTES de que el
     * perfil de cierre haya quedado aplicado del todo.
     */
    private var closingNow = false

    /** Cuándo falló el último intento de cierre (`elapsedRealtime`), para no reintentar en cada vuelta de 20 s. */
    private var lastFailedCloseRealtime = 0L
    private const val CLOSE_RETRY_MS = 2L * 60 * 1000L

    private fun currentBootCount(context: Context): Int = try {
        android.provider.Settings.Global.getInt(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            -1
        )
    } catch (_: Exception) {
        -1
    }

    /**
     * Ajusta el deadline cuando un equipo recién formateado salta desde una fecha de fábrica
     * (< nov 2023) a la hora real por NTP. Nunca extiende el deadline cuando la muestra previa
     * ya era válida ni permite superar el tiempo restante real `(durationMs - accumulatedMs)`.
     */
    internal fun adjustDeadlineForNtpJump(
        currentDeadline: Long,
        durationMs: Long,
        accumulatedMs: Long,
        wallPrevio: Long,
        wallAhora: Long,
        deltaElapsedMs: Long,
        rebootDetected: Boolean
    ): Long {
        if (rebootDetected || wallPrevio <= 0L || wallPrevio >= MIN_VALID_WALL_MS) {
            return currentDeadline
        }
        val wallDelta = wallAhora - wallPrevio
        if (wallDelta - deltaElapsedMs <= NTP_JUMP_THRESHOLD_MS) {
            return currentDeadline
        }
        val maxDeadline = wallAhora + (durationMs - accumulatedMs).coerceAtLeast(0L)
        return minOf(currentDeadline + (wallDelta - deltaElapsedMs), maxDeadline)
    }

    fun start(
        context: Context,
        durationMs: Long,
        targetProfile: String = EnrollmentProfiles.LEVEL_STRICT
    ) = synchronized(lock) {
        val ahora = System.currentTimeMillis()
        lastDiskSaveRealtime = SystemClock.elapsedRealtime()
        prefs(context).edit()
            .putLong(KEY_DEADLINE_WALL, ahora + durationMs)
            .putLong(KEY_DURATION_MS, durationMs)
            .putLong(KEY_ELAPSED_ACCUM, 0L)
            .putLong(KEY_LAST_REALTIME, lastDiskSaveRealtime)
            .putLong(KEY_LAST_WALL, ahora)
            .putInt(KEY_LAST_BOOT_COUNT, currentBootCount(context))
            .putLong(KEY_STARTED_AT, ahora)
            .putString(KEY_TARGET_PROFILE, targetProfile)
            .remove(KEY_LAST_CLOSE_REASON)
            .commit()
        Log.i(TAG, "Período de gracia iniciado: ${durationMs / 60000} min, cierra con '$targetProfile'.")
    }

    /** Cancela el período sin aplicar el perfil destino. Lo usa el comando del panel. */
    fun cancel(context: Context, reason: String) = synchronized(lock) {
        // Durante el cierre automático el que llama es `applyMasterProfile()`, desde este mismo
        // hilo (otro hilo estaría esperando el candado): el período lo borra `checkAndHarden()`
        // cuando el perfil ya quedó aplicado, no antes.
        if (closingNow) return@synchronized
        if (!isActive(context)) return@synchronized
        clear(context, reason)
        Log.i(TAG, "Período de gracia cancelado: $reason")
    }

    private fun clear(context: Context, reason: String) {
        prefs(context).edit()
            .remove(KEY_DEADLINE_WALL)
            .remove(KEY_DURATION_MS)
            .remove(KEY_ELAPSED_ACCUM)
            .remove(KEY_LAST_REALTIME)
            .remove(KEY_LAST_WALL)
            .remove(KEY_LAST_BOOT_COUNT)
            .remove(KEY_STARTED_AT)
            .putString(KEY_LAST_CLOSE_REASON, reason)
            .apply()
    }

    /**
     * El corazón: avanza el acumulador y cierra si venció.
     *
     * **Es idempotente y barato**, porque lo llaman tres ciclos distintos: el Watchdog de
     * 15 min (el que garantiza que pase), el servicio de primer plano cada 20 s (para que
     * el cierre se sienta puntual) y `BootReceiver` al arrancar. Cuando no hay período
     * activo son dos lecturas de preferencias y nada más — es la misma disciplina que B.30
     * le impuso al ciclo de 20 s cuando se midió que gastaba 8.640 arranques de servicio
     * por día al pedo.
     *
     * @return `true` si en esta llamada se cerró el período.
     */
    fun checkAndHarden(context: Context): Boolean = synchronized(lock) {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        var deadline = p.getLong(KEY_DEADLINE_WALL, 0L)
        if (deadline <= 0L) return@synchronized false

        val realtimeAhora = SystemClock.elapsedRealtime()
        val wallAhora = System.currentTimeMillis()
        val bootActual = currentBootCount(ctx)
        val bootPrevio = p.getInt(KEY_LAST_BOOT_COUNT, bootActual)
        val realtimePrevio = p.getLong(KEY_LAST_REALTIME, realtimeAhora)
        val wallPrevio = p.getLong(KEY_LAST_WALL, wallAhora)

        val huboReinicio = (bootActual != -1 && bootPrevio != -1 && bootActual != bootPrevio) ||
            realtimeAhora < realtimePrevio
        val delta = if (!huboReinicio) realtimeAhora - realtimePrevio else realtimeAhora
        val acumulado = p.getLong(KEY_ELAPSED_ACCUM, 0L) + maxOf(0L, delta)
        val duracion = p.getLong(KEY_DURATION_MS, 0L)

        // Si en el mismo arranque el reloj de pared dio un salto enorme hacia adelante
        // desde una fecha previa a noviembre 2023 (equipo recién formateado cuya hora salta
        // de fábrica a NTP), ajustamos el deadline acotado al remanente real.
        val newDeadline = adjustDeadlineForNtpJump(
            currentDeadline = deadline,
            durationMs = duracion,
            accumulatedMs = acumulado,
            wallPrevio = wallPrevio,
            wallAhora = wallAhora,
            deltaElapsedMs = delta,
            rebootDetected = huboReinicio
        )
        if (newDeadline != deadline) {
            val ajuste = newDeadline - deadline
            deadline = newDeadline
            p.edit()
                .putLong(KEY_DEADLINE_WALL, deadline)
                .putLong(KEY_ELAPSED_ACCUM, acumulado)
                .putLong(KEY_LAST_REALTIME, realtimeAhora)
                .putLong(KEY_LAST_WALL, wallAhora)
                .putInt(KEY_LAST_BOOT_COUNT, bootActual)
                .apply()
            lastDiskSaveRealtime = realtimeAhora
            Log.i(TAG, "Salto de reloj NTP detectado (+${ajuste / 60000} min); deadline ajustado.")
        }

        val vencioPorPared = wallAhora >= deadline
        val vencioPorAcumulador = duracion > 0L && acumulado >= duracion

        if (!vencioPorPared && !vencioPorAcumulador) {
            if (huboReinicio || realtimeAhora - lastDiskSaveRealtime >= 60_000L) {
                p.edit()
                    .putLong(KEY_ELAPSED_ACCUM, acumulado)
                    .putLong(KEY_LAST_REALTIME, realtimeAhora)
                    .putLong(KEY_LAST_WALL, wallAhora)
                    .putInt(KEY_LAST_BOOT_COUNT, bootActual)
                    .apply()
                lastDiskSaveRealtime = realtimeAhora
            }
            return@synchronized false
        }

        // El motivo se guarda y se publica al panel. No es adorno: si un equipo cierra por
        // el acumulador y no por el reloj de pared, eso significa que ALGUIEN MOVIÓ LA
        // HORA, y es un dato que el administrador quiere ver. Misma filosofía que B.34
        // (cuando no se puede corregir, al menos que se vea) y que los contadores de
        // portal cautivo de B.46.
        val motivo = when {
            vencioPorPared && vencioPorAcumulador -> "vencido"
            vencioPorPared -> "vencido (reloj)"
            else -> "vencido (tiempo de uso; el reloj del equipo no llegó — puede estar atrasado)"
        }

        // Un cierre que acaba de fallar no se reintenta en cada vuelta de 20 s: aplicar el
        // perfil entero cuesta 15-20 s en los equipos lentos.
        if (lastFailedCloseRealtime > 0L && realtimeAhora >= lastFailedCloseRealtime &&
            realtimeAhora - lastFailedCloseRealtime < CLOSE_RETRY_MS
        ) {
            return@synchronized false
        }

        // Un destino que esta versión no conoce —o la gracia misma, que se "cerraría" dejando
        // todo abierto y sin vencimiento— no puede dejar el equipo abierto para siempre: se
        // cierra con el más estricto.
        val destino = targetProfile(ctx).let {
            if (it != EnrollmentProfiles.LEVEL_GRACE && EnrollmentProfiles.buildData(it) != null) it
            else EnrollmentProfiles.LEVEL_STRICT
        }

        // 30/12/2026 (B.173) — EL PERÍODO SE BORRA DESPUÉS DE APLICAR, NO ANTES.
        //
        // Antes se borraba primero, para que `applyMasterProfile()` no viera un período activo.
        // Pero aplicar el perfil tarda 15-20 s en los equipos lentos, y si en ese rato el
        // proceso moría (poca memoria, reinicio, batería) el equipo quedaba con el perfil a
        // medio cerrar y SIN período pendiente: nadie lo volvía a cerrar nunca más. Ahora las
        // claves siguen puestas hasta que el perfil quedó aplicado, así que el próximo arranque
        // o la próxima vuelta del Watchdog lo terminan.
        //
        // No puede reabrirse solo: `applyMasterProfile()` únicamente arranca un período con el
        // perfil de gracia Y una duración, y acá no se manda ninguna de las dos cosas. Y el
        // `cancel()` que hace al empezar no toca nada mientras `closingNow` está en `true`.
        p.edit()
            .putLong(KEY_ELAPSED_ACCUM, acumulado)
            .putLong(KEY_LAST_REALTIME, realtimeAhora)
            .putLong(KEY_LAST_WALL, wallAhora)
            .putInt(KEY_LAST_BOOT_COUNT, bootActual)
            .commit()
        lastDiskSaveRealtime = realtimeAhora

        closingNow = true
        val aplicado = try {
            PolicyManager(ctx).applyMasterProfile(destino)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo aplicar el perfil de cierre '$destino': ${e.message}", e)
            false
        } finally {
            closingNow = false
        }
        if (!aplicado) {
            // Sigue vencido y guardado: el próximo ciclo lo vuelve a intentar.
            lastFailedCloseRealtime = realtimeAhora
            return@synchronized false
        }
        lastFailedCloseRealtime = 0L
        clear(ctx, motivo)
        Log.i(TAG, "Período de gracia cerrado ($motivo). Perfil '$destino' aplicado: $aplicado")

        try {
            com.ejemplo.locksuite.util.FirebaseDeviceSync.syncDeviceInfo(ctx)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        true
    }
}
