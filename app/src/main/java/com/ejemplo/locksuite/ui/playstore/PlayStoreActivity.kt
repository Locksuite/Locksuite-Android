package com.ejemplo.locksuite.ui.playstore

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ejemplo.locksuite.mdm.AndroidAutoStubInstaller
import com.ejemplo.locksuite.mdm.AndroidAutoStubs
import com.ejemplo.locksuite.mdm.AppController
import com.ejemplo.locksuite.mdm.AppRequestManager
import com.ejemplo.locksuite.mdm.AuroraStoreCatalog
import com.ejemplo.locksuite.mdm.AuroraStoreManager
import com.ejemplo.locksuite.mdm.PlayStoreCatalog
import com.ejemplo.locksuite.mdm.LauncherIconsManager
import com.ejemplo.locksuite.mdm.LauncherIconsPolicy
import com.ejemplo.locksuite.mdm.PlayStoreDownloadSourcePolicy
import com.ejemplo.locksuite.mdm.PlayStoreManager
import com.ejemplo.locksuite.mdm.PlayStoreOpenModePolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.mdm.PopularNonKosherApps
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.InstalledAppSnapshot
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.RowAction
import com.ejemplo.locksuite.mdm.UnifiedStoreLogic.StoreRowModel
import com.ejemplo.locksuite.mdm.UpdateRoutePlanner
import com.ejemplo.locksuite.mdm.WhitelistManager
import com.ejemplo.locksuite.util.ApkSignatureVerifier
import com.ejemplo.locksuite.util.FirebaseDeviceSync
import com.ejemplo.locksuite.util.GoogleAccountGate
import com.ejemplo.locksuite.util.LocaleManager
import com.ejemplo.locksuite.util.PlayStoreSurgicalManager
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.StoreInstallCore
import com.ejemplo.locksuite.util.StoreInstallManager
import com.ejemplo.locksuite.util.UpdateFlowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * TIENDA ÚNICA DE LOCKSUITE (B.101 / B.134).
 *
 * Unifica instalación y actualización de apps:
 *   - Prioriza siempre la descarga silenciosa desde el caché multi-fuente del servidor
 *     (APKPure -> F-Droid -> Aptoide -> Aurora/Play).
 *   - Si no hay variante compatible o la firma instalada difiere o falla la descarga directa,
 *     ofrece respaldo por Google Play previa confirmación y advertencia clara al usuario
 *     (pantalla tapada + requisito de cuenta Google iniciada en el dispositivo).
 *   - Mantiene enlace discreto abajo para la Tienda clásica (APKs directos).
 */
class PlayStoreActivity : Activity() {

    companion object {
        private const val TAG = "PlayStoreActivity"
        private const val REFRESH_DEBOUNCE_MS = 280L
        private const val REQUESTS_REFRESH_MS = 20_000L
        private const val KEY_LAUNCHER_VERSION = "launcher_packages_version"
        private const val KEY_LAST_MISSING_SYNC_AT = "store_last_missing_sync_at"
        private const val MISSING_SYNC_COOLDOWN_MS = 5L * 60_000L

        fun intent(context: Context): Intent =
            Intent(context, PlayStoreActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    private class Snapshot(
        val open: Boolean,
        val mode: String,
        val rows: List<StoreRowModel>,
        val globalSource: PlayStoreDownloadSourcePolicy.GlobalSource,
        val appOverrides: Map<String, PlayStoreDownloadSourcePolicy.AppSourceOverride>,
        val playAvailable: Boolean,
        val classicStoreEnabled: Boolean,
        val storeIconVisible: Boolean
    )

    private val isDarkTheme: Boolean get() = com.ejemplo.locksuite.ui.theme.LockSuiteMode.isDark
    private val colorBgTop: Int get() = (if (isDarkTheme) 0xFF0B101B else 0xFFF4F6FB).toInt()
    private val colorBgBottom: Int get() = (if (isDarkTheme) 0xFF080C15 else 0xFFEAF0FA).toInt()
    private val colorCard: Int get() = (if (isDarkTheme) 0xFF141C2B else 0xFFFFFFFF).toInt()
    private val colorSearch: Int get() = (if (isDarkTheme) 0xFF1C273B else 0xFFFFFFFF).toInt()
    private val colorTextPrimary: Int get() = (if (isDarkTheme) 0xFFEBF1FA else 0xFF0F172A).toInt()
    private val colorTextSecondary: Int get() = (if (isDarkTheme) 0xFF96A7C2 else 0xFF4F5E78).toInt()
    private val colorGreen: Int get() = (if (isDarkTheme) 0xFF22C55E else 0xFF15803D).toInt()
    private val colorGreenText: Int get() = (if (isDarkTheme) 0xFF04210F else 0xFFFFFFFF).toInt()
    private val colorBlue: Int get() = (if (isDarkTheme) 0xFF60A5FA else 0xFF1D4ED8).toInt()
    private val colorAmber: Int get() = (if (isDarkTheme) 0xFFF5C438 else 0xFFB7791F).toInt()
    private val colorAmberText: Int get() = (if (isDarkTheme) 0xFF261900 else 0xFFFFFFFF).toInt()
    private val colorCyan: Int get() = (if (isDarkTheme) 0xFF38BDF8 else 0xFF0284C7).toInt()
    private val colorCyanText: Int get() = (if (isDarkTheme) 0xFF032029 else 0xFFFFFFFF).toInt()
    private val colorDisabled: Int get() = (if (isDarkTheme) 0xFF2F3E58 else 0xFFE2E8F0).toInt()
    private val colorDisabledText: Int get() = (if (isDarkTheme) 0xFF94A3B8 else 0xFF64748B).toInt()
    private val colorBadge: Int get() = (if (isDarkTheme) 0xFF172D54 else 0xFFDBEAFE).toInt()
    private val colorBadgeText: Int get() = (if (isDarkTheme) 0xFFBFDBFE else 0xFF1E3A8A).toInt()
    private val colorDanger: Int get() = 0xFFDC2626.toInt()
    private val colorQueueBg: Int get() = (if (isDarkTheme) 0xFF3D2E05 else 0xFFFEF3C7).toInt()
    private val colorQueueText: Int get() = (if (isDarkTheme) 0xFFFDE68A else 0xFF78350F).toInt()

    private val ui = Handler(Looper.getMainLooper())
    /** Arma la lista. Solo trabajo LOCAL: nada que espere a la red. */
    private var worker: ExecutorService? = null

    /**
     * Todo lo que espera a la red (30/12/2026, B.173). Antes compartía el hilo único de [worker]: al abrir
     * la Tienda se consultaban primero las versiones en Google y recién después se armaba la lista, así
     * que con internet lento la pantalla quedaba vacía varios segundos (hasta medio minuto).
     */
    private var netWorker: ExecutorService? = null
    private var uiScope: CoroutineScope? = null
    private var installStateJob: Job? = null
    private var surgicalStateJob: Job? = null
    private var installFailureJob: Job? = null
    private var aaNoticeJob: Job? = null

    private var lang = PlayStoreText.LANG_ES
    private var rtl = false

    private lateinit var reloadBtn: TextView
    private lateinit var iconMenuBtn: TextView
    private lateinit var modeBadge: TextView
    private lateinit var hint: TextView
    private lateinit var sourceBar: LinearLayout
    private lateinit var sourceServersBtn: TextView
    private lateinit var sourcePlayBtn: TextView
    private lateinit var updateAllBar: TextView
    private lateinit var searchBox: EditText
    private lateinit var scroll: ScrollView
    private lateinit var list: LinearLayout
    private lateinit var classicStoreBtn: TextView

    private var generation = 0
    private var lastSignature = ""
    private var snapshot: Snapshot? = null
    private var filterQuery = ""
    private var activeSilentPkg: String? = null
    private var activeSilentPct: Int? = null
    private var activeSilentInstalling = false
    private var activeSurgicalPkg: String? = null
    private var activeSurgicalPct: Int? = null
    private var queuedPkgs: List<String> = emptyList()
    private var syncingRemote = false

    private var requests: List<AppRequestManager.Solicitud> = emptyList()
    private val sentHere = ArrayList<AppRequestManager.Solicitud>()
    private var requestsLoadedAt = 0L

    @Volatile private var liveFdfeDetails: Map<String, com.ejemplo.locksuite.store.fdfe.FdfeAppDetails> = emptyMap()
    @Volatile private var bulkRefreshRunning = false
    private var lastBulkRefreshAt = 0L

    private val refreshRunnable = Runnable { refresh() }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != null && (
                key.startsWith("play_store_") ||
                    key.startsWith("aurora_store_") ||
                    key == PlayStoreOpenModePolicy.PREF_KEY ||
                    key == PolicyManager.KEY_CLASSIC_STORE_ENABLED ||
                    key == LauncherIconsPolicy.PREF_PLAY_STORE_ICON_VISIBLE ||
                    key == PlayStoreDownloadSourcePolicy.PREF_GLOBAL_SOURCE ||
                    key == PlayStoreDownloadSourcePolicy.PREF_APP_OVERRIDES ||
                    key == "surgical_play_active" ||
                    key == KEY_LAUNCHER_VERSION ||
                    key == UpdateFlowManager.KEY_PKG
                )
        ) {
            scheduleRefresh(REFRESH_DEBOUNCE_MS)
        }
    }

