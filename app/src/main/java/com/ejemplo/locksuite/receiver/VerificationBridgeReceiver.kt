package com.ejemplo.locksuite.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ejemplo.locksuite.diag.DiagEvent
import com.ejemplo.locksuite.diag.DiagRateLimiter
import com.ejemplo.locksuite.mdm.LauncherIconsManager
import com.ejemplo.locksuite.mdm.Layer3Audit
import com.ejemplo.locksuite.util.Safe

/**
 * Lo que la ventana de Verificación Google le pide al proceso principal, que es el único que abre las
 * preferencias de LockSuite (ver `AppProcess`): anotar qué se bloqueó y mostrar u ocultar su ícono.
 * No está exportado: solo lo alcanza el propio LockSuite.
 */
class VerificationBridgeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Safe.guard("VerificationBridgeReceiver") {
            when (intent.action) {
                ACTION_AUDIT -> Layer3Audit.anotar(
                    context,
                    origen = intent.getStringExtra(EXTRA_ORIGIN) ?: return,
                    paquete = intent.getStringExtra(EXTRA_PACKAGE),
                    detalle = intent.getStringExtra(EXTRA_DETAIL),
                    motivo = intent.getStringExtra(EXTRA_REASON) ?: return,
                    bloqueado = intent.getBooleanExtra(EXTRA_FLAG, false)
                )
                ACTION_ICON -> LauncherIconsManager.setGoogleVerifyIconUserVisible(
                    context, intent.getBooleanExtra(EXTRA_FLAG, true)
                )
            }
        }
    }

    companion object {
        private const val ACTION_AUDIT = "com.ejemplo.locksuite.VERIFICATION_AUDIT"
        private const val ACTION_ICON = "com.ejemplo.locksuite.VERIFICATION_ICON"
        private const val EXTRA_ORIGIN = "origin"
        private const val EXTRA_PACKAGE = "package"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_REASON = "reason"
        private const val EXTRA_FLAG = "flag"

        /** Una página que insiste no puede mandar un aviso por pedido: lo mismo, una vez por minuto. */
        private val limiter = DiagRateLimiter(maxPerWindow = 20)

        fun sendAudit(
            context: Context, origen: String, paquete: String?, detalle: String?, motivo: String, bloqueado: Boolean
        ) {
            val now = System.currentTimeMillis()
            if (!limiter.check(DiagEvent.LEVEL_INFO, origen, "$detalle|$motivo", now).keep) return
            context.sendBroadcast(
                intent(context, ACTION_AUDIT)
                    .putExtra(EXTRA_ORIGIN, origen)
                    .putExtra(EXTRA_PACKAGE, paquete)
                    .putExtra(EXTRA_DETAIL, detalle)
                    .putExtra(EXTRA_REASON, motivo)
                    .putExtra(EXTRA_FLAG, bloqueado)
            )
        }

        fun sendIconVisible(context: Context, visible: Boolean) {
            context.sendBroadcast(intent(context, ACTION_ICON).putExtra(EXTRA_FLAG, visible))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, VerificationBridgeReceiver::class.java).setAction(action)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
    }
}
