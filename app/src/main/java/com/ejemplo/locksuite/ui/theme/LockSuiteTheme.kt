package com.ejemplo.locksuite.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.ejemplo.locksuite.util.PrefsHelper

/**
 * LockSuite design system — Google Material You (M3 Expressive).
 *
 * Dos paletas armónicas en Azul Zafiro / Índigo + Dorado controladas por [LockSuiteMode]:
 *   - LIGHT (por defecto): superficies claras azuladas serenas con acento zafiro y toques dorados.
 *   - DARK: contraparte oscura profunda en zafiro nocturno + dorado cálido.
 */
data class LockSuiteColors(
    val isDark: Boolean,
    // Fondos y superficies
    val bg: Color,
    val backgroundBrush: Brush,
    val surface: Color,
    val surfaceSub: Color,
    val line: Color,
    val lineStrong: Color,
    // Texto
    val ink: Color,
    val muted: Color,
    // Acento principal (Azul Zafiro)
    val acc: Color,
    val accSoft: Color,
    val accText: Color,
    val onAcc: Color,
    // Acento secundario de marca (Dorado)
    val gold: Color,
    val goldSoft: Color,
    val goldText: Color,
    // Hero banner
    val heroBrush: Brush,
    val heroInk: Color,
    val heroSub: Color,
    // Estado: OK
    val ok: Color,
    val okSoft: Color,
    val okLine: Color,
    val okText: Color,
    // Estado: advertencia
    val warn: Color,
    val warnSoft: Color,
    val warnLine: Color,
    // Estado: peligro / error
    val danger: Color,
    val dangerSoft: Color,
    val dangerLine: Color,
    val dangerText: Color,
    // Botones
    val btnBrush: Brush,
    val btnFg: Color,
    val btnInkBg: Color,
    val btnInkFg: Color,
    // Navegación y barras
    val barBg: Color,
    val navBg: Color,
    val bezel: Color,
    val switchOffTrack: Color,
    // Hojas y pantalla de bloqueo
    val sheetBg: Color,
    val sheetInk: Color,
    val gateBrush: Brush,
)

/** LIGHT — Azul Zafiro + Dorado Material You (por defecto). */
val LockSuiteLightColors = LockSuiteColors(
    isDark = false,
    bg = Color(0xFFF4F6FB),
    backgroundBrush = SolidColor(Color(0xFFF4F6FB)),
    surface = Color(0xFFFFFFFF),
    surfaceSub = Color(0xFFE8EEF8),
    line = Color(0xFFD5DFEE),
    lineStrong = Color(0xFFB3C3DC),
    ink = Color(0xFF0F172A),
    muted = Color(0xFF4F5E78),
    acc = Color(0xFF1D4ED8),
    accSoft = Color(0xFFDBEAFE),
    accText = Color(0xFF1E3A8A),
    onAcc = Color(0xFFFFFFFF),
    gold = Color(0xFFB7791F),
    goldSoft = Color(0xFFFEF3C7),
    goldText = Color(0xFF78350F),
    heroBrush = Brush.linearGradient(
        colors = listOf(Color(0xFFDBEAFE), Color(0xFFFEF3C7))
    ),
    heroInk = Color(0xFF1E3A8A),
    heroSub = Color(0xFF334E7B),
    ok = Color(0xFF15803D),
    okSoft = Color(0xFFDCFCE7),
    okLine = Color(0xFF86EFAC),
    okText = Color(0xFF14532D),
    warn = Color(0xFFB45309),
    warnSoft = Color(0xFFFEF3C7),
    warnLine = Color(0xFFFCD34D),
    danger = Color(0xFFDC2626),
    dangerSoft = Color(0xFFFEE2E2),
    dangerLine = Color(0xFFFCA5A5),
    dangerText = Color(0xFF7F1D1D),
    btnBrush = SolidColor(Color(0xFF1D4ED8)),
    btnFg = Color(0xFFFFFFFF),
    btnInkBg = Color(0xFF0F172A),
    btnInkFg = Color(0xFFFFFFFF),
    barBg = Color(0xFFF4F6FB),
    navBg = Color(0xFFEAF0FA),
    bezel = Color(0xFF181A1F),
    switchOffTrack = Color(0xFFC5D2E6),
    sheetBg = Color(0xFFFFFFFF),
    sheetInk = Color(0xFF0F172A),
    gateBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF0F1C3A), Color(0xFF1E3A8A))
    ),
)

