package com.keel.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.keel.classifier.NsfwClassifier
import com.keel.lock.LockManager

class KeeService : AccessibilityService() {

    companion object {
        // ── Porn domains ──────────────────────────────────────────────────────
        private val BLOCKED_DOMAINS = setOf(
            // Tube
            "pornhub.com", "xvideos.com", "xnxx.com", "redtube.com",
            "youporn.com", "tube8.com", "spankbang.com", "xhamster.com",
            "porn.com", "beeg.com", "eporner.com", "drtuber.com",
            "tnaflix.com", "txxx.com", "hclips.com", "nuvid.com",
            "hdzog.com", "icporn.com", "slutload.com", "cliphunter.com",
            // Studios
            "brazzers.com", "bangbros.com", "realitykings.com",
            "naughtyamerica.com", "mofos.com", "evilangel.com",
            "devilsfilm.com", "babes.com", "wicked.com",
            // Cam
            "chaturbate.com", "myfreecams.com", "livejasmin.com",
            "bongacams.com", "stripchat.com", "cam4.com", "camsoda.com",
            // Fan content
            "onlyfans.com", "fansly.com", "manyvids.com", "clips4sale.com",
            // Hentai / drawn
            "nhentai.net", "hentaifoundry.com", "rule34.xxx",
            "gelbooru.com", "e621.net", "e-hentai.org", "exhentai.org",
            // Misc
            "literotica.com", "qorno.com", "pornone.com",
            "pornpics.com", "pornmd.com", "porn300.com",
            "hellporno.com", "sunporno.com", "bigfuck.tv",
            // Catch-all porn TLDs
            ".xxx", ".porn", ".adult", ".sex",
        )

        // ── Domain keyword matching (catches obfuscated names like qorno, pornone) ──
        private val BLOCKED_DOMAIN_KEYWORDS = setOf(
            "porn", "xvideo", "hentai", "erotic", "nsfw",
            "xcafe", "xporn", "xxxx", "cumshot",
        )

        // ── NSFW subreddit paths ──────────────────────────────────────────────
        private val BLOCKED_REDDIT_PATHS = setOf(
            "/r/nsfw", "/r/gonewild", "/r/realgirls", "/r/amateur",
            "/r/holdthemoan", "/r/cumsluts", "/r/boobs", "/r/tits",
            "/r/pussy", "/r/ass", "/r/sex", "/r/nsfw2", "/r/nsfwhardcore",
            "/r/pornhub", "/r/xvideos", "/r/celebnsfw", "/r/nudes",
            "/r/jerkofftocelebs", "/r/rateme", "/r/18_",
        )

        // Used for window TITLE checks (reliable — set by the system, not page content)
        // Brave uses: "Brave: New Private tab"
        private val PRIVATE_TITLE_SIGNALS = setOf(
            "new private tab", "new incognito tab",
            "private tab", "incognito tab",
        )

        // Used for node TEXT checks — must be unique to the private splash screen,
        // NOT phrases that appear on the normal new-tab page ("New private tab" button)
        private val PRIVATE_SPLASH_SIGNALS = setOf(
            "you've gone private", "you've gone incognito",
            "you have gone private", "browsing privately",
        )

        private const val PKG_BRAVE    = "com.brave.browser"
        private const val PKG_TWITTER  = "com.twitter.android"
        private const val PKG_REDDIT   = "com.reddit.frontpage"
        private const val PKG_TELEGRAM = "org.telegram.messenger"

        private const val COOLDOWN_MS = 2_000L
        private const val TAG = "KeeService"

        private val MONITORED_PKGS = setOf(
            PKG_BRAVE, PKG_TWITTER, PKG_REDDIT, PKG_TELEGRAM
        )
    }

    private var lastBlockMs = 0L
    private var lastRedditScanMs = 0L

    override fun onServiceConnected() { NsfwClassifier.init(this) }
    override fun onInterrupt() {}

