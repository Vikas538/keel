package com.keel.service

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
        private const val DNS_PORT    = 53
        private const val MTU         = 32767

        private val UPSTREAM_PRIMARY  = InetAddress.getByName("1.1.1.3")
        private val UPSTREAM_BACKUP   = InetAddress.getByName("1.0.0.3")

        const val ACTION_START = "com.keel.vpn.START"
        const val ACTION_STOP  = "com.keel.vpn.STOP"
        private const val WATCHDOG_INTERVAL_MS = 45_000L

        // DNS-level block when Keel is off
        val BLOCKED_WHEN_DISABLED = setOf(
            "twitter.com", "x.com", "t.co", "twimg.com", "abs.twimg.com",
            "reddit.com", "redd.it", "redditmedia.com", "redditstatic.com", "reddit.map.fastly.net",
            "telegram.org", "t.me", "telegram.me", "telegra.ph",
        )

        // Payment apps bypass the VPN entirely so they can reach their servers.
        private val PAYMENT_APP_PACKAGES = listOf(
            "net.one97.paytm",
            "com.phonepe.app",
            "in.org.npci.upiapp",
            "com.google.android.apps.nbu.paisa.user",
            "com.dreamplug.androidapp",
        )
    }

    private var vpnFd: ParcelFileDescriptor? = null
    @Volatile private var running     = false
    @Volatile private var paymentMode = false
    private val executor = Executors.newCachedThreadPool()

    // Reacts immediately when accessibility services setting changes.
    private val accessibilityObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            val correct = !isKeeEnabled()
            Log.i(TAG, "Accessibility changed → paymentMode should be $correct (now $paymentMode)")
            if (paymentMode != correct) executor.execute { paymentMode = correct; switchVpnMode() }
        }
    }

    // Called by Android when another VPN takes over (e.g. user's commercial VPN
    // auto-reconnects). We immediately re-establish so Keel stays in control.
    override fun onRevoke() {
        Log.w(TAG, "VPN revoked by another app — reclaiming")
        vpnControlled = false
        vpnFd = null
        running = false
        Thread.sleep(300L)
        startVpn()
        scheduleWatchdog()
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopVpn(); return START_NOT_STICKY }

        contentResolver.registerContentObserver(
            android.provider.Settings.Secure.getUriFor(
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ),
            false, accessibilityObserver
        )

        val correct = !isKeeEnabled()
        when {
            vpnFd == null          -> { paymentMode = correct; startVpn() }
            paymentMode != correct -> executor.execute { paymentMode = correct; switchVpnMode() }
        }

        scheduleWatchdog()
        return START_STICKY
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(accessibilityObserver)
        stopVpn()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ── Mode switch ────────────────────────────────────────────────────────────

    private fun switchVpnMode() {
        running = false
        try { vpnFd?.close() } catch (_: Exception) {}
        vpnFd = null
        Thread.sleep(80L)   // let dnsLoop's blocked read() unblock via IOException
        startVpn()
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
        val builder = Builder()
            .setSession("Keel")
            .addAddress(VPN_ADDR, 32)
            .addDnsServer(FAKE_DNS)
            .setMtu(MTU)

        if (paymentMode) {
            // Route ALL traffic through TUN. dnsLoop drops non-DNS packets, so
            // X, Reddit, Telegram, Chrome, Brave — everything — is blocked.
            // Payment apps are excluded from VPN so they reach their servers.
            builder.addRoute("0.0.0.0", 0)
            for (pkg in PAYMENT_APP_PACKAGES) {
                try { builder.addDisallowedApplication(pkg) }
                catch (e: Exception) { Log.w(TAG, "addDisallowedApplication $pkg: $e") }
            }
            Log.i(TAG, "VPN payment mode: all traffic blocked except payment apps")
        } else {
            builder.addRoute(FAKE_DNS, 32)
        }

        vpnFd = builder.establish()
            ?: run { Log.e(TAG, "establish() returned null"); return }

        vpnControlled = true
        running = true
        Thread(::dnsLoop, "keel-dns").start()
        Log.i(TAG, "VPN started paymentMode=$paymentMode")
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

            if (!isUdpDnsPacket(buf, n)) continue   // drop — includes Twitter/Telegram TCP in payment mode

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
        if (!isKeeEnabled()) {
            val host = extractHostname(query)
            if (host != null && BLOCKED_WHEN_DISABLED.any { host == it || host.endsWith(".$it") }) {
                return buildNxDomain(query)
            }
        }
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

    private fun isKeeEnabled(): Boolean {
        val services = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return services.contains(packageName, ignoreCase = true)
    }

    private fun extractHostname(query: ByteArray): String? {
        if (query.size < 13) return null
        val sb = StringBuilder()
        var pos = 12
        while (pos < query.size) {
            val len = query[pos++].toInt() and 0xFF
            if (len == 0) break
            if (pos + len > query.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(query, pos, len, Charsets.US_ASCII))
            pos += len
        }
        return sb.toString().lowercase()
    }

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
