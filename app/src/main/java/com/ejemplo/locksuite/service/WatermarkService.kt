package com.ejemplo.locksuite.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.R
import com.ejemplo.locksuite.mdm.PersistentNotificationPolicy
import com.ejemplo.locksuite.mdm.PolicyManager
import com.ejemplo.locksuite.mdm.WatermarkConfig
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * Servicio que dibuja la marca de agua flotante ("מוגן" / perfil / aviso rojo si está suspendido).
 * Soporta 3 estilos (`CIRCLE`, `LABEL`, `LOGO`), 4 esquinas y opacidad configurable (`15..100%`),
 * manteniendo compatibilidad con `PersistentNotificationPolicy` y el Launcher Kosher.
 */
class WatermarkService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var watermarkView: View? = null
    @Volatile private var promotedByFallback: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) { }
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) { }
    }

    fun syncForegroundFromPolicy(resetFallback: Boolean = false) {
        if (resetFallback) promotedByFallback = false
        val policyEnabled = PersistentNotificationPolicy.isEnabled(this)
        when (PersistentNotificationPolicy.computeForegroundAction(
            policyEnabled = policyEnabled,
            requiredByCallerFallback = promotedByFallback
        )) {
            PersistentNotificationPolicy.ForegroundAction.PROMOTE_FOREGROUND -> ensureForeground()
            PersistentNotificationPolicy.ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION -> stopForegroundCompat()
        }
    }

    private fun ensureForeground() {
        createNotificationChannel()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    createNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, createNotification())
            }
        } catch (_: Exception) {
            try { startForeground(NOTIFICATION_ID, createNotification()) } catch (_: Exception) {}
        }
    }

    private fun shouldStayAlive(): Boolean {
        val unlocked = LockSuiteApplication.isStorageUnlocked(this)
        if (!unlocked) return false
        val purged = try {
            PrefsHelper.getMdmPrefs(this).getBoolean("locksuite_purged", false)
        } catch (_: Throwable) {
            false
        }
        if (purged) return false
        if (WatermarkConfig.isEnabled(this)) return true
        return try {
            val pm = PolicyManager(this)
            !pm.isLockSuiteSuspended() && pm.isKosherLauncherEnabled()
        } catch (_: Throwable) {
            false
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val policyEnabled = PersistentNotificationPolicy.isEnabled(this)
        val pendingFg = PersistentNotificationPolicy.consumePendingForegroundStart(
            WatermarkService::class.java.name
        )
        promotedByFallback = !policyEnabled && pendingFg
        if (policyEnabled || pendingFg) {
            ensureForeground()
        }

        if (!shouldStayAlive()) {
            isRunning = false
            stopSelf()
            return
        }

        isRunning = true
        refreshView()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && !PersistentNotificationPolicy.isActionSync(intent)) {
            promotedByFallback = intent.getBooleanExtra(
                PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND,
                false
            )
        }
        syncForegroundFromPolicy()
        if (!shouldStayAlive()) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        refreshView()
        return START_STICKY
    }

    private fun removeWatermarkView() {
        watermarkView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (e: Exception) {
                android.util.Log.w("WatermarkService", "Error removiendo marca de agua", e)
            }
        }
        watermarkView = null
    }

    private fun refreshView() {
        mainHandler.post {
            if (!shouldStayAlive()) {
                removeWatermarkView()
                stopSelf()
                return@post
            }
            if (!Settings.canDrawOverlays(this)) {
                removeWatermarkView()
                return@post
            }
            try {
                val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return@post
                windowManager = wm
                removeWatermarkView()

                val style = WatermarkConfig.getStyle(this)
                val position = WatermarkConfig.getPosition(this)
                val opacityPct = WatermarkConfig.getOpacity(this)
                val active = WatermarkConfig.isProtectionActive(this)
                val warning = WatermarkConfig.isEnabled(this) && !active
                val profile = if (warning) "" else WatermarkConfig.getProfileLabel(this)
                val mainText = if (warning) "SUSPENDIDO" else "מוגן"

                val iconDrawable = if (style == WatermarkConfig.Style.LOGO) {
                    try { getDrawable(R.drawable.ic_logo) } catch (_: Throwable) { null }
                } else {
                    null
                }

                val gravity = when (position) {
                    WatermarkConfig.Position.TOP_START -> Gravity.TOP or Gravity.START
                    WatermarkConfig.Position.TOP_END -> Gravity.TOP or Gravity.END
                    WatermarkConfig.Position.BOTTOM_START -> Gravity.BOTTOM or Gravity.START
                    WatermarkConfig.Position.BOTTOM_END -> Gravity.BOTTOM or Gravity.END
                }

                val d = resources.displayMetrics.density
                val marginPx = (16 * d).toInt()
                val topOffsetPx = if (position == WatermarkConfig.Position.TOP_START || position == WatermarkConfig.Position.TOP_END) {
                    (36 * d).toInt()
                } else {
                    marginPx
                }

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    },
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    this.gravity = gravity
                    x = marginPx
                    y = topOffsetPx
                    alpha = (if (warning) opacityPct.coerceAtLeast(85) else opacityPct) / 100f
                }

                val sizeScale = WatermarkConfig.getSize(this).scale
                val view = WatermarkView(
                    context = this,
                    style = style,
                    mainText = mainText,
                    profile = profile,
                    warning = warning,
                    iconDrawable = iconDrawable,
                    sizeScale = sizeScale
                )
                wm.addView(view, params)
                watermarkView = view
            } catch (e: Exception) {
                android.util.Log.e("WatermarkService", "Error renderizando marca de agua", e)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        if (instance === this) instance = null
        mainHandler.removeCallbacksAndMessages(null)
        removeWatermarkView()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Marca de Agua Kosher",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Mantiene visible el sello de protección del dispositivo"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Protección Kosher")
            .setContentText("Dispositivo Protegido")
            .setSmallIcon(android.R.drawable.ic_secure)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 2002
        private const val CHANNEL_ID = "kosher_watermark_channel"

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        private var instance: WatermarkService? = null

        @JvmStatic
        fun syncForegroundIfRunning() {
            instance?.syncForegroundFromPolicy(resetFallback = true)
        }

        /** Reaplica al instante la marca de agua (estilo, posición, opacidad o estado de aviso). */
        @JvmStatic
        fun refresh(context: Context) {
            val inst = instance
            if (inst != null) {
                inst.refreshView()
                return
            }
            val shouldStart = try {
                WatermarkConfig.isEnabled(context) ||
                    (LockSuiteApplication.isStorageUnlocked(context) &&
                        !PolicyManager(context).isLockSuiteSuspended() &&
                        PolicyManager(context).isKosherLauncherEnabled())
            } catch (_: Throwable) {
                false
            }
            if (shouldStart && Settings.canDrawOverlays(context)) {
                try {
                    val intent = Intent(context, WatermarkService::class.java)
                    com.ejemplo.locksuite.util.ManagedServiceStarter.start(context, intent)
                } catch (_: Throwable) { }
            }
        }
    }

    private class WatermarkView(
        context: Context,
        private val style: WatermarkConfig.Style,
        private val mainText: String,
        private val profile: String,
        private val warning: Boolean,
        private val iconDrawable: Drawable?,
        private val sizeScale: Float = WatermarkConfig.Size.MEDIUM.scale
    ) : View(context) {

        private val d = resources.displayMetrics.density
        private fun dp(v: Float) = v * d * sizeScale

        private val accent = if (warning) Color.argb(240, 229, 57, 53) else Color.argb(170, 180, 210, 240)
        private val fg = if (warning) Color.argb(255, 255, 235, 235) else Color.argb(210, 225, 238, 255)
        private val bg = if (warning) Color.argb(215, 95, 14, 14) else Color.argb(90, 12, 20, 34)

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fg
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
            setShadowLayer(2f * sizeScale, 1f * sizeScale, 1f * sizeScale, Color.argb(90, 0, 0, 0))
            textSize = dp(12.5f)
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = bg
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = accent
        }

        private fun labelText(): String =
            if (!warning && profile.isNotBlank()) "$mainText · $profile" else mainText

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val wPx: Float
            val hPx: Float
            when (style) {
                WatermarkConfig.Style.CIRCLE -> {
                    wPx = dp(56f); hPx = dp(56f)
                }
                WatermarkConfig.Style.LABEL -> {
                    wPx = textPaint.measureText(labelText()) + dp(28f); hPx = dp(30f)
                }
                WatermarkConfig.Style.LOGO -> {
                    wPx = dp(26f) + dp(6f) + textPaint.measureText(mainText) + dp(24f); hPx = dp(36f)
                }
            }
            setMeasuredDimension(wPx.toInt(), hPx.toInt())
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            when (style) {
                WatermarkConfig.Style.CIRCLE -> drawCircle(canvas)
                WatermarkConfig.Style.LABEL -> drawLabel(canvas)
                WatermarkConfig.Style.LOGO -> drawLogo(canvas)
            }
        }

        private fun drawCircle(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = (width.coerceAtMost(height) / 2f) - dp(3f)
            if (radius <= 0) return
            canvas.save()
            canvas.rotate(-15f, cx, cy)
            strokePaint.strokeWidth = dp(1.6f)
            canvas.drawCircle(cx, cy, radius, strokePaint)
            canvas.drawCircle(cx, cy, radius * 0.82f, strokePaint)
            val bannerHeight = radius * 0.7f
            canvas.drawRect(
                RectF(cx - radius, cy - bannerHeight / 2f, cx + radius, cy + bannerHeight / 2f),
                bgPaint
            )
            textPaint.textSize = if (warning) radius * 0.34f else radius * 0.5f
            canvas.drawText(mainText, cx, cy - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint)
            canvas.restore()
        }

        private fun drawLabel(canvas: Canvas) {
            val r = dp(8f)
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, bgPaint)
            val border = Paint(strokePaint).apply { strokeWidth = dp(1f) }
            canvas.drawRoundRect(
                RectF(dp(0.5f), dp(0.5f), width - dp(0.5f), height - dp(0.5f)), r, r, border
            )
            textPaint.textSize = dp(12.5f)
            canvas.drawText(
                labelText(), width / 2f, height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint
            )
        }

        private fun drawLogo(canvas: Canvas) {
            val r = dp(8f)
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, bgPaint)
            val iconSize = dp(24f).toInt()
            val iy = (height - iconSize) / 2
            val ix = dp(8f).toInt()
            iconDrawable?.let { dr ->
                dr.setBounds(ix, iy, ix + iconSize, iy + iconSize)
                dr.alpha = if (warning) 120 else 255
                dr.draw(canvas)
            }
            textPaint.textSize = dp(12.5f)
            textPaint.textAlign = Paint.Align.LEFT
            val tx = ix + iconSize + dp(6f)
            canvas.drawText(
                mainText, tx, height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint
            )
            textPaint.textAlign = Paint.Align.CENTER
        }
    }
}
