package com.ejemplo.locksuite.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.ejemplo.locksuite.LockSuiteApplication
import com.ejemplo.locksuite.ui.auth.LoginActivity
import com.ejemplo.locksuite.ui.emergency.EmergencyActivity
import com.ejemplo.locksuite.util.PrefsHelper
import com.ejemplo.locksuite.util.Safe

class SecretCodeReceiver : BroadcastReceiver() {

    companion object {
        private const val MIN_TRIGGER_INTERVAL_MS = 2_000L
        @Volatile private var lastTriggeredAt = 0L
    }

    override fun onReceive(context: Context, intent: Intent) {
        Safe.guard("SecretCodeReceiver.onReceive") {
            val action = intent.action ?: return@guard
            if (action != "android.provider.Telephony.SECRET_CODE" &&
                action != "android.telephony.action.SECRET_CODE"
            ) return@guard
            if (!LockSuiteApplication.isStorageUnlocked(context)) return@guard
            if (PrefsHelper.getMdmPrefs(context).getBoolean("locksuite_purged", false)) return@guard

            val now = SystemClock.elapsedRealtime()
            if (lastTriggeredAt > 0L && now - lastTriggeredAt < MIN_TRIGGER_INTERVAL_MS) return@guard

            val host = intent.data?.host ?: return@guard
            when (host) {
                "1234" -> {
                    lastTriggeredAt = now
                    val appIntent = Intent(context, LoginActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    context.startActivity(appIntent)
                }
                "9999" -> {
                    lastTriggeredAt = now
                    val emergencyIntent = Intent(context, EmergencyActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    context.startActivity(emergencyIntent)
                }
            }
        }
    }
}
