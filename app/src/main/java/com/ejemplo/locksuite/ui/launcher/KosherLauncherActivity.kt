package com.ejemplo.locksuite.ui.launcher

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.ejemplo.locksuite.mdm.AppController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

data class AppItem(
    val packageName: String,
    val label: String,
    val launchIntent: Intent,
    val kosherIcon: KosherAppIcon,
    val resolveInfo: ResolveInfo?,
    /** Ícono propio de la app, ya leído y a tamaño chico. Solo para las que no tienen uno kosher. */
    val nativeIcon: Bitmap? = null
)

class KosherLauncherActivity : ComponentActivity() {

    companion object {
        @Volatile private var current = java.lang.ref.WeakReference<KosherLauncherActivity>(null)

        /** Con la pantalla apagada Android no avisa que la de fábrica la tapó: pasado este tiempo se cierra igual. */
        private const val CLOSE_ANYWAY_MS = 8_000L

        /** Marca si esta pantalla estaba en frente antes de una actualización de LockSuite. */
        const val PREF_LAUNCHER_IN_FRONT = "kosher_launcher_was_in_front"

        private fun onMain(block: () -> Unit) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { block() }
        }

        fun isCurrentlyInFront(): Boolean = current.get()?.isInFront() == true

        fun markInFront(context: Context, inFront: Boolean, synchronous: Boolean = false) {
            try {
                val editor = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(context)
                    .edit()
                    .putBoolean(PREF_LAUNCHER_IN_FRONT, inFront)
                if (synchronous) editor.commit() else editor.apply()
            } catch (_: Exception) {}
        }

        /**
         * Cierra esta pantalla si está abierta: va junto con deshabilitarla (31/12/2026, B.173). Si no, seguía a la
         * vista hasta 10 segundos (es lo que tarda Android en avisar del cambio) o hasta que el usuario saliera.
         * Ver también `PolicyReconciler.estadoParaApagarLauncher`.
         */
        fun closeOpen() = onMain { current.get()?.close() }

        /** Se acaba de encender el kiosco: si esta pantalla está a la vista, se ancla ya, sin esperar a volver a ella. */
        fun pinIfInFront() = onMain { current.get()?.takeIf { it.isInFront() }?.pinIfKiosk() }

