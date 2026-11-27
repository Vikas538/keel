package com.keel.service

import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

class PaymentTileService : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        if (KeeService.instance != null) {
            tile.state    = Tile.STATE_ACTIVE
            tile.subtitle = "On – tap to pause"
        } else {
            tile.state    = Tile.STATE_INACTIVE
            tile.subtitle = "Paused – tap to re-enable"
        }
        tile.updateTile()
    }

    override fun onClick() {
        val service = KeeService.instance
        if (service != null) {
            Log.i("KeeTile", "Tapped — disableSelf then signal VPN")
            service.disableSelf()
            // VPN auto-detects Keel is now off and switches to IP-blocking mode
            startService(Intent(this, KeeVpnService::class.java).apply {
                action = KeeVpnService.ACTION_START
            })
            qsTile?.let {
                it.state    = Tile.STATE_INACTIVE
                it.subtitle = "Paused – tap to re-enable"
                it.updateTile()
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
