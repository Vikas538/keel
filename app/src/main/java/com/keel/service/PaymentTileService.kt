package com.keel.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.keel.lock.LockManager

class PaymentTileService : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        val active = isA11yEnabled()
        tile.state    = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (active) "On – tap to pause" else "Paused – tap to re-enable"
        tile.updateTile()
    }

    override fun onClick() {
        if (isA11yEnabled()) {
            // Disable instantly — no settings needed
            KeeService.instance?.disableSelf()
            qsTile?.let {
                it.state    = Tile.STATE_INACTIVE
                it.subtitle = "Paused – tap to re-enable"
                it.updateTile()
            }
        } else {
            // Need user to toggle back on manually — open settings with bypass
            LockManager.setSettingsBypass(this)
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
    }

    private fun isA11yEnabled(): Boolean {
        val id = "${packageName}/${KeeService::class.java.canonicalName}"
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(":").any { it.equals(id, ignoreCase = true) }
    }
}
