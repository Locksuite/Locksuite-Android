package com.ejemplo.locksuite.util

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.ejemplo.locksuite.mdm.AndroidAutoStubs
import com.ejemplo.locksuite.mdm.AppUnhideGuard
import com.ejemplo.locksuite.mdm.PlayStoreCatalog
import com.ejemplo.locksuite.mdm.PlayStoreManager
import com.ejemplo.locksuite.mdm.PlayStoreSurgicalPolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import com.ejemplo.locksuite.receiver.PackageReceiver
import com.ejemplo.locksuite.service.KosherVpnService
import com.ejemplo.locksuite.service.LockSuiteAccessibilityService
import com.ejemplo.locksuite.ui.playstore.PlayStoreActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates the overlay-free Google Play Store listing guard (B.164, replacing B.157 curtains).
 *
 * Distinct from remote admin [UpdateFlowManager]:
 *  - Shows the full target app listing with zero opaque curtains/overlays (images blocked via DNS).
 *  - Exits Google Play immediately when the user leaves the listing, opens another screen/app,
 *    or scrolls past the top app logo/name header.
 *  - Does NOT yank the user away while watching a download on the listing; if they exit or trigger
 *    an escape while a download is active, hands off to background so it finishes safely.
 */
object PlayStoreSurgicalManager {

    private const val TAG = "SurgicalPlay"
    const val PKG_PLAY_STORE = "com.android.vending"
    const val ACTION_TIMEOUT = "com.ejemplo.locksuite.SURGICAL_PLAY_TIMEOUT"

    private const val PREF_ACTIVE = "surgical_play_active"
    private const val PREF_PKG = "surgical_play_pkg"
    private const val PREF_LABEL = "surgical_play_label"
    private const val PREF_ALIASES = "surgical_play_aliases"
    private const val PREF_STARTED_AT = "surgical_play_started_at"
    private const val PREF_LAST_EVENT_AT = "surgical_play_last_event_at"
    private const val PREF_HANDED_OFF = "surgical_play_handed_off"
    private const val PREF_HANDED_OFF_AT = "surgical_play_handed_off_at"
    private const val PREF_UI_PROGRESS_AT = "surgical_play_ui_progress_at"
    private const val PREF_PROGRESS = "surgical_play_progress"
    private const val PREF_PHASE = "surgical_play_phase"
    private const val PREF_RECENT_PKG = "surgical_play_recent_pkg"
    private const val PREF_RECENT_AT = "surgical_play_recent_at"
    private const val PREF_WAS_INSTALL = "surgical_play_was_install"

