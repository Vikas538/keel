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
        fg: String?, hiddenFor: Long = 0L, hiddenAllow: Set<String> = emptySet(), fgClass: String? = null,
    ) = LockdownPolicy.reason(
        now = t0 + elapsed, a11yOff = a11yOff, offSinceMs = t0, vpnPermissionMissing = vpnMissing,
        fg = fg, launcherPkgs = launcher,
        hiddenUntil = if (hiddenFor > 0) t0 + elapsed + hiddenFor else 0L, hiddenAllow = hiddenAllow, fgClass = fgClass,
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
        val a11yPage = "com.android.settings.Settings\$AccessibilityDetailsSettingsActivity"
        assertNull(r(elapsed = PAYMENT_WINDOW_MS, fg = "com.android.settings", fgClass = a11yPage, hiddenFor = 30_000, hiddenAllow = allow))
        // ColorOS: "Downloaded apps" and Keel's switch page are SubSettings
        assertNull(r(elapsed = PAYMENT_WINDOW_MS, fg = "com.android.settings", fgClass = "com.android.settings.SubSettings", hiddenFor = 30_000, hiddenAllow = allow))
        // Hiding doesn't open a path to other apps
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = "com.twitter.android", hiddenFor = 30_000, hiddenAllow = allow))
        assertEquals(REASON_TIME_UP, r(elapsed = PAYMENT_WINDOW_MS, fg = "com.oplus.wirelesssettings", hiddenFor = 30_000, hiddenAllow = allow))
        // Accessibility screens stay reachable even without the button, so Keel can always be turned back on
        assertNull(r(elapsed = PAYMENT_WINDOW_MS, fg = "com.android.settings", fgClass = a11yPage))
        assertNull(r(elapsed = 10_000L, fg = "com.android.settings", fgClass = "com.android.settings.SubSettings"))
    }

    @Test fun turnOnProtectionButton_appInfoAndUninstallStayBlocked() {
        val allow = setOf("com.android.settings")
        for (elapsed in listOf(10_000L, PAYMENT_WINDOW_MS)) {
            val expected = if (elapsed < PAYMENT_WINDOW_MS) REASON_NOT_PAYMENT else REASON_TIME_UP
            for (cls in listOf(
                "com.android.settings.applications.InstalledAppDetails",
                "com.android.settings.applications.InstalledAppDetailsTop",
                "com.android.settings.DeviceAdminAdd",
                "com.oplus.settings.feature.homepage.OplusSettingsHomepageActivity",
                null,
            )) assertEquals(cls, expected, r(elapsed = elapsed, fg = "com.android.settings", fgClass = cls, hiddenFor = 30_000, hiddenAllow = allow))
            assertEquals(expected, r(elapsed = elapsed, fg = "com.google.android.packageinstaller",
                fgClass = "com.android.packageinstaller.UninstallerActivity", hiddenFor = 30_000, hiddenAllow = allow))
        }
    }

    @Test fun settingsIsNeverTreatedAsHome_evenThoughItHasFallbackHome() {
        val launchers = setOf("com.android.launcher", "com.android.settings")
        fun rr(elapsed: Long, cls: String) = LockdownPolicy.reason(
            now = t0 + elapsed, a11yOff = true, offSinceMs = t0, vpnPermissionMissing = false,
            fg = "com.android.settings", launcherPkgs = launchers, fgClass = cls)
        assertEquals(REASON_NOT_PAYMENT, rr(10_000L, "com.android.settings.applications.InstalledAppDetailsTop"))
        assertEquals(REASON_NOT_PAYMENT, rr(10_000L, "com.oplus.settings.feature.security.OplusDeviceAdminAdd"))
        assertEquals(REASON_TIME_UP, rr(PAYMENT_WINDOW_MS, "com.android.settings.applications.InstalledAppDetailsTop"))
        // The real launcher is still fine during the payment window
        assertNull(LockdownPolicy.reason(now = t0 + 10_000L, a11yOff = true, offSinceMs = t0,
            vpnPermissionMissing = false, fg = "com.android.launcher", launcherPkgs = launchers))
    }
}
