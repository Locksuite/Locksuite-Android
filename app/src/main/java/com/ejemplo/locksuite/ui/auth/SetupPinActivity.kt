package com.ejemplo.locksuite.ui.auth

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.security.SessionManager
import com.ejemplo.locksuite.ui.dashboard.DashboardActivity
import com.ejemplo.locksuite.ui.theme.LockSuiteBrandBadge
import com.ejemplo.locksuite.ui.theme.LockSuiteM3Theme
import com.ejemplo.locksuite.ui.theme.LockSuitePinDots
import com.ejemplo.locksuite.ui.theme.LockSuitePinKeypad
import com.ejemplo.locksuite.ui.theme.LockSuiteThemeToggleButton
import com.ejemplo.locksuite.ui.theme.isCompactScreen
import com.ejemplo.locksuite.ui.theme.lockSuiteColors
import com.ejemplo.locksuite.util.LocaleManager
import com.ejemplo.locksuite.util.PrefsHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SetupPinActivity : ComponentActivity() {

    private val savingPin = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Proteger actividad contra capturas de pantalla/grabaciones (H12)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        LocaleManager.init(this)

        com.ejemplo.locksuite.provisioning.RomAutoEnroll.seedPinIfNeeded(this)

        // Si ya está configurado, redirigir a LoginActivity
        if (PinManager.isPinConfigured(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        // Bloquear el botón atrás
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // No hacer nada — no se puede salir del setup
            }
        })

        setContent {
            LockSuiteM3Theme {
                SetupPinScreen(
                    onPinSet = { pin ->
                        if (!savingPin.compareAndSet(false, true)) return@SetupPinScreen
                        val appCtx = applicationContext
                        lifecycleScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    PinManager.saveAdminPin(appCtx, pin)
                                }
                                Toast.makeText(
                                    this@SetupPinActivity,
                                    "PIN de Administrador configurado",
                                    Toast.LENGTH_SHORT
                                ).show()
                                SessionManager.openSession()
                                val prefs = PrefsHelper.getMdmPrefs(appCtx)
                                val nextActivity = if (
                                    !prefs.getBoolean("initial_profile_setup_done", false) &&
                                    prefs.getString("master_profile_id", "").isNullOrBlank()
                                ) {
                                    InitialProfileSetupActivity::class.java
                                } else {
                                    DashboardActivity::class.java
                                }
                                startActivity(Intent(this@SetupPinActivity, nextActivity))
                                finish()
                            } catch (e: Exception) {
                                savingPin.set(false)
                                Toast.makeText(
                                    this@SetupPinActivity,
                                    "Error al guardar el PIN: ${e.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun SetupPinScreen(onPinSet: (String) -> Unit) {
    val context = LocalContext.current
    val ls = lockSuiteColors()
    val compact = isCompactScreen()
    var isDeviceOwner by remember {
        val dpm = context.getSystemService(android.content.Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        mutableStateOf(dpm.isDeviceOwnerApp(context.packageName))
    }
    var showMultimediaDialog by remember { mutableStateOf(false) }

    var pin1 by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") }
    var isConfirming by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf("") }

    val activePin = if (isConfirming) pin2 else pin1
    val headerText = if (isConfirming) "Confirma el PIN" else "Crea tu PIN de Administrador"
    val subtext = if (isConfirming) "Ingresa el mismo PIN para confirmar" else "El PIN debe tener entre 4 y 16 dígitos"

    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(100L)
        try {
            focusRequester.requestFocus()
        } catch (_: Exception) {
        }
    }

    fun handleConfirm() {
        errorMessage = ""
        if (!isConfirming) {
            if (pin1.length !in 4..16) {
                errorMessage = "El PIN debe tener entre 4 y 16 dígitos"
            } else if (PinManager.isTrivialPin(pin1)) {
                errorMessage = "PIN muy débil (no use secuencias o dígitos idénticos)"
            } else {
                isConfirming = true
            }
        } else {
            if (pin1 == pin2) {
                onPinSet(pin1)
            } else {
                errorMessage = "Los PINs no coinciden. Intente de nuevo."
                isConfirming = false
                pin1 = ""
                pin2 = ""
            }
        }
    }

    fun handleDigit(digit: String) {
        errorMessage = ""
        val current = if (isConfirming) pin2 else pin1
        if (current.length < 16) {
            if (isConfirming) pin2 += digit else pin1 += digit
        }
    }

    fun handleBackspace() {
        errorMessage = ""
        if (isConfirming) {
            if (pin2.isNotEmpty()) pin2 = pin2.dropLast(1)
        } else {
            if (pin1.isNotEmpty()) pin1 = pin1.dropLast(1)
        }
    }

    fun handleClear() {
        errorMessage = ""
        if (isConfirming) pin2 = "" else pin1 = ""
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ls.bg)
            .verticalScroll(scrollState)
            .focusRequester(focusRequester)
            .focusable()
            .onKeyEvent { keyEvent ->
                if (keyEvent.type == KeyEventType.KeyDown) {
                    errorMessage = ""
                    when (keyEvent.key) {
                        Key.Backspace -> {
                            handleBackspace()
                            true
                        }
                        Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> {
                            handleConfirm()
                            true
                        }
                        Key.Escape -> {
                            handleClear()
                            true
                        }
                        else -> {
                            val codePoint = keyEvent.utf16CodePoint
                            if (codePoint > 0) {
                                val char = codePoint.toChar()
                                when {
                                    char.isDigit() -> {
                                        handleDigit(char.toString())
                                        true
                                    }
                                    char == 'c' || char == 'C' -> {
                                        handleClear()
                                        true
                                    }
                                    else -> false
                                }
                            } else {
                                false
                            }
                        }
                    }
                } else {
                    false
                }
            }
            .padding(horizontal = if (compact) 16.dp else 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            LockSuiteThemeToggleButton(context = context)
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LockSuiteBrandBadge(size = if (compact) 52.dp else 64.dp, filled = true)
            Text(
                text = "LockSuite MDM",
                color = ls.acc,
                fontSize = if (compact) 22.sp else 26.sp,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center
            )
            Text(
                text = headerText,
                color = ls.ink,
                fontSize = if (compact) 17.sp else 20.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            Text(
                text = subtext,
                color = ls.muted,
                fontSize = if (compact) 12.sp else 14.sp,
                textAlign = TextAlign.Center
            )
            if (errorMessage.isNotEmpty()) {
                Text(
                    text = errorMessage,
                    color = ls.danger,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        LockSuitePinDots(
            length = activePin.length,
            minSlots = 4,
            onBackspace = ::handleBackspace
        )

        LockSuitePinKeypad(
            compact = compact,
            onDigit = ::handleDigit,
            onClear = ::handleClear,
            onConfirm = ::handleConfirm
        )

        if (!isDeviceOwner && !com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
            OutlinedButton(
                onClick = { showMultimediaDialog = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ls.acc),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Instalación fácil (Multimedia / Sin PC)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        }

        if (!com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode()) {
            TextButton(
                onClick = {
                    try {
                        val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(dialIntent)
                    } catch (_: Exception) {
                        Toast.makeText(context, "Error al abrir el marcador", Toast.LENGTH_SHORT).show()
                    }
                }
            ) {
                Text(
                    text = LocaleManager.t("emergency_call"),
                    color = ls.muted,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (showMultimediaDialog) {
            com.ejemplo.locksuite.ui.provisioning.MultimediaProvisioningDialog(
                onDismiss = { showMultimediaDialog = false },
                onActivated = {
                    isDeviceOwner = true
                    showMultimediaDialog = false
                    Toast.makeText(context, "¡Device Owner activado con éxito!", Toast.LENGTH_LONG).show()
                }
            )
        }
    }
}
