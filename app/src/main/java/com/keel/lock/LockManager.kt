package com.keel.lock

import android.content.Context
import android.content.SharedPreferences

object LockManager {

    private const val PREFS = "keel_lock"

    const val DUMMY_PASSWORD  = "0000"
    const val STRIKES_TO_LOCK = 3

    fun setSettingsBypass(ctx: Context) =
        prefs(ctx).edit().putLong("settings_bypass_until", System.currentTimeMillis() + 120_000L).apply()

    fun clearSettingsBypass(ctx: Context) =
        prefs(ctx).edit().putLong("settings_bypass_until", 0L).apply()

    /** Notifications + full-screen intents let Keel open its password screen over the lock screen. */
    fun canShowGate(ctx: Context): Boolean {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return false
        return android.os.Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()
    }

    fun markDisableAttempt(ctx: Context) =
        prefs(ctx).edit().putLong("disable_attempt_until", System.currentTimeMillis() + 60_000L).apply()

    fun isDisableAttemptActive(ctx: Context): Boolean =
        System.currentTimeMillis() < prefs(ctx).getLong("disable_attempt_until", 0L)

    /** Short window where Keel's own battery-setup button may open Keel's App info. */
    fun setAppInfoPass(ctx: Context) =
        prefs(ctx).edit().putLong("app_info_pass_until", System.currentTimeMillis() + 90_000L).apply()

    fun isAppInfoPassActive(ctx: Context): Boolean =
        !ctx.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) &&
        System.currentTimeMillis() < prefs(ctx).getLong("app_info_pass_until", 0L)

    fun isSettingsBypassActive(ctx: Context): Boolean =
        System.currentTimeMillis() < prefs(ctx).getLong("settings_bypass_until", 0L)

    fun getAdminPassword(ctx: Context): String =
        prefs(ctx).getString("admin_password", DUMMY_PASSWORD) ?: DUMMY_PASSWORD

    fun setAdminPassword(ctx: Context, password: String) =
        prefs(ctx).edit().putString("admin_password", password).apply()

    fun getStreakDays(ctx: Context): Int {
        val p = prefs(ctx)
        if (!p.contains("streak_start_ms"))
            p.edit().putLong("streak_start_ms", System.currentTimeMillis()).apply()
        val start = p.getLong("streak_start_ms", System.currentTimeMillis())
        return ((System.currentTimeMillis() - start) / 86_400_000L).toInt()
    }

    fun getBestStreak(ctx: Context): Int = prefs(ctx).getInt("best_streak", 0)

    fun resetStreak(ctx: Context) {
        val p = prefs(ctx)
        val current = getStreakDays(ctx)
        p.edit()
            .putInt("best_streak", maxOf(p.getInt("best_streak", 0), current))
            .putLong("streak_start_ms", System.currentTimeMillis())
            .apply()
    }

    // 1h → 3h → 9h → 24h (cap)
    private val DURATIONS_MS = longArrayOf(
        3_600_000L,
        10_800_000L,
        32_400_000L,
        86_400_000L,
    )

    val ALL_PKGS = listOf(
        "com.brave.browser",
        "com.android.chrome",
        "com.twitter.android",
        "com.reddit.frontpage",
        "org.telegram.messenger",
    )

    fun addStrike(ctx: Context, pkg: String) {
        val p = prefs(ctx)
        if (isAppLocked(ctx, pkg)) return
        resetStreak(ctx)
        val s = p.getInt("${pkg}_strikes", 0) + 1
        if (s >= STRIKES_TO_LOCK) triggerLock(ctx, p, pkg)
        else p.edit().putInt("${pkg}_strikes", s).apply()
    }

    fun isAppLocked(ctx: Context, pkg: String): Boolean =
        System.currentTimeMillis() < prefs(ctx).getLong("${pkg}_until", 0L)

    fun lockUntilMs(ctx: Context, pkg: String): Long =
        prefs(ctx).getLong("${pkg}_until", 0L)

    fun strikeCount(ctx: Context, pkg: String): Int =
        prefs(ctx).getInt("${pkg}_strikes", 0)

    fun lockLevel(ctx: Context, pkg: String): Int =
        prefs(ctx).getInt("${pkg}_level", 0)

    fun tryUnlock(ctx: Context, pkg: String, password: String): Boolean {
        if (password != getAdminPassword(ctx)) return false
        prefs(ctx).edit()
            .putLong("${pkg}_until", 0L)
            .putInt("${pkg}_strikes", 0)
            .apply()
        return true
    }

    fun checkPassword(ctx: Context, password: String): Boolean =
        password == getAdminPassword(ctx)

    private fun triggerLock(ctx: Context, p: SharedPreferences, pkg: String) {
        val level    = p.getInt("${pkg}_level", 0)
        val duration = DURATIONS_MS[minOf(level, DURATIONS_MS.size - 1)]
        p.edit()
            .putLong("${pkg}_until", System.currentTimeMillis() + duration)
            .putInt("${pkg}_level", level + 1)
            .putInt("${pkg}_strikes", 0)
            .apply()
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
