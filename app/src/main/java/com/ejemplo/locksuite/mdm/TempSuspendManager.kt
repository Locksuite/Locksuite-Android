package com.ejemplo.locksuite.mdm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.ejemplo.locksuite.diag.DiagLog
import com.ejemplo.locksuite.receiver.PackageReceiver
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * Suspensión temporal de LockSuite con doble reloj anti-trampa (portado de Mikud v1.4/v1.5, cierra riesgo de B.11):
 *  - **Reloj de pared (`deadlineWall`)**: sigue avanzando aunque se apague el equipo.
 *  - **Acumulador monotónico (`accumulatedMs` desde `elapsedRealtime`)**: sigue avanzando aunque se atrase la hora.
 *  - Absorbe saltos NTP hacia adelante dentro del mismo ciclo de encendido.
 *
 * Usa claves `temp_suspend_*` y request code de alarma propios para no chocar con [TempInstallWindowManager].
 */
object TempSuspendManager {

    private const val TAG = "TempSuspendManager"
    private const val ALARM_REQUEST_CODE = 9944

    const val ACTION_EXPIRED = "com.ejemplo.locksuite.TEMP_SUSPEND_EXPIRED"

    /** Duraciones rápidas en minutos (15m, 30m, 1h, 2h, 4h, 8h). */
    val DURATION_PRESETS_MIN: List<Int> = listOf(15, 30, 60, 120, 240, 480)
    const val MIN_DURATION_MIN: Int = 1
    const val MAX_DURATION_MIN: Int = 30 * 24 * 60 // 30 días, igual que TempInstallWindowClock

    const val KEY_ACTIVE = "temp_suspend_active"
    private const val KEY_STARTED_AT = "temp_suspend_started_at"
    private const val KEY_DURATION_MS = "temp_suspend_duration_ms"
    private const val KEY_DEADLINE_WALL = "temp_suspend_deadline_wall"
    private const val KEY_ACCUM_MS = "temp_suspend_accumulated_ms"
    private const val KEY_LAST_ELAPSED = "temp_suspend_last_elapsed_ms"
    private const val KEY_LAST_BOOT_COUNT = "temp_suspend_last_boot_count"
    private const val KEY_LAST_WALL_SAMPLE = "temp_suspend_last_wall_sample"
    private const val KEY_LAST_EXPIRE_REASON = "temp_suspend_last_expire_reason"

    private const val DISK_SAVE_INTERVAL_MS = 60_000L

    interface Clock {
        fun nowWallMs(): Long
        fun elapsedRealtimeMs(): Long
        fun bootCount(): Int
    }

    internal interface StateStore {
        fun isFlagActive(): Boolean
        fun read(): TempInstallWindowClock.WindowState?
        fun write(state: TempInstallWindowClock.WindowState)
        fun clear(reason: String?)
        fun clearAllSilent()
    }

