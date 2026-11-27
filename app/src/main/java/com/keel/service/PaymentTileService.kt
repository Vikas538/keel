package com.keel.service

import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class PaymentTileService : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        when {
            KeeService.instance == null -> {
                tile.state    = Tile.STATE_INACTIVE
                tile.subtitle = "Off – tap to re-enable"
            }
            KeeService.isRestrictedMode(this) -> {
                tile.state    = Tile.STATE_INACTIVE
                tile.subtitle = "Restricted – tap to resume"
            }
            else -> {
                tile.state    = Tile.STATE_ACTIVE
                tile.subtitle = "On – tap to restrict"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        val service = KeeService.instance
        if (service != null) {
            if (KeeService.isRestrictedMode(this)) {
                // Exit restricted mode — back to normal monitoring (free, no password)
                KeeService.setRestrictedMode(this, false)
                qsTile?.let {
                    it.state    = Tile.STATE_ACTIVE
                    it.subtitle = "On – tap to restrict"
                    it.updateTile()
                }
            } else {
                // Enter restricted mode — accessibility stays on and blocks
                // monitored apps; disableSelf() fires only when a payment app opens
                KeeService.setRestrictedMode(this, true)
                qsTile?.let {
                    it.state    = Tile.STATE_INACTIVE
                    it.subtitle = "Restricted – tap to resume"
                    it.updateTile()
                }
            }
        } else {
            val pi = PendingIntent.getActivity(
                this, 0,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                },
                PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        }
    }
}