        /**
         * Suelta el anclaje del kiosco sin cerrar esta pantalla. Va ANTES de vaciar la lista de apps permitidas: Android
         * cierra las pantallas ancladas que se quedan sin permiso, y acá eso es quedarse sin la de inicio.
         */
        fun unpin() {
            val open = current.get() ?: return
            try {
                if (open.isPinned()) open.stopLockTask()
            } catch (e: Exception) {
                // Hasta Android 8.1 no deja si lo que está adelante es otra app anclada: esa la cierra Android.
                android.util.Log.w("KosherLauncher", "No se pudo soltar el anclaje: ${e.message}")
            }
        }
    }

    private var batteryPercent by mutableIntStateOf(100)
    private var isBluetoothEnabled by mutableStateOf(false)
    private var currentTime by mutableStateOf("")

    // ─────────────────────────────────────────────────────────────────────────
    // MODO TELÉFONO DE TECLAS  (2/9/2026)
    //
    // Pedido del dueño: un modo kiosco al estilo KeyLauncher, manejado con botones, con
    // opción de apagar el táctil. El estado vive acá y no en Compose porque las teclas
    // físicas llegan por `onKeyDown()` de la Activity — ver el comentario de cabecera de
    // NokiaKeypadScreen para el porqué completo.
    // ─────────────────────────────────────────────────────────────────────────

    /** ¿Está el menú abierto? Si no, se ve la pantalla de inicio con el reloj. */
    private var nokiaEnMenu by mutableStateOf(false)

    /** Índice absoluto de la app seleccionada dentro de la lista completa. */
    private var nokiaSeleccion by mutableIntStateOf(0)

    /** Lista de apps que el modo teclas está mostrando. */
    private var nokiaApps by mutableStateOf<List<AppItem>>(emptyList())
    private var nokiaKeypadMode by mutableStateOf(false)
    private var nokiaTouchEnabled by mutableStateOf(true)

    /** Lista de apps del lanzador normal. `null` = todavía no se leyó ninguna vez. */
    private var launcherApps by mutableStateOf<List<AppItem>?>(null)

    /** Lectura de apps en curso; si llega otro pedido, reemplaza al anterior. */
    private var appsLoad: Job? = null

    /**
     * Avisa que cambió qué apps se pueden usar mientras la pantalla de inicio está a la vista.
     *
     * 30/12/2026 (B.173): suspender y liberar apps no cuenta como «instalar», así que no movía
     * `launcher_packages_version`. Con la suspensión de emergencia encendida, un equipo recién
     * reiniciado armaba esta lista justo mientras la accesibilidad levantaba y TODAS las apps
     * estaban suspendidas: quedaba la pantalla de inicio vacía, y vacía seguía después de que se
     * liberaran, hasta instalar algo o reiniciar.
     */
    private val appsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = reloadApps(debounceMs = 400L)
    }

    private var nokiaFecha by mutableStateOf("")

    /**
     * Momento en que empezó una pulsación sostenida en la esquina superior derecha.
     *
     * ⚠️ ES LA SALIDA DE EMERGENCIA DEL MODO SIN TÁCTIL, Y NO HAY QUE SACARLA.
     *
     * Con el táctil apagado, un equipo **sin teclas físicas** —o sea cualquier celular
     * táctil común— queda manejable solo desde el panel web. Si además se cae la red, no
     * hay forma de recuperarlo en la mano. Por eso se conserva un gesto deliberadamente
     * incómodo (mantener 3 segundos en la esquina superior derecha) que abre la pantalla
     * de administrador: es imposible de hacer sin querer y suficiente para no quedarse
     * afuera. Está documentado a propósito: una salida de emergencia secreta que nadie
     * recuerda no sirve de nada.
     */
    private var toqueEsquinaDesde = 0L
    private val emergencyHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val openAdminRunnable = Runnable {
        toqueEsquinaDesde = 0L
        abrirAdminEmergencia()
    }

    private fun abrirAdminEmergencia() {
        toqueEsquinaDesde = 0L
        try {
            startActivity(
                Intent(this, com.ejemplo.locksuite.ui.auth.LoginActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            batteryPercent = if (level != -1 && scale != -1 && scale > 0) {
                (level * 100 / scale.toFloat()).toInt()
            } else {
                100
            }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                isBluetoothEnabled = (state == BluetoothAdapter.STATE_ON)
            }
        }
    }

    private var clockTimer: Timer? = null

    /** Ya se pidió cerrarla y falta que la de fábrica la tape. */
    private var closing = false
    private val closeHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun isInFront(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    /** ¿Tiene que estar esta pantalla? No, si está apagada o si LockSuite está suspendida o borrada. */
    private fun isAllowed(): Boolean {
        val prefs = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this)
        return prefs.getBoolean("kosher_launcher_enabled", false) &&
            !prefs.getBoolean("locksuite_suspended", false) &&
            !prefs.getBoolean("locksuite_purged", false)
    }

    private fun close() {
        if (isFinishing) return
        markInFront(this, false, synchronous = true)
        // Anclada por el kiosco, Android no la deja cerrarse.
        unpin()
        val openFirst = com.ejemplo.locksuite.mdm.PolicyReconciler.abrirLaDeFabricaAntesDeCerrar(Build.VERSION.SDK_INT, isInFront())
        if (!openFirst || !com.ejemplo.locksuite.mdm.PolicyManager(this).openFactoryHome()) {
            finish()
            return
        }
        closing = true
        closeHandler.removeCallbacksAndMessages(null)
        closeHandler.postDelayed({ closeIfCovered() }, CLOSE_ANYWAY_MS)
    }

    /** Termina lo que empezó [close], salvo que en el medio la hayan vuelto a encender. */
    private fun closeIfCovered() {
        if (!closing) return
        closing = false
        if (!isAllowed()) finish()
    }

    override fun onStop() {
        super.onStop()
        closeIfCovered()
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = java.lang.ref.WeakReference(this)

        // Guarda defensiva: si el launcher kosher no debe estar activo (p. ej. apagado,
        // suspendido o purgado tras actualizar desde una versión anterior con priority="1000"),
        // deshabilitar el componente sin borrar la preferencia de suspensión y salir al HOME real.
        if (com.ejemplo.locksuite.LockSuiteApplication.isStorageUnlocked(this) && !isAllowed()) {
            val policy = com.ejemplo.locksuite.mdm.PolicyManager(this)
            try {
                policy.disableKosherLauncherIfInactive()
            } catch (_: Throwable) {}
            policy.openFactoryHome()
            finish()
            return
        }

        // Ocultar la barra de estado únicamente en la ventana del launcher (la barra inferior de navegación queda 100% funcional)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        insetsController.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        // Evitar que se cierre la actividad por el botón back — el launcher debe quedar fijo

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // No hacer nada
            }
        })

        // Consultar estado inicial de Bluetooth
        try {
            @Suppress("DEPRECATION")
            val bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()
            isBluetoothEnabled = bluetoothAdapter?.isEnabled ?: false
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Actualizar la hora inmediatamente
        updateTime()

        // Modo teléfono de teclas: pantalla completamente distinta, mismo launcher.
        val prefsLauncher = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this)
        nokiaKeypadMode = prefsLauncher.getBoolean("nokia_keypad_mode", false)
        nokiaTouchEnabled = prefsLauncher.getBoolean("nokia_touch_enabled", true)
        if (nokiaKeypadMode) actualizarFechaNokia()
        setContent {
            if (nokiaKeypadMode) {
                NokiaKeypadScreen(
                    apps = nokiaApps,
                    enMenu = nokiaEnMenu,
                    seleccion = nokiaSeleccion,
                    pagina = if (nokiaApps.isEmpty()) 0 else nokiaSeleccion / 9,
                    hora = currentTime,
                    fecha = nokiaFecha,
                    bateria = batteryPercent,
                    touchHabilitado = nokiaTouchEnabled,
                    onAbrirMenu = { nokiaEnMenu = true },
                    onVolverInicio = { nokiaEnMenu = false },
                    onSeleccionarApp = { indice ->
                        nokiaSeleccion = indice
                        abrirSeleccionNokia()
                    },
                    onApagarPantalla = {
                        try {
                            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                            dpm.lockNow()
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                )
            } else {
                LauncherScreen(
                    batteryPercent = batteryPercent,
                    isBluetoothEnabled = isBluetoothEnabled,
                    currentTime = currentTime,
                    appsList = launcherApps.orEmpty()
                )
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MODO TELÉFONO DE TECLAS — carga de apps, teclado y bloqueo del táctil
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Vuelve a leer las apps fuera del hilo de la pantalla y cambia la lista solo si es distinta.
     *
     * Se lee en cada vuelta a la pantalla de inicio (y ante cada aviso de [appsReceiver]) en vez de
     * confiar en un número de versión: así no importa por qué camino cambió una app. Mientras se
     * lee queda a la vista la lista anterior, y si la lectura falla también.
     */
    private fun reloadApps(debounceMs: Long = 0L) {
        appsLoad?.cancel()
        val keypadMode = nokiaKeypadMode
        val appContext = applicationContext
        appsLoad = lifecycleScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val fresh = withContext(Dispatchers.IO) {
                try {
                    if (keypadMode) cargarAppsNokia() else loadLauncherApps(appContext)
                } catch (e: Throwable) {
                    android.util.Log.w("KosherLauncher", "No se pudo leer la lista de apps: ${e.message}")
                    null
                }
            } ?: return@launch
            if (keypadMode) showKeypadApps(fresh)
            else if (!sameApps(launcherApps, fresh)) launcherApps = fresh
        }
    }

    /** Cambia la lista del modo teclas sin mover la selección de la app en la que estaba. */
    private fun showKeypadApps(fresh: List<AppItem>) {
        if (sameApps(nokiaApps, fresh)) return
        val selected = nokiaApps.getOrNull(nokiaSeleccion)?.packageName
        val keptIndex = fresh.indexOfFirst { it.packageName == selected }
        nokiaApps = fresh
        nokiaSeleccion = if (keptIndex >= 0) keptIndex
            else nokiaSeleccion.coerceIn(0, (fresh.size - 1).coerceAtLeast(0))
    }

    private fun sameApps(old: List<AppItem>?, new: List<AppItem>): Boolean =
        old != null && old.size == new.size &&
            old.indices.all { old[it].packageName == new[it].packageName && old[it].label == new[it].label }

    /**
     * Apps visibles en el modo teclas.
     *
     * Se apoya en la MISMA regla que el launcher normal (apps con actividad de lanzador,
     * menos las de sistema, menos las ocultas o suspendidas por el MDM). Repetir el
     * criterio con otra lógica habría hecho que un equipo mostrara cosas distintas en cada
     * modo, que es el tipo de diferencia que después nadie entiende de dónde sale.
     */
    private fun cargarAppsNokia(): List<AppItem>? {
        return try {
            val pm = packageManager
            val appController = AppController(this)
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            @Suppress("DEPRECATION")
            val resueltas = pm.queryIntentActivities(mainIntent, 0)
            val ocultasDelSistema = setOf(
                packageName, "com.android.settings", "com.android.systemui",
                "com.android.providers.telephony", "com.android.packageinstaller",
                "com.google.android.packageinstaller", "com.android.phone",
                "com.google.android.gms", "com.google.android.gsf"
            )
            val lista = resueltas.mapNotNull { ri ->
                val pkg = ri.activityInfo.packageName
                if (pkg in ocultasDelSistema) return@mapNotNull null
                try {
                    if (appController.isAppHidden(pkg) || appController.isAppSuspended(pkg)) {
                        return@mapNotNull null
                    }
                } catch (_: Exception) {}
                val label = ri.loadLabel(pm).toString()
                val intent = pm.getLaunchIntentForPackage(pkg) ?: return@mapNotNull null
                AppItem(pkg, label, intent, AppIconMapper.getMapping(pkg, label), ri)
            }.distinctBy { it.packageName }.toMutableList()

            val settingsIcon = AppIconMapper.getMapping("com.ejemplo.locksuite.settings", "Ajustes")
            val customSettingsIntent = Intent(this, KosherSettingsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            lista.add(
                AppItem(
                    "com.ejemplo.locksuite.settings",
                    "Ajustes",
                    customSettingsIntent,
                    settingsIcon,
                    null
                )
            )
            // Tienda única (B.101 / B.134): entrada única en el menú mientras esté abierta y visible.
            if (com.ejemplo.locksuite.mdm.LauncherIconsManager.shouldShowPlayStoreIcon(this)) {
                lista.add(PlayStoreTile.item(this))
            }
            // Verificación Google confinada como acceso propio (B.147), configurable por el usuario.
            if (com.ejemplo.locksuite.mdm.LauncherIconsManager.shouldShowGoogleVerifyIcon(this)) {
                lista.add(GoogleVerifyTile.item(this))
            }
            // Tiendas Seguras con IA (solo las que el administrador habilitó).
            lista.addAll(SafeShoppingTiles.enabledItems(this))
            lista.sortedBy { NokiaIconSet.para(it.packageName, it.label).label.lowercase() }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun actualizarFechaNokia() {
        nokiaFecha = try {
            SimpleDateFormat("EEEE d 'de' MMMM", Locale("es", "AR")).format(Date())
                .replaceFirstChar { it.uppercase() }
        } catch (e: Exception) {
            ""
        }
    }

    private fun abrirSeleccionNokia() {
        val app = nokiaApps.getOrNull(nokiaSeleccion) ?: return
        try {
            startActivity(app.launchIntent.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Teclas del modo teléfono.
     *
     * Se maneja en `onKeyDown` y no con el foco de Compose a propósito (ver el comentario
     * de cabecera de `NokiaKeypadScreen`).
     *
     * Un detalle que importa: **el movimiento de la cruceta NO envuelve entre páginas por
     * accidente**. La selección es un índice absoluto sobre la lista completa, así que
     * bajar en la última fila pasa a la página siguiente de forma natural, y arriba en la
     * primera fila no hace nada en vez de saltar al final. En un menú de teclas, un salto
     * inesperado de página es lo que hace que el usuario se pierda.
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (!nokiaKeypadMode) {
            return super.onKeyDown(keyCode, event)
        }
        val total = nokiaApps.size

        // Dígitos 1..9: atajo directo a la casilla de esa posición en la página actual.
        if (keyCode in android.view.KeyEvent.KEYCODE_1..android.view.KeyEvent.KEYCODE_9) {
            if (!nokiaEnMenu) nokiaEnMenu = true
            val enPagina = keyCode - android.view.KeyEvent.KEYCODE_1
            val destino = (nokiaSeleccion / 9) * 9 + enPagina
            if (destino < total) {
                nokiaSeleccion = destino
                abrirSeleccionNokia()
            }
            return true
        }

        when (keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER -> {
                if (nokiaEnMenu) abrirSeleccionNokia() else nokiaEnMenu = true
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_UP -> {
                if (nokiaEnMenu && nokiaSeleccion - 3 >= 0) nokiaSeleccion -= 3
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (nokiaEnMenu && nokiaSeleccion + 3 < total) nokiaSeleccion += 3
                else if (!nokiaEnMenu) nokiaEnMenu = true
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (nokiaEnMenu && nokiaSeleccion > 0) nokiaSeleccion -= 1
                return true
            }
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (nokiaEnMenu && nokiaSeleccion + 1 < total) nokiaSeleccion += 1
                return true
            }
            android.view.KeyEvent.KEYCODE_SOFT_LEFT,
            android.view.KeyEvent.KEYCODE_MENU -> {
                if (nokiaEnMenu) abrirSeleccionNokia() else nokiaEnMenu = true
                return true
            }
            android.view.KeyEvent.KEYCODE_SOFT_RIGHT -> {
                if (nokiaEnMenu) {
                    nokiaEnMenu = false
                } else {
                    try {
                        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                        dpm.lockNow()
                    } catch (_: Exception) {}
                }
                return true
            }
            android.view.KeyEvent.KEYCODE_BACK -> {
                // Atrás vuelve al inicio; desde el inicio no hace nada (el launcher es fijo).
                nokiaEnMenu = false
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * Bloqueo del táctil dentro del launcher.
     *
     * ⚠️ ALCANCE REAL, DICHO SIN ADORNOS: **esto apaga el táctil de ESTA pantalla, no del
     * equipo.** Android no le da a una app —ni siquiera a un Device Owner— ninguna forma de
     * desactivar el digitalizador para todo el sistema; eso necesita permisos de plataforma
     * o root. O sea: con esto encendido, el launcher solo responde a teclas, pero si el
     * usuario logra abrir otra app, dentro de esa app el táctil funciona.
     *
     * Lo que sí lo convierte en un modo de teclas de verdad es combinarlo con el kiosco
     * (Lock Task): con los dos encendidos, el equipo solo abre las apps de la lista y el
     * launcher no responde al dedo. Están pensados para usarse juntos.
     *
     * La salida de emergencia (3 segundos en la esquina superior derecha) está explicada
     * en el campo `toqueEsquinaDesde`.
     */
    /**
     * Detección de gestos de emergencia en el launcher:
     *
     * 1. **15 segundos en la esquina superior derecha (ACTIVO POR DEFECTO)**:
     *    En cualquier modo (launcher normal o teclas), si se mantiene presionado durante
     *    15 segundos en la esquina superior derecha, se abre LoginActivity.
     *    Permite al administrador recuperar el acceso físico siempre.
     *
     * 2. **3 segundos en la esquina superior derecha (SOLO MODO TECLAS SIN TÁCTIL)**:
     *    Si el modo teléfono de teclas está activo y el táctil fue apagado a propósito
     *    (`nokia_touch_enabled = false`), 3 segundos alcanzan para no trabar el equipo.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev == null) return super.dispatchTouchEvent(ev)

        val modoTeclas = nokiaKeypadMode
        val touchBloqueado = modoTeclas && !nokiaTouchEnabled

        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val enEsquina = ev.x > width * 0.8f && ev.y < height * 0.15f
        val tiempoRequerido = if (touchBloqueado) 3000L else 15000L

        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                if (enEsquina) {
                    toqueEsquinaDesde = android.os.SystemClock.elapsedRealtime()
                    emergencyHandler.removeCallbacks(openAdminRunnable)
                    emergencyHandler.postDelayed(openAdminRunnable, tiempoRequerido)
                } else {
                    toqueEsquinaDesde = 0L
                    emergencyHandler.removeCallbacks(openAdminRunnable)
                }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!enEsquina) {
                    toqueEsquinaDesde = 0L
                    emergencyHandler.removeCallbacks(openAdminRunnable)
                }
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                emergencyHandler.removeCallbacks(openAdminRunnable)
                val duracion = if (toqueEsquinaDesde > 0L) {
                    android.os.SystemClock.elapsedRealtime() - toqueEsquinaDesde
                } else 0L
                toqueEsquinaDesde = 0L
                if (duracion >= tiempoRequerido) {
                    abrirAdminEmergencia()
                }
            }
        }

        return if (touchBloqueado) {
            true
        } else {
            super.dispatchTouchEvent(ev)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refrescarModoNokia()
    }

    private fun refrescarModoNokia() {
        val prefsLauncher = com.ejemplo.locksuite.util.PrefsHelper.getMdmPrefs(this)
        val nuevoModoNokia = prefsLauncher.getBoolean("nokia_keypad_mode", false)
        val nuevoTouchNokia = prefsLauncher.getBoolean("nokia_touch_enabled", true)
        nokiaKeypadMode = nuevoModoNokia
        nokiaTouchEnabled = nuevoTouchNokia
        if (nuevoModoNokia) {
            actualizarFechaNokia()
        }
        reloadApps()
    }

    override fun onResume() {
        super.onResume()

        // Invalidación de apps y refresco reactivo de modo Nokia / touch
        refrescarModoNokia()

        // ── KIOSCO REAL DEL SO (Lock Task, 2/9/2026) ──
        //
        // Copiado de A Bloq (`KioskActivity`). Con el interruptor encendido, esta Activity
        // se ancla: a partir de acá el sistema **solo deja abrir los paquetes de la lista
        // blanca** (ver PolicyManager.applyKioskLockTask), y lo hace cumplir Android, no
        // LockSuite. Sin esto, la lista de apps permitidas del launcher es solo una
        // decisión de interfaz: una notificación o un enlace profundo alcanza para abrir
        // cualquier app.
        //
        // Va en onResume() y no en onCreate() a propósito: si el sistema saca la Activity
        // del anclaje por cualquier motivo (una actualización, un fallo del sistema), al
        // volver a primer plano se vuelve a anclar sola.
        //
        // Se comprueba `lockTaskModeState` antes de llamar: `startLockTask()` estando ya
        // anclado tira excepción en algunas versiones.
        if (isAllowed()) {
            markInFront(this, true)
        }
        pinIfKiosk()

        // Registrar receivers
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        registerAppsReceiver()

        // Iniciar actualizaciones del reloj
        startClockUpdates()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // El usuario salió a otra app voluntariamente; si en cambio `installPackageLI`
        // mata el proceso durante una actualización, este callback NO corre.
        markInFront(this, false)
    }

    private fun isPinned(): Boolean =
        (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).lockTaskModeState !=
            android.app.ActivityManager.LOCK_TASK_MODE_NONE

    private fun pinIfKiosk() {
        try {
            val kiosk = com.ejemplo.locksuite.mdm.PolicyManager(this).isKioskLockTaskEnabled()
            if (kiosk && isAllowed() && !isPinned()) startLockTask()
        } catch (e: Exception) {
            // Nunca dejar que esto impida que la pantalla de inicio se muestre: un launcher
            // que no arranca es un equipo inutilizable.
            e.printStackTrace()
        }
    }

    override fun onPause() {
        super.onPause()
        emergencyHandler.removeCallbacks(openAdminRunnable)
        toqueEsquinaDesde = 0L
        // Detener timer del reloj para no consumir recursos cuando no se ve
        clockTimer?.cancel()
        clockTimer = null

        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(bluetoothReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(appsReceiver)
        } catch (_: Exception) {}
    }

    private fun registerAppsReceiver() {
        try {
            val suspension = IntentFilter().apply {
                // Las constantes de Intent son de Android 9; el aviso existe desde Android 7.
                addAction("android.intent.action.PACKAGES_SUSPENDED")
                addAction("android.intent.action.PACKAGES_UNSUSPENDED")
            }
            val packages = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
            ContextCompat.registerReceiver(this, appsReceiver, suspension, ContextCompat.RECEIVER_NOT_EXPORTED)
            ContextCompat.registerReceiver(this, appsReceiver, packages, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            android.util.Log.w("KosherLauncher", "Sin aviso de cambios de apps: ${e.message}")
        }
    }

    private fun updateTime() {
        runOnUiThread {
            val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
            currentTime = sdf.format(Date())
            if (nokiaKeypadMode) {
                actualizarFechaNokia()
            }
        }
    }

    private fun startClockUpdates() {
        clockTimer?.cancel()
        clockTimer = Timer().also { timer ->
            timer.scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    updateTime()
                }
            }, 0, 30_000L) // Cada 30 segundos es suficiente para HH:mm
        }
    }
}

/** Íconos propios de las apps, a tamaño chico. Se vuelven a leer solo si la app se actualizó. */
private object LauncherIconCache {
    /** Se muestran a 38 dp. */
    private const val SIZE_PX = 128
    private val icons = android.util.LruCache<String, Bitmap>(60)

    fun load(pm: android.content.pm.PackageManager, info: ResolveInfo): Bitmap? {
        // La ruta del APK cambia con cada actualización: sirve de versión sin preguntar nada.
        val key = info.activityInfo.applicationInfo?.sourceDir ?: info.activityInfo.packageName
        icons.get(key)?.let { return it }
        // `Throwable`: hay apps con un ícono gigante, y quedarse sin memoria no es una `Exception`.
        return try {
            info.loadIcon(pm)?.toBitmap(SIZE_PX, SIZE_PX)?.also { icons.put(key, it) }
        } catch (_: Throwable) {
            null
        }
    }
}

/** Apps del lanzador normal, ya filtradas y ordenadas. Hace muchas consultas al sistema: nunca en el hilo de la pantalla. */
private fun loadLauncherApps(context: Context): List<AppItem> {
    val pm = context.packageManager
    val appController = AppController(context)
    val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
    }
    @Suppress("DEPRECATION")
    val resolved = pm.queryIntentActivities(mainIntent, 0)

    // Set de paquetes del sistema que no deben mostrarse en el launcher
    val systemHiddenPackages = setOf(
        context.packageName,          // LockSuite mismo
        "com.android.settings",       // Ajustes nativos
        "com.android.systemui",
        "com.android.providers.telephony",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.phone",
        "com.google.android.gms",     // Google Play Services
        "com.google.android.gsf"      // Google Services Framework
    )

    val list = resolved.mapNotNull { resolveInfo ->
        val pkg = resolveInfo.activityInfo.packageName
        // Excluir paquetes del sistema que no sirven al usuario
        if (pkg in systemHiddenPackages) {
            return@mapNotNull null
        }
        // Excluir apps ocultas/suspendidas por el MDM
        try {
            if (appController.isAppHidden(pkg) || appController.isAppSuspended(pkg)) {
                return@mapNotNull null
            }
        } catch (_: Exception) {}

        val label = resolveInfo.loadLabel(pm).toString()
        val kosherIcon = AppIconMapper.getMapping(pkg, label)
        val launchIntent = pm.getLaunchIntentForPackage(pkg) ?: return@mapNotNull null

        // Excluir lectores de PDF del escritorio (solo se abrirán al pulsar un .pdf en Archivos)
        val pkgLower = pkg.lowercase()
        val labelLower = label.lowercase()
        if (kosherIcon.label == "Lector PDF" || pkgLower.contains("pdf") || labelLower.contains("pdf")) {
            return@mapNotNull null
        }

        val nativeIcon = if (kosherIcon.isCustom) null else LauncherIconCache.load(pm, resolveInfo)
        AppItem(pkg, kosherIcon.label, launchIntent, kosherIcon, resolveInfo, nativeIcon)
    }.distinctBy { it.packageName }.toMutableList()

    // Añadir nuestros propios Ajustes Kosher al final
    val settingsIcon = AppIconMapper.getMapping("com.ejemplo.locksuite.settings", "Ajustes")
    val customSettingsIntent = Intent(context, KosherSettingsActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }
    list.add(
        AppItem(
            "com.ejemplo.locksuite.settings",
            "Ajustes",
            customSettingsIntent,
            settingsIcon,
            null
        )
    )

    // Tienda única (B.101 / B.134) en la grilla del lanzador kosher.
    if (com.ejemplo.locksuite.mdm.LauncherIconsManager.shouldShowPlayStoreIcon(context)) {
        list.add(PlayStoreTile.item(context))
    }

    // Verificación Google confinada como ícono propio en la grilla del lanzador kosher (B.147).
    if (com.ejemplo.locksuite.mdm.LauncherIconsManager.shouldShowGoogleVerifyIcon(context)) {
        list.add(GoogleVerifyTile.item(context))
    }
    // Tiendas Seguras con IA (solo las que el administrador habilitó).
    list.addAll(SafeShoppingTiles.enabledItems(context))

    // Ordenar según prioridad solicitada por el usuario:
    // Grupo 1: Galería, Archivos, Música, Grabadora
    // Grupo 2: Calendario, Calculadora, Reloj, Notas
    // Grupo 3: Resto de las aplicaciones
    // Grupo 4: Ajustes y Bluetooth (al final de todo)
    fun getAppSortingWeight(item: AppItem): Int {
        val lbl = item.label
        val pkg = item.packageName.lowercase()
        if (pkg == "com.ejemplo.locksuite.settings" || lbl == "Ajustes" || 
            pkg.contains("bluetooth") || lbl.lowercase().contains("bluetooth")) {
            return 4
        }
        if (item.packageName == PlayStoreTile.PACKAGE || item.packageName == GoogleVerifyTile.PACKAGE) {
            return 2
        }
        if (lbl == "Galería" || lbl == "Archivos" || lbl == "Música" || lbl == "Grabadora") {
            return 1
        }
        if (lbl == "Calendario" || lbl == "Calculadora" || lbl == "Reloj" || lbl == "Notas") {
            return 2
        }
        return 3
    }

    list.sortWith(Comparator { a, b ->
        val wA = getAppSortingWeight(a)
        val wB = getAppSortingWeight(b)
        if (wA != wB) {
            wA.compareTo(wB)
        } else {
            a.label.compareTo(b.label, ignoreCase = true)
        }
    })
    return list
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LauncherScreen(
    batteryPercent: Int,
    isBluetoothEnabled: Boolean,
    currentTime: String,
    appsList: List<AppItem>
) {
    val itemsPerPage = 4
    val pagesCount = remember(appsList) {
        maxOf(1, (appsList.size + itemsPerPage - 1) / itemsPerPage)
    }
    val pagerState = rememberPagerState(pageCount = { pagesCount })

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF151821), // Slate/Gris azulado oscuro
                        Color(0xFF090A0F)  // Negro pizarra
                    )
                )
            )
    ) {
        // ─── BARRA DE ESTADO PERSONALIZADA ───
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .background(Color(0x15FFFFFF)) // Traslucidez elegante
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = currentTime,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isBluetoothEnabled) {
                    Icon(
                        imageVector = Icons.Filled.Bluetooth,
                        contentDescription = null,
                        tint = Color(0xFF00B0FF),
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(
                    text = "$batteryPercent%",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.width(4.dp))
                // Indicador gráfico de batería
                Box(
                    modifier = Modifier
                        .size(width = 20.dp, height = 10.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0xFF444444))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(batteryPercent / 100f)
                            .background(
                                when {
                                    batteryPercent > 50 -> Color(0xFF4CAF50)
                                    batteryPercent > 20 -> Color(0xFFFF9800)
                                    else -> Color(0xFFF44336)
                                }
                            )
                    )
                }
            }
        }

        // ─── CUADRÍCULA DE APPS ───
        if (appsList.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text("No hay aplicaciones disponibles", color = Color.Gray, fontSize = 14.sp)
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { pageIndex ->
                    val startIdx = pageIndex * itemsPerPage
                    val pageItems = appsList.subList(
                        startIdx.coerceAtMost(appsList.size),
                        (startIdx + itemsPerPage).coerceAtMost(appsList.size)
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 16.dp),
                        verticalArrangement = Arrangement.SpaceEvenly
                    ) {
                        for (row in 0..1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                for (col in 0..1) {
                                    val index = row * 2 + col
                                    if (index < pageItems.size) {
                                        AppLauncherItem(app = pageItems[index])
                                    } else {
                                        // Espaciador vacío para mantener la cuadrícula simétrica
                                        Spacer(modifier = Modifier.size(width = 110.dp, height = 110.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ─── INDICADOR DE PÁGINAS ───
        if (pagesCount > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(pagesCount) { i ->
                    val active = pagerState.currentPage == i
                    Box(
                        modifier = Modifier
                            .size(if (active) 8.dp else 6.dp)
                            .clip(CircleShape)
                            .background(if (active) Color(0xFFFF9100) else Color.DarkGray)
                    )
                    if (i < pagesCount - 1) {
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun AppLauncherItem(app: AppItem) {
    val context = LocalContext.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(110.dp)
            .clickable {
                try {
                    context.startActivity(app.launchIntent)
                } catch (e: Exception) {
                    Toast
                        .makeText(context, "Error abriendo ${app.label}", Toast.LENGTH_SHORT)
                        .show()
                }
            }
            .padding(vertical = 4.dp)
    ) {
        Card(
            modifier = Modifier.size(72.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Color.Transparent)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                app.kosherIcon.gradientStart,
                                app.kosherIcon.gradientEnd
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (app.kosherIcon.isCustom) {
                    // Icono vectorial minimalista
                    Icon(
                        imageVector = app.kosherIcon.icon,
                        contentDescription = app.label,
                        tint = Color.White,
                        modifier = Modifier.size(36.dp)
                    )
                } else {
                    // Icono nativo de la app (apps no mapeadas)
                    val iconBitmap = app.nativeIcon
                    if (iconBitmap != null) {
                        Image(
                            bitmap = iconBitmap.asImageBitmap(),
                            contentDescription = app.label,
                            modifier = Modifier.size(38.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Android,
                            contentDescription = app.label,
                            tint = Color.White,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = app.label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp)
        )
    }
}
