package com.keel

import com.keel.blocking.LockdownPolicy
import com.keel.blocking.LockdownPolicy.PAYMENT_WINDOW_MS
import com.keel.blocking.LockdownPolicy.REASON_NOT_PAYMENT
import com.keel.blocking.LockdownPolicy.REASON_TIME_UP
import com.keel.blocking.LockdownPolicy.REASON_VPN_OFF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LockdownPolicyTest {

    private val launcher = setOf("com.android.launcher")
    private val t0 = 1_000_000L

    private fun r(
        a11yOff: Boolean = true, elapsed: Long = 10_000L, vpnMissing: Boolean = false,
        fg: String?, hiddenFor: Long = 0L, hiddenAllow: Set<String> = emptySet(),
    ) = LockdownPolicy.reason(
        now = t0 + elapsed, a11yOff = a11yOff, offSinceMs = t0, vpnPermissionMissing = vpnMissing,
        fg = fg, launcherPkgs = launcher,
        hiddenUntil = if (hiddenFor > 0) t0 + elapsed + hiddenFor else 0L, hiddenAllow = hiddenAllow,
    )

    @Test fun protectionOn_neverBlocks() {
        assertNull(r(a11yOff = false, fg = "com.android.settings"))
        assertNull(r(a11yOff = false, elapsed = 10 * PAYMENT_WINDOW_MS, fg = "com.twitter.android"))
    }

    @Test fun paymentWindow_paymentAppsAndHomeAllowed() {
        assertNull(r(fg = "net.one97.paytm"))
        assertNull(r(fg = "com.phonepe.app"))
        assertNull(r(fg = "com.google.android.apps.nbu.paisa.user"))
        assertNull(r(fg = "com.android.launcher"))
        assertNull(r(fg = "com.android.systemui"))
        assertNull(r(fg = null))
    }

    @Test fun paymentWindow_settingsBlockedInstantly() {
        assertEquals(REASON_NOT_PAYMENT, r(elapsed = 1_000L, fg = "com.android.settings"))
        assertEquals(REASON_NOT_PAYMENT, r(elapsed = 1_000L, fg = "com.oplus.wirelesssettings"))
    }

    @Test fun paymentWindow_otherAppsBlocked() {
        assertEquals(REASON_NOT_PAYMENT, r(fg = "com.twitter.android"))
        assertEquals(REASON_NOT_PAYMENT, r(fg = "com.reddit.frontpage"))
        assertEquals(REASON_NOT_PAYMENT, r(fg = "com.android.chrome"))
        assertEquals(REASON_NOT_PAYMENT, r(fg = "org.mozilla.firefox"))
    }

    @Test fun afterWindow_blocksEvenPaymentAppsAndHome() {
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = "net.one97.paytm"))
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS + 1, fg = "com.android.launcher"))
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = null))
    }

    @Test fun phoneCallsAlwaysAllowed() {
        assertNull(r(elapsed = 5 * PAYMENT_WINDOW_MS, fg = "com.android.incallui"))
        assertNull(r(vpnMissing = true, fg = "com.google.android.dialer"))
        assertNull(r(fg = "com.oplus.dialer"))
    }

    @Test fun vpnRemoved_blocksImmediatelyEvenWithProtectionOn() {
        assertEquals(REASON_VPN_OFF, r(a11yOff = false, vpnMissing = true, fg = "com.android.launcher"))
        assertEquals(REASON_VPN_OFF, r(vpnMissing = true, fg = "net.one97.paytm"))
        assertEquals(REASON_VPN_OFF, r(vpnMissing = true, fg = "com.android.settings"))
    }

    @Test fun vpnRemoved_consentDialogStaysReachable() {
        assertNull(r(vpnMissing = true, fg = "com.keel"))
        assertNull(r(vpnMissing = true, fg = "com.android.vpndialogs"))
        assertNull(r(vpnMissing = true, fg = "com.oplus.wirelesssettings"))
    }

    @Test fun turnOnProtectionButton_onlyLetsSettingsThroughBriefly() {
        val allow = setOf("com.android.settings")
        assertNull(r(elapsed = PAYMENT_WINDOW_MS, fg = "com.android.settings", hiddenFor = 30_000, hiddenAllow = allow))
        // Hiding doesn't open a path to other apps
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = "com.twitter.android", hiddenFor = 30_000, hiddenAllow = allow))
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = "com.oplus.wirelesssettings", hiddenFor = 30_000, hiddenAllow = allow))
        // Once the hide expires it's back
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = "com.android.settings"))
    }
}
