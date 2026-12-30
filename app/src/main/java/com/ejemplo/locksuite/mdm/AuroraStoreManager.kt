package com.ejemplo.locksuite.mdm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraPackage
import com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraVariant
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.StoreInstallCore
import com.ejemplo.locksuite.util.StoreInstallManager

/**
 * Capa Android de Tienda Aurora (B.132).
 *
 * Comparte el mismo catálogo efectivo por perfil (`PlayStoreManager.mode`, `.listed`, `.offered`)
 * que Tienda Play y descarga/instala de forma 100% silenciosa mediante [StoreInstallManager]
 * + `SelfUpdater.downloadAndInstallApk` (verificación SHA-256 obligatoria + `SplitApkInstaller`).
 */
object AuroraStoreManager {

    private const val TAG = "AuroraStoreManager"
    private const val KEY_PACKAGES_JSON = "aurora_store_packages_json"
    private const val KEY_UPDATED_AT = "aurora_store_updated_at"
    private const val KEY_PENDING_CLAIMS = "aurora_pending_claims"
    private const val KEY_LAUNCHER_VERSION = "launcher_packages_version"
    private const val CLAIM_TTL_MS = 10 * 60 * 1000L

    private class Cached(val raw: String?, val packages: Map<String, AuroraPackage>)

    @Volatile private var cache: Cached? = null

    private fun prefs(context: Context) = PrefsHelper.getMdmPrefs(context.applicationContext)

    fun packages(context: Context): Map<String, AuroraPackage> {
        val raw = prefs(context).getString(KEY_PACKAGES_JSON, null)
        cache?.let { if (it.raw == raw) return it.packages }
        val parsed = AuroraStoreCatalog.parsePackages(raw) ?: emptyMap()
        cache = Cached(raw, parsed)
        return parsed
    }

    fun updatedAt(context: Context): Long = prefs(context).getLong(KEY_UPDATED_AT, 0L)

    fun replacePackages(context: Context, json: String?): Boolean {
        val ctx = context.applicationContext
        val parsed = AuroraStoreCatalog.parsePackages(json) ?: run {
            Log.w(TAG, "auroraStore/packages ilegible: se conserva copia previa")
            return false
        }
        val p = prefs(ctx)
        val before = p.getString(KEY_PACKAGES_JSON, null)
        val normalized = json ?: "{}"
        if (before == normalized) {
            return false
        }
        p.edit()
            .putString(KEY_PACKAGES_JSON, normalized)
            .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
            .apply()
        cache = Cached(normalized, parsed)
        return true
    }

    fun deviceAbis(): List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty()

    fun packageEntry(context: Context, packageName: String): AuroraPackage? =
        packages(context)[packageName]

    fun variantForDevice(context: Context, packageName: String): AuroraVariant? =
        AuroraStoreCatalog.selectVariant(packageEntry(context, packageName), deviceAbis(), Build.VERSION.SDK_INT)

    /**
     * Fusiona o reemplaza un paquete individual en la caché local persistida tras una lectura
     * puntual de Firebase o una sincronización bajo demanda.
     */
    @Synchronized
    fun upsertSinglePackage(context: Context, pkgJson: org.json.JSONObject): AuroraPackage? {
        val ctx = context.applicationContext
        val arrSingle = org.json.JSONArray().put(pkgJson)
        val parsed = AuroraStoreCatalog.parsePackages(arrSingle.toString()) ?: return null
        val entry = parsed.values.firstOrNull() ?: return null
        val p = prefs(ctx)
        val existingRaw = p.getString(KEY_PACKAGES_JSON, null)?.trim()
        val nextJson = try {
            when {
                existingRaw.isNullOrEmpty() -> arrSingle.toString()
                existingRaw.startsWith("[") -> {
                    val existingArr = org.json.JSONArray(existingRaw)
                    val merged = org.json.JSONArray()
                    for (i in 0 until existingArr.length()) {
                        val obj = existingArr.optJSONObject(i) ?: continue
                        if (obj.optString("packageName") != entry.packageName) {
                            merged.put(obj)
                        }
                    }
                    merged.put(pkgJson)
                    merged.toString()
                }
                existingRaw.startsWith("{") -> {
                    val obj = org.json.JSONObject(existingRaw)
                    obj.put(entry.packageName.replace('.', '_'), pkgJson)
                    obj.toString()
                }
                else -> arrSingle.toString()
            }
        } catch (_: Exception) {
            arrSingle.toString()
        }
        val fullParsed = AuroraStoreCatalog.parsePackages(nextJson) ?: return entry
        p.edit()
            .putString(KEY_PACKAGES_JSON, nextJson)
            .putLong(KEY_UPDATED_AT, System.currentTimeMillis())
            .apply()
        cache = Cached(nextJson, fullParsed)
        return fullParsed[entry.packageName] ?: entry
    }

