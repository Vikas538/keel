package com.keel.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.keel.lock.LockManager
import com.keel.util.A11yToggle

class PaymentTileService : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        val active = isA11yEnabled()
        tile.state    = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (active) "On – tap to pause" else "Paused – tap to enable"
        tile.updateTile()
    }

    override fun onClick() {
        if (isA11yEnabled()) {
            // Save current services list then disable instantly
            A11yToggle.saveCurrentServices(this)
            KeeService.instance?.disableSelf()
            qsTile?.let {
                it.state    = Tile.STATE_INACTIVE
                it.subtitle = "Paused – tap to enable"
                it.updateTile()
            }
        } else {
            if (A11yToggle.isAvailable() && A11yToggle.isGranted()) {
                // One-tap re-enable via Shizuku
                A11yToggle.enable(this) { ok ->
                    if (ok) {
                        qsTile?.let {
                            it.state    = Tile.STATE_ACTIVE
                            it.subtitle = "On – tap to pause"
                            it.updateTile()
                        }
                    } else {
                        LockManager.setSettingsBypass(this)
                        openAccessibilitySettings()
                    }
                }
            } else if (A11yToggle.isAvailable() && !A11yToggle.isGranted()) {
                A11yToggle.requestPermission()
            } else {
                // Shizuku not installed — open settings with bypass
                LockManager.setSettingsBypass(this)
                openAccessibilitySettings()
            }
        }
    }

    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun isA11yEnabled(): Boolean {
        val id = "${packageName}/${KeeService::class.java.canonicalName}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(":").any { it.equals(id, ignoreCase = true) }
    }
}
