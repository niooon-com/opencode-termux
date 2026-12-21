package com.niooon.opencode

import android.system.Os
import android.util.Base64
import java.io.File
import java.security.SecureRandom

class SecretStore(private val secretFile: File) {
    private val lock = Any()

    @Volatile
    private var cachedSecret: String? = null

    fun getOrCreateServerPassword(): String {
        cachedSecret?.let { return it }
        synchronized(lock) {
            cachedSecret?.let { return it }

            if (secretFile.exists()) {
                val existing = secretFile.readText(Charsets.UTF_8).trim()
                if (existing.length >= 24) {
                    cachedSecret = existing
                    RuntimeStateHub.setActiveServerSecret(existing)
                    return existing
                }
            }

            secretFile.parentFile?.mkdirs()
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val generated = Base64.encodeToString(
                bytes,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            secretFile.writeText(generated, Charsets.UTF_8)
            runCatching { Os.chmod(secretFile.absolutePath, 0b110_000_000) } // 0600

            cachedSecret = generated
            RuntimeStateHub.setActiveServerSecret(generated)
            return generated
        }
    }

    fun buildBasicAuthHeader(): String {
        val creds = "${RuntimePaths.OPENCODE_USERNAME}:${getOrCreateServerPassword()}"
        val encoded = Base64.encodeToString(creds.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $encoded"
    }
}