    sealed class EnsureVariantResult {
        data class Ready(val variant: AuroraVariant, val pkg: AuroraPackage) : EnsureVariantResult()
        data class IncompatibleSdk(val requiredMinSdk: Int, val pkg: AuroraPackage?) : EnsureVariantResult()
        data class Unavailable(val reason: String, val pkg: AuroraPackage? = null) : EnsureVariantResult()
    }

    /**
     * Intenta resolver una variante compatible y viva en el servidor antes de caer a Google Play:
     * primero relee Firebase para ese paquete; si aún falta ABI o `minSdk <= Build.VERSION.SDK_INT`,
     * solicita al servidor sincronización bajo demanda (`deviceSyncPackage`).
     *
     * [failedUrl] y [failedSha256] son los de la copia que acaba de fallar: esa misma no se vuelve a
     * ofrecer. La huella importa (30/12/2026, B.173): los espejos reescriben el archivo en la MISMA
     * dirección, así que "misma dirección con otra huella" es justamente la copia ya corregida. Antes se
     * miraba solo la dirección y esa copia buena se descartaba: la descarga fallaba igual aunque el
     * servidor ya la hubiera arreglado.
     */
    fun ensureCompatibleVariantFromServer(
        context: Context,
        packageName: String,
        failedUrl: String? = null,
        failedSha256: String? = null
    ): EnsureVariantResult {
        val ctx = context.applicationContext
        val abis = deviceAbis()
        val sdk = Build.VERSION.SDK_INT

        val pulled = try {
            com.ejemplo.locksuite.util.FirebaseDeviceSync.pullSingleAuroraPackageBlocking(ctx, packageName)
        } catch (_: Exception) {
            null
        } ?: packageEntry(ctx, packageName)

        if (pulled != null && pulled.status == AuroraStoreCatalog.STATUS_READY) {
            val v = AuroraStoreCatalog.selectVariant(pulled, abis, sdk)
            if (v != null && !AuroraStoreCatalog.isSameFailedCopy(v, failedUrl, failedSha256)) {
                return EnsureVariantResult.Ready(v, pulled)
            }
        }

        val syncResp = com.ejemplo.locksuite.util.FirebaseDeviceSync.requestServerSyncPackage(
            context = ctx,
            packageName = packageName,
            deviceAbis = abis,
            deviceSdk = sdk,
            failedUrl = failedUrl
        )
        val freshPkg = syncResp.auroraPkg ?: packageEntry(ctx, packageName)
        if (freshPkg != null && freshPkg.status == AuroraStoreCatalog.STATUS_READY) {
            val v = AuroraStoreCatalog.selectVariant(freshPkg, abis, sdk)
            if (v != null && !AuroraStoreCatalog.isSameFailedCopy(v, failedUrl, failedSha256)) {
                return EnsureVariantResult.Ready(v, freshPkg)
            }
            val reqMin = AuroraStoreCatalog.lowestRequiredSdkForAbis(freshPkg, abis)
            if (reqMin != null && reqMin > sdk) {
                return EnsureVariantResult.IncompatibleSdk(reqMin, freshPkg)
            }
        }
        return EnsureVariantResult.Unavailable(
            reason = syncResp.error ?: freshPkg?.error ?: "App no disponible en servidores directos.",
            pkg = freshPkg
        )
    }

    fun installedVersionCode(context: Context, packageName: String): Long {
        return try {
            val pi = context.applicationContext.packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
        } catch (_: PackageManager.NameNotFoundException) {
            -1L
        } catch (_: Exception) {
            -1L
        }
    }

    fun pausedByStore(context: Context): Set<String> =
        prefs(context).getStringSet("play_store_paused", emptySet()) ?: emptySet()

