package com.ejemplo.locksuite.ui.shopping

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.ejemplo.locksuite.R
import com.ejemplo.locksuite.mdm.SafeShoppingPolicy
import com.ejemplo.locksuite.mdm.SafeShoppingStateStore
import com.ejemplo.locksuite.mdm.SafeShoppingStore
import com.ejemplo.locksuite.shopping.BodyCensorEngine
import com.ejemplo.locksuite.shopping.SafeShoppingImageInterceptor
import com.ejemplo.locksuite.shopping.SafeShoppingModelManager
import com.ejemplo.locksuite.util.WebCookies
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Actividad base de las 3 Tiendas Seguras con IA (Mercado Libre, SHEIN, AliExpress).
 *
 * Corre en el proceso aislado `:shopping` (no afecta la memoria de la VPN/Watchdog/Accesibilidad).
 * NO acepta URLs externas por Intent: cada subclase fija su tienda e ícono propio.
 */
abstract class SafeShoppingActivity : ComponentActivity() {

    abstract val store: SafeShoppingStore

    protected open val iconDrawableRes: Int
        get() = when (store) {
            SafeShoppingStore.MERCADO_LIBRE -> R.drawable.ic_shop_mercadolibre
            SafeShoppingStore.SHEIN -> R.drawable.ic_shop_shein
            SafeShoppingStore.ALIEXPRESS -> R.drawable.ic_shop_aliexpress
            SafeShoppingStore.AMAZON -> R.drawable.ic_shop_amazon
            SafeShoppingStore.AIRBNB -> R.drawable.ic_shop_airbnb
            SafeShoppingStore.BOOKING -> R.drawable.ic_shop_booking
        }

