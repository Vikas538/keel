package com.keel.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.keel.service.KeeVpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON") return
        context.startService(
            Intent(context, KeeVpnService::class.java).apply {
                action = KeeVpnService.ACTION_START
            }
        )
    }
}
