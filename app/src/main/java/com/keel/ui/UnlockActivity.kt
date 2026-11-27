package com.keel.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import com.keel.lock.LockManager
import com.keel.service.KeeService

class UnlockActivity : Activity() {

    companion object {
        const val MODE_SETTINGS_BYPASS = "settings_bypass"
        const val EXTRA_MODE = "mode"
    }

    private var answered = false

    override fun onDestroy() {
        if (!answered) KeeService.onSettingsDenied()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_SETTINGS_BYPASS

        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                        android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Enter password"
        }

        val title = when (mode) {
            MODE_SETTINGS_BYPASS -> "Keel — Password required to access settings"
            else                 -> "Keel — Enter password"
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                answered = true
                val correct = LockManager.checkPassword(this, input.text.toString())
                if (mode == MODE_SETTINGS_BYPASS) {
                    if (correct) {
                        LockManager.setSettingsBypass(this)
                        KeeService.onSettingsUnlocked()
                        // Send them to accessibility settings now that they're authorized
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        })
                    } else {
                        Toast.makeText(this, "Wrong password", Toast.LENGTH_SHORT).show()
                        KeeService.onSettingsDenied()
                    }
                } else {
                    if (!correct) Toast.makeText(this, "Wrong password", Toast.LENGTH_SHORT).show()
                }
                finish()
            }
            .setNegativeButton("Cancel") { _, _ ->
                answered = true
                if (mode == MODE_SETTINGS_BYPASS) KeeService.onSettingsDenied()
                finish()
            }
            .setOnCancelListener {
                answered = true
                if (mode == MODE_SETTINGS_BYPASS) KeeService.onSettingsDenied()
                finish()
            }
            .show()
    }
}
