package com.ejemplo.locksuite.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.ejemplo.locksuite.mdm.AppUnhideGuard
import com.ejemplo.locksuite.mdm.PlayStoreManager
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import com.ejemplo.locksuite.receiver.PackageReceiver
import com.ejemplo.locksuite.service.LockSuiteAccessibilityService
import com.ejemplo.locksuite.ui.playstore.PlayStoreActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates the user-triggered "Surgical Window" Google Play flow (B.157).
 *
 * Distinct from remote admin [UpdateFlowManager]:
 *  - Only keeps Google Play open while [isActive] (launching/listing/auth or handed-off download).
 *  - Displays top & bottom opaque curtains covering Play Store UI outside the target action button.
 *  - Hands off to background and brings back [PlayStoreActivity] as soon as download/install starts.
 */
object PlayStoreSurgicalManager {

    private const val TAG = "SurgicalPlay"
    const val PKG_PLAY_STORE = "com.android.vending"
    const val ACTION_TIMEOUT = "com.ejemplo.locksuite.SURGICAL_PLAY_TIMEOUT"

    private const val PREF_ACTIVE = "surgical_play_active"
    private const val PREF_PKG = "surgical_play_pkg"
    private const val PREF_LABEL = "surgical_play_label"
    private const val PREF_STARTED_AT = "surgical_play_started_at"
    private const val PREF_LAST_EVENT_AT = "surgical_play_last_event_at"
    private const val PREF_HANDED_OFF = "surgical_play_handed_off"
    private const val PREF_PROGRESS = "surgical_play_progress"
    private const val PREF_PHASE = "surgical_play_phase"
    private const val PREF_RECENT_PKG = "surgical_play_recent_pkg"
    private const val PREF_RECENT_AT = "surgical_play_recent_at"

    private const val TIMEOUT_MS = 10L * 60_000L
    private const val PRE_INSTALL_TIMEOUT_MS = 3L * 60_000L
    private const val RECENT_GRACE_MS = 60_000L
    private const val WATCHDOG_REQUEST_CODE = 94157

    data class SurgicalState(
        val active: Boolean = false,
        val packageName: String? = null,
        val appLabel: String? = null,
        val phase: PlayStoreSurgicalPolicy.Phase = PlayStoreSurgicalPolicy.Phase.IDLE,
        val handedOff: Boolean = false,
        val progress: Int? = null
    )

    private val lock = Any()
    private val _state = MutableStateFlow(SurgicalState())
    val state: StateFlow<SurgicalState> = _state.asStateFlow()

    @JvmStatic
    fun isActive(context: Context): Boolean = try {
        PrefsHelper.getMdmPrefs(context.applicationContext).getBoolean(PREF_ACTIVE, false)
    } catch (_: Exception) {
        false
    }

    @JvmStatic
    fun mustKeepPlayStoreOpen(context: Context): Boolean = isActive(context)

    /** True only while curtains/monitoring should run over Play Store (not yet handed off). */
    @JvmStatic
    fun shouldMonitorOverlay(context: Context): Boolean = try {
        val p = PrefsHelper.getMdmPrefs(context.applicationContext)
        p.getBoolean(PREF_ACTIVE, false) && !p.getBoolean(PREF_HANDED_OFF, false)
    } catch (_: Exception) {
        false
    }

    @JvmStatic
    fun isHandedOff(context: Context): Boolean = try {
        val p = PrefsHelper.getMdmPrefs(context.applicationContext)
        p.getBoolean(PREF_ACTIVE, false) && p.getBoolean(PREF_HANDED_OFF, false)
    } catch (_: Exception) {
        false
    }

    @JvmStatic
    fun currentPackage(context: Context): String? = try {
        val p = PrefsHelper.getMdmPrefs(context.applicationContext)
        if (p.getBoolean(PREF_ACTIVE, false)) p.getString(PREF_PKG, null) else null
    } catch (_: Exception) {
        null
    }

    @JvmStatic
    fun currentLabel(context: Context): String? = try {
        val p = PrefsHelper.getMdmPrefs(context.applicationContext)
        if (p.getBoolean(PREF_ACTIVE, false)) p.getString(PREF_LABEL, null) else null
    } catch (_: Exception) {
        null
    }

