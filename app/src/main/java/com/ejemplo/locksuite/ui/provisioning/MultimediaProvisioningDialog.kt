package com.ejemplo.locksuite.ui.provisioning

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ejemplo.locksuite.provisioning.LocalProvisioningProbe
import com.ejemplo.locksuite.provisioning.MultimediaDeviceOwnerActivator
import com.ejemplo.locksuite.provisioning.adb.AdbPairingNotificationService
import com.ejemplo.locksuite.provisioning.adb.ClassicAdbChannelOpener
import com.ejemplo.locksuite.provisioning.adb.WirelessDebugLocator
import com.ejemplo.locksuite.provisioning.adb.WirelessProvisioningState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private val provisioningScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
fun MultimediaProvisioningDialog(
    onDismiss: () -> Unit,
    onActivated: () -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val dialogAlive = remember { AtomicBoolean(true) }
    val currentOnActivated by rememberUpdatedState(onActivated)

    DisposableEffect(Unit) {
        onDispose { dialogAlive.set(false) }
    }

    var probeReport by remember { mutableStateOf<LocalProvisioningProbe.Report?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var isWaitingForToggle by remember { mutableStateOf(false) }
    var activeClassicJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var showAuthPromptNotice by remember { mutableStateOf(false) }
    var statusTitle by remember { mutableStateOf("Analizando el dispositivo…") }
    var statusDetail by remember { mutableStateOf("") }
    var errorDetail by remember { mutableStateOf("") }
    var pendingRestore by remember {
        mutableStateOf(MultimediaDeviceOwnerActivator.getPendingRestorePackages(context))
    }
    val wirelessState by WirelessProvisioningState.snapshot.collectAsState()
    var manualCodeInput by remember { mutableStateOf("") }
    var manualPortInput by remember { mutableStateOf("") }
    var lastAutoFilledPort by remember { mutableStateOf<String?>(null) }

    fun launchWirelessPairingFlow() {
        AdbPairingNotificationService.start(
            appContext,
            WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        )
        AdbPairingNotificationService.openDeveloperSettings(context)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Incluso si el usuario rechaza notificaciones, iniciamos el servicio y ofrecemos el ingreso manual en este diálogo.
        launchWirelessPairingFlow()
    }

    val navyDark = Color(0xFF0E141B)
    val navyCard = Color(0xFF1A222C)
    val accentGold = Color(0xFFF5C438)
    val okGreen = Color(0xFF2ECC71)
    val alertRed = Color(0xFFF87171)

    fun refreshProbe() {
        scope.launch {
            isBusy = true
            val rep = LocalProvisioningProbe.run(context)
            probeReport = rep
            pendingRestore = MultimediaDeviceOwnerActivator.getPendingRestorePackages(context)
            statusTitle = when (rep.recommendedPath) {
                LocalProvisioningProbe.RecommendedPath.ALREADY_ACTIVE ->
                    "¡LockSuite ya es Device Owner en este equipo!"
                LocalProvisioningProbe.RecommendedPath.ROOT_SU ->
                    "Acceso Root detectado: activación directa en 1 toque lista."
                LocalProvisioningProbe.RecommendedPath.LOCAL_ADB_READY ->
                    "Canal ADB local detectado en el puerto ${rep.adbOpenPort}: listo para activar."
                LocalProvisioningProbe.RecommendedPath.NEEDS_ADB_SETUP ->
                    if (rep.wirelessDebugSupported) {
                        "Listo para emparejar por Depuración inalámbrica (Sin PC)."
                    } else {
                        "Modo Multimedia / Sin PC: requiere abrir el puerto ADB local (5555)."
                    }
            }
            isBusy = false
            if (rep.isAlreadyDeviceOwner) {
                currentOnActivated()
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val currentIsBusy by rememberUpdatedState(isBusy)
    val currentIsWaitingForToggle by rememberUpdatedState(isWaitingForToggle)
    var hasSeenFirstResume by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (!hasSeenFirstResume) {
                    hasSeenFirstResume = true
                    return@LifecycleEventObserver
                }
                if (!currentIsBusy && !currentIsWaitingForToggle) {
                    refreshProbe()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun runActivation(port: Int? = null) {
        provisioningScope.launch {
            withContext(Dispatchers.Main) {
                if (!dialogAlive.get()) return@withContext
                isBusy = true
                errorDetail = ""
                showAuthPromptNotice = false
                statusTitle = "Activando Device Owner…"
                statusDetail = "Tus cuentas NO se borrarán; si el sistema lo requiere, se restaurarán automáticamente."
            }

            val outcome = MultimediaDeviceOwnerActivator.activate(
                context = appContext,
                preferredAdbPort = port,
                onAdbAuthPrompt = {
                    mainHandler.post {
                        if (dialogAlive.get()) {
                            showAuthPromptNotice = true
                        }
                    }
                }
            )
            val refreshedPending = MultimediaDeviceOwnerActivator.getPendingRestorePackages(appContext)
            withContext(Dispatchers.Main) {
                if (!dialogAlive.get()) return@withContext
                pendingRestore = refreshedPending
                when (outcome) {
                    is MultimediaDeviceOwnerActivator.Outcome.Activated -> {
                        statusTitle = "¡Activación completada por ${outcome.channel}!"
                        statusDetail = if (outcome.temporarilyDisabledPackages.isEmpty()) {
                            "Device Owner activo."
                        } else {
                            "Device Owner activo. Paquetes de cuentas restaurados (${outcome.temporarilyDisabledPackages.size})."
                        }
                        isBusy = false
                        currentOnActivated()
                    }
                    is MultimediaDeviceOwnerActivator.Outcome.Failed -> {
                        statusTitle = "No se pudo completar la activación"
                        statusDetail = outcome.reason
                        errorDetail = outcome.technicalDetail
                        isBusy = false
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshProbe()
    }

    LaunchedEffect(wirelessState.pairingPort) {
        val detectedPort = wirelessState.pairingPort?.toString()
        if (detectedPort != null && (manualPortInput.isBlank() || manualPortInput == lastAutoFilledPort)) {
            manualPortInput = detectedPort
            lastAutoFilledPort = detectedPort
        } else if (detectedPort == null && manualPortInput == lastAutoFilledPort) {
            manualPortInput = ""
            lastAutoFilledPort = null
        }
    }

    LaunchedEffect(wirelessState.phase) {
        if (wirelessState.phase == WirelessProvisioningState.Phase.SUCCEEDED &&
            wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
        ) {
            refreshProbe()
        }
    }

    Dialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .wrapContentHeight(),
            shape = RoundedCornerShape(24.dp),
            color = navyDark
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "🚗 Instalación Fácil (Multimedia / Sin PC)",
                    color = accentGold,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = "Activa LockSuite como administrador total (Device Owner) directamente desde el equipo, sin necesidad de computadora ni de borrar las cuentas de Google existentes.",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 13.sp
                )

                // Tarjeta de estado actual
                Card(
                    colors = CardDefaults.cardColors(containerColor = navyCard),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = statusTitle,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        if (statusDetail.isNotEmpty()) {
                            Text(
                                text = statusDetail,
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 13.sp
                            )
                        }
                        if (showAuthPromptNotice) {
                            Text(
                                text = "⚠️ ¡ATENCIÓN! Apareció en pantalla el cartel de «¿Permitir depuración por USB?». Marca «Permitir siempre» y toca ACEPTAR ahora.",
                                color = accentGold,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }
                        if (errorDetail.isNotEmpty()) {
                            Text(
                                text = "Detalle técnico: $errorDetail",
                                color = alertRed,
                                fontSize = 12.sp
                            )
                        }
                        val rep = probeReport
                        if (rep != null) {
                            if (rep.wirelessDebugSupported && !rep.wifiConnected && !rep.rootAvailable && rep.adbOpenPort == null) {
                                Text(
                                    text = "⚠️ Wi-Fi desconectado: conectate a una red Wi-Fi para usar «Depuración inalámbrica» (sin PC).",
                                    color = accentGold,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                            if (!rep.deviceAdminSupported) {
                                Text(
                                    text = "⚠️ Este firmware (posible Android Go recortado) no declara soporte de administración de dispositivos (FEATURE_DEVICE_ADMIN). Puede no permitir activar Device Owner.",
                                    color = alertRed,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "• Root (su): ${if (rep.rootAvailable) "Sí" else "No"}   " +
                                    "• Wi-Fi: ${if (rep.wifiConnected) "Sí" else "No"}   " +
                                    "• Puerto 5555: ${rep.adbOpenPort?.toString() ?: "Cerrado"}   " +
                                    "• Dep. inalámbrica: ${if (!rep.wirelessDebugSupported) "Android <11" else if (rep.wirelessDebugEnabled) "Activa" else "Inactiva"}",
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                // Alerta de seguridad si algún paquete de cuentas quedó pendiente de restaurar
                if (pendingRestore.isNotEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF7B241C)),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Restauración de cuentas pendiente (${pendingRestore.size})",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp
                            )
                            Button(
                                onClick = {
                                    provisioningScope.launch {
                                        withContext(Dispatchers.Main) {
                                            if (dialogAlive.get()) isBusy = true
                                        }
                                        val rem = MultimediaDeviceOwnerActivator.restoreAccounts(appContext)
                                        withContext(Dispatchers.Main) {
                                            if (!dialogAlive.get()) return@withContext
                                            pendingRestore = rem.toSet()
                                            isBusy = false
                                        }
                                    }
                                },
                                enabled = !isBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = accentGold,
                                    contentColor = navyDark
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Reactivar paquetes de cuentas ahora", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                if (isBusy) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(color = accentGold, modifier = Modifier.size(28.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = if (isWaitingForToggle) {
                                "Esperando que abras Depuración USB (puerto 5555)…"
                            } else {
                                "Procesando…"
                            },
                            color = Color.White,
                            fontSize = 13.sp
                        )
                    }
                }

                val preferWirelessFirst = WirelessDebugLocator.isSupported() &&
                    probeReport?.rootAvailable != true &&
                    probeReport?.adbOpenPort == null

                val activateButton: @Composable () -> Unit = {
                    Button(
                        onClick = { runActivation() },
                        enabled = !isBusy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accentGold,
                            contentColor = navyDark
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "⚡ Activar Device Owner Ahora",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                }

                val wirelessCard: @Composable () -> Unit = {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = navyCard),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "📡 Android 11+: Depuración inalámbrica (Sin PC)",
                                color = accentGold,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Text(
                                text = "Requisito: Wi-Fi conectado y Opciones de desarrollador activadas (Ajustes → Acerca del teléfono → 7 toques en Número de compilación).\n" +
                                    "1. Tocá el botón de abajo para iniciar la notificación interactiva y abrir Opciones de Desarrollador.\n" +
                                    "2. Activá «Depuración inalámbrica» y entrá en «Emparejar dispositivo con código de vinculación».\n" +
                                    "3. Sin salir de Ajustes, bajá la barra de notificaciones, tocá «Ingresar código», escribí los 6 dígitos y enviá.\n" +
                                    "Si no detecta el puerto automáticamente, escribí «PUERTO CÓDIGO» (ej. 37451 123456).",
                                color = Color.White.copy(alpha = 0.82f),
                                fontSize = 12.sp
                            )

                            if (wirelessState.statusMessage.isNotBlank() &&
                                wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                            ) {
                                Text(
                                    text = wirelessState.statusMessage,
                                    color = when (wirelessState.phase) {
                                        WirelessProvisioningState.Phase.SUCCEEDED -> okGreen
                                        WirelessProvisioningState.Phase.ERROR -> alertRed
                                        else -> Color.White
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp
                                )
                            }
                            if (!wirelessState.errorMessage.isNullOrBlank() &&
                                wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                            ) {
                                Text(
                                    text = wirelessState.errorMessage!!,
                                    color = alertRed,
                                    fontSize = 11.sp
                                )
                            }

                            Button(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.POST_NOTIFICATIONS
                                        ) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        notificationPermissionLauncher.launch(
                                            Manifest.permission.POST_NOTIFICATIONS
                                        )
                                    } else {
                                        launchWirelessPairingFlow()
                                    }
                                },
                                enabled = !isBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = accentGold,
                                    contentColor = navyDark
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "📡 Iniciar emparejamiento inalámbrico",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }

                            if (wirelessState.serviceRunning &&
                                wirelessState.mode == WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                            ) {
                                Text(
                                    text = "Alternativa en pantalla dividida / sin notificación:",
                                    color = Color.White.copy(alpha = 0.7f),
                                    fontSize = 11.sp
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = manualCodeInput,
                                        onValueChange = { value ->
                                            if (value.length <= 6 && value.all { it.isDigit() }) {
                                                manualCodeInput = value
                                            }
                                        },
                                        label = { Text("Código 6 díg.", fontSize = 11.sp) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = Color.White,
                                            unfocusedTextColor = Color.White,
                                            focusedBorderColor = accentGold,
                                            unfocusedBorderColor = Color.White.copy(alpha = 0.35f)
                                        ),
                                        modifier = Modifier.weight(1.2f)
                                    )
                                    OutlinedTextField(
                                        value = manualPortInput,
                                        onValueChange = { value ->
                                            if (value.length <= 5 && value.all { it.isDigit() }) {
                                                manualPortInput = value
                                            }
                                        },
                                        label = { Text("Puerto", fontSize = 11.sp) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = Color.White,
                                            unfocusedTextColor = Color.White,
                                            focusedBorderColor = accentGold,
                                            unfocusedBorderColor = Color.White.copy(alpha = 0.35f)
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            val parsedPort = manualPortInput.toIntOrNull()
                                            AdbPairingNotificationService.submitCode(
                                                context = appContext,
                                                code = manualCodeInput,
                                                manualPort = parsedPort,
                                                mode = WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                                            )
                                        },
                                        enabled = manualCodeInput.isNotBlank(),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF27AE60),
                                            contentColor = Color.White
                                        ),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Emparejar y activar", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    TextButton(
                                        onClick = { AdbPairingNotificationService.stop(appContext) }
                                    ) {
                                        Text("Detener", color = alertRed, fontSize = 12.sp)
                                    }
                                }
                                if (wirelessState.connectPort != null) {
                                    TextButton(
                                        onClick = {
                                            AdbPairingNotificationService.connectExisting(
                                                context = appContext,
                                                mode = WirelessProvisioningState.Mode.ACTIVATE_DEVICE_OWNER
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            "Ya emparejé antes · Conectar al puerto ${wirelessState.connectPort}",
                                            color = accentGold,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (preferWirelessFirst) {
                    wirelessCard()
                    activateButton()
                } else {
                    activateButton()
                    if (WirelessDebugLocator.isSupported()) {
                        wirelessCard()
                    }
                }

                // Paso guiado para abrir el puerto 5555 sin PC
                Card(
                    colors = CardDefaults.cardColors(containerColor = navyCard),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "¿El puerto 5555 figura Cerrado? Ábrelo sin PC en 2 pasos:",
                            color = accentGold,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Text(
                            text = "1. Toca «Preparar puerto 5555 y abrir Opciones de Desarrollador».\n" +
                                "2. En Opciones de Desarrollador, APAGA y vuelve a ENCENDER «Depuración por USB» (o activa «Depuración por red / TCP»). Al volver, LockSuite se activará solo.",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 12.sp
                        )
                        Button(
                            onClick = {
                                activeClassicJob?.cancel()
                                activeClassicJob = provisioningScope.launch {
                                    withContext(Dispatchers.Main) {
                                        if (!dialogAlive.get()) return@withContext
                                        isBusy = true
                                        isWaitingForToggle = true
                                        statusTitle = "Preparando propiedad TCP 5555…"
                                    }
                                    when (val prep = ClassicAdbChannelOpener.prepareClassicPort(appContext, 5555)) {
                                        is ClassicAdbChannelOpener.PrepOutcome.AlreadyOpen -> {
                                            withContext(Dispatchers.Main) {
                                                if (dialogAlive.get()) isWaitingForToggle = false
                                            }
                                            runActivation(prep.port)
                                        }
                                        is ClassicAdbChannelOpener.PrepOutcome.OpenedViaRoot -> {
                                            withContext(Dispatchers.Main) {
                                                if (dialogAlive.get()) isWaitingForToggle = false
                                            }
                                            runActivation(prep.port)
                                        }
                                        is ClassicAdbChannelOpener.PrepOutcome.WaitingForUsbDebuggingToggle -> {
                                            withContext(Dispatchers.Main) {
                                                if (!dialogAlive.get()) return@withContext
                                                statusTitle = "Apaga y vuelve a encender «Depuración por USB»"
                                                statusDetail = "Vigilando el puerto local 5555 durante 5 minutos…"
                                                AdbPairingNotificationService.openDeveloperSettings(context)
                                            }
                                            val opened = ClassicAdbChannelOpener.waitForLoopbackPort(
                                                port = prep.port,
                                                timeoutMs = 300_000L
                                            )
                                            withContext(Dispatchers.Main) {
                                                if (dialogAlive.get()) isWaitingForToggle = false
                                            }
                                            if (opened) {
                                                runActivation(prep.port)
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    if (!dialogAlive.get()) return@withContext
                                                    statusTitle = "Tiempo de espera agotado"
                                                    statusDetail = "El puerto 5555 no se abrió. Verifica en Opciones de Desarrollador si el equipo tiene «ADB sobre red» o «Depuración inalámbrica»."
                                                    isBusy = false
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            enabled = !isBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A3647),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "🔧 Preparar puerto 5555 y abrir Opciones de Desarrollador",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                // Fila inferior de botones
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(
                        onClick = { refreshProbe() },
                        enabled = !isBusy
                    ) {
                        Text("Volver a comprobar", color = accentGold)
                    }
                    TextButton(
                        onClick = {
                            if (isWaitingForToggle) {
                                activeClassicJob?.cancel()
                                activeClassicJob = null
                                isWaitingForToggle = false
                                isBusy = false
                                statusTitle = "Espera cancelada"
                                statusDetail = ""
                            } else {
                                onDismiss()
                            }
                        },
                        enabled = !isBusy || isWaitingForToggle
                    ) {
                        Text(if (isWaitingForToggle) "Cancelar espera" else "Cerrar", color = Color.White.copy(alpha = 0.8f))
                    }
                }
            }
        }
    }
}