    private const val TIMEOUT_MS = 10L * 60_000L
    private const val PRE_INSTALL_TIMEOUT_MS = 3L * 60_000L
    private const val RECENT_GRACE_MS = 60_000L
    private const val UI_PROGRESS_RECENCY_MS = 5_000L
    private const val VPN_WAIT_STEP_MS = 150L
    private const val VPN_WAIT_MAX_MS = 1_200L
    private const val UNHIDE_RETRY_DELAY_MS = 350L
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val cleanupExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "SurgicalPlayCleanup").apply { isDaemon = true }
    }
    private val _state = MutableStateFlow(SurgicalState())
    val state: StateFlow<SurgicalState> = _state.asStateFlow()

    @Volatile private var lastAnchoredPkg: String? = null
    @Volatile private var lastAnchoredTitle: String? = null
    @Volatile private var sawRealInstallerSession: Boolean = false
    private var handedOffAbortCheckRunnable: Runnable? = null
    private var pendingLaunchRunnable: Runnable? = null

    @JvmStatic
    fun isActive(context: Context): Boolean = try {
        PrefsHelper.getMdmPrefs(context.applicationContext).getBoolean(PREF_ACTIVE, false)
    } catch (_: Exception) {
        false
    }

    @JvmStatic
    fun mustKeepPlayStoreOpen(context: Context): Boolean = isActive(context)

    /** True only while monitoring should run over Play Store (not yet handed off). */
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
    fun currentAliases(context: Context): Set<String> = try {
        val p = PrefsHelper.getMdmPrefs(context.applicationContext)
        if (p.getBoolean(PREF_ACTIVE, false)) {
            p.getStringSet(PREF_ALIASES, emptySet())?.toSet() ?: emptySet()
        } else {
            emptySet()
        }
    } catch (_: Exception) {
        emptySet()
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

    fun start(
        context: Context,
        packageName: String,
        appLabel: String,
        extraAliases: Collection<String> = emptyList()
    ): String? {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (packageName in PlayStoreCatalog.NEVER_OFFERED || packageName in AndroidAutoStubs.PACKAGES) {
                return "Esta aplicación no se puede instalar desde Google Play."
            }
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

            cancelPendingRunnablesLocked()
            sessionGeneration.incrementAndGet()
            sawRealInstallerSession = false

            val rawLabels = LinkedHashSet<String>()
            if (appLabel.isNotBlank()) rawLabels.add(appLabel)
            for (alias in extraAliases) {
                if (alias.isNotBlank()) rawLabels.add(alias)
            }
            PlayStoreManager.installedLabel(ctx, packageName)?.let { rawLabels.add(it) }
            val aliases = PlayStoreSurgicalPolicy.buildKnownAliases(packageName, rawLabels)

            val isNewInstall = !PlayStoreManager.isInstalled(ctx, packageName)
            val wasPlayLocked = isPlayStoreHiddenOrSuspended(ctx)
            val now = System.currentTimeMillis()
            // Commit prefs synchronously BEFORE unhiding Play Store so PackageReceiver & VPN see active session.
            PrefsHelper.getMdmPrefs(ctx).edit()
                .putBoolean(PREF_ACTIVE, true)
                .putString(PREF_PKG, packageName)
                .putString(PREF_LABEL, appLabel)
                .putStringSet(PREF_ALIASES, aliases)
                .putBoolean(PREF_WAS_INSTALL, isNewInstall)
                .putLong(PREF_STARTED_AT, now)
                .putLong(PREF_LAST_EVENT_AT, now)
                .putBoolean(PREF_HANDED_OFF, false)
                .putLong(PREF_HANDED_OFF_AT, 0L)
                .putLong(PREF_UI_PROGRESS_AT, 0L)
                .putInt(PREF_PROGRESS, -1)
                .putString(PREF_PHASE, PlayStoreSurgicalPolicy.Phase.LAUNCHING.name)
                .commit()

            refreshStateFlow(ctx)
            LockSuiteAccessibilityService.instance?.invalidateFlagsCache()
            UpdateFlowManager.refreshKioskForUpdate(ctx)
            PolicyManager(ctx).refreshInstallRestriction()
            com.ejemplo.locksuite.receiver.BootReceiver.ensureVpnRunning(ctx)
            KosherVpnService.syncHotPolicyCacheNow()
            unlockPlayStore(ctx)
            armWatchdog(ctx)

            val previousTitle = if (lastAnchoredPkg != packageName) lastAnchoredTitle else null
            startSessionWatcher(ctx, packageName)
            LockSuiteAccessibilityService.instance?.startSurgicalMonitoring(
                targetPackage = packageName,
                appLabel = appLabel,
                aliases = aliases,
                previousAnchoredTitle = previousTitle
            )

            val vpnAlreadyUp = KosherVpnService.isTunnelRunning
            val vpnPermissionGranted = try {
                VpnService.prepare(ctx) == null
            } catch (_: Exception) {
                false
            }
            if (!vpnAlreadyUp && vpnPermissionGranted) {
                scheduleLaunchAfterVpn(ctx, packageName, wasPlayLocked, waitedMs = 0L)
            } else {
                launchListingWithRetry(ctx, packageName, wasPlayLocked, retried = false)
            }
            Log.i(TAG, "Guardia de ficha iniciada para $packageName ($appLabel, aliases=${aliases.size}, vpnUp=$vpnAlreadyUp)")
            return null
        }
    }

    private fun scheduleLaunchAfterVpn(
        ctx: Context,
        packageName: String,
        wasPlayLocked: Boolean,
        waitedMs: Long
    ) {
        val r = Runnable {
            Safe.guard("surgical.waitVpn") {
                synchronized(lock) {
                    if (!shouldMonitorOverlay(ctx) || currentPackage(ctx) != packageName) return@guard
                    if (KosherVpnService.isTunnelRunning || waitedMs >= VPN_WAIT_MAX_MS) {
                        KosherVpnService.syncHotPolicyCacheNow()
                        launchListingWithRetry(ctx, packageName, wasPlayLocked, retried = false)
                    } else {
                        scheduleLaunchAfterVpn(ctx, packageName, wasPlayLocked, waitedMs + VPN_WAIT_STEP_MS)
                    }
                }
            }
        }
        pendingLaunchRunnable = r
        mainHandler.postDelayed(r, VPN_WAIT_STEP_MS)
    }

    private fun launchListingWithRetry(
        ctx: Context,
        packageName: String,
        wasPlayLocked: Boolean,
        retried: Boolean
    ) {
        if (!shouldMonitorOverlay(ctx) || currentPackage(ctx) != packageName) return
        val opened = openStoreListing(ctx, packageName)
        if (opened) return
        if (wasPlayLocked && !retried) {
            val r = Runnable {
                Safe.guard("surgical.retryLaunch") {
                    synchronized(lock) {
                        launchListingWithRetry(ctx, packageName, wasPlayLocked = true, retried = true)
                    }
                }
            }
            pendingLaunchRunnable = r
            mainHandler.postDelayed(r, UNHIDE_RETRY_DELAY_MS)
        } else {
            finish(ctx, success = false, reason = "No se pudo abrir la ficha en Google Play.", returnToStore = true)
        }
    }

    fun recordAnchor(packageName: String, anchoredTitle: String) {
        if (packageName.isBlank() || anchoredTitle.isBlank()) return
        lastAnchoredPkg = packageName
        lastAnchoredTitle = anchoredTitle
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

    fun noteUiDownloadProgress(context: Context, pct: Int?) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        val now = System.currentTimeMillis()
        val edit = PrefsHelper.getMdmPrefs(ctx).edit()
            .putLong(PREF_UI_PROGRESS_AT, now)
            .putLong(PREF_LAST_EVENT_AT, now)
        if (pct != null && pct in 0..100) {
            edit.putInt(PREF_PROGRESS, pct)
        }
        edit.apply()
        refreshStateFlow(ctx)
    }

    fun hasActiveDownload(context: Context): Boolean {
        val ctx = context.applicationContext
        val pkg = currentPackage(ctx) ?: return false
        if (PlayUpdateSessionWatcher.hasActiveSessionFor(ctx, pkg)) return true
        val p = PrefsHelper.getMdmPrefs(ctx)
        val uiProgressAt = p.getLong(PREF_UI_PROGRESS_AT, 0L)
        if (uiProgressAt > 0L && (System.currentTimeMillis() - uiProgressAt) in 0..UI_PROGRESS_RECENCY_MS) {
            return true
        }
        if (sawRealInstallerSession && PlayUpdateSessionWatcher.sessionFailedAt == 0L) {
            return true
        }
        return false
    }

    /**
     * Clean exit from Play Store when the user leaves, switches apps, or triggers an escape/scroll.
     * If a download is actively in progress, hands off to background so it can finish; otherwise
     * closes the session and immediately re-locks Play Store.
     */
    fun exitPlayStore(context: Context, reason: String, returnToStore: Boolean) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (!isActive(ctx)) return
            if (hasActiveDownload(ctx)) {
                val p = PrefsHelper.getMdmPrefs(ctx)
                val pct = p.getInt(PREF_PROGRESS, -1).takeIf { it in 0..100 }
                Log.i(TAG, "Salida con descarga activa ($reason): pasando a segundo plano (returnToStore=$returnToStore)")
                handoffToBackground(ctx, initialProgress = pct, bringToFront = returnToStore)
            } else {
                Log.i(TAG, "Salida sin descarga activa ($reason): cerrando y re-bloqueando Play Store")
                finish(ctx, success = false, reason = reason, returnToStore = returnToStore)
            }
        }
    }

    fun onTargetAppOpened(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (!isActive(ctx)) return
            Log.i(TAG, "Usuario abrió la app objetivo desde Play Store; cerrando sesión sin volver a la Tienda.")
            finish(ctx, success = false, reason = "Usuario abrió la app", returnToStore = false)
        }
    }

    fun handoffToBackground(context: Context, initialProgress: Int? = null, bringToFront: Boolean = true) {
        val ctx = context.applicationContext
        val shouldBringFront: Boolean
        synchronized(lock) {
            val p = PrefsHelper.getMdmPrefs(ctx)
            if (!p.getBoolean(PREF_ACTIVE, false)) return
            val alreadyHandedOff = p.getBoolean(PREF_HANDED_OFF, false)
            val now = System.currentTimeMillis()
            val edit = p.edit()
                .putBoolean(PREF_HANDED_OFF, true)
                .putLong(PREF_HANDED_OFF_AT, if (alreadyHandedOff) p.getLong(PREF_HANDED_OFF_AT, now) else now)
                .putString(PREF_PHASE, PlayStoreSurgicalPolicy.Phase.HANDED_OFF.name)
                .putLong(PREF_LAST_EVENT_AT, now)
            if (initialProgress != null) {
                edit.putInt(PREF_PROGRESS, initialProgress.coerceIn(0, 100))
            }
            edit.apply()
            refreshStateFlow(ctx)

            LockSuiteAccessibilityService.instance?.invalidateFlagsCache()
            LockSuiteAccessibilityService.instance?.stopSurgicalMonitoring()
            shouldBringFront = bringToFront && !alreadyHandedOff
            if (shouldBringFront) {
                Log.i(TAG, "Handoff a segundo plano para ${currentPackage(ctx)}; volviendo a PlayStoreActivity")
            }
        }
        if (shouldBringFront) {
            bringStoreToFront(ctx)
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
            val shouldReturn = shouldMonitorOverlay(ctx)
            Log.i(TAG, "✅ Paquete completado en sesión Play: $packageName (returnToStore=$shouldReturn)")
            finish(ctx, success = true, reason = null, returnToStore = shouldReturn)
        }
    }

    fun cancel(context: Context, returnToStore: Boolean = true) {
        finish(context, success = false, reason = "Cancelado por el usuario", returnToStore = returnToStore)
    }

    fun onKeyguardOrScreenOff(context: Context) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        if (shouldMonitorOverlay(ctx)) {
            Log.i(TAG, "Pantalla apagada / keyguard activo: cerrando guardia de ficha de forma segura.")
            exitPlayStore(ctx, reason = "Pantalla bloqueada", returnToStore = false)
        }
    }

    fun onAccessibilityDisconnected(context: Context) {
        val ctx = context.applicationContext
        if (!isActive(ctx)) return
        if (!isHandedOff(ctx)) {
            Log.w(TAG, "Accesibilidad desconectada durante guardia de ficha: cerrando para no dejar Play Store abierta.")
            finish(ctx, success = false, reason = "Accesibilidad desconectada", returnToStore = false)
        }
    }

    fun healStaleSession(context: Context) {
        val ctx = context.applicationContext
        val p = PrefsHelper.getMdmPrefs(ctx)
        if (!p.getBoolean(PREF_ACTIVE, false)) return
        val pkg = p.getString(PREF_PKG, null)
        val now = System.currentTimeMillis()
        val startedAt = p.getLong(PREF_STARTED_AT, 0L)
        val lastEventAt = p.getLong(PREF_LAST_EVENT_AT, 0L)
        val referenceAt = maxOf(startedAt, lastEventAt)
        val phase = p.getString(PREF_PHASE, null)
        val handedOff = p.getBoolean(PREF_HANDED_OFF, false)
        val handedOffAt = p.getLong(PREF_HANDED_OFF_AT, 0L)
        val idle = if (referenceAt > 0L) now - referenceAt else Long.MAX_VALUE
        val totalAge = if (startedAt > 0L) now - startedAt else Long.MAX_VALUE

        if (handedOff && handedOffAt > 0L &&
            now - handedOffAt > PlayStoreSurgicalPolicy.HANDED_OFF_NO_SESSION_TIMEOUT_MS &&
            !sawRealInstallerSession &&
            (pkg.isNullOrBlank() || !PlayUpdateSessionWatcher.hasActiveSessionFor(ctx, pkg))
        ) {
            Log.w(TAG, "Sesión HANDED_OFF sin sesión activa tras ${now - handedOffAt}ms. Cerrando...")
            finish(ctx, success = false, reason = "Sin sesión activa tras pasar a segundo plano", returnToStore = false)
            return
        }

        val limit = when {
            handedOff -> TIMEOUT_MS
            phase == PlayStoreSurgicalPolicy.Phase.PASS_THROUGH_AUTH.name -> 6 * 60_000L
            else -> PRE_INSTALL_TIMEOUT_MS
        }
        if (idle > limit || totalAge > TIMEOUT_MS) {
            Log.w(TAG, "Sesión expirada (idle=${idle}ms, totalAge=${totalAge}ms, phase=$phase, handedOff=$handedOff). Limpiando...")
            finish(ctx, success = false, reason = "Tiempo agotado", returnToStore = false)
        }
    }

    fun healAfterRestart(context: Context) {
        val ctx = context.applicationContext
        val p = PrefsHelper.getMdmPrefs(ctx)
        if (!p.getBoolean(PREF_ACTIVE, false)) return
        Log.i(TAG, "Limpiando sesión de Play huérfana tras reinicio de proceso.")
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
        val wasNewInstall: Boolean
        val hadActiveSession: Boolean
        val gen: Long
        synchronized(lock) {
            gen = sessionGeneration.incrementAndGet()
            cancelPendingRunnablesLocked()
            sawRealInstallerSession = false

            val p = PrefsHelper.getMdmPrefs(ctx)
            val wasActive = p.getBoolean(PREF_ACTIVE, false)
            finishedPkg = p.getString(PREF_PKG, null)
            wasHandedOff = p.getBoolean(PREF_HANDED_OFF, false)
            wasNewInstall = p.getBoolean(PREF_WAS_INSTALL, false)
            hadActiveSession = wasActive || finishedPkg != null

            val edit = p.edit()
                .putBoolean(PREF_ACTIVE, false)
                .remove(PREF_PKG)
                .remove(PREF_LABEL)
                .remove(PREF_ALIASES)
                .remove(PREF_WAS_INSTALL)
                .remove(PREF_STARTED_AT)
                .remove(PREF_LAST_EVENT_AT)
                .putBoolean(PREF_HANDED_OFF, false)
                .putLong(PREF_HANDED_OFF_AT, 0L)
                .putLong(PREF_UI_PROGRESS_AT, 0L)
                .putInt(PREF_PROGRESS, -1)
                .putString(PREF_PHASE, PlayStoreSurgicalPolicy.Phase.IDLE.name)

            if (success && !finishedPkg.isNullOrBlank()) {
                edit.putString(PREF_RECENT_PKG, finishedPkg)
                    .putLong(PREF_RECENT_AT, System.currentTimeMillis())
            }
            edit.commit()
            refreshStateFlow(ctx)

            KosherVpnService.syncHotPolicyCacheNow()
            LockSuiteAccessibilityService.instance?.invalidateFlagsCache()
            LockSuiteAccessibilityService.instance?.stopSurgicalMonitoring()
            cancelWatchdog(ctx)

            if (!hadActiveSession) {
                return
            }

            try {
                PlayUpdateSessionWatcher.stop(ctx, owner = "surgical")
            } catch (_: Exception) {
            }

            Log.i(TAG, "Sesión Play cerrada (pkg=$finishedPkg, success=$success, reason=$reason, wasHandedOff=$wasHandedOff)")
        }

        // Bring the Store back immediately before heavy DPM calls so Play Store doesn't linger 3-4s.
        if (returnToStore) {
            bringStoreToFront(ctx)
        }

        cleanupExecutor.execute {
            Safe.guard("surgical.finishCleanup") {
                if (success && !finishedPkg.isNullOrBlank()) {
                    try {
                        if (wasNewInstall) {
                            PlayStoreManager.afterInstallFlow(ctx, finishedPkg, UpdateFlowManager.RESULT_UPDATED)
                        } else if (PlayStoreManager.isOffered(ctx, finishedPkg)) {
                            // Update of an already-installed app: never claim() into play_store_installed
                            // (otherwise apps not offered in the current Store tier get suspended by reconcile).
                            PlayStoreManager.reconcile(ctx)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Error reconciliando tras sesión Play: ${e.message}")
                    }
                }
                if (returnToStore) {
                    try { Thread.sleep(180L) } catch (_: InterruptedException) { }
                }
                if (sessionGeneration.get() != gen || isActive(ctx)) return@guard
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
                    Log.w(TAG, "Error restaurando políticas tras sesión Play: ${e.message}")
                }
            }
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
                    if (pct > 0) sawRealInstallerSession = true
                    updateProgress(ctx, pct)
                },
                onFinished = { ok ->
                    if (!isActive(ctx) || !isTargetPackage(ctx, packageName)) return@start
                    if (ok) {
                        onPackageCompleted(ctx, packageName)
                    } else if (isHandedOff(ctx)) {
                        scheduleHandedOffAbortCheck(ctx, packageName)
                    } else {
                        Log.w(TAG, "Sesión PackageInstaller abortada/intermedia para $packageName")
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo iniciar PlayUpdateSessionWatcher: ${e.message}")
        }
    }

    private fun scheduleHandedOffAbortCheck(context: Context, packageName: String) {
        val ctx = context.applicationContext
        synchronized(lock) {
            handedOffAbortCheckRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                Safe.guard("surgical.handedOffAbortCheck") {
                    if (!isHandedOff(ctx) || currentPackage(ctx) != packageName) return@guard
                    if (!PlayUpdateSessionWatcher.hasActiveSessionFor(ctx, packageName)) {
                        Log.w(TAG, "Descarga en segundo plano fallida/cancelada para $packageName; cerrando sesión.")
                        finish(ctx, success = false, reason = "Descarga cancelada o fallida", returnToStore = false)
                    }
                }
            }
            handedOffAbortCheckRunnable = r
            mainHandler.postDelayed(r, PlayStoreSurgicalPolicy.HANDED_OFF_ABORT_GRACE_MS)
        }
    }

    private fun cancelPendingRunnablesLocked() {
        pendingLaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchRunnable = null
        handedOffAbortCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        handedOffAbortCheckRunnable = null
    }

    private fun isPlayStoreHiddenOrSuspended(context: Context): Boolean = try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, DeviceAdminReceiver::class.java)
        val hidden = try { dpm.isApplicationHidden(admin, PKG_PLAY_STORE) } catch (_: Exception) { false }
        val suspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try { dpm.isPackageSuspended(admin, PKG_PLAY_STORE) } catch (_: Exception) { false }
        } else {
            false
        }
        hidden || suspended
    } catch (_: Exception) {
        false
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
        val uri = Uri.parse("market://details?id=$packageName")
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(PKG_PLAY_STORE)
            }
            context.startActivity(intent)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "market:// con paquete fijo falló para $packageName (${e.message}); probando sin fijar paquete")
        }
        return try {
            val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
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
            try {
                LockSuiteAccessibilityService.instance?.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                )
            } catch (_: Exception) { }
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
