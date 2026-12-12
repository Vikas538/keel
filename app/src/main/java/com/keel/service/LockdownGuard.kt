package com.keel.service

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.keel.blocking.LockdownPolicy

/**
 * Full-screen block drawn over every app.
 * TYPE_APPLICATION_OVERLAY (from the VPN service) needs "Display over other apps";
 * TYPE_ACCESSIBILITY_OVERLAY (from KeeService) needs no permission.
 */
class LockdownGuard(
    private val ctx: Context,
    private val windowType: Int = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private var view: View? = null
    private var shownKey: String? = null
    private var lastFg: String? = null
    /** Activity class of the foreground screen (tells Settings' accessibility page from App info) */
    var lastFgClass: String? = null; private set
    private var lastQueryMs = System.currentTimeMillis() - 60_000L
    private var warnedNoOverlay = false

    var hiddenUntil = 0L; private set
    var hiddenAllow: Set<String> = emptySet(); private set

    val launcherPkgs: Set<String> by lazy {
        ctx.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        ).map { it.activityInfo.packageName }
         .filter { it != LockdownPolicy.SETTINGS_PKG }   // Settings has a FallbackHome activity
         .toSet()
    }

    fun isShowing() = view != null
    fun isHidden() = System.currentTimeMillis() < hiddenUntil

    @Suppress("DEPRECATION")
    fun foreground(): String? {
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return lastFg
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(lastQueryMs - 2_000L, now)
        lastQueryMs = now
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) { lastFg = e.packageName; lastFgClass = e.className }
        }
        return lastFg
    }

    /** Payment-mode lockdown screen (VPN service). */
    fun update(reason: String?, vpnMissing: Boolean, a11yOff: Boolean) {
        if (reason == null) { hide(); return }
        val buttons = mutableListOf<Pair<String, () -> Unit>>()
        if (vpnMissing) buttons += "Turn on Keel VPN" to {
            hideFor(30_000L, LockdownPolicy.VPN_CONSENT_PKGS)
            launch(Intent(ctx, com.keel.MainActivity::class.java))
        }
        // With accessibility already on, the accessibility page is password-protected — don't offer it
        if (a11yOff) buttons += "Turn on protection" to {
            hideFor(30_000L, setOf(LockdownPolicy.SETTINGS_PKG))
            launch(keelAccessibilityPage())
        }
        buttons += callButton()
        show("lock:$reason:$vpnMissing:$a11yOff", "Keel is paused", reason, buttons)
    }

    /** Setup screen (KeeService): can't be dismissed until both permissions are granted. */
    fun showSetup(needUsage: Boolean, needOverlay: Boolean, needGate: Boolean = false) {
        val buttons = mutableListOf<Pair<String, () -> Unit>>()
        if (needUsage) buttons += "Allow Usage access" to {
            hideFor(45_000L, setOf("com.android.settings"))
            launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, android.net.Uri.parse("package:${ctx.packageName}")))
        }
        if (needOverlay) buttons += "Allow Display over other apps" to {
            hideFor(45_000L, setOf("com.android.settings"))
            launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        if (needGate && !nm.areNotificationsEnabled()) buttons += "Allow notifications" to {
            hideFor(45_000L, setOf("com.android.settings"))
            launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
        } else if (needGate) buttons += "Allow full-screen notifications" to {
            hideFor(45_000L, setOf("com.android.settings"))
            launch(Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT", android.net.Uri.parse("package:${ctx.packageName}")))
        }
        buttons += callButton()
        val what = listOfNotNull(if (needUsage) "Usage access" else null,
                                 if (needOverlay) "Display over other apps (find Keel in the list)" else null,
                                 if (needGate) "Notifications + full-screen notifications" else null)
        show("setup:$needUsage:$needOverlay:$needGate", "Keel needs permission",
            "Turn on: ${what.joinToString(" and ")}.\nYour phone stays blocked until you do.", buttons)
    }

    fun hide() {
        val v = view ?: return
        try { wm.removeView(v) } catch (_: Exception) {}
        view = null; shownKey = null
        Log.i(TAG, "block hidden")
    }

    private fun callButton(): Pair<String, () -> Unit> = "Emergency / phone call" to {
        hideFor(60_000L, LockdownPolicy.PHONE_PKGS)
        launch(Intent(Intent.ACTION_DIAL))
    }

    // ACCESSIBILITY_DETAILS_SETTINGS (straight to Keel's switch) needs a system-only permission,
    // so open the list; the policy keeps everything except accessibility screens blocked
    // CLEAR_TASK: otherwise Settings resumes wherever it was left (e.g. App info)
    private fun keelAccessibilityPage() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)

    private fun launch(i: Intent) = ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun hideFor(ms: Long, allow: Set<String>) {
        hiddenUntil = System.currentTimeMillis() + ms
        hiddenAllow = allow
        hide()
    }

    private fun show(key: String, title: String, message: String, buttons: List<Pair<String, () -> Unit>>) {
        if (view != null && key == shownKey) return
        if (windowType == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY && !Settings.canDrawOverlays(ctx)) {
            if (!warnedNoOverlay) Log.e(TAG, "block needed but 'Display over other apps' not granted")
            warnedNoOverlay = true
            return
        }
        hide()
        val v = build(title, message, buttons)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        try {
            wm.addView(v, lp)
            view = v; shownKey = key
            Log.w(TAG, "block SHOWN: $title — $message")
        } catch (e: Exception) {
            Log.e(TAG, "block addView failed: ${e.message}")
        }
    }

    private fun build(title: String, message: String, buttons: List<Pair<String, () -> Unit>>): View {
        val dp = ctx.resources.displayMetrics.density
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF20E1116.toInt())
            val pad = (32 * dp).toInt(); setPadding(pad, pad, pad, pad)
            isFocusableInTouchMode = true
            setOnKeyListener { _, _, _ -> true }   // swallow Back

            addView(TextView(ctx).apply {
                text = title; textSize = 26f; setTextColor(0xFFFFFFFF.toInt())
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            })
            addView(TextView(ctx).apply {
                text = message; textSize = 16f; setTextColor(0xFFC9D1D9.toInt()); gravity = Gravity.CENTER
                setPadding(0, (12 * dp).toInt(), 0, (20 * dp).toInt())
            })
            for ((label, onClick) in buttons) addView(Button(ctx).apply {
                text = label; isAllCaps = false; textSize = 16f
                setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (12 * dp).toInt() }
            })
        }
    }

    companion object { private const val TAG = "KeelLockdown" }
}