/** DARK — Azul Zafiro nocturno + Dorado cálido Material You. */
val LockSuiteDarkColors = LockSuiteColors(
    isDark = true,
    bg = Color(0xFF0B101B),
    backgroundBrush = SolidColor(Color(0xFF0B101B)),
    surface = Color(0xFF141C2B),
    surfaceSub = Color(0xFF1C273B),
    line = Color(0xFF283650),
    lineStrong = Color(0xFF3D5073),
    ink = Color(0xFFEBF1FA),
    muted = Color(0xFF96A7C2),
    acc = Color(0xFF60A5FA),
    accSoft = Color(0xFF172D54),
    accText = Color(0xFFBFDBFE),
    onAcc = Color(0xFF081A38),
    gold = Color(0xFFF5C438),
    goldSoft = Color(0xFF3D2E05),
    goldText = Color(0xFFFDE68A),
    heroBrush = Brush.linearGradient(
        colors = listOf(Color(0xFF172D54), Color(0xFF2A2614))
    ),
    heroInk = Color(0xFFEBF1FA),
    heroSub = Color(0xFFBFD4F5),
    ok = Color(0xFF4ADE80),
    okSoft = Color(0xFF0E331D),
    okLine = Color(0xFF1E5C35),
    okText = Color(0xFFBBF7D0),
    warn = Color(0xFFFBBF24),
    warnSoft = Color(0xFF3D2800),
    warnLine = Color(0xFF6B4500),
    danger = Color(0xFFF87171),
    dangerSoft = Color(0xFF451215),
    dangerLine = Color(0xFF7F1D1D),
    dangerText = Color(0xFFFECACA),
    btnBrush = SolidColor(Color(0xFF60A5FA)),
    btnFg = Color(0xFF081A38),
    btnInkBg = Color(0xFF60A5FA),
    btnInkFg = Color(0xFF081A38),
    barBg = Color(0xFF0B101B),
    navBg = Color(0xFF101725),
    bezel = Color(0xFF04060B),
    switchOffTrack = Color(0xFF2F3E58),
    sheetBg = Color(0xFF141C2B),
    sheetInk = Color(0xFFEBF1FA),
    gateBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF070C17), Color(0xFF111D38))
    ),
)

val LocalLockSuiteColors = staticCompositionLocalOf { LockSuiteLightColors }

@Composable
@ReadOnlyComposable
fun lockSuiteColors(): LockSuiteColors = LocalLockSuiteColors.current

/**
 * Preferencia global de modo Claro/Oscuro persistida en preferencias MDM.
 * Arranca en Claro (Material You) por defecto.
 */
object LockSuiteMode {
    private const val KEY = "locksuite_dark_mode"
    var isDark by mutableStateOf(false)
        private set

    fun init(context: Context) {
        isDark = try {
            PrefsHelper.getMdmPrefs(context).getBoolean(KEY, false)
        } catch (_: Throwable) {
            false
        }
    }

    fun set(context: Context, dark: Boolean) {
        isDark = dark
        try {
            PrefsHelper.getMdmPrefs(context).edit().putBoolean(KEY, dark).apply()
        } catch (_: Throwable) { }
    }

    fun toggle(context: Context) = set(context, !isDark)
}

private fun LockSuiteColors.toColorScheme(): ColorScheme {
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = acc,
        onPrimary = onAcc,
        primaryContainer = accSoft,
        onPrimaryContainer = accText,
        secondary = gold,
        onSecondary = if (isDark) Color(0xFF261900) else Color(0xFFFFFFFF),
        secondaryContainer = goldSoft,
        onSecondaryContainer = goldText,
        tertiary = ok,
        onTertiary = if (isDark) Color(0xFF052E16) else Color(0xFFFFFFFF),
        tertiaryContainer = okSoft,
        onTertiaryContainer = okText,
        background = bg,
        onBackground = ink,
        surface = surface,
        onSurface = ink,
        surfaceVariant = surfaceSub,
        onSurfaceVariant = muted,
        surfaceContainerLowest = surface,
        surfaceContainerLow = surface,
        surfaceContainer = navBg,
        surfaceContainerHigh = surfaceSub,
        surfaceContainerHighest = surfaceSub,
        error = danger,
        onError = if (isDark) Color(0xFF450A0A) else Color(0xFFFFFFFF),
        errorContainer = dangerSoft,
        onErrorContainer = dangerText,
        outline = lineStrong,
        outlineVariant = line,
    )
}

/**
 * Tokens legados conservados para compatibilidad mientras se migran las pestañas restantes.
 */
