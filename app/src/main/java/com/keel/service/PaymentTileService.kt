package com.keel.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.keel.receiver.PaymentModeReceiver

class PaymentTileService : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        val service = KeeService.instance
        when {
            service == null -> {
                tile.state    = Tile.STATE_INACTIVE
                tile.subtitle = "Service not running"
            }
            service.paymentModeActive -> {
                tile.state    = Tile.STATE_INACTIVE
                tile.subtitle = "Payment mode – tap to restore"
            }
            else -> {
                tile.state    = Tile.STATE_ACTIVE
                tile.subtitle = "On – tap to pause"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        val service = KeeService.instance ?: return
        if (service.paymentModeActive) {
            // Manually re-enable — cancel pending alarm too
            cancelAutoReEnable()
            service.disablePaymentMode()
            qsTile?.let {
                it.state    = Tile.STATE_ACTIVE
                it.subtitle = "On – tap to pause"
                it.updateTile()
            }
        } else {
            service.enablePaymentMode()
            scheduleAutoReEnable()
            qsTile?.let {
                it.state    = Tile.STATE_INACTIVE
                it.subtitle = "Payment mode – re-enables in 2 min"
                it.updateTile()
            }
        }
    }

    private fun scheduleAutoReEnable() {
        getSystemService(AlarmManager::class.java)
            .setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 120_000L,
                pendingIntent()
            )
    }

    private fun cancelAutoReEnable() {
        getSystemService(AlarmManager::class.java).cancel(pendingIntent())
    }

    private fun pendingIntent() = PendingIntent.getBroadcast(
        this, 0,
        Intent(this, PaymentModeReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
