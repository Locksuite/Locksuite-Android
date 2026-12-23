package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraPackage
import com.ejemplo.locksuite.mdm.AuroraStoreCatalog.AuroraVariant
import java.util.Locale

/**
 * Motor puro (sin Android) de la Tienda única de LockSuite (B.134).
 *
 * Unifica en una sola lista:
 *   1. Apps permitidas del catálogo administrado (instalables o a pedido).
 *   2. Todas las apps de usuario instaladas NO bloqueadas + apps de sistema actualizables
 *      seguras ([UPDATABLE_SYSTEM_ALLOWLIST]), excluyendo siempre [PlayStoreCatalog.NEVER_OFFERED],
 *      stubs de Android Auto, WebView/Trichrome y apps bloqueadas/ocultas/suspendidas.
 *
 * Decide por fila el origen óptimo:
 *   - Servidor cacheado (APKPure -> F-Droid -> Aptoide -> Aurora/Play) con instalación silenciosa
 *     cuando hay variante compatible por ABI y firma coincidente.
 *   - Google Play (respaldo con pantalla tapada y aviso de cuenta Google) cuando falta variante,
 *     la firma instalada difiere, o el servidor marcó `play_fallback`.
 *   - "Abrir" + "Sin actualizaciones" cuando no hay versión más nueva disponible.
 */
object UnifiedStoreLogic {

    /**
     * Apps preinstaladas / del sistema seguras para actualizar desde la tienda (incluye Android Auto;
     * excluye explícitamente `com.google.android.gms` — ver incidente Lockfox 15/11/2026).
     */
    val UPDATABLE_SYSTEM_ALLOWLIST: Set<String> = setOf(
        AndroidAutoStubs.PKG_ANDROID_AUTO,
        "com.google.android.inputmethod.latin",
        "com.google.android.apps.messaging",
        "com.google.android.contacts",
        "com.google.android.dialer",
        "com.google.android.calendar",
        "com.google.android.deskclock",
        "com.google.android.calculator",
        "com.google.android.apps.translate",
        "com.google.android.apps.docs",
        "com.google.android.apps.tachyon",
        "com.google.android.apps.adm",
        "com.google.android.tts",
        "com.google.android.marvin.talkback"
    )

    private val SYSTEM_EXCLUDE_PACKAGES: Set<String> = setOf(
        "com.google.android.webview",
        "com.android.webview"
    )

    data class InstalledAppSnapshot(
        val packageName: String,
        val label: String,
        val versionCode: Long,
        val versionName: String,
        val isSystem: Boolean,
        val isUpdatedSystem: Boolean,
        val isBlocked: Boolean,
        val isCritical: Boolean,
        val isStub: Boolean,
        val signerSha256: String?,
        val signerSha256s: Set<String> = emptySet()
    ) {
        fun allSigners(): Set<String> {
            val out = LinkedHashSet<String>(signerSha256s.size + 1)
            for (s in signerSha256s) {
                val n = s.trim().lowercase(Locale.ROOT)
                if (n.length == 64) out.add(n)
            }
            val single = signerSha256?.trim()?.lowercase(Locale.ROOT)
            if (single != null && single.length == 64) out.add(single)
            return out
        }
    }

    enum class Delivery { NONE, SERVER_SILENT, GOOGLE_PLAY }

    enum class RowAction {
        INSTALL_SILENT,
        INSTALL_PLAY,
        UPDATE_SILENT,
        UPDATE_PLAY,
        OPEN_UP_TO_DATE,
        INSTALLING,
        QUEUED,
        REQUEST,
        REQUESTED
    }

    data class StoreRowModel(
        val packageName: String,
        val label: String,
        val installed: Boolean,
        val installedVersionCode: Long,
        val installedVersionName: String,
        val availableVersionCode: Long,
        val availableVersionName: String,
        val sizeBytes: Long,
        val source: String,
        val delivery: Delivery,
        val action: RowAction,
        val access: String,
        val catalogStatus: String,
        val iconUrl: String?,
        val variant: AuroraVariant?,
        val pausedByStore: Boolean,
        val progressPct: Int?,
        val signatureMismatch: Boolean,
        val requiredMinSdk: Int? = null,
        val queuePosition: Int? = null,
        val installingPhase: Boolean = false,
        val userForcedPlay: Boolean = false,
        val userForcedServers: Boolean = false,
        val surgicalActive: Boolean = false,
        val requiresPlayLicense: Boolean = false
    ) {
        val isUpdateAction: Boolean
            get() = action == RowAction.UPDATE_SILENT || action == RowAction.UPDATE_PLAY

        val isInstallAction: Boolean
            get() = action == RowAction.INSTALL_SILENT || action == RowAction.INSTALL_PLAY
    }