    /**
     * Inicia o encola instalación o actualización silenciosa para [packageName] después de re-verificar
     * que la tienda está abierta, la app está ofrecida en el perfil actual y existe un
     * artefacto compatible en GCS con SHA-256 válido.
     */
    fun enqueueInstallOrUpdate(context: Context, packageName: String): Pair<StoreInstallCore.EnqueueResult, String?> {
        val ctx = context.applicationContext
        if (!PlayStoreManager.isOpen(ctx)) {
            return StoreInstallCore.EnqueueResult.REJECTED to "La tienda está cerrada en este equipo."
        }
        val offeredApp = PlayStoreManager.offered(ctx).firstOrNull { it.packageName == packageName }
            ?: return StoreInstallCore.EnqueueResult.REJECTED to "Esta aplicación no está habilitada para este equipo."

        val variant = variantForDevice(ctx, packageName)
            ?: return StoreInstallCore.EnqueueResult.REJECTED to "Esta app todavía no se descargó en el servidor directo."

        val installedVc = installedVersionCode(ctx, packageName)
        val isUpdate = installedVc >= 0L
        val label = if (isUpdate) {
            PlayStoreManager.installedLabel(ctx, packageName) ?: offeredApp.label
        } else {
            offeredApp.label
        }

        if (!isUpdate) {
            markPendingClaim(ctx, packageName)
        }
        val res = StoreInstallManager.enqueueAuroraApp(
            context = ctx,
            apkUrl = variant.apkUrl,
            packageName = packageName,
            label = label,
            sha256 = variant.sha256,
            isUpdate = isUpdate,
            fallbackUrls = variant.fallbackUrls
        )
        return when (res) {
            StoreInstallCore.EnqueueResult.STARTED,
            StoreInstallCore.EnqueueResult.QUEUED -> res to null
            StoreInstallCore.EnqueueResult.ALREADY_ACTIVE_OR_QUEUED ->
                res to "Esta aplicación ya se está descargando o está en cola."
            StoreInstallCore.EnqueueResult.REJECTED -> {
                if (!isUpdate) clearPendingClaim(ctx, packageName)
                res to "La cola de descargas está llena. Esperá a que termine alguna."
            }
        }
    }

    /**
     * Inicia instalación o actualización silenciosa para [packageName].
     *
     * @return `null` si comenzó o quedó en cola; mensaje de error si no.
     */
    fun startInstallOrUpdate(context: Context, packageName: String): String? =
        enqueueInstallOrUpdate(context, packageName).second

    /**
     * Inicia o encola una actualización silenciosa para cualquier app NO bloqueada instalada en el equipo
     * (catálogo, app de usuario de la flota o app de sistema permitida como Android Auto/Gboard).
     */
    fun enqueueSilentUpdate(
        context: Context,
        packageName: String,
        variant: AuroraVariant? = null,
        labelOverride: String? = null
    ): Pair<StoreInstallCore.EnqueueResult, String?> {
        val ctx = context.applicationContext
        if (packageName in PlayStoreCatalog.NEVER_OFFERED || packageName in AndroidAutoStubs.PACKAGES) {
            return StoreInstallCore.EnqueueResult.REJECTED to "Esta aplicación del sistema no se puede actualizar desde la tienda."
        }
        val installedVc = installedVersionCode(ctx, packageName)
        if (installedVc <= 0L) {
            return StoreInstallCore.EnqueueResult.REJECTED to "La aplicación no está instalada en este equipo."
        }
        val selected = variant ?: variantForDevice(ctx, packageName)
            ?: return StoreInstallCore.EnqueueResult.REJECTED to "No hay versión compatible en el servidor para este equipo."
        if (!AuroraStoreCatalog.isAllowedApkUrl(selected.apkUrl) || selected.sha256.length != 64) {
            return StoreInstallCore.EnqueueResult.REJECTED to "La copia del servidor no tiene huella SHA-256 válida."
        }
        if (selected.versionCode <= installedVc) {
            return StoreInstallCore.EnqueueResult.REJECTED to "La aplicación ya está actualizada."
        }
        val label = labelOverride?.takeIf { it.isNotBlank() }
            ?: PlayStoreManager.installedLabel(ctx, packageName)
            ?: packageName
        val res = StoreInstallManager.enqueueAuroraApp(
            context = ctx,
            apkUrl = selected.apkUrl,
            packageName = packageName,
            label = label,
            sha256 = selected.sha256,
            isUpdate = true,
            fallbackUrls = selected.fallbackUrls
        )
        return when (res) {
            StoreInstallCore.EnqueueResult.STARTED,
            StoreInstallCore.EnqueueResult.QUEUED -> res to null
            StoreInstallCore.EnqueueResult.ALREADY_ACTIVE_OR_QUEUED ->
                res to "Esta aplicación ya se está descargando o está en cola."
            StoreInstallCore.EnqueueResult.REJECTED ->
                res to "La cola de descargas está llena. Esperá a que termine alguna."
        }
    }

    fun startSilentUpdate(
        context: Context,
        packageName: String,
        variant: AuroraVariant? = null,
        labelOverride: String? = null
    ): String? = enqueueSilentUpdate(context, packageName, variant, labelOverride).second

    /**
     * Actualiza en secuencia las filas elegibles de la Tienda unificada.
     */
    fun startUpdateAllRows(context: Context, rows: List<UnifiedStoreLogic.StoreRowModel>): Pair<Int, String?> {
        val ctx = context.applicationContext
        val targets = UnifiedStoreLogic.silentUpdatableRows(rows)
        if (targets.isEmpty()) {
            return 0 to "Todas las aplicaciones ya están al día."
        }
        val items = ArrayList<StoreInstallManager.AuroraBatchItem>(targets.size)
        for (row in targets) {
            val v = row.variant ?: continue
            if (!AuroraStoreCatalog.isAllowedApkUrl(v.apkUrl) || v.sha256.length != 64) continue
            items.add(
                StoreInstallManager.AuroraBatchItem(
                    apkUrl = v.apkUrl,
                    packageName = row.packageName,
                    label = row.label,
                    sha256 = v.sha256,
                    isUpdate = true,
                    fallbackUrls = v.fallbackUrls
                )
            )
        }
        if (items.isEmpty()) return 0 to "No hay actualizaciones listas para descargar."
        val started = StoreInstallManager.installAuroraBatch(ctx, items)
        return if (started) {
            items.size to null
        } else {
            0 to "Ya hay una instalación en curso. Esperá a que termine."
        }
    }

