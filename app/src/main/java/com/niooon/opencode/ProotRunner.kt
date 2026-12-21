package com.niooon.opencode

import java.io.File
import java.io.IOException

class ProotRunner(private val paths: RuntimePaths) {

    fun buildUbuntuCommand(
        innerCommand: List<String>,
        workDir: String = "/root/workspace",
        extraGuestEnv: Map<String, String> = emptyMap()
    ): ProcessBuilder {
        if (!paths.hasNativeProot()) {
            throw IOException(
                "Missing native proot binaries in ${paths.nativeLibDir.absolutePath}. " +
                    "Build with GitHub Actions or scripts/build-proot-android.sh."
            )
        }

        paths.prootTmpDir.mkdirs()

        val cmd = ArrayList<String>()
        cmd.add(paths.prootBinary.absolutePath)
        cmd.add("--link2symlink")
        cmd.add("-0")
        cmd.add("-r")
        cmd.add(paths.rootfsDir.absolutePath)
        cmd.add("-b")
        cmd.add("/dev")
        cmd.add("-b")
        cmd.add("/proc")
        cmd.add("-b")
        cmd.add("/sys")
        cmd.add("-b")
        cmd.add("/dev/urandom")
        cmd.add("-b")
        cmd.add("${paths.scriptsDir.absolutePath}:/opt/opencode-scripts")
        cmd.add("-w")
        cmd.add(workDir)

        cmd.add("/usr/bin/env")
        cmd.add("-i")
        cmd.add("HOME=/root")
        cmd.add("USER=root")
        cmd.add("LOGNAME=root")
        cmd.add("TERM=xterm-256color")
        cmd.add("LANG=C.UTF-8")
        cmd.add("LC_ALL=C.UTF-8")
        cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/opt/opencode-runtime/node_modules/.bin")
        cmd.add("XDG_CONFIG_HOME=/root/.config")
        cmd.add("XDG_DATA_HOME=/root/.local/share")
        cmd.add("XDG_CACHE_HOME=/root/.cache")
        cmd.add("XDG_STATE_HOME=/root/.local/state")
        cmd.add("DEBIAN_FRONTEND=noninteractive")
        for ((k, v) in extraGuestEnv) {
            cmd.add("$k=$v")
        }
        cmd.addAll(innerCommand)

        val pb = ProcessBuilder(cmd)
        pb.directory(paths.filesDir)
        pb.redirectErrorStream(true)

        val hostEnv = pb.environment()
        hostEnv["PROOT_TMP_DIR"] = paths.prootTmpDir.absolutePath
        hostEnv["PROOT_LOADER"] = paths.prootLoader.absolutePath
        hostEnv["PROOT_UNBUNDLE_LOADER"] = paths.prootLoader.absolutePath
        if (paths.prootLoader32.exists()) {
            hostEnv["PROOT_LOADER_32"] = paths.prootLoader32.absolutePath
        }
        // Avoid Android kernel seccomp conflicts on older/OEM devices.
        hostEnv["PROOT_NO_SECCOMP"] = "1"
        return pb
    }

    fun installBundledScript(target: File, content: String) {
        target.parentFile?.mkdirs()
        target.writeText(content.replace("\r\n", "\n"), Charsets.UTF_8)
        target.setExecutable(true, true)
    }
}