    fun isExcludedInstalledApp(snap: InstalledAppSnapshot): Boolean {
        val pkg = snap.packageName
        if (pkg in PlayStoreCatalog.NEVER_OFFERED) return true
        if (pkg in AndroidAutoStubs.PACKAGES) return true
        if (pkg in SYSTEM_EXCLUDE_PACKAGES) return true
        if (pkg.startsWith("com.google.android.trichromelibrary")) return true
        if (snap.isStub || snap.isBlocked) return true
        if (snap.isSystem) {
            if (pkg !in UPDATABLE_SYSTEM_ALLOWLIST) return true
        } else if (snap.isCritical) {
            return true
        }
        return false
    }

    fun sourceDisplayName(source: String): String = when (source.trim().lowercase(Locale.ROOT)) {
        "apkpure" -> "APKPure"
        "fdroid" -> "F-Droid"
        "izzyondroid" -> "IzzyOnDroid"
        "aptoide" -> "Aptoide"
        "aurora" -> "Aurora"
        "play_direct" -> "Google Play"
        "play" -> "Google Play"
        else -> ""
    }

    /**
     * Construye y ordena las filas de la Tienda unificada.
     *
     * @param storeOpen Si false (modo `cerrada`), oculta catálogo de instalación/pedido y deja
     *   solo mantenimiento de apps ya instaladas no bloqueadas.
     */
    fun buildRows(
        storeOpen: Boolean,
        catalogApps: List<PlayStoreCatalog.StoreApp>,
        installedApps: Collection<InstalledAppSnapshot>,
        serverPackages: Map<String, AuroraPackage>,
        deviceAbis: List<String>,
        requestedPackages: Set<String> = emptySet(),
        pausedByStorePackages: Set<String> = emptySet(),
        activeSilentPkg: String? = null,
        activeSilentProgress: Int? = null,
        activePlayPkg: String? = null,
        deviceSdk: Int = Int.MAX_VALUE,
        activeSilentInstalling: Boolean = false,
        queuedPackages: List<String> = emptyList(),
        directPlayStoreMode: Boolean = false,
        playForcedPackages: Set<String> = emptySet(),
        serversForcedPackages: Set<String> = emptySet(),
        activeSurgicalPkg: String? = null,
        activeSurgicalProgress: Int? = null,
        liveFdfeDetails: Map<String, com.ejemplo.locksuite.store.fdfe.FdfeAppDetails> = emptyMap(),
        fdfeDirectEnabled: Boolean = false,
        playAvailable: Boolean = true
    ): List<StoreRowModel> {
        val installedMap = LinkedHashMap<String, InstalledAppSnapshot>()
        for (snap in installedApps) {
            installedMap[snap.packageName] = snap
        }

        val catalogMap = LinkedHashMap<String, PlayStoreCatalog.StoreApp>()
        if (storeOpen) {
            for (app in catalogApps) {
                if (app.status == PlayStoreCatalog.STATUS_BLOCKED) continue
                if (app.packageName in PlayStoreCatalog.NEVER_OFFERED) continue
                if (app.packageName in AndroidAutoStubs.PACKAGES) continue
                catalogMap[app.packageName] = app
            }
        }

        // Conjunto de paquetes elegibles para mostrar
        val orderedPkgs = LinkedHashSet<String>()
        for (app in catalogMap.values) {
            val inst = installedMap[app.packageName]
            if (inst != null && (inst.isBlocked || inst.isStub)) continue
            orderedPkgs.add(app.packageName)
        }
        for (snap in installedApps) {
            if (snap.packageName in orderedPkgs) continue
            if (isExcludedInstalledApp(snap)) continue
            orderedPkgs.add(snap.packageName)
        }

        val out = ArrayList<StoreRowModel>(orderedPkgs.size)
        for (pkg in orderedPkgs) {
            val cat = catalogMap[pkg]
            val inst = installedMap[pkg]
            val isInstalled = inst != null && inst.versionCode > 0L
            val serverPkg = serverPackages[pkg]
            val variant = AuroraStoreCatalog.selectVariant(serverPkg, deviceAbis, deviceSdk)
            val latestVc = AuroraStoreCatalog.effectiveLatestVersionCode(serverPkg, variant, deviceSdk)
            val requiredMinSdk = if (
                variant == null &&
                serverPkg != null &&
                serverPkg.status == AuroraStoreCatalog.STATUS_READY &&
                deviceSdk < Int.MAX_VALUE
            ) {
                AuroraStoreCatalog.lowestRequiredSdkForAbis(serverPkg, deviceAbis)?.takeIf { it > deviceSdk }
            } else {
                null
            }
            val latestVn = when {
                variant != null && variant.versionName.isNotBlank() -> variant.versionName
                serverPkg != null && serverPkg.latestVersionName.isNotBlank() -> serverPkg.latestVersionName
                serverPkg != null && serverPkg.versionName.isNotBlank() -> serverPkg.versionName
                else -> ""
            }

            val pausedByStore = isInstalled && pkg in pausedByStorePackages
            val status = cat?.status ?: if (isInstalled) PlayStoreCatalog.STATUS_ENABLED else PlayStoreCatalog.STATUS_REQUEST
            val label = inst?.label?.takeIf { it.isNotBlank() } ?: cat?.label ?: serverPkg?.title ?: pkg
            val requiresPlayLic = cat?.requiresPlayLicense == true
            val isCustomSelfHosted = serverPkg?.primarySource == "custom" && variant != null
            val fdfeDet = if (!isCustomSelfHosted) liveFdfeDetails[pkg] else null
            val isSurgicalNow = pkg == activeSurgicalPkg
            val isInstallingNow = pkg == activeSilentPkg || pkg == activePlayPkg || isSurgicalNow
            val progressPct = when {
                pkg == activeSilentPkg -> activeSilentProgress
                isSurgicalNow -> activeSurgicalProgress
                else -> null
            }
            val queuedIdx = queuedPackages.indexOf(pkg)
            val installingPhase = (pkg == activeSilentPkg) && activeSilentInstalling
            val forcedPlay = pkg in playForcedPackages && pkg !in serversForcedPackages
            val forcedServers = pkg in serversForcedPackages && pkg !in playForcedPackages
            val usePlayForPkg = !isCustomSelfHosted && (
                (directPlayStoreMode || pkg in playForcedPackages) && pkg !in serversForcedPackages ||
                    (requiresPlayLic && !forcedServers && playAvailable)
                )

            val variantSigners = variant?.allSigners().orEmpty()
            val installedSigners = inst?.allSigners().orEmpty()
            val signatureMismatch = isInstalled &&
                variantSigners.isNotEmpty() &&
                installedSigners.isNotEmpty() &&
                variantSigners.none { it in installedSigners }

            val canUseFdfe = fdfeDirectEnabled && !isCustomSelfHosted && !usePlayForPkg
            val fdfeHasUpdate = canUseFdfe && isInstalled && fdfeDet != null && fdfeDet.versionCode > inst!!.versionCode
            val fdfeUpToDate = canUseFdfe && isInstalled && fdfeDet != null && fdfeDet.versionCode <= inst!!.versionCode

            val hasSilentUpdate = isInstalled &&
                variant != null &&
                variant.versionCode > inst!!.versionCode &&
                !signatureMismatch

            val hasPlayUpdate = isInstalled &&
                !hasSilentUpdate &&
                latestVc > inst!!.versionCode

            val requested = pkg in requestedPackages

            val action: RowAction
            val delivery: Delivery
            val source: String
            var queuePosition: Int? = null
            var effectiveAvailVc = variant?.versionCode ?: latestVc
            var effectiveAvailVn = variant?.versionName?.ifBlank { latestVn } ?: latestVn
            var effectiveSizeBytes = variant?.sizeBytes ?: 0L

            when {
                isInstallingNow -> {
                    action = RowAction.INSTALLING
                    val viaPlay = pkg == activePlayPkg || isSurgicalNow
                    delivery = if (viaPlay) Delivery.GOOGLE_PLAY else Delivery.SERVER_SILENT
                    source = if (viaPlay) "play" else (variant?.source?.ifBlank { serverPkg?.primarySource ?: "" } ?: "")
                }
                queuedIdx >= 0 -> {
                    action = RowAction.QUEUED
                    delivery = Delivery.SERVER_SILENT
                    source = variant?.source?.ifBlank { serverPkg?.primarySource ?: "" } ?: ""
                    queuePosition = queuedIdx + 1
                }
                cat != null && status == PlayStoreCatalog.STATUS_REQUEST && (!isInstalled || pausedByStore) -> {
                    action = if (requested) RowAction.REQUESTED else RowAction.REQUEST
                    delivery = Delivery.NONE
                    source = ""
                }
                isInstalled -> {
                    when {
                        isCustomSelfHosted && hasSilentUpdate -> {
                            action = RowAction.UPDATE_SILENT
                            delivery = Delivery.SERVER_SILENT
                            source = "custom"
                        }
                        usePlayForPkg && (hasSilentUpdate || hasPlayUpdate || (fdfeDet != null && fdfeDet.versionCode > inst!!.versionCode)) -> {
                            action = RowAction.UPDATE_PLAY
                            delivery = Delivery.GOOGLE_PLAY
                            source = "play"
                            if (fdfeDet != null && fdfeDet.versionCode > effectiveAvailVc) {
                                effectiveAvailVc = fdfeDet.versionCode
                                if (fdfeDet.versionName.isNotBlank()) effectiveAvailVn = fdfeDet.versionName
                                if (fdfeDet.downloadSizeBytes > 0L) effectiveSizeBytes = fdfeDet.downloadSizeBytes
                            }
                        }
                        fdfeHasUpdate -> {
                            effectiveAvailVc = fdfeDet!!.versionCode
                            effectiveAvailVn = fdfeDet.versionName.ifBlank { effectiveAvailVn }
                            effectiveSizeBytes = if (fdfeDet.downloadSizeBytes > 0L) fdfeDet.downloadSizeBytes else effectiveSizeBytes
                            if (!fdfeDet.isFree) {
                                action = RowAction.UPDATE_PLAY
                                delivery = Delivery.GOOGLE_PLAY
                                source = "play"
                            } else {
                                action = RowAction.UPDATE_SILENT
                                delivery = Delivery.SERVER_SILENT
                                source = "play_direct"
                            }
                        }
                        fdfeUpToDate && !hasSilentUpdate -> {
                            action = RowAction.OPEN_UP_TO_DATE
                            delivery = Delivery.NONE
                            source = ""
                        }
                        canUseFdfe && hasSilentUpdate -> {
                            action = RowAction.UPDATE_SILENT
                            delivery = Delivery.SERVER_SILENT
                            source = "play_direct"
                        }
                        hasSilentUpdate -> {
                            action = RowAction.UPDATE_SILENT
                            delivery = Delivery.SERVER_SILENT
                            source = variant!!.source.ifBlank { serverPkg?.primarySource ?: "aurora" }
                        }
                        hasPlayUpdate -> {
                            action = RowAction.UPDATE_PLAY
                            delivery = Delivery.GOOGLE_PLAY
                            source = "play"
                        }
                        else -> {
                            action = RowAction.OPEN_UP_TO_DATE
                            delivery = Delivery.NONE
                            source = ""
                        }
                    }
                }
                else -> {
                    // No instalada (solo entra acá si storeOpen == true y es app habilitada del catálogo)
                    when {
                        isCustomSelfHosted -> {
                            action = RowAction.INSTALL_SILENT
                            delivery = Delivery.SERVER_SILENT
                            source = "custom"
                        }
                        usePlayForPkg -> {
                            action = RowAction.INSTALL_PLAY
                            delivery = Delivery.GOOGLE_PLAY
                            source = "play"
                        }
                        canUseFdfe -> {
                            if (fdfeDet != null) {
                                effectiveAvailVc = fdfeDet.versionCode
                                effectiveAvailVn = fdfeDet.versionName.ifBlank { effectiveAvailVn }
                                effectiveSizeBytes = if (fdfeDet.downloadSizeBytes > 0L) fdfeDet.downloadSizeBytes else effectiveSizeBytes
                            }
                            if (fdfeDet != null && !fdfeDet.isFree) {
                                action = RowAction.INSTALL_PLAY
                                delivery = Delivery.GOOGLE_PLAY
                                source = "play"
                            } else {
                                action = RowAction.INSTALL_SILENT
                                delivery = Delivery.SERVER_SILENT
                                source = "play_direct"
                            }
                        }
                        variant != null -> {
                            action = RowAction.INSTALL_SILENT
                            delivery = Delivery.SERVER_SILENT
                            source = variant.source.ifBlank { serverPkg?.primarySource ?: "aurora" }
                        }
                        else -> {
                            action = RowAction.INSTALL_PLAY
                            delivery = Delivery.GOOGLE_PLAY
                            source = "play"
                        }
                    }
                }
            }

            out.add(
                StoreRowModel(
                    packageName = pkg,
                    label = label,
                    installed = isInstalled,
                    installedVersionCode = inst?.versionCode ?: -1L,
                    installedVersionName = inst?.versionName ?: "",
                    availableVersionCode = effectiveAvailVc,
                    availableVersionName = effectiveAvailVn,
                    sizeBytes = effectiveSizeBytes,
                    source = source,
                    delivery = delivery,
                    action = action,
                    access = cat?.access ?: PlayStoreCatalog.ACCESS_FULL,
                    catalogStatus = status,
                    iconUrl = cat?.iconUrl,
                    variant = variant,
                    pausedByStore = pausedByStore,
                    progressPct = progressPct,
                    signatureMismatch = signatureMismatch,
                    requiredMinSdk = requiredMinSdk,
                    queuePosition = queuePosition,
                    installingPhase = installingPhase,
                    userForcedPlay = forcedPlay,
                    userForcedServers = forcedServers,
                    surgicalActive = isSurgicalNow,
                    requiresPlayLicense = requiresPlayLic
                )
            )
        }

        return out.sortedWith(
            compareBy<StoreRowModel>(
                { sortBucket(it.action) },
                { it.label.lowercase(Locale.ROOT) },
                { it.packageName }
            )
        )
    }