    private var pendingRestoreScrollY: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.ejemplo.locksuite.ui.theme.LockSuiteMode.init(this)
        window.statusBarColor = colorBgTop
        window.navigationBarColor = colorBgBottom
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDarkTheme
            isAppearanceLightNavigationBars = !isDarkTheme
        }
        lang = LocaleManager.getLang()
        rtl = PlayStoreText.isRtl(lang)
        worker = Executors.newSingleThreadExecutor()
        netWorker = Executors.newFixedThreadPool(2)
        liveFdfeDetails = com.ejemplo.locksuite.store.fdfe.FdfeSessionCache.loadBulkDetails(applicationContext)
        if (savedInstanceState != null) {
            filterQuery = savedInstanceState.getString("state_filter_query", "").orEmpty()
            pendingRestoreScrollY = savedInstanceState.getInt("state_scroll_y", 0)
            savedInstanceState.getString("state_sent_here_json")?.let { raw ->
                try {
                    val arr = org.json.JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val pkg = o.optString("packageName", "")
                        if (pkg.isEmpty()) continue
                        sentHere.add(
                            AppRequestManager.Solicitud(
                                packageName = pkg,
                                label = o.optString("label", ""),
                                estado = o.optString("estado", AppRequestManager.PENDIENTE),
                                pedidaEnMs = o.optLong("pedidaEnMs", 0L),
                                resueltaEnMs = o.optLong("resueltaEnMs", 0L),
                                avisada = o.optBoolean("avisada", false),
                                fuente = o.optString("fuente", "")
                            )
                        )
                    }
                } catch (_: Exception) {}
            }
        }
        setContentView(buildContent())
        showMessage(PlayStoreText.Key.LOADING, null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("state_filter_query", filterQuery)
        if (::scroll.isInitialized) {
            outState.putInt("state_scroll_y", scroll.scrollY)
        }
        try {
            val arr = org.json.JSONArray()
            for (s in sentHere) {
                arr.put(org.json.JSONObject().apply {
                    put("packageName", s.packageName)
                    put("label", s.label)
                    put("estado", s.estado)
                    put("pedidaEnMs", s.pedidaEnMs)
                    put("resueltaEnMs", s.resueltaEnMs)
                    put("avisada", s.avisada)
                    put("fuente", s.fuente)
                })
            }
            outState.putString("state_sent_here_json", arr.toString())
        } catch (_: Exception) {}
    }

    override fun onStart() {
        super.onStart()
        try {
            PrefsHelper.getMdmPrefs(this).registerOnSharedPreferenceChangeListener(prefsListener)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo escuchar cambios de la tienda: ${e.message}")
        }
        startCollectors()
        try {
            FirebaseDeviceSync.pullStoreIfStaleAsync(applicationContext)
        } catch (_: Exception) {
        }
        maybeRefreshFdfeBulkDetails(forceRefresh = false)
    }

    override fun onResume() {
        super.onResume()
        lastSignature = ""
        if (!PlayStoreSurgicalManager.isActive(applicationContext) && snapshot != null) {
            renderCurrent()
        }
        refresh()
        scheduleRefresh(100L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        lastSignature = ""
        refresh()
    }

    override fun onStop() {
        stopCollectors()
        try {
            PrefsHelper.getMdmPrefs(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
        } catch (_: Exception) {
        }
        ui.removeCallbacks(refreshRunnable)
        super.onStop()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        worker?.shutdownNow()
        worker = null
        netWorker?.shutdownNow()
        netWorker = null
        super.onDestroy()
    }

    private fun startCollectors() {
        stopCollectors()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope
        installStateJob = scope.launch {
            StoreInstallManager.state.collect { st ->
                val newPkg = if (st.key == StoreInstallManager.SELF_KEY) null else st.key
                val newPct = if (newPkg != null) st.progress else null
                val newInstalling = newPkg != null && st.phase == StoreInstallCore.Phase.INSTALLING
                val newQueued = if (st.key == StoreInstallManager.SELF_KEY) emptyList() else st.queuedKeys
                if (newPkg != activeSilentPkg ||
                    newPct != activeSilentPct ||
                    newInstalling != activeSilentInstalling ||
                    newQueued != queuedPkgs
                ) {
                    val structureChanged = newPkg != activeSilentPkg ||
                        newInstalling != activeSilentInstalling ||
                        newQueued != queuedPkgs
                    activeSilentPkg = newPkg
                    activeSilentPct = newPct
                    activeSilentInstalling = newInstalling
                    queuedPkgs = newQueued
                    if (structureChanged) {
                        scheduleRefresh(50L)
                    } else {
                        updateActiveButtonProgress(newPkg, newPct)
                    }
                }
            }
        }
        surgicalStateJob = scope.launch {
            PlayStoreSurgicalManager.state.collect { st ->
                val newPkg = if (st.active) st.packageName else null
                val newPct = if (st.active) st.progress else null
                if (newPkg != activeSurgicalPkg || newPct != activeSurgicalPct) {
                    val structureChanged = newPkg != activeSurgicalPkg
                    activeSurgicalPkg = newPkg
                    activeSurgicalPct = newPct
                    if (structureChanged) {
                        scheduleRefresh(50L)
                    } else {
                        updateActiveButtonProgress(newPkg, newPct)
                    }
                }
            }
        }
        installFailureJob = scope.launch {
            StoreInstallManager.lastFailure.collect { failure ->
                if (failure != null && !isFinishing && !isDestroyed) {
                    StoreInstallManager.clearFailure(failure.id)
                    if (failure.allowPlayFallback) {
                        showSilentFailedPlayOfferDialog(failure)
                    }
                }
            }
        }
        aaNoticeJob = scope.launch {
            AndroidAutoStubInstaller.lastNotice.collect { notice ->
                if (notice != null && notice.isWarning && !isFinishing && !isDestroyed) {
                    AndroidAutoStubInstaller.clearNotice(notice.id)
                    showSimpleNoticeDialog(notice.title, notice.message)
                }
            }
        }
    }

    private fun stopCollectors() {
        installStateJob?.cancel()
        surgicalStateJob?.cancel()
        installFailureJob?.cancel()
        aaNoticeJob?.cancel()
        installStateJob = null
        surgicalStateJob = null
        installFailureJob = null
        aaNoticeJob = null
        uiScope?.cancel()
        uiScope = null
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INTERFAZ
    // ─────────────────────────────────────────────────────────────────────────

    private fun buildContent(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(colorBgTop, colorBgBottom)
        )

        // ── Encabezado: volver · título · recargar (↻) · modo ──
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPaddingRelative(dp(4), dp(6), dp(12), dp(4))

        val back = TextView(this)
        back.text = if (rtl) "→" else "←"
        back.textSize = 22f
        back.setTextColor(colorTextPrimary)
        back.gravity = Gravity.CENTER
        back.minWidth = dp(44)
        back.minHeight = dp(44)
        back.isClickable = true
        back.isFocusable = true
        back.contentDescription = PlayStoreText.t(PlayStoreText.Key.BACK, lang)
        back.background = focusOnly(dp(22))
        back.setOnClickListener { finish() }
        header.addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val title = TextView(this)
        title.text = PlayStoreText.t(PlayStoreText.Key.TITLE, lang)
        title.textSize = 19f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(colorTextPrimary)
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        reloadBtn = TextView(this)
        reloadBtn.text = "↻"
        reloadBtn.textSize = 19f
        reloadBtn.setTextColor(colorTextPrimary)
        reloadBtn.gravity = Gravity.CENTER
        reloadBtn.minWidth = dp(40)
        reloadBtn.minHeight = dp(40)
        reloadBtn.isClickable = true
        reloadBtn.isFocusable = true
        reloadBtn.contentDescription = PlayStoreText.t(PlayStoreText.Key.REFRESH, lang)
        reloadBtn.background = focusOnly(dp(20))
        reloadBtn.setOnClickListener { forceReloadCatalog() }
        val reloadLp = LinearLayout.LayoutParams(dp(40), dp(40))
        reloadLp.marginEnd = dp(4)
        header.addView(reloadBtn, reloadLp)

        iconMenuBtn = TextView(this)
        iconMenuBtn.text = "⋮"
        iconMenuBtn.textSize = 20f
        iconMenuBtn.setTextColor(colorTextPrimary)
        iconMenuBtn.gravity = Gravity.CENTER
        iconMenuBtn.minWidth = dp(38)
        iconMenuBtn.minHeight = dp(40)
        iconMenuBtn.isClickable = true
        iconMenuBtn.isFocusable = true
        iconMenuBtn.contentDescription = PlayStoreText.t(PlayStoreText.Key.ICON_MENU_CD, lang)
        iconMenuBtn.background = focusOnly(dp(20))
        iconMenuBtn.visibility = View.GONE
        iconMenuBtn.setOnClickListener { showLauncherIconDialog() }
        val menuLp = LinearLayout.LayoutParams(dp(38), dp(40))
        menuLp.marginEnd = dp(4)
        header.addView(iconMenuBtn, menuLp)

        modeBadge = TextView(this)
        modeBadge.textSize = 11f
        modeBadge.typeface = Typeface.DEFAULT_BOLD
        modeBadge.setTextColor(colorBadgeText)
        modeBadge.setPaddingRelative(dp(10), dp(4), dp(10), dp(4))
        modeBadge.background = rounded(colorBadge, dp(10))
        modeBadge.visibility = View.GONE
        header.addView(modeBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ── Aclaración ──
        hint = TextView(this)
        hint.text = PlayStoreText.t(PlayStoreText.Key.HINT, lang)
        hint.textSize = 12f
        hint.setTextColor(colorTextSecondary)
        hint.setPaddingRelative(dp(16), 0, dp(16), dp(6))
        hint.visibility = View.GONE
        root.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ── Selector global de origen: Servidores vs Google Play segura (B.157) ──
        sourceBar = LinearLayout(this)
        sourceBar.orientation = LinearLayout.HORIZONTAL
        sourceBar.gravity = Gravity.CENTER_VERTICAL
        sourceBar.background = rounded(colorCard, dp(12))
        sourceBar.setPadding(dp(4), dp(4), dp(4), dp(4))
        sourceBar.visibility = View.GONE

        sourceServersBtn = TextView(this)
        sourceServersBtn.text = PlayStoreText.t(PlayStoreText.Key.SOURCE_SERVERS, lang)
        sourceServersBtn.textSize = 12.5f
        sourceServersBtn.typeface = Typeface.DEFAULT_BOLD
        sourceServersBtn.gravity = Gravity.CENTER
        sourceServersBtn.maxLines = 1
        sourceServersBtn.ellipsize = TextUtils.TruncateAt.END
        sourceServersBtn.minHeight = dp(34)
        sourceServersBtn.setPaddingRelative(dp(8), dp(6), dp(8), dp(6))
        sourceServersBtn.isClickable = true
        sourceServersBtn.isFocusable = true
        sourceServersBtn.setOnClickListener {
            setGlobalSourcePreference(PlayStoreDownloadSourcePolicy.GlobalSource.SERVERS_FIRST)
        }

        sourcePlayBtn = TextView(this)
        sourcePlayBtn.text = PlayStoreText.t(PlayStoreText.Key.SOURCE_PLAY, lang)
        sourcePlayBtn.textSize = 12.5f
        sourcePlayBtn.typeface = Typeface.DEFAULT_BOLD
        sourcePlayBtn.gravity = Gravity.CENTER
        sourcePlayBtn.maxLines = 1
        sourcePlayBtn.ellipsize = TextUtils.TruncateAt.END
        sourcePlayBtn.minHeight = dp(34)
        sourcePlayBtn.setPaddingRelative(dp(8), dp(6), dp(8), dp(6))
        sourcePlayBtn.isClickable = true
        sourcePlayBtn.isFocusable = true
        sourcePlayBtn.setOnClickListener {
            setGlobalSourcePreference(PlayStoreDownloadSourcePolicy.GlobalSource.PLAY_SURGICAL)
        }

        sourceBar.addView(sourceServersBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sep = View(this)
        sourceBar.addView(sep, LinearLayout.LayoutParams(dp(4), dp(1)))
        sourceBar.addView(sourcePlayBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val sourceParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        sourceParams.marginStart = dp(12)
        sourceParams.marginEnd = dp(12)
        sourceParams.bottomMargin = dp(8)
        root.addView(sourceBar, sourceParams)

        // ── Banner Actualizar todas (N) ──
        updateAllBar = TextView(this)
        updateAllBar.textSize = 13f
        updateAllBar.typeface = Typeface.DEFAULT_BOLD
        updateAllBar.setTextColor(colorCyanText)
        updateAllBar.gravity = Gravity.CENTER
        updateAllBar.setPaddingRelative(dp(14), dp(9), dp(14), dp(9))
        updateAllBar.background = buttonBackground(colorCyan)
        updateAllBar.isClickable = true
        updateAllBar.isFocusable = true
        updateAllBar.visibility = View.GONE
        updateAllBar.setOnClickListener { onUpdateAllClicked() }
        val updAllParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        updAllParams.marginStart = dp(12)
        updAllParams.marginEnd = dp(12)
        updAllParams.bottomMargin = dp(8)
        root.addView(updateAllBar, updAllParams)

        // ── Buscador ──
        searchBox = EditText(this)
        searchBox.hint = PlayStoreText.t(PlayStoreText.Key.SEARCH_HINT, lang)
        searchBox.setHintTextColor(colorDisabledText)
        searchBox.setTextColor(colorTextPrimary)
        searchBox.textSize = 14f
        searchBox.setSingleLine(true)
        searchBox.background = rounded(colorSearch, dp(12))
        searchBox.setPaddingRelative(dp(14), dp(10), dp(14), dp(10))
        if (filterQuery.isNotEmpty()) {
            searchBox.setText(filterQuery)
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                filterQuery = s?.toString()?.trim().orEmpty()
                renderCurrent()
            }
        })
        val searchParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        searchParams.marginStart = dp(12)
        searchParams.marginEnd = dp(12)
        searchParams.bottomMargin = dp(8)
        root.addView(searchBox, searchParams)

        // ── Lista ──
        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        list.setPaddingRelative(dp(12), dp(2), dp(12), dp(14))

        scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ── Pie discreto: Tienda clásica (APKs directos) — oculto por defecto; lo habilita el admin ──
        classicStoreBtn = TextView(this)
        classicStoreBtn.text = if (lang == PlayStoreText.LANG_HE) "📦 חנות קלאסית (הורדה ישירה)"
            else if (lang == PlayStoreText.LANG_EN) "📦 Classic Store (Direct APKs)"
            else "📦 Tienda clásica (APKs directos)"
        classicStoreBtn.textSize = 12f
        classicStoreBtn.setTextColor(colorTextSecondary)
        classicStoreBtn.gravity = Gravity.CENTER
        classicStoreBtn.setPaddingRelative(dp(16), dp(10), dp(16), dp(14))
        classicStoreBtn.isClickable = true
        classicStoreBtn.isFocusable = true
        classicStoreBtn.background = focusOnly(dp(8))
        classicStoreBtn.visibility = View.GONE
        classicStoreBtn.setOnClickListener {
            val intent = Intent(this, com.ejemplo.locksuite.ui.auth.LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("OPEN_OLD_STORE", true)
            }
            startActivity(intent)
        }
        root.addView(classicStoreBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        return root
    }

    // ─────────────────────────────────────────────────────────────────────────
    // RECARGA DE CATÁLOGO Y LECTURA EN SEGUNDO PLANO
    // ─────────────────────────────────────────────────────────────────────────

    private fun maybeRefreshFdfeBulkDetails(forceRefresh: Boolean) {
        val now = System.currentTimeMillis()
        if (bulkRefreshRunning) return
        if (!forceRefresh && (now - lastBulkRefreshAt) < 10L * 60_000L && liveFdfeDetails.isNotEmpty()) return
        val ctx = applicationContext
        val exec = netWorker ?: return
        bulkRefreshRunning = true
        lastBulkRefreshAt = now
        try {
            exec.execute {
                try {
                    val open = PlayStoreManager.isOpen(ctx)
                    val catalogApps = if (open) PlayStoreManager.listed(ctx) else emptyList()
                    val serverPkgs = AuroraStoreManager.packages(ctx)
                    val installedSnapshots = collectInstalledSnapshots(ctx, serverPkgs)
                    val pkgs = LinkedHashSet<String>()
                    catalogApps.forEach {
                        val sp = serverPkgs[it.packageName]
                        if (sp?.primarySource != "custom") pkgs.add(it.packageName)
                    }
                    installedSnapshots.forEach { snap ->
                        if (!UnifiedStoreLogic.isExcludedInstalledApp(snap)) {
                            val sp = serverPkgs[snap.packageName]
                            if (sp?.primarySource != "custom") pkgs.add(snap.packageName)
                        }
                    }
                    if (pkgs.isNotEmpty()) {
                        val out = kotlinx.coroutines.runBlocking {
                            com.ejemplo.locksuite.store.fdfe.FdfeClient.getBulkDetails(
                                context = ctx,
                                packages = pkgs.toList(),
                                forceRefresh = forceRefresh
                            )
                        }
                        if (out is com.ejemplo.locksuite.store.fdfe.FdfeClient.Outcome.Ok) {
                            liveFdfeDetails = out.value
                            ui.post {
                                if (!isFinishing && !isDestroyed) {
                                    lastSignature = ""
                                    scheduleRefresh(50L)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "bulkDetails background falló: ${e.message}")
                } finally {
                    bulkRefreshRunning = false
                }
            }
        } catch (_: Exception) {
            bulkRefreshRunning = false
        }
    }

    private fun forceReloadCatalog() {
        if (syncingRemote) return
        val exec = netWorker ?: return
        syncingRemote = true
        reloadBtn.text = "…"
        reloadBtn.alpha = 0.6f
        reloadBtn.isEnabled = false
        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.REFRESHING, lang), Toast.LENGTH_SHORT).show()

        val ctx = applicationContext
        try {
            exec.execute {
                val ok = try {
                    FirebaseDeviceSync.pullPlayStoreConfig(ctx)
                } catch (_: Exception) {
                    false
                }
                var bulkUpdated = false
                try {
                    val open = PlayStoreManager.isOpen(ctx)
                    val catalogApps = if (open) PlayStoreManager.listed(ctx) else emptyList()
                    val serverPkgs = AuroraStoreManager.packages(ctx)
                    val installedSnapshots = collectInstalledSnapshots(ctx, serverPkgs)
                    val pkgs = LinkedHashSet<String>()
                    catalogApps.forEach {
                        if (serverPkgs[it.packageName]?.primarySource != "custom") pkgs.add(it.packageName)
                    }
                    installedSnapshots.forEach { snap ->
                        if (!UnifiedStoreLogic.isExcludedInstalledApp(snap) &&
                            serverPkgs[snap.packageName]?.primarySource != "custom"
                        ) {
                            pkgs.add(snap.packageName)
                        }
                    }
                    if (pkgs.isNotEmpty()) {
                        val out = kotlinx.coroutines.runBlocking {
                            com.ejemplo.locksuite.store.fdfe.FdfeClient.getBulkDetails(
                                context = ctx,
                                packages = pkgs.toList(),
                                forceRefresh = true
                            )
                        }
                        if (out is com.ejemplo.locksuite.store.fdfe.FdfeClient.Outcome.Ok) {
                            liveFdfeDetails = out.value
                            bulkUpdated = true
                        }
                    }
                } catch (_: Exception) {
                }
                ui.post {
                    syncingRemote = false
                    if (!isFinishing && !isDestroyed) {
                        reloadBtn.text = "↻"
                        reloadBtn.alpha = 1f
                        reloadBtn.isEnabled = true
                        requestsLoadedAt = 0L
                        lastSignature = ""
                        refresh()
                        val resultKey = if (ok || bulkUpdated) PlayStoreText.Key.SYNC_DONE else PlayStoreText.Key.SYNC_FAILED
                        Toast.makeText(this, PlayStoreText.t(resultKey, lang), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            syncingRemote = false
            reloadBtn.text = "↻"
            reloadBtn.alpha = 1f
            reloadBtn.isEnabled = true
        }
    }

    private fun scheduleRefresh(delayMs: Long) {
        ui.removeCallbacks(refreshRunnable)
        ui.postDelayed(refreshRunnable, delayMs)
    }

    private fun refresh() {
        val gen = ++generation
        val ctx = applicationContext
        val exec = worker ?: return
        try {
            exec.execute {
                var open = false
                var mode = PlayStoreCatalog.MODE_CLOSED
                var globalSrc = PlayStoreDownloadSourcePolicy.GlobalSource.SERVERS_FIRST
                var appOverrides = emptyMap<String, PlayStoreDownloadSourcePolicy.AppSourceOverride>()
                var playAvailable = false
                var classicEnabled = false
                var iconVisible = true
                var rows: List<StoreRowModel> = emptyList()
                try {
                    open = PlayStoreManager.isOpen(ctx)
                    mode = PlayStoreManager.mode(ctx)
                    classicEnabled = try { PolicyManager(ctx).isClassicStoreEnabled() } catch (_: Exception) { false }
                    iconVisible = try { LauncherIconsManager.isPlayStoreIconUserVisible(ctx) } catch (_: Exception) { true }
                    val openModeEffective = try {
                        PolicyManager(ctx).isPlayStoreOpenNoImagesEffective()
                    } catch (_: Exception) {
                        false
                    }
                    playAvailable = PlayStoreSurgicalManager.isPlayStoreInstalledAndUsable(ctx)
                    val prefs = PrefsHelper.getMdmPrefs(ctx)
                    globalSrc = resolveGlobalSource(prefs, openModeEffective, playAvailable)
                    appOverrides = PlayStoreDownloadSourcePolicy.decodeOverrides(
                        prefs.getString(PlayStoreDownloadSourcePolicy.PREF_APP_OVERRIDES, null)
                    )
                    val catalogApps = if (open) PlayStoreManager.listed(ctx) else emptyList()
                    val serverPkgs = AuroraStoreManager.packages(ctx)
                    val abis = AuroraStoreManager.deviceAbis()
                    val installedSnapshots = collectInstalledSnapshots(ctx, serverPkgs)
                    val allCandidatePkgs = LinkedHashSet<String>(catalogApps.size + installedSnapshots.size)
                    catalogApps.forEach { allCandidatePkgs.add(it.packageName) }
                    installedSnapshots.forEach { allCandidatePkgs.add(it.packageName) }

                    val playForced = if (playAvailable) {
                        PlayStoreDownloadSourcePolicy.resolvePlayForcedPackages(allCandidatePkgs, globalSrc, appOverrides)
                    } else {
                        emptySet()
                    }
                    val serversForced = if (playAvailable) {
                        PlayStoreDownloadSourcePolicy.resolveServersForcedPackages(allCandidatePkgs, globalSrc, appOverrides)
                    } else {
                        allCandidatePkgs
                    }

                    val pausedByStore = AuroraStoreManager.pausedByStore(ctx)
                    val vigentReqPkgs = vigentRequests()
                        .filter {
                            it.estado == AppRequestManager.PENDIENTE || it.estado == AppRequestManager.APROBADA
                        }
                        .map { it.packageName }
                        .toSet()
                    val activePlay = try {
                        if (UpdateFlowManager.hasLiveFlow(ctx)) UpdateFlowManager.currentPackage(ctx) else null
                    } catch (_: Exception) {
                        null
                    }
                    val activeSurgical = try {
                        if (PlayStoreSurgicalManager.isActive(ctx)) PlayStoreSurgicalManager.currentPackage(ctx) else null
                    } catch (_: Exception) {
                        null
                    }

                    rows = UnifiedStoreLogic.buildRows(
                        storeOpen = open,
                        catalogApps = catalogApps,
                        installedApps = installedSnapshots,
                        serverPackages = serverPkgs,
                        deviceAbis = abis,
                        requestedPackages = vigentReqPkgs,
                        pausedByStorePackages = pausedByStore,
                        activeSilentPkg = activeSilentPkg,
                        activeSilentProgress = activeSilentPct,
                        activePlayPkg = activePlay,
                        deviceSdk = Build.VERSION.SDK_INT,
                        activeSilentInstalling = activeSilentInstalling,
                        queuedPackages = queuedPkgs,
                        directPlayStoreMode = false,
                        playForcedPackages = playForced,
                        serversForcedPackages = serversForced,
                        activeSurgicalPkg = activeSurgical,
                        activeSurgicalProgress = activeSurgicalPct,
                        liveFdfeDetails = liveFdfeDetails,
                        fdfeDirectEnabled = true,
                        playAvailable = playAvailable
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo armar la Tienda: ${e.message}", e)
                    rows = emptyList()
                }
                val result = Snapshot(open, mode, rows, globalSrc, appOverrides, playAvailable, classicEnabled, iconVisible)
                ui.post {
                    if (gen == generation && !isFinishing && !isDestroyed) {
                        snapshot = result
                        renderCurrent()
                        maybeLoadRequests(result)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun collectInstalledSnapshots(
        ctx: Context,
        serverPackages: Map<String, AuroraStoreCatalog.AuroraPackage>
    ): List<InstalledAppSnapshot> {
        val pm = ctx.packageManager
        val prefs = PrefsHelper.getMdmPrefs(ctx)
        val policyManager = PolicyManager(ctx)
        val wlDecisions = try { WhitelistManager(ctx).allDecisions() } catch (_: Exception) { emptyMap() }
        val blockPopular = try { policyManager.isBlockPopularNonKosherEnabled() } catch (_: Exception) { false }
        val appController = AppController(ctx)

        val pkgFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_UNINSTALLED_PACKAGES
        }
        val pkgs = try {
            pm.getInstalledPackages(pkgFlags)
        } catch (_: Exception) {
            emptyList()
        }

        val out = ArrayList<InstalledAppSnapshot>(pkgs.size)
        for (pi in pkgs) {
            val pkg = pi.packageName ?: continue
            val ai = pi.applicationInfo ?: continue
            val isActuallyInstalled = (ai.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!isActuallyInstalled) continue

            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            val vn = pi.versionName ?: ""
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val isHidden = try { appController.isAppHidden(pkg) } catch (_: Exception) { prefs.getBoolean("hide_$pkg", false) }
            val osSuspended = (ai.flags and AppController.FLAG_SUSPENDED) != 0
            val isSuspended = osSuspended || try { appController.isAppSuspended(pkg) } catch (_: Exception) { false }
            val isBlocked = isHidden ||
                isSuspended ||
                wlDecisions[pkg] == WhitelistManager.STATE_BLOCK ||
                (blockPopular && PopularNonKosherApps.isPopularNonKosher(pkg)) ||
                pkg in AppController.DEFAULT_BLOCKED_PACKAGES
            val isStub = AndroidAutoStubs.isStub(ctx, pkg)
            val isCritical = if (pkg in UnifiedStoreLogic.UPDATABLE_SYSTEM_ALLOWLIST) {
                false
            } else {
                try { appController.isCritical(pkg) } catch (_: Exception) { false }
            }
            val label = try {
                pm.getApplicationLabel(ai).toString().trim().ifEmpty { pkg }
            } catch (_: Exception) {
                pkg
            }

            // Solo leemos la firma instalada cuando existe variante en servidor más nueva, para evitar I/O innecesario.
            val serverEntry = serverPackages[pkg]
            val serverLatestForSdk = AuroraStoreCatalog.effectiveLatestVersionCode(
                serverEntry,
                null,
                Build.VERSION.SDK_INT
            )
            val signers = if (!isBlocked && !isStub && serverLatestForSdk > vc) {
                ApkSignatureVerifier.installedSignerSha256s(ctx, pkg)
            } else {
                emptySet()
            }

            out.add(
                InstalledAppSnapshot(
                    packageName = pkg,
                    label = label,
                    versionCode = vc,
                    versionName = vn,
                    isSystem = isSystem,
                    isUpdatedSystem = isUpdatedSystem,
                    isBlocked = isBlocked,
                    isCritical = isCritical,
                    isStub = isStub,
                    signerSha256 = signers.firstOrNull(),
                    signerSha256s = signers
                )
            )
        }
        return out
    }

    private fun maybeLoadRequests(s: Snapshot) {
        val needed = s.rows.any { it.catalogStatus == PlayStoreCatalog.STATUS_REQUEST }
        val now = System.currentTimeMillis()
        if (!needed || now - requestsLoadedAt < REQUESTS_REFRESH_MS) return
        requestsLoadedAt = now
        try {
            FirebaseDeviceSync.leerSolicitudesApp(applicationContext) { fetched ->
                ui.post {
                    if (!isFinishing && !isDestroyed) {
                        requests = PlayStoreRows.mergeRequests(fetched, sentHere, System.currentTimeMillis())
                        scheduleRefresh(50L)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron leer pedidos: ${e.message}")
        }
    }

    private fun vigentRequests(): List<AppRequestManager.Solicitud> =
        AppRequestManager.sinAprobacionesViejasDePlay(requests, System.currentTimeMillis())

    // ─────────────────────────────────────────────────────────────────────────
    // RENDER
    // ─────────────────────────────────────────────────────────────────────────

    private fun renderCurrent() {
        val s = snapshot ?: return
        val visibleRows = if (filterQuery.isBlank()) {
            s.rows
        } else {
            s.rows.filter {
                com.ejemplo.locksuite.util.AppSearchMatcher.matches(filterQuery, it.label, it.packageName)
            }
        }
        val updatable = UnifiedStoreLogic.silentUpdatableRows(s.rows)
        val sig = signature(s, visibleRows, updatable.size)
        if (sig == lastSignature) return
        lastSignature = sig

        val keepY = if (pendingRestoreScrollY > 0) pendingRestoreScrollY.also { pendingRestoreScrollY = 0 } else scroll.scrollY
        list.removeAllViews()

        classicStoreBtn.visibility = if (s.classicStoreEnabled) View.VISIBLE else View.GONE
        iconMenuBtn.visibility = if (s.open) View.VISIBLE else View.GONE

        if (!s.open && s.rows.isEmpty()) {
            modeBadge.visibility = View.GONE
            hint.visibility = View.GONE
            sourceBar.visibility = View.GONE
            updateAllBar.visibility = View.GONE
            searchBox.visibility = View.GONE
            showMessage(PlayStoreText.Key.CLOSED_TITLE, PlayStoreText.Key.CLOSED_BODY)
            return
        }

        modeBadge.text = PlayStoreText.modeLabel(s.mode, lang)
        modeBadge.visibility = View.VISIBLE
        hint.text = if (!s.open) {
            PlayStoreText.t(PlayStoreText.Key.CLOSED_UPDATES_ONLY, lang)
        } else {
            PlayStoreText.t(PlayStoreText.Key.HINT, lang)
        }
        hint.visibility = View.VISIBLE
        if (s.playAvailable) {
            updateSourceBarUi(s.globalSource)
            sourceBar.visibility = View.VISIBLE
        } else {
            sourceBar.visibility = View.GONE
        }
        searchBox.visibility = View.VISIBLE

        if (queuedPkgs.isNotEmpty()) {
            val totalActiveAndQueued = queuedPkgs.size + if (activeSilentPkg != null) 1 else 0
            updateAllBar.text = String.format(
                Locale.US,
                PlayStoreText.t(PlayStoreText.Key.CANCEL_ALL_QUEUE_FMT, lang),
                totalActiveAndQueued
            )
            updateAllBar.setTextColor(colorTextPrimary)
            updateAllBar.background = buttonBackground(colorDanger)
            updateAllBar.setOnClickListener {
                StoreInstallManager.cancelAll()
            }
            updateAllBar.visibility = View.VISIBLE
        } else if (updatable.isNotEmpty() && activeSilentPkg == null) {
            val baseTxt = String.format(
                Locale.US,
                PlayStoreText.t(PlayStoreText.Key.UPDATE_ALL_FMT, lang),
                updatable.size
            )
            val totalBytes = UnifiedStoreLogic.totalSilentUpdateBytes(s.rows)
            val sizeTxt = AuroraStoreCatalog.formatSizeMb(totalBytes)
            updateAllBar.text = if (sizeTxt.isNotEmpty()) "$baseTxt · $sizeTxt" else baseTxt
            updateAllBar.setTextColor(colorCyanText)
            updateAllBar.background = buttonBackground(colorCyan)
            updateAllBar.setOnClickListener { onUpdateAllClicked() }
            updateAllBar.visibility = View.VISIBLE
        } else {
            updateAllBar.visibility = View.GONE
        }

        if (visibleRows.isEmpty()) {
            showMessage(if (s.rows.isEmpty()) PlayStoreText.Key.EMPTY else PlayStoreText.Key.NO_MATCHES, null)
            return
        }

        list.gravity = Gravity.TOP
        for (row in visibleRows) {
            list.addView(buildRow(row))
        }
        scroll.post { scroll.scrollTo(0, keepY) }
    }

    private fun showLauncherIconDialog() {
        val visible = LauncherIconsManager.isPlayStoreIconUserVisible(this)
        val msgKey = if (visible) {
            PlayStoreText.Key.ICON_DIALOG_VISIBLE_MSG
        } else {
            PlayStoreText.Key.ICON_DIALOG_HIDDEN_MSG
        }
        val actionKey = if (visible) {
            PlayStoreText.Key.ICON_HIDE_ACTION
        } else {
            PlayStoreText.Key.ICON_SHOW_ACTION
        }
        AlertDialog.Builder(this)
            .setTitle(PlayStoreText.t(PlayStoreText.Key.ICON_DIALOG_TITLE, lang))
            .setMessage(PlayStoreText.t(msgKey, lang))
            .setPositiveButton(PlayStoreText.t(actionKey, lang)) { _, _ ->
                val newVisible = !visible
                LauncherIconsManager.setPlayStoreIconUserVisible(this, newVisible)
                val toastKey = if (newVisible) {
                    PlayStoreText.Key.ICON_SHOWN_TOAST
                } else {
                    PlayStoreText.Key.ICON_HIDDEN_TOAST
                }
                Toast.makeText(this, PlayStoreText.t(toastKey, lang), Toast.LENGTH_LONG).show()
                scheduleRefresh(50L)
            }
            .setNegativeButton(PlayStoreText.t(PlayStoreText.Key.CANCEL, lang), null)
            .show()
    }

    private fun signature(s: Snapshot, visibleRows: List<StoreRowModel>, updatableCount: Int): String {
        val sb = StringBuilder()
        sb.append(s.open).append('|').append(s.mode).append('|')
            .append(s.globalSource.key).append('|').append(s.playAvailable).append('|')
            .append(s.classicStoreEnabled).append('|').append(s.storeIconVisible).append('|')
            .append(s.appOverrides.hashCode()).append('|').append(lang)
            .append('|').append(filterQuery).append('|').append(updatableCount)
            .append('|').append(activeSilentPkg ?: "")
            .append('|').append(activeSilentInstalling)
            .append('|').append(activeSurgicalPkg ?: "")
            .append('|').append(queuedPkgs.joinToString(","))
        for (r in visibleRows) {
            sb.append('\n')
                .append(r.packageName).append(':')
                .append(r.label).append(':')
                .append(r.action.name).append(':')
                .append(r.installedVersionCode).append(':')
                .append(r.availableVersionCode).append(':')
                .append(r.sizeBytes).append(':')
                .append(r.source).append(':')
                .append(r.access).append(':')
                .append(r.queuePosition ?: 0).append(':')
                .append(r.installingPhase).append(':')
                .append(r.userForcedPlay).append(':')
                .append(r.userForcedServers).append(':')
                .append(r.surgicalActive).append(':')
                .append(r.iconUrl ?: "")
        }
        return sb.toString()
    }

    private fun updateActiveButtonProgress(pkg: String?, pct: Int?) {
        if (pkg == null) return
        val btn = list.findViewWithTag<TextView>("btn:$pkg")
        val row = snapshot?.rows?.firstOrNull { it.packageName == pkg }
        val isSurgical = row?.surgicalActive == true
        if (btn != null) {
            val baseLabel = if (row?.installed == true) {
                PlayStoreText.t(PlayStoreText.Key.UPDATING, lang)
            } else {
                PlayStoreText.t(PlayStoreText.Key.INSTALLING, lang)
            }
            btn.text = if ((isSurgical || !activeSilentInstalling) && pct != null && pct in 0..100) "$pct%" else baseLabel
        }
        val subView = list.findViewWithTag<TextView>("sub:$pkg")
        if (subView != null && row != null) {
            val subText = PlayStoreRows.formatRowSubtitle(
                row = row,
                lang = lang,
                livePct = pct,
                installingPhase = !isSurgical && activeSilentInstalling
            )
            if (subText.isNotEmpty()) {
                subView.text = subText
                subView.visibility = View.VISIBLE
            }
        }
    }

    private fun showMessage(titleKey: PlayStoreText.Key, bodyKey: PlayStoreText.Key?) {
        list.gravity = Gravity.CENTER
        val title = TextView(this)
        title.text = PlayStoreText.t(titleKey, lang)
        title.textSize = 18f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(colorTextPrimary)
        title.gravity = Gravity.CENTER
        list.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (bodyKey != null) {
            val body = TextView(this)
            body.text = PlayStoreText.t(bodyKey, lang)
            body.textSize = 14f
            body.setTextColor(colorTextSecondary)
            body.gravity = Gravity.CENTER
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            params.topMargin = dp(8)
            list.addView(body, params)
        }
    }

    private fun buildRow(row: StoreRowModel): View {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.HORIZONTAL
        card.gravity = Gravity.CENTER_VERTICAL
        card.setPaddingRelative(dp(10), dp(8), dp(10), dp(8))
        card.background = rounded(colorCard, dp(14))
        val cardParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        cardParams.bottomMargin = dp(8)
        card.layoutParams = cardParams

        val infoArea = LinearLayout(this)
        infoArea.orientation = LinearLayout.HORIZONTAL
        infoArea.gravity = Gravity.CENTER_VERTICAL

        val iconParams = LinearLayout.LayoutParams(dp(46), dp(46))
        iconParams.marginEnd = dp(10)
        infoArea.addView(buildIcon(row), iconParams)

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL

        val name = TextView(this)
        name.text = row.label
        name.textSize = 15f
        name.typeface = Typeface.DEFAULT_BOLD
        name.setTextColor(colorTextPrimary)
        name.maxLines = 1
        name.ellipsize = TextUtils.TruncateAt.END
        texts.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val subtitleStr = buildSubtitle(row)
        val meta = TextView(this)
        meta.tag = "sub:${row.packageName}"
        meta.text = subtitleStr
        meta.textSize = 11.5f
        meta.setTextColor(colorTextSecondary)
        meta.maxLines = 2
        meta.ellipsize = TextUtils.TruncateAt.END
        meta.visibility = if (subtitleStr.isNotEmpty()) View.VISIBLE else View.GONE
        texts.addView(meta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        infoArea.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (row.action != RowAction.REQUEST && row.action != RowAction.REQUESTED &&
            snapshot?.playAvailable == true
        ) {
            infoArea.isClickable = true
            infoArea.isFocusable = true
            infoArea.background = focusOnly(dp(10))
            infoArea.setOnClickListener { showAppSourceDialog(row) }
        }
        card.addView(infoArea, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val buttonParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        buttonParams.marginStart = dp(8)
        card.addView(buildActionControl(row), buttonParams)

        return card
    }

    private fun buildSubtitle(row: StoreRowModel): String =
        PlayStoreRows.formatRowSubtitle(row, lang)

    private fun buildIcon(row: StoreRowModel): View {
        val pkg = row.packageName
        val size = dp(46)

        val box = FrameLayout(this)
        box.background = rounded(PlayStoreRows.tileColor(pkg), dp(12))

        val letter = TextView(this)
        letter.text = PlayStoreRows.initial(row.label)
        letter.gravity = Gravity.CENTER
        letter.textSize = 20f
        letter.typeface = Typeface.DEFAULT_BOLD
        letter.setTextColor(colorTextPrimary)
        box.addView(letter, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val image = ImageView(this)
        image.scaleType = ImageView.ScaleType.FIT_XY
        image.visibility = View.GONE
        val radius = dp(12)
        image.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius.toFloat())
            }
        }
        image.clipToOutline = true
        image.tag = pkg
        box.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        PlayStoreIcons.load(this, pkg, row.installed, row.iconUrl, size) { bitmap ->
            if (image.tag == pkg) {
                image.setImageBitmap(bitmap)
                image.visibility = View.VISIBLE
                letter.visibility = View.INVISIBLE
            }
        }
        return box
    }

    private fun buildActionControl(row: StoreRowModel): View {
        if (row.action == RowAction.INSTALLING &&
            (row.delivery == UnifiedStoreLogic.Delivery.SERVER_SILENT || row.surgicalActive)
        ) {
            val container = LinearLayout(this)
            container.orientation = LinearLayout.HORIZONTAL
            container.gravity = Gravity.CENTER_VERTICAL

            val pct = row.progressPct
            val inApkInstall = !row.surgicalActive && row.installingPhase
            val label = if (!inApkInstall && pct != null && pct in 0..100) {
                "$pct%"
            } else if (row.installed) {
                PlayStoreText.t(PlayStoreText.Key.UPDATING, lang)
            } else {
                PlayStoreText.t(PlayStoreText.Key.INSTALLING, lang)
            }
            val progBtn = TextView(this)
            progBtn.tag = "btn:${row.packageName}"
            progBtn.text = label
            progBtn.textSize = 13f
            progBtn.typeface = Typeface.DEFAULT_BOLD
            progBtn.setTextColor(colorDisabledText)
            progBtn.gravity = Gravity.CENTER
            progBtn.minWidth = dp(if (inApkInstall) 88 else 64)
            progBtn.minHeight = dp(38)
            progBtn.setPaddingRelative(dp(10), 0, dp(10), 0)
            progBtn.background = rounded(colorDisabled, dp(12))
            container.addView(progBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            if (!inApkInstall) {
                val cancelBtn = TextView(this)
                cancelBtn.text = "✕"
                cancelBtn.textSize = 14f
                cancelBtn.typeface = Typeface.DEFAULT_BOLD
                cancelBtn.setTextColor(colorTextPrimary)
                cancelBtn.gravity = Gravity.CENTER
                cancelBtn.minWidth = dp(38)
                cancelBtn.minHeight = dp(38)
                cancelBtn.contentDescription = "${PlayStoreText.t(PlayStoreText.Key.CANCEL, lang)} ${row.label}"
                cancelBtn.isClickable = true
                cancelBtn.isFocusable = true
                cancelBtn.background = buttonBackground(colorDanger)
                cancelBtn.setOnClickListener {
                    cancelBtn.isEnabled = false
                    if (row.surgicalActive) {
                        PlayStoreSurgicalManager.cancel(applicationContext, returnToStore = true)
                    } else {
                        StoreInstallManager.cancelPackage(row.packageName)
                    }
                }
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.marginStart = dp(6)
                container.addView(cancelBtn, lp)
            }
            return container
        }

        if (row.action == RowAction.QUEUED) {
            val pos = (row.queuePosition ?: 1).coerceAtLeast(1)
            val button = TextView(this)
            button.tag = "btn:${row.packageName}"
            button.text = "#$pos · ✕"
            button.textSize = 13f
            button.typeface = Typeface.DEFAULT_BOLD
            button.setTextColor(colorQueueText)
            button.gravity = Gravity.CENTER
            button.minWidth = dp(80)
            button.minHeight = dp(38)
            button.setPaddingRelative(dp(12), 0, dp(12), 0)
            button.contentDescription = "${PlayStoreText.t(PlayStoreText.Key.CANCEL, lang)} ${row.label}"
            button.isEnabled = true
            button.isClickable = true
            button.isFocusable = true
            button.background = buttonBackground(colorQueueBg)
            button.setOnClickListener {
                button.isEnabled = false
                StoreInstallManager.cancelPackage(row.packageName)
            }
            return button
        }

        val enabled = row.action != RowAction.INSTALLING && row.action != RowAction.REQUESTED
        val label = when (row.action) {
            RowAction.INSTALL_SILENT, RowAction.INSTALL_PLAY -> PlayStoreText.t(PlayStoreText.Key.INSTALL, lang)
            RowAction.UPDATE_SILENT, RowAction.UPDATE_PLAY -> PlayStoreText.t(PlayStoreText.Key.UPDATE, lang)
            RowAction.OPEN_UP_TO_DATE -> PlayStoreText.t(PlayStoreText.Key.OPEN, lang)
            RowAction.REQUEST -> PlayStoreText.t(PlayStoreText.Key.REQUEST, lang)
            RowAction.REQUESTED -> PlayStoreText.t(PlayStoreText.Key.REQUESTED, lang)
            RowAction.INSTALLING -> {
                val pct = row.progressPct
                if (pct != null && pct in 0..100) "$pct%"
                else if (row.installed) PlayStoreText.t(PlayStoreText.Key.UPDATING, lang)
                else PlayStoreText.t(PlayStoreText.Key.INSTALLING, lang)
            }
            RowAction.QUEUED -> ""
        }
        val fill = when (row.action) {
            RowAction.INSTALL_SILENT, RowAction.INSTALL_PLAY -> colorGreen
            RowAction.UPDATE_SILENT, RowAction.UPDATE_PLAY -> colorAmber
            RowAction.OPEN_UP_TO_DATE -> colorBlue
            RowAction.REQUEST -> colorAmber
            else -> colorDisabled
        }
        val textColor = when (row.action) {
            RowAction.INSTALL_SILENT, RowAction.INSTALL_PLAY -> colorGreenText
            RowAction.UPDATE_SILENT, RowAction.UPDATE_PLAY -> colorAmberText
            RowAction.OPEN_UP_TO_DATE -> colorTextPrimary
            RowAction.REQUEST -> colorAmberText
            else -> colorDisabledText
        }

        val button = TextView(this)
        button.tag = "btn:${row.packageName}"
        button.text = label
        button.textSize = 13f
        button.typeface = Typeface.DEFAULT_BOLD
        button.setTextColor(textColor)
        button.gravity = Gravity.CENTER
        button.minWidth = dp(88)
        button.minHeight = dp(38)
        button.setPaddingRelative(dp(12), 0, dp(12), 0)
        button.contentDescription = "$label ${row.label}"
        button.isEnabled = enabled
        button.isClickable = enabled
        button.isFocusable = enabled
        if (enabled) {
            button.background = buttonBackground(fill)
            button.setOnClickListener {
                val isSilentAction = row.action == RowAction.INSTALL_SILENT || row.action == RowAction.UPDATE_SILENT
                val isPlayAction = row.action == RowAction.INSTALL_PLAY || row.action == RowAction.UPDATE_PLAY
                val selfUpdateRunning = StoreInstallManager.state.value.key == StoreInstallManager.SELF_KEY
                val playLive = com.ejemplo.locksuite.util.UpdateFlowManager.hasLiveFlow(applicationContext)
                val surgicalLive = PlayStoreSurgicalManager.isActive(applicationContext)
                if ((isSilentAction && (playLive || selfUpdateRunning || surgicalLive)) ||
                    (isPlayAction && (StoreInstallManager.isBusy() || playLive || surgicalLive))
                ) {
                    Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.BUSY_INSTALLING, lang), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                button.isEnabled = false
                button.isClickable = false
                if (isPlayAction) {
                    button.text = "…"
                }
                onAction(row)
            }
        } else {
            button.background = rounded(fill, dp(12))
        }
        return button
    }

    // ─────────────────────────────────────────────────────────────────────────
    // ACCIONES Y RESPALDO POR GOOGLE PLAY
    // ─────────────────────────────────────────────────────────────────────────

    private fun onAction(row: StoreRowModel) {
        when (row.action) {
            RowAction.INSTALL_SILENT -> {
                if (row.source == "play_direct") {
                    val playAvail = snapshot?.playAvailable == true
                    val res = StoreInstallManager.enqueuePlayDirectOrFallback(
                        context = applicationContext,
                        packageName = row.packageName,
                        label = row.label,
                        isUpdate = false,
                        fallbackVariant = row.variant,
                        checkPairIp = playAvail && !row.userForcedServers
                    )
                    if (res == StoreInstallCore.EnqueueResult.QUEUED) {
                        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.ADDED_TO_QUEUE, lang), Toast.LENGTH_SHORT).show()
                    } else if (res == StoreInstallCore.EnqueueResult.REJECTED) {
                        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.BUSY_INSTALLING, lang), Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val (res, err) = AuroraStoreManager.enqueueInstallOrUpdate(applicationContext, row.packageName)
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    } else if (res == StoreInstallCore.EnqueueResult.QUEUED) {
                        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.ADDED_TO_QUEUE, lang), Toast.LENGTH_SHORT).show()
                    }
                }
                lastSignature = ""
                scheduleRefresh(120L)
            }
            RowAction.UPDATE_SILENT -> {
                if (row.source == "play_direct") {
                    val playAvail = snapshot?.playAvailable == true
                    val res = StoreInstallManager.enqueuePlayDirectOrFallback(
                        context = applicationContext,
                        packageName = row.packageName,
                        label = row.label,
                        isUpdate = true,
                        fallbackVariant = row.variant,
                        checkPairIp = playAvail && !row.userForcedServers
                    )
                    if (res == StoreInstallCore.EnqueueResult.QUEUED) {
                        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.ADDED_TO_QUEUE, lang), Toast.LENGTH_SHORT).show()
                    } else if (res == StoreInstallCore.EnqueueResult.REJECTED) {
                        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.BUSY_INSTALLING, lang), Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val (res, err) = AuroraStoreManager.enqueueSilentUpdate(applicationContext, row.packageName, row.variant, row.label)
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    } else if (res == StoreInstallCore.EnqueueResult.QUEUED) {
                        Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.ADDED_TO_QUEUE, lang), Toast.LENGTH_SHORT).show()
                    }
                }
                lastSignature = ""
                scheduleRefresh(120L)
            }
            RowAction.INSTALL_PLAY -> {
                if (isEffectivePlaySource(row.packageName)) {
                    startSurgicalPlay(row.packageName, row.label)
                } else {
                    handlePlayOrOnDemandServer(row, isInstall = true)
                }
            }
            RowAction.UPDATE_PLAY -> {
                if (isEffectivePlaySource(row.packageName)) {
                    startSurgicalPlay(row.packageName, row.label)
                } else {
                    handlePlayOrOnDemandServer(row, isInstall = false)
                }
            }
            RowAction.OPEN_UP_TO_DATE -> openApp(row)
            RowAction.REQUEST -> requestApp(row)
            RowAction.INSTALLING, RowAction.QUEUED, RowAction.REQUESTED -> Unit
        }
    }

    private fun handlePlayOrOnDemandServer(row: StoreRowModel, isInstall: Boolean) {
        if (row.requiredMinSdk != null) {
            showSimpleNoticeDialog(
                row.label,
                "${row.label}: la aplicación requiere Android con API ${row.requiredMinSdk} o superior y este equipo tiene API ${Build.VERSION.SDK_INT}."
            )
            lastSignature = ""
            scheduleRefresh(100L)
            return
        }
        if (row.signatureMismatch && row.variant != null && row.variant.signerSha256s.isNotEmpty()) {
            showPlayFallbackDialog(row.packageName, row.label, isInstall = isInstall)
            return
        }
        val exec = netWorker ?: run {
            showPlayFallbackDialog(row.packageName, row.label, isInstall = isInstall)
            return
        }
        val ctx = applicationContext
        Toast.makeText(this, "Buscando ${row.label} en servidor directo…", Toast.LENGTH_SHORT).show()
        try {
            exec.execute {
                val ensured = AuroraStoreManager.ensureCompatibleVariantFromServer(ctx, row.packageName)
                val installedSigners = if (!isInstall && ensured is AuroraStoreManager.EnsureVariantResult.Ready) {
                    ApkSignatureVerifier.installedSignerSha256s(ctx, row.packageName)
                } else {
                    emptySet()
                }
                ui.post {
                    if (isFinishing || isDestroyed) return@post
                    when (ensured) {
                        is AuroraStoreManager.EnsureVariantResult.Ready -> {
                            val v = ensured.variant
                            val variantSigners = v.allSigners()
                            val sigDiff = !isInstall &&
                                variantSigners.isNotEmpty() &&
                                installedSigners.isNotEmpty() &&
                                !ApkSignatureVerifier.signersCompatible(variantSigners, installedSigners)
                            if (sigDiff) {
                                showPlayFallbackDialog(row.packageName, row.label, isInstall = false)
                                return@post
                            }
                            if (!isInstall && v.versionCode <= row.installedVersionCode) {
                                Toast.makeText(this, "${row.label} ya está en la última versión compatible.", Toast.LENGTH_SHORT).show()
                                lastSignature = ""
                                scheduleRefresh(100L)
                                return@post
                            }
                            val (res, err) = if (isInstall) {
                                AuroraStoreManager.enqueueInstallOrUpdate(ctx, row.packageName)
                            } else {
                                AuroraStoreManager.enqueueSilentUpdate(ctx, row.packageName, v, row.label)
                            }
                            if (err != null) {
                                showPlayFallbackDialog(row.packageName, row.label, isInstall = isInstall, extraPrefix = err)
                            } else {
                                if (res == StoreInstallCore.EnqueueResult.QUEUED) {
                                    Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.ADDED_TO_QUEUE, lang), Toast.LENGTH_SHORT).show()
                                }
                                lastSignature = ""
                                scheduleRefresh(120L)
                            }
                        }
                        is AuroraStoreManager.EnsureVariantResult.IncompatibleSdk -> {
                            showSimpleNoticeDialog(
                                row.label,
                                "${row.label}: la aplicación requiere Android con API ${ensured.requiredMinSdk} o superior y este equipo tiene API ${Build.VERSION.SDK_INT}."
                            )
                            lastSignature = ""
                            scheduleRefresh(100L)
                        }
                        is AuroraStoreManager.EnsureVariantResult.Unavailable -> {
                            showPlayFallbackDialog(row.packageName, row.label, isInstall = isInstall)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            showPlayFallbackDialog(row.packageName, row.label, isInstall = isInstall)
        }
    }

    private fun onUpdateAllClicked() {
        val rows = snapshot?.rows ?: return
        val updatable = UnifiedStoreLogic.silentUpdatableRows(rows)
        if (updatable.isEmpty()) return
        val playAvail = snapshot?.playAvailable == true
        var count = 0
        for (row in updatable) {
            if (row.source == "play_direct") {
                val res = StoreInstallManager.enqueuePlayDirectOrFallback(
                    context = applicationContext,
                    packageName = row.packageName,
                    label = row.label,
                    isUpdate = true,
                    fallbackVariant = row.variant,
                    checkPairIp = playAvail && !row.userForcedServers
                )
                if (res == StoreInstallCore.EnqueueResult.STARTED || res == StoreInstallCore.EnqueueResult.QUEUED) {
                    count++
                }
            } else {
                val v = row.variant ?: continue
                val (res, err) = AuroraStoreManager.enqueueSilentUpdate(applicationContext, row.packageName, v, row.label)
                if (err == null && (res == StoreInstallCore.EnqueueResult.STARTED || res == StoreInstallCore.EnqueueResult.QUEUED)) {
                    count++
                }
            }
        }
        if (count > 0) {
            Toast.makeText(this, "Iniciando $count actualización(es) en silencio…", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.BUSY_INSTALLING, lang), Toast.LENGTH_LONG).show()
        }
        lastSignature = ""
        scheduleRefresh(150L)
    }

    private fun showPlayFallbackDialog(
        packageName: String,
        label: String,
        isInstall: Boolean,
        extraPrefix: String? = null
    ) {
        val acctState = GoogleAccountGate.state(this)
        val sb = StringBuilder()
        if (!extraPrefix.isNullOrBlank()) {
            sb.append(extraPrefix).append("\n\n")
        }
        sb.append(PlayStoreText.t(PlayStoreText.Key.PLAY_FALLBACK_BODY, lang))
        when (acctState) {
            GoogleAccountGate.State.NO_ACCOUNT -> {
                sb.append("\n\n").append(PlayStoreText.t(PlayStoreText.Key.PLAY_FALLBACK_NO_ACCOUNT, lang))
            }
            GoogleAccountGate.State.BLOCKED -> {
                sb.append("\n\n").append(PlayStoreText.t(PlayStoreText.Key.PLAY_FALLBACK_ACCOUNT_BLOCKED, lang))
            }
            else -> Unit
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("${PlayStoreText.t(PlayStoreText.Key.PLAY_FALLBACK_TITLE, lang)}: $label")
            .setMessage(sb.toString())
            .setNegativeButton(PlayStoreText.t(PlayStoreText.Key.CANCEL, lang)) { _, _ ->
                lastSignature = ""
                scheduleRefresh(100L)
            }
            .setPositiveButton(PlayStoreText.t(PlayStoreText.Key.PLAY_FALLBACK_CONTINUE, lang)) { _, _ ->
                launchPlayFlow(packageName, label, isInstall)
            }

        if (acctState == GoogleAccountGate.State.NO_ACCOUNT) {
            builder.setNeutralButton(PlayStoreText.t(PlayStoreText.Key.PLAY_FALLBACK_ADD_ACCOUNT, lang)) { _, _ ->
                GoogleAccountGate.startSignIn(this)
                lastSignature = ""
                scheduleRefresh(100L)
            }
        }
        builder.setOnCancelListener {
            lastSignature = ""
            scheduleRefresh(100L)
        }
        builder.show()
    }

    private fun showSilentFailedPlayOfferDialog(failure: StoreInstallManager.InstallFailure) {
        val prefix = if (failure.isPairIp) {
            "${failure.label}\n\n${PlayStoreText.t(PlayStoreText.Key.PAIRIP_DIALOG_BODY, lang)}"
        } else {
            "${failure.label}: ${failure.error}\n\n${PlayStoreText.t(PlayStoreText.Key.SILENT_FAILED_PLAY_PROMPT, lang)}"
        }
        showPlayFallbackDialog(
            packageName = failure.packageName,
            label = failure.label,
            isInstall = !failure.isUpdate,
            extraPrefix = prefix
        )
    }

    private fun showSimpleNoticeDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(PlayStoreText.t(PlayStoreText.Key.OK, lang), null)
            .show()
    }

    private fun launchPlayFlow(packageName: String, label: String, @Suppress("UNUSED_PARAMETER") isInstall: Boolean) {
        startSurgicalPlay(packageName, label)
    }

    private fun startSurgicalPlay(packageName: String, label: String) {
        val extraAliases = LinkedHashSet<String>()
        try {
            PlayStoreManager.installedLabel(applicationContext, packageName)?.let { extraAliases.add(it) }
        } catch (_: Exception) { }
        try {
            PlayStoreManager.listed(applicationContext)
                .firstOrNull { it.packageName == packageName }
                ?.label
                ?.takeIf { it.isNotBlank() }
                ?.let { extraAliases.add(it) }
        } catch (_: Exception) { }
        try {
            AuroraStoreManager.packages(applicationContext)[packageName]
                ?.title
                ?.takeIf { it.isNotBlank() }
                ?.let { extraAliases.add(it) }
        } catch (_: Exception) { }
        val error = PlayStoreSurgicalManager.start(applicationContext, packageName, label, extraAliases)
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        }
        lastSignature = ""
        scheduleRefresh(150L)
    }

    private fun resolveGlobalSource(
        prefs: SharedPreferences,
        openModeEffective: Boolean,
        playAvailable: Boolean
    ): PlayStoreDownloadSourcePolicy.GlobalSource {
        if (prefs.contains(PlayStoreDownloadSourcePolicy.PREF_GLOBAL_SOURCE)) {
            return PlayStoreDownloadSourcePolicy.GlobalSource.fromKey(
                prefs.getString(PlayStoreDownloadSourcePolicy.PREF_GLOBAL_SOURCE, null)
            )
        }
        return if (openModeEffective && playAvailable) {
            PlayStoreDownloadSourcePolicy.GlobalSource.PLAY_SURGICAL
        } else {
            PlayStoreDownloadSourcePolicy.GlobalSource.SERVERS_FIRST
        }
    }

    private fun isEffectivePlaySource(packageName: String): Boolean {
        val s = snapshot ?: return false
        if (!s.playAvailable) return false
        val override = s.appOverrides[packageName] ?: PlayStoreDownloadSourcePolicy.AppSourceOverride.INHERIT
        return PlayStoreDownloadSourcePolicy.resolveEffectiveSource(s.globalSource, override) ==
            PlayStoreDownloadSourcePolicy.EffectiveSource.PLAY_SURGICAL
    }

    private fun setGlobalSourcePreference(source: PlayStoreDownloadSourcePolicy.GlobalSource) {
        PrefsHelper.getMdmPrefs(applicationContext).edit()
            .putString(PlayStoreDownloadSourcePolicy.PREF_GLOBAL_SOURCE, source.key)
            .apply()
        updateSourceBarUi(source)
        lastSignature = ""
        scheduleRefresh(10L)
    }

    private fun setAppSourceOverride(
        packageName: String,
        override: PlayStoreDownloadSourcePolicy.AppSourceOverride
    ) {
        val prefs = PrefsHelper.getMdmPrefs(applicationContext)
        val current = PlayStoreDownloadSourcePolicy.decodeOverrides(
            prefs.getString(PlayStoreDownloadSourcePolicy.PREF_APP_OVERRIDES, null)
        )
        val next = PlayStoreDownloadSourcePolicy.withAppOverride(current, packageName, override)
        prefs.edit()
            .putString(
                PlayStoreDownloadSourcePolicy.PREF_APP_OVERRIDES,
                PlayStoreDownloadSourcePolicy.encodeOverrides(next)
            )
            .apply()
        lastSignature = ""
        scheduleRefresh(10L)
    }

    private fun updateSourceBarUi(selected: PlayStoreDownloadSourcePolicy.GlobalSource) {
        val isPlay = selected == PlayStoreDownloadSourcePolicy.GlobalSource.PLAY_SURGICAL
        if (isPlay) {
            sourceServersBtn.background = null
            sourceServersBtn.setTextColor(colorTextSecondary)
            sourcePlayBtn.background = rounded(colorBlue, dp(9))
            sourcePlayBtn.setTextColor(colorTextPrimary)
        } else {
            sourceServersBtn.background = rounded(colorCyan, dp(9))
            sourceServersBtn.setTextColor(colorCyanText)
            sourcePlayBtn.background = null
            sourcePlayBtn.setTextColor(colorTextSecondary)
        }
    }

    private fun showAppSourceDialog(row: StoreRowModel) {
        val s = snapshot ?: return
        val currentOvr = s.appOverrides[row.packageName] ?: PlayStoreDownloadSourcePolicy.AppSourceOverride.INHERIT
        val globalLabel = if (s.globalSource == PlayStoreDownloadSourcePolicy.GlobalSource.PLAY_SURGICAL) {
            PlayStoreText.t(PlayStoreText.Key.SOURCE_PLAY, lang)
        } else {
            PlayStoreText.t(PlayStoreText.Key.SOURCE_SERVERS, lang)
        }
        fun mark(selected: Boolean, label: String): String = if (selected) "✓ $label" else label

        val labels = ArrayList<String>(4)
        val actions = ArrayList<() -> Unit>(4)

        labels.add(
            mark(
                currentOvr == PlayStoreDownloadSourcePolicy.AppSourceOverride.INHERIT,
                String.format(Locale.US, PlayStoreText.t(PlayStoreText.Key.APP_SOURCE_INHERIT, lang), globalLabel)
            )
        )
        actions.add { setAppSourceOverride(row.packageName, PlayStoreDownloadSourcePolicy.AppSourceOverride.INHERIT) }

        labels.add(
            mark(
                currentOvr == PlayStoreDownloadSourcePolicy.AppSourceOverride.SERVERS_FIRST,
                PlayStoreText.t(PlayStoreText.Key.APP_SOURCE_SERVERS, lang)
            )
        )
        actions.add { setAppSourceOverride(row.packageName, PlayStoreDownloadSourcePolicy.AppSourceOverride.SERVERS_FIRST) }

        labels.add(
            mark(
                currentOvr == PlayStoreDownloadSourcePolicy.AppSourceOverride.PLAY_SURGICAL,
                PlayStoreText.t(PlayStoreText.Key.APP_SOURCE_PLAY, lang)
            )
        )
        actions.add { setAppSourceOverride(row.packageName, PlayStoreDownloadSourcePolicy.AppSourceOverride.PLAY_SURGICAL) }

        if (row.installed && s.playAvailable) {
            labels.add(PlayStoreText.t(PlayStoreText.Key.CHECK_UPDATE_PLAY, lang))
            actions.add {
                val playLive = com.ejemplo.locksuite.util.UpdateFlowManager.hasLiveFlow(applicationContext)
                val surgicalLive = PlayStoreSurgicalManager.isActive(applicationContext)
                if (StoreInstallManager.isBusy() || playLive || surgicalLive) {
                    Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.BUSY_INSTALLING, lang), Toast.LENGTH_SHORT).show()
                } else {
                    startSurgicalPlay(row.packageName, row.label)
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle(String.format(Locale.US, PlayStoreText.t(PlayStoreText.Key.APP_SOURCE_TITLE, lang), row.label))
            .setItems(labels.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton(PlayStoreText.t(PlayStoreText.Key.CANCEL, lang), null)
            .show()
    }

    private fun openApp(row: StoreRowModel) {
        try {
            val launch = packageManager.getLaunchIntentForPackage(row.packageName)
            if (launch == null) {
                Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.OPEN_FAILED, lang), Toast.LENGTH_LONG).show()
            } else {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir ${row.packageName}: ${e.message}")
            Toast.makeText(this, PlayStoreText.t(PlayStoreText.Key.OPEN_FAILED, lang), Toast.LENGTH_LONG).show()
        }
        lastSignature = ""
        scheduleRefresh(150L)
    }

    private fun requestApp(row: StoreRowModel) {
        val ctx = applicationContext
        val verdict = FirebaseDeviceSync.enviarSolicitudApp(
            ctx,
            row.packageName,
            row.label,
            null,
            PlayStoreManager.offeredPackages(ctx),
            vigentRequests(),
            AppRequestManager.FUENTE_PLAY
        )
        Toast.makeText(this, AppRequestManager.motivo(verdict, lang), Toast.LENGTH_LONG).show()
        if (verdict == AppRequestManager.Veredicto.OK) {
            val mine = AppRequestManager.Solicitud(
                packageName = row.packageName,
                label = row.label,
                estado = AppRequestManager.PENDIENTE,
                pedidaEnMs = System.currentTimeMillis(),
                fuente = AppRequestManager.FUENTE_PLAY
            )
            sentHere.removeAll { it.packageName == mine.packageName }
            sentHere.add(mine)
            requests = requests.filterNot { it.packageName == mine.packageName } + mine
        }
        lastSignature = ""
        scheduleRefresh(50L)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // ESTILO
    // ─────────────────────────────────────────────────────────────────────────

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radiusPx: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = radiusPx.toFloat()
        d.setColor(color)
        return d
    }

    private fun roundedRing(color: Int, radiusPx: Int, ringColor: Int, ringPx: Int): GradientDrawable {
        val d = rounded(color, radiusPx)
        d.setStroke(ringPx, ringColor)
        return d
    }

    private fun darker(color: Int): Int {
        val r = (Color.red(color) * 0.8f).toInt()
        val g = (Color.green(color) * 0.8f).toInt()
        val b = (Color.blue(color) * 0.8f).toInt()
        return Color.rgb(r, g, b)
    }

    private fun buttonBackground(fill: Int): StateListDrawable {
        val states = StateListDrawable()
        states.addState(intArrayOf(android.R.attr.state_focused), roundedRing(fill, dp(12), colorTextPrimary, dp(2)))
        states.addState(intArrayOf(android.R.attr.state_pressed), rounded(darker(fill), dp(12)))
        states.addState(intArrayOf(), rounded(fill, dp(12)))
        return states
    }

    private fun focusOnly(radiusPx: Int): StateListDrawable {
        val states = StateListDrawable()
        states.addState(intArrayOf(android.R.attr.state_focused), rounded(0x33FFFFFF, radiusPx))
        states.addState(intArrayOf(android.R.attr.state_pressed), rounded(0x22FFFFFF, radiusPx))
        states.addState(intArrayOf(), rounded(0x00000000, radiusPx))
        return states
    }
}
