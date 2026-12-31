package com.ejemplo.locksuite.ui.emergency

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.repeatOnLifecycle
import com.ejemplo.locksuite.mdm.DeviceRelease
import com.ejemplo.locksuite.security.LockoutState
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.security.SosRelease
import com.ejemplo.locksuite.ui.verification.GoogleQrScannerScreen
import com.ejemplo.locksuite.util.LocaleManager
import com.ejemplo.locksuite.util.QrEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class EmergencyActivity : ComponentActivity() {

    private val purging = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Proteger actividad contra capturas de pantalla/grabaciones (H12)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        setContent {
            com.ejemplo.locksuite.ui.theme.LockSuiteM3Theme {
                EmergencyScreen(
                    onPurgeSuccess = {
                        executeFullPurge()
                    }
                )
            }
        }
    }

    private fun executeFullPurge() {
        if (!purging.compareAndSet(false, true)) return
        val appCtx = applicationContext

        Toast.makeText(appCtx, "Iniciando purga total de políticas...", Toast.LENGTH_LONG).show()

        Thread({
            val released = try {
                DeviceRelease.releaseAndPrepareUninstall(appCtx, promptUninstall = false)
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }

            runOnUiThread {
                val msg = if (released) {
                    "Purga de emergencia completa. Dispositivo liberado."
                } else {
                    purging.set(false)
                    "No se pudo completar la purga (revise estado de Device Owner)."
                }
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                if (released && !isFinishing && !isDestroyed) {
                    finishAffinity()
                }
            }
        }, "EmergencyPurge").start()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmergencyScreen(onPurgeSuccess: () -> Unit) {
    val context = LocalContext.current
    var inputPassword by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var lockoutTimeRemaining by remember { mutableLongStateOf(0L) }
    var verifying by remember { mutableStateOf(false) }
    val verifyScope = rememberCoroutineScope()

    // Sección secundaria SOS sin conexión (Ed25519)
    val sosConfigured = remember { SosRelease.isConfigured() }
    var sosExpanded by remember { mutableStateOf(false) }
    var sosRefresh by remember { mutableIntStateOf(0) }
    var sosChallengeText by remember { mutableStateOf("") }
    var sosDictation by remember { mutableStateOf("") }
    var sosQr by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var sosLockoutRemaining by remember { mutableLongStateOf(0L) }
    var sosError by remember { mutableStateOf("") }
    var showSosScanner by remember { mutableStateOf(false) }
    var showSosPasteDialog by remember { mutableStateOf(false) }
    var sosPasteInput by remember { mutableStateOf("") }
    var verifyingSos by remember { mutableStateOf(false) }

    LaunchedEffect(sosConfigured, sosExpanded, sosRefresh) {
        if (sosConfigured && sosExpanded) {
            val (chal, dict, bmp) = withContext(Dispatchers.IO) {
                val c = SosRelease.challengeText(context)
                val d = SosRelease.challengeDictation(context)
                val q = QrEncoder.encode(c, 640)
                Triple(c, d, q)
            }
            sosChallengeText = chal
            sosDictation = dict
            sosQr = bmp
        }
    }

    fun updateLockoutState() {
        when (val state = PinManager.getLockoutState(context)) {
            is LockoutState.Locked -> {
                lockoutTimeRemaining = state.remainingMs
                errorMessage = LocaleManager.t("entry_blocked") + " ${state.remainingMs / 1000}s"
            }
            LockoutState.Open -> {
                lockoutTimeRemaining = 0
                if (errorMessage.startsWith(LocaleManager.t("entry_blocked"))) {
                    errorMessage = ""
                }
            }
        }
        if (sosConfigured) {
            when (val sState = SosRelease.lockoutState(context)) {
                is LockoutState.Locked -> {
                    sosLockoutRemaining = sState.remainingMs
                    sosError = "SOS bloqueado. Reintentá en ${sState.remainingMs / 1000}s"
                }
                LockoutState.Open -> {
                    sosLockoutRemaining = 0
                    if (sosError.startsWith("SOS bloqueado.")) {
                        sosError = ""
                    }
                }
            }
        }
    }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                updateLockoutState()
                if (lockoutTimeRemaining > 0 || sosLockoutRemaining > 0) {
                    delay(1000L)
                } else {
                    delay(3000L)
                }
            }
        }
    }

    fun verifySos(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || verifyingSos || sosLockoutRemaining > 0) return
        showSosScanner = false
        showSosPasteDialog = false
        verifyingSos = true
        sosError = ""
        verifyScope.launch {
            val result = withContext(Dispatchers.IO) {
                SosRelease.verifyResponse(context, trimmed)
            }
            verifyingSos = false
            when (result) {
                is SosRelease.Result.Success -> onPurgeSuccess()
                is SosRelease.Result.Locked -> {
                    sosLockoutRemaining = result.remainingMs
                    sosError = "SOS bloqueado. Reintentá en ${result.remainingMs / 1000}s"
                }
                is SosRelease.Result.Failed -> {
                    sosError = when (result.reason) {
                        SosRelease.FailReason.BAD_FORMAT -> "Formato inválido. Debe comenzar con LSOS1R:."
                        SosRelease.FailReason.NO_CHALLENGE -> "No hay un desafío activo. Regenerá el QR."
                        SosRelease.FailReason.NONCE_MISMATCH,
                        SosRelease.FailReason.DEVICE_MISMATCH -> "La respuesta no corresponde a este equipo."
                        SosRelease.FailReason.EXPIRED -> {
                            sosRefresh++
                            "El desafío venció y fue renovado. Firmá el nuevo QR."
                        }
                        SosRelease.FailReason.BAD_SIGNATURE -> "Firma inválida."
                        SosRelease.FailReason.NOT_CONFIGURED -> "SOS no configurado en esta versión."
                    }
                }
            }
        }
    }

    if (showSosScanner) {
        GoogleQrScannerScreen(
            acceptRawPrefix = SosRelease.RESPONSE_PREFIX,
            onVerificationUrl = { verifySos(it) },
            onCancel = { showSosScanner = false }
        )
        return
    }

    val ls = com.ejemplo.locksuite.ui.theme.lockSuiteColors()
    val alertDarkRed = Color(0xFF7B1D1D)
    val alertDeepRed = Color(0xFF450A0A)
    val accentYellow = Color(0xFFF5C438)

    if (showSosPasteDialog) {
        AlertDialog(
            onDismissRequest = { showSosPasteDialog = false },
            containerColor = ls.surface,
            shape = RoundedCornerShape(24.dp),
            title = {
                Text("Pegar respuesta SOS", color = ls.ink, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Pegá el código firmado que empieza con LSOS1R:.",
                        color = ls.muted,
                        fontSize = 13.sp
                    )
                    OutlinedTextField(
                        value = sosPasteInput,
                        onValueChange = { sosPasteInput = it },
                        placeholder = { Text("LSOS1R:...") },
                        singleLine = false,
                        maxLines = 4,
                        shape = RoundedCornerShape(14.dp),
                        colors = com.ejemplo.locksuite.ui.theme.lockSuiteTextFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !verifyingSos && sosPasteInput.isNotBlank(),
                    onClick = {
                        val payload = sosPasteInput
                        sosPasteInput = ""
                        verifySos(payload)
                    }
                ) {
                    Text("Verificar SOS", color = ls.acc, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSosPasteDialog = false }) {
                    Text("Cancelar", color = ls.muted)
                }
            }
        )
    }

    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(alertDarkRed, alertDeepRed)
                )
            )
            .imePadding()
            .verticalScroll(scrollState)
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // Encabezado
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = Color.Black.copy(alpha = 0.24f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = LocaleManager.t("emerg_title"),
                    color = accentYellow,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (LocaleManager.getLang() == "he") "אזהרה" else if (LocaleManager.getLang() == "en") "WARNING" else "ADVERTENCIA",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = LocaleManager.t("emerg_warning"),
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Campo de entrada de contraseña QWERTY seguro (principal — intacto)
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            OutlinedTextField(
                value = inputPassword,
                onValueChange = {
                    inputPassword = it
                    errorMessage = ""
                },
                enabled = lockoutTimeRemaining <= 0,
                label = { Text(LocaleManager.t("emerg_pin"), color = Color.White.copy(alpha = 0.88f)) },
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = accentYellow,
                    unfocusedBorderColor = Color.White.copy(alpha = 0.5f),
                    focusedLabelColor = accentYellow,
                    unfocusedLabelColor = Color.White.copy(alpha = 0.85f),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    disabledTextColor = Color.White.copy(alpha = 0.45f),
                    disabledBorderColor = Color.White.copy(alpha = 0.2f),
                    disabledLabelColor = Color.White.copy(alpha = 0.45f),
                    cursorColor = accentYellow
                ),
                trailingIcon = {
                    val label = if (passwordVisible) {
                        if (LocaleManager.getLang() == "he") "הסתר" else if (LocaleManager.getLang() == "en") "HIDE" else "OCULTAR"
                    } else {
                        if (LocaleManager.getLang() == "he") "הצג" else if (LocaleManager.getLang() == "en") "SHOW" else "MOSTRAR"
                    }
                    TextButton(onClick = { passwordVisible = !passwordVisible }, enabled = lockoutTimeRemaining <= 0) {
                        Text(
                            text = label,
                            color = if (lockoutTimeRemaining <= 0) accentYellow else Color.White.copy(alpha = 0.4f),
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (errorMessage.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = errorMessage,
                    color = accentYellow,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Botón de ejecución (principal — intacto)
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    if (inputPassword.isNotEmpty() && lockoutTimeRemaining <= 0 && !verifying) {
                        val pwd = inputPassword
                        verifying = true
                        verifyScope.launch {
                            val result = try {
                                withContext(Dispatchers.IO) {
                                    PinManager.tryMasterPassword(context.applicationContext, pwd)
                                }
                            } finally {
                                verifying = false
                            }
                            when (result) {
                                PinManager.AttemptResult.Success -> onPurgeSuccess()
                                is PinManager.AttemptResult.Wrong -> {
                                    inputPassword = ""
                                    errorMessage = LocaleManager.t("incorrect_pin") + "${result.remainingAttempts}"
                                }
                                is PinManager.AttemptResult.Locked -> {
                                    inputPassword = ""
                                    updateLockoutState()
                                }
                            }
                        }
                    }
                },
                enabled = lockoutTimeRemaining <= 0 && !verifying,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentYellow,
                    contentColor = alertDeepRed,
                    disabledContainerColor = Color.White.copy(alpha = 0.25f),
                    disabledContentColor = Color.White.copy(alpha = 0.55f)
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Text(
                    text = LocaleManager.t("emerg_wipe"),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            TextButton(
                onClick = {
                    try {
                        val dialIntent = android.content.Intent(android.content.Intent.ACTION_DIAL).apply {
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(dialIntent)
                    } catch (e: Exception) {
                        e.printStackTrace()
                        Toast.makeText(context, "Error al abrir el marcador", Toast.LENGTH_SHORT).show()
                    }
                }
            ) {
                Text(
                    text = LocaleManager.t("emergency_call"),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
        }

        // Alternativa secundaria: Liberación SOS sin conexión (Ed25519)
        if (sosConfigured) {
            Surface(
                color = Color.Black.copy(alpha = 0.28f),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    TextButton(
                        onClick = { sosExpanded = !sosExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = (if (sosExpanded) "▾ " else "▸ ") + "Liberación SOS sin conexión (Ed25519)",
                            color = accentYellow,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }

                    if (sosExpanded) {
                        Text(
                            text = "Alternativa offline si no tenés el código de recuperación: mostrá este QR al soporte para recibir una respuesta firmada LSOS1R: de un solo uso.",
                            color = Color.White.copy(alpha = 0.82f),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )

                        sosQr?.let { qr ->
                            Image(
                                bitmap = qr,
                                contentDescription = "Desafío SOS",
                                modifier = Modifier
                                    .size(216.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White)
                                    .padding(8.dp)
                            )
                        }

                        if (sosDictation.isNotEmpty()) {
                            SelectionContainer {
                                Text(
                                    text = sosDictation,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                enabled = sosChallengeText.isNotEmpty(),
                                onClick = {
                                    try {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("LockSuite SOS Challenge", sosChallengeText))
                                        Toast.makeText(context, "Desafío LSOS1C copiado", Toast.LENGTH_SHORT).show()
                                    } catch (_: Exception) {}
                                }
                            ) {
                                Text("Copiar desafío", color = Color.White, fontSize = 13.sp)
                            }
                            TextButton(
                                enabled = sosLockoutRemaining <= 0 && !verifyingSos,
                                onClick = {
                                    verifyScope.launch {
                                        withContext(Dispatchers.IO) { SosRelease.regenerate(context) }
                                        sosError = ""
                                        sosRefresh++
                                    }
                                }
                            ) {
                                Text(
                                    "Regenerar",
                                    color = if (sosLockoutRemaining <= 0) accentYellow else Color.White.copy(alpha = 0.4f),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }

                        if (sosError.isNotEmpty()) {
                            Text(
                                text = sosError,
                                color = accentYellow,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                        }

                        Button(
                            onClick = { if (sosLockoutRemaining <= 0 && !verifyingSos) { sosError = ""; showSosScanner = true } },
                            enabled = sosLockoutRemaining <= 0 && !verifyingSos,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentYellow,
                                contentColor = alertDeepRed
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Escanear respuesta QR", fontWeight = FontWeight.Bold)
                        }

                        OutlinedButton(
                            onClick = { if (sosLockoutRemaining <= 0 && !verifyingSos) { sosError = ""; showSosPasteDialog = true } },
                            enabled = sosLockoutRemaining <= 0 && !verifyingSos,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Pegar código LSOS1R:", color = Color.White, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}