    @JvmStatic
    fun isTargetPackage(context: Context, packageName: String?): Boolean =
        !packageName.isNullOrBlank() && currentPackage(context) == packageName

    @JvmStatic
    fun wasRecentlyCompleted(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return try {
            val p = PrefsHelper.getMdmPrefs(context.applicationContext)
            val recent = p.getString(PREF_RECENT_PKG, null) ?: return false
            val at = p.getLong(PREF_RECENT_AT, 0L)
            recent == packageName && at > 0L && (System.currentTimeMillis() - at) in 0..RECENT_GRACE_MS
        } catch (_: Exception) {
            false
        }
    }

    fun isPlayStoreInstalledAndUsable(context: Context): Boolean {
        val ctx = context.applicationContext
        return try {
            val pm = ctx.packageManager
            @Suppress("DEPRECATION")
            pm.getPackageInfo(PKG_PLAY_STORE, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            val enabledState = try {
                pm.getApplicationEnabledSetting(PKG_PLAY_STORE)
            } catch (_: Exception) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            enabledState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                enabledState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
        } catch (_: Exception) {
            false
        }
    }

    fun start(context: Context, packageName: String, appLabel: String): String? {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (UpdateFlowManager.hasLiveFlow(ctx)) {
                return "Ya hay una actualización del administrador en curso."
            }
            if (StoreInstallManager.isBusy()) {
                return "Esperá a que termine la descarga actual."
            }
            if (isActive(ctx)) {
                return if (currentPackage(ctx) == packageName) {
                    if (isHandedOff(ctx)) null else {
                        relaunchListing(ctx)
                        null
                    }
                } else {
                    "Ya hay una descarga abierta en Google Play."
                }
            }
            if (LockSuiteAccessibilityService.instance == null) {
                return "Activá la Accesibilidad de LockSuite para usar Google Play de forma segura."
            }
            if (!isPlayStoreInstalledAndUsable(ctx)) {
                return "Google Play Store no está disponible en este celular."
            }
            val space = UpdateFlowManager.checkSpace(ctx, packageName)
            if (!space.ok) {
                return "No hay espacio suficiente (faltan ~${space.missingMb} MB). Liberá espacio y volvé a intentar."
            }
            if (UpdateFlowManager.isKeyguardLocked(ctx)) {
                return "Desbloqueá la pantalla para continuar."
            }

            val now = System.currentTimeMillis()
            // Commit prefs synchronously BEFORE unhiding Play Store so PackageReceiver sees surgical active.
            PrefsHelper.getMdmPrefs(ctx).edit()
                .putBoolean(PREF_ACTIVE, true)
                .putString(PREF_PKG, packageName)
                .putString(PREF_LABEL, appLabel)
                .putLong(PREF_STARTED_AT, now)
                .putLong(PREF_LAST_EVENT_AT, now)
                .putBoolean(PREF_HANDED_OFF, false)
                .putInt(PREF_PROGRESS, -1)
                .putString(PREF_PHASE, PlayStoreSurgicalPolicy.Phase.LAUNCHING.name)
                .commit()

            refreshStateFlow(ctx)
            LockSuiteAccessibilityService.instance?.invalidateFlagsCache()
            UpdateFlowManager.refreshKioskForUpdate(ctx)
            PolicyManager(ctx).refreshInstallRestriction()
            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(ctx)
            unlockPlayStore(ctx)
            armWatchdog(ctx)

            val service = LockSuiteAccessibilityService.instance
            service?.showSurgicalLoading(appLabel) {
                cancel(ctx, returnToStore = true)
            }

            startSessionWatcher(ctx, packageName)
            val opened = openStoreListing(ctx, packageName)
            if (!opened) {
                finish(ctx, success = false, reason = "No se pudo abrir la ficha en Google Play.", returnToStore = true)
                return "No se pudo abrir la ficha en Google Play."
            }
            Log.i(TAG, "Sesión quirúrgica iniciada para $packageName ($appLabel)")
            return null
        }
    }

