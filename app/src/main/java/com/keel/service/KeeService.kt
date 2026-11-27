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
import com.keel.classifier.NsfwClassifier
import com.keel.lock.LockManager

class KeeService : AccessibilityService() {

    companion object {
        private val PAYMENT_PKGS = setOf(
            "net.one97.paytm",
            "com.phonepe.app",
            "in.org.npci.upiapp",
            "com.google.android.apps.nbu.paisa.user",
            "com.dreamplug.androidapp",
        )

        private val BLOCKED_DOMAINS = setOf(
            "pornhub.com", "xvideos.com", "xnxx.com", "redtube.com",
            "youporn.com", "tube8.com", "spankbang.com", "xhamster.com",
            "porn.com", "beeg.com", "eporner.com", "drtuber.com",
            "tnaflix.com", "txxx.com", "hclips.com", "nuvid.com",
            "hdzog.com", "icporn.com", "slutload.com", "cliphunter.com",
            "brazzers.com", "bangbros.com", "realitykings.com",
            "naughtyamerica.com", "mofos.com", "evilangel.com",
            "devilsfilm.com", "babes.com", "wicked.com",
            "chaturbate.com", "myfreecams.com", "livejasmin.com",
            "bongacams.com", "stripchat.com", "cam4.com", "camsoda.com",
            "onlyfans.com", "fansly.com", "manyvids.com", "clips4sale.com",
            "nhentai.net", "hentaifoundry.com", "rule34.xxx",
            "gelbooru.com", "e621.net", "e-hentai.org", "exhentai.org",
            "literotica.com", "qorno.com", "pornone.com",
            "pornpics.com", "pornmd.com", "porn300.com",
            "hellporno.com", "sunporno.com", "bigfuck.tv",
            ".xxx", ".porn", ".adult", ".sex",
        )

        private val BLOCKED_DOMAIN_KEYWORDS = setOf(
            "porn", "xvideo", "hentai", "erotic", "nsfw",
            "xcafe", "xporn", "xxxx", "cumshot",
        )

        private val BLOCKED_REDDIT_PATHS = setOf(
            "/r/nsfw", "/r/gonewild", "/r/realgirls", "/r/amateur",
            "/r/holdthemoan", "/r/cumsluts", "/r/boobs", "/r/tits",
            "/r/pussy", "/r/ass", "/r/sex", "/r/nsfw2", "/r/nsfwhardcore",
            "/r/pornhub", "/r/xvideos", "/r/celebnsfw", "/r/nudes",
            "/r/jerkofftocelebs", "/r/rateme", "/r/18_",
        )

        private val PRIVATE_TITLE_SIGNALS = setOf(
            "new private tab", "new incognito tab",
            "private tab", "incognito tab",
        )

        private val PRIVATE_SPLASH_SIGNALS = setOf(
            "you've gone private", "you've gone incognito",
            "you have gone private", "browsing privately",
        )

        private const val PKG_BRAVE    = "com.brave.browser"
        private const val PKG_CHROME   = "com.android.chrome"
        private const val PKG_TWITTER  = "com.twitter.android"
        private const val PKG_REDDIT   = "com.reddit.frontpage"
        private const val PKG_TELEGRAM = "org.telegram.messenger"

        private const val COOLDOWN_MS  = 2_000L
        private const val WARN_GRACE_MS = 60_000L
        private const val TAG = "KeeService"

        private val MONITORED_PKGS = setOf(
            PKG_BRAVE, PKG_CHROME, PKG_TWITTER, PKG_REDDIT, PKG_TELEGRAM
        )

        private val SETTINGS_PKGS = setOf(
            "com.android.settings",
            "com.coloros.settings",
            "com.oppo.settings",
        )

        var instance: KeeService? = null

        /** Called by UnlockActivity when settings password was accepted */
        fun onSettingsUnlocked() { instance?.awaitingSettingsPassword = false }

        /** Called by UnlockActivity when settings password was rejected/cancelled */
        fun onSettingsDenied() {
            val svc = instance ?: return
            svc.awaitingSettingsPassword = false
            svc.performGlobalAction(GLOBAL_ACTION_BACK)
        }

        fun isRestrictedMode(ctx: android.content.Context) =
            ctx.getSharedPreferences("keel_state", MODE_PRIVATE).getBoolean("restricted", false)
        fun setRestrictedMode(ctx: android.content.Context, v: Boolean) =
            ctx.getSharedPreferences("keel_state", MODE_PRIVATE).edit().putBoolean("restricted", v).apply()
    }