    // ── Event dispatch ────────────────────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        Log.d(TAG, "EVENT pkg=$pkg type=${event.eventType}")
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastDumpedWindow = ""
        }
        // If this specific app is locked, kick out immediately (no new strike)
        if (pkg in MONITORED_PKGS && LockManager.isAppLocked(this, pkg)) {
            performBlock()
            return
        }
        if (pkg == "com.android.settings") {
            checkSettings(event)
            return
        }
        when (pkg) {
            PKG_BRAVE    -> checkBrave(event)
            PKG_TWITTER  -> checkTwitter()
            PKG_REDDIT   -> checkReddit(event)
            PKG_TELEGRAM -> checkTelegram()
        }
    }

    // ── Brave: incognito kill + URL check ─────────────────────────────────────

    private fun checkBrave(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (isPrivateWindow()) {
                block(PKG_BRAVE)
                return
            }
        }
        // Check URL bar in both normal and incognito mode
        checkBrowserUrl(PKG_BRAVE)
        // Also check address bar text typed as search query
        val evText = event.text?.joinToString("|")?.lowercase() ?: ""
        if (evText.isNotBlank() && NSFW_SEARCH_KEYWORDS.any { evText.contains(it) }) {
            Log.d(TAG, "BRAVE NSFW search: '$evText'")
            block(PKG_BRAVE)
        }
    }

    private fun isPrivateWindow(): Boolean {
        // Log all window titles so we can see what Brave actually reports
        windows?.forEach { win ->
            val title = win.title?.toString() ?: ""
            Log.d(TAG, "WINDOW TITLE: '$title'")
            if (PRIVATE_TITLE_SIGNALS.any { title.lowercase().contains(it) }) return true
        }

        val root = rootInActiveWindow ?: return false
        val sourceTitle = root.window?.title?.toString() ?: ""
        Log.d(TAG, "ROOT WINDOW TITLE: '$sourceTitle'")
        if (PRIVATE_TITLE_SIGNALS.any { sourceTitle.lowercase().contains(it) }) return true

        // Log top-level node texts to find Brave's private mode indicator text
        for (i in 0 until minOf(root.childCount, 5)) {
            val child = root.getChild(i) ?: continue
            val txt = child.text?.toString() ?: child.contentDescription?.toString() ?: ""
            if (txt.isNotBlank()) Log.d(TAG, "NODE TEXT: '$txt'")
        }

        for (signal in PRIVATE_SPLASH_SIGNALS) {
            if (root.findAccessibilityNodeInfosByText(signal).isNotEmpty()) return true
        }

        val badgeIds = listOf(
            "$PKG_BRAVE:id/incognito_badge",
            "$PKG_BRAVE:id/private_browsing_indicator",
            "$PKG_BRAVE:id/incognito_indicator",
        )
        return badgeIds.any { root.findAccessibilityNodeInfosByViewId(it).isNotEmpty() }
    }

    // ── URL bar check ─────────────────────────────────────────────────────────

    private fun checkBrowserUrl(pkg: String) {
        val root = rootInActiveWindow ?: return

        // Dump every view ID in the tree once so we can find the real URL bar ID
        dumpViewIds(root, pkg)

        val urlNode = root
            .findAccessibilityNodeInfosByViewId("$pkg:id/url_bar")
            .firstOrNull()
        if (urlNode == null) {
            Log.d(TAG, "URL_BAR: not found in window '${root.window?.title}'")
            return
        }
        val url = urlNode.text?.toString()?.lowercase()?.trim() ?: ""
        Log.d(TAG, "URL_BAR: '$url' | window='${root.window?.title}'")
        if (isBlockedUrl(url)) block(pkg)
    }

    private var lastDumpedWindow = ""

    private fun dumpAppViewIds(node: android.view.accessibility.AccessibilityNodeInfo?, pkg: String) {
        val windowTitle = rootInActiveWindow?.window?.title?.toString() ?: ""
        val key = "$pkg|$windowTitle"
        if (key == lastDumpedWindow) return
        node ?: return
        scanNode(node, pkg)
        if (node.parent == null) lastDumpedWindow = key
    }

    private fun scanNode(node: android.view.accessibility.AccessibilityNodeInfo?, pkg: String) {
        node ?: return
        val id   = node.viewIdResourceName ?: ""
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        // Log everything with content so we can find the real NSFW signal IDs
        if (text.isNotBlank() || desc.isNotBlank()) {
            Log.d(TAG, "VIEW[$pkg]: id='$id' text='${text.take(80)}' desc='${desc.take(80)}'")
        }
        for (i in 0 until node.childCount) scanNode(node.getChild(i), pkg)
    }
    private fun dumpViewIds(node: android.view.accessibility.AccessibilityNodeInfo?, pkg: String) {
        val windowTitle = rootInActiveWindow?.window?.title?.toString() ?: ""
        if (windowTitle == lastDumpedWindow) return
        node ?: return
        val id = node.viewIdResourceName ?: ""
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        if (id.startsWith(pkg) && (text.isNotBlank() || desc.isNotBlank())) {
            Log.d(TAG, "VIEW: id='$id' text='$text' desc='$desc'")
        }
        for (i in 0 until node.childCount) dumpViewIds(node.getChild(i), pkg)
        if (node.parent == null) lastDumpedWindow = windowTitle
    }

    private fun isBlockedUrl(url: String): Boolean {
        if (BLOCKED_DOMAINS.any { url.contains(it) }) return true
        if ("reddit.com" in url && BLOCKED_REDDIT_PATHS.any { url.contains(it) }) return true
        val domain = url.substringBefore("/").substringBefore("?")
        if (BLOCKED_DOMAIN_KEYWORDS.any { domain.contains(it) }) return true
        // Block Reddit search queries containing NSFW terms
        if ("reddit.com" in url && ("search" in url || "/r/" in url)) {
            val query = url
                .substringAfter("q=", "")
                .substringBefore("&")
                .replace("+", " ")
                .replace("%20", " ")
                .lowercase()
            if (NSFW_SEARCH_KEYWORDS.any { query.contains(it) }) return true
        }
        return false
    }

    // ── NSFW keyword sets ─────────────────────────────────────────────────────
    // DEFINITE: zero innocent use in normal social media — safe to block on first occurrence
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

    // URL-only: used to check search queries in the browser — not used for in-app text scan
    private val NSFW_SEARCH_KEYWORDS = NSFW_DEFINITE_KEYWORDS + setOf(
        "pussy", "porn", "xxx", "hentai", "nsfw",
    )

    // ── Step 2: X (Twitter) ───────────────────────────────────────────────────

    // NSFW words that if found inside a @handle or display name = NSFW account
    private val TWITTER_NSFW_HANDLE_SIGNALS = setOf(
        "porn", "xxx", "nude", "naked", "nsfw", "fetish",
        "onlyfans", "cumslut", "slut", "milf", "dildo",
    )

    private var lastTwitterScanMs = 0L

    private fun checkTwitter() {
        val root = rootInActiveWindow ?: return
        // text detection off for X — classifier only
        // scanTwitterTree(root)

        // Image classifier — run every 800ms
        val now = System.currentTimeMillis()
        if (now - lastTwitterScanMs < 800L) return
        lastTwitterScanMs = now
        Log.d(TAG, "X: taking screenshot")
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, null)
                        ?.copy(Bitmap.Config.ARGB_8888, false)
                    result.hardwareBuffer.close()
                    if (bmp == null) return
                    val s = NsfwClassifier.scores(bmp)
                    Log.d(TAG, "X scores: draw=%.2f hentai=%.2f neutral=%.2f porn=%.2f sexy=%.2f"
                        .format(s[0], s[1], s[2], s[3], s[4]))
                    if (NsfwClassifier.isNsfw(bmp)) { block(PKG_TWITTER) }
                }
                override fun onFailure(errorCode: Int) {
                    Log.d(TAG, "X: screenshot FAILED errorCode=$errorCode")
                }
            }
        )
    }

    private fun scanTwitterTree(node: android.view.accessibility.AccessibilityNodeInfo?) {
        node ?: return
        val text = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""

        if (text.isNotBlank() && NSFW_DEFINITE_KEYWORDS.any { text.contains(it) }) {
            Log.d(TAG, "X NSFW TEXT: '$text'")
            block(PKG_TWITTER); return
        }
        if ((text.startsWith("@") || desc.startsWith("@")) &&
            TWITTER_NSFW_HANDLE_SIGNALS.any { text.contains(it) || desc.contains(it) }) {
            Log.d(TAG, "X NSFW HANDLE: text='$text' desc='$desc'")
            block(PKG_TWITTER); return
        }
        for (i in 0 until node.childCount) scanTwitterTree(node.getChild(i))
    }

    // ── Step 2: Reddit ────────────────────────────────────────────────────────
    // Blocks when the Reddit app shows an NSFW post, flair, or community label.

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

        if (evDesc.equals("nsfw", ignoreCase = true)) { Log.d(TAG, "REDDIT: NSFW badge"); block(PKG_REDDIT); return }
        if (evDesc.startsWith("r slash ")) {
            val sub = evDesc.removePrefix("r slash ").trim()
            if (BLOCKED_REDDIT_COMMUNITIES.any { sub.contains(it) }) { Log.d(TAG, "REDDIT: blocked sub '$sub'"); block(PKG_REDDIT); return }
        }
        if (evDesc.startsWith("post title,")) {
            val title = evDesc.substringAfter(",")
            if (NSFW_DEFINITE_KEYWORDS.any { title.contains(it) }) { Log.d(TAG, "REDDIT: NSFW title"); block(PKG_REDDIT); return }
        }
        if (evText.isNotBlank() && NSFW_SEARCH_KEYWORDS.any { evText.contains(it) }) { Log.d(TAG, "REDDIT: NSFW search"); block(PKG_REDDIT); return }

        // Screenshot classifier — run every 800ms
        val now = System.currentTimeMillis()
        if (now - lastRedditScanMs < 800L) return
        lastRedditScanMs = now
        Log.d(TAG, "REDDIT: taking screenshot")
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, null)
                        ?.copy(Bitmap.Config.ARGB_8888, false)
                    result.hardwareBuffer.close()
                    if (bmp == null) return
                    val s = NsfwClassifier.scores(bmp)
                    Log.d(TAG, "REDDIT scores: draw=%.2f hentai=%.2f neutral=%.2f porn=%.2f sexy=%.2f"
                        .format(s[0], s[1], s[2], s[3], s[4]))
                    if (NsfwClassifier.isNsfw(bmp)) {
                        Log.d(TAG, "REDDIT: NSFW image detected")
                        block(PKG_REDDIT)
                    }
                }
                override fun onFailure(errorCode: Int) {
                    Log.d(TAG, "REDDIT: screenshot FAILED errorCode=$errorCode")
                }
            }
        )
    }

    private fun scanRedditTree(node: android.view.accessibility.AccessibilityNodeInfo?) {
        node ?: return
        val desc = node.contentDescription?.toString() ?: ""

        // NSFW badge — Reddit sets contentDescription="NSFW" (text is empty, so findByText misses it)
        if (desc.equals("NSFW", ignoreCase = true)) {
            Log.d(TAG, "REDDIT: NSFW badge found")
            block(PKG_REDDIT); return
        }

        // Subreddit shown as "r slash <name>" in content descriptions
        if (desc.startsWith("r slash ", ignoreCase = true)) {
            val sub = desc.removePrefix("r slash ").lowercase()
            if (BLOCKED_REDDIT_COMMUNITIES.any { sub.contains(it) }) {
                Log.d(TAG, "REDDIT: blocked subreddit '$sub'")
                block(PKG_REDDIT); return
            }
        }

        // Post titles are labelled "Post title, \"...\""  — scan for explicit content
        if (desc.startsWith("Post title,", ignoreCase = true)) {
            val title = desc.substringAfter(",").lowercase()
            if (NSFW_DEFINITE_KEYWORDS.any { title.contains(it) }) {
                Log.d(TAG, "REDDIT: NSFW post title '$title'")
                block(PKG_REDDIT); return
            }
        }

        for (i in 0 until node.childCount) scanRedditTree(node.getChild(i))
    }

    // ── Step 2: Telegram ──────────────────────────────────────────────────────
    // Blocks when the user opens a channel/group whose name contains NSFW keywords.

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
            if (TELEGRAM_NSFW_KEYWORDS.any { name.contains(it) }) {
                block(PKG_TELEGRAM); return
            }
        }
    }

    // ── Block action ──────────────────────────────────────────────────────────

    /** Called when NSFW content is detected — counts as a strike for that app. */
    private fun block(pkg: String) {
        LockManager.addStrike(this, pkg)
        performBlock()
    }

    /** Raw back+home without adding a strike (used when already locked). */
    private fun performBlock() {
        val now = System.currentTimeMillis()
        if (now - lastBlockMs < COOLDOWN_MS) return
        lastBlockMs = now
        // Two BACKs: first exits fullscreen/PiP source, second exits the feed
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_BACK)
        // Launch home via Intent — GLOBAL_ACTION_HOME simulates the hardware
        // HOME button which triggers Reddit/YouTube PiP; Intent skips that
        startActivity(
            android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_HOME)
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
        Log.d(TAG, "BLOCK: fired")
    }

    // ── Self-protection ───────────────────────────────────────────────────────
    // Close Settings immediately if the user navigates to Keel's accessibility page

    private fun checkSettings(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val root = rootInActiveWindow ?: return
        // Look for Keel's service label anywhere on screen
        val keelNodes = root.findAccessibilityNodeInfosByText("Keel")
        if (keelNodes.isNotEmpty()) {
            Log.d(TAG, "SELF-PROTECT: Keel settings page detected, closing")
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }
}
