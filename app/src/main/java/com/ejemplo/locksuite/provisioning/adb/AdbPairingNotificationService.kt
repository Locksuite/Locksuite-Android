package com.ejemplo.locksuite.provisioning.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import com.ejemplo.locksuite.diag.DiagLog
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.provisioning.MultimediaDeviceOwnerActivator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * Servicio en primer plano con notificación interactiva (`RemoteInput`) para emparejar ADB
 * inalámbrico en Android 11+ mientras el usuario permanece dentro de Opciones de Desarrollador.
 *
 * Mantener al usuario en Ajustes es crítico: cambiar de app hace que Android cierre o rote el
 * diálogo del código de emparejamiento y su puerto efímero `_adb-tls-pairing._tcp`.
 */
class AdbPairingNotificationService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pairingDiscovery: Closeable? = null
    private var connectDiscovery: Closeable? = null
    private var activeWorkJob: Job? = null
    private var inactivityTimeoutJob: Job? = null

    private val livePairingServices = ConcurrentHashMap<String, WirelessDebugLocator.DiscoveredService>()
    private val liveConnectServices = ConcurrentHashMap<String, WirelessDebugLocator.DiscoveredService>()

    @Volatile
    private var currentMode: WirelessProvisioningState.Mode =
        WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER

    @Volatile
    private var isForegroundActive: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()

        // Restaurar modo si el sistema recreó el servicio al recibir RemoteInput / acción.
        intent?.getStringExtra(EXTRA_MODE)?.let { modeName ->
            currentMode = parseMode(modeName)
        }

        when (intent?.action) {
            ACTION_STOP -> {
                stopProvisioningService(resetErrorIfIdle = true)
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_CODE -> {
                ensureForegroundActive(
                    title = "LockSuite · Emparejando ADB…",
                    body = "Procesando código de emparejamiento inalámbrico…"
                )
                val remoteInputCode = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(EXTRA_REMOTE_INPUT_CODE)
                    ?.toString()
                val explicitCode = intent.getStringExtra(EXTRA_PAIRING_CODE)
                val rawInput = (remoteInputCode ?: explicitCode)?.trim().orEmpty()
                val parsedInput = AdbPairingClient.parsePairingInput(rawInput)
                if (rawInput.isNotBlank() && parsedInput == null) {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        statusMessage = "Formato inválido. Escribí los 6 dígitos (o «PUERTO CÓDIGO», ej. 37451 123456).",
                        errorMessage = "Formato de código/puerto inválido.",
                        allowReplyInput = true
                    )
                    return START_NOT_STICKY
                }
                val manualHost = intent.getStringExtra(EXTRA_MANUAL_HOST)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: parsedInput?.host
                val manualPort = intent.getIntExtra(EXTRA_MANUAL_PORT, -1).takeIf { it in 1..65535 }
                    ?: parsedInput?.port
                val code = parsedInput?.code ?: rawInput
                handleCodeSubmission(code, manualHost, manualPort)
                return START_NOT_STICKY
            }
            ACTION_OPEN_DEV_OPTIONS -> {
                openDeveloperSettings(this)
                return START_NOT_STICKY
            }
            ACTION_CONNECT_EXISTING -> {
                ensureForegroundActive(
                    title = "LockSuite · Conectando ADB TLS…",
                    body = "Conectando directamente al canal ADB inalámbrico…"
                )
                handleConnectExisting()
                return START_NOT_STICKY
            }
            else -> {
                val mode = parseMode(intent?.getStringExtra(EXTRA_MODE))
                startFlow(mode)
                return START_NOT_STICKY
            }
        }
    }

    private fun parseMode(modeName: String?): WirelessProvisioningState.Mode {
        return if (modeName == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS.name) {
            WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS
        } else {
            WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        }
    }

    private fun startFlow(mode: WirelessProvisioningState.Mode) {
        activeWorkJob?.cancel()
        currentMode = mode
        livePairingServices.clear()
        liveConnectServices.clear()

        if (mode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            try {
                PolicyManager(applicationContext).beginTemporaryDebuggingUnlock()
            } catch (_: Exception) {
            }
        }

        val initialText = "Abrí Opciones de desarrollador → Depuración inalámbrica → «Emparejar con código»."
        updateStateAndNotification(
            phase = WirelessProvisioningState.Phase.SEARCHING_PAIRING,
            pairingHost = null,
            pairingPort = null,
            connectHost = null,
            connectPort = null,
            statusMessage = initialText,
            errorMessage = null,
            allowReplyInput = true,
            promoteForeground = true
        )

        startMdnsDiscoveries()
        scheduleInactivityTimeout()
    }

    private fun selectFreshestListening(
        map: ConcurrentHashMap<String, WirelessDebugLocator.DiscoveredService>,
        verifyListening: Boolean = true
    ): WirelessDebugLocator.DiscoveredService? {
        val candidates = map.values.sortedByDescending { it.resolvedAtMs }
        for (svc in candidates) {
            if (!verifyListening || WirelessDebugLocator.isLocalPortListening(svc.host, svc.port)) {
                return svc
            }
            map.remove(serviceKey(svc))
        }
        return null
    }

    private fun serviceKey(svc: WirelessDebugLocator.DiscoveredService): String =
        svc.serviceName.ifBlank { "${svc.host}:${svc.port}" }

    private fun startMdnsDiscoveries() {
        closeDiscoveries()

        pairingDiscovery = WirelessDebugLocator.startDiscovery(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_PAIRING,
            requireListening = true,
            onResolved = { service ->
                livePairingServices[serviceKey(service)] = service
                val currentPhase = WirelessProvisioningState.current().phase
                if (currentPhase == WirelessProvisioningState.Phase.SEARCHING_PAIRING ||
                    currentPhase == WirelessProvisioningState.Phase.WAITING_PAIRING_CODE ||
                    currentPhase == WirelessProvisioningState.Phase.ERROR
                ) {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        pairingHost = service.host,
                        pairingPort = service.port,
                        statusMessage = "Puerto de pairing detectado (${service.port}). Ingresá el código de 6 dígitos.",
                        errorMessage = null,
                        allowReplyInput = true
                    )
                } else {
                    WirelessProvisioningState.update {
                        it.copy(pairingHost = service.host, pairingPort = service.port)
                    }
                }
            },
            onLost = { lostName ->
                if (lostName.isBlank()) {
                    livePairingServices.clear()
                } else {
                    livePairingServices.remove(lostName)
                }
                val replacement = selectFreshestListening(livePairingServices, verifyListening = false)
                val phase = WirelessProvisioningState.current().phase
                if (replacement != null) {
                    WirelessProvisioningState.update {
                        it.copy(pairingHost = replacement.host, pairingPort = replacement.port)
                    }
                } else if (phase == WirelessProvisioningState.Phase.WAITING_PAIRING_CODE) {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.SEARCHING_PAIRING,
                        pairingHost = null,
                        pairingPort = null,
                        statusMessage = "El diálogo de código anterior se cerró. Abrí «Emparejar dispositivo con código» de nuevo.",
                        errorMessage = null,
                        allowReplyInput = true
                    )
                } else {
                    WirelessProvisioningState.update {
                        it.copy(pairingHost = null, pairingPort = null)
                    }
                }
            },
            onFailure = { reason ->
                DiagLog.w(TAG, "pairing mDNS error: $reason")
                WirelessProvisioningState.update {
                    it.copy(errorMessage = reason)
                }
            }
        )

        connectDiscovery = WirelessDebugLocator.startDiscovery(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_CONNECT,
            requireListening = true,
            onResolved = { service ->
                liveConnectServices[serviceKey(service)] = service
                WirelessProvisioningState.update {
                    it.copy(connectHost = service.host, connectPort = service.port)
                }
            },
            onLost = { lostName ->
                if (lostName.isBlank()) {
                    liveConnectServices.clear()
                } else {
                    liveConnectServices.remove(lostName)
                }
                val replacement = selectFreshestListening(liveConnectServices, verifyListening = false)
                WirelessProvisioningState.update {
                    it.copy(connectHost = replacement?.host, connectPort = replacement?.port)
                }
            },
            onFailure = { reason ->
                DiagLog.w(TAG, "connect mDNS error: $reason")
            }
        )
    }

    private fun handleCodeSubmission(
        code: String,
        manualHost: String?,
        manualPort: Int?
    ) {
        if (activeWorkJob?.isActive == true) {
            updateNotificationOnly(
                title = "Emparejamiento en curso…",
                body = "Esperá un segundo mientras verificamos el código anterior.",
                allowReply = false
            )
            return
        }

        val cleanCode = AdbPairingClient.normalizePairingCode(code)
        if (cleanCode.isBlank()) {
            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                statusMessage = "El código no puede estar vacío. Escribí los 6 dígitos (o «PUERTO CÓDIGO»).",
                errorMessage = "Código vacío",
                allowReplyInput = true
            )
            return
        }

        scheduleInactivityTimeout()
        activeWorkJob = launchWork {
            val targetPair = resolvePairingTarget(manualHost, manualPort)
            if (targetPair == null) {
                DiagLog.w(TAG, "No se encontró puerto _adb-tls-pairing._tcp activo")
                updateStateAndNotification(
                    phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                    pairingHost = null,
                    pairingPort = null,
                    statusMessage = "No se encontró el puerto de pairing. Abrí «Emparejar con código» o escribí «PUERTO CÓDIGO».",
                    errorMessage = "Servicio _adb-tls-pairing._tcp aún no detectado.",
                    allowReplyInput = true
                )
                return@launchWork
            }

            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.PAIRING_IN_PROGRESS,
                pairingHost = targetPair.first,
                pairingPort = targetPair.second,
                statusMessage = "Verificando código SPAKE2 con ${targetPair.second}…",
                errorMessage = null,
                allowReplyInput = false
            )

            val pairResult = pairWithLocalFallback(targetPair.first, targetPair.second, cleanCode)
            when (pairResult) {
                is AdbPairingClient.PairingResult.InvalidCodeOrRejected -> {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        statusMessage = "❌ ${pairResult.message} Generá otro código e ingresalo aquí:",
                        errorMessage = pairResult.message,
                        allowReplyInput = true
                    )
                    return@launchWork
                }
                is AdbPairingClient.PairingResult.TransportError -> {
                    // Limpiar puertos vencidos y reiniciar descubrimiento mDNS para captar el nuevo diálogo.
                    livePairingServices.clear()
                    startMdnsDiscoveries()
                    val summary = if (pairResult.isConnectFailure) {
                        "Puerto cerrado o expirado (${targetPair.second}). Reabrí «Emparejar con código» o escribí «PUERTO CÓDIGO»."
                    } else {
                        "Error [${pairResult.stage}]: ${pairResult.message.take(140)}"
                    }
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.WAITING_PAIRING_CODE,
                        pairingHost = null,
                        pairingPort = null,
                        statusMessage = "⚠️ $summary",
                        errorMessage = pairResult.message,
                        allowReplyInput = true
                    )
                    return@launchWork
                }
                is AdbPairingClient.PairingResult.Success -> {
                    updateStateAndNotification(
                        phase = WirelessProvisioningState.Phase.CONNECTING_TLS,
                        statusMessage = "Emparejado correctamente. Conectando canal ADB…",
                        errorMessage = null,
                        allowReplyInput = false
                    )
                }
            }

            // Dar un margen breve a adbd para persistir la clave recién emparejada en adb_temp_keys.xml.
            delay(500L)
            executePostPairingAction()
        }
    }

    /**
     * Lanza un paso del asistente. Si algo falla de una forma que nadie previó, se avisa en el
     * momento, en vez de dejar la notificación en «Activando…» hasta que venza la sesión.
     */
    private fun launchWork(block: suspend () -> Unit): Job = serviceScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagLog.w(TAG, "Falla inesperada del asistente: ${e.message}", e)
            failAndFinish(
                title = "No se pudo completar la activación",
                detail = e.message ?: e.javaClass.simpleName
            )
        }
    }

    private fun handleConnectExisting() {
        if (activeWorkJob?.isActive == true) return
        scheduleInactivityTimeout()
        activeWorkJob = launchWork {
            updateStateAndNotification(
                phase = WirelessProvisioningState.Phase.CONNECTING_TLS,
                statusMessage = "Conectando directamente al canal ADB inalámbrico…",
                errorMessage = null,
                allowReplyInput = false
            )
            executePostPairingAction()
        }
    }

    private suspend fun resolvePairingTarget(
        manualHost: String?,
        manualPort: Int?
    ): Pair<String, Int>? {
        if (manualPort != null) {
            val cachedHost = selectFreshestListening(livePairingServices, verifyListening = false)?.host
            return (manualHost ?: cachedHost ?: "127.0.0.1") to manualPort
        }
        selectFreshestListening(livePairingServices, verifyListening = true)?.let {
            return it.host to it.port
        }
        val discovered = WirelessDebugLocator.discoverFirstLocalService(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_PAIRING,
            timeoutMs = 4_500L,
            requireListening = true
        )
        if (discovered != null) {
            livePairingServices[serviceKey(discovered)] = discovered
            return discovered.host to discovered.port
        }
        return null
    }

    private suspend fun pairWithLocalFallback(
        host: String,
        port: Int,
        code: String
    ): AdbPairingClient.PairingResult {
        var lastResult: AdbPairingClient.PairingResult.TransportError? = null
        for (candidate in MultimediaDeviceOwnerActivator.candidateLocalHosts(host)) {
            val result = AdbPairingClient.pair(applicationContext, candidate, port, code)
            when (result) {
                is AdbPairingClient.PairingResult.Success,
                is AdbPairingClient.PairingResult.InvalidCodeOrRejected -> return result
                is AdbPairingClient.PairingResult.TransportError -> {
                    lastResult = result
                    // Si la conexión TCP SÍ abrió y falló TLS/SPAKE2/clave, no enmascarar el error real
                    // reintentando por la IP Wi-Fi.
                    if (!result.isConnectFailure) {
                        return result
                    }
                }
            }
        }
        return lastResult ?: AdbPairingClient.PairingResult.TransportError(
            message = "Sin respuesta en puerto $port",
            isConnectFailure = true,
            stage = "connect"
        )
    }

    private suspend fun executePostPairingAction() {
        val initialConnect = awaitConnectService(timeoutMs = 10_000L)
        if (initialConnect == null) {
            failAndFinish(
                title = "No se encontró el puerto ADB de conexión",
                detail = "Verificá que «Depuración inalámbrica» haya quedado activada tras emparejar."
            )
            return
        }
        var connectSvc: WirelessDebugLocator.DiscoveredService = initialConnect

        val retryDelays = longArrayOf(0L, 900L, 1_800L)

        if (currentMode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER) {
            var outcome: MultimediaDeviceOwnerActivator.Outcome? = null
            for (attempt in retryDelays.indices) {
                if (attempt > 0) {
                    delay(retryDelays[attempt])
                    val stillListening = WirelessDebugLocator.isLocalPortListening(
                        connectSvc.host,
                        connectSvc.port
                    )
                    if (!stillListening) {
                        liveConnectServices.remove(serviceKey(connectSvc))
                    }
                    val refreshed = awaitConnectService(timeoutMs = 6_000L)
                    if (refreshed != null) {
                        connectSvc = refreshed
                    }
                }
                updateStateAndNotification(
                    phase = WirelessProvisioningState.Phase.ACTIVATING_DEVICE_OWNER,
                    connectHost = connectSvc.host,
                    connectPort = connectSvc.port,
                    statusMessage = "Activando Device Owner por ADB TLS (puerto ${connectSvc.port})…",
                    errorMessage = null,
                    allowReplyInput = false
                )
                val attemptOutcome = MultimediaDeviceOwnerActivator.activateOverTls(
                    context = applicationContext,
                    host = connectSvc.host,
                    connectPort = connectSvc.port
                )
                outcome = attemptOutcome
                val isConnectOrTlsRetryable = attemptOutcome is MultimediaDeviceOwnerActivator.Outcome.Failed &&
                    attemptOutcome.failedToReenablePackages.isEmpty() &&
                    isRetryableConnectOutcome(attemptOutcome.reason, attemptOutcome.technicalDetail)
                if (!isConnectOrTlsRetryable) {
                    break
                }
                DiagLog.w(
                    TAG,
                    "Reintentando activateOverTls (${attempt + 1}/${retryDelays.size}): ${attemptOutcome.technicalDetail}"
                )
            }

            when (val finalOutcome = outcome!!) {
                is MultimediaDeviceOwnerActivator.Outcome.Activated -> {
                    succeedAndFinish(
                        title = "¡LockSuite activado sin PC!",
                        detail = "Device Owner activo (${finalOutcome.channel})."
                    )
                }
                is MultimediaDeviceOwnerActivator.Outcome.Failed -> {
                    failAndFinish(
                        title = finalOutcome.reason,
                        detail = finalOutcome.technicalDetail
                    )
                }
            }
        } else {
            var outcome: MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome? = null
            for (attempt in retryDelays.indices) {
                if (attempt > 0) {
                    delay(retryDelays[attempt])
                    val stillListening = WirelessDebugLocator.isLocalPortListening(
                        connectSvc.host,
                        connectSvc.port
                    )
                    if (!stillListening) {
                        liveConnectServices.remove(serviceKey(connectSvc))
                    }
                    val refreshed = awaitConnectService(timeoutMs = 6_000L)
                    if (refreshed != null) {
                        connectSvc = refreshed
                    }
                }
                updateStateAndNotification(
                    phase = WirelessProvisioningState.Phase.GRANTING_PERMISSIONS,
                    connectHost = connectSvc.host,
                    connectPort = connectSvc.port,
                    statusMessage = "Concediendo permisos avanzados por ADB TLS…",
                    errorMessage = null,
                    allowReplyInput = false
                )
                val attemptOutcome = MultimediaDeviceOwnerActivator.grantPrivilegedPermissionsOverTls(
                    context = applicationContext,
                    host = connectSvc.host,
                    connectPort = connectSvc.port
                )
                outcome = attemptOutcome
                val isRetryable = attemptOutcome is MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome.Failed &&
                    isRetryableConnectOutcome(attemptOutcome.reason, attemptOutcome.technicalDetail)
                if (!isRetryable) {
                    break
                }
                DiagLog.w(
                    TAG,
                    "Reintentando grantPrivilegedPermissionsOverTls (${attempt + 1}/${retryDelays.size}): ${attemptOutcome.technicalDetail}"
                )
            }

            when (val finalOutcome = outcome!!) {
                is MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome.Granted -> {
                    succeedAndFinish(
                        title = "¡Permisos avanzados concedidos!",
                        detail = "WRITE_SECURE_SETTINGS y permisos MDM listos. Depuración cerrada."
                    )
                }
                is MultimediaDeviceOwnerActivator.PrivilegedGrantOutcome.Failed -> {
                    failAndFinish(
                        title = finalOutcome.reason,
                        detail = finalOutcome.technicalDetail
                    )
                }
            }
        }
    }

    private fun isRetryableConnectOutcome(reason: String, detail: String): Boolean {
        val text = "$reason $detail".lowercase()
        return text.contains("no se pudo conectar") ||
            text.contains("post-a_stls") ||
            text.contains("alert(") ||
            text.contains("eof") ||
            text.contains("connection reset") ||
            text.contains("broken pipe") ||
            text.contains("connection refused")
    }

    private suspend fun awaitConnectService(timeoutMs: Long): WirelessDebugLocator.DiscoveredService? {
        selectFreshestListening(liveConnectServices, verifyListening = true)?.let { return it }
        val found = WirelessDebugLocator.discoverFirstLocalService(
            context = applicationContext,
            serviceType = WirelessDebugLocator.SERVICE_TYPE_CONNECT,
            timeoutMs = timeoutMs,
            requireListening = true
        )
        if (found != null) {
            liveConnectServices[serviceKey(found)] = found
        }
        return found
    }

    private fun succeedAndFinish(title: String, detail: String) {
        DiagLog.i(TAG, "$title $detail")
        closeDiscoveries()
        inactivityTimeoutJob?.cancel()
        WirelessProvisioningState.update {
            it.copy(
                mode = currentMode,
                phase = WirelessProvisioningState.Phase.SUCCEEDED,
                serviceRunning = false,
                statusMessage = "$title $detail",
                errorMessage = null
            )
        }
        postCompletionNotification(title, detail)
        stopSelfCleanly()
    }

    private fun failAndFinish(title: String, detail: String) {
        DiagLog.w(TAG, "failAndFinish: $title | $detail")
        activeWorkJob?.cancel()
        closeDiscoveries()
        inactivityTimeoutJob?.cancel()
        if (currentMode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            try {
                PolicyManager(applicationContext).finishTemporaryDebuggingUnlock()
            } catch (_: Exception) {
            }
        }
        val combined = if (detail.isNotBlank()) "$title ($detail)" else title
        WirelessProvisioningState.update {
            it.copy(
                mode = currentMode,
                phase = WirelessProvisioningState.Phase.ERROR,
                serviceRunning = false,
                statusMessage = title,
                errorMessage = combined
            )
        }
        postCompletionNotification("⚠️ $title", detail.ifBlank { "Tocá para volver a LockSuite." })
        stopSelfCleanly()
    }

    private fun stopProvisioningService(resetErrorIfIdle: Boolean) {
        activeWorkJob?.cancel()
        inactivityTimeoutJob?.cancel()
        closeDiscoveries()
        if (currentMode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            try {
                PolicyManager(applicationContext).finishTemporaryDebuggingUnlock()
            } catch (_: Exception) {
            }
        }
        WirelessProvisioningState.update { prev ->
            if (prev.phase == WirelessProvisioningState.Phase.SUCCEEDED) {
                prev.copy(serviceRunning = false)
            } else {
                prev.copy(
                    phase = if (resetErrorIfIdle) WirelessProvisioningState.Phase.IDLE else prev.phase,
                    serviceRunning = false
                )
            }
        }
        stopSelfCleanly()
    }

    private fun stopSelfCleanly() {
        isForegroundActive = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun ensureForegroundActive(title: String, body: String) {
        if (isForegroundActive) return
        val notif = buildProgressNotification(title, body, allowReplyInput = false)
        promoteToForeground(notif)
    }

    private fun promoteToForeground(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        isForegroundActive = true
    }

    private fun scheduleInactivityTimeout() {
        inactivityTimeoutJob?.cancel()
        inactivityTimeoutJob = serviceScope.launch {
            delay(INACTIVITY_TIMEOUT_MS)
            failAndFinish(
                title = "Sesión de emparejamiento expirada",
                detail = "Pasaron 5 minutos sin completar el código."
            )
        }
    }

    private fun closeDiscoveries() {
        try {
            pairingDiscovery?.close()
        } catch (_: Exception) {
        }
        pairingDiscovery = null
        try {
            connectDiscovery?.close()
        } catch (_: Exception) {
        }
        connectDiscovery = null
    }

    private fun updateStateAndNotification(
        phase: WirelessProvisioningState.Phase,
        pairingHost: String? = WirelessProvisioningState.current().pairingHost,
        pairingPort: Int? = WirelessProvisioningState.current().pairingPort,
        connectHost: String? = WirelessProvisioningState.current().connectHost,
        connectPort: Int? = WirelessProvisioningState.current().connectPort,
        statusMessage: String,
        errorMessage: String?,
        allowReplyInput: Boolean,
        promoteForeground: Boolean = false
    ) {
        WirelessProvisioningState.update {
            it.copy(
                mode = currentMode,
                phase = phase,
                serviceRunning = true,
                pairingHost = pairingHost,
                pairingPort = pairingPort,
                connectHost = connectHost,
                connectPort = connectPort,
                statusMessage = statusMessage,
                errorMessage = errorMessage
            )
        }
        val title = when (phase) {
            WirelessProvisioningState.Phase.SEARCHING_PAIRING -> "LockSuite · Buscando pairing ADB…"
            WirelessProvisioningState.Phase.WAITING_PAIRING_CODE ->
                "LockSuite · Ingresá código (${pairingPort ?: "ADB"})"
            WirelessProvisioningState.Phase.PAIRING_IN_PROGRESS -> "LockSuite · Emparejando ADB…"
            WirelessProvisioningState.Phase.CONNECTING_TLS -> "LockSuite · Conectando ADB TLS…"
            WirelessProvisioningState.Phase.ACTIVATING_DEVICE_OWNER -> "LockSuite · Activando Device Owner…"
            WirelessProvisioningState.Phase.GRANTING_PERMISSIONS -> "LockSuite · Concediendo permisos…"
            else -> "LockSuite · Aprovisionamiento ADB"
        }
        val notif = buildProgressNotification(title, statusMessage, allowReplyInput)
        if (promoteForeground || !isForegroundActive) {
            promoteToForeground(notif)
        } else {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notif)
        }
    }

    private fun updateNotificationOnly(title: String, body: String, allowReply: Boolean) {
        val notif = buildProgressNotification(title, body, allowReply)
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notif)
    }

    private fun buildProgressNotification(
        title: String,
        body: String,
        allowReplyInput: Boolean
    ): Notification {
        val immutableFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        val openDevIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openDevPending = PendingIntent.getActivity(this, REQ_OPEN_DEV, openDevIntent, immutableFlags)

        val cancelIntent = Intent(this, AdbPairingNotificationService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_MODE, currentMode.name)
        }
        val cancelPending = PendingIntent.getService(this, REQ_CANCEL, cancelIntent, immutableFlags)

        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
        }

        builder
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openDevPending)

        if (allowReplyInput) {
            val remoteInput = RemoteInput.Builder(EXTRA_REMOTE_INPUT_CODE)
                .setLabel("Código (o PUERTO CÓDIGO)")
                .build()
            val replyIntent = Intent(this, AdbPairingNotificationService::class.java).apply {
                action = ACTION_SUBMIT_CODE
                putExtra(EXTRA_MODE, currentMode.name)
            }
            val replyFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val replyPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(this, REQ_REPLY, replyIntent, replyFlags)
            } else {
                PendingIntent.getService(this, REQ_REPLY, replyIntent, replyFlags)
            }
            @Suppress("DEPRECATION")
            val replyAction = Notification.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Ingresar código",
                replyPending
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false)
                .build()
            builder.addAction(replyAction)
        }

        @Suppress("DEPRECATION")
        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancelar",
            cancelPending
        ).build()
        builder.addAction(stopAction)

        return builder.build()
    }

    private fun postCompletionNotification(title: String, body: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val immutableFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_HIGH)
        }

        builder
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setOngoing(false)

        if (launchIntent != null) {
            builder.setContentIntent(
                PendingIntent.getActivity(this, REQ_RESULT, launchIntent, immutableFlags)
            )
        }

        manager.notify(RESULT_NOTIFICATION_ID, builder.build())
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Emparejamiento ADB inalámbrico",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notificación interactiva para ingresar el código de 6 dígitos sin salir de Ajustes."
                    setSound(null, null)
                    enableVibration(false)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    override fun onDestroy() {
        isForegroundActive = false
        closeDiscoveries()
        inactivityTimeoutJob?.cancel()
        if (currentMode == WirelessProvisioningState.Mode.GRANT_PRIVILEGED_PERMISSIONS) {
            val phase = WirelessProvisioningState.current().phase
            if (phase != WirelessProvisioningState.Phase.SUCCEEDED) {
                try {
                    PolicyManager(applicationContext).finishTemporaryDebuggingUnlock()
                } catch (_: Exception) {
                }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WirelessAdb"
        private const val CHANNEL_ID = "locksuite_adb_wireless_pairing"
        private const val NOTIFICATION_ID = 4401
        private const val RESULT_NOTIFICATION_ID = 4402
        private const val INACTIVITY_TIMEOUT_MS = 300_000L

        private const val REQ_REPLY = 101
        private const val REQ_CANCEL = 102
        private const val REQ_OPEN_DEV = 103
        private const val REQ_RESULT = 104

        const val ACTION_START = "com.ejemplo.locksuite.action.ADB_PAIRING_START"
        const val ACTION_SUBMIT_CODE = "com.ejemplo.locksuite.action.ADB_PAIRING_SUBMIT_CODE"
        const val ACTION_STOP = "com.ejemplo.locksuite.action.ADB_PAIRING_STOP"
        const val ACTION_OPEN_DEV_OPTIONS = "com.ejemplo.locksuite.action.ADB_PAIRING_OPEN_DEV"
        const val ACTION_CONNECT_EXISTING = "com.ejemplo.locksuite.action.ADB_PAIRING_CONNECT_EXISTING"

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_PAIRING_CODE = "extra_pairing_code"
        const val EXTRA_REMOTE_INPUT_CODE = "remote_input_pairing_code"
        const val EXTRA_MANUAL_HOST = "extra_manual_host"
        const val EXTRA_MANUAL_PORT = "extra_manual_port"

        fun start(
            context: Context,
            mode: WirelessProvisioningState.Mode = WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        ) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun submitCode(
            context: Context,
            code: String,
            manualHost: String? = null,
            manualPort: Int? = null,
            mode: WirelessProvisioningState.Mode = WirelessProvisioningState.current().mode
        ) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_SUBMIT_CODE
                putExtra(EXTRA_MODE, mode.name)
                putExtra(EXTRA_PAIRING_CODE, code)
                if (!manualHost.isNullOrBlank()) putExtra(EXTRA_MANUAL_HOST, manualHost)
                if (manualPort != null && manualPort in 1..65535) putExtra(EXTRA_MANUAL_PORT, manualPort)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun connectExisting(
            context: Context,
            mode: WirelessProvisioningState.Mode = WirelessProvisioningState.current().mode
        ) {
            val intent = Intent(context, AdbPairingNotificationService::class.java).apply {
                action = ACTION_CONNECT_EXISTING
                putExtra(EXTRA_MODE, mode.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun openDeveloperSettings(context: Context) {
            val intents = listOf(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
            for (intent in intents) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return
                } catch (_: Exception) {
                }
            }
        }
    }
}