    @Volatile var awaitingSettingsPassword = false
    private var lastBlockMs = 0L
    private var lastTwitterScanMs = 0L
    private var lastRedditScanMs = 0L
    private var lastVpnCheckMs = 0L
    private var lastFgPkg = ""
    private val warnHandler = Handler(Looper.getMainLooper())
    private val pendingWarns = mutableMapOf<String, Runnable>()

    override fun onServiceConnected() {
        instance = this
        setRestrictedMode(this, false)   // re-enabling Keel clears restricted mode
        NsfwClassifier.init(this)
        startService(Intent(this, KeeVpnService::class.java).apply {
            action = KeeVpnService.ACTION_START
        })
    }

    override fun onDestroy() {
        warnHandler.removeCallbacksAndMessages(null)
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
            lastFgPkg = pkg
        }

        if (pkg in MONITORED_PKGS && LockManager.isAppLocked(this, pkg)) {
            performBlock(); return
        }

        // Restricted mode: tile was tapped. Block everything monitored;
        // when user opens a payment app, disable self so it can take screenshots.
        if (isRestrictedMode(this)) {
            if (pkg in MONITORED_PKGS || isExternalVpnActive() && pkg in MONITORED_PKGS) {
                performBlock(); return
            }
            if (pkg in PAYMENT_PKGS) {
                disableSelf()  // payment app opened — let it take screenshots
                return
            }
        }

