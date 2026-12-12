package com.keel.ui

import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log

/**
 * Opened by a full-screen notification (works over the lock screen, where background launches are
 * otherwise refused) when someone reaches App info / device admin / uninstall while Keel is paused.
 * Clears the Settings task — throwing away App info, the admin page and any half-typed captcha —
 * then asks for Keel's password on top of the accessibility list.
 */
class GateActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        Log.w("KeelLockdown", "gate opened — resetting Settings and asking for password")
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            startActivity(Intent(this, UnlockActivity::class.java)
                .putExtra(UnlockActivity.EXTRA_MODE, UnlockActivity.MODE_SETTINGS_BYPASS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Log.w("KeelLockdown", "gate launch failed: ${e.message}") }
        finish()
    }

    companion object { const val NOTIF_ID = 11; const val CHANNEL = "keel_gate" }
}