    /**
     * Actualiza en secuencia todas las apps instaladas del catálogo que tienen versión más nueva
     * en Tienda Aurora.
     */
    fun startUpdateAll(context: Context): Pair<Int, String?> {
        val ctx = context.applicationContext
        if (!PlayStoreManager.isOpen(ctx)) {
            return 0 to "La tienda está cerrada en este equipo."
        }
        val offered = PlayStoreManager.offered(ctx)
        val pkgsMap = packages(ctx)
        val installedVersions = HashMap<String, Long>()
        for (app in offered) {
            val vc = installedVersionCode(ctx, app.packageName)
            if (vc > 0L) installedVersions[app.packageName] = vc
        }
        val sdk = Build.VERSION.SDK_INT
        val abis = deviceAbis()
        val toUpdate = AuroraStoreCatalog.updatablePackages(offered, pkgsMap, installedVersions, abis, sdk)
        if (toUpdate.isEmpty()) {
            return 0 to "Todas las aplicaciones ya están al día."
        }

        val items = ArrayList<StoreInstallManager.AuroraBatchItem>(toUpdate.size)
        for (pkg in toUpdate) {
            val app = offered.firstOrNull { it.packageName == pkg } ?: continue
            val variant = AuroraStoreCatalog.selectVariant(pkgsMap[pkg], abis, sdk) ?: continue
            val label = PlayStoreManager.installedLabel(ctx, pkg) ?: app.label
            items.add(
                StoreInstallManager.AuroraBatchItem(
                    apkUrl = variant.apkUrl,
                    packageName = pkg,
                    label = label,
                    sha256 = variant.sha256,
                    isUpdate = true
                )
            )
        }
        if (items.isEmpty()) return 0 to "No hay actualizaciones listas para descargar."
        val started = StoreInstallManager.installAuroraBatch(ctx, items)
        return if (started) {
            items.size to null
        } else {
            0 to "Ya hay una instalación en curso. Esperá a que termine."
        }
    }

    fun markPendingClaim(context: Context, packageName: String) {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        val raw = p.getString(KEY_PENDING_CLAIMS, null)
        val obj = try {
            if (raw.isNullOrBlank()) org.json.JSONObject() else org.json.JSONObject(raw)
        } catch (_: Exception) {
            org.json.JSONObject()
        }
        obj.put(packageName, System.currentTimeMillis())
        p.edit().putString(KEY_PENDING_CLAIMS, obj.toString()).apply()
    }

    fun clearPendingClaim(context: Context, packageName: String) {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        val raw = p.getString(KEY_PENDING_CLAIMS, null) ?: return
        try {
            val obj = org.json.JSONObject(raw)
            if (obj.has(packageName)) {
                obj.remove(packageName)
                p.edit().putString(KEY_PENDING_CLAIMS, obj.toString()).apply()
            }
        } catch (_: Exception) {
        }
    }

    private fun consumePendingClaim(ctx: Context, packageName: String): Boolean {
        val p = prefs(ctx)
        val raw = p.getString(KEY_PENDING_CLAIMS, null) ?: return false
        return try {
            val obj = org.json.JSONObject(raw)
            val at = obj.optLong(packageName, 0L)
            if (at <= 0L) return false
            obj.remove(packageName)
            p.edit().putString(KEY_PENDING_CLAIMS, obj.toString()).apply()
            System.currentTimeMillis() - at in 0L..CLAIM_TTL_MS
        } catch (_: Exception) {
            false
        }
    }

    fun onPackageInstalled(context: Context, packageName: String, isReplacing: Boolean) {
        val ctx = context.applicationContext
        val hadPending = consumePendingClaim(ctx, packageName)
        if (!isReplacing && (hadPending || PlayStoreManager.isOffered(ctx, packageName))) {
            if (hadPending) {
                PlayStoreManager.claimInstalledByStore(ctx, packageName)
            }
        } else if (isReplacing && PlayStoreManager.isOffered(ctx, packageName)) {
            PlayStoreManager.reconcile(ctx)
        }
        prefs(ctx).edit().putLong(KEY_LAUNCHER_VERSION, System.currentTimeMillis()).apply()
    }
}