        if (pkg in SETTINGS_PKGS) { checkSettings(event); return }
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
        if (evText.isNotBlank() && NSFW_SEARCH_KEYWORDS.any { evText.contains(it) }) {
            warnOrBlock(pkg)
        }
    }

    private fun isPrivateWindow(pkg: String = PKG_BRAVE): Boolean {
        windows?.forEach { win ->
            val title = win.title?.toString() ?: ""
            if (PRIVATE_TITLE_SIGNALS.any { title.lowercase().contains(it) }) return true
        }
        val root = rootInActiveWindow ?: return false
        val sourceTitle = root.window?.title?.toString() ?: ""
        if (PRIVATE_TITLE_SIGNALS.any { sourceTitle.lowercase().contains(it) }) return true
        for (signal in PRIVATE_SPLASH_SIGNALS) {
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

    private fun isBlockedUrl(url: String): Boolean {
        if (BLOCKED_DOMAINS.any { url.contains(it) }) return true
        if ("reddit.com" in url && BLOCKED_REDDIT_PATHS.any { url.contains(it) }) return true
        val domain = url.substringBefore("/").substringBefore("?")
        if (BLOCKED_DOMAIN_KEYWORDS.any { domain.contains(it) }) return true
        if ("reddit.com" in url && ("search" in url || "/r/" in url)) {
            val query = url.substringAfter("q=", "").substringBefore("&")
                .replace("+", " ").replace("%20", " ").lowercase()
            if (NSFW_SEARCH_KEYWORDS.any { query.contains(it) }) return true
        }
        return false
    }

    // ── NSFW keyword sets ─────────────────────────────────────────────────────

    private val NSFW_DEFINITE_KEYWORDS = setOf(
        "cumshot", "cum shot", "blowjob", "blow job",
        "handjob", "hand job", "creampie", "pornstar", "porn star",
        "masturbat", "jerk off", "jerkoff",
        "nude pic", "nude video", "nude photo",
        "naked pic", "naked video", "naked photo",
        "dripping through my thong",
        "onlyfans", "fansly",
        "💦🍆", "🍆💦", "🍑💦", "👅💦", "🍑🍆", "💦💦💦",
    )

    private val NSFW_SEARCH_KEYWORDS = NSFW_DEFINITE_KEYWORDS + setOf(
        "pussy", "porn", "xxx", "hentai", "nsfw",
    )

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

    private val BLOCKED_REDDIT_COMMUNITIES = setOf(
        "gonewild", "nsfw", "realgirls", "cumsluts", "holdthemoan",
        "celebnsfw", "nudes", "boobs", "jerkofftocelebs", "pornhub",
        "gooned", "nsfw2", "nsfwhardcore", "pornvids", "sex",
        "pussy", "ass", "tits", "naked", "onlyfans", "lewd",
        "hentai", "rule34", "ecchi", "erotica", "adult",
    )

    private fun checkReddit(event: AccessibilityEvent) {
        val evText = event.text?.joinToString("|")?.lowercase() ?: ""
        val evDesc = event.contentDescription?.toString()?.lowercase() ?: ""

        if (evDesc.equals("nsfw", ignoreCase = true)) { warnOrBlock(PKG_REDDIT); return }
        if (evDesc.startsWith("r slash ")) {
            val sub = evDesc.removePrefix("r slash ").trim()
            if (BLOCKED_REDDIT_COMMUNITIES.any { sub.contains(it) }) { warnOrBlock(PKG_REDDIT); return }
        }
        if (evDesc.startsWith("post title,")) {
            val title = evDesc.substringAfter(",")
            if (NSFW_DEFINITE_KEYWORDS.any { title.contains(it) }) { warnOrBlock(PKG_REDDIT); return }
        }
        if (evText.isNotBlank() && NSFW_SEARCH_KEYWORDS.any { evText.contains(it) }) { warnOrBlock(PKG_REDDIT); return }

        val now = System.currentTimeMillis()
        if (now - lastRedditScanMs < 800L) return
        lastRedditScanMs = now
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, null)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                result.hardwareBuffer.close()
                if (bmp != null && NsfwClassifier.isNsfw(bmp)) warnOrBlock(PKG_REDDIT)
            }
            override fun onFailure(errorCode: Int) {}
        })
    }

    // ── Telegram ──────────────────────────────────────────────────────────────

    private val TELEGRAM_NSFW_KEYWORDS = setOf(
        "nsfw", "porn", "xxx", "adult", "18+", "onlyfans",
        "nude", "naked", "sex", "hentai", "lewd", "erotic",
        "cumshot", "gonewild",
    )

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
            if (TELEGRAM_NSFW_KEYWORDS.any { name.contains(it) }) { warnOrBlock(PKG_TELEGRAM); return }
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
        val cm = getSystemService(ConnectivityManager::class.java)
        val running = cm.activeNetwork?.let {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true
        if (!running) {
            startService(Intent(this, KeeVpnService::class.java).apply {
                action = KeeVpnService.ACTION_START
            })
        }
    }

    // ── Self-protection ───────────────────────────────────────────────────────

    private fun checkSettings(event: AccessibilityEvent) {
        if (LockManager.isSettingsBypassActive(this)) return
        if (awaitingSettingsPassword) return

        // Only protect accessibility settings — not VPN or other settings pages
        val className = event.className?.toString() ?: ""
        val windowTitle = rootInActiveWindow?.window?.title?.toString() ?: ""
        val isAccessibilityPage = className.contains("accessibility", ignoreCase = true)
                                || windowTitle.contains("accessibility", ignoreCase = true)
                                || windowTitle.contains("Accessibility", ignoreCase = true)
        if (!isAccessibilityPage) return

        val keelVisible = event.text?.any { it.contains("Keel", ignoreCase = true) } == true
                       || nodeContainsKeel(rootInActiveWindow)

        if (keelVisible) {
            awaitingSettingsPassword = true
            startActivity(
                android.content.Intent(this, com.keel.ui.UnlockActivity::class.java).apply {
                    putExtra(com.keel.ui.UnlockActivity.EXTRA_MODE, com.keel.ui.UnlockActivity.MODE_SETTINGS_BYPASS)
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        }
    }

    private fun nodeContainsKeel(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.text?.contains("Keel", ignoreCase = true) == true) return true
        if (node.contentDescription?.contains("Keel", ignoreCase = true) == true) return true
        for (i in 0 until node.childCount) {
            if (nodeContainsKeel(node.getChild(i))) return true
        }
        return false
    }
}
