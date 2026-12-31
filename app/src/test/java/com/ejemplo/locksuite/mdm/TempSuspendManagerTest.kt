package com.ejemplo.locksuite.mdm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempSuspendManagerTest {

    private class FakeClock(
        var wallMs: Long = 1_700_000_000_000L,
        var elapsedMs: Long = 10_000L,
        var boot: Int = 5
    ) : TempSuspendManager.Clock {
        override fun nowWallMs(): Long = wallMs
        override fun elapsedRealtimeMs(): Long = elapsedMs
        override fun bootCount(): Int = boot
    }

    private class MemoryStore : TempSuspendManager.StateStore {
        var flag = false
        var state: TempInstallWindowClock.WindowState? = null
        var lastReason: String? = null

        override fun isFlagActive(): Boolean = flag
        override fun read(): TempInstallWindowClock.WindowState? = state
        override fun write(state: TempInstallWindowClock.WindowState) {
            flag = state.active
            this.state = state
            lastReason = null
        }
        override fun clear(reason: String?) {
            flag = false
            state = null
            lastReason = reason
        }
        override fun clearAllSilent() {
            flag = false
            state = null
            lastReason = null
        }
    }

    @Test
    fun rejectsOutOfBoundsDurations() {
        val core = TempSuspendManager.Core(FakeClock(), MemoryStore())
        assertEquals(0L, core.start(0))
        assertEquals(0L, core.start(-10))
        assertEquals(0L, core.start(TempSuspendManager.MAX_DURATION_MIN + 1))
    }

    @Test
    fun startAndExpireNormally() {
        val clock = FakeClock()
        val store = MemoryStore()
        var started = 0
        var resumed = 0
        var scheduled = 0L
        var cancelled = 0
        val core = TempSuspendManager.Core(
            clock = clock,
            store = store,
            onScheduleAlarm = { scheduled = it },
            onCancelAlarm = { cancelled++ },
            onStartSuspend = { started++ },
            onResumeLock = { resumed++ }
        )

        val deadline = core.start(15)
        assertTrue(deadline > clock.wallMs)
        assertEquals(1, started)
        assertEquals(15 * 60_000L, scheduled)
        assertTrue(core.isActive())
        assertEquals(15L, core.remainingMinutesCeil())

        clock.wallMs += 15 * 60_000L
        clock.elapsedMs += 15 * 60_000L
        assertTrue(core.checkAndExpire())
        assertEquals(1, resumed)
        assertEquals(1, cancelled)
        assertFalse(core.isActive())
    }

    @Test
    fun resistsClockRollbackViaMonotonicClock() {
        val clock = FakeClock()
        val store = MemoryStore()
        var resumed = 0
        val core = TempSuspendManager.Core(clock, store, onResumeLock = { resumed++ })

        core.start(10)
        // Atrasa el reloj 2 horas, pero el reloj monotónico sí avanza 10 min
        clock.wallMs -= 2 * 3_600_000L
        clock.elapsedMs += 10 * 60_000L
        assertTrue(core.checkAndExpire())
        assertEquals(1, resumed)
    }

    @Test
    fun reschedulesAlarmAfterRebootWhileActive() {
        val clock = FakeClock()
        val store = MemoryStore()
        var lastAlarm = 0L
        val core = TempSuspendManager.Core(
            clock, store,
            onScheduleAlarm = { lastAlarm = it }
        )
        core.start(30)
        // Reinicio 5 min después
        clock.boot += 1
        clock.elapsedMs = 2_000L
        clock.wallMs += 5 * 60_000L
        assertFalse(core.checkAndExpire())
        assertTrue(core.isActive())
        assertTrue(lastAlarm in (24 * 60_000L)..(26 * 60_000L))
    }

    @Test
    fun cancelResumesImmediately() {
        val clock = FakeClock()
        val store = MemoryStore()
        var resumed = 0
        val core = TempSuspendManager.Core(clock, store, onResumeLock = { resumed++ })
        core.start(60)
        core.cancel(resumeLock = true)
        assertEquals(1, resumed)
        assertFalse(core.isActive())
    }
}
