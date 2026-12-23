package com.ejemplo.locksuite.mdm

import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.Delivery
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.InstalledAppSnapshot
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.RowAction
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedStoreLogicTest {

    private val goodSha = "a".repeat(64)
    private val signer1 = "1".repeat(64)
    private val signer2 = "2".repeat(64)

    private fun variant(vc: Long, source: String = "apkpure", signer: String? = signer1) =
        AuroraStoreCatalog.AuroraVariant(
            key = "universal",
            apkUrl = AuroraStoreCatalog.ALLOWED_APK_PREFIX + "aurora/test/${vc}_universal.apk",
            sha256 = goodSha,
            sizeBytes = 12_000_000L,
            versionCode = vc,
            versionName = "v$vc",
            splitCount = 0,
            bundleFormat = "apk",
            abis = listOf("arm64-v8a", "armeabi-v7a"),
            source = source,
            signerSha256 = signer
        )

    private fun serverPkg(
        pkg: String,
        vc: Long,
        source: String = "apkpure",
        signer: String? = signer1,
        withVariant: Boolean = true
    ) = AuroraStoreCatalog.AuroraPackage(
        packageName = pkg,
        title = pkg,
        versionCode = vc,
        versionName = "v$vc",
        status = if (withVariant) AuroraStoreCatalog.STATUS_READY else "play_fallback",
        error = null,
        updatedAt = 1L,
        hasObb = false,
        variants = if (withVariant) mapOf("universal" to variant(vc, source, signer)) else emptyMap(),
        primarySource = source,
        latestVersionCode = vc,
        latestVersionName = "v$vc"
    )

    private fun inst(
        pkg: String,
        label: String,
        vc: Long,
        isSystem: Boolean = false,
        isBlocked: Boolean = false,
        isCritical: Boolean = false,
        isStub: Boolean = false,
        signer: String? = signer1
    ) = InstalledAppSnapshot(
        packageName = pkg,
        label = label,
        versionCode = vc,
        versionName = "1.0",
        isSystem = isSystem,
        isUpdatedSystem = false,
        isBlocked = isBlocked,
        isCritical = isCritical,
        isStub = isStub,
        signerSha256 = signer
    )

    @Test
    fun buildRows_unifiesCatalogAndUpdatableAppsAndExcludesBlockedSystemGms() {
        val catalog = listOf(
            PlayStoreCatalog.StoreApp("com.waze", "Waze", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED),
            PlayStoreCatalog.StoreApp("com.request.app", "RequestApp", 1, PlayStoreCatalog.ACCESS_NO_WEB, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_REQUEST),
            PlayStoreCatalog.StoreApp("com.playonly.app", "PlayOnlyApp", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED)
        )
        val installed = listOf(
            // User app with silent update
            inst("com.whatsapp", "WhatsApp", vc = 100L),
            // User app already up to date -> OPEN + "Sin actualizaciones"
            inst("com.mercadopago.wallet", "Mercado Pago", vc = 200L),
            // Safe updatable system app (Android Auto) with update
            inst("com.google.android.projection.gearhead", "Android Auto", vc = 10L, isSystem = true),
            // Play Services -> MUST NEVER appear
            inst("com.google.android.gms", "Google Play Services", vc = 500L, isSystem = true, isCritical = true),
            // Blocked user app -> MUST NEVER appear
            inst("com.blocked.app", "Blocked", vc = 100L, isBlocked = true),
            // Non-updatable random system app -> MUST NEVER appear
            inst("com.android.bluetooth", "Bluetooth", vc = 1L, isSystem = true),
            // AA stub -> MUST NEVER appear
            inst("com.google.android.apps.maps", "Maps", vc = 2100000000L, isStub = true)
        )
        val server = mapOf(
            "com.waze" to serverPkg("com.waze", 500L, source = "apkpure"),
            "com.whatsapp" to serverPkg("com.whatsapp", 300L, source = "apkpure"),
            "com.mercadopago.wallet" to serverPkg("com.mercadopago.wallet", 200L, source = "apkpure"),
            "com.google.android.projection.gearhead" to serverPkg("com.google.android.projection.gearhead", 50L, source = "aurora")
        )

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = catalog,
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a", "armeabi-v7a")
        )

        val byPkg = rows.associateBy { it.packageName }
        assertNull(byPkg["com.google.android.gms"])
        assertNull(byPkg["com.blocked.app"])
        assertNull(byPkg["com.android.bluetooth"])
        assertNull(byPkg["com.google.android.apps.maps"])

        assertEquals(RowAction.UPDATE_SILENT, byPkg["com.google.android.projection.gearhead"]!!.action)
        assertEquals("aurora", byPkg["com.google.android.projection.gearhead"]!!.source)
        assertEquals(RowAction.UPDATE_SILENT, byPkg["com.whatsapp"]!!.action)
        assertEquals(RowAction.INSTALL_SILENT, byPkg["com.waze"]!!.action)
        assertEquals(RowAction.INSTALL_PLAY, byPkg["com.playonly.app"]!!.action)
        assertEquals(Delivery.GOOGLE_PLAY, byPkg["com.playonly.app"]!!.delivery)
        assertEquals(RowAction.REQUEST, byPkg["com.request.app"]!!.action)
        assertEquals(RowAction.OPEN_UP_TO_DATE, byPkg["com.mercadopago.wallet"]!!.action)

        // Order check: updates come before installs, which come before requests, which come before OPEN
        val idxUpdate = rows.indexOfFirst { it.packageName == "com.whatsapp" }
        val idxInstall = rows.indexOfFirst { it.packageName == "com.waze" }
        val idxReq = rows.indexOfFirst { it.packageName == "com.request.app" }
        val idxOpen = rows.indexOfFirst { it.packageName == "com.mercadopago.wallet" }
        assertTrue(idxUpdate < idxInstall && idxInstall < idxReq && idxReq < idxOpen)
    }

    @Test
    fun buildRows_routesSignatureMismatchToPlayStoreFallback() {
        val installed = listOf(inst("com.example.app", "Example", vc = 100L, signer = signer1))
        val server = mapOf("com.example.app" to serverPkg("com.example.app", 200L, source = "fdroid", signer = signer2))

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = emptyList(),
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a")
        )

        val row = rows.single()
        assertEquals(RowAction.UPDATE_PLAY, row.action)
        assertEquals(Delivery.GOOGLE_PLAY, row.delivery)
        assertTrue(row.signatureMismatch)
    }

    @Test
    fun buildRows_matchesApkV31RotatedSignerViaSignerSha256s() {
        val oldKey = "f".repeat(64)
        val rotatedKey = "7".repeat(64)
        val calendarVariant = AuroraStoreCatalog.AuroraVariant(
            key = "armeabi_v7a",
            apkUrl = AuroraStoreCatalog.ALLOWED_APK_PREFIX + "aurora/cal/2018388406_armeabi_v7a.apks",
            sha256 = goodSha,
            sizeBytes = 25_000_000L,
            versionCode = 2018388406L,
            versionName = "2026.45.1",
            splitCount = 2,
            bundleFormat = "apks",
            abis = listOf("armeabi-v7a"),
            source = "apkpure",
            signerSha256 = rotatedKey,
            minSdk = 26,
            signerSha256s = setOf(rotatedKey, oldKey)
        )
        val calPkg = AuroraStoreCatalog.AuroraPackage(
            packageName = "com.google.android.calendar",
            title = "Calendario",
            versionCode = 2018388406L,
            versionName = "2026.45.1",
            status = AuroraStoreCatalog.STATUS_READY,
            error = null,
            updatedAt = 1L,
            hasObb = false,
            variants = mapOf("armeabi_v7a" to calendarVariant),
            primarySource = "apkpure",
            latestVersionCode = 2018388406L,
            latestVersionName = "2026.45.1"
        )
        // En Android 11 (API 30), PackageManager reporta oldKey (v2/v3) mientras el server incluye ambos en signerSha256s
        val installedApi30 = inst("com.google.android.calendar", "Calendario", vc = 2018364841L, isSystem = true, signer = oldKey)
        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = emptyList(),
            installedApps = listOf(installedApi30),
            serverPackages = mapOf("com.google.android.calendar" to calPkg),
            deviceAbis = listOf("armeabi-v7a", "armeabi"),
            deviceSdk = 30
        )
        val row = rows.single()
        assertEquals(RowAction.UPDATE_SILENT, row.action)
        assertEquals(Delivery.SERVER_SILENT, row.delivery)
        assertFalse(row.signatureMismatch)
        assertEquals("apkpure", row.source)
    }

    @Test
    fun buildRows_whenStoreClosed_showsOnlyInstalledNonBlockedAppsAndNoCatalogInstalls() {
        val catalog = listOf(
            PlayStoreCatalog.StoreApp("com.waze", "Waze", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED)
        )
        val installed = listOf(inst("com.whatsapp", "WhatsApp", vc = 100L))
        val server = mapOf("com.whatsapp" to serverPkg("com.whatsapp", 200L))

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = false,
            catalogApps = catalog,
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a")
        )

        assertEquals(1, rows.size)
        assertEquals("com.whatsapp", rows[0].packageName)
        assertEquals(RowAction.UPDATE_SILENT, rows[0].action)
    }

    @Test
    fun syncDue_respects6HoursInterval() {
        val h6 = 6L * 60L * 60L * 1000L
        assertTrue(FirebaseDeviceSync.isStoreBgSyncDue(0L, 1_000_000L))
        assertFalse(FirebaseDeviceSync.isStoreBgSyncDue(1_000_000L, 1_000_000L + h6 - 1L))
        assertTrue(FirebaseDeviceSync.isStoreBgSyncDue(1_000_000L, 1_000_000L + h6))
    }

    @Test
    fun buildRows_preventsApi32FalsePlayUpdateOnApi30AndRoutesMultiSdkSilently() {
        val v29 = AuroraStoreCatalog.AuroraVariant(
            key = "arm64_v8a",
            apkUrl = AuroraStoreCatalog.ALLOWED_APK_PREFIX + "aurora/gboard/176071766.apks",
            sha256 = goodSha,
            sizeBytes = 40_000_000L,
            versionCode = 176071766L,
            versionName = "17.6",
            splitCount = 2,
            bundleFormat = "apks",
            abis = listOf("arm64-v8a"),
            source = "aurora",
            signerSha256 = signer1,
            minSdk = 29
        )
        val v32 = AuroraStoreCatalog.AuroraVariant(
            key = "arm64_v8a_sdk32",
            apkUrl = AuroraStoreCatalog.ALLOWED_APK_PREFIX + "aurora/gboard/176072158.apks",
            sha256 = goodSha,
            sizeBytes = 42_000_000L,
            versionCode = 176072158L,
            versionName = "17.7",
            splitCount = 2,
            bundleFormat = "apks",
            abis = listOf("arm64-v8a"),
            source = "aurora",
            signerSha256 = signer1,
            minSdk = 32
        )
        val gboardPkg = AuroraStoreCatalog.AuroraPackage(
            packageName = "com.google.android.inputmethod.latin",
            title = "Gboard",
            versionCode = 176072158L,
            versionName = "17.7",
            status = AuroraStoreCatalog.STATUS_READY,
            error = null,
            updatedAt = 1L,
            hasObb = false,
            variants = mapOf("arm64_v8a" to v29, "arm64_v8a_sdk32" to v32),
            primarySource = "aurora",
            latestVersionCode = 176072158L,
            latestVersionName = "17.7"
        )
        val installedGboard = inst("com.google.android.inputmethod.latin", "Gboard", vc = 176071766L)
        val server = mapOf("com.google.android.inputmethod.latin" to gboardPkg)

        // API 30 ya tiene 176071766 (máxima compatible): debe mostrar OPEN_UP_TO_DATE, NO UPDATE_PLAY
        val api30Rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = emptyList(),
            installedApps = listOf(installedGboard),
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            deviceSdk = 30
        )
        assertEquals(RowAction.OPEN_UP_TO_DATE, api30Rows.single().action)
        assertNull(api30Rows.single().requiredMinSdk)

        // API 33 debe recibir UPDATE_SILENT con variante sdk32 (176072158)
        val api33Rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = emptyList(),
            installedApps = listOf(installedGboard),
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            deviceSdk = 33
        )
        assertEquals(RowAction.UPDATE_SILENT, api33Rows.single().action)
        assertEquals(176072158L, api33Rows.single().availableVersionCode)

        // API 28 sin variante compatible debe informar requiredMinSdk = 29 en lugar de mandar a Play sin aviso
        val api28Rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = listOf(
                PlayStoreCatalog.StoreApp("com.google.android.inputmethod.latin", "Gboard", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED)
            ),
            installedApps = emptyList(),
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            deviceSdk = 28
        )
        assertEquals(29, api28Rows.single().requiredMinSdk)
    }

    @Test
    fun buildRows_supportsQueuedOrderInstallingPhaseAndTotalBytes() {
        val catalog = listOf(
            PlayStoreCatalog.StoreApp("com.waze", "Waze", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED)
        )
        val installed = listOf(
            inst("com.whatsapp", "WhatsApp", vc = 100L),
            inst("com.app.b", "App B", vc = 10L),
            inst("com.app.c", "App C", vc = 10L)
        )
        val server = mapOf(
            "com.waze" to serverPkg("com.waze", 500L),
            "com.whatsapp" to serverPkg("com.whatsapp", 300L),
            "com.app.b" to serverPkg("com.app.b", 20L),
            "com.app.c" to serverPkg("com.app.c", 20L)
        )

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = catalog,
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            activeSilentPkg = "com.whatsapp",
            activeSilentProgress = 65,
            activeSilentInstalling = true,
            queuedPackages = listOf("com.waze", "com.app.b")
        ).associateBy { it.packageName }

        assertEquals(RowAction.INSTALLING, rows["com.whatsapp"]!!.action)
        assertTrue(rows["com.whatsapp"]!!.installingPhase)
        assertEquals(RowAction.QUEUED, rows["com.waze"]!!.action)
        assertEquals(1, rows["com.waze"]!!.queuePosition)
        assertEquals(RowAction.QUEUED, rows["com.app.b"]!!.action)
        assertEquals(2, rows["com.app.b"]!!.queuePosition)
        assertEquals(RowAction.UPDATE_SILENT, rows["com.app.c"]!!.action)
        assertEquals(12_000_000L, UnifiedStoreLogic.totalSilentUpdateBytes(rows.values.toList()))
    }

    @Test
    fun missingServerPackages_filtersReadyErrorsStubsAndRespectsMaxCount() {
        val installed = listOf(
            inst("com.ready.app", "Ready", vc = 10L),
            inst("com.error.app", "ErrorApp", vc = 10L),
            inst("com.miss.one", "Miss 1", vc = 10L),
            inst("com.miss.two", "Miss 2", vc = 10L),
            inst("com.miss.three", "Miss 3", vc = 10L)
        )
        val server = mapOf(
            "com.ready.app" to serverPkg("com.ready.app", 10L),
            "com.error.app" to serverPkg("com.error.app", 10L, withVariant = false)
        )
        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = emptyList(),
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            deviceSdk = 30
        )

        val missing = UnifiedStoreLogic.missingServerPackages(
            rows = rows,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            deviceSdk = 30,
            maxCount = 2
        )
        assertEquals(2, missing.size)
        assertFalse("com.ready.app" in missing)
        assertFalse("com.error.app" in missing)
        assertTrue(missing.all { it.startsWith("com.miss.") })
    }

    @Test
    fun buildRows_whenDirectPlayStoreMode_routesInstallsAndUpdatesToGooglePlay() {
        val catalog = listOf(
            PlayStoreCatalog.StoreApp("com.waze", "Waze", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED),
            PlayStoreCatalog.StoreApp("com.request.app", "RequestApp", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_REQUEST)
        )
        val installed = listOf(
            inst("com.whatsapp", "WhatsApp", vc = 100L),
            inst("com.uptodate", "UpToDate", vc = 200L)
        )
        val server = mapOf(
            "com.waze" to serverPkg("com.waze", 500L, source = "apkpure"),
            "com.whatsapp" to serverPkg("com.whatsapp", 300L, source = "apkpure"),
            "com.uptodate" to serverPkg("com.uptodate", 200L, source = "apkpure")
        )

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = catalog,
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            directPlayStoreMode = true
        ).associateBy { it.packageName }

        assertEquals(RowAction.INSTALL_PLAY, rows["com.waze"]!!.action)
        assertEquals(Delivery.GOOGLE_PLAY, rows["com.waze"]!!.delivery)
        assertEquals("play", rows["com.waze"]!!.source)

        assertEquals(RowAction.UPDATE_PLAY, rows["com.whatsapp"]!!.action)
        assertEquals(Delivery.GOOGLE_PLAY, rows["com.whatsapp"]!!.delivery)
        assertEquals("play", rows["com.whatsapp"]!!.source)

        assertEquals(RowAction.OPEN_UP_TO_DATE, rows["com.uptodate"]!!.action)
        assertEquals(RowAction.REQUEST, rows["com.request.app"]!!.action)
    }

    @Test
    fun perAppSourceOverridesAndSurgicalProgressWork() {
        val catalog = listOf(
            PlayStoreCatalog.StoreApp("com.waze", "Waze", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED),
            PlayStoreCatalog.StoreApp("com.whatsapp", "WhatsApp", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED),
            PlayStoreCatalog.StoreApp("com.signal", "Signal", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED)
        )
        val installed = listOf(
            inst("com.whatsapp", "WhatsApp", vc = 100L),
            inst("com.signal", "Signal", vc = 100L)
        )
        val server = mapOf(
            "com.waze" to serverPkg("com.waze", 200L, source = "apkpure"),
            "com.whatsapp" to serverPkg("com.whatsapp", 200L, source = "apkpure"),
            "com.signal" to serverPkg("com.signal", 200L, source = "apkpure")
        )

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = catalog,
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            playForcedPackages = setOf("com.waze"),
            serversForcedPackages = setOf("com.whatsapp"),
            activeSurgicalPkg = "com.signal",
            activeSurgicalProgress = 42
        ).associateBy { it.packageName }

        // com.waze forced to Google Play surgical even though server variant exists
        assertEquals(RowAction.INSTALL_PLAY, rows["com.waze"]!!.action)
        assertEquals(Delivery.GOOGLE_PLAY, rows["com.waze"]!!.delivery)
        assertTrue(rows["com.waze"]!!.userForcedPlay)
        assertFalse(rows["com.waze"]!!.userForcedServers)

        // com.whatsapp forced to Servers
        assertEquals(RowAction.UPDATE_SILENT, rows["com.whatsapp"]!!.action)
        assertEquals(Delivery.SERVER_SILENT, rows["com.whatsapp"]!!.delivery)
        assertTrue(rows["com.whatsapp"]!!.userForcedServers)
        assertFalse(rows["com.whatsapp"]!!.userForcedPlay)

        // com.signal active in background surgical handoff with 42% progress
        assertEquals(RowAction.INSTALLING, rows["com.signal"]!!.action)
        assertEquals(Delivery.GOOGLE_PLAY, rows["com.signal"]!!.delivery)
        assertEquals(42, rows["com.signal"]!!.progressPct)
        assertTrue(rows["com.signal"]!!.surgicalActive)
    }

    @Test
    fun caminoA_fdfeDirect_routesFreeCustomPaidAndPairIpProperly() {
        val catalog = listOf(
            PlayStoreCatalog.StoreApp("com.new.app", "NewApp", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED),
            PlayStoreCatalog.StoreApp("com.pairip.app", "PairIpApp", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED, requiresPlayLicense = true),
            PlayStoreCatalog.StoreApp("com.locksuite.maps", "LS Maps", 1, PlayStoreCatalog.ACCESS_FULL, emptyList(), emptyList(), null, false, PlayStoreCatalog.STATUS_ENABLED)
        )
        val installed = listOf(
            inst("com.whatsapp", "WhatsApp", vc = 100L),
            inst("com.uptodate", "UpToDate", vc = 500L)
        )
        val server = mapOf(
            "com.locksuite.maps" to serverPkg("com.locksuite.maps", 10L, source = "custom")
        )
        val liveFdfe = mapOf(
            "com.new.app" to com.ejemplo.locksuite.store.fdfe.FdfeAppDetails("com.new.app", "NewApp", 50L, "1.5", 10_000_000L, isFree = true),
            "com.whatsapp" to com.ejemplo.locksuite.store.fdfe.FdfeAppDetails("com.whatsapp", "WhatsApp", 200L, "2.0", 40_000_000L, isFree = true),
            "com.uptodate" to com.ejemplo.locksuite.store.fdfe.FdfeAppDetails("com.uptodate", "UpToDate", 500L, "5.0", 5_000_000L, isFree = true)
        )

        val rows = UnifiedStoreLogic.buildRows(
            storeOpen = true,
            catalogApps = catalog,
            installedApps = installed,
            serverPackages = server,
            deviceAbis = listOf("arm64-v8a"),
            liveFdfeDetails = liveFdfe,
            fdfeDirectEnabled = true,
            playAvailable = true
        ).associateBy { it.packageName }

        assertEquals(RowAction.INSTALL_SILENT, rows["com.new.app"]!!.action)
        assertEquals("play_direct", rows["com.new.app"]!!.source)
        assertEquals(RowAction.UPDATE_SILENT, rows["com.whatsapp"]!!.action)
        assertEquals("play_direct", rows["com.whatsapp"]!!.source)
        assertEquals(200L, rows["com.whatsapp"]!!.availableVersionCode)
        assertEquals(RowAction.OPEN_UP_TO_DATE, rows["com.uptodate"]!!.action)
        assertEquals(RowAction.INSTALL_PLAY, rows["com.pairip.app"]!!.action)
        assertTrue(rows["com.pairip.app"]!!.requiresPlayLicense)
        assertEquals(RowAction.INSTALL_SILENT, rows["com.locksuite.maps"]!!.action)
        assertEquals("custom", rows["com.locksuite.maps"]!!.source)
    }
}
