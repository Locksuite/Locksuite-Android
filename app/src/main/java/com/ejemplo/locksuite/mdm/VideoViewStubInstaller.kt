package com.ejemplo.locksuite.mdm

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Habilita o deshabilita [com.ejemplo.locksuite.ui.stub.VideoViewStubActivity], el stub invisible
 * que reclama `ACTION_VIEW` para tipos MIME `video/*`. Controlado por el switch opcional
 * `whatsappExternalVideoBlocked` (apagado por defecto).
 */
object VideoViewStubInstaller {

    private const val STUB_CLASS = "com.ejemplo.locksuite.ui.stub.VideoViewStubActivity"

    fun apply(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext ?: context
        val comp = ComponentName(ctx, STUB_CLASS)
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        try {
            ctx.packageManager.setComponentEnabledSetting(comp, state, PackageManager.DONT_KILL_APP)
        } catch (_: Throwable) {}
    }
}
