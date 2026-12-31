package com.ejemplo.locksuite.ui.auth

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ejemplo.locksuite.mdm.EnrollmentProfiles
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.security.SessionManager
import com.ejemplo.locksuite.ui.dashboard.DashboardActivity
import com.ejemplo.locksuite.ui.theme.LockSuiteBrandBadge
import com.ejemplo.locksuite.ui.theme.LockSuiteFilterChip
import com.ejemplo.locksuite.ui.theme.LockSuiteM3Theme
import com.ejemplo.locksuite.ui.theme.LockSuiteStatusPill
import com.ejemplo.locksuite.ui.theme.LockSuiteThemeToggleButton
import com.ejemplo.locksuite.ui.theme.isCompactScreen
import com.ejemplo.locksuite.ui.theme.lockSuiteColors
import com.ejemplo.locksuite.util.LocaleManager
import com.ejemplo.locksuite.util.PrefsHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class OnboardingProfileOption(
    val id: String,
    val title: String,
    val summary: String,
    val badge: String? = null,
    val recommended: Boolean = false
)

/**
 * Pantalla guiada post-PIN inspirada en Mikud: permite elegir el perfil inicial de LockSuite
 * (Trabajo, Kosher Estricto, Lite, Solo Llamadas, Base Mínima), activar un Período de Gracia
 * o bien omitir para configurar todo manualmente desde el panel.
 */
class InitialProfileSetupActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        LocaleManager.init(this)

        if (!SessionManager.isActive()) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (dpm.isDeviceOwnerApp(packageName)) {
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // Usar el botón explícito "Omitir por ahora" si no se desea aplicar un perfil.
                }
            })
        }

        setContent {
            LockSuiteM3Theme {
                InitialProfileSetupScreen(
                    onFinished = {
                        PrefsHelper.getMdmPrefs(applicationContext).edit()
                            .putBoolean("initial_profile_setup_done", true)
                            .apply()
                        startActivity(Intent(this, DashboardActivity::class.java))
                        finish()
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InitialProfileSetupScreen(
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val ls = lockSuiteColors()
    val compact = isCompactScreen()
    val scope = rememberCoroutineScope()
    val policyManager = remember { PolicyManager(context) }

    val options = remember {
        listOf(
            OnboardingProfileOption(
                id = EnrollmentProfiles.LEVEL_WORK,
                title = "Trabajo",
                summary = "Apps esenciales y Tienda nivel Trabajo, con filtros de WebView, DNS e imágenes activos.",
                badge = "Recomendado",
                recommended = true
            ),
            OnboardingProfileOption(
                id = EnrollmentProfiles.LEVEL_STRICT,
                title = "Kosher Estricto",
                summary = "Máxima protección: Tienda Kosher, sin navegadores, sin redes ni contenido abierto."
            ),
            OnboardingProfileOption(
                id = EnrollmentProfiles.LEVEL_LITE,
                title = "Lite",
                summary = "Protección equilibrada con Tienda ampliada para mayor flexibilidad diaria."
            ),
            OnboardingProfileOption(
                id = EnrollmentProfiles.LEVEL_CALLS_ONLY,
                title = "Solo Llamadas",
                summary = "Launcher kosher minimalista orientado únicamente a llamadas y utilidades básicas."
            ),
            OnboardingProfileOption(
                id = EnrollmentProfiles.LEVEL_BASE,
                title = "Base Mínima",
                summary = "Protección básica de seguridad del equipo sin cerrar en exceso las apps."
            )
        )
    }

    val graceDurations = remember {
        listOf(
            "2 h" to 2L * 60 * 60 * 1000L,
            "1 día" to 24L * 60 * 60 * 1000L,
            "2 días" to 2L * 24 * 60 * 60 * 1000L,
            "3 días" to 3L * 24 * 60 * 60 * 1000L
        )
    }

    var selectedProfileId by remember { mutableStateOf(EnrollmentProfiles.LEVEL_WORK) }
    var selectedGraceMs by remember { mutableLongStateOf(2L * 24 * 60 * 60 * 1000L) }
    var busy by remember { mutableStateOf(false) }

    fun applyProfile(profileId: String, grace: Boolean = false) {
        if (busy) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    if (grace) {
                        policyManager.applyMasterProfile(
                            EnrollmentProfiles.LEVEL_GRACE,
                            graceDurationMs = selectedGraceMs
                        )
                    } else {
                        policyManager.applyMasterProfile(profileId)
                    }
                } catch (_: Throwable) {
                    false
                }
            }
            busy = false
            if (ok) {
                Toast.makeText(
                    context,
                    LocaleManager.t(
                        if (grace) "Período de gracia activado correctamente."
                        else "Perfil inicial aplicado correctamente."
                    ),
                    Toast.LENGTH_SHORT
                ).show()
                onFinished()
            } else {
                Toast.makeText(
                    context,
                    LocaleManager.t("No se pudo aplicar el perfil. Verificá que LockSuite sea Device Owner."),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    val hPad = if (compact) 12.dp else 18.dp

    Scaffold(
        containerColor = ls.bg,
        bottomBar = {
            Surface(
                color = ls.surface,
                shadowElevation = if (ls.isDark) 0.dp else 6.dp
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = ls.line, thickness = 0.7.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad, vertical = if (compact) 10.dp else 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Button(
                            onClick = { applyProfile(selectedProfileId, grace = false) },
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ls.acc,
                                contentColor = ls.onAcc
                            ),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(if (compact) 46.dp else 52.dp)
                        ) {
                            if (busy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = ls.onAcc
                                )
                            } else {
                                Text(
                                    text = LocaleManager.t("Aplicar perfil y continuar"),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = if (compact) 14.sp else 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        TextButton(
                            onClick = { onFinished() },
                            enabled = !busy,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        ) {
                            Text(
                                text = LocaleManager.t("Omitir por ahora"),
                                color = ls.muted,
                                fontSize = if (compact) 12.sp else 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = hPad, vertical = if (compact) 12.dp else 18.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp)
        ) {
            item(key = "header") {
                Surface(
                    shape = RoundedCornerShape(if (compact) 22.dp else 26.dp),
                    color = ls.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(ls.heroBrush)
                            .padding(if (compact) 14.dp else 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp)
                    ) {
                        LockSuiteBrandBadge(size = if (compact) 40.dp else 48.dp, filled = true)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = LocaleManager.t("Configuración inicial"),
                                color = ls.heroInk,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = if (compact) 17.sp else 20.sp,
                                lineHeight = if (compact) 21.sp else 25.sp
                            )
                            Text(
                                text = LocaleManager.t("Elegí un perfil base para proteger este equipo. Podés ajustarlo cuando quieras."),
                                color = ls.heroSub,
                                fontSize = if (compact) 11.5.sp else 12.5.sp,
                                lineHeight = if (compact) 15.sp else 17.sp
                            )
                        }
                        LockSuiteThemeToggleButton(context = context)
                    }
                }
            }

            items(options, key = { it.id }) { opt ->
                val isSelected = selectedProfileId == opt.id
                Surface(
                    onClick = { if (!busy) selectedProfileId = opt.id },
                    shape = RoundedCornerShape(22.dp),
                    color = if (isSelected) ls.accSoft.copy(alpha = if (ls.isDark) 0.55f else 0.65f) else ls.surface,
                    border = BorderStroke(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) ls.acc else ls.line
                    ),
                    shadowElevation = if (!ls.isDark && !isSelected) 1.dp else 0.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(if (compact) 12.dp else 16.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                            contentDescription = null,
                            tint = if (isSelected) ls.acc else ls.muted,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .size(22.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = LocaleManager.t(opt.title),
                                    color = ls.ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = if (compact) 14.sp else 15.sp
                                )
                                if (opt.badge != null) {
                                    LockSuiteStatusPill(
                                        text = LocaleManager.t(opt.badge),
                                        containerColor = ls.goldSoft,
                                        contentColor = ls.goldText
                                    )
                                }
                            }
                            Text(
                                text = LocaleManager.t(opt.summary),
                                color = ls.muted,
                                fontSize = if (compact) 11.5.sp else 12.5.sp,
                                lineHeight = if (compact) 15.sp else 17.sp
                            )
                        }
                    }
                }
            }

            item(key = "grace_card") {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = ls.surface,
                    border = BorderStroke(1.dp, ls.gold.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(if (compact) 12.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Schedule,
                                contentDescription = null,
                                tint = ls.gold,
                                modifier = Modifier.size(22.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = LocaleManager.t("Período de Gracia"),
                                    color = ls.ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = if (compact) 14.sp else 15.sp
                                )
                                Text(
                                    text = LocaleManager.t("Permite usar el equipo temporalmente mientras se registra la auditoría y se cierra solo al vencer."),
                                    color = ls.muted,
                                    fontSize = if (compact) 11.5.sp else 12.sp,
                                    lineHeight = 16.sp
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            graceDurations.forEach { (label, ms) ->
                                LockSuiteFilterChip(
                                    label = label,
                                    selected = selectedGraceMs == ms,
                                    onClick = { if (!busy) selectedGraceMs = ms }
                                )
                            }
                        }
                        Surface(
                            onClick = { if (!busy) applyProfile(EnrollmentProfiles.LEVEL_GRACE, grace = true) },
                            shape = RoundedCornerShape(14.dp),
                            color = ls.goldSoft,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) {
                                    applyProfile(EnrollmentProfiles.LEVEL_GRACE, grace = true)
                                }
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 10.dp, horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = LocaleManager.t("Iniciar período de gracia"),
                                    color = ls.goldText,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = if (compact) 12.5.sp else 13.5.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