    fun setPhase(context: Context, phase: PlayStoreSurgicalPolicy.Phase) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        PrefsHelper.getMdmPrefs(ctx).edit()
            .putString(PREF_PHASE, phase.name)
            .putLong(PREF_LAST_EVENT_AT, System.currentTimeMillis())
            .apply()
        refreshStateFlow(ctx)
    }

    fun getPhase(context: Context): PlayStoreSurgicalPolicy.Phase {
        val ctx = context.applicationContext
        val raw = PrefsHelper.getMdmPrefs(ctx).getString(PREF_PHASE, null)
        return PlayStoreSurgicalPolicy.Phase.entries.firstOrNull { it.name == raw }
            ?: PlayStoreSurgicalPolicy.Phase.IDLE
    }

    fun updateProgress(context: Context, pct: Int?) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        val normalized = pct?.coerceIn(0, 100) ?: -1
        PrefsHelper.getMdmPrefs(ctx).edit()
            .putInt(PREF_PROGRESS, normalized)
            .putLong(PREF_LAST_EVENT_AT, System.currentTimeMillis())
            .apply()
        refreshStateFlow(ctx)
    }

    fun handoffToBackground(context: Context, initialProgress: Int? = null) {
        val ctx = context.applicationContext
        synchronized(lock) {
            val p = PrefsHelper.getMdmPrefs(ctx)
            if (!p.getBoolean(PREF_ACTIVE, false)) return
            val alreadyHandedOff = p.getBoolean(PREF_HANDED_OFF, false)
            val edit = p.edit()
                .putBoolean(PREF_HANDED_OFF, true)
                .putString(PREF_PHASE, PlayStoreSurgicalPolicy.Phase.HANDED_OFF.name)
                .putLong(PREF_LAST_EVENT_AT, System.currentTimeMillis())
            if (initialProgress != null) {
                edit.putInt(PREF_PROGRESS, initialProgress.coerceIn(0, 100))
            }
            edit.apply()
            refreshStateFlow(ctx)

            LockSuiteAccessibilityService.instance?.invalidateFlagsCache()
            LockSuiteAccessibilityService.instance?.hideSurgicalOverlay()

            if (!alreadyHandedOff) {
                Log.i(TAG, "Handoff a segundo plano para ${currentPackage(ctx)}; volviendo a PlayStoreActivity")
                bringStoreToFront(ctx)
            }
        }
    }

    fun relaunchListing(context: Context): Boolean {
        val ctx = context.applicationContext
        val pkg = currentPackage(ctx) ?: return false
        unlockPlayStore(ctx)
        val ok = openStoreListing(ctx, pkg)
        if (ok) {
            setPhase(ctx, PlayStoreSurgicalPolicy.Phase.LAUNCHING)
        }
        return ok
    }

    fun onPackageCompleted(context: Context, packageName: String) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (!isTargetPackage(ctx, packageName)) return
            Log.i(TAG, "✅ Paquete completado en sesión quirúrgica: $packageName")
            finish(ctx, success = true, reason = null, returnToStore = isHandedOff(ctx) || shouldMonitorOverlay(ctx))
        }
    }

    fun cancel(context: Context, returnToStore: Boolean = true) {
        finish(context, success = false, reason = "Cancelado por el usuario", returnToStore = returnToStore)
    }

    fun onKeyguardOrScreenOff(context: Context) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        if (shouldMonitorOverlay(ctx)) {
            Log.i(TAG, "Pantalla apagada / keyguard activo: cerrando ventana quirúrgica de forma segura.")
            finish(ctx, success = false, reason = "Pantalla bloqueada", returnToStore = false)
        }
    }

    fun onAccessibilityDisconnected(context: Context) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        if (!isHandedOff(ctx)) {
            Log.w(TAG, "Accesibilidad desconectada durante ventana quirúrgica: cerrando para no dejar Play Store abierta.")
            finish(ctx, success = false, reason = "Accesibilidad desconectada", returnToStore = false)
        }
    }

    fun healStaleSession(context: Context) {
        val ctx = context.applicationContext
        val p = PrefsHelper.getMdmPrefs(ctx)
        if (!p.getBoolean(PREF_ACTIVE, false)) return
        val now = System.currentTimeMillis()
        val startedAt = p.getLong(PREF_STARTED_AT, 0L)
        val lastEventAt = p.getLong(PREF_LAST_EVENT_AT, 0L)
        val referenceAt = maxOf(startedAt, lastEventAt)
        val phase = p.getString(PREF_PHASE, null)
        val handedOff = p.getBoolean(PREF_HANDED_OFF, false)
        val idle = if (referenceAt > 0L) now - referenceAt else Long.MAX_VALUE
        val totalAge = if (startedAt > 0L) now - startedAt else Long.MAX_VALUE
        val limit = when {
            handedOff -> TIMEOUT_MS
            phase == PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH.name -> 6 * 60_000L
            else -> PRE_INSTALL_TIMEOUT_MS
        }
        if (idle > limit || totalAge > 10 * 60_000L) {
            Log.w(TAG, "Sesión quirúrgica expirada (idle=${idle}ms, totalAge=${totalAge}ms, phase=$phase, handedOff=$handedOff). Limpiando...")
            finish(ctx, success = false, reason = "Tiempo agotado", returnToStore = false)
        }
    }

    fun healAfterRestart(context: Context) {
        val ctx = context.applicationContext
        val p = PrefsHelper.getMdmPrefs(ctx)
        if (!p.getBoolean(PREF_ACTIVE, false)) return
        Log.i(TAG, "Limpiando sesión quirúrgica huérfana tras reinicio de proceso.")
        finish(ctx, success = false, reason = "Proceso reiniciado", returnToStore = false)
    }

    fun forceCleanup(context: Context) {
        finish(context, success = false, reason = "Limpieza forzada", returnToStore = false)
    }

    fun finish(
        context: Context,
        success: Boolean,
        reason: String? = null,
        returnToStore: Boolean = false
    ) {
        val ctx = context.applicationContext
        val finishedPkg: String?
        val wasHandedOff: Boolean
        synchronized(lock) {
            val p = PrefsHelper.getMdmPrefs(ctx)
            val wasActive = p.getBoolean(PREF_ACTIVE, false)
            finishedPkg = p.getString(PREF_PKG, null)
            wasHandedOff = p.getBoolean(PREF_HANDED_OFF, false)

            val edit = p.edit()
                .putBoolean(PREF_ACTIVE, false)
                .remove(PREF_PKG)
                .remove(PREF_LABEL)
                .remove(PREF_STARTED_AT)
                .remove(PREF_LAST_EVENT_AT)
                .putBoolean(PREF_HANDED_OFF, false)
                .putInt(PREF_PROGRESS, -1)
                .putString(PREF_PHASE, PlayStoreSurgicalPolicy.Phase.IDLE.name)

            if (success && !finishedPkg.isNullOrBlank()) {
                edit.putString(PREF_RECENT_PKG, finishedPkg)
                    .putLong(PREF_RECENT_AT, System.currentTimeMillis())
            }
            edit.commit()
            refreshStateFlow(ctx)

            LockSuiteAccessibilityService.instance?.invalidateFlagsCache()
            LockSuiteAccessibilityService.instance?.hideSurgicalOverlay()

            if (!wasActive && finishedPkg == null) {
                cancelWatchdog(ctx)
                return
            }

            try {
                PlayUpdateSessionWatcher.stop(ctx, owner = "surgical")
            } catch (_: Exception) {
            }

            if (success && !finishedPkg.isNullOrBlank()) {
                try {
                    PlayStoreManager.afterInstallFlow(ctx, finishedPkg, UpdateFlowManager.RESULT_UPDATED)
                } catch (e: Exception) {
                    Log.w(TAG, "Error en afterInstallFlow: ${e.message}")
                }
            }

            try {
                val policy = PolicyManager(ctx)
                policy.refreshInstallRestriction()
                if (!UpdateFlowManager.mustKeepPlayStoreOpen(ctx) &&
                    !com.ejemplo.locksuite.mdm.TempInstallWindowManager.isActive(ctx) &&
                    !policy.isPlayStoreOpenNoImagesEffective()
                ) {
                    policy.restoreInstallRestrictions()
                }
                UpdateFlowManager.refreshKioskForUpdate(ctx)
            } catch (e: Exception) {
                Log.w(TAG, "Error restaurando políticas tras sesión quirúrgica: ${e.message}")
            }

            cancelWatchdog(ctx)
            Log.i(TAG, "Sesión quirúrgica cerrada (pkg=$finishedPkg, success=$success, reason=$reason, wasHandedOff=$wasHandedOff)")
        }

        if (returnToStore) {
            bringStoreToFront(ctx)
        }
    }

    private fun startSessionWatcher(context: Context, packageName: String) {
        val ctx = context.applicationContext
        try {
            PlayUpdateSessionWatcher.start(
                ctx,
                packageName,
                owner = "surgical",
                onProgress = { pct ->
                    if (!isActive(ctx) || !isTargetPackage(ctx, packageName)) return@start
                    updateProgress(ctx, pct)
                    handoffToBackground(ctx, pct)
                },
                onFinished = { ok ->
                    if (!isActive(ctx) || !isTargetPackage(ctx, packageName)) return@start
                    if (ok) {
                        onPackageCompleted(ctx, packageName)
                    } else {
                        // Intermediate Play Store session abort isn't always final; let timeout/user retry handle it
                        Log.w(TAG, "Sesión PackageInstaller abortada/intermedia para $packageName")
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo iniciar PlayUpdateSessionWatcher: ${e.message}")
        }
    }

    private fun unlockPlayStore(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = ComponentName(context, DeviceAdminReceiver::class.java)
            try { AppUnhideGuard.unhideSafely(context, dpm, admin, PKG_PLAY_STORE) } catch (_: Exception) { }
            try { dpm.setPackagesSuspended(admin, arrayOf(PKG_PLAY_STORE), false) } catch (_: Exception) { }
            try { dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS) } catch (_: Exception) { }
        } catch (e: Exception) {
            Log.w(TAG, "Error destrabando Play Store: ${e.message}")
        }
    }

    private fun openStoreListing(context: Context, packageName: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                setPackage(PKG_PLAY_STORE)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error abriendo ficha market:// para $packageName: ${e.message}")
            false
        }
    }

    fun bringStoreToFront(context: Context) {
        val ctx = context.applicationContext
        try {
            if (PlayStoreManager.isOpen(ctx)) {
                val intent = Intent(ctx, PlayStoreActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                ctx.startActivity(intent)
            } else {
                LockSuiteAccessibilityService.instance?.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error volviendo a PlayStoreActivity: ${e.message}")
        }
    }

    private fun armWatchdog(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = watchdogPendingIntent(context)
            am.cancel(pi)
            val triggerAt = SystemClock.elapsedRealtime() + TIMEOUT_MS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo programar alarma quirúrgica: ${e.message}")
        }
    }

    private fun cancelWatchdog(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(watchdogPendingIntent(context))
        } catch (_: Exception) {
        }
    }

    private fun watchdogPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PackageReceiver::class.java).apply {
            action = ACTION_TIMEOUT
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(context, WATCHDOG_REQUEST_CODE, intent, flags)
    }

    private fun refreshStateFlow(context: Context) {
        val p = PrefsHelper.getMdmPrefs(context.applicationContext)
        val active = p.getBoolean(PREF_ACTIVE, false)
        val pct = p.getInt(PREF_PROGRESS, -1).let { if (it in 0..100) it else null }
        val phaseRaw = p.getString(PREF_PHASE, null)
        val phase = PlayStoreSurgicalPolicy.Phase.entries.firstOrNull { it.name == phaseRaw }
            ?: PlayStoreSurgicalPolicy.Phase.IDLE
        _state.value = SurgicalState(
            active = active,
            packageName = if (active) p.getString(PREF_PKG, null) else null,
            appLabel = if (active) p.getString(PREF_LABEL, null) else null,
            phase = if (active) phase else PlayStoreSurgicalPolicy.Phase.IDLE,
            handedOff = active && p.getBoolean(PREF_HANDED_OFF, false),
            progress = if (active) pct else null
        )
    }
}
