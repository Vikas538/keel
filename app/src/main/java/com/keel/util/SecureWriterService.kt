package com.keel.util

import com.keel.ISecureWriter

// Runs as ADB shell user via Shizuku — can execute the `settings` binary
class SecureWriterService : ISecureWriter.Stub() {
    override fun writeSecureSetting(key: String, value: String) {
        Runtime.getRuntime()
            .exec(arrayOf("settings", "put", "secure", key, value))
            .waitFor()
    }
}
