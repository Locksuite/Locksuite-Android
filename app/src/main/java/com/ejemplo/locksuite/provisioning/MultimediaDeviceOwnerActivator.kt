package com.ejemplo.locksuite.provisioning

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.provisioning.adb.AccountAuthenticatorGateScript
import com.ejemplo.locksuite.provisioning.adb.ClassicAdbChannelOpener
import com.ejemplo.locksuite.provisioning.adb.LocalAdbClient
import com.ejemplo.locksuite.receiver.DeviceAdminReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object MultimediaDeviceOwnerActivator {
    private const val PREFS_NAME = "locksuite_multimedia_provisioning"
    private const val KEY_PENDING_RESTORE = "pending_restore_packages"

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
        val probe = LocalProvisioningProbe.run(appCtx)
        val script = AccountAuthenticatorGateScript.buildActivation(pkg, adminComponent)

        var rawOutput = ""
        var channelUsed = ""
        var portForCleanup: Int? = preferredAdbPort
            ?: probe.adbOpenPort
            ?: probe.adbConfiguredPort
        var scriptStarted = false
        var restorationDone = false

        try {
            // 1. Intentar por Root (su) si está disponible
            if (probe.rootAvailable) {
                scriptStarted = true
                val rootOut = runRootShell(script)
                if (rootOut != null) {
                    rawOutput = rootOut
                    channelUsed = "Root (su)"
                }
            }

            // 2. Si no hubo Root o falló, intentar por ADB Local (127.0.0.1:puerto)
            if (channelUsed.isEmpty()) {
                val port = preferredAdbPort
                    ?: probe.adbOpenPort
                    ?: probe.adbConfiguredPort
                    ?: ClassicAdbChannelOpener.DEFAULT_PORT
                portForCleanup = port

                if (!ClassicAdbChannelOpener.isLocalPortOpen(port, 500)) {
                    return@withContext Outcome.Failed(
                        reason = "El puerto ADB local ($port) todavía no está abierto en el dispositivo.",
                        technicalDetail = "Active la Depuración por USB / ADB inalámbrico o use el botón de espera automática."
                    )
                }

                try {
                    scriptStarted = true
                    val client = LocalAdbClient(appCtx, "127.0.0.1", port)
                    rawOutput = client.executeShell(script) {
                        onAdbAuthPrompt?.invoke()
                    }
                    channelUsed = "ADB Local (127.0.0.1:$port)"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val pendingAfterFail = try {
                        restoreAccounts(appCtx, port)
                    } catch (_: Exception) {
                        getPendingRestorePackages(appCtx).toList()
                    }
                    restorationDone = true
                    return@withContext Outcome.Failed(
                        reason = "No se pudo conectar al canal ADB local en el puerto $port.",
                        technicalDetail = e.message ?: e.javaClass.simpleName,
                        failedToReenablePackages = pendingAfterFail
                    )
                }
            }

            val result = finalizeActivationOutput(
                appCtx = appCtx,
                pkg = pkg,
                dpm = dpm,
                rawOutput = rawOutput,
                channelUsed = channelUsed,
                portForCleanup = portForCleanup,
                preferRoot = probe.rootAvailable,
                useTlsShutdown = false,
                tlsHostForCleanup = null
            ) {
                restorationDone = true
            }
            return@withContext result
        } finally {
            if (scriptStarted && !restorationDone) {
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
     * (`_adb-tls-connect._tcp`) previamente emparejado.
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

        val script = AccountAuthenticatorGateScript.buildActivation(pkg, adminComponent)
        var scriptStarted = false
        var restorationDone = false

        try {
            scriptStarted = true
            val (usedHost, rawOutput) = try {
                executeShellTlsWithFallback(appCtx, candidateLocalHosts(host), connectPort, script)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val pendingAfterFail = try {
                    restoreAccounts(
                        context = appCtx,
                        preferredAdbPort = connectPort,
                        preferredAdbHost = host,
                        preferTls = true
                    )
                } catch (_: Exception) {
                    getPendingRestorePackages(appCtx).toList()
                }
                restorationDone = true
                return@withContext Outcome.Failed(
                    reason = "No se pudo conectar por TLS al canal ADB inalámbrico (puerto $connectPort).",
                    technicalDetail = e.message ?: e.javaClass.simpleName,
                    failedToReenablePackages = pendingAfterFail
                )
            }

            finalizeActivationOutput(
                appCtx = appCtx,
                pkg = pkg,
                dpm = dpm,
                rawOutput = rawOutput,
                channelUsed = "ADB inalámbrico TLS ($usedHost:$connectPort)",
                portForCleanup = connectPort,
                preferRoot = false,
                useTlsShutdown = true,
                tlsHostForCleanup = usedHost
            ) {
                restorationDone = true
            }
        } finally {
            if (scriptStarted && !restorationDone) {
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

        var becameDo = false
        for (i in 0 until 10) {
            if (dpm.isDeviceOwnerApp(pkg)) {
                becameDo = true
                break
            }
            delay(200)
        }

        if (becameDo) {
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

        val reason = when {
            parsed.multiUserCount != null && parsed.multiUserCount > 1 ->
                "Hay múltiples usuarios o perfiles en el equipo (${parsed.multiUserCount}). Elimine los usuarios secundarios o invitados desde Ajustes → Sistema → Usuarios e intente de nuevo."
            parsed.disableAbortedBeforeDpm ->
                "El sistema impidió pausar temporalmente uno de los servicios de cuentas antes de activar Device Owner."
            parsed.dpmOutput.contains("Not allowed to set the device owner", ignoreCase = true) -> {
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

        return Outcome.Failed(
            reason = reason,
            technicalDetail = parsed.dpmOutput.ifEmpty { rawOutput.take(400) },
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

    private suspend fun executeShellTlsWithFallback(
        context: Context,
        hosts: List<String>,
        port: Int,
        script: String
    ): Pair<String, String> {
        var lastError: Exception? = null
        for (candidate in hosts.distinct()) {
            try {
                val out = LocalAdbClient(context, candidate, port).executeShellOverTls(script)
                return candidate to out
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("No hubo host candidato para ADB TLS")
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

    private fun runRootShell(script: String): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(25_000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                null
            } else {
                proc.inputStream.bufferedReader().readText()
            }
        } catch (_: Exception) {
            null
        }
    }
}
