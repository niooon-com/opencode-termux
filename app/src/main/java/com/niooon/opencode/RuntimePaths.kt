package com.niooon.opencode

import android.content.Context
import java.io.File

class RuntimePaths(context: Context) {
    private val appContext = context.applicationContext

    val filesDir: File = appContext.filesDir
    val cacheDir: File = appContext.cacheDir
    val noBackupDir: File = appContext.noBackupFilesDir
    val nativeLibDir: File = File(appContext.applicationInfo.nativeLibraryDir)

    val prootBinary: File = File(nativeLibDir, "libproot.so")
    val prootLoader: File = File(nativeLibDir, "libproot-loader.so")
    val prootLoader32: File = File(nativeLibDir, "libproot-loader32.so")

    val rootfsDir: File = File(filesDir, "ubuntu-rootfs")
    val prootTmpDir: File = File(filesDir, "proot-tmp")
    val scriptsDir: File = File(filesDir, "runtime-scripts")
    val workspaceDir: File = File(rootfsDir, "root/workspace")
    val rootfsReadyStamp: File = File(rootfsDir, "opt/.ubuntu_rootfs_ready")
    val legacyBootstrapStamp: File = File(rootfsDir, "opt/.opencode_bootstrap_v1")
    val bootstrapStamp: File = File(rootfsDir, "opt/.opencode_bootstrap_v2")
    val componentsStampDir: File = File(rootfsDir, "opt/.opencode_components")
    val authSecretFile: File = File(noBackupDir, ".opencode_auth")
    val rootfsArchiveFile: File = File(cacheDir, "ubuntu-base-arm64.tar.gz.part")

    val setupScriptFile: File = File(scriptsDir, "runtime-setup.sh")
    val startServerScriptFile: File = File(scriptsDir, "start-opencode.sh")
    val localProxyScriptFile: File = File(scriptsDir, "local-proxy.mjs")
    val componentsManifestFile: File = File(scriptsDir, "components.manifest")

    fun ensureBaseDirs() {
        rootfsDir.mkdirs()
        prootTmpDir.mkdirs()
        scriptsDir.mkdirs()
        workspaceDir.mkdirs()
        componentsStampDir.mkdirs()
        noBackupDir.mkdirs()
        cacheDir.mkdirs()
    }

    fun hasNativeProot(): Boolean {
        return prootBinary.exists() && prootBinary.canExecute() && prootLoader.exists()
    }

    companion object {
        const val OPENCODE_HOST = "127.0.0.1"
        const val OPENCODE_PORT = 4096
        const val PROXY_PORT = 3000
        const val OPENCODE_URL = "http://$OPENCODE_HOST:$PROXY_PORT/"
        const val OPENCODE_HEALTH_URL = "http://$OPENCODE_HOST:$PROXY_PORT/api/info"
        const val OPENCODE_USERNAME = "opencode"
        const val BOOTSTRAP_VERSION = "2"
    }
}
