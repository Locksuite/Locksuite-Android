package com.ejemplo.locksuite.ui.launcher

import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.ui.graphics.Color
import com.ejemplo.locksuite.ui.verification.GoogleVerificationActivity

/**
 * Acceso directo de "Verificación Google" como un ícono propio dentro de la grilla
 * del lanzador kosher y del modo teclas (B.147).
 *
 * El lanzador kosher excluye el paquete de LockSuite (`context.packageName`) al listar
 * apps instaladas para no exponer el panel de administración, y tampoco aloja widgets.
 * Este tile abre exclusivamente [GoogleVerificationActivity] (microvisor confinado,
 * sin acceso al panel admin) para que el usuario la vea como una app aparte igual que
 * en un lanzador estándar.
 */
object GoogleVerifyTile {

    const val PACKAGE = "com.ejemplo.locksuite.googleverify"

    fun item(context: Context): AppItem {
        val intent = Intent(context, GoogleVerificationActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return AppItem(
            packageName = PACKAGE,
            label = "Verif. Google",
            launchIntent = intent,
            kosherIcon = KosherAppIcon(
                label = "Verif. Google",
                icon = Icons.Filled.QrCodeScanner,
                gradientStart = Color(0xFFFFB74D),
                gradientEnd = Color(0xFFE65100)
            ),
            resolveInfo = null
        )
    }
}
