package com.ejemplo.locksuite.service

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.ejemplo.locksuite.mdm.StealthModeManager
import com.ejemplo.locksuite.ui.auth.LoginActivity

class LockSuiteTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        try {
            val stealth = StealthModeManager.isStealthEnabled(this)
            tile.state = Tile.STATE_ACTIVE
            tile.label = "LockSuite"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = if (stealth) "Modo oculto" else "Protegido"
            }
            tile.updateTile()
        } catch (_: Throwable) {}
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { launchLoginActivity() }
        } else {
            launchLoginActivity()
        }
    }

    private fun launchLoginActivity() {
        val intent = Intent(this, LoginActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = android.app.PendingIntent.getActivity(
                    this,
                    101,
                    intent,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
