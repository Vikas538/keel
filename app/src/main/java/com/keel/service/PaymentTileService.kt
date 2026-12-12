package com.keel.service

import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class PaymentTileService : TileService() {

    private fun lockdownReady(): Boolean {
        val ops = getSystemService(android.app.AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        val usage = ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), packageName) == android.app.AppOpsManager.MODE_ALLOWED
        return usage && Settings.canDrawOverlays(this) && com.keel.lock.LockManager.canShowGate(this)
    }

    override fun onStartListening() {
        val tile = qsTile ?: return
        if (KeeService.instance != null) {
            tile.state    = Tile.STATE_ACTIVE
            tile.subtitle = "On – tap for payment"
        } else {
            tile.state    = Tile.STATE_INACTIVE
            tile.subtitle = "Off – tap to re-enable"
        }
        tile.updateTile()
    }

    override fun onClick() {
        val service = KeeService.instance
        if (service != null && !lockdownReady()) {
            // Without these, payment mode would leave the phone completely unprotected
            android.widget.Toast.makeText(this,
                "Keel can't pause until you allow Usage access and Display over other apps",
                android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (service != null) {
            // Disable accessibility so payment apps (Paytm etc.) can take screenshots.
            // VPN keeps running in DNS-only mode so porn sites stay blocked.
            // Re-enable Keel from Accessibility Settings after payment.
            service.disableSelf()
            qsTile?.let {
                it.state    = Tile.STATE_INACTIVE
                it.subtitle = "Off – tap to re-enable"
                it.updateTile()
            }
        } else {
            val pi = PendingIntent.getActivity(
                this, 0,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                },
                PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        }
    }
}
