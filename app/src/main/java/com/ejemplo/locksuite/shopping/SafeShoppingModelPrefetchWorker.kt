package com.ejemplo.locksuite.shopping

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.ejemplo.locksuite.mdm.SafeShoppingStateStore

/**
 * Descarga en segundo plano los modelos TFLite (~7 MB) cuando el administrador activa
 * el switch maestro de Tiendas Seguras con IA, para que al abrir la tienda ya esté lista.
 */
class SafeShoppingModelPrefetchWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val snapshot = SafeShoppingStateStore.readSnapshot(applicationContext)
        if (!snapshot.enabled || snapshot.purged) {
            SafeShoppingModelManager.purgeAllLocalData(applicationContext)
            return Result.success()
        }
        if (!snapshot.anyStoreAllowed()) {
            return Result.success()
        }
        if (SafeShoppingModelManager.areModelsReady(applicationContext)) {
            return Result.success()
        }

        val outcome = SafeShoppingModelManager.ensureModelsDownloaded(applicationContext)
        return if (outcome.isSuccess) {
            Log.i("SafeShoppingPrefetch", "Modelos IA pre-descargados y verificados.")
            Result.success()
        } else {
            Log.w("SafeShoppingPrefetch", "Reintentando descarga de modelos IA: ${outcome.exceptionOrNull()?.message}")
            Result.retry()
        }
    }
}
