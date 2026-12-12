package com.keel

import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.keel.databinding.ActivityMainBinding
import com.keel.lock.LockManager
import com.keel.receiver.AdminReceiver
import com.keel.service.KeeService
import com.keel.service.KeeVpnService

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())

    private data class AppRow(
        val pkg: String,
        val row: View,
        val dot1: TextView,
        val dot2: TextView,
        val dot3: TextView,
        val status: TextView,
    )

    private val appRows by lazy {
        listOf(
            AppRow("com.brave.browser",      b.rowBrave,    b.dotBrave1,    b.dotBrave2,    b.dotBrave3,    b.tvBraveStatus),
            AppRow("com.android.chrome",     b.rowChrome,   b.dotChrome1,   b.dotChrome2,   b.dotChrome3,   b.tvChromeStatus),
            AppRow("com.twitter.android",    b.rowX,        b.dotX1,        b.dotX2,        b.dotX3,        b.tvXStatus),
            AppRow("com.reddit.frontpage",   b.rowReddit,   b.dotReddit1,   b.dotReddit2,   b.dotReddit3,   b.tvRedditStatus),
            AppRow("org.telegram.messenger", b.rowTelegram, b.dotTelegram1, b.dotTelegram2, b.dotTelegram3, b.tvTelegramStatus),
        )
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            refreshAppRows()
            if (LockManager.ALL_PKGS.any { LockManager.isAppLocked(this@MainActivity, it) }) {
                handler.postDelayed(this, 1_000L)
            }
        }
    }

    private val adminComponent by lazy { ComponentName(this, AdminReceiver::class.java) }

    private val deviceAdminLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { /* no-op: admin status checked on next resume */ }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) startVpn()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.btnEnable.setOnClickListener { handleSetupTap() }
        b.tvChangeAdminPass.setOnClickListener { showChangeAdminPasswordDialog() }
        b.tvRemoveAdmin.setOnClickListener { showRemoveAdminDialog() }
        b.btnPaymentMode.setOnClickListener { startPaymentMode() }
        appRows.forEach { row ->
            row.row.setOnClickListener {
                if (LockManager.isAppLocked(this, row.pkg)) showUnlockDialog(row.pkg)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        requestDeviceAdmin()
        requestBatteryExemption()
        // Silently restart VPN if it was killed by OPPO battery manager
        if (isAccessibilityEnabled() && !isVpnRunning()) {
            val vpnIntent = VpnService.prepare(this)
            if (vpnIntent == null) startVpn() // permission already granted, restart silently
        }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tickRunnable)
    }

    // ── UI state ──────────────────────────────────────────────────────────────

    private fun refresh() {
        val a11y      = isAccessibilityEnabled()
        val vpn       = isVpnRunning()
        val admin     = isAdminActive()
        val allActive = a11y && vpn
        val anyLocked = LockManager.ALL_PKGS.any { LockManager.isAppLocked(this, it) }

        if (allActive) {
            b.layoutSetup.visibility  = View.GONE
            b.layoutActive.visibility = View.VISIBLE
            refreshStreak()
            refreshAppRows()
        } else {
            b.layoutSetup.visibility  = View.VISIBLE
            b.layoutActive.visibility = View.GONE

            val steps = (if (a11y) 1 else 0) + (if (vpn) 1 else 0) + (if (admin) 1 else 0)
            b.progressSetup.progress = steps
            b.tvProgressNum.text = "$steps/3"

            fun stepColor(done: Boolean) =
                ContextCompat.getColor(this, if (done) R.color.status_active else R.color.text_secondary)

            b.tvA11yStatus.text  = if (a11y)  "✓ Active" else "Not enabled"
            b.tvA11yStatus.setTextColor(stepColor(a11y))
            b.tvVpnStatus.text   = if (vpn)   "✓ Active" else "Not started"
            b.tvVpnStatus.setTextColor(stepColor(vpn))
            b.tvAdminStatus.text = if (admin) "✓ Active" else "Not set"
            b.tvAdminStatus.setTextColor(stepColor(admin))

            b.btnEnable.text = when {
                !a11y  -> "Enable Accessibility Service →"
                !vpn   -> "Start DNS Filter →"
                !admin -> "Grant Device Admin →"
                else   -> "All set!"
            }
        }

        handler.removeCallbacks(tickRunnable)
        if (anyLocked && allActive) handler.postDelayed(tickRunnable, 1_000L)
    }

    private fun refreshAppRows() {
        val hit    = ContextCompat.getColor(this, R.color.status_warning)
        val miss   = ContextCompat.getColor(this, R.color.text_hint)
        val green  = ContextCompat.getColor(this, R.color.status_active)
        val red    = ContextCompat.getColor(this, R.color.status_inactive)

        for (row in appRows) {
            val strikes = LockManager.strikeCount(this, row.pkg)
            val locked  = LockManager.isAppLocked(this, row.pkg)

            row.dot1.setTextColor(if (strikes >= 1 || locked) hit else miss)
            row.dot2.setTextColor(if (strikes >= 2 || locked) hit else miss)
            row.dot3.setTextColor(if (strikes >= 3 || locked) hit else miss)

            if (locked) {
                val remaining = LockManager.lockUntilMs(this, row.pkg) - System.currentTimeMillis()
                val h = remaining / 3_600_000L
                val m = (remaining % 3_600_000L) / 60_000L
                val s = (remaining % 60_000L) / 1_000L
                row.status.text = "🔒 %d:%02d:%02d".format(h, m, s)
                row.status.setTextColor(red)
                row.row.alpha = 1f
            } else {
                row.status.text = "Open"
                row.status.setTextColor(green)
                row.row.alpha = 1f
            }
        }
    }

    // ── Streak ────────────────────────────────────────────────────────────────

    private fun refreshStreak() {
        val days = LockManager.getStreakDays(this)
        val best = LockManager.getBestStreak(this)

        val (emoji, color, motivation) = when {
            days >= 365 -> Triple("💎", R.color.streak_diamond, "A full year. You've truly changed.")
            days >= 180 -> Triple("👑", R.color.streak_gold,    "6 months. You are unbreakable.")
            days >= 100 -> Triple("🏆", R.color.streak_gold,    "100 days! A new you.")
            days >= 60  -> Triple("⚡", R.color.streak_purple,  "2 months strong. Keep the fire alive.")
            days >= 30  -> Triple("🔥", R.color.accent_blue,    "One month! Real discipline.")
            days >= 14  -> Triple("🔥", R.color.status_active,  "Two weeks! You're forming a habit.")
            days >= 7   -> Triple("🔥", R.color.status_active,  "One week! You're on a roll.")
            days >= 3   -> Triple("🌿", R.color.status_active,  "Building momentum. Don't stop now.")
            days >= 1   -> Triple("🌱", R.color.status_warning, "Day $days — every journey starts here.")
            else        -> Triple("🌱", R.color.text_secondary,  "Day 1 starts now. You've got this.")
        }

        b.cardStreak.visibility = View.VISIBLE
        b.tvStreakEmoji.text = emoji
        b.tvStreakCount.text = "$days"
        b.tvStreakCount.setTextColor(ContextCompat.getColor(this, color))
        b.tvStreakMotivation.text = motivation
        b.tvBestStreak.text = "Best: $best days"
    }

    // ── Unlock dialog ─────────────────────────────────────────────────────────

    private fun showUnlockDialog(pkg: String) {
        val appName = when (pkg) {
            "com.brave.browser"      -> "Brave"
            "com.android.chrome"     -> "Chrome"
            "com.twitter.android"   -> "X (Twitter)"
            "com.reddit.frontpage"  -> "Reddit"
            "org.telegram.messenger" -> "Telegram"
            else                    -> pkg
        }
        val input = EditText(this).apply {
            hint = "Password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Unlock $appName")
            .setMessage("Enter the password to unlock $appName early.")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                if (LockManager.tryUnlock(this, pkg, input.text.toString())) {
                    Toast.makeText(this, "$appName unlocked.", Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    Toast.makeText(this, "Wrong password.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Disable Keel (password-protected) ────────────────────────────────────

    private fun startPaymentMode() {
        val input = EditText(this).apply {
            hint = "Password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Disable Keel")
            .setMessage("Enter the password to open Accessibility Settings.")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                if (LockManager.checkPassword(this, input.text.toString())) {
                    LockManager.setSettingsBypass(this)
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } else {
                    Toast.makeText(this, "Wrong password.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Device Admin (prevents uninstall) ────────────────────────────────────

    private fun requestDeviceAdmin() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isAdminActive(adminComponent)) {
            deviceAdminLauncher.launch(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
                    putExtra(
                        DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Required to prevent Keel from being uninstalled."
                    )
                }
            )
        }
    }

    // ── Change admin password ─────────────────────────────────────────────────

    private fun showChangeAdminPasswordDialog() {
        val currentInput = EditText(this).apply {
            hint = "Current password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(48, 32, 48, 16)
        }
        val newInput = EditText(this).apply {
            hint = "New password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(48, 16, 48, 32)
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(currentInput)
            addView(newInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Change Protection Password")
            .setMessage("This password is required to remove Keel's admin access.")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val current = currentInput.text.toString()
                val new = newInput.text.toString()
                if (current != com.keel.lock.LockManager.getAdminPassword(this)) {
                    Toast.makeText(this, "Wrong current password.", Toast.LENGTH_SHORT).show()
                } else if (new.isBlank()) {
                    Toast.makeText(this, "New password cannot be empty.", Toast.LENGTH_SHORT).show()
                } else {
                    com.keel.lock.LockManager.setAdminPassword(this, new)
                    Toast.makeText(this, "Protection password updated.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Remove admin ──────────────────────────────────────────────────────────

    private fun showRemoveAdminDialog() {
        val input = EditText(this).apply {
            hint = "Protection password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Remove Protection")
            .setMessage("Enter the protection password to disable admin and allow uninstall.")
            .setView(input)
            .setPositiveButton("Remove") { _, _ ->
                if (input.text.toString() != com.keel.lock.LockManager.getAdminPassword(this)) {
                    Toast.makeText(this, "Wrong password.", Toast.LENGTH_SHORT).show()
                } else {
                    val dpm = getSystemService(DevicePolicyManager::class.java)
                    dpm.removeActiveAdmin(adminComponent)
                    Toast.makeText(this, "Admin removed. You can now uninstall Keel.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Battery exemption (stops OPPO Hans from killing the service) ──────────

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            AlertDialog.Builder(this)
                .setTitle("One-time setup needed")
                .setMessage(
                    "OPPO's battery manager is killing the Keel service.\n\n" +
                    "On the next screen:\n" +
                    "1. Tap Battery\n" +
                    "2. Set Background activity → Allow\n" +
                    "3. Come back here"
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    com.keel.lock.LockManager.setAppInfoPass(this)
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                }
                .setCancelable(false)
                .show()
        }
    }

    // ── Setup ─────────────────────────────────────────────────────────────────

    private fun handleSetupTap() {
        when {
            !isAccessibilityEnabled() -> startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            !isVpnRunning()           -> requestVpnAndStart()
            else                      -> requestDeviceAdmin()
        }
    }

    private fun requestVpnAndStart() {
        val intent = VpnService.prepare(this)
        if (intent != null) vpnPermissionLauncher.launch(intent) else startVpn()
    }

    private fun startVpn() {
        startService(Intent(this, KeeVpnService::class.java).apply {
            action = KeeVpnService.ACTION_START
        })
        // VPN takes a moment to establish — poll until it shows up
        handler.postDelayed({ refresh() }, 800)
        handler.postDelayed({ refresh() }, 2000)
        handler.postDelayed({ refresh() }, 4000)
    }

    // ── Status checks ─────────────────────────────────────────────────────────

    private fun isAccessibilityEnabled(): Boolean {
        val id = "${packageName}/${KeeService::class.java.canonicalName}"
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(":").any { it.equals(id, ignoreCase = true) }
    }

    private fun isAdminActive(): Boolean {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        return dpm.isAdminActive(adminComponent)
    }

    private fun isVpnRunning(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        return cm.activeNetwork?.let { net ->
            cm.getNetworkCapabilities(net)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } ?: false
    }
}