object LockSuiteTokens {
    val SurfaceDim = Color(0xFF0A0E14)
    val Surface = Color(0xFF0E141B)
    val SurfaceBright = Color(0xFF2B3543)
    val SurfaceContainerLowest = Color(0xFF080C11)
    val SurfaceContainerLow = Color(0xFF161D26)
    val SurfaceContainer = Color(0xFF1A222C)
    val SurfaceContainerHigh = Color(0xFF242D3A)
    val SurfaceContainerHighest = Color(0xFF2F3948)

    val OnSurface = Color(0xFFE2E8F0)
    val OnSurfaceVariant = Color(0xFF94A3B8)
    val Outline = Color(0xFF64748B)
    val OutlineVariant = Color(0xFF2A3647)

    val Primary = Color(0xFFF5C438)
    val OnPrimary = Color(0xFF261900)
    val PrimaryContainer = Color(0xFF584400)
    val OnPrimaryContainer = Color(0xFFFFE08B)

    val Secondary = Color(0xFFBCC7DC)
    val OnSecondary = Color(0xFF263141)
    val SecondaryContainer = Color(0xFF283548)
    val OnSecondaryContainer = Color(0xFFD8E3F8)

    val Tertiary = Color(0xFF67D4FF)
    val OnTertiary = Color(0xFF003546)
    val TertiaryContainer = Color(0xFF004D64)
    val OnTertiaryContainer = Color(0xFFBDE9FF)

    val Error = Color(0xFFF87171)
    val OnError = Color(0xFF450A0A)
    val ErrorContainer = Color(0xFF4C141B)
    val OnErrorContainer = Color(0xFFFECACA)

    val Success = Color(0xFF34D399)
    val OnSuccess = Color(0xFF052E16)
    val SuccessContainer = Color(0xFF0E3F2A)
    val Warning = Color(0xFFFBBF24)
}

private val LockSuiteM3Shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun isCompactScreen(): Boolean {
    val cfg = LocalConfiguration.current
    return cfg.screenWidthDp < 360 || cfg.screenHeightDp < 600
}

@Composable
fun isVeryCompactScreen(): Boolean {
    val cfg = LocalConfiguration.current
    return cfg.screenWidthDp <= 330 || cfg.screenHeightDp <= 500
}

@Composable
fun lockSuiteSwitchColors(): SwitchColors {
    val c = LocalLockSuiteColors.current
    return SwitchDefaults.colors(
        checkedThumbColor = if (c.isDark) c.onAcc else Color(0xFFFFFFFF),
        checkedTrackColor = c.acc,
        checkedBorderColor = c.acc,
        uncheckedThumbColor = if (c.isDark) c.muted else Color(0xFFFFFFFF),
        uncheckedTrackColor = c.switchOffTrack,
        uncheckedBorderColor = Color.Transparent,
        disabledCheckedThumbColor = (if (c.isDark) c.onAcc else Color(0xFFFFFFFF)).copy(alpha = 0.6f),
        disabledCheckedTrackColor = c.acc.copy(alpha = 0.4f),
        disabledCheckedBorderColor = Color.Transparent,
        disabledUncheckedThumbColor = c.muted.copy(alpha = 0.5f),
        disabledUncheckedTrackColor = c.switchOffTrack.copy(alpha = 0.5f),
        disabledUncheckedBorderColor = Color.Transparent,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Contenedor raíz del tema Material You de LockSuite. Sincroniza la barra de estado y de
 * navegación con [LockSuiteMode.isDark] y provee los tokens semánticos via [LocalLockSuiteColors].
 */
@Composable
fun LockSuiteM3Theme(content: @Composable () -> Unit) {
    val colors = if (LockSuiteMode.isDark) LockSuiteDarkColors else LockSuiteLightColors
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            try {
                val activity = view.context.findActivity() ?: return@SideEffect
                val window = activity.window ?: return@SideEffect
                @Suppress("DEPRECATION")
                window.statusBarColor = colors.bg.toArgb()
                @Suppress("DEPRECATION")
                window.navigationBarColor = colors.navBg.toArgb()
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !colors.isDark
                controller.isAppearanceLightNavigationBars = !colors.isDark
            } catch (_: Throwable) { }
        }
    }
    CompositionLocalProvider(LocalLockSuiteColors provides colors) {
        MaterialTheme(
            colorScheme = colors.toColorScheme(),
            shapes = LockSuiteM3Shapes,
            content = content,
        )
    }
}

@Composable
fun LockSuiteTheme(content: @Composable () -> Unit) = LockSuiteM3Theme(content)
