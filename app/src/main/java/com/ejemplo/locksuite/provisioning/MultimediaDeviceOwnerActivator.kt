package com.ejemplo.locksuite.provisioning

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.ejemplo.locksuite.diag.DiagLog
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.provisioning.adb.AccountAuthenticatorGateScript
import com.ejemplo.locksuite.provisioning.adb.ClassicAdbChannelOpener
import com.ejemplo.locksuite.provisioning.adb.LocalAdbClient
import com.ejemplo.locksuite.provisioning.adb.SetupStateBypassScript
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object MultimediaDeviceOwnerActivator {
    private const val TAG = "WirelessAdb"
    private const val PREFS_NAME = "locksuite_multimedia_provisioning"
    private const val KEY_PENDING_RESTORE = "pending_restore_packages"
    private const val SETUP_HELPER_ASSET = "setup-helper.dex"

    /**
     * Pausar y reactivar las cuentas son varias órdenes por app: en una multimedia lenta con muchas
     * cuentas pasa de los 25 s, y cortarlo por la mitad deja las cuentas en pausa.
     */
    private const val ROOT_ACTIVATION_TIMEOUT_MS = 120_000L

    sealed class Outcome {
        data class Activated(
            val channel: String,
            val temporarilyDisabledPackages: List<String>,
            val failedToReenablePackages: List<String>
        ) : Outcome()

        data class Failed(
            val reason: String,
            val technicalDetail: String = "",
            val failedToReenablePackages: List<String> = emptyList()
        ) : Outcome()
    }

    sealed class PrivilegedGrantOutcome {
        data object Granted : PrivilegedGrantOutcome()
        data class Failed(
            val reason: String,
            val technicalDetail: String = ""
        ) : PrivilegedGrantOutcome()
    }

    fun getPendingRestorePackages(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_PENDING_RESTORE, emptySet()) ?: emptySet()
    }

    private fun savePendingRestorePackages(context: Context, packages: Collection<String>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (packages.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_RESTORE).apply()
        } else {
            prefs.edit().putStringSet(KEY_PENDING_RESTORE, packages.toSet()).apply()
        }
    }

    private fun hasDeviceAdminFeature(context: Context): Boolean {
        return try {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_DEVICE_ADMIN)
        } catch (_: Exception) {
            true
        }
    }

    private fun loadSetupHelperDexBytes(context: Context): ByteArray? {
        return try {
            context.assets.open(SETUP_HELPER_ASSET).use { it.readBytes() }.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            DiagLog.w(TAG, "No se pudo leer asset $SETUP_HELPER_ASSET: ${e.message}")
            null
        }
    }

    suspend fun activate(
        context: Context,
        preferredAdbPort: Int? = null,
        onAdbAuthPrompt: (() -> Unit)? = null
    ): Outcome = withContext(Dispatchers.IO) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val pkg = context.packageName
        val adminComponent = ComponentName(context, DeviceAdminReceiver::class.java).flattenToString()

        if (dpm.isDeviceOwnerApp(pkg)) {
            applyDefaultPostActivationProtection(context)
            return@withContext Outcome.Activated(
                channel = "Ya activo",
                temporarilyDisabledPackages = emptyList(),
                failedToReenablePackages = emptyList()
            )
        }

        val appCtx = context.applicationContext
        if (!hasDeviceAdminFeature(appCtx)) {
            return@withContext Outcome.Failed(
                reason = "Este firmware (p. ej. Android Go recortado) no declara soporte de administración de dispositivos (FEATURE_DEVICE_ADMIN).",
                technicalDetail = "PackageManager.hasSystemFeature(FEATURE_DEVICE_ADMIN) == false"
            )
        }

        val probe = LocalProvisioningProbe.run(appCtx)
        var portForCleanup: Int? = preferredAdbPort
            ?: probe.adbOpenPort
            ?: probe.adbConfiguredPort
        var level3Started = false
        var restorationDone = false

        /** Falla contada en pantalla, después de reactivar las cuentas si habían quedado en pausa. */
        suspend fun failedAfterRestoring(reason: String, e: Exception, port: Int?): Outcome.Failed {
            val stillPending = if (level3Started) {
                try {
                    restoreAccounts(appCtx, port)
                } catch (_: Exception) {
                    getPendingRestorePackages(appCtx).toList()
                }
            } else {
                getPendingRestorePackages(appCtx).toList()
            }
            restorationDone = true
            return Outcome.Failed(
                reason = reason,
                technicalDetail = e.message ?: e.javaClass.simpleName,
                failedToReenablePackages = stillPending
            )
        }

        try {
            // 1. Intentar por Root (su) si está disponible
            if (probe.rootAvailable) {
                try {
                    return@withContext runThreeLevelCascade(
                        appCtx = appCtx,
                        pkg = pkg,
                        adminComponent = adminComponent,
                        dpm = dpm,
                        channelBase = "Root (su)",
                        portForCleanup = portForCleanup,
                        preferRoot = true,
                        useTlsShutdown = false,
                        tlsHostForCleanup = null,
                        execShell = { cmd ->
                            runRootShell(cmd, ROOT_ACTIVATION_TIMEOUT_MS)
                                ?: throw IllegalStateException("su no respondió a tiempo")
                        },
                        onLevel3Started = { level3Started = true },
                        onRestorationDone = { restorationDone = true }
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Sin esto la falla se escapaba y el cartel quedaba en «Activando…» para
                    // siempre, sin botón para cerrarlo (30/12/2026, B.173).
                    DiagLog.w(TAG, "Activación por Root falló: ${e.message}", e)
                    return@withContext failedAfterRestoring(
                        reason = "El acceso Root no respondió. Volvé a intentarlo.",
                        e = e,
                        port = portForCleanup
                    )
                }
            }

            // 2. Intentar por ADB Local (127.0.0.1:puerto)
            val port = preferredAdbPort
                ?: probe.adbOpenPort
                ?: probe.adbConfiguredPort
                ?: ClassicAdbChannelOpener.DEFAULT_PORT
            portForCleanup = port

            if (!ClassicAdbChannelOpener.isLocalPortOpen(port, 500)) {
                return@withContext Outcome.Failed(
                    reason = "El puerto ADB local ($port) todavía no está abierto en el dispositivo.",
                    technicalDetail = "Active la Depuración por USB / ADB inalámbrico o use el emparejamiento inalámbrico."
                )
            }

            try {
                return@withContext LocalAdbClient(appCtx, "127.0.0.1", port).withSession(
                    listener = { onAdbAuthPrompt?.invoke() }
                ) { session ->
                    runThreeLevelCascade(
                        appCtx = appCtx,
                        pkg = pkg,
                        adminComponent = adminComponent,
                        dpm = dpm,
                        channelBase = "ADB Local (127.0.0.1:$port)",
                        portForCleanup = port,
                        preferRoot = false,
                        useTlsShutdown = false,
                        tlsHostForCleanup = null,
                        execShell = { cmd -> session.run(cmd) },
                        onLevel3Started = { level3Started = true },
                        onRestorationDone = { restorationDone = true }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext failedAfterRestoring(
                    reason = "No se pudo conectar al canal ADB local en el puerto $port.",
                    e = e,
                    port = port
                )
            }
        } finally {
            if (level3Started && !restorationDone) {
                withContext(NonCancellable) {
                    try {
                        restoreAccounts(appCtx, portForCleanup)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    /**
     * Activa Device Owner sin PC ni root usando el canal TLS 1.3 de Depuración inalámbrica
     * (`_adb-tls-connect._tcp`) previamente emparejado, aplicando la cascada segura de 3 niveles:
     * 1) `dpm set-device-owner` directo (sin tocar apps).
     * 2) Bypass atómico `Setup-State` (`forceUpdateUserSetupComplete`, Android 12–17, sin tocar apps).
     * 3) Pausa temporal de autenticadores (`pm disable-user`, solo si NO tiene `CVE-2025-48633`).
     */
    suspend fun activateOverTls(
        context: Context,
        host: String,
        connectPort: Int
    ): Outcome = withContext(Dispatchers.IO) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val pkg = context.packageName
        val adminComponent = ComponentName(context, DeviceAdminReceiver::class.java).flattenToString()
        val appCtx = context.applicationContext

        if (dpm.isDeviceOwnerApp(pkg)) {
            applyDefaultPostActivationProtection(appCtx)
            return@withContext Outcome.Activated(
                channel = "Ya activo",
                temporarilyDisabledPackages = emptyList(),
                failedToReenablePackages = emptyList()
            )
        }

        if (!hasDeviceAdminFeature(appCtx)) {
            return@withContext Outcome.Failed(
                reason = "Este firmware (p. ej. Android Go recortado) no declara soporte de administración de dispositivos (FEATURE_DEVICE_ADMIN).",
                technicalDetail = "PackageManager.hasSystemFeature(FEATURE_DEVICE_ADMIN) == false"
            )
        }

        var level3Started = false
        var restorationDone = false

        try {
            return@withContext withTlsSessionFallback(appCtx, candidateLocalHosts(host), connectPort) { usedHost, session ->
                runThreeLevelCascade(
                    appCtx = appCtx,
                    pkg = pkg,
                    adminComponent = adminComponent,
                    dpm = dpm,
                    channelBase = "ADB inalámbrico TLS ($usedHost:$connectPort)",
                    portForCleanup = connectPort,
                    preferRoot = false,
                    useTlsShutdown = true,
                    tlsHostForCleanup = usedHost,
                    execShell = { cmd -> session.run(cmd) },
                    onLevel3Started = { level3Started = true },
                    onRestorationDone = { restorationDone = true }
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagLog.w(TAG, "activateOverTls fallo ($host:$connectPort): ${e.message}", e)
            val pendingAfterFail = if (level3Started) {
                try {
                    restoreAccounts(
                        context = appCtx,
                        preferredAdbPort = connectPort,
                        preferredAdbHost = host,
                        preferTls = true
                    )
                } catch (_: Exception) {
                    getPendingRestorePackages(appCtx).toList()
                }
            } else {
                getPendingRestorePackages(appCtx).toList()
            }
            restorationDone = true
            Outcome.Failed(
                reason = "No se pudo conectar por TLS al canal ADB inalámbrico (puerto $connectPort).",
                technicalDetail = e.message ?: e.javaClass.simpleName,
                failedToReenablePackages = pendingAfterFail
            )
        } finally {
            if (level3Started && !restorationDone) {
                withContext(NonCancellable) {
                    try {
                        restoreAccounts(
                            context = appCtx,
                            preferredAdbPort = connectPort,
                            preferredAdbHost = host,
                            preferTls = true
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private suspend fun runThreeLevelCascade(
        appCtx: Context,
        pkg: String,
        adminComponent: String,
        dpm: DevicePolicyManager,
        channelBase: String,
        portForCleanup: Int?,
        preferRoot: Boolean,
        useTlsShutdown: Boolean,
        tlsHostForCleanup: String?,
        execShell: (String) -> String,
        onLevel3Started: () -> Unit,
        onRestorationDone: () -> Unit
    ): Outcome {
        // --- NIVEL 1: Intento directo sin deshabilitar nada ---
        val directScript = AccountAuthenticatorGateScript.buildDirectDpmAttempt(pkg, adminComponent)
        val directRaw = execShell(directScript)
        val directParsed = AccountAuthenticatorGateScript.parse(directRaw)
        val directKind = SetupStateBypassScript.classifyDpmError(directParsed.dpmOutput)
        DiagLog.i(TAG, "Nivel 1 ($channelBase): rc=${directParsed.dpmExitCode} kind=$directKind")

        if (directParsed.multiUserCount != null && directParsed.multiUserCount > 1) {
            onRestorationDone()
            return Outcome.Failed(
                reason = "Hay múltiples usuarios o perfiles en el equipo (${directParsed.multiUserCount}). Elimine los usuarios secundarios o invitados desde Ajustes → Sistema → Usuarios e intente de nuevo.",
                technicalDetail = directParsed.dpmOutput.ifEmpty { directRaw.take(400) }
            )
        }

        if (directKind == SetupStateBypassScript.DpmErrorKind.UNSUPPORTED_DEVICE) {
            onRestorationDone()
            return Outcome.Failed(
                reason = "Este firmware no permite activar Device Owner (p. ej. Android Go sin soporte device_admin).",
                technicalDetail = directParsed.dpmOutput.ifEmpty { directRaw.take(400) }
            )
        }

        if (waitUntilDeviceOwner(dpm, pkg)) {
            onRestorationDone()
            closeWirelessAdbSafely(appCtx, portForCleanup, preferRoot, useTlsShutdown, tlsHostForCleanup)
            applyDefaultPostActivationProtection(appCtx)
            return Outcome.Activated(
                channel = "$channelBase · directo",
                temporarilyDisabledPackages = emptyList(),
                failedToReenablePackages = emptyList()
            )
        }

        if (directParsed.disableAbortedBeforeDpm) {
            onRestorationDone()
            return Outcome.Failed(
                reason = "Quedaron paquetes de cuentas de un intento anterior sin poder reactivar.",
                technicalDetail = directParsed.dpmOutput.ifEmpty { directRaw.take(400) },
                failedToReenablePackages = directParsed.failedToReenablePackages
            )
        }

        val shouldTryBypass = directKind == SetupStateBypassScript.DpmErrorKind.ACCOUNTS_PRESENT ||
            directKind == SetupStateBypassScript.DpmErrorKind.CANT_SET_OWNER ||
            directKind == SetupStateBypassScript.DpmErrorKind.SECURITY_RESTRICTION ||
            directKind == SetupStateBypassScript.DpmErrorKind.UNKNOWN

        if (!shouldTryBypass) {
            onRestorationDone()
            return Outcome.Failed(
                reason = mapNonAccountDpmFailure(directKind),
                technicalDetail = directParsed.dpmOutput.ifEmpty { directRaw.take(400) }
            )
        }

        // --- NIVEL 2: Bypass atómico Setup-State (Android 12–17, API 31+, no destructivo) ---
        var setupDetail = ""
        if (SetupStateBypassScript.canUseSetupStateBypass(Build.VERSION.SDK_INT)) {
            val dexBytes = loadSetupHelperDexBytes(appCtx)
            if (dexBytes != null) {
                var setupOrig = "1"
                var setupRestoredClean = true
                try {
                    val uploadCmds = SetupStateBypassScript.buildDexUploadCommands(dexBytes)
                    var uploadOk = true
                    for ((idx, cmd) in uploadCmds.withIndex()) {
                        val out = execShell(cmd)
                        if (idx == uploadCmds.lastIndex && !out.contains("LS_DEX_OK")) {
                            uploadOk = false
                            setupDetail = "No se pudo subir SetupHelper DEX: ${out.trim().take(200)}"
                        }
                    }

                    if (uploadOk) {
                        val bypassCmd = SetupStateBypassScript.buildAtomicSetupBypassCommand(
                            packageName = pkg,
                            adminComponent = adminComponent
                        )
                        val bypassRaw = execShell(bypassCmd)
                        val parsedBypass = SetupStateBypassScript.parseAtomicSetupBypassOutput(bypassRaw)
                        setupOrig = parsedBypass.orig
                        setupRestoredClean = parsedBypass.restoredOk
                        DiagLog.i(
                            TAG,
                            "Nivel 2 Setup-State: stage=${parsedBypass.stage} f1Ok=${parsedBypass.f1Ok} " +
                                "dpmKind=${parsedBypass.dpmKind} restored=${parsedBypass.restoredOk}"
                        )

                        if (!parsedBypass.restoredOk) {
                            try {
                                execShell(
                                    SetupStateBypassScript.buildEmergencySetupRestoreCommand(origValue = setupOrig)
                                )
                                setupRestoredClean = true
                            } catch (e: Exception) {
                                DiagLog.w(TAG, "No se pudo restaurar user_setup_complete: ${e.message}")
                            }
                        }

                        if (parsedBypass.isXiaomiSecurityBlock) {
                            onRestorationDone()
                            return Outcome.Failed(
                                reason = "En Xiaomi/HyperOS activá «Depuración USB (Ajustes de seguridad)» en Opciones de desarrollador y reintentá.",
                                technicalDetail = parsedBypass.put0.ifEmpty { parsedBypass.rawOutput.take(300) }
                            )
                        }

                        if (parsedBypass.dpmKind == SetupStateBypassScript.DpmErrorKind.UNSUPPORTED_DEVICE) {
                            onRestorationDone()
                            return Outcome.Failed(
                                reason = "Este firmware no permite activar Device Owner (p. ej. Android Go sin soporte device_admin).",
                                technicalDetail = parsedBypass.dpmOutput.ifEmpty { parsedBypass.rawOutput.take(400) }
                            )
                        }

                        if (waitUntilDeviceOwner(dpm, pkg)) {
                            try {
                                execShell(AccountAuthenticatorGateScript.buildPrivilegedGrantOnly(pkg))
                            } catch (e: Exception) {
                                DiagLog.w(TAG, "Grant post Setup-State falló: ${e.message}")
                            }
                            onRestorationDone()
                            closeWirelessAdbSafely(appCtx, portForCleanup, preferRoot, useTlsShutdown, tlsHostForCleanup)
                            applyDefaultPostActivationProtection(appCtx)
                            return Outcome.Activated(
                                channel = "$channelBase · Setup-State",
                                temporarilyDisabledPackages = emptyList(),
                                failedToReenablePackages = emptyList()
                            )
                        }

                        setupDetail = buildString {
                            append("Setup-State [${parsedBypass.stage}]")
                            if (parsedBypass.dpmOutput.isNotBlank()) {
                                append(": ").append(parsedBypass.dpmOutput.take(260))
                            } else if (parsedBypass.f1.isNotBlank()) {
                                append(": ").append(parsedBypass.f1.take(200))
                            } else if (parsedBypass.put0.isNotBlank()) {
                                append(": ").append(parsedBypass.put0.take(200))
                            } else if (parsedBypass.rawOutput.isNotBlank()) {
                                append(": ").append(parsedBypass.rawOutput.take(200))
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    setupDetail = "Error en Setup-State: ${e.message ?: e.javaClass.simpleName}"
                    DiagLog.w(TAG, setupDetail, e)
                } finally {
                    if (!setupRestoredClean) {
                        try {
                            execShell(
                                SetupStateBypassScript.buildEmergencySetupRestoreCommand(origValue = setupOrig)
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            } else {
                setupDetail = "Asset setup-helper.dex no disponible"
            }
        }

        // --- NIVEL 3: Pausa temporal de autenticadores (solo si NO tiene parche CVE-2025-48633) ---
        val cvePatched = SetupStateBypassScript.isCve202548633Patched(
            sdkInt = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH ?: ""
        )
        if (cvePatched) {
            onRestorationDone()
            val detailCombined = listOf(setupDetail, directParsed.dpmOutput)
                .filter { it.isNotBlank() }
                .joinToString(" | ")
                .ifEmpty { directRaw.take(400) }
            return Outcome.Failed(
                reason = "Este equipo incluye el parche de seguridad CVE-2025-48633 (o Android 16+) y bloqueó el bypass rápido Setup-State. Quitá las cuentas temporalmente en Ajustes → Cuentas (o usá QR tras reseteo) y reintentá.",
                technicalDetail = detailCombined
            )
        }

        onLevel3Started()
        val gateScript = AccountAuthenticatorGateScript.buildActivation(pkg, adminComponent)
        val rawOutput = execShell(gateScript)
        return finalizeActivationOutput(
            appCtx = appCtx,
            pkg = pkg,
            dpm = dpm,
            rawOutput = rawOutput,
            channelUsed = channelBase,
            portForCleanup = portForCleanup,
            preferRoot = preferRoot,
            useTlsShutdown = useTlsShutdown,
            tlsHostForCleanup = tlsHostForCleanup,
            extraDetailPrefix = setupDetail
        ) {
            onRestorationDone()
        }
    }

    private fun mapNonAccountDpmFailure(kind: SetupStateBypassScript.DpmErrorKind): String = when (kind) {
        SetupStateBypassScript.DpmErrorKind.MULTIPLE_USERS ->
            "Hay múltiples usuarios o perfiles en el equipo. Eliminá usuarios secundarios, invitados o Secure Folder/Dual Messenger y reintentá."
        SetupStateBypassScript.DpmErrorKind.UNKNOWN_ADMIN ->
            "Android no reconoció el receptor de administrador de LockSuite."
        SetupStateBypassScript.DpmErrorKind.UNSUPPORTED_DEVICE ->
            "Este firmware no permite activar Device Owner (p. ej. Android Go sin soporte device_admin)."
        else ->
            "El comando dpm set-device-owner no otorgó permisos de Device Owner."
    }

    private suspend fun waitUntilDeviceOwner(dpm: DevicePolicyManager, pkg: String): Boolean {
        for (i in 0 until 10) {
            if (dpm.isDeviceOwnerApp(pkg)) return true
            delay(200)
        }
        return false
    }

    /**
     * Concede permisos privilegiados (`WRITE_SECURE_SETTINGS`, `ACTIVATE_VPN`, accesibilidad)
     * en equipos que ya son Device Owner (p. ej., enrolados por QR) usando ADB inalámbrico TLS.
     */
    suspend fun grantPrivilegedPermissionsOverTls(
        context: Context,
        host: String,
        connectPort: Int
    ): PrivilegedGrantOutcome = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val pm = PolicyManager(appCtx)
        val script = AccountAuthenticatorGateScript.buildPrivilegedGrantOnly(appCtx.packageName)

        val (usedHost, rawOutput) = try {
            executeShellTlsWithFallback(appCtx, candidateLocalHosts(host), connectPort, script)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext PrivilegedGrantOutcome.Failed(
                reason = "No se pudo conectar al canal ADB inalámbrico (puerto $connectPort).",
                technicalDetail = e.message ?: e.javaClass.simpleName
            )
        }

        val hasGrant = LocalProvisioningProbe.hasWriteSecureSettings(appCtx) ||
            rawOutput.contains(AccountAuthenticatorGateScript.MARKER_PRIV_GRANT_DONE)

        closeWirelessAdbSafely(
            context = appCtx,
            adbPort = connectPort,
            preferRoot = false,
            useTlsShutdown = true,
            tlsHost = usedHost
        )
        pm.finishTemporaryDebuggingUnlock()
        try {
            pm.reapplyAllRestrictions()
        } catch (_: Exception) {
        }

        if (hasGrant) {
            PrivilegedGrantOutcome.Granted
        } else {
            PrivilegedGrantOutcome.Failed(
                reason = "No se pudo confirmar la concesión de WRITE_SECURE_SETTINGS.",
                technicalDetail = rawOutput.take(300)
            )
        }
    }

    private suspend fun finalizeActivationOutput(
        appCtx: Context,
        pkg: String,
        dpm: DevicePolicyManager,
        rawOutput: String,
        channelUsed: String,
        portForCleanup: Int?,
        preferRoot: Boolean,
        useTlsShutdown: Boolean,
        tlsHostForCleanup: String?,
        extraDetailPrefix: String = "",
        onRestorationComplete: () -> Unit
    ): Outcome {
        val parsed = AccountAuthenticatorGateScript.parse(rawOutput)

        val stillDisabled = parsed.failedToReenablePackages.toMutableSet()
        for (p in parsed.disabledPackages) {
            if (!parsed.reenabledPackages.contains(p)) {
                stillDisabled.add(p)
            }
        }
        if (stillDisabled.isNotEmpty()) {
            savePendingRestorePackages(appCtx, stillDisabled)
            val retryResult = restoreAccounts(
                context = appCtx,
                preferredAdbPort = portForCleanup,
                preferredAdbHost = tlsHostForCleanup,
                preferTls = useTlsShutdown
            )
            stillDisabled.clear()
            stillDisabled.addAll(retryResult)
        } else {
            savePendingRestorePackages(appCtx, emptyList())
        }
        onRestorationComplete()

        if (waitUntilDeviceOwner(dpm, pkg)) {
            closeWirelessAdbSafely(
                context = appCtx,
                adbPort = portForCleanup,
                preferRoot = preferRoot,
                useTlsShutdown = useTlsShutdown,
                tlsHost = tlsHostForCleanup
            )
            applyDefaultPostActivationProtection(appCtx)
            return Outcome.Activated(
                channel = channelUsed,
                temporarilyDisabledPackages = parsed.disabledPackages,
                failedToReenablePackages = stillDisabled.toList()
            )
        }

        val kind = SetupStateBypassScript.classifyDpmError(parsed.dpmOutput)
        val reason = when {
            parsed.multiUserCount != null && parsed.multiUserCount > 1 ->
                "Hay múltiples usuarios o perfiles en el equipo (${parsed.multiUserCount}). Elimine los usuarios secundarios o invitados desde Ajustes → Sistema → Usuarios e intente de nuevo."
            parsed.disableAbortedBeforeDpm ->
                "El sistema impidió pausar temporalmente uno de los servicios de cuentas antes de activar Device Owner."
            kind == SetupStateBypassScript.DpmErrorKind.UNSUPPORTED_DEVICE ->
                "Este firmware no permite activar Device Owner (p. ej. Android Go sin soporte device_admin)."
            parsed.dpmOutput.contains("Not allowed to set the device owner", ignoreCase = true) ||
                kind == SetupStateBypassScript.DpmErrorKind.ACCOUNTS_PRESENT -> {
                val skippedHint = if (parsed.skippedDisablePackages.isNotEmpty()) {
                    " Paquetes OEM que no pudieron pausarse: ${parsed.skippedDisablePackages.joinToString(", ")}."
                } else {
                    ""
                }
                "Android rechazó el cambio porque aún detecta cuentas o usuarios activos.$skippedHint"
            }
            else ->
                "El comando dpm set-device-owner no otorgó permisos de Device Owner."
        }

        val baseDetail = parsed.dpmOutput.ifEmpty { rawOutput.take(400) }
        val technicalDetail = if (extraDetailPrefix.isNotBlank()) {
            "$extraDetailPrefix | $baseDetail"
        } else {
            baseDetail
        }
        return Outcome.Failed(
            reason = reason,
            technicalDetail = technicalDetail,
            failedToReenablePackages = stillDisabled.toList()
        )
    }

    internal fun candidateLocalHosts(primaryHost: String?): List<String> {
        val clean = primaryHost?.trim()?.takeIf { it.isNotEmpty() }
        return buildList {
            // Loopback primero evita aislamiento entre clientes (AP isolation) en Wi-Fi; si adbd no enlaza en loopback, cae al host resuelto.
            add("127.0.0.1")
            if (clean != null && clean != "127.0.0.1" && clean != "::1") {
                add(clean)
            }
        }
    }

    private suspend fun <T> withTlsSessionFallback(
        context: Context,
        hosts: List<String>,
        port: Int,
        block: suspend (String, LocalAdbClient.ShellSession) -> T
    ): T {
        var lastError: Exception? = null
        var openedHost: String? = null
        var openedSession: LocalAdbClient.ShellSession? = null
        for (candidate in hosts.distinct()) {
            try {
                openedSession = LocalAdbClient(context, candidate, port).openTlsSession()
                openedHost = candidate
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        val session = openedSession
            ?: throw (lastError ?: IllegalStateException("No hubo host candidato para ADB TLS"))
        val host = openedHost ?: hosts.first()
        return session.use { block(host, it) }
    }

    private suspend fun executeShellTlsWithFallback(
        context: Context,
        hosts: List<String>,
        port: Int,
        script: String
    ): Pair<String, String> {
        return withTlsSessionFallback(context, hosts, port) { candidate, session ->
            candidate to session.run(script)
        }
    }

    suspend fun restoreAccounts(
        context: Context,
        preferredAdbPort: Int? = null,
        preferredAdbHost: String? = null,
        preferTls: Boolean = false
    ): List<String> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val pending = getPendingRestorePackages(appCtx)
        val script = AccountAuthenticatorGateScript.buildRestoration(pending)
        val probe = LocalProvisioningProbe.run(appCtx)

        var raw = ""
        if (probe.rootAvailable) {
            raw = runRootShell(script) ?: ""
        }
        if (raw.isEmpty() && preferTls && preferredAdbPort != null) {
            try {
                raw = executeShellTlsWithFallback(
                    appCtx,
                    candidateLocalHosts(preferredAdbHost),
                    preferredAdbPort,
                    script
                ).second
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        if (raw.isEmpty()) {
            val port = preferredAdbPort
                ?: probe.adbOpenPort
                ?: probe.adbConfiguredPort
                ?: ClassicAdbChannelOpener.DEFAULT_PORT
            if (ClassicAdbChannelOpener.isLocalPortOpen(port, 500)) {
                try {
                    raw = LocalAdbClient(appCtx, "127.0.0.1", port).executeShell(script)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }

        if (raw.isBlank()) {
            return@withContext pending.toList()
        }

        val parsed = AccountAuthenticatorGateScript.parse(raw)
        val remaining = LinkedHashSet<String>(parsed.failedToReenablePackages)
        for (p in pending) {
            if (!parsed.reenabledPackages.contains(p)) {
                remaining.add(p)
            }
        }
        val remainingList = remaining.toList()
        savePendingRestorePackages(appCtx, remainingList)
        remainingList
    }

    private suspend fun closeWirelessAdbSafely(
        context: Context,
        adbPort: Int?,
        preferRoot: Boolean,
        useTlsShutdown: Boolean = false,
        tlsHost: String? = null
    ) {
        val resetScript =
            "setprop service.adb.tcp.port -1 >/dev/null 2>&1 || true; " +
                "setprop persist.adb.tcp.port -1 >/dev/null 2>&1 || true; " +
                "settings put global adb_wifi_enabled 0 >/dev/null 2>&1 || true; " +
                "settings put global adb_enabled 0 >/dev/null 2>&1 || true; " +
                "stop adbd >/dev/null 2>&1 || true"
        var clearedViaShell = false
        if (preferRoot) {
            if (runRootShell(resetScript) != null) {
                clearedViaShell = true
            }
        }
        if (!clearedViaShell && useTlsShutdown && adbPort != null) {
            try {
                // `adb_wifi_enabled 0` cierra `adbd` en pleno comando, así que la desconexión del socket es esperada.
                LocalAdbClient(context, tlsHost ?: "127.0.0.1", adbPort).executeShellOverTls(
                    command = resetScript,
                    connectTimeoutMs = 1_500,
                    authTimeoutMs = 5_000,
                    commandTimeoutMs = 3_000
                )
                clearedViaShell = true
            } catch (_: Exception) {
            }
        }
        if (!clearedViaShell) {
            val port = adbPort ?: ClassicAdbChannelOpener.DEFAULT_PORT
            if (ClassicAdbChannelOpener.isLocalPortOpen(port, 250)) {
                try {
                    LocalAdbClient(context, "127.0.0.1", port).executeShell(
                        command = resetScript,
                        connectTimeoutMs = 1_500,
                        authTimeoutMs = 5_000,
                        commandTimeoutMs = 3_000
                    )
                } catch (_: Exception) {
                }
            }
        }
        try {
            android.provider.Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0)
        } catch (_: Exception) {
        }
        try {
            android.provider.Settings.Global.putInt(
                context.contentResolver,
                android.provider.Settings.Global.ADB_ENABLED,
                0
            )
        } catch (_: Exception) {
        }
    }

    private fun applyDefaultPostActivationProtection(context: Context) {
        try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (dpm.isDeviceOwnerApp(context.packageName)) {
                // Aplicamos el perfil maestro Nivel 1 recortado (incluirPostAlta = false)
                // igual que en DeviceAdminReceiver.onProfileProvisioningComplete, para no
                // bloquear las cuentas que ya están puestas ni el idioma.
                val pm = PolicyManager(context)
                pm.applyMasterProfile(
                    profileId = EnrollmentProfiles.LEVEL_STRICT,
                    incluirPostAlta = false
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun runRootShell(script: String, timeoutMs: Long = 25_000L): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            LocalProvisioningProbe.readProcessOutputBounded(proc, timeoutMs)
        } catch (_: Exception) {
            null
        }
    }
}
