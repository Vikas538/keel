package com.keel.blocking

/** Decides when the full-screen lockdown must cover the screen while Keel's accessibility is off. */
object LockdownPolicy {

    const val PAYMENT_WINDOW_MS = 120_000L

    const val REASON_VPN_OFF   = "Keel's VPN is off. Turn it back on to use your phone."
    const val REASON_TIME_UP   = "Payment time is over. Turn Keel protection back on to use your phone."
    const val REASON_NOT_PAYMENT = "While Keel is paused you can only use payment apps."

    val PAYMENT_PKGS = setOf(
        "net.one97.paytm",                          // Paytm
        "com.phonepe.app",                          // PhonePe
        "com.google.android.apps.nbu.paisa.user",   // Google Pay
        "in.org.npci.upiapp",                       // BHIM
        "com.dreamplug.androidapp",                 // CRED
        "in.amazon.mShop.android.shopping",         // Amazon Pay
    )

    val PHONE_PKGS = setOf(
        "com.android.incallui", "com.google.android.dialer", "com.android.dialer",
        "com.oplus.dialer", "com.android.contacts", "com.google.android.contacts",
        "com.android.phone", "com.android.server.telecom",
    )

    val SYSTEM_PKGS = setOf("com.keel", "android", "com.android.systemui")

    val VPN_CONSENT_PKGS = setOf("com.keel", "com.android.vpndialogs", "com.oplus.wirelesssettings")

    /**
     * @param fg foreground package, or null if unknown
     * @param hiddenUntil/hiddenAllow a button on the block hid it briefly to let the user reach [hiddenAllow]
     * @return the message to show, or null when the screen should stay usable
     */
    fun reason(
        now: Long,
        a11yOff: Boolean,
        offSinceMs: Long,
        vpnPermissionMissing: Boolean,
        fg: String?,
        launcherPkgs: Set<String>,
        hiddenUntil: Long = 0L,
        hiddenAllow: Set<String> = emptySet(),
    ): String? {
        val harmless = fg == null || fg in SYSTEM_PKGS || fg in launcherPkgs || fg in PHONE_PKGS
        if (now < hiddenUntil && (harmless || fg in hiddenAllow)) return null

        if (vpnPermissionMissing) {
            // The Keel app / consent dialog must stay reachable to re-grant the VPN
            if (fg in VPN_CONSENT_PKGS || fg in PHONE_PKGS) return null
            return REASON_VPN_OFF
        }
        if (!a11yOff) return null
        if (now - offSinceMs >= PAYMENT_WINDOW_MS) return if (fg in PHONE_PKGS) null else REASON_TIME_UP
        if (harmless || fg in PAYMENT_PKGS) return null
        return REASON_NOT_PAYMENT
    }
}
