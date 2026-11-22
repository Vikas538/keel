package com.keel.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.keel.service.KeeService

class PaymentModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        KeeService.instance?.disablePaymentMode()
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, "Keel protection fully restored.", Toast.LENGTH_LONG).show()
        }
    }
}
