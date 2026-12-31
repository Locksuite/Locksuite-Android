package com.ejemplo.locksuite.mdm

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * Gestiona el modo oculto de LockSuite (ocultar `.LauncherAlias`) con sincronización diferida:
 * al activarlo desde `DashboardActivity`, guarda la preferencia y espera a que el Dashboard salga
 * de primer plano (`onStop()`), evitando que Android cierre la pantalla en la cara del administrador.
 */
object StealthModeManager {

    private const val TAG = "StealthModeManager"
    const val LAUNCHER_ALIAS_COMPONENT = "com.ejemplo.locksuite.LauncherAlias"
    const val PREF_STEALTH_ENABLED = "stealth_mode_enabled"

    private val lock = Any()

    @Volatile
    private var isDashboardForeground: Boolean = false

    @Volatile
    private var isLaunchingInternalFlow: Boolean = false

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context.applicationContext)

    private fun isPurged(context: Context): Boolean = try {
        prefs(context).getBoolean("locksuite_purged", false)
    } catch (_: Throwable) {
        false
    }

    fun isStealthEnabled(context: Context): Boolean {
        val ctx = context.applicationContext
        return try {
            val mdmPrefs = prefs(ctx)
            if (mdmPrefs.contains(PREF_STEALTH_ENABLED)) {
                mdmPrefs.getBoolean(PREF_STEALTH_ENABLED, false)
            } else {
                val aliasComponent = ComponentName(ctx, LAUNCHER_ALIAS_COMPONENT)
                ctx.packageManager.getComponentEnabledSetting(aliasComponent) ==
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
        } catch (t: Throwable) {
            Log.w(TAG, "isStealthEnabled falló: ${t.message}")
            false
        }
    }

    fun setDashboardForeground(context: Context, foreground: Boolean) {
        synchronized(lock) {
            isDashboardForeground = foreground
            if (foreground) {
                isLaunchingInternalFlow = false
            }
        }
        if (!foreground && !isLaunchingInternalFlow) {
            syncComponentState(context.applicationContext, isDashboardForeground = false)
        }
    }

    fun setLaunchingInternalFlow(launching: Boolean) {
        synchronized(lock) {
            isLaunchingInternalFlow = launching
        }
    }

    fun isLaunchingInternalFlow(): Boolean = isLaunchingInternalFlow

    fun setStealthEnabled(
        context: Context,
        enabled: Boolean,
        applyNowIfSafe: Boolean = true
    ): Boolean {
        val ctx = context.applicationContext
        return try {
            val saved = prefs(ctx).edit()
                .putBoolean(PREF_STEALTH_ENABLED, enabled)
                .commit()
            if (applyNowIfSafe) {
                syncComponentState(ctx, isDashboardForeground = isDashboardForeground)
            }
            saved
        } catch (t: Throwable) {
            Log.w(TAG, "setStealthEnabled($enabled) falló: ${t.message}")
            false
        }
    }

    fun syncComponentState(
        context: Context,
        isDashboardForeground: Boolean = this.isDashboardForeground
    ) {
        val ctx = context.applicationContext
        synchronized(lock) {
            try {
                val purged = isPurged(ctx)
                val wantStealth = !purged && isStealthEnabled(ctx)
                if (wantStealth && (isDashboardForeground || isLaunchingInternalFlow)) {
                    return
                }
                val pm = ctx.packageManager
                val aliasComponent = ComponentName(ctx, LAUNCHER_ALIAS_COMPONENT)
                val current = pm.getComponentEnabledSetting(aliasComponent)
                val currentlyDisabled = current == PackageManager.COMPONENT_ENABLED_STATE_DISABLED

                if (wantStealth && !currentlyDisabled) {
                    pm.setComponentEnabledSetting(
                        aliasComponent,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                } else if (!wantStealth && currentlyDisabled) {
                    pm.setComponentEnabledSetting(
                        aliasComponent,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "syncComponentState falló: ${t.message}")
            }
        }
    }

    fun resetForRelease(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            isLaunchingInternalFlow = false
            try {
                prefs(ctx).edit().putBoolean(PREF_STEALTH_ENABLED, false).commit()
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo limpiar pref de modo oculto al liberar: ${t.message}")
            }
            try {
                val aliasComponent = ComponentName(ctx, LAUNCHER_ALIAS_COMPONENT)
                ctx.packageManager.setComponentEnabledSetting(
                    aliasComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            } catch (t: Throwable) {
                Log.w(TAG, "No se pudo reactivar LauncherAlias al liberar: ${t.message}")
            }
        }
    }
}
