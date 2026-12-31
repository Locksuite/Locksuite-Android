package com.ejemplo.locksuite.mdm

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.ejemplo.locksuite.provisioning.RomAutoEnroll
import com.ejemplo.locksuite.receiver.VerificationBridgeReceiver
import com.ejemplo.locksuite.util.AppProcess
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * Capa Android para mostrar u ocultar los íconos de lanzador de:
 *  - Verificación Google (`.GoogleVerifyLauncherAlias`)
 *  - Tienda (`.PlayStoreLauncherAlias`, visible sin necesidad de widget cuando la tienda está abierta)
 *
 * El usuario puede elegir mostrar u ocultar cualquiera de los dos sin PIN de administrador.
 * Aunque oculte el ícono, la pantalla sigue siendo accesible desde LockSuite.
 */
object LauncherIconsManager {

    private const val TAG = "LauncherIconsManager"
    private const val KEY_LAUNCHER_VERSION = "launcher_packages_version"

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context.applicationContext)

    private fun isPurged(context: Context): Boolean = try {
        prefs(context).getBoolean("locksuite_purged", false)
    } catch (_: Throwable) {
        false
    }

    fun isGoogleVerifyIconUserVisible(context: Context): Boolean = try {
        if (AppProcess.isMain) {
            prefs(context).getBoolean(
                LauncherIconsPolicy.PREF_GOOGLE_VERIFY_ICON_VISIBLE,
                LauncherIconsPolicy.DEFAULT_GOOGLE_VERIFY_ICON_VISIBLE
            )
        } else {
            LauncherIconsPolicy.isComponentCurrentlyEnabled(
                context.packageManager.getComponentEnabledSetting(
                    ComponentName(context, LauncherIconsPolicy.GOOGLE_VERIFY_ALIAS)
                ),
                manifestDefaultEnabled = true
            )
        }
    } catch (_: Throwable) {
        LauncherIconsPolicy.DEFAULT_GOOGLE_VERIFY_ICON_VISIBLE
    }

    fun isPlayStoreIconUserVisible(context: Context): Boolean = try {
        prefs(context).getBoolean(
            LauncherIconsPolicy.PREF_PLAY_STORE_ICON_VISIBLE,
            LauncherIconsPolicy.DEFAULT_PLAY_STORE_ICON_VISIBLE
        )
    } catch (_: Throwable) {
        LauncherIconsPolicy.DEFAULT_PLAY_STORE_ICON_VISIBLE
    }

    fun shouldShowGoogleVerifyIcon(context: Context): Boolean {
        val ctx = context.applicationContext
        return LauncherIconsPolicy.shouldEnableGoogleVerifyIcon(
            userVisible = isGoogleVerifyIconUserVisible(ctx),
            purged = isPurged(ctx),
            offlineRom = RomAutoEnroll.isOfflineRomMode()
        )
    }

    fun shouldShowPlayStoreIcon(context: Context): Boolean {
        val ctx = context.applicationContext
        val storeOpen = try {
            PlayStoreManager.isOpen(ctx)
        } catch (_: Throwable) {
            false
        }
        return LauncherIconsPolicy.shouldEnablePlayStoreIcon(
            storeOpen = storeOpen,
            userVisible = isPlayStoreIconUserVisible(ctx),
            purged = isPurged(ctx),
            offlineRom = RomAutoEnroll.isOfflineRomMode()
        )
    }

    fun setGoogleVerifyIconUserVisible(context: Context, visible: Boolean): Boolean {
        val ctx = context.applicationContext
        return try {
            if (!AppProcess.isMain) {
                VerificationBridgeReceiver.sendIconVisible(ctx, visible)
                return true
            }
            prefs(ctx).edit()
                .putBoolean(LauncherIconsPolicy.PREF_GOOGLE_VERIFY_ICON_VISIBLE, visible)
                .putLong(KEY_LAUNCHER_VERSION, System.currentTimeMillis())
                .commit()
            syncAll(ctx)
            try {
                FirebaseDeviceSync.requestSync(ctx)
            } catch (_: Throwable) {
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "No se pudo guardar visibilidad de Verificación Google: ${e.message}")
            false
        }
    }

    fun setPlayStoreIconUserVisible(context: Context, visible: Boolean): Boolean {
        val ctx = context.applicationContext
        return try {
            prefs(ctx).edit()
                .putBoolean(LauncherIconsPolicy.PREF_PLAY_STORE_ICON_VISIBLE, visible)
                .putLong(KEY_LAUNCHER_VERSION, System.currentTimeMillis())
                .commit()
            syncAll(ctx)
            try {
                FirebaseDeviceSync.requestSync(ctx)
            } catch (_: Throwable) {
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "No se pudo guardar visibilidad de Tienda: ${e.message}")
            false
        }
    }

    fun syncAll(context: Context) {
        val ctx = context.applicationContext
        try {
            val pm = ctx.packageManager
            applyAliasState(
                pm = pm,
                ctx = ctx,
                aliasName = LauncherIconsPolicy.GOOGLE_VERIFY_ALIAS,
                targetEnabled = shouldShowGoogleVerifyIcon(ctx),
                manifestDefaultEnabled = true
            )
            applyAliasState(
                pm = pm,
                ctx = ctx,
                aliasName = LauncherIconsPolicy.PLAY_STORE_ALIAS,
                targetEnabled = shouldShowPlayStoreIcon(ctx),
                manifestDefaultEnabled = false
            )
        } catch (e: Throwable) {
            Log.w(TAG, "syncAll falló: ${e.message}")
        }
    }

    fun disableAllForPurge(context: Context) {
        val ctx = context.applicationContext
        try {
            val pm = ctx.packageManager
            applyAliasState(
                pm = pm,
                ctx = ctx,
                aliasName = LauncherIconsPolicy.GOOGLE_VERIFY_ALIAS,
                targetEnabled = false,
                manifestDefaultEnabled = true
            )
            applyAliasState(
                pm = pm,
                ctx = ctx,
                aliasName = LauncherIconsPolicy.PLAY_STORE_ALIAS,
                targetEnabled = false,
                manifestDefaultEnabled = false
            )
        } catch (e: Throwable) {
            Log.w(TAG, "disableAllForPurge falló: ${e.message}")
        }
    }

    private fun applyAliasState(
        pm: PackageManager,
        ctx: Context,
        aliasName: String,
        targetEnabled: Boolean,
        manifestDefaultEnabled: Boolean
    ) {
        try {
            val comp = ComponentName(ctx, aliasName)
            val current = pm.getComponentEnabledSetting(comp)
            if (!LauncherIconsPolicy.needsComponentStateChange(current, targetEnabled, manifestDefaultEnabled)) {
                return
            }
            val targetState = if (targetEnabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            pm.setComponentEnabledSetting(comp, targetState, PackageManager.DONT_KILL_APP)
        } catch (e: Throwable) {
            Log.w(TAG, "No se pudo cambiar estado de $aliasName (enabled=$targetEnabled): ${e.message}")
        }
    }
}
