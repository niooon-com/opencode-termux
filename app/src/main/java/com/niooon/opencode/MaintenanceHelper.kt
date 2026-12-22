package com.niooon.opencode

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.system.Os
import java.io.File
import java.util.Locale

object MaintenanceHelper {

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Throwable) {
            false
        }
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val candidates = listOf(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return
            } catch (_: Throwable) {
                // Try fallback settings screen
            }
        }
    }

    /**
     * Deletes safe temporary caches only (apt .deb cache, npm HTTP cache, and stale temp files).
     * Never touches /root/workspace, /root/.config, /root/.local/share/opencode, or installed tools.
     */
    fun clearSafeCaches(paths: RuntimePaths, preserveRootfsPartial: Boolean): Long {
        var freedBytes = 0L
        val aptArchives = File(paths.rootfsDir, "var/cache/apt/archives")
        freedBytes += deleteChildrenSafely(aptArchives, keepNames = setOf("lock", "partial"))
        freedBytes += deleteChildrenSafely(File(aptArchives, "partial"))
        freedBytes += deleteChildrenSafely(File(paths.rootfsDir, "root/.npm/_cacache"))
        freedBytes += deleteChildrenSafely(
            paths.cacheDir,
            keepNames = if (preserveRootfsPartial) {
                setOf(paths.rootfsArchiveFile.name, "${paths.rootfsArchiveFile.name}.meta")
            } else {
                emptySet()
            }
        )
        return freedBytes
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun deleteChildrenSafely(dir: File, keepNames: Set<String> = emptySet()): Long {
        if (!dir.exists() || !dir.isDirectory || isSymlink(dir)) return 0L
        val baseCanonical = runCatching { dir.canonicalFile.toPath() }.getOrNull() ?: return 0L
        val children = dir.listFiles() ?: return 0L
        var freed = 0L
        for (child in children) {
            if (child.name in keepNames) continue
            val childCanonical = runCatching { child.canonicalFile.toPath() }.getOrNull() ?: continue
            // Never traverse or delete outside the target cache directory.
            if (!childCanonical.startsWith(baseCanonical)) continue
            freed += deleteTreeNoFollow(child)
        }
        return freed
    }

    private fun deleteTreeNoFollow(file: File): Long {
        if (isSymlink(file)) {
            val ok = runCatching { file.delete() }.getOrDefault(false)
            return if (ok) 0L else 0L
        }
        var freed = 0L
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                freed += deleteTreeNoFollow(child)
            }
            runCatching { file.delete() }
        } else {
            val size = runCatching { file.length() }.getOrDefault(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                freed += size
            }
        }
        return freed
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            val stat = Os.lstat(file.absolutePath)
            (stat.st_mode and 0xF000) == 0xA000
        } catch (_: Throwable) {
            false
        }
    }
}