    private fun sortBucket(action: RowAction): Int = when (action) {
        RowAction.UPDATE_SILENT, RowAction.UPDATE_PLAY, RowAction.INSTALLING, RowAction.QUEUED -> 0
        RowAction.INSTALL_SILENT, RowAction.INSTALL_PLAY -> 1
        RowAction.REQUEST, RowAction.REQUESTED -> 2
        RowAction.OPEN_UP_TO_DATE -> 3
    }

    fun silentUpdatableRows(rows: List<StoreRowModel>): List<StoreRowModel> =
        rows.filter { it.action == RowAction.UPDATE_SILENT && (it.variant != null || it.source == "play_direct") }

    fun totalSilentUpdateBytes(rows: List<StoreRowModel>): Long =
        silentUpdatableRows(rows).sumOf { it.sizeBytes.coerceAtLeast(0L) }

    fun missingServerPackages(
        rows: List<StoreRowModel>,
        serverPackages: Map<String, AuroraPackage>,
        deviceAbis: List<String>,
        deviceSdk: Int,
        maxCount: Int = 8
    ): List<String> {
        if (maxCount <= 0) return emptyList()
        val out = ArrayList<String>(maxCount)
        for (row in rows) {
            if (!row.installed) continue
            val pkg = row.packageName
            if (pkg in PlayStoreCatalog.NEVER_OFFERED || pkg in AndroidAutoStubs.PACKAGES) continue
            if (row.requiredMinSdk != null) continue
            val sp = serverPackages[pkg]
            val needsSync = when {
                sp == null -> true
                sp.primarySource == "custom" -> false
                sp.status == "error" || sp.status == "play_fallback" -> false
                AuroraStoreCatalog.selectVariant(sp, deviceAbis, deviceSdk) == null -> {
                    val reqSdk = AuroraStoreCatalog.lowestRequiredSdkForAbis(sp, deviceAbis)
                    reqSdk == null || reqSdk <= deviceSdk
                }
                else -> false
            }
            if (needsSync) {
                out.add(pkg)
                if (out.size >= maxCount) break
            }
        }
        return out
    }
}
