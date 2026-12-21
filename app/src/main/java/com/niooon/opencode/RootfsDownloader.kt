package com.niooon.opencode

import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

object RootfsDownloader {
    private const val RELEASE_BASE_URL =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
    private const val SHA256SUMS_URL = "${RELEASE_BASE_URL}SHA256SUMS"
    private val ARM64_TARBALL_REGEX =
        Regex("""^([0-9a-fA-F]{64})\s+\*?(ubuntu-base-24\.04(?:\.\d+)?-base-arm64\.tar\.gz)$""")

    data class ReleaseAsset(val fileName: String, val sha256: String, val url: String)

    fun fetchLatestArm64Asset(): ReleaseAsset {
        val body = openHttpsGet(SHA256SUMS_URL).use { wrapper ->
            val conn = wrapper.conn
            if (conn.responseCode !in 200..299) {
                throw IOException("Failed to fetch Ubuntu SHA256SUMS (HTTP ${conn.responseCode})")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        }

        val matches = body.lineSequence()
            .mapNotNull { line ->
                val m = ARM64_TARBALL_REGEX.matchEntire(line.trim()) ?: return@mapNotNull null
                val hash = m.groupValues[1].lowercase()
                val fileName = m.groupValues[2]
                ReleaseAsset(fileName, hash, RELEASE_BASE_URL + fileName)
            }
            .toList()

        return matches.lastOrNull()
            ?: throw IOException("Could not find ubuntu-base-24.04 arm64 tarball in SHA256SUMS")
    }

    fun downloadAndVerify(
        asset: ReleaseAsset,
        destFile: File,
        onProgress: (percent: Int, downloadedMb: Long, totalMb: Long) -> Unit
    ) {
        destFile.parentFile?.mkdirs()
        if (destFile.exists()) {
            destFile.delete()
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = -1L
        var downloaded = 0L

        openHttpsGet(asset.url).use { wrapper ->
            val conn = wrapper.conn
            if (conn.responseCode !in 200..299) {
                throw IOException("Ubuntu download failed (HTTP ${conn.responseCode})")
            }
            totalBytes = conn.contentLengthLong
            val buffer = ByteArray(64 * 1024)
            var lastReportedPct = -1

            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        val pct = if (totalBytes > 0) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        if (pct != lastReportedPct) {
                            lastReportedPct = pct
                            onProgress(
                                pct,
                                downloaded / (1024L * 1024L),
                                if (totalBytes > 0) totalBytes / (1024L * 1024L) else -1L
                            )
                        }
                    }
                }
            }
        }

        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha256.equals(asset.sha256, ignoreCase = true)) {
            destFile.delete()
            throw SecurityException(
                "Ubuntu rootfs SHA-256 verification failed (expected ${asset.sha256.take(12)}..., got ${actualSha256.take(12)}...)"
            )
        }
    }

    fun extractTarGzSafely(
        archiveFile: File,
        targetDir: File,
        onProgress: (percent: Int, entryCount: Int) -> Unit
    ) {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Failed to create rootfs directory")
        }
        val baseCanonical = targetDir.canonicalFile

        val deferredModes = ArrayList<Pair<File, Int>>()
        var entryCount = 0
        var lastPct = -1
        val totalArchiveBytes = archiveFile.length().coerceAtLeast(1L)

        CountingInputStream(FileInputStream(archiveFile)).use { countingIn ->
            GzipCompressorInputStream(BufferedInputStream(countingIn, 64 * 1024)).use { gzIn ->
                TarArchiveInputStream(gzIn).use { tarIn ->
                    var entry: TarArchiveEntry? = tarIn.nextEntry
                    val buffer = ByteArray(32 * 1024)

                    val basePath = baseCanonical.toPath().normalize()
                    while (entry != null) {
                        val rawName = normalizeArchiveEntryPath(entry.name)
                        if (rawName.isNotEmpty()) {
                            val resolvedPath = basePath.resolve(rawName).normalize()
                            if (!resolvedPath.startsWith(basePath)) {
                                throw SecurityException("Blocked archive path traversal entry: ${entry.name}")
                            }
                            val outFile = resolvedPath.toFile()

                            when {
                                entry.isDirectory -> {
                                    outFile.mkdirs()
                                    deferredModes.add(outFile to (entry.mode and 0b111_111_111_111))
                                }

                                entry.isSymbolicLink -> {
                                    outFile.parentFile?.mkdirs()
                                    if (outFile.exists() || isSymlink(outFile)) {
                                        outFile.delete()
                                    }
                                    Os.symlink(entry.linkName, outFile.absolutePath)
                                }

                                entry.isLink -> {
                                    outFile.parentFile?.mkdirs()
                                    val cleanLink = normalizeArchiveEntryPath(entry.linkName)
                                    val linkPath = basePath.resolve(cleanLink).normalize()
                                    if (!linkPath.startsWith(basePath)) {
                                        throw SecurityException("Blocked hardlink traversal entry: ${entry.linkName}")
                                    }
                                    val linkSource = linkPath.toFile()
                                    if (outFile.exists()) outFile.delete()
                                    try {
                                        Os.link(linkSource.path, outFile.absolutePath)
                                    } catch (_: Throwable) {
                                        if (linkSource.exists()) {
                                            linkSource.copyTo(outFile, overwrite = true)
                                        }
                                    }
                                }

                                entry.isFile -> {
                                    outFile.parentFile?.mkdirs()
                                    if (outFile.exists() || isSymlink(outFile)) {
                                        outFile.delete()
                                    }
                                    FileOutputStream(outFile).use { out ->
                                        while (true) {
                                            val read = tarIn.read(buffer)
                                            if (read <= 0) break
                                            out.write(buffer, 0, read)
                                        }
                                    }
                                    val mode = entry.mode and 0b111_111_111_111
                                    runCatching { Os.chmod(outFile.absolutePath, mode) }
                                }

                                else -> {
                                    // Skip device nodes, FIFOs, and sockets; proot binds /dev, /proc, /sys.
                                }
                            }
                            entryCount++
                        }

                        val pct = ((countingIn.bytesRead * 100L) / totalArchiveBytes)
                            .toInt()
                            .coerceIn(0, 99)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct, entryCount)
                        }

                        entry = tarIn.nextEntry
                    }
                }
            }
        }

        // Apply directory modes deepest-first so read-only dirs don't block child extraction.
        for ((dir, mode) in deferredModes.asReversed()) {
            val safeMode = mode or 0b111_000_000 // Ensure owner rwx for maintenance
            runCatching { Os.chmod(dir.absolutePath, safeMode) }
        }
        onProgress(100, entryCount)
    }

    fun configureUbuntuBaseline(rootfsDir: File) {
        val dirs = listOf(
            "dev", "proc", "sys", "tmp", "var/tmp", "etc", "etc/apt/apt.conf.d",
            "root", "root/workspace", "root/.config/opencode", "root/.local/share/opencode",
            "opt/opencode-runtime"
        )
        for (rel in dirs) {
            File(rootfsDir, rel).mkdirs()
        }
        runCatching { Os.chmod(File(rootfsDir, "tmp").absolutePath, 0b111_111_111) }
        runCatching { Os.chmod(File(rootfsDir, "var/tmp").absolutePath, 0b111_111_111) }

        File(rootfsDir, "etc/resolv.conf").writeText(
            "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
            Charsets.UTF_8
        )
        File(rootfsDir, "etc/hosts").writeText(
            "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
            Charsets.UTF_8
        )
        File(rootfsDir, "etc/apt/apt.conf.d/99opencode-proot").writeText(
            "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n",
            Charsets.UTF_8
        )
    }

    private fun normalizeArchiveEntryPath(raw: String): String {
        var cleaned = raw.replace('\\', '/')
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.removePrefix("./")
        }
        cleaned = cleaned.trimStart('/')
        val segments = cleaned.split('/')
        for (seg in segments) {
            if (seg == "..") {
                throw SecurityException("Blocked parent-traversal segment in archive entry: $raw")
            }
        }
        return cleaned
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            val stat = Os.lstat(file.absolutePath)
            (stat.st_mode and 0xF000) == 0xA000
        } catch (_: Throwable) {
            false
        }
    }

    private fun openHttpsGet(urlStr: String): CloseableConnection {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Blocked non-HTTPS download URL: ${parsed.protocol}")
            }
            val conn = parsed.openConnection() as HttpsURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "OpenCodeMobile/0.1 (Android arm64)")
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307, 308
                )
            ) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IOException("Redirect without Location header from $currentUrl")
                }
                currentUrl = URL(parsed, loc).toString()
                redirects++
                continue
            }
            return CloseableConnection(conn)
        }
        throw IOException("Too many HTTPS redirects for $urlStr")
    }

    private class CloseableConnection(val conn: HttpsURLConnection) : java.io.Closeable {
        override fun close() {
            conn.disconnect()
        }
    }

    private class CountingInputStream(private val delegate: FileInputStream) : java.io.FilterInputStream(delegate) {
        @Volatile
        var bytesRead: Long = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }
}
