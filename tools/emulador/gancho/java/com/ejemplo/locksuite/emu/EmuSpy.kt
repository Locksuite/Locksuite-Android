package com.ejemplo.locksuite.emu

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Quién ata el proceso de LockSuite a otra app. Cuando Android detiene una app (al ocultarla, por ejemplo) cierra
 * también a los procesos atados a ella. Necesita `settings put global hidden_api_policy 1`.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object DependencySpy {

    fun flag(ctx: Context) = File(ctx.createDeviceProtectedStorageContext().filesDir, "prueba_espia")

    fun installIfAsked(ctx: Context) {
        if (!flag(ctx).exists()) return
        try {
            val holder = if (Build.VERSION.SDK_INT >= 26) {
                Class.forName("android.app.ActivityManager").getDeclaredField("IActivityManagerSingleton")
            } else {
                Class.forName("android.app.ActivityManagerNative").getDeclaredField("gDefault")
            }
            holder.isAccessible = true
            val singleton = holder.get(null)!!
            val type = Class.forName("android.util.Singleton")
            val real = type.getDeclaredMethod("get").apply { isAccessible = true }.invoke(singleton)!!
            val spied = Proxy.newProxyInstance(
                ctx.classLoader, arrayOf(Class.forName("android.app.IActivityManager"))
            ) { _, method, args ->
                if (method.name == "addPackageDependency") {
                    Log.w("Espia", "queda atado a ${args[0]}", Throwable("acá"))
                }
                try {
                    method.invoke(real, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
            type.getDeclaredField("mInstance").apply { isAccessible = true }.set(singleton, spied)
            Log.w("Espia", "espiando")
        } catch (e: Throwable) {
            Log.w("Espia", "no se pudo espiar", e)
        }
    }

    /** Las apps que este proceso tiene cargadas con su código. */
    fun loaded(): String = try {
        val thread = Class.forName("android.app.ActivityThread")
        val current = thread.getMethod("currentActivityThread").invoke(null)
        val all = thread.getDeclaredField("mPackages").apply { isAccessible = true }.get(current) as Map<*, *>
        all.keys.joinToString()
    } catch (e: Throwable) {
        e.toString()
    }
}
