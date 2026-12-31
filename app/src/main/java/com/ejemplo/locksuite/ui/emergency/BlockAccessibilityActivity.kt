package com.ejemplo.locksuite.ui.emergency

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.service.LockSuiteAccessibilityService
import com.ejemplo.locksuite.util.LocaleManager
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

class BlockAccessibilityActivity : ComponentActivity() {

    companion object {
        /** ¿Está adelante ahora mismo? El Watchdog la vuelve a abrir cada 5 s: si ya se ve, no hace falta (31/12/2026, B.173). */
        @Volatile
        var inFront = false
            private set
    }

    override fun onResume() {
        super.onResume()
        inFront = true
    }

    override fun onPause() {
        inFront = false
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.ejemplo.locksuite.diag.DiagLog.firstEntry("pantalla BlockAccessibilityActivity")

        // Prevenir capturas de pantalla o grabaciones (H12)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        // Bloquear botón atrás
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // No hacer nada - no se permite salir
            }
        })

        setContent {
            BlockAccessibilityScreen()
        }
    }
}

@Composable
fun BlockAccessibilityScreen() {
    val context = LocalContext.current
    val alertDarkRed = Color(0xFF7B241C)
    val accentYellow = Color(0xFFF1C40F)
    var isZombie by remember { mutableStateOf(com.ejemplo.locksuite.util.AccessibilityEnforcer.isZombie(context)) }
    // Android 7 a 9: hay un caso en que ni LockSuite ni el usuario pueden volver a prenderla sin reiniciar.
    var needsReboot by remember { mutableStateOf(com.ejemplo.locksuite.util.AccessibilityZombieHealer.needsReboot()) }

    // Verificar si el servicio está realmente corriendo (Settings.Secure + proceso vivo / instancia)
    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        return try {
            com.ejemplo.locksuite.util.AccessibilityEnforcer.isServiceRunning(context)
        } catch (_: Exception) {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val shortId = "com.ejemplo.locksuite/.service.LockSuiteAccessibilityService"
            val longId = "com.ejemplo.locksuite/com.ejemplo.locksuite.service.LockSuiteAccessibilityService"
            enabledServices.contains(shortId) || enabledServices.contains(longId)
        }
    }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                if (isAccessibilityServiceEnabled(context)) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val policyManager = PolicyManager(context)
                        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                        // Restaurar navegadores solo si fueron suspendidos por el watchdog
                        if (prefs.getBoolean("browsers_suspended_by_watchdog", false)) {
                            policyManager.setBrowsersSuspended(false)
                            prefs.edit().remove("browsers_suspended_by_watchdog").apply()
                        }
                    }
                    Toast.makeText(context, "Servicio de accesibilidad activado.", Toast.LENGTH_SHORT).show()
                    (context as? Activity)?.finish()
                    break
                } else {
                    isZombie = com.ejemplo.locksuite.util.AccessibilityEnforcer.isZombie(context)
                    needsReboot = com.ejemplo.locksuite.util.AccessibilityZombieHealer.needsReboot()
                }
                delay(1000L)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(alertDarkRed)
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = (if (isZombie) LocaleManager.t("block_acc_zombie_title") else LocaleManager.t("block_acc_title")).uppercase(),
            color = accentYellow,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        
        Spacer(modifier = Modifier.height(20.dp))
        
        Text(
            text = LocaleManager.t(
                when {
                    isZombie && needsReboot -> "block_acc_reboot_desc"
                    isZombie -> "block_acc_zombie_desc"
                    else -> "block_acc_desc"
                }
            ),
            color = Color.White,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        
        Spacer(modifier = Modifier.height(32.dp))

        if (isZombie && needsReboot) {
            Button(
                onClick = {
                    try {
                        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                        dpm.reboot(ComponentName(context, com.ejemplo.locksuite.receiver.DeviceAdminReceiver::class.java))
                    } catch (e: Exception) {   // en plena llamada Android no deja reiniciar
                        Toast.makeText(context, LocaleManager.t("block_acc_reboot_fail"), Toast.LENGTH_LONG).show()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentYellow,
                    contentColor = alertDarkRed
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
            ) {
                Text(
                    text = LocaleManager.t("block_acc_reboot_btn").uppercase(),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        Button(
            onClick = {
                // Pausar temporalmente el re-lanzamiento de la pantalla roja por 60 segundos para permitir la navegación en Ajustes
                com.ejemplo.locksuite.service.WatchdogForegroundService.temporaryPauseUntil = 
                    android.os.SystemClock.elapsedRealtime() + 60 * 1000L
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (e: Exception) {
                    e.printStackTrace()
                    Toast.makeText(context, "Error al abrir Ajustes", Toast.LENGTH_SHORT).show()
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = accentYellow,
                contentColor = alertDarkRed
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
        ) {
            Text(
                text = LocaleManager.t("block_acc_btn").uppercase(),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Botón de llamada de emergencia: esta pantalla bloquea el botón Atrás y se
        // relanza sola cada 15s mientras la Accesibilidad esté apagada, así que
        // necesita una salida real para poder llamar a emergencias si hace falta.
        TextButton(
            onClick = {
                // Pausar temporalmente el re-lanzamiento de la pantalla roja por 120 s para permitir la llamada.
                com.ejemplo.locksuite.service.WatchdogForegroundService.temporaryPauseUntil =
                    android.os.SystemClock.elapsedRealtime() + 120 * 1000L
                try {
                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(dialIntent)
                } catch (e: Exception) {
                    e.printStackTrace()
                    Toast.makeText(context, "Error al abrir el marcador", Toast.LENGTH_SHORT).show()
                }
            }
        ) {
            Text(
                text = "📞 " + LocaleManager.t("emergency_call"),
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
    }
}
