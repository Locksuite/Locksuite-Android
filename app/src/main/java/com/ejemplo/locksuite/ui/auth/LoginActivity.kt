package com.ejemplo.locksuite.ui.auth

import android.content.Intent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.app.PendingIntent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.Context
import kotlinx.coroutines.launch
import android.os.Handler
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Language
import com.ejemplo.locksuite.util.LocaleManager
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ejemplo.locksuite.R
import com.ejemplo.locksuite.security.LockoutState
import com.ejemplo.locksuite.security.LockoutStatus
import com.ejemplo.locksuite.security.PinManager
import com.ejemplo.locksuite.security.SessionManager
import com.ejemplo.locksuite.ui.dashboard.DashboardActivity
import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

class LoginActivity : ComponentActivity() {
    private val openOldStoreState = androidx.compose.runtime.mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 19/11/2026 (B.125, T2.2): quién arrancó este proceso (el usuario abrió la app).
        com.ejemplo.locksuite.diag.DiagLog.firstEntry("pantalla LoginActivity")
        com.ejemplo.locksuite.util.LocaleManager.init(this)
        
        // Proteger actividad contra capturas de pantalla/grabaciones (H12)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        com.ejemplo.locksuite.provisioning.RomAutoEnroll.seedPinIfNeeded(this)

        // Redirigir a la configuración si no existe PIN
        if (!PinManager.isPinConfigured(this)) {
            startActivity(Intent(this, SetupPinActivity::class.java))
            finish()
            return
        }

        // Si la sesión ya estaba activa, pasar directamente al Dashboard
        if (SessionManager.isActive()) {
            startActivity(Intent(this, DashboardActivity::class.java))
            finish()
            return
        }

        // Bloquear el botón atrás — el usuario no puede salir de la pantalla de login
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // No hacer nada — no se puede salir del login
            }
        })

        val trustedCaller = isTrustedInternalStoreIntent()
        val openStore = intent?.getBooleanExtra("OPEN_STORE", false) ?: false
        val openOldStore = intent?.getBooleanExtra("OPEN_OLD_STORE", false) ?: false
        if ((openStore || openOldStore) && !trustedCaller) {
            android.util.Log.w("LoginActivity", "Ignored untrusted OPEN_STORE/OPEN_OLD_STORE intent extra")
        } else if (openOldStore) {
            if (com.ejemplo.locksuite.mdm.PolicyManager(this).isClassicStoreEnabled()) {
                openOldStoreState.value = true
            } else {
                android.util.Log.i("LoginActivity", "Ignored OPEN_OLD_STORE: classic store disabled by policy")
            }
        } else if (openStore && com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(this)) {
            startActivity(com.ejemplo.locksuite.ui.playstore.PlayStoreActivity.intent(this))
            finish()
            return
        }

        setContent {
            LoginScreen(
                openOldStoreState = openOldStoreState,
                onLoginSuccess = {
                    SessionManager.openSession()
                    startActivity(Intent(this, DashboardActivity::class.java))
                    finish()
                }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("OPEN_OLD_STORE", false)) {
            if (!isTrustedInternalStoreIntent()) {
                android.util.Log.w("LoginActivity", "Ignored untrusted onNewIntent OPEN_OLD_STORE extra")
            } else if (com.ejemplo.locksuite.mdm.PolicyManager(this).isClassicStoreEnabled()) {
                openOldStoreState.value = true
            } else {
                android.util.Log.i("LoginActivity", "Ignored onNewIntent OPEN_OLD_STORE: classic store disabled by policy")
            }
        }
    }

    private fun isTrustedInternalStoreIntent(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return launchedFromPackage == packageName
        }
        val callerPkg = callingActivity?.packageName
        if (callerPkg != null) return callerPkg == packageName
        val ref = referrer
        return ref != null && ref.scheme == "android-app" && ref.host == packageName
    }
}

data class StoreApp(
    val label: String = "",
    val packageName: String = "",
    val apkUrl: String = "",
    /**
     * Huella sha256 del APK publicado. **Sin ella no se instala** (B.6, cerrado el
     * 10/9/2026 — ver `util/ApkChecksum.kt`). El panel la calcula solo al cargar la app;
     * las entradas viejas se arreglan con el botón "Calcular sha256" de la tienda.
     */
    val sha256: String = "",
    val blockWebView: Boolean = false,
    val blockInternet: Boolean = false,
    val bundleFormat: String = "",
    val splitCount: Int = 1
)