    internal class Core(
        private val clock: Clock,
        private val store: StateStore,
        private val onScheduleAlarm: (delayMs: Long) -> Unit = {},
        private val onCancelAlarm: () -> Unit = {},
        private val onStartSuspend: () -> Unit = {},
        private val onResumeLock: (reason: String) -> Unit = {}
    ) {
        private val lock = Any()
        @Volatile private var lastDiskSaveRealtime = 0L

        fun start(minutes: Int): Long {
            if (minutes !in MIN_DURATION_MIN..MAX_DURATION_MIN) return 0L
            val durationMs = minutes.toLong() * 60_000L
            val deadlineWall: Long
            synchronized(lock) {
                val nowWall = clock.nowWallMs()
                val elapsed = clock.elapsedRealtimeMs()
                val bootCount = clock.bootCount()
                val state = TempInstallWindowClock.createState(nowWall, elapsed, bootCount, durationMs)
                deadlineWall = state.deadlineWall
                lastDiskSaveRealtime = elapsed
                store.write(state)
                onScheduleAlarm(durationMs)
            }
            onStartSuspend()
            return deadlineWall
        }

        fun isActive(): Boolean {
            if (!store.isFlagActive()) return false
            val expired: Boolean
            synchronized(lock) {
                val state = store.read()
                if (state == null) {
                    expired = true
                } else {
                    val tick = TempInstallWindowClock.evaluate(
                        state,
                        clock.nowWallMs(),
                        clock.elapsedRealtimeMs(),
                        clock.bootCount()
                    )
                    if (!tick.expired && tick.active) return true
                    expired = true
                }
            }
            if (expired) checkAndExpire()
            return false
        }

        fun remainingMillis(): Long {
            if (!store.isFlagActive()) return 0L
            val state = store.read() ?: return 0L
            val tick = TempInstallWindowClock.evaluate(
                state,
                clock.nowWallMs(),
                clock.elapsedRealtimeMs(),
                clock.bootCount()
            )
            return tick.remainingMs
        }

        fun remainingMinutesCeil(): Long {
            val rem = remainingMillis()
            if (rem <= 0L) return 0L
            return (rem + 59_999L) / 60_000L
        }

        fun checkAndExpire(): Boolean {
            if (!store.isFlagActive()) return false
            val closeReason: String?
            synchronized(lock) {
                val state = store.read()
                if (state == null) {
                    store.clear("estado inválido")
                    onCancelAlarm()
                    closeReason = "estado inválido"
                } else {
                    val elapsed = clock.elapsedRealtimeMs()
                    val tick = TempInstallWindowClock.evaluate(
                        state,
                        clock.nowWallMs(),
                        elapsed,
                        clock.bootCount()
                    )
                    if (tick.expired) {
                        closeReason = tick.expireReason ?: "vencida"
                        store.clear(closeReason)
                        onCancelAlarm()
                    } else {
                        closeReason = null
                        if (tick.rebootDetected ||
                            tick.updatedState.deadlineWall != state.deadlineWall ||
                            elapsed - lastDiskSaveRealtime >= DISK_SAVE_INTERVAL_MS
                        ) {
                            store.write(tick.updatedState)
                            lastDiskSaveRealtime = elapsed
                            if (tick.rebootDetected) {
                                onScheduleAlarm(tick.remainingMs.coerceAtLeast(1_000L))
                            }
                        }
                    }
                }
            }
            if (closeReason == null) return false
            onResumeLock(closeReason)
            return true
        }

        fun cancel(resumeLock: Boolean = true) {
            val wasActive: Boolean
            synchronized(lock) {
                wasActive = store.isFlagActive()
                store.clear("cancelada")
                onCancelAlarm()
            }
            if (resumeLock && wasActive) {
                onResumeLock("cancelada")
            }
        }

        fun clearSilent() {
            synchronized(lock) {
                store.clearAllSilent()
                onCancelAlarm()
            }
        }
    }

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context)

    private fun androidClock(context: Context): Clock = object : Clock {
        override fun nowWallMs(): Long = System.currentTimeMillis()
        override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
        override fun bootCount(): Int = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Exception) {
            -1
        }
    }

    private fun androidStore(context: Context): StateStore = object : StateStore {
        override fun isFlagActive(): Boolean = prefs(context).getBoolean(KEY_ACTIVE, false)

        override fun read(): TempInstallWindowClock.WindowState? {
            val p = prefs(context)
            if (!p.getBoolean(KEY_ACTIVE, false)) return null
            val deadline = p.getLong(KEY_DEADLINE_WALL, 0L)
            val duration = p.getLong(KEY_DURATION_MS, 0L)
            if (deadline <= 0L || duration <= 0L) return null
            return TempInstallWindowClock.WindowState(
                active = true,
                startedAtWall = p.getLong(KEY_STARTED_AT, 0L),
                durationMs = duration,
                deadlineWall = deadline,
                accumulatedMs = p.getLong(KEY_ACCUM_MS, 0L),
                lastElapsedMs = p.getLong(KEY_LAST_ELAPSED, 0L),
                lastBootCount = p.getInt(KEY_LAST_BOOT_COUNT, -1),
                lastWallSample = p.getLong(KEY_LAST_WALL_SAMPLE, 0L)
            )
        }

        override fun write(state: TempInstallWindowClock.WindowState) {
            prefs(context).edit()
                .putBoolean(KEY_ACTIVE, state.active)
                .putLong(KEY_STARTED_AT, state.startedAtWall)
                .putLong(KEY_DURATION_MS, state.durationMs)
                .putLong(KEY_DEADLINE_WALL, state.deadlineWall)
                .putLong(KEY_ACCUM_MS, state.accumulatedMs)
                .putLong(KEY_LAST_ELAPSED, state.lastElapsedMs)
                .putInt(KEY_LAST_BOOT_COUNT, state.lastBootCount)
                .putLong(KEY_LAST_WALL_SAMPLE, state.lastWallSample)
                .remove(KEY_LAST_EXPIRE_REASON)
                .commit()
        }

        override fun clear(reason: String?) {
            val ed = prefs(context).edit()
                .putBoolean(KEY_ACTIVE, false)
                .remove(KEY_STARTED_AT)
                .remove(KEY_DURATION_MS)
                .remove(KEY_DEADLINE_WALL)
                .remove(KEY_ACCUM_MS)
                .remove(KEY_LAST_ELAPSED)
                .remove(KEY_LAST_BOOT_COUNT)
                .remove(KEY_LAST_WALL_SAMPLE)
            if (reason != null) ed.putString(KEY_LAST_EXPIRE_REASON, reason)
            ed.commit()
        }

        override fun clearAllSilent() {
            prefs(context).edit()
                .remove(KEY_ACTIVE)
                .remove(KEY_STARTED_AT)
                .remove(KEY_DURATION_MS)
                .remove(KEY_DEADLINE_WALL)
                .remove(KEY_ACCUM_MS)
                .remove(KEY_LAST_ELAPSED)
                .remove(KEY_LAST_BOOT_COUNT)
                .remove(KEY_LAST_WALL_SAMPLE)
                .remove(KEY_LAST_EXPIRE_REASON)
                .commit()
        }
    }

    private fun coreFor(context: Context): Core {
        val ctx = context.applicationContext
        return Core(
            clock = androidClock(ctx),
            store = androidStore(ctx),
            onScheduleAlarm = { delayMs -> scheduleAlarm(ctx, delayMs) },
            onCancelAlarm = { cancelAlarm(ctx) },
            onStartSuspend = {
                try {
                    PolicyManager(ctx).setLockSuiteSuspended(true)
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo suspender LockSuite: ${e.message}")
                }
            },
            onResumeLock = { reason ->
                try {
                    PolicyManager(ctx).setLockSuiteSuspended(false)
                } catch (e: Exception) {
                    Log.e(TAG, "No se pudo reanudar LockSuite tras suspensión temporal ($reason): ${e.message}")
                }
                DiagLog.i("temp_suspend", "Suspensión temporal finalizada ($reason)")
                Log.i(TAG, "🔒 Suspensión temporal de LockSuite finalizada: $reason")
            }
        )
    }

    fun start(context: Context, minutes: Int): Long {
        val deadline = coreFor(context).start(minutes)
        if (deadline > 0L) {
            DiagLog.i("temp_suspend", "Suspensión temporal iniciada por $minutes min")
            Log.i(TAG, "⏸ Suspensión temporal de LockSuite iniciada por $minutes min")
        } else {
            Log.w(TAG, "Duración inválida de suspensión temporal rechazada: $minutes min")
        }
        return deadline
    }

    fun isActive(context: Context): Boolean = coreFor(context).isActive()

    fun remainingMillis(context: Context): Long = coreFor(context).remainingMillis()

    fun remainingMinutesCeil(context: Context): Long = coreFor(context).remainingMinutesCeil()

    fun checkAndExpire(context: Context): Boolean = coreFor(context).checkAndExpire()

    fun cancel(context: Context) {
        coreFor(context).cancel(resumeLock = true)
    }

    fun clearSilent(context: Context) {
        coreFor(context).clearSilent()
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PackageReceiver::class.java).apply {
            action = ACTION_EXPIRED
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, ALARM_REQUEST_CODE, intent, flags)
    }

    private fun scheduleAlarm(context: Context, delayMs: Long) {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = alarmPendingIntent(context)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(5_000L)
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                Log.w(TAG, "Sin permiso de alarma exacta: vencimiento de suspensión temporal programado inexacto")
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo programar alarma de suspensión temporal: ${e.message}")
        }
    }

    private fun cancelAlarm(context: Context) {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            alarmManager.cancel(alarmPendingIntent(context))
        } catch (_: Exception) {}
    }
}
