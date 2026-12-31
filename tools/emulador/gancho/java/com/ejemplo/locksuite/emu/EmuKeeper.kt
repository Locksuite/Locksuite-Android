package com.ejemplo.locksuite.emu

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import java.io.File

/**
 * Los perfiles apagan la depuración USB, y sin ella la prueba se queda sin forma de hablarle al
 * emulador. Desde que se lo piden, la vuelve a prender cada vez que se apaga, también después de
 * reiniciar: por eso es un ContentProvider, que es lo primero que arranca en un proceso.
 */
class EmuKeeper : ContentProvider() {

    companion object {
        private var running = false

        private fun flag(ctx: Context) = File(ctx.createDeviceProtectedStorageContext().filesDir, "prueba_adb")

        @Synchronized
        fun start(ctx: Context, remember: Boolean) {
            if (remember) flag(ctx).createNewFile()
            if (running || !flag(ctx).exists()) return
            running = true
            Thread({
                val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
                val users = ctx.getSystemService(UserManager::class.java)
                val admin = ComponentName(ctx, DeviceAdminReceiver::class.java)
                while (true) {
                    try {
                        if (users.hasUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES)) {
                            dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
                        }
                        if (Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) != 1) {
                            dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1")
                        }
                    } catch (_: Exception) {
                        // Ya no es dueña del equipo, o todavía no: se vuelve a intentar.
                    }
                    SystemClock.sleep(500)
                }
            }, "EmuKeeper").start()
        }
    }

    override fun onCreate(): Boolean {
        BadStart.applyIfAsked(context!!)
        DependencySpy.installIfAsked(context!!)
        start(context!!.applicationContext ?: context!!, remember = false)
        return true
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0
}
