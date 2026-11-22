package com.keel.util

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.provider.Settings
import com.keel.ISecureWriter
import com.keel.service.KeeService
import rikka.shizuku.Shizuku
import rikka.shizuku.Shizuku.UserServiceArgs

object A11yToggle {

    private const val PREFS     = "keel_lock"
    private const val KEY_SAVED = "saved_a11y_services"
    const val REQ_CODE          = 1001

    fun isAvailable(): Boolean = try { Shizuku.pingBinder() } catch (_: Exception) { false }

    fun isGranted(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) { false }

    fun requestPermission() = try { Shizuku.requestPermission(REQ_CODE) } catch (_: Exception) {}

    fun saveCurrentServices(context: Context) {
        val current = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SAVED, current).apply()
    }

    fun enable(context: Context, onDone: (Boolean) -> Unit) {
        if (!isGranted()) { onDone(false); return }
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SAVED, null) ?: serviceId(context)

        val args = UserServiceArgs(
            ComponentName(context, SecureWriterService::class.java)
        ).processNameSuffix("secure_writer").daemon(false).debuggable(false)

        Shizuku.bindUserService(args, object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                try {
                    val writer = ISecureWriter.Stub.asInterface(binder)
                    writer.writeSecureSetting(
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, saved
                    )
                    writer.writeSecureSetting("accessibility_enabled", "1")
                    onDone(true)
                } catch (_: Exception) {
                    onDone(false)
                } finally {
                    try { Shizuku.unbindUserService(args, this, true) } catch (_: Exception) {}
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {}
        })
    }

    private fun serviceId(context: Context) =
        "${context.packageName}/${KeeService::class.java.canonicalName}"
}