    private companion object {
        const val TAG = "SafeShoppingUI"
        const val BLOCK_TOAST_DEBOUNCE_MS = 2_500L
        const val TAG_DESTROYED = "safe_shop_wv_destroyed"
        val swGuardInstalled = AtomicBoolean(false)

        /**
         * JavaScript defensivo (sin `@JavascriptInterface`):
         * - Desactiva registro de Service Workers (las imágenes deben pasar siempre por `shouldInterceptRequest`).
         * - Oculta reproductores `<video>`, `<source>`, `<audio>` e `<iframe>` de video / streaming.
         * - Oculta banners intrusivos de "Abrir en la app" para una experiencia más nativa.
         */
        const val CLEANUP_JS = """
            (function() {
              try {
                if (navigator.serviceWorker) {
                  if (navigator.serviceWorker.getRegistrations) {
                    navigator.serviceWorker.getRegistrations().then(function(rs) {
                      for (var i = 0; i < rs.length; i++) { rs[i].unregister(); }
                    }).catch(function(){});
                  }
                  navigator.serviceWorker.register = function() {
                    return Promise.reject(new Error('disabled'));
                  };
                }
              } catch (e) {}
              try {
                if (!document.getElementById('ls-safe-shop-css')) {
                  var st = document.createElement('style');
                  st.id = 'ls-safe-shop-css';
                  st.textContent = [
                    'video, source, track, .video-player, [data-testid*="clip"], [class*="clip-player"],',
                    '[class*="video-container"], [class*="videoPlayer"], [class*="SmartBanner"],',
                    '.smart-app-banner, #smartbanner, .app-download-bar, .download-app-banner,',
                    '[class*="app-banner"], [class*="open-app-banner"], [class*="install-app"] {',
                    '  display: none !important; visibility: hidden !important; height: 0 !important;',
                    '  max-height: 0 !important; overflow: hidden !important; pointer-events: none !important;',
                    '}'
                  ].join('\n');
                  (document.head || document.documentElement).appendChild(st);
                }
              } catch (e) {}
              try {
                var vids = document.querySelectorAll('video');
                for (var j = 0; j < vids.length; j++) {
                  try { vids[j].pause(); vids[j].removeAttribute('src'); vids[j].load(); } catch(e) {}
                  try { vids[j].remove(); } catch(e) {}
                }
              } catch (e) {}
            })();
        """

        fun emptyForbidden(reason: String = "Forbidden"): WebResourceResponse =
            WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                reason,
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0))
            )
    }

    private enum class SetupState { CHECKING, DOWNLOADING, READY, ERROR, WEBVIEW_UNAVAILABLE }

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private lateinit var imageInterceptor: SafeShoppingImageInterceptor
    private var activeWebView: WebView? = null
    private var pageUserAgent: String = ""
    private var lastBlockToastAt = 0L
    private var stateReceiverRegistered = false

    private var setupState by mutableStateOf(SetupState.CHECKING)
    private var downloadProgress by mutableFloatStateOf(0f)
    private var downloadStatus by mutableStateOf("Preparando filtro IA local...")
    private var setupError by mutableStateOf<String?>(null)

    private var pageProgress by mutableFloatStateOf(0f)
    private var canGoBack by mutableStateOf(false)
    private var hasLoadError by mutableStateOf(false)
    private var loadErrorMsg by mutableStateOf("")
    private var protectedImagesCount by mutableIntStateOf(0)
    private var showShieldDialog by mutableStateOf(false)
    private var webViewKey by mutableIntStateOf(0)
    private var pageGone by mutableStateOf(false)
    private val pageCrashes = ArrayList<Long>()

    /** Última página pedida (la anota un hilo del WebView). Para distinguirla de sus recursos. */
    @Volatile private var lastPageUrl: String? = null

    /** Ventana auxiliar de los enlaces que piden abrirse aparte. Nunca se muestra. */
    private var popupWebView: WebView? = null

    private val stateChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!SafeShoppingStateStore.readSnapshot(this@SafeShoppingActivity).isStoreAllowed(store)) {
                closeDisabledStore()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Bloqueo inmediato si la tienda está deshabilitada o LockSuite suspendido/purgado
        if (!SafeShoppingStateStore.readSnapshot(this).isStoreAllowed(store)) {
            closeDisabledStore()
            return
        }

        imageInterceptor = SafeShoppingImageInterceptor(applicationContext)
        configureWindowChrome()
        installServiceWorkerGuard(applicationContext)
        registerStateReceiver()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = activeWebView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    finish()
                }
            }
        })

        com.ejemplo.locksuite.ui.theme.LockSuiteMode.init(this)
        setContent {
            com.ejemplo.locksuite.ui.theme.LockSuiteM3Theme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = com.ejemplo.locksuite.ui.theme.lockSuiteColors().bg
                ) {
                    SafeShoppingRoot()
                }
            }
        }

        prepareAiEngine()
    }

    override fun onResume() {
        super.onResume()
        if (!SafeShoppingStateStore.readSnapshot(this).isStoreAllowed(store)) {
            closeDisabledStore()
            return
        }
    }

    override fun onPause() {
        WebCookies.save()
        super.onPause()
    }

    override fun onDestroy() {
        if (stateReceiverRegistered) {
            try {
                unregisterReceiver(stateChangedReceiver)
            } catch (_: Throwable) {}
            stateReceiverRegistered = false
        }
        WebCookies.save()
        closePopup()
        activeWebView?.let { destroyWebView(it, removeFromParent = true) }
        activeWebView = null
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun closeDisabledStore() {
        Toast.makeText(
            this,
            "${store.displayName} está desactivado por el administrador.",
            Toast.LENGTH_SHORT
        ).show()
        try {
            finishAndRemoveTask()
        } catch (_: Throwable) {
            finish()
        }
    }

    private fun registerStateReceiver() {
        if (stateReceiverRegistered) return
        try {
            val filter = IntentFilter(SafeShoppingStateStore.ACTION_SAFE_SHOPPING_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateChangedReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(stateChangedReceiver, filter)
            }
            stateReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo registrar receiver de estado: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun configureWindowChrome() {
        val brandColor = store.brandColorArgb.toInt()
        window.statusBarColor = brandColor
        try {
            WindowCompat.getInsetsController(window, window.decorView)
                .isAppearanceLightStatusBars = store.darkStatusBarIcons
        } catch (_: Throwable) {}

        try {
            val iconBmp = drawableToBitmap(iconDrawableRes, 128)
            val taskDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ActivityManager.TaskDescription(store.displayName, iconDrawableRes, brandColor)
            } else {
                ActivityManager.TaskDescription(store.displayName, iconBmp, brandColor)
            }
            setTaskDescription(taskDesc)
        } catch (_: Throwable) {}
    }

    private fun drawableToBitmap(resId: Int, sizePx: Int): Bitmap? {
        return try {
            val drawable = ContextCompat.getDrawable(this, resId) ?: return null
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    private fun installServiceWorkerGuard(appContext: Context) {
        if (!swGuardInstalled.compareAndSet(false, true)) return
        try {
            val sw = ServiceWorkerController.getInstance()
            sw.serviceWorkerWebSettings.apply {
                allowContentAccess = false
                allowFileAccess = false
            }
            sw.setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                    val reqUrl = request?.url?.toString() ?: return emptyForbidden()
                    if (SafeShoppingPolicy.isVideoUrl(reqUrl)) {
                        return emptyForbidden("Video Blocked")
                    }
                    val snap = SafeShoppingStateStore.readSnapshot(appContext)
                    val allowedStores = SafeShoppingStore.entries.filter { snap.isStoreAllowed(it) }
                    if (allowedStores.isEmpty() || allowedStores.none { SafeShoppingPolicy.isResourceAllowed(it, reqUrl) }) {
                        return emptyForbidden("Blocked Host")
                    }
                    val headers = request.requestHeaders.orEmpty()
                    val accept = headers.entries.firstOrNull { it.key.equals("Accept", true) }?.value
                    val dest = headers.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value
                    if (allowedStores.any { SafeShoppingPolicy.isLikelyImageRequest(it, reqUrl, accept, dest) }) {
                        // Fail-closed: no dejamos pasar imágenes sin revisar dentro de Service Workers
                        return emptyForbidden("Image in SW blocked")
                    }
                    return null
                }
            })
        } catch (_: Throwable) {
            swGuardInstalled.set(false)
        }
    }

    private fun prepareAiEngine() {
        setupState = SetupState.CHECKING
        setupError = null
        downloadProgress = 0f
        downloadStatus = "Preparando filtro IA local..."

        bgExecutor.execute {
            if (BodyCensorEngine.isLoaded()) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) setupState = SetupState.READY
                }
                return@execute
            }

            if (!SafeShoppingModelManager.areModelsReady(applicationContext)) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setupState = SetupState.DOWNLOADING
                        downloadStatus = "Descargando filtro IA local (~7 MB)..."
                    }
                }
                val dl = SafeShoppingModelManager.ensureModelsDownloaded(applicationContext) { pct, msg ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            downloadProgress = pct
                            downloadStatus = msg
                        }
                    }
                }
                if (dl.isFailure) {
                    val msg = dl.exceptionOrNull()?.message ?: "Verificá la conexión a internet."
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            setupError = msg
                            setupState = SetupState.ERROR
                        }
                    }
                    return@execute
                }
            }

            val loaded = BodyCensorEngine.ensureLoaded(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (loaded) {
                    setupState = SetupState.READY
                } else {
                    setupError = "No se pudo iniciar el filtro IA local. Reintentá."
                    setupState = SetupState.ERROR
                }
            }
        }
    }

    private fun startUrl(): String {
        val cc = try {
            Locale.getDefault().country
        } catch (_: Throwable) {
            "AR"
        }
        return SafeShoppingPolicy.homeUrlForCountry(store, cc)
    }

    private fun signOutStore() {
        try {
            activeWebView?.stopLoading()
            activeWebView?.clearHistory()
            val cm = CookieManager.getInstance()
            cm.removeAllCookies { WebCookies.save() }
            WebStorage.getInstance().deleteAllData()
            activeWebView?.loadUrl(startUrl())
            Toast.makeText(this, "Sesión cerrada en ${store.displayName}", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {}
    }

    private fun destroyWebView(wv: WebView, removeFromParent: Boolean = false) {
        if (wv.tag == TAG_DESTROYED) return
        wv.tag = TAG_DESTROYED
        try { wv.stopLoading() } catch (_: Throwable) {}
        if (removeFromParent) {
            try { (wv.parent as? ViewGroup)?.removeView(wv) } catch (_: Throwable) {}
        }
        try { wv.destroy() } catch (_: Throwable) {}
    }

    private fun closePopup() {
        popupWebView?.let { destroyWebView(it) }
        popupWebView = null
    }

    private fun reopenPage() {
        pageGone = false
        hasLoadError = false
        webViewKey++
    }

    private fun notifyBlockedLink(rawUrl: String?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBlockToastAt < BLOCK_TOAST_DEBOUNCE_MS) return
        lastBlockToastAt = now
        Log.i(TAG, "Bloqueado (${store.id}): ${SafeShoppingPolicy.describeForLog(rawUrl)}")
        Toast.makeText(this, "Enlace no permitido en ${store.displayName}", Toast.LENGTH_SHORT).show()
    }

    @Composable
    private fun SafeShoppingRoot() {
        val brandBg = Color(store.brandColorArgb)
        val headerFg = if (store.darkStatusBarIcons) Color(0xFF1F2430) else Color.White

        Column(modifier = Modifier.fillMaxSize()) {
            // Barra superior compacta estilo app nativa (SIN barra de dirección URL)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .background(brandBg)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (canGoBack && setupState == SetupState.READY) {
                    IconButton(
                        onClick = { activeWebView?.goBack() },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Atrás",
                            tint = headerFg,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(8.dp))
                }

                Text(
                    text = store.displayName,
                    color = headerFg,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )

                Spacer(modifier = Modifier.width(8.dp))

                // Pill verde: Filtro IA local activo
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (store.darkStatusBarIcons) Color(0xFF14532D).copy(alpha = 0.14f)
                            else Color(0xFF16A34A).copy(alpha = 0.25f)
                        )
                        .clickable { showShieldDialog = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.VerifiedUser,
                        contentDescription = "Filtro IA",
                        tint = if (store.darkStatusBarIcons) Color(0xFF14532D) else Color(0xFF86EFAC),
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "IA",
                        color = if (store.darkStatusBarIcons) Color(0xFF14532D) else Color(0xFFDCFCE7),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                if (setupState == SetupState.READY) {
                    IconButton(
                        onClick = {
                            if (pageGone) {
                                reopenPage()
                            } else {
                                hasLoadError = false
                                activeWebView?.loadUrl(startUrl())
                            }
                        },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Home,
                            contentDescription = "Inicio",
                            tint = headerFg,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            if (pageGone) {
                                reopenPage()
                            } else {
                                hasLoadError = false
                                activeWebView?.reload()
                            }
                        },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Recargar",
                            tint = headerFg,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // Barra fina de progreso
            AnimatedVisibility(visible = setupState == SetupState.READY && pageProgress in 0.01f..0.99f) {
                LinearProgressIndicator(
                    progress = { pageProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp),
                    color = if (store.darkStatusBarIcons) Color(0xFF2D3277) else Color(0xFF22C55E),
                    trackColor = Color.Transparent
                )
            }

            Box(modifier = Modifier.fillMaxSize().weight(1f)) {
                when (setupState) {
                    SetupState.CHECKING, SetupState.DOWNLOADING -> {
                        AiSetupCard(
                            storeName = store.displayName,
                            brandColor = brandBg,
                            contentColor = headerFg,
                            progress = downloadProgress,
                            statusText = downloadStatus,
                            isDownloading = setupState == SetupState.DOWNLOADING
                        )
                    }
                    SetupState.ERROR -> {
                        ErrorCard(
                            title = "No se pudo preparar el filtro IA",
                            message = setupError ?: "Se requiere conexión a internet la primera vez (~7 MB).",
                            buttonLabel = "Reintentar",
                            onRetry = { prepareAiEngine() }
                        )
                    }
                    SetupState.WEBVIEW_UNAVAILABLE -> {
                        ErrorCard(
                            title = "WebView del sistema deshabilitado",
                            message = "Pedile al administrador que habilite WebView del sistema para usar ${store.displayName}.",
                            buttonLabel = "Cerrar",
                            onRetry = { finish() }
                        )
                    }
                    SetupState.READY -> if (pageGone) {
                        ErrorCard(
                            title = "${store.displayName} se cerró",
                            message = "El celular se quedó sin memoria. Cerrá las apps que no uses e intentá de nuevo.",
                            buttonLabel = "Reintentar",
                            onRetry = { reopenPage() }
                        )
                    } else {
                        StoreWebViewContainer(
                            keyToken = webViewKey,
                            modifier = Modifier.fillMaxSize()
                        )
                        if (hasLoadError) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color(0xFFF6F7F9))
                            ) {
                                ErrorCard(
                                    title = "Sin conexión con ${store.displayName}",
                                    message = loadErrorMsg.ifBlank { "Revisá tu Wi-Fi o datos móviles e intentá de nuevo." },
                                    buttonLabel = "Reintentar",
                                    onRetry = {
                                        hasLoadError = false
                                        activeWebView?.reload()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showShieldDialog) {
            AlertDialog(
                onDismissRequest = { showShieldDialog = false },
                containerColor = Color.White,
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = null,
                            tint = Color(0xFF16A34A),
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Filtro IA local activo",
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            color = Color(0xFF111827)
                        )
                    }
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Todas las imágenes se analizan localmente en tu celular antes de mostrarse. " +
                                "Las fotos con cuerpos o recortes parciales se cubren con bloques neutros. " +
                                "Videos, Clips y Lives están bloqueados.",
                            fontSize = 13.5.sp,
                            color = Color(0xFF374151)
                        )
                        Text(
                            text = "Fotos protegidas en esta sesión: $protectedImagesCount",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF14532D)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedButton(
                            onClick = {
                                showShieldDialog = false
                                hasLoadError = false
                                activeWebView?.loadUrl(startUrl())
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Filled.Home, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Ir al inicio")
                        }
                        OutlinedButton(
                            onClick = {
                                showShieldDialog = false
                                signOutStore()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFB91C1C))
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Cerrar sesión en ${store.displayName}")
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showShieldDialog = false }) {
                        Text("Cerrar")
                    }
                }
            )
        }
    }

    @Composable
    private fun AiSetupCard(
        storeName: String,
        brandColor: Color,
        contentColor: Color,
        progress: Float,
        statusText: String,
        isDownloading: Boolean
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFFF6F7F9))
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(brandColor),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ShoppingBag,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = storeName,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF111827)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = statusText,
                        fontSize = 13.5.sp,
                        color = Color(0xFF4B5563),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    if (isDownloading && progress > 0.01f) {
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = Color(0xFF16A34A),
                            trackColor = Color(0xFFE5E7EB)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "${(progress * 100).toInt()}%",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF15803D)
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = Color(0xFF16A34A),
                            strokeWidth = 3.dp
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Solo se descarga la primera vez. Todo el análisis ocurre en el equipo.",
                        fontSize = 11.5.sp,
                        color = Color(0xFF6B7280),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

    @Composable
    private fun ErrorCard(
        title: String,
        message: String,
        buttonLabel: String,
        onRetry: () -> Unit
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = Color(0xFFD97706),
                        modifier = Modifier.size(40.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = title,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF111827),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = message,
                        fontSize = 13.5.sp,
                        color = Color(0xFF4B5563),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF16A34A))
                    ) {
                        Text(buttonLabel, color = Color.White)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun StoreWebViewContainer(keyToken: Int, modifier: Modifier = Modifier) {
        key(keyToken) {
            AndroidView(
                modifier = modifier,
                factory = { ctx ->
                    val webView = try {
                        WebView(ctx)
                    } catch (t: Throwable) {
                        Log.e(TAG, "WebView no disponible: ${t.message}")
                        setupState = SetupState.WEBVIEW_UNAVAILABLE
                        return@AndroidView android.widget.FrameLayout(ctx)
                    }
                    configureWebView(webView)
                    activeWebView = webView
                    webView.loadUrl(startUrl())
                    webView
                },
                update = { view ->
                    if (view is WebView && activeWebView === view && view.tag == null && keyToken < 0) {
                        view.loadUrl(startUrl())
                    }
                },
                onRelease = { view ->
                    if (view is WebView) {
                        if (activeWebView === view) activeWebView = null
                        destroyWebView(view)
                    }
                }
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            // Quitar marcador "; wv)" para evitar bloqueos artificiales de sitios móviles
            val cleanUa = userAgentString.replace("; wv)", ")").replace("; wv ", " ")
            userAgentString = cleanUa
            pageUserAgent = cleanUa
        }

        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        } catch (_: Throwable) {}

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val rawUrl = request?.url?.toString() ?: return true
                val lower = rawUrl.lowercase(Locale.ROOT)
                // Ignorar silenciosamente prompts de abrir la app nativa
                if (lower.startsWith("intent:") ||
                    lower.startsWith("mercadolibre:") ||
                    lower.startsWith("meli:") ||
                    lower.startsWith("mercadopago:") ||
                    lower.startsWith("shein:") ||
                    lower.startsWith("aliexpress:") ||
                    lower.startsWith("tbopen:") ||
                    lower.startsWith("amzn:") ||
                    lower.startsWith("amazon:") ||
                    lower.startsWith("com.amazon.mobile.shopping:") ||
                    lower.startsWith("airbnb:") ||
                    lower.startsWith("booking:")
                ) {
                    return true
                }
                if (SafeShoppingPolicy.isNavigationAllowed(store, rawUrl)) {
                    return false
                }
                notifyBlockedLink(rawUrl)
                return true
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val req = request ?: return emptyForbidden()
                val rawUrl = req.url?.toString() ?: return emptyForbidden()
                val headers = req.requestHeaders.orEmpty()
                val dest = headers.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value

                if (dest?.trim()?.equals("video", ignoreCase = true) == true ||
                    SafeShoppingPolicy.isVideoUrl(rawUrl)
                ) {
                    return emptyForbidden("Video Blocked")
                }

                if (!SafeShoppingPolicy.isResourceAllowed(store, rawUrl)) {
                    if (req.isForMainFrame) {
                        runOnUiThread { notifyBlockedLink(rawUrl) }
                    }
                    return emptyForbidden("Host Blocked")
                }

                if (req.isForMainFrame) {
                    lastPageUrl = rawUrl
                    return null
                }

                val accept = headers.entries.firstOrNull { it.key.equals("Accept", true) }?.value
                val method = req.method.orEmpty()

                if (method.equals("GET", ignoreCase = true) &&
                    SafeShoppingPolicy.isLikelyImageRequest(store, rawUrl, accept, dest)
                ) {
                    return imageInterceptor.interceptImage(
                        store = store,
                        request = req,
                        pageUserAgent = pageUserAgent
                    ) {
                        runOnUiThread { protectedImagesCount++ }
                    }
                }

                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                hasLoadError = false
                if (!url.isNullOrBlank() &&
                    url != "about:blank" &&
                    !SafeShoppingPolicy.isNavigationAllowed(store, url)
                ) {
                    view?.stopLoading()
                    notifyBlockedLink(url)
                    view?.loadUrl(startUrl())
                    return
                }
                try { view?.evaluateJavascript(CLEANUP_JS, null) } catch (_: Throwable) {}
                canGoBack = view?.canGoBack() == true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                try { view?.evaluateJavascript(CLEANUP_JS, null) } catch (_: Throwable) {}
                canGoBack = view?.canGoBack() == true
                pageProgress = 1f
                WebCookies.save()
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // NUNCA ignorar errores SSL
                handler?.cancel()
                // Al cancelar la página queda en blanco: hay que decir por qué.
                val failed = error?.url?.substringBefore('#') ?: return
                if (failed == lastPageUrl?.substringBefore('#')) {
                    hasLoadError = true
                    loadErrorMsg = "No se pudo comprobar que la página sea segura. " +
                        "Revisá que la fecha y la hora del celular estén bien."
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    hasLoadError = true
                    loadErrorMsg = error?.description?.toString().orEmpty()
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Log.w(TAG, "Renderizador de WebView cerrado (crash=${detail?.didCrash() == true})")
                if (view != null) {
                    if (activeWebView === view) activeWebView = null
                    destroyWebView(view)
                }
                closePopup()
                if (!isFinishing && !isDestroyed) {
                    val now = SystemClock.elapsedRealtime()
                    val reopen = SafeShoppingPolicy.shouldReopenAfterCrash(pageCrashes, now)
                    pageCrashes.add(now)
                    if (reopen) reopenPage() else pageGone = true
                }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                pageProgress = newProgress / 100f
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<android.net.Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                return true
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // Soporta target="_blank" en tarjetas de producto sin abrir otra ventana ni navegador externo
                val mainWv = view ?: return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                closePopup()
                val temp = WebView(mainWv.context).apply {
                    popupWebView = this
                    webViewClient = object : WebViewClient() {
                        // Sin esto, si el sistema cierra el motor de la página, se cierra la tienda entera.
                        override fun onRenderProcessGone(v: WebView?, detail: RenderProcessGoneDetail?): Boolean = true

                        private fun route(url: String?): Boolean {
                            if (!url.isNullOrBlank() && SafeShoppingPolicy.isNavigationAllowed(store, url)) {
                                mainWv.loadUrl(url)
                            } else if (!url.isNullOrBlank()) {
                                notifyBlockedLink(url)
                            }
                            closePopup()
                            return true
                        }

                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean =
                            route(req?.url?.toString())

                        @Deprecated("Deprecated in Java")
                        override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean =
                            route(url)
                    }
                }
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
            }
        }
    }
}
