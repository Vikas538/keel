package com.keel.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.keel.blocking.BlockingRules
import com.keel.classifier.NsfwClassifier
import com.keel.lock.LockManager

class KeeService : AccessibilityService() {

    companion object {

        private const val PKG_BRAVE    = "com.brave.browser"
        private const val PKG_CHROME   = "com.android.chrome"
        private const val PKG_TWITTER  = "com.twitter.android"
        private const val PKG_REDDIT   = "com.reddit.frontpage"
        private const val PKG_TELEGRAM = "org.telegram.messenger"

        private const val COOLDOWN_MS  = 2_000L
        private const val WARN_GRACE_MS = 10_000L   // 10 s to close the app before hard block
        private const val TAG = "KeeService"

        private val MONITORED_PKGS = setOf(
            PKG_BRAVE, PKG_CHROME, PKG_TWITTER, PKG_REDDIT, PKG_TELEGRAM
        )

        private val SETTINGS_PKGS = setOf(
            "com.android.settings",
            "com.coloros.settings",
            "com.oppo.settings",
            "com.oplus.wirelesssettings",   // ColorOS hosts VPN settings here
            "com.google.android.packageinstaller", "com.android.packageinstaller",  // uninstall dialog
        )

        var instance: KeeService? = null

        fun onSettingsUnlocked() { instance?.settingsDialogShownAt = 0L }
        fun onSettingsDenied() { instance?.settingsDialogShownAt = 0L }
    }

    // Timestamp, not a flag: launcher events never reach us (packageNames whitelist),
    // so a "left settings" reset can't be relied on — a boolean got stuck true forever.
    @Volatile private var settingsDialogShownAt = 0L
    private var lastBlockMs = 0L
    private var lastSettingsCheckMs = 0L
    private var lastTwitterScanMs = 0L
    private var lastRedditScanMs = 0L
    private var lastVpnCheckMs = 0L
    private var lastFgPkg = ""
    private val warnHandler = Handler(Looper.getMainLooper())
    private val pendingWarns = mutableMapOf<String, Runnable>()

    override fun onServiceConnected() {
        Log.i(TAG, "onServiceConnected")
        instance = this
        NsfwClassifier.init(this)
        ensureVpnRunning()
        warnHandler.post(setupTick)
    }

    // ── Permission setup enforcement ─────────────────────────────────────────
    // The payment-mode lockdown needs these; an accessibility overlay needs no permission, so
    // this block can't be avoided while Keel is on.

    private val setupGuard by lazy {
        LockdownGuard(this, android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
    }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(android.app.AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        return ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), packageName) == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun missingSetup() = !hasUsageAccess() || !android.provider.Settings.canDrawOverlays(this) ||
        !com.keel.lock.LockManager.canShowGate(this)

    private val setupTick = object : Runnable {
        override fun run() {
            try {
                val needUsage = !hasUsageAccess()
                val needOverlay = !android.provider.Settings.canDrawOverlays(this@KeeService)
                val needGate = !com.keel.lock.LockManager.canShowGate(this@KeeService)
                if (!needUsage && !needOverlay && !needGate) setupGuard.hide()
                else if (!setupGuard.isHidden()) setupGuard.showSetup(needUsage, needOverlay, needGate)
            } catch (e: Exception) { Log.w(TAG, "setup tick: ${e.message}") }
            warnHandler.postDelayed(this, 1_000L)
        }
    }

    override fun onDestroy() {
        warnHandler.removeCallbacksAndMessages(null)
        setupGuard.hide()
        super.onDestroy()
        instance = null
    }

    override fun onInterrupt() {}

    // ── Event dispatch ────────────────────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val now = System.currentTimeMillis()
        if (now - lastVpnCheckMs > 30_000L) {
            lastVpnCheckMs = now
            ensureVpnRunning()
        }
        val pkg = event.packageName?.toString() ?: return

