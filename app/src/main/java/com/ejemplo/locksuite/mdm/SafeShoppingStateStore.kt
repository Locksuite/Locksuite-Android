package com.ejemplo.locksuite.mdm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.ejemplo.locksuite.shopping.SafeShoppingModelManager
import com.ejemplo.locksuite.shopping.SafeShoppingModelPrefetchWorker
import org.json.JSONObject
import java.io.File

/**
 * Estado compartido entre el proceso principal MDM y el proceso aislado `:shopping`.
 *
 * `SharedPreferences` no es confiable entre procesos en Android, así que el proceso
 * principal escribe este archivo JSON de forma atómica y notifica cambios mediante
 * un broadcast interno (`setPackage(packageName)`).
 *
 * Si el archivo falta o está corrupto, devuelve todo en `false` (*fail-closed*).
 */
object SafeShoppingStateStore {

    private const val TAG = "SafeShoppingState"
    private const val FILE_NAME = "safe_shopping_state.json"
    private const val PREFETCH_WORK_NAME = "safe_shopping_model_prefetch"

    const val ACTION_SAFE_SHOPPING_STATE_CHANGED =
        "com.ejemplo.locksuite.action.SAFE_SHOPPING_STATE_CHANGED"

    data class Snapshot(
        val enabled: Boolean = false,
        val ml: Boolean = false,
        val shein: Boolean = false,
        val aliExpress: Boolean = false,
        val amazon: Boolean = false,
        val airbnb: Boolean = false,
        val booking: Boolean = false,
        val purged: Boolean = false,
        val suspended: Boolean = false
    ) {
        fun isStoreAllowed(store: SafeShoppingStore): Boolean {
            val storeFlag = when (store) {
                SafeShoppingStore.MERCADO_LIBRE -> ml
                SafeShoppingStore.SHEIN -> shein
                SafeShoppingStore.ALIEXPRESS -> aliExpress
                SafeShoppingStore.AMAZON -> amazon
                SafeShoppingStore.AIRBNB -> airbnb
                SafeShoppingStore.BOOKING -> booking
            }
            return SafeShoppingPolicy.isStoreEffectivelyAllowed(
                masterEnabled = enabled,
                storeEnabled = storeFlag,
                purged = purged,
                suspended = suspended
            )
        }

        fun anyStoreAllowed(): Boolean =
            SafeShoppingStore.entries.any { isStoreAllowed(it) }
    }

    private fun stateFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    fun readSnapshot(context: Context): Snapshot {
        return try {
            val file = stateFile(context)
            if (!file.exists()) return Snapshot()
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            Snapshot(
                enabled = obj.optBoolean("enabled", false),
                ml = obj.optBoolean("ml", false),
                shein = obj.optBoolean("shein", false),
                aliExpress = obj.optBoolean("aliexpress", false),
                amazon = obj.optBoolean("amazon", false),
                airbnb = obj.optBoolean("airbnb", false),
                booking = obj.optBoolean("booking", false),
                purged = obj.optBoolean("purged", false),
                suspended = obj.optBoolean("suspended", false)
            )
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer estado SafeShopping (fail-closed): ${e.message}")
            Snapshot()
        }
    }

    fun syncFromMainProcess(
        context: Context,
        enabled: Boolean,
        ml: Boolean,
        shein: Boolean,
        aliExpress: Boolean,
        amazon: Boolean = false,
        airbnb: Boolean = false,
        booking: Boolean = false,
        purged: Boolean,
        suspended: Boolean
    ) {
        val appCtx = context.applicationContext
        val snapshot = Snapshot(
            enabled = enabled,
            ml = ml,
            shein = shein,
            aliExpress = aliExpress,
            amazon = amazon,
            airbnb = airbnb,
            booking = booking,
            purged = purged,
            suspended = suspended
        )

        // 1. Persistencia atómica para el proceso :shopping
        try {
            val json = JSONObject().apply {
                put("enabled", snapshot.enabled)
                put("ml", snapshot.ml)
                put("shein", snapshot.shein)
                put("aliexpress", snapshot.aliExpress)
                put("amazon", snapshot.amazon)
                put("airbnb", snapshot.airbnb)
                put("booking", snapshot.booking)
                put("purged", snapshot.purged)
                put("suspended", snapshot.suspended)
                put("updatedAt", System.currentTimeMillis())
            }
            val target = stateFile(appCtx)
            val tmp = File(target.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo escribir estado SafeShopping: ${e.message}")
        }

        // 2. Habilitar / deshabilitar los 3 íconos de tienda en el launcher
        val pm = appCtx.packageManager
        for (store in SafeShoppingStore.entries) {
            val shouldEnable = snapshot.isStoreAllowed(store)
            val component = ComponentName(appCtx, store.componentClassName)
            try {
                val current = pm.getComponentEnabledSetting(component)
                val isCurrentlyEnabled = current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                val isCurrentlyDisabled = current == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                    current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                if (shouldEnable && !isCurrentlyEnabled) {
                    pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP
                    )
                } else if (!shouldEnable && !isCurrentlyDisabled) {
                    pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo cambiar estado de ${store.componentClassName}: ${e.message}")
            }
        }

        // 3. Avisar al proceso :shopping (si está abierto) para que cierre tiendas deshabilitadas
        try {
            val intent = Intent(ACTION_SAFE_SHOPPING_STATE_CHANGED).apply {
                setPackage(appCtx.packageName)
            }
            appCtx.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo enviar broadcast SafeShopping: ${e.message}")
        }

        // 4. Modelos IA bajo demanda: purgar si el switch maestro está apagado o purgado;
        //    descargar en segundo plano si se encendió.
        if (!snapshot.enabled || snapshot.purged) {
            cancelPrefetchWork(appCtx)
            SafeShoppingModelManager.purgeAllLocalData(appCtx)
        } else if (snapshot.anyStoreAllowed() && !SafeShoppingModelManager.areModelsReady(appCtx)) {
            enqueuePrefetchWork(appCtx)
        }
    }

    private fun enqueuePrefetchWork(appCtx: Context) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<SafeShoppingModelPrefetchWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(appCtx)
                .enqueueUniqueWork(PREFETCH_WORK_NAME, ExistingWorkPolicy.KEEP, req)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo encolar descarga de modelos IA: ${e.message}")
        }
    }

    private fun cancelPrefetchWork(appCtx: Context) {
        try {
            WorkManager.getInstance(appCtx).cancelUniqueWork(PREFETCH_WORK_NAME)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo cancelar descarga de modelos IA: ${e.message}")
        }
    }
}
