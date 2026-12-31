package com.ejemplo.locksuite.emu

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import java.io.File

/** Lo mismo que hace la prueba en el proceso principal, pero en el de la ventana de Verificación Google. */
class EmuAside : ContentProvider() {

    override fun onCreate(): Boolean {
        val ctx = context!!
        BadStart.applyIfAsked(ctx)
        allowPhotos(ctx.applicationContext as Application)
        return true
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?): Int = 0
}

private var photographable = false

/** El panel y el PIN no se dejan fotografiar (`FLAG_SECURE`). Acá sí, para poder mirarlos. */
internal fun allowPhotos(app: Application) {
    if (photographable) return
    photographable = true
    app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) =
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    })
}

/**
 * Deja al proceso como queda en Android 11 cuando le llega un cambio de proxy justo mientras nace: el
 * `ConnectivityManager` a nombre de «android», y Android que le niega casi todo por el resto de su vida.
 * Solo pasa de casualidad; acá se provoca. Necesita `settings put global hidden_api_policy 1`.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object BadStart {

    fun flag(ctx: Context) = File(ctx.createDeviceProtectedStorageContext().filesDir, "prueba_mal_nacido")

    fun applyIfAsked(ctx: Context) {
        if (!flag(ctx).exists()) return
        val fetcher = Class.forName("android.app.SystemServiceRegistry")
            .getDeclaredField("SYSTEM_SERVICE_FETCHERS").apply { isAccessible = true }
            .let { it.get(null) as Map<*, *> }[Context.CONNECTIVITY_SERVICE]!!
        val thread = Class.forName("android.app.ActivityThread")
        val system = thread.getMethod("getSystemContext").invoke(thread.getMethod("currentActivityThread").invoke(null))
        val create = fetcher.javaClass.getMethod("createService", Context::class.java).apply { isAccessible = true }
        fetcher.javaClass.superclass!!.getDeclaredField("mCachedInstance").apply { isAccessible = true }
            .set(fetcher, create.invoke(fetcher, system))
    }

    /** ¿Quedó así de verdad? */
    fun check(ctx: Context): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        "sano ${cm.getNetworkCapabilities(cm.activeNetwork) != null}"
    } catch (e: SecurityException) {
        "mal nacido: ${e.message}"
    }
}