        // Track foreground app — when the user leaves a warned app, cancel the pending block
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != lastFgPkg) {
            if (lastFgPkg in pendingWarns) {
                pendingWarns.remove(lastFgPkg)?.let { warnHandler.removeCallbacks(it) }
            }
            // Clear settings bypass the moment user leaves settings entirely
            if (lastFgPkg in SETTINGS_PKGS && pkg !in SETTINGS_PKGS) {
                LockManager.clearSettingsBypass(this)
                settingsDialogShownAt = 0L
            }
            lastFgPkg = pkg
        }

        if (pkg in MONITORED_PKGS && LockManager.isAppLocked(this, pkg)) {
            Log.d(TAG, "locked app in foreground: $pkg ev=${event.eventType}")
            performBlock(); return
        }
        if (pkg in MONITORED_PKGS && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.d(TAG, "monitored window: $pkg cls=${event.className}")
        }

        if (pkg in SETTINGS_PKGS) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                checkSettings(event)
            } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                // Fragment navigation inside Settings (e.g. VPN sub-page) doesn't fire
                // STATE_CHANGED — catch it here by re-checking when the title changes.
                val now2 = System.currentTimeMillis()
                if (now2 - lastSettingsCheckMs > 400L) {
                    lastSettingsCheckMs = now2
                    checkSettings(event)
                }
            }
            return
        }

        when (pkg) {
            PKG_BRAVE, PKG_CHROME -> checkBrave(event, pkg)
            PKG_TWITTER           -> checkTwitter()
            PKG_REDDIT            -> checkReddit(event)
            PKG_TELEGRAM          -> checkTelegram()
        }
    }

    // ── Brave ─────────────────────────────────────────────────────────────────

    private fun checkBrave(event: AccessibilityEvent, pkg: String = PKG_BRAVE) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (isPrivateWindow(pkg)) { warnOrBlock(pkg); return }
        }
        checkBrowserUrl(pkg)
        val evText = event.text?.joinToString("|")?.lowercase() ?: ""
        if (evText.isNotBlank() && BlockingRules.containsNsfwSearchKeyword(evText)) {
            warnOrBlock(pkg)
        }
    }

    private fun isPrivateWindow(pkg: String = PKG_BRAVE): Boolean {
        windows?.forEach { win ->
            val title = win.title?.toString() ?: ""
            if (BlockingRules.isPrivateBrowsingTitle(title)) return true
        }
        val root = rootInActiveWindow ?: return false
        val sourceTitle = root.window?.title?.toString() ?: ""
        if (BlockingRules.isPrivateBrowsingTitle(sourceTitle)) return true
        for (signal in BlockingRules.PRIVATE_SPLASH_SIGNALS) {
            if (root.findAccessibilityNodeInfosByText(signal).isNotEmpty()) return true
        }
        val badgeIds = listOf(
            "$pkg:id/incognito_badge",
            "$pkg:id/private_browsing_indicator",
            "$pkg:id/incognito_indicator",
        )
        return badgeIds.any { root.findAccessibilityNodeInfosByViewId(it).isNotEmpty() }
    }

    private fun checkBrowserUrl(pkg: String) {
        val root = rootInActiveWindow ?: return
        val urlNode = root.findAccessibilityNodeInfosByViewId("$pkg:id/url_bar").firstOrNull() ?: return
        val url = urlNode.text?.toString()?.lowercase()?.trim() ?: ""
        if (isBlockedUrl(url)) warnOrBlock(pkg)
    }

    private fun isBlockedUrl(url: String) = BlockingRules.isBlockedUrl(url)

    // ── X (Twitter) ───────────────────────────────────────────────────────────

    private fun checkTwitter() {
        rootInActiveWindow ?: return
        val now = System.currentTimeMillis()
        if (now - lastTwitterScanMs < 800L) return
        lastTwitterScanMs = now
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, null)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                result.hardwareBuffer.close()
                if (bmp != null && NsfwClassifier.isNsfw(bmp)) warnOrBlock(PKG_TWITTER)
            }
            override fun onFailure(errorCode: Int) {}
        })
    }

    // ── Reddit ────────────────────────────────────────────────────────────────

    private fun checkReddit(event: AccessibilityEvent) {
        val evText = event.text?.joinToString("|")?.lowercase() ?: ""
        val evDesc = event.contentDescription?.toString()?.lowercase() ?: ""

        if (BlockingRules.isBlockedRedditCommunity(evDesc)) { warnOrBlock(PKG_REDDIT); return }
        if (evText.isNotBlank() && BlockingRules.containsNsfwSearchKeyword(evText)) { warnOrBlock(PKG_REDDIT); return }

        val now = System.currentTimeMillis()
        if (now - lastRedditScanMs < 800L) return
        lastRedditScanMs = now
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, null)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                result.hardwareBuffer.close()
                if (bmp == null) return
                // OPPO returns an all-black frame for FLAG_SECURE windows (Reddit incognito)
                // instead of failing; several in a row means the classifier is blind.
                redditBlackFrames = if (isBlackFrame(bmp)) redditBlackFrames + 1 else 0
                val nsfw = redditBlackFrames == 0 && NsfwClassifier.isNsfw(bmp)
                Log.d(TAG, "reddit screenshot black=$redditBlackFrames nsfw=$nsfw")
                if (redditBlackFrames >= 3) {
                    redditBlackFrames = 0
                    Log.w(TAG, "Reddit secure window (incognito) — blocking")
                    block(PKG_REDDIT)
                } else if (nsfw) warnOrBlock(PKG_REDDIT)
            }
            override fun onFailure(errorCode: Int) {
                Log.d(TAG, "reddit screenshot failed code=$errorCode")
                // Reddit incognito sets FLAG_SECURE, which blinds the image classifier — block it outright
                if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                    Log.w(TAG, "Reddit secure window (incognito) — blocking")
                    block(PKG_REDDIT)
                }
            }
        })
    }

    private var redditBlackFrames = 0

    private fun isBlackFrame(bmp: Bitmap): Boolean {
        // Sample a grid, skipping the top 8% (status bar is drawn even over secure windows)
        val top = bmp.height * 8 / 100
        for (yi in 1..12) for (xi in 1..8) {
            val p = bmp.getPixel(bmp.width * xi / 9, top + (bmp.height - top) * yi / 13)
            val lum = (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
            if (lum > 12) return false
        }
        return true
    }

    // ── Telegram ──────────────────────────────────────────────────────────────

    private val TELEGRAM_TITLE_VIEW_IDS = listOf(
        "org.telegram.messenger:id/chat_title",
        "org.telegram.messenger:id/name_text",
        "org.telegram.messenger:id/title",
    )

    private fun checkTelegram() {
        val root = rootInActiveWindow ?: return
        for (id in TELEGRAM_TITLE_VIEW_IDS) {
            val node = root.findAccessibilityNodeInfosByViewId(id).firstOrNull() ?: continue
            val name = node.text?.toString()?.lowercase() ?: ""
            if (BlockingRules.containsNsfwDefiniteKeyword(name) ||
                BlockingRules.containsNsfwSearchKeyword(name)) { warnOrBlock(PKG_TELEGRAM); return }
        }
    }

    // ── Warn then block ───────────────────────────────────────────────────────

    private fun warnOrBlock(pkg: String) {
        if (pkg in pendingWarns) return
        Toast.makeText(this, "Keel: NSFW detected — close it within 60 s or you'll be kicked out", Toast.LENGTH_LONG).show()
        val action = Runnable {
            pendingWarns.remove(pkg)
            block(pkg)
        }
        pendingWarns[pkg] = action
        warnHandler.postDelayed(action, WARN_GRACE_MS)
    }

    // ── Block ─────────────────────────────────────────────────────────────────

    private fun block(pkg: String) {
        LockManager.addStrike(this, pkg)
        performBlock()
    }

    private fun performBlock() {
        val now = System.currentTimeMillis()
        if (now - lastBlockMs < COOLDOWN_MS) return
        lastBlockMs = now
        Log.w(TAG, "performBlock")
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_BACK)
        startActivity(
            android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_HOME)
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
    }

    // ── External VPN detection ───────────────────────────────────────────────

    private fun isExternalVpnActive(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        if (cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return false
        // Active VPN is external if it doesn't have Keel's TUN address
        val addrs = cm.getLinkProperties(net)?.linkAddresses ?: return true
        return addrs.none { it.address.hostAddress == "10.111.111.1" }
    }

    // ── VPN watchdog ─────────────────────────────────────────────────────────

    private fun ensureVpnRunning() {
        val cm  = getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        val keelUp = if (net != null &&
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            cm.getLinkProperties(net)?.linkAddresses
                ?.any { it.address.hostAddress == "10.111.111.1" } == true
        } else false
        if (!keelUp) {
            startService(Intent(this, KeeVpnService::class.java).apply {
                action = KeeVpnService.ACTION_START
            })
        }
    }

    // ── Settings protection ───────────────────────────────────────────────────

    private fun checkSettings(event: AccessibilityEvent) {
        if (LockManager.isSettingsBypassActive(this)) return

        val className   = event.className?.toString() ?: ""
        val windowTitle = rootInActiveWindow?.window?.title?.toString() ?: ""
        Log.d(TAG, "checkSettings cls=$className title=$windowTitle")

        // Keel's App info (Uninstall / Force stop) and the device-admin Deactivate page are the
        // removal path — block them before any setup/VPN exemption can let them through
        val root0 = rootInActiveWindow
        fun has(t: String) = root0?.findAccessibilityNodeInfosByText(t)?.isNotEmpty() == true
        val isAdminPage = className.contains("DeviceAdmin", ignoreCase = true)
        val inInstaller = event.packageName?.toString()?.contains("packageinstaller") == true
        // Real App info page has both buttons (per-app grant sub-pages don't). The admin *activation*
        // page also says "Uninstall app" but must stay usable. Keel's battery-setup button opens App info
        // on purpose, so it gets a short pass — the uninstall dialog and Deactivate page never do.
        val appInfoPass = !inInstaller && LockManager.isAppInfoPassActive(this)
        val keelAppInfo = !isAdminPage && has("Keel") && (
            (inInstaller && has("Uninstall")) ||
            (!appInfoPass && has("Uninstall") && has("Force stop")))
        val adminDeactivate = isAdminPage && has("Deactivate")
        if (keelAppInfo || adminDeactivate) {
            Log.w(TAG, "removal page blocked (appInfo=$keelAppInfo adminDeactivate=$adminDeactivate)")
            kickOutToPassword()
            return
        }

        // Without VPN permission there's no Keel VPN to protect, and the consent dialog
        // ("allow Keel to set up a VPN") lives in the same package — don't block re-granting it.
        val isAccessibilityPage = className.contains("accessibility", ignoreCase = true) ||
            windowTitle.contains("accessibility", ignoreCase = true)

        // While the lockdown permissions are missing, let only their grant pages through
        if (missingSetup()) {
            val root = rootInActiveWindow
            val isGrantPage = windowTitle.contains("Usage access", true) ||
                windowTitle.contains("Display over other apps", true) ||
                windowTitle.contains("Notification", true) || windowTitle.contains("full screen", true) ||
                windowTitle.contains("full-screen", true) ||
                root?.findAccessibilityNodeInfosByText("full screen")?.isNotEmpty() == true ||
                root?.findAccessibilityNodeInfosByText("Allow notifications")?.isNotEmpty() == true ||
                root?.findAccessibilityNodeInfosByText("Permit usage access")?.isNotEmpty() == true ||
                (root?.findAccessibilityNodeInfosByText("Display over other apps")?.isNotEmpty() == true &&
                 root.findAccessibilityNodeInfosByText("Uninstall").isNullOrEmpty() &&
                 root.findAccessibilityNodeInfosByText("Force stop").isNullOrEmpty())
            if (isGrantPage) { Log.d(TAG, "setup grant page allowed"); return }
        }
        if (!isAccessibilityPage && android.net.VpnService.prepare(this) != null) {
            Log.d(TAG, "VPN permission missing — allowing VPN pages/consent dialog")
            return
        }

        // "Keel" on screen only matters on Keel's own pages (VPN list in wirelesssettings, App info and
        // its sub-pages). Lists like App management just mention Keel among other apps — leave them usable;
        // tapping Keel there opens App info, which is blocked above.
        val pkgName = event.packageName?.toString() ?: ""
        val keelDetailContext = pkgName != "com.android.settings" ||
            className.contains("InstalledAppDetails") || className.contains("AppInfo", ignoreCase = true) ||
            className.contains("AppDetail", ignoreCase = true)
        val treeHasVpnText = keelDetailContext &&
            !className.contains("accessibility", ignoreCase = true) &&
            !windowTitle.contains("accessibility", ignoreCase = true) &&
            rootInActiveWindow?.findAccessibilityNodeInfosByText("Keel")?.isNotEmpty() == true

        val isProtectedPage =
            className.contains("accessibility", ignoreCase = true) ||
            className.contains("vpn", ignoreCase = true) ||
            windowTitle.contains("accessibility", ignoreCase = true) ||
            windowTitle.contains("Keel", ignoreCase = true) ||
            windowTitle.contains("VPN", ignoreCase = true) ||
            windowTitle.contains("virtual private", ignoreCase = true) ||
            treeHasVpnText

        Log.d(TAG, "isProtectedPage=$isProtectedPage")
        if (!isProtectedPage) return
        kickOutToPassword()
    }

    private fun kickOutToPassword() {
        performGlobalAction(GLOBAL_ACTION_HOME)
        // Always kick out; only throttle re-launching the password screen
        if (System.currentTimeMillis() - settingsDialogShownAt < 3_000L) return
        settingsDialogShownAt = System.currentTimeMillis()
        startActivity(
            android.content.Intent(this, com.keel.ui.UnlockActivity::class.java).apply {
                putExtra(com.keel.ui.UnlockActivity.EXTRA_MODE, com.keel.ui.UnlockActivity.MODE_SETTINGS_BYPASS)
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
    }

}
