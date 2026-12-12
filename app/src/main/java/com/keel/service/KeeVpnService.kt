package com.keel.service

import com.keel.blocking.BlockingRules
import com.keel.blocking.LockdownPolicy
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Intent
import android.database.ContentObserver
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors

class KeeVpnService : VpnService() {

    companion object {
        /** true only while Keel owns the active VPN interface */
        @Volatile var vpnControlled = false

        private const val TAG         = "KeeVpn"
        private const val VPN_ADDR    = "10.111.111.1"
        private const val FAKE_DNS    = "10.111.111.2"
        private const val VPN_ADDR6   = "fd11:111:111::1"
        private const val DNS_PORT    = 53
        private const val MTU         = 32767

        private val UPSTREAM_PRIMARY  = InetAddress.getByName("1.1.1.3")
        private val UPSTREAM_BACKUP   = InetAddress.getByName("1.0.0.3")

        const val ACTION_START = "com.keel.vpn.START"
        const val ACTION_STOP  = "com.keel.vpn.STOP"
        private const val WATCHDOG_INTERVAL_MS = 45_000L
        private const val FGS_CHANNEL = "keel_fgs"
        private const val FGS_ID = 7

        private const val IP_PREFS   = "keel_social_ips"
        private const val MAX_SOCIAL_IPS = 300
        private val SEED_HOSTS = listOf(
            "x.com", "api.x.com", "twitter.com", "api.twitter.com", "mobile.x.com",
            "pbs.twimg.com", "video.twimg.com", "abs.twimg.com", "t.co",
            "reddit.com", "www.reddit.com", "gql.reddit.com", "gql-fed.reddit.com",
            "oauth.reddit.com", "i.redd.it", "v.redd.it", "preview.redd.it",
            "external-preview.redd.it", "styles.redditmedia.com",
            "telegram.org", "web.telegram.org", "t.me",
        )
    }

    private var vpnFd: ParcelFileDescriptor? = null
    @Volatile private var running = false
    private val executor = Executors.newCachedThreadPool()

    // IPv4s that social domains resolved to; routed into the TUN and RST'd while accessibility is off
    private val socialIps: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var routedOff = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun statePrefs() = getSharedPreferences("keel_state", MODE_PRIVATE)

    private lateinit var guard: LockdownGuard
    @Volatile private var lastConsentNudgeMs = 0L
    private var lastLockdownSig = ""
    private var gateBannerAt = 0L
    private var removalSeenAt = 0L
    private var lastLockMs = 0L