@Composable
fun LoginScreen(
    openOldStoreState: androidx.compose.runtime.MutableState<Boolean>? = null,
    onLoginSuccess: () -> Unit
) {
    val context = LocalContext.current
    var showPinInput by remember { mutableStateOf(false) }
    var inputPin by remember { mutableStateOf("") }
    var lockoutTimeRemaining by remember { mutableLongStateOf(0L) }
    var warningText by remember { mutableStateOf("") }
    var verifyingPin by remember { mutableStateOf(false) }
    val pinVerifyScope = rememberCoroutineScope()
    var showLanguageMenu by remember { mutableStateOf(false) }
    var langUpdateKey by remember { mutableIntStateOf(0) } // Forzar recomposición al cambiar de idioma
    
    var showStoreDialog by remember { mutableStateOf(openOldStoreState?.value ?: false) }
    var showIconsDialog by remember { mutableStateOf(false) }
    var showBetaDialog by remember { mutableStateOf(false) }
    var betaCodeInput by remember { mutableStateOf("") }
    var betaCodeError by remember { mutableStateOf<String?>(null) }
    var classicStoreEnabled by remember {
        mutableStateOf(com.ejemplo.locksuite.mdm.PolicyManager(context).isClassicStoreEnabled())
    }
    var isStoreOpen by remember {
        mutableStateOf(com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(context))
    }
    var googleVerifyIconVisible by remember {
        mutableStateOf(com.ejemplo.locksuite.mdm.LauncherIconsManager.isGoogleVerifyIconUserVisible(context))
    }
    var playStoreIconVisible by remember {
        mutableStateOf(com.ejemplo.locksuite.mdm.LauncherIconsManager.isPlayStoreIconUserVisible(context))
    }
    DisposableEffect(context) {
        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                com.ejemplo.locksuite.mdm.PolicyManager.KEY_CLASSIC_STORE_ENABLED -> {
                    val enabled = com.ejemplo.locksuite.mdm.PolicyManager(context).isClassicStoreEnabled()
                    classicStoreEnabled = enabled
                    if (!enabled) showStoreDialog = false
                }
                "play_store_mode" -> {
                    isStoreOpen = com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(context)
                }
                com.ejemplo.locksuite.mdm.LauncherIconsPolicy.PREF_GOOGLE_VERIFY_ICON_VISIBLE -> {
                    googleVerifyIconVisible = com.ejemplo.locksuite.mdm.LauncherIconsManager.isGoogleVerifyIconUserVisible(context)
                }
                com.ejemplo.locksuite.mdm.LauncherIconsPolicy.PREF_PLAY_STORE_ICON_VISIBLE -> {
                    playStoreIconVisible = com.ejemplo.locksuite.mdm.LauncherIconsManager.isPlayStoreIconUserVisible(context)
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(openOldStoreState?.value) {
        if (openOldStoreState?.value == true) {
            if (com.ejemplo.locksuite.mdm.PolicyManager(context).isClassicStoreEnabled()) {
                classicStoreEnabled = true
                showStoreDialog = true
            }
            openOldStoreState.value = false
        }
    }
    var storeAppsList by remember { mutableStateOf<List<StoreApp>>(emptyList()) }
    var allowedPackagesSet by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isStoreLoading by remember { mutableStateOf(false) }
    // ── SOLICITUDES DE APPS (10/9/2026, B.59) — ver mdm/AppRequestManager.kt ──
    // Los pedidos de ESTE equipo, para poder mostrar "Pedida" en vez de "Bloqueada"
    // y no dejar que se pida dos veces lo mismo.
    var appRequests by remember {
        mutableStateOf<List<com.ejemplo.locksuite.mdm.AppRequestManager.Solicitud>>(emptyList())
    }
    var requestMsg by remember { mutableStateOf("") }
    var otherPkgInput by remember { mutableStateOf("") }
    var showOtherPkgInput by remember { mutableStateOf(false) }
    
    var showAppUpdateDialog by remember { mutableStateOf(false) }
    var updatableApps by remember { mutableStateOf<List<com.ejemplo.locksuite.mdm.AppInfoData>>(emptyList()) }
    var isUpdatableLoading by remember { mutableStateOf(false) }
    var appUpdateSearch by remember { mutableStateOf("") }
    var accessibilityReady by remember { mutableStateOf(false) }
    val isOfflineRom = remember { com.ejemplo.locksuite.provisioning.RomAutoEnroll.isOfflineRomMode() }

    // 19/11/2026 (B.125, T4): el progreso de la autoactualización y de la tienda se LEE del
    // StoreInstallManager (scope de proceso). Antes eran estados locales alimentados por una
    // corrutina de `rememberCoroutineScope()`, que se cancelaba al salir de la pantalla: así se
    // perdió la instalación de «Fondos» el 16/11 («rememberCoroutineScope left the composition»).
    val installState by com.ejemplo.locksuite.util.StoreInstallManager.state.collectAsState()
    val updateProgress: Int? =
        if (installState.key == com.ejemplo.locksuite.util.StoreInstallManager.SELF_KEY) installState.progress else null
    val storeDownloadingPackage: String? =
        installState.key?.takeIf { it != com.ejemplo.locksuite.util.StoreInstallManager.SELF_KEY }
    val storeProgress: Int = installState.progress
    val installBusy: Boolean = installState.key != null
    var isDeviceOwner by remember {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        mutableStateOf(dpm.isDeviceOwnerApp(context.packageName))
    }
    var showMultimediaDialog by remember { mutableStateOf(false) }

    fun updateLockoutState() {
        when (val state = PinManager.getLockoutState(context)) {
            is LockoutState.Locked -> {
                lockoutTimeRemaining = state.remainingMs
                warningText = LocaleManager.t("entry_blocked")
            }
            LockoutState.Open -> {
                lockoutTimeRemaining = 0
                if (warningText == LocaleManager.t("entry_blocked")) {
                    warningText = ""
                }
            }
        }
    }

    // Refresco del bloqueo por intentos fallidos, SOLO mientras la pantalla se ve.
    //
    // 27/9/2026 (batería): antes era un `LaunchedEffect(Unit)` con `while (true)`, que
    // Compose NO frena cuando la pantalla pasa a segundo plano (apretar Inicio deja la
    // Activity viva y detenida, y el bucle sigue): despertaba el hilo principal cada 3 s
    // durante días, y cada vuelta abría las preferencias cifradas (ver PrefsHelper).
    // `repeatOnLifecycle(STARTED)` corta el bucle al salir de la pantalla y lo vuelve a
    // arrancar —con un refresco inmediato— al volver. Mientras se ve, es idéntico.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                updateLockoutState()
                if (lockoutTimeRemaining > 0) {
                    delay(1000L)
                } else {
                    delay(3000L)
                }
            }
        }
    }

    // Colores Dark-mode Premium
    val navyDark = Color(0xFF0E141B)
    val compacto = androidx.compose.ui.platform.LocalConfiguration.current.let { it.screenWidthDp < 360 || it.screenHeightDp < 600 }
    val navyMedium = Color(0xFF1A222C)
    val accentOrange = Color(0xFFF5C438)
    val alertRed = Color(0xFFF87171)

    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(showPinInput) {
        if (showPinInput) {
            delay(100L)
            try {
                focusRequester.requestFocus()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun closePinInput() {
        showPinInput = false
        inputPin = ""
        warningText = ""
    }

    BackHandler(enabled = showPinInput) {
        closePinInput()
    }

    // Dummy block para forzar la lectura del trigger de idioma y recomponer dinámicamente
    if (langUpdateKey >= 0) {
        if (!showPinInput) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(navyDark)
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Barra superior de iconos
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Llamada de emergencia: esta pantalla bloquea el botón Atrás
                    // (ver onBackPressedDispatcher en onCreate), así que necesita una
                    // salida real para poder llamar a emergencias si hace falta.
                    if (!isOfflineRom) {
                        IconButton(
                            onClick = {
                                try {
                                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(dialIntent)
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                        ) {
                            Text("📞", fontSize = 18.sp)
                        }

                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    // Selector de idioma (Mundo)
                    Box {
                        IconButton(
                            onClick = { showLanguageMenu = true },
                            modifier = Modifier
                                .size(48.dp)
                                .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Language,
                                contentDescription = "Idioma / Language / שפה",
                                tint = Color.White
                            )
                        }

                        DropdownMenu(
                            expanded = showLanguageMenu,
                            onDismissRequest = { showLanguageMenu = false },
                            modifier = Modifier.background(navyMedium)
                        ) {
                            DropdownMenuItem(
                                text = { Text("Español", color = Color.White) },
                                onClick = {
                                    LocaleManager.setLang(context, "es")
                                    langUpdateKey++
                                    showLanguageMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("English", color = Color.White) },
                                onClick = {
                                    LocaleManager.setLang(context, "en")
                                    langUpdateKey++
                                    showLanguageMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("עברית", color = Color.White) },
                                onClick = {
                                    LocaleManager.setLang(context, "he")
                                    langUpdateKey++
                                    showLanguageMenu = false
                                }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // Icono de configuración
                    IconButton(
                        onClick = { showPinInput = true },
                        modifier = Modifier
                            .size(48.dp)
                            .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = LocaleManager.t("settings"),
                            tint = Color.White
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Logo central
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_logo),
                        contentDescription = "LockSuite Logo",
                        modifier = Modifier
                            .size(if (compacto) 84.dp else 132.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(navyMedium)
                            .padding(20.dp)
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = LocaleManager.t("app_name"),
                        color = Color.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = LocaleManager.t("active_protection"),
                        color = Color(0xFF2ECC71),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(48.dp))

                // Botones y versión al fondo
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val coroutineScope = rememberCoroutineScope()
                    val pInfo = try {
                        context.packageManager.getPackageInfo(context.packageName, 0)
                    } catch (e: Exception) {
                        null
                    }
                    val currentVersionName = pInfo?.versionName ?: "Unknown"
                    val currentVersionCode = if (pInfo != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            pInfo.longVersionCode.toInt()
                        } else {
                            @Suppress("DEPRECATION")
                            pInfo.versionCode
                        }
                    } else {
                        0
                    }
                    
                    if (!isOfflineRom) {
                        // Botón único para Tienda (instalar + actualizar)
                        Button(
                            onClick = {
                                context.startActivity(com.ejemplo.locksuite.ui.playstore.PlayStoreActivity.intent(context))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = accentOrange, contentColor = navyDark),
                            modifier = Modifier.fillMaxWidth(0.85f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = if (LocaleManager.getLang() == "he") "חנות" else if (LocaleManager.getLang() == "en") "App Store" else "Tienda",
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Botón discreto para Tienda clásica (APKs directos) — apagado por defecto; lo habilita el admin.
                        if (classicStoreEnabled) {
                            TextButton(
                                onClick = { showStoreDialog = true },
                                modifier = Modifier.padding(top = 0.dp)
                            ) {
                                Text(
                                    text = if (LocaleManager.getLang() == "he") "📦 חנות קלאסית (הורדה ישירה)"
                                        else if (LocaleManager.getLang() == "en") "📦 Classic Store (Direct APKs)"
                                        else "📦 Tienda clásica (APKs directos)",
                                    color = Color.White.copy(alpha = 0.65f),
                                    fontSize = 12.sp
                                )
                            }
                        }

                        // Botón para que el usuario (sin PIN) elija mostrar u ocultar íconos en pantalla.
                        TextButton(
                            onClick = {
                                isStoreOpen = com.ejemplo.locksuite.mdm.PlayStoreManager.isOpen(context)
                                googleVerifyIconVisible = com.ejemplo.locksuite.mdm.LauncherIconsManager.isGoogleVerifyIconUserVisible(context)
                                playStoreIconVisible = com.ejemplo.locksuite.mdm.LauncherIconsManager.isPlayStoreIconUserVisible(context)
                                showIconsDialog = true
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 32.dp)
                        ) {
                            Text(
                                text = if (LocaleManager.getLang() == "he") "📱 סמלים במסך הבית"
                                    else if (LocaleManager.getLang() == "en") "📱 Home screen icons"
                                    else "📱 Íconos en pantalla",
                                color = Color.White.copy(alpha = 0.80f),
                                fontSize = 12.sp
                            )
                        }

                        if (showIconsDialog) {
                            val lang = LocaleManager.getLang()
                            AlertDialog(
                                onDismissRequest = { showIconsDialog = false },
                                containerColor = navyMedium,
                                titleContentColor = Color.White,
                                textContentColor = Color.White,
                                title = {
                                    Text(
                                        text = if (lang == "he") "סמלים במסך הבית"
                                            else if (lang == "en") "Home screen icons"
                                            else "Íconos en pantalla",
                                        fontWeight = FontWeight.Bold
                                    )
                                },
                                text = {
                                    Column(
                                        modifier = Modifier.verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Text(
                                            text = if (lang == "he") "ניתן לבחור אילו סמלים להציג במסך הבית (ללא וידג׳ט). גם אם מסירים סמל, ניתן לפתוח או להחזיר אותו מכאן."
                                                else if (lang == "en") "Choose which icons appear on your home screen (no widget needed). Even if hidden, you can still open or restore them here."
                                                else "Elegí qué íconos se muestran en la pantalla de inicio (sin widget). Aunque los saques, podés abrirlos o restaurarlos desde acá.",
                                            color = Color.White.copy(alpha = 0.78f),
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp
                                        )
                                        // ── Verificación Google ──
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(navyDark.copy(alpha = 0.65f))
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    text = if (lang == "he") "אימות Google"
                                                        else if (lang == "en") "Google Verification"
                                                        else "Verificación Google",
                                                    color = Color.White,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Switch(
                                                    checked = googleVerifyIconVisible,
                                                    onCheckedChange = { checked ->
                                                        googleVerifyIconVisible = checked
                                                        com.ejemplo.locksuite.mdm.LauncherIconsManager
                                                            .setGoogleVerifyIconUserVisible(context, checked)
                                                    }
                                                )
                                            }
                                            TextButton(
                                                onClick = {
                                                    showIconsDialog = false
                                                    try {
                                                        val intent = Intent(
                                                            context,
                                                            com.ejemplo.locksuite.ui.verification.GoogleVerificationActivity::class.java
                                                        ).apply {
                                                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                                        }
                                                        context.startActivity(intent)
                                                    } catch (_: Exception) {
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                                modifier = Modifier.heightIn(min = 28.dp)
                                            ) {
                                                Text(
                                                    text = if (lang == "he") "פתח אימות Google"
                                                        else if (lang == "en") "Open"
                                                        else "Abrir",
                                                    color = accentOrange,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                        // ── Tienda ──
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(navyDark.copy(alpha = 0.65f))
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = if (lang == "he") "חנות"
                                                            else if (lang == "en") "App Store"
                                                            else "Tienda",
                                                        color = Color.White,
                                                        fontSize = 14.sp,
                                                        fontWeight = FontWeight.SemiBold
                                                    )
                                                    Text(
                                                        text = if (isStoreOpen) {
                                                            if (lang == "he") "סמל אפליקציה ללא וידג׳ט"
                                                            else if (lang == "en") "App icon without widget"
                                                            else "Ícono de app sin widget"
                                                        } else {
                                                            if (lang == "he") "החנות סגורה על ידי המנהל"
                                                            else if (lang == "en") "Store is closed by administrator"
                                                            else "La tienda está cerrada por el administrador"
                                                        },
                                                        color = Color.White.copy(alpha = 0.65f),
                                                        fontSize = 11.sp
                                                    )
                                                }
                                                Switch(
                                                    checked = isStoreOpen && playStoreIconVisible,
                                                    enabled = isStoreOpen,
                                                    onCheckedChange = { checked ->
                                                        playStoreIconVisible = checked
                                                        com.ejemplo.locksuite.mdm.LauncherIconsManager
                                                            .setPlayStoreIconUserVisible(context, checked)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = { showIconsDialog = false }) {
                                        Text(
                                            text = if (lang == "he") "סגור"
                                                else if (lang == "en") "Close"
                                                else "Cerrar",
                                            color = accentOrange,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            )
                        }

                        // Botón para Actualizar LockSuite
                        Button(
                            onClick = {
                                // 19/11/2026 (B.125, T4): en el scope de PROCESO, no en el de la
                                // pantalla: salir de acá ya no cancela la actualización.
                                com.ejemplo.locksuite.util.StoreInstallManager.selfUpdate(context, true)
                            },
                            enabled = !installBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentOrange,
                                contentColor = navyDark,
                                disabledContainerColor = Color.White.copy(alpha = 0.1f),
                                disabledContentColor = Color.White.copy(alpha = 0.4f)
                            ),
                            modifier = Modifier.fillMaxWidth(0.85f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = if (updateProgress != null) {
                                    if (LocaleManager.getLang() == "he") "מוריד: ${updateProgress}%" else if (LocaleManager.getLang() == "en") "Downloading: ${updateProgress}%" else "Descargando: ${updateProgress}%"
                                } else {
                                    if (LocaleManager.getLang() == "he") "עדכן אפליקציה" else if (LocaleManager.getLang() == "en") "Update App" else "Actualizar Aplicación"
                                },
                                fontWeight = FontWeight.Bold
                            )
                        }

                        // Botón discreto para Actualización Beta (protegido por clave)
                        TextButton(
                            onClick = {
                                betaCodeInput = ""
                                betaCodeError = null
                                showBetaDialog = true
                            },
                            enabled = !installBusy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 28.dp)
                        ) {
                            Text(
                                text = if (LocaleManager.getLang() == "he") "עדכון בטא"
                                    else if (LocaleManager.getLang() == "en") "Beta Update"
                                    else "Actualización Beta",
                                color = Color.White.copy(alpha = 0.50f),
                                fontSize = 11.sp
                            )
                        }
                    }

                    if (showBetaDialog) {
                        val lang = LocaleManager.getLang()
                        AlertDialog(
                            onDismissRequest = {
                                showBetaDialog = false
                                betaCodeInput = ""
                                betaCodeError = null
                            },
                            title = {
                                Text(
                                    text = if (lang == "he") "עדכון בטא"
                                        else if (lang == "en") "Beta Update"
                                        else "Actualización Beta"
                                )
                            },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = if (lang == "he") "הזן קוד כדי לעדכן לגרסת הבטא:"
                                            else if (lang == "en") "Enter code to update to Beta:"
                                            else "Ingresá la clave para actualizar a Beta:",
                                        fontSize = 13.sp
                                    )
                                    OutlinedTextField(
                                        value = betaCodeInput,
                                        onValueChange = { raw ->
                                            betaCodeInput = raw.filter { it.isDigit() }.take(8)
                                            betaCodeError = null
                                        },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                        isError = betaCodeError != null,
                                        placeholder = { Text("••••") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (betaCodeError != null) {
                                        Text(
                                            text = betaCodeError ?: "",
                                            color = MaterialTheme.colorScheme.error,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        if (com.ejemplo.locksuite.mdm.BetaUpdatePolicy.verifyCode(betaCodeInput)) {
                                            showBetaDialog = false
                                            betaCodeInput = ""
                                            betaCodeError = null
                                            com.ejemplo.locksuite.util.StoreInstallManager.selfUpdateBeta(context, true)
                                        } else {
                                            betaCodeError = if (lang == "he") "קוד שגוי"
                                                else if (lang == "en") "Incorrect code"
                                                else "Clave incorrecta"
                                        }
                                    }
                                ) {
                                    Text(
                                        text = if (lang == "he") "עדכן"
                                            else if (lang == "en") "Update"
                                            else "Actualizar"
                                    )
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = {
                                        showBetaDialog = false
                                        betaCodeInput = ""
                                        betaCodeError = null
                                    }
                                ) {
                                    Text(
                                        text = if (lang == "he") "ביטול"
                                            else if (lang == "en") "Cancel"
                                            else "Cancelar"
                                    )
                                }
                            }
                        )
                    }

                    if (!isDeviceOwner && !isOfflineRom) {
                        Button(
                            onClick = { showMultimediaDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A3647),
                                contentColor = accentOrange
                            ),
                            modifier = Modifier.fillMaxWidth(0.85f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = if (LocaleManager.getLang() == "he") "🚗 התקנה קלה (מולטימדיה / ללא מחשב)" else if (LocaleManager.getLang() == "en") "🚗 Easy Setup (Car Multimedia / No PC)" else "🚗 Instalación fácil (Multimedia / Sin PC)",
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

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

                    Spacer(modifier = Modifier.height(8.dp))

                    // Información de versión
                    Text(
                        text = "LockSuite v$currentVersionName ($currentVersionCode)",
                        color = Color.White.copy(alpha = 0.5f),
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(navyDark)
                    .verticalScroll(scrollState)
                    .focusRequester(focusRequester)
                    .focusable()
                    .onKeyEvent { keyEvent ->
                        if (keyEvent.type == KeyEventType.KeyDown) {
                            val isLocked = lockoutTimeRemaining > 0
                            if (isLocked) return@onKeyEvent false

                            when (keyEvent.key) {
                                Key.Backspace -> {
                                    if (inputPin.isNotEmpty()) {
                                        inputPin = inputPin.dropLast(1)
                                    }
                                    true
                                }
                                Key.Enter, Key.NumPadEnter -> {
                                    if (inputPin.isNotEmpty() && !verifyingPin) {
                                        val candidate = inputPin
                                        val appCtx = context.applicationContext
                                        verifyingPin = true
                                        pinVerifyScope.launch {
                                            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                PinManager.verifyPin(appCtx, candidate)
                                            }
                                            verifyingPin = false
                                            if (ok) {
                                                PinManager.resetAttempts(appCtx)
                                                onLoginSuccess()
                                            } else {
                                                inputPin = ""
                                                when (val status = PinManager.recordFailedAttempt(appCtx)) {
                                                    LockoutStatus.LockedOut -> {
                                                        updateLockoutState()
                                                        Toast.makeText(context, LocaleManager.t("device_locked_5m"), Toast.LENGTH_LONG).show()
                                                    }
                                                    is LockoutStatus.Warning -> {
                                                        warningText = LocaleManager.t("incorrect_pin") + "${status.remainingAttempts}"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    true
                                }
                                Key.Escape -> {
                                    inputPin = ""
                                    true
                                }
                                else -> {
                                    val codePoint = keyEvent.utf16CodePoint
                                    if (codePoint > 0) {
                                        val char = codePoint.toChar()
                                        if (char.isDigit()) {
                                            if (inputPin.length < 16) {
                                                inputPin += char
                                            }
                                            true
                                        } else if (char == 'c' || char == 'C') {
                                            inputPin = ""
                                            true
                                        } else {
                                            false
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
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compacto) 12.dp else 28.dp)
            ) {
                // Barra superior con botón de regreso
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { closePinInput() },
                        modifier = Modifier
                            .size(48.dp)
                            .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowBack,
                            contentDescription = LocaleManager.t("back"),
                            tint = Color.White
                        )
                    }

                    // Llamada de emergencia: la pantalla de PIN bloquea el botón Atrás
                    // del sistema, así que necesita su propia salida a emergencias.
                    if (!isOfflineRom) {
                        IconButton(
                            onClick = {
                                try {
                                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(dialIntent)
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .background(navyMedium.copy(alpha = 0.5f), shape = CircleShape)
                        ) {
                            Text("📞", fontSize = 18.sp)
                        }
                    }
                }

                // Cabecera con Logo
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(top = 24.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_logo),
                        contentDescription = "LockSuite Logo",
                        modifier = Modifier
                            .size(if (compacto) 64.dp else 96.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(navyMedium)
                            .padding(12.dp)
                    )
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    
                    Text(
                        text = LocaleManager.t("app_name"),
                        color = Color.White,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (lockoutTimeRemaining > 0) {
                        val sec = (lockoutTimeRemaining / 1000) % 60
                        val min = (lockoutTimeRemaining / 1000 / 60)
                        Text(
                            text = LocaleManager.t("try_again_in") + "%02d:%02d".format(min, sec),
                            color = alertRed,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    } else {
                        Text(
                            text = LocaleManager.t("enter_pin"),
                            color = Color.LightGray,
                            fontSize = 16.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    
                    if (warningText.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = warningText,
                            color = if (lockoutTimeRemaining > 0) alertRed else accentOrange,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // Círculos del PIN (adaptativo para pantallas pequeñas de 2.8" con PINs largos)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val length = inputPin.length
                    val displayLength = if (length > 4) length else 4
                    val dotSize = if (displayLength > 8) 10.dp else 14.dp
                    val dotMargin = if (displayLength > 8) 2.dp else 4.dp
                    for (i in 0 until displayLength) {
                        val filled = i < length
                        Box(
                            modifier = Modifier
                                .padding(horizontal = dotMargin)
                                .size(dotSize)
                                .clip(CircleShape)
                                .background(if (filled) accentOrange else navyMedium)
                        )
                    }
                }

                // Teclado Numérico
                Column(
                    modifier = Modifier.padding(bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val keys = listOf(
                        listOf("1", "2", "3"),
                        listOf("4", "5", "6"),
                        listOf("7", "8", "9"),
                        listOf("C", "0", "OK")
                    )

                    keys.forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            row.forEach { key ->
                                val isLocked = lockoutTimeRemaining > 0
                                Button(
                                    onClick = {
                                        if (isLocked) return@Button
                                        when (key) {
                                            "C" -> inputPin = ""
                                            "OK" -> {
                                                if (inputPin.isNotEmpty() && !verifyingPin) {
                                                    val candidate = inputPin
                                                    val appCtx = context.applicationContext
                                                    verifyingPin = true
                                                    pinVerifyScope.launch {
                                                        val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                            PinManager.verifyPin(appCtx, candidate)
                                                        }
                                                        verifyingPin = false
                                                        if (ok) {
                                                            PinManager.resetAttempts(appCtx)
                                                            onLoginSuccess()
                                                        } else {
                                                            inputPin = ""
                                                            when (val status = PinManager.recordFailedAttempt(appCtx)) {
                                                                LockoutStatus.LockedOut -> {
                                                                    updateLockoutState()
                                                                    Toast.makeText(context, LocaleManager.t("device_locked_5m"), Toast.LENGTH_LONG).show()
                                                                }
                                                                is LockoutStatus.Warning -> {
                                                                    warningText = LocaleManager.t("incorrect_pin") + "${status.remainingAttempts}"
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            else -> {
                                                if (inputPin.length < 16) {
                                                    inputPin += key
                                                }
                                            }
                                        }
                                    },
                                    enabled = !isLocked,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (key == "OK") accentOrange else navyMedium,
                                        contentColor = if (key == "OK") navyDark else Color.White,
                                        disabledContainerColor = navyMedium.copy(alpha = 0.3f),
                                        disabledContentColor = Color.Gray
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .size(if (compacto) 58.dp else 72.dp)
                                        .padding(4.dp)
                                ) {
                                    Text(
                                        text = key,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }
        }
    }

    LaunchedEffect(showStoreDialog) {
        if (showStoreDialog) {
            isStoreLoading = true
            val deviceId = com.ejemplo.locksuite.util.FirebaseDeviceSync.deviceId(context)
            val db = FirebaseDatabase.getInstance()
            
            var globalList = emptyList<String>()
            var deviceList = emptyList<String>()
            val pendingCount = java.util.concurrent.atomic.AtomicInteger(3)
            val globalDone = java.util.concurrent.atomic.AtomicBoolean(false)
            val deviceDone = java.util.concurrent.atomic.AtomicBoolean(false)
            val storeDone = java.util.concurrent.atomic.AtomicBoolean(false)

            fun markQueryDone(flag: java.util.concurrent.atomic.AtomicBoolean) {
                if (flag.compareAndSet(false, true) && pendingCount.decrementAndGet() <= 0) {
                    isStoreLoading = false
                }
            }

            fun updateSet() {
                allowedPackagesSet = (globalList + deviceList + context.packageName + "com.ejemplo.locksuite").toSet()
            }
            
            db.getReference("globalSettings/allowedPackages").addListenerForSingleValueEvent(object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    globalList = snapshot.children.mapNotNull { it.getValue(String::class.java) }
                    updateSet()
                    markQueryDone(globalDone)
                }
                override fun onCancelled(error: DatabaseError) {
                    android.util.Log.w("LoginActivity", "globalSettings query cancelled: ${error.message}")
                    markQueryDone(globalDone)
                }
            })
            
            db.getReference("devices/$deviceId/allowedPackages").addListenerForSingleValueEvent(object : ValueEventListener {
                override fun onDataChange(devSnap: DataSnapshot) {
                    deviceList = devSnap.children.mapNotNull { it.getValue(String::class.java) }
                    updateSet()
                    markQueryDone(deviceDone)
                }
                override fun onCancelled(error: DatabaseError) {
                    android.util.Log.w("LoginActivity", "device allowedPackages query cancelled: ${error.message}")
                    markQueryDone(deviceDone)
                }
            })
            
            db.getReference("storeApps").addListenerForSingleValueEvent(object : ValueEventListener {
                override fun onDataChange(storeSnap: DataSnapshot) {
                    val wvSet = LinkedHashSet<String>()
                    val netSet = LinkedHashSet<String>()
                    val apps = storeSnap.children.mapNotNull {
                        val label = it.child("label").getValue(String::class.java) ?: ""
                        val pkg = it.child("packageName").getValue(String::class.java) ?: ""
                        val apk = it.child("apkUrl").getValue(String::class.java) ?: ""
                        val sha = it.child("sha256").getValue(String::class.java) ?: ""
                        val blockWv = it.child("blockWebView").getValue(Boolean::class.java) == true
                        val blockNet = it.child("blockInternet").getValue(Boolean::class.java) == true
                        val bundleFmt = it.child("bundleFormat").getValue(String::class.java)?.trim()?.lowercase() ?: ""
                        val splitCnt = (it.child("splitCount").value as? Number)?.toInt() ?: 1
                        if (pkg.isNotEmpty()) {
                            if (blockWv) wvSet.add(pkg)
                            if (blockNet) netSet.add(pkg)
                        }
                        if (label.isNotEmpty() && pkg.isNotEmpty() && apk.isNotEmpty()) {
                            // Una entrada sin sha256 SE MUESTRA igual, a propósito: si se
                            // ocultara, el administrador no tendría forma de enterarse de
                            // que le falta el hash — vería una tienda incompleta sin causa.
                            // Se muestra deshabilitada y con el motivo escrito.
                            StoreApp(label, pkg, apk, sha, blockWv, blockNet, bundleFmt, splitCnt)
                        } else null
                    }
                    com.ejemplo.locksuite.mdm.ClassicStorePolicyManager.replaceConfig(context, wvSet, netSet)
                    storeAppsList = apps
                    markQueryDone(storeDone)
                }
                override fun onCancelled(error: DatabaseError) {
                    android.util.Log.e("LoginActivity", "storeApps query failed: ${error.message}")
                    markQueryDone(storeDone)
                }
            })

            // Los pedidos de este equipo (B.59). Se leen al abrir la Tienda, junto con
            // todo lo demás: así el botón puede decir "Pedida" y `decidir()` recibe el
            // retrato completo sin una segunda vuelta a la red por cada toque.
            com.ejemplo.locksuite.util.FirebaseDeviceSync.leerSolicitudesApp(context) { lista ->
                appRequests = lista
            }
            requestMsg = ""
            otherPkgInput = ""
            showOtherPkgInput = false

            // Timeout de seguridad para no dejar el spinner colgado indefinidamente
            delay(10_000L)
            if (isStoreLoading) {
                android.util.Log.w("LoginActivity", "Classic store load timeout (10s)")
                isStoreLoading = false
            }
        }
    }

    if (showStoreDialog) {
        val listMaxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.42f)
            .dp
            .coerceIn(120.dp, 300.dp)
        AlertDialog(
            onDismissRequest = { showStoreDialog = false },
            title = {
                Text(
                    text = if (LocaleManager.getLang() == "he") "חנות אפליקציות" else if (LocaleManager.getLang() == "en") "App Store" else "Tienda",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                val blockedByPolicy = remember(storeAppsList, showStoreDialog) {
                    val wl = com.ejemplo.locksuite.mdm.WhitelistManager(context)
                    val pm = com.ejemplo.locksuite.mdm.PolicyManager(context)
                    val blockPopular = pm.isBlockPopularNonKosherEnabled()
                    val decisions = wl.allDecisions()
                    storeAppsList.filter { app ->
                        decisions[app.packageName] == com.ejemplo.locksuite.mdm.WhitelistManager.STATE_BLOCK ||
                            (blockPopular && com.ejemplo.locksuite.mdm.PopularNonKosherApps.isPopularNonKosher(app.packageName))
                    }.map { it.packageName }.toSet()
                }
                val visibleStoreApps = remember(storeAppsList, allowedPackagesSet, blockedByPolicy) {
                    storeAppsList.filter { app ->
                        if (app.packageName in blockedByPolicy) return@filter false
                        val esStubAa = com.ejemplo.locksuite.mdm.AndroidAutoStubs.esEntradaDeStub(app.packageName, app.sha256)
                        allowedPackagesSet.contains(app.packageName) || esStubAa
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = listMaxHeight),
                    contentAlignment = Alignment.Center
                ) {
                    if (isStoreLoading) {
                        CircularProgressIndicator(color = accentOrange)
                    } else if (visibleStoreApps.isEmpty()) {
                        Text(
                            text = if (LocaleManager.getLang() == "he") "אין אפליקציות מורשות בחנות כרגע" else if (LocaleManager.getLang() == "en") "No permitted apps available in store" else "No hay aplicaciones permitidas disponibles en la tienda.",
                            color = Color.White.copy(alpha = 0.7f),
                            textAlign = TextAlign.Center
                        )
                    } else {
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(visibleStoreApps.size) { index ->
                                val app = visibleStoreApps[index]
                                // B.88 — los stubs de Android Auto se instalan sin pedirlos, en
                                // cualquier equipo: son apps vacías. Se reconocen por la huella
                                // EXACTA del archivo (AndroidAutoStubs.APK_SHA256), no por el
                                // nombre: una entrada con la Maps o la App de Google REALES
                                // bajo ese nombre sigue necesitando permiso. Ver el porqué de no
                                // usar allowedPackages en AndroidAutoStubs.APK_SHA256.
                                val esStubAa = com.ejemplo.locksuite.mdm.AndroidAutoStubs
                                    .esEntradaDeStub(app.packageName, app.sha256)
                                val isAllowed = allowedPackagesSet.contains(app.packageName) || esStubAa
                                // Si ya existe la app REAL con ese nombre (instalada aunque esté
                                // oculta, o de fábrica), Android rechaza el stub por firma con un
                                // error mudo: se avisa qué pasa en vez de intentar. Se vuelve a
                                // mirar al terminar cada descarga (la clave del remember).
                                val impedimentoStub = if (esStubAa) {
                                    remember(app.packageName, storeDownloadingPackage) {
                                        com.ejemplo.locksuite.mdm.AndroidAutoStubs
                                            .impedimentoParaInstalar(context, app.packageName)
                                    }
                                } else {
                                    null
                                }
                                val stubTapadoPorAppReal = impedimentoStub != null
                                val coroutineScope = rememberCoroutineScope()
                                
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(navyMedium.copy(alpha = 0.5f), shape = RoundedCornerShape(12.dp))
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // 10/9/2026 — B.6. Una entrada sin sha256 no se puede
                                    // verificar, así que no se instala. Se muestra igual y
                                    // con el motivo escrito: si se ocultara, el
                                    // administrador vería una tienda incompleta sin saber
                                    // por qué, que es el modo de falla mudo que este
                                    // proyecto viene pagando (B.28, B.42, B.57).
                                    val hasChecksum = app.sha256.isNotBlank()
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(app.label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(app.packageName, color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp)
                                        val showBlockNet = app.blockInternet &&
                                            com.ejemplo.locksuite.mdm.PerAppInternetBlockPolicy.isSupported(app.packageName)
                                        val isSplitEntry = app.splitCount > 1 ||
                                            app.bundleFormat in setOf("apks", "xapk", "apkm")
                                        if (app.blockWebView || showBlockNet || isSplitEntry) {
                                            Spacer(modifier = Modifier.height(3.dp))
                                            val splitBadge = when {
                                                app.splitCount > 1 -> "Split (${app.splitCount} APKs)"
                                                app.bundleFormat in setOf("apks", "xapk", "apkm") ->
                                                    "Split (${app.bundleFormat.uppercase()})"
                                                else -> null
                                            }
                                            val restr = listOfNotNull(
                                                splitBadge,
                                                if (app.blockWebView) "Sin WebView" else null,
                                                if (showBlockNet) "Sin Internet" else null
                                            ).joinToString(" · ")
                                            Text(restr, color = Color(0xFF93C5FD), fontSize = 10.sp)
                                        }
                                        if (!hasChecksum) {
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                if (LocaleManager.getLang() == "he") "⚠ חסר אימות — פנה למנהל"
                                                else if (LocaleManager.getLang() == "en") "⚠ Not verifiable — ask your administrator"
                                                else "⚠ Sin verificación — avisale al administrador",
                                                color = Color(0xFFF1C40F),
                                                fontSize = 11.sp
                                            )
                                        }
                                        if (impedimentoStub != null) {
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                if (impedimentoStub == com.ejemplo.locksuite.mdm.AndroidAutoStubs.Impedimento.APP_REAL_DE_FABRICA) {
                                                    if (LocaleManager.getLang() == "he") "⚠ במכשיר זה האפליקציה המקורית מובנית במערכת — לא ניתן להתקין"
                                                    else if (LocaleManager.getLang() == "en") "⚠ On this phone the real app is built in — this can't be installed"
                                                    else "⚠ En este equipo la app real viene de fábrica: esto no se puede instalar"
                                                } else {
                                                    if (LocaleManager.getLang() == "he") "⚠ האפליקציה המקורית מותקנת — יש להסיר אותה קודם (LockSuite ← אפליקציות)"
                                                    else if (LocaleManager.getLang() == "en") "⚠ The real app is installed — uninstall it first (LockSuite → Applications)"
                                                    else "⚠ Está instalada la app real — primero desinstalala (LockSuite → Aplicaciones)"
                                                },
                                                color = Color(0xFFF1C40F),
                                                fontSize = 11.sp
                                            )
                                        }
                                    }

                                    val isDownloadingThis = storeDownloadingPackage == app.packageName
                                    Button(
                                        onClick = {
                                            if (isAllowed && hasChecksum && !stubTapadoPorAppReal && !installBusy) {
                                                // 19/11/2026 (B.125, T4): la instalación es del PROCESO
                                                // (StoreInstallManager), no de esta pantalla. Antes corría en
                                                // `rememberCoroutineScope()` y salir de acá la cancelaba
                                                // («Fondos», 16/11). Esta pantalla solo mira el progreso.
                                                com.ejemplo.locksuite.util.StoreInstallManager.installStoreApp(
                                                    context,
                                                    app.apkUrl,
                                                    app.packageName,
                                                    app.label,
                                                    app.sha256,
                                                    app.blockWebView,
                                                    app.blockInternet
                                                )
                                            }
                                        },
                                        enabled = isAllowed && hasChecksum && !stubTapadoPorAppReal &&
                                            (!installBusy || isDownloadingThis),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = accentOrange,
                                            contentColor = navyDark,
                                            disabledContainerColor = Color.White.copy(alpha = 0.1f),
                                            disabledContentColor = Color.White.copy(alpha = 0.4f)
                                        ),
                                        shape = RoundedCornerShape(8.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text(
                                            text = if (isDownloadingThis) {
                                                if (LocaleManager.getLang() == "he") "מוריד: ${storeProgress}%" else if (LocaleManager.getLang() == "en") "Downloading: ${storeProgress}%" else "Descargando: ${storeProgress}%"
                                            } else {
                                                if (LocaleManager.getLang() == "he") "הורד" else if (LocaleManager.getLang() == "en") "Download" else "Instalar"
                                            },
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }


                }
            },
            confirmButton = {
                TextButton(onClick = { showStoreDialog = false }) {
                    Text(
                        text = if (LocaleManager.getLang() == "he") "סגור" else if (LocaleManager.getLang() == "en") "Close" else "Cerrar",
                        color = accentOrange,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            containerColor = navyDark,
            shape = RoundedCornerShape(18.dp)
        )
    }

    // ──────────────────────────────────────────────
    // Actualizar aplicaciones por Google Play (antes del PIN)
    // ──────────────────────────────────────────────
    LaunchedEffect(showAppUpdateDialog) {
        if (!showAppUpdateDialog) {
            appUpdateSearch = ""
            return@LaunchedEffect
        }
        isUpdatableLoading = true
        updatableApps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                com.ejemplo.locksuite.mdm.AppController(context)
                    .getUserApps(loadIcon = false)
                    .filter { !it.isCritical && it.appType != "Sistema" }
            } catch (e: Exception) {
                emptyList()
            }
        }
        isUpdatableLoading = false

        // `instance` es un campo estático, no estado observable de Compose: si se
        // leyera una sola vez, un servicio de accesibilidad que se conecta con el
        // diálogo ya abierto dejaría los botones deshabilitados hasta cerrarlo y
        // volverlo a abrir. Se relee mientras el diálogo esté visible.
        while (true) {
            accessibilityReady = com.ejemplo.locksuite.service.LockSuiteAccessibilityService.instance != null
            delay(1500L)
        }
    }

    if (showAppUpdateDialog) {
        val filtered = remember(updatableApps, appUpdateSearch) {
            val q = appUpdateSearch.trim().lowercase()
            if (q.isEmpty()) updatableApps
            else updatableApps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }

        AlertDialog(
            onDismissRequest = { showAppUpdateDialog = false },
            title = {
                Text(
                    text = if (LocaleManager.getLang() == "he") "עדכון אפליקציות" else if (LocaleManager.getLang() == "en") "Update apps" else "Actualizar apps",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = if (LocaleManager.getLang() == "he")
                            "המסך יוסתר בזמן העדכון. בסיום, החנות תיסגר והחסימות יחזרו."
                        else if (LocaleManager.getLang() == "en")
                            "The screen stays covered while it updates. When it finishes, the Play Store closes and the blocks come back on."
                        else
                            "La pantalla queda tapada mientras se actualiza. Al terminar, Google Play se cierra y los bloqueos vuelven solos.",
                        color = Color.White.copy(alpha = 0.65f),
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    if (!accessibilityReady) {
                        Text(
                            text = "⚠ El servicio de accesibilidad de LockSuite no está activo. Sin él la pantalla no se puede tapar, así que la actualización queda deshabilitada.",
                            color = Color(0xFFE67E22),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                    }

                    OutlinedTextField(
                        value = appUpdateSearch,
                        onValueChange = { appUpdateSearch = it },
                        singleLine = true,
                        placeholder = {
                            Text(
                                if (LocaleManager.getLang() == "en") "Search app..." else "Buscar aplicación...",
                                color = Color.Gray
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accentOrange,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.4f),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    val updateListMaxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.42f)
                        .dp
                        .coerceIn(120.dp, 300.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = updateListMaxHeight),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isUpdatableLoading) {
                            CircularProgressIndicator(color = accentOrange)
                        } else if (filtered.isEmpty()) {
                            Text(
                                text = if (LocaleManager.getLang() == "en") "No apps found." else "No se encontraron aplicaciones.",
                                color = Color.White.copy(alpha = 0.7f),
                                textAlign = TextAlign.Center
                            )
                        } else {
                            androidx.compose.foundation.lazy.LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(filtered.size) { index ->
                                    val app = filtered[index]
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(navyMedium.copy(alpha = 0.5f), shape = RoundedCornerShape(12.dp))
                                            .padding(12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(app.label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(app.packageName, color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp)
                                        }
                                        Button(
                                            onClick = {
                                                val error = com.ejemplo.locksuite.util.UpdateFlowManager.start(
                                                    context = context,
                                                    packageName = app.packageName,
                                                    source = com.ejemplo.locksuite.util.UpdateFlowManager.SOURCE_LOCAL,
                                                    cancelable = true
                                                )
                                                if (error != null) {
                                                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                                                } else {
                                                    showAppUpdateDialog = false
                                                }
                                            },
                                            enabled = accessibilityReady,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = accentOrange,
                                                contentColor = navyDark,
                                                disabledContainerColor = Color.White.copy(alpha = 0.1f),
                                                disabledContentColor = Color.White.copy(alpha = 0.4f)
                                            ),
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                        ) {
                                            Text(
                                                text = if (LocaleManager.getLang() == "he") "עדכן" else if (LocaleManager.getLang() == "en") "Update" else "Actualizar",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAppUpdateDialog = false }) {
                    Text(
                        text = if (LocaleManager.getLang() == "he") "סגור" else if (LocaleManager.getLang() == "en") "Close" else "Cerrar",
                        color = accentOrange,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            containerColor = navyDark,
            shape = RoundedCornerShape(18.dp)
        )
    }
}