    // Runs every second, independent of the accessibility service, so payment mode can't be abused
    private val guardTick = object : Runnable {
        override fun run() {
            try { evaluateLockdown() } catch (e: Exception) { Log.w(TAG, "lockdown tick: ${e.message}") }
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    private fun evaluateLockdown() {
        val now = System.currentTimeMillis()
        val off = !isKeeEnabled()
        var offAt = statePrefs().getLong("a11y_off_at", 0L)
        if (off && offAt == 0L) { offAt = now; statePrefs().edit().putLong("a11y_off_at", now).apply() }
        if (!off && offAt != 0L) { offAt = 0L; statePrefs().edit().remove("a11y_off_at").apply() }
        // Only after Keel's VPN has run once — on a fresh install the user still has setup to finish
        val vpnMissing = prepare(this) != null && statePrefs().getBoolean("vpn_set_up", false)
        val fg = guard.foreground()
        val fgClass = guard.lastFgClass
        val reason = LockdownPolicy.reason(
            now = now, a11yOff = off, offSinceMs = offAt, vpnPermissionMissing = vpnMissing,
            fg = fg, launcherPkgs = guard.launcherPkgs,
            hiddenUntil = guard.hiddenUntil, hiddenAllow = guard.hiddenAllow,
            fgClass = fgClass,
        )
        val sig = "$off|$fg|$fgClass|$reason|${guard.isHidden()}"
        if (sig != lastLockdownSig) {
            lastLockdownSig = sig
            Log.i("KeelLockdown", "tick off=$off fg=$fg cls=$fgClass hidden=${guard.isHidden()} reason=$reason")
        }
        guard.update(reason, vpnMissing, a11yOff = off)
        // Android hides app overlays on App info / device-admin / uninstall pages and refuses background
        // launches there while unlocked; ColorOS's "Deactivate & uninstall" never calls onDisableRequested.
        // So: show the "Keel password required" alert, and if they're still there ~1 s later, lock briefly —
        // over the lock screen the alert opens GateActivity by itself, which resets Settings (App info /
        // admin page / half-typed captcha gone) and asks for Keel's password.
        val removalPage = (fg == LockdownPolicy.SETTINGS_PKG && fgClass != null &&
                (fgClass.contains("InstalledAppDetails") || fgClass.contains("DeviceAdmin", ignoreCase = true))) ||
            fg?.contains("packageinstaller") == true
        val keyguardLocked = getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        val authorized = com.keel.lock.LockManager.isSettingsBypassActive(this)   // brother entered the password
        if (!off || !removalPage || keyguardLocked || authorized) { gateBannerAt = 0L; removalSeenAt = 0L; return }
        if (com.keel.lock.LockManager.canShowGate(this)) {
            if (gateBannerAt == 0L) {
                gateBannerAt = now
                Log.w("KeelLockdown", "removal page while paused ($fgClass) — Keel password alert")
                fireGate()
            } else if (now - gateBannerAt >= 1_000L && now - lastLockMs > 3_000L) {
                lastLockMs = now; gateBannerAt = 0L
                Log.w("KeelLockdown", "still on removal page — lock + Keel password screen over lock screen")
                getSystemService(android.app.NotificationManager::class.java).cancel(com.keel.ui.GateActivity.NOTIF_ID)
                lockScreen()
                mainHandler.postDelayed({ fireGate() }, 400L)
            }
        } else {
            // No notification permission: locking is all Android allows; 1.5 s grace so Home always works
            if (removalSeenAt == 0L) removalSeenAt = now
            if (now - removalSeenAt >= 1_500L && now - lastLockMs > 2_000L) {
                lastLockMs = now; removalSeenAt = 0L
                Log.w("KeelLockdown", "removal page while paused ($fgClass), no alert permission — locking screen")
                lockScreen()
            }
        }
    }

    private fun lockScreen() {
        try {
            getSystemService(android.app.admin.DevicePolicyManager::class.java).lockNow()
        } catch (e: Exception) { Log.w("KeelLockdown", "lockNow failed: ${e.message}") }
    }

    private val a11yObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            val off = !isKeeEnabled()
            if (off) goForeground()
            executor.execute {
                if (off) {
                    if (vpnFd != null) closeTunnel()
                } else if (vpnFd == null) {
                    Log.i(TAG, "accessibility ON — reopening VPN tunnel")
                    startVpn()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSharedPreferences(IP_PREFS, MODE_PRIVATE).getStringSet("ips", null)?.let { socialIps.addAll(it) }
        contentResolver.registerContentObserver(
            android.provider.Settings.Secure.getUriFor(android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            false, a11yObserver
        )
        guard = LockdownGuard(this)
        mainHandler.post(guardTick)
    }

    // Called by Android when another VPN takes over (e.g. user's commercial VPN
    // auto-reconnects). We immediately re-establish so Keel stays in control.
    override fun onRevoke() {
        Log.w(TAG, "VPN revoked — restarting")
        vpnControlled = false
        vpnFd = null
        running = false
        Thread {
            Thread.sleep(300L)
            // If permission was revoked (not just disconnected), startVpn() will
            // launch MainActivity to re-request it. Either way, VPN comes back.
            startVpn()
            scheduleWatchdog()
        }.start()
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopVpn(); return START_NOT_STICKY }
        goForeground()
        if (vpnFd == null) startVpn()
        scheduleWatchdog()
        return START_STICKY
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(a11yObserver)
        mainHandler.removeCallbacks(guardTick)
        guard.hide()
        stopVpn()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ── Mode switch ────────────────────────────────────────────────────────────

    // Payment mode: drop the tunnel entirely so calls/DNS go direct. The service itself
    // stays alive (foreground) so the lockdown tick keeps running.
    private fun closeTunnel() {
        running = false
        vpnControlled = false
        try { vpnFd?.close() } catch (_: Exception) {}
        vpnFd = null
        Log.i(TAG, "accessibility OFF — payment mode, VPN tunnel closed")
    }

    private fun fireGate() {
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm.createNotificationChannel(android.app.NotificationChannel(
                com.keel.ui.GateActivity.CHANNEL, "Keel lock", android.app.NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(this, 12,
                Intent(this, com.keel.ui.GateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = android.app.Notification.Builder(this, com.keel.ui.GateActivity.CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Keel password required")
                .setCategory(android.app.Notification.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(com.keel.ui.GateActivity.NOTIF_ID, n)
        } catch (e: Exception) { Log.w("KeelLockdown", "gate notification failed: ${e.message}") }
    }

    private fun goForeground() {
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            nm.createNotificationChannel(android.app.NotificationChannel(
                FGS_CHANNEL, "Keel protection", android.app.NotificationManager.IMPORTANCE_MIN))
            val n = android.app.Notification.Builder(this, FGS_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Keel is protecting this phone")
                .setOngoing(true)
                .build()
            if (android.os.Build.VERSION.SDK_INT >= 34)
                startForeground(FGS_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(FGS_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed: ${e.message}")
        }
    }

    // ── Self-watchdog ──────────────────────────────────────────────────────────

    private fun scheduleWatchdog() {
        getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + WATCHDOG_INTERVAL_MS,
            watchdogIntent()
        )
    }

    private fun cancelWatchdog() {
        getSystemService(AlarmManager::class.java).cancel(watchdogIntent())
    }

    private fun watchdogIntent() = PendingIntent.getService(
        this, 99,
        Intent(this, KeeVpnService::class.java).apply { action = ACTION_START },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    // ── VPN setup ─────────────────────────────────────────────────────────────

    private fun startVpn() {
        if (vpnFd != null) return
        // If VPN permission hasn't been granted yet, open MainActivity to show the dialog
        val permIntent = prepare(this)
        if (permIntent != null) {
            // Relaunching MainActivity while the consent dialog is open dismisses the dialog,
            // so only nudge once a minute
            val now = System.currentTimeMillis()
            if (now - lastConsentNudgeMs > 60_000L) {
                lastConsentNudgeMs = now
                Log.w(TAG, "VPN permission not granted — launching MainActivity")
                startActivity(Intent(this, com.keel.MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
            }
            return
        }
        // Payment mode (accessibility off): no tunnel at all, so phone calls work normally
        if (!isKeeEnabled()) { Log.i(TAG, "payment mode — VPN tunnel stays closed"); return }

        val builder = Builder()
            .setSession("Keel")
            .addAddress(VPN_ADDR, 32)
            .addDnsServer(FAKE_DNS)
            .setMtu(MTU)

        builder.addRoute(FAKE_DNS, 32)

        // Route known DoH servers through the TUN so their HTTPS traffic is dropped.
        // Apps that use DNS-over-HTTPS (Reddit, Twitter, Chrome) will time out on DoH
        // and fall back to the system resolver (our proxy on 10.111.111.2).
        val dohIps = listOf(
            "1.1.1.1", "1.0.0.1",         // Cloudflare
            "8.8.8.8", "8.8.4.4",         // Google
            "9.9.9.9", "149.112.112.112",  // Quad9
        )
        dohIps.forEach { builder.addRoute(it, 32) }

        // Without an IPv6 address Android blocks ALL IPv6 on the phone while the VPN is up
        // (broke WhatsApp calls). Give the TUN one so IPv6 bypasses it, except DoH servers.
        builder.addAddress(VPN_ADDR6, 128)
        val dohIps6 = listOf(
            "2606:4700:4700::1111", "2606:4700:4700::1001",   // Cloudflare
            "2001:4860:4860::8888", "2001:4860:4860::8844",   // Google
            "2620:fe::fe", "2620:fe::9",                       // Quad9
        )
        dohIps6.forEach { builder.addRoute(it, 128) }

        routedOff = false

        vpnFd = builder.establish()
            ?: run { Log.e(TAG, "establish() returned null even after prepare — retrying in 2 s")
                     Handler(Looper.getMainLooper()).postDelayed({ startVpn() }, 2_000L); return }

        vpnControlled = true
        running = true
        statePrefs().edit().putBoolean("vpn_set_up", true).apply()
        Thread(::dnsLoop, "keel-dns").start()
        Log.i(TAG, "VPN started")
    }

    private fun stopVpn() {
        vpnControlled = false
        cancelWatchdog()
        running = false
        try { vpnFd?.close() } catch (_: Exception) {}
        vpnFd = null
        stopSelf()
    }

    // ── DNS proxy loop ────────────────────────────────────────────────────────
    //
    // Every DNS query arrives as a raw IPv4/UDP packet. We proxy it to
    // Cloudflare for Families. Non-DNS packets (Twitter/Telegram TCP in payment
    // mode) land here via the extra IP routes and are simply dropped.

    private fun dnsLoop() {
        val fd = vpnFd ?: return
        val inp = FileInputStream(fd.fileDescriptor)
        val out = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(MTU)

        while (running) {
            val n = try { inp.read(buf) } catch (_: Exception) { break }
            if (n < 28) continue

            if (routedOff && isTcpV4(buf, n)) {
                buildTcpRst(buf)?.let { rst -> synchronized(out) { try { out.write(rst) } catch (_: Exception) {} } }
                continue
            }
            if (!isUdpDnsPacket(buf, n)) continue

            val ipHdrLen = (buf[0].toInt() and 0x0F) * 4
            val srcPort  = u16(buf, ipHdrLen)
            val dnsStart = ipHdrLen + 8
            val dnsLen   = n - dnsStart
            if (dnsLen <= 0) continue

            val query = buf.copyOfRange(dnsStart, dnsStart + dnsLen)

            executor.execute {
                try {
                    val response = forwardDns(query) ?: return@execute
                    val packet = buildUdpPacket(
                        srcIp   = FAKE_DNS, dstIp   = VPN_ADDR,
                        srcPort = DNS_PORT, dstPort = srcPort,
                        payload = response
                    )
                    synchronized(out) { out.write(packet) }
                } catch (e: Exception) {
                    Log.w(TAG, "DNS forward failed: ${e.message}")
                }
            }
        }
        Log.d(TAG, "DNS loop exited")
    }

    private fun forwardDns(query: ByteArray): ByteArray? {
        val host = extractHostname(query)
        // Always block known porn domains at DNS level regardless of accessibility state
        if (host != null && BlockingRules.isDomainAlwaysBlocked(host)) {
            return buildNxDomain(query)
        }
        if (!isKeeEnabled()) {
            if (host != null && BlockingRules.isBlockedWhenDisabled(host)) {
                return buildNxDomain(query)
            }
        }
        val resp = queryUpstream(query)
        if (resp != null && host != null && BlockingRules.isBlockedWhenDisabled(host)) recordAnswerIps(resp)
        return resp
    }

    private fun queryUpstream(query: ByteArray): ByteArray? {
        for (upstream in listOf(UPSTREAM_PRIMARY, UPSTREAM_BACKUP)) {
            try {
                val sock = DatagramSocket()
                protect(sock)
                sock.soTimeout = 5_000
                sock.send(DatagramPacket(query, query.size, upstream, DNS_PORT))
                val respBuf = ByteArray(MTU)
                val resp    = DatagramPacket(respBuf, respBuf.size)
                sock.receive(resp)
                sock.close()
                return respBuf.copyOf(resp.length)
            } catch (_: Exception) { /* try backup */ }
        }
        return null
    }

    // ── Social IP tracking (cuts already-open connections when accessibility goes off) ──

    private fun seedSocialIps() {
        for (h in SEED_HOSTS) for (qType in listOf(1, 28)) {   // A and AAAA
            val q = ByteBuffer.allocate(512)
            q.putShort(((h.hashCode() + qType) and 0xFFFF).toShort()); q.putShort(0x0100); q.putShort(1)
            q.putShort(0); q.putShort(0); q.putShort(0)
            h.split(".").forEach { q.put(it.length.toByte()); q.put(it.toByteArray(Charsets.US_ASCII)) }
            q.put(0); q.putShort(qType.toShort()); q.putShort(1)
            queryUpstream(q.array().copyOf(q.position()))?.let { recordAnswerIps(it) }
        }
    }

    private fun recordAnswerIps(resp: ByteArray) {
        try {
            val qd = u16(resp, 4); val an = u16(resp, 6)
            var pos = 12
            repeat(qd) { pos = skipName(resp, pos) + 4 }
            var changed = false
            repeat(an) {
                pos = skipName(resp, pos)
                val type = u16(resp, pos); val rdLen = u16(resp, pos + 8); pos += 10
                if (type == 1 && rdLen == 4 && socialIps.size < MAX_SOCIAL_IPS) {
                    val ip = (0..3).joinToString(".") { (resp[pos + it].toInt() and 0xFF).toString() }
                    if (socialIps.add(ip)) changed = true
                } else if (type == 28 && rdLen == 16 && socialIps.size < MAX_SOCIAL_IPS) {
                    val ip = InetAddress.getByAddress(resp.copyOfRange(pos, pos + 16)).hostAddress
                    if (ip != null && socialIps.add(ip)) changed = true
                }
                pos += rdLen
            }
            if (changed) getSharedPreferences(IP_PREFS, MODE_PRIVATE).edit()
                .putStringSet("ips", HashSet(socialIps)).apply()
        } catch (_: Exception) {}
    }

    private fun skipName(b: ByteArray, start: Int): Int {
        var p = start
        while (true) {
            val l = b[p].toInt() and 0xFF
            if (l == 0) return p + 1
            if (l and 0xC0 == 0xC0) return p + 2
            p += l + 1
        }
    }

    private fun isTcpV4(buf: ByteArray, len: Int) =
        len >= 40 && ((buf[0].toInt() shr 4) and 0xF) == 4 && (buf[9].toInt() and 0xFF) == 6

    // Reply to an app's TCP packet with RST so the connection dies immediately instead of hanging
    private fun buildTcpRst(buf: ByteArray): ByteArray? {
        val ihl   = (buf[0].toInt() and 0x0F) * 4
        val flags = buf[ihl + 13].toInt() and 0xFF
        if (flags and 0x04 != 0) return null
        val seq = u32(buf, ihl + 4); val ack = u32(buf, ihl + 8)
        val dataOff = ((buf[ihl + 12].toInt() shr 4) and 0xF) * 4
        var segLen = u16(buf, 2) - ihl - dataOff
        if (flags and 0x02 != 0) segLen++
        if (flags and 0x01 != 0) segLen++

        val b = ByteBuffer.allocate(40)
        b.put(0x45.toByte()); b.put(0); b.putShort(40); b.putShort(0); b.putShort(0x4000.toShort())
        b.put(64); b.put(6); b.putShort(0)
        b.put(buf, 16, 4); b.put(buf, 12, 4)
        b.put(buf, ihl + 2, 2); b.put(buf, ihl, 2)
        b.putInt(if (flags and 0x10 != 0) ack.toInt() else 0)
        b.putInt((seq + segLen).toInt())
        b.put((5 shl 4).toByte()); b.put(0x14.toByte())
        b.putShort(0); b.putShort(0); b.putShort(0)
        val a = b.array()
        ByteBuffer.wrap(a).putShort(10, ipChecksum(a, 0, 20).toShort())
        val ph = ByteArray(32)
        System.arraycopy(a, 12, ph, 0, 8); ph[9] = 6; ph[11] = 20
        System.arraycopy(a, 20, ph, 12, 20)
        ByteBuffer.wrap(a).putShort(36, ipChecksum(ph, 0, ph.size).toShort())
        return a
    }

    private fun u32(buf: ByteArray, off: Int): Long =
        ((u16(buf, off).toLong() shl 16) or u16(buf, off + 2).toLong()) and 0xFFFFFFFFL

    private fun isKeeEnabled(): Boolean {
        val services = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return services.contains(packageName, ignoreCase = true)
    }

    private fun extractHostname(query: ByteArray) = BlockingRules.extractHostname(query)

    private fun buildNxDomain(query: ByteArray): ByteArray {
        val resp = ByteArray(minOf(query.size, 512))
        query.copyInto(resp, 0, 0, minOf(query.size, 512))
        resp[2] = (0x81).toByte()
        resp[3] = (0x83).toByte()
        resp[6] = 0; resp[7] = 0
        resp[8] = 0; resp[9] = 0
        resp[10] = 0; resp[11] = 0
        return resp
    }

    // ── Packet helpers ────────────────────────────────────────────────────────

    private fun isUdpDnsPacket(buf: ByteArray, len: Int): Boolean {
        if (len < 28) return false
        val version  = (buf[0].toInt() shr 4) and 0xF
        val proto    = buf[9].toInt() and 0xFF
        val ipHdrLen = (buf[0].toInt() and 0x0F) * 4
        val dstPort  = u16(buf, ipHdrLen + 2)
        return version == 4 && proto == 17 && dstPort == DNS_PORT
    }

    private fun u16(buf: ByteArray, off: Int) =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun buildUdpPacket(
        srcIp: String, dstIp: String,
        srcPort: Int, dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val total = 20 + 8 + payload.size
        val b = ByteBuffer.allocate(total)
        fun writeIp(ip: String) = ip.split(".").forEach { b.put(it.toInt().toByte()) }

        b.put(0x45.toByte()); b.put(0)
        b.putShort(total.toShort())
        b.putShort(0); b.putShort(0x4000.toShort())
        b.put(64); b.put(17); b.putShort(0)
        writeIp(srcIp); writeIp(dstIp)

        val arr = b.array()
        b.putShort(10, ipChecksum(arr, 0, 20).toShort())

        b.putShort(srcPort.toShort())
        b.putShort(dstPort.toShort())
        b.putShort((8 + payload.size).toShort())
        b.putShort(0)

        b.put(payload)
        return arr
    }

    private fun ipChecksum(buf: ByteArray, off: Int, len: Int): Int {
        var s = 0
        for (i in off until off + len step 2)
            s += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
        while (s shr 16 != 0) s = (s and 0xFFFF) + (s shr 16)
        return s.inv() and 0xFFFF
    }
}
