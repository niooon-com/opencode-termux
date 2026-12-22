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
import java.io.InterruptedIOException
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
    private val CONTENT_RANGE_REGEX =
        Regex("""^bytes\s+\d+-\d+/(\d+)$""", RegexOption.IGNORE_CASE)

    class ChecksumMismatchException(message: String) : SecurityException(message)

    data class ReleaseAsset(val fileName: String, val sha256: String, val url: String)

    fun metaFileFor(destFile: File): File {
        return File(destFile.parentFile, "${destFile.name}.meta")
    }

    fun deletePartialAndMeta(destFile: File) {
        destFile.delete()
        metaFileFor(destFile).delete()
    }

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

    /**
     * Downloads the Ubuntu base archive with HTTP Range resume support and verifies SHA-256 over
     * the full file on completion. Partial data is preserved on transient network errors so the
     * next call resumes from where it stopped; only an explicit checksum mismatch deletes it.
     */
    fun downloadAndVerify(
        asset: ReleaseAsset,
        destFile: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (percent: Int, downloadedMb: Double, totalMb: Double, resumed: Boolean) -> Unit
    ) {
        destFile.parentFile?.mkdirs()
        val metaFile = metaFileFor(destFile)
        val expectedMeta = "${asset.fileName}\n${asset.sha256.lowercase()}\n"

        // Discard stale partial archive if it belongs to a different Ubuntu release or checksum.
        if (destFile.exists()) {
            val existingMeta = runCatching { metaFile.readText(Charsets.UTF_8) }.getOrDefault("")
            if (existingMeta != expectedMeta) {
                destFile.delete()
                metaFile.writeText(expectedMeta, Charsets.UTF_8)
            }
        } else {
            metaFile.writeText(expectedMeta, Charsets.UTF_8)
        }

        var existingBytes = if (destFile.exists()) destFile.length() else 0L

        // If a previous download finished right before verification/crash, skip re-downloading.
        if (existingBytes > 0L) {
            val existingSha = computeSha256(destFile, isCancelled)
            if (existingSha.equals(asset.sha256, ignoreCase = true)) {
                val mb = existingBytes / (1024.0 * 1024.0)
                onProgress(100, mb, mb, true)
                return
            }
        }

        var resumed = false
        var totalBytes = -1L
        var downloaded = existingBytes

        openHttpsGet(asset.url, rangeStart = if (existingBytes > 0L) existingBytes else null).use { wrapper ->
            val conn = wrapper.conn
            val code = conn.responseCode

            val appendMode = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    resumed = existingBytes > 0L
                    val contentRangeTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                    totalBytes = when {
                        contentRangeTotal > 0L -> contentRangeTotal
                        conn.contentLengthLong > 0L -> existingBytes + conn.contentLengthLong
                        else -> -1L
                    }
                    true
                }

                HttpURLConnection.HTTP_OK -> {
                    // Server ignored Range or file started fresh; restart cleanly.
                    resumed = false
                    existingBytes = 0L
                    downloaded = 0L
                    totalBytes = conn.contentLengthLong
                    false
                }

                416 -> {
                    // Requested range is at or past end-of-file; verify existing file first.
                    val checkSha = computeSha256(destFile, isCancelled)
                    if (checkSha.equals(asset.sha256, ignoreCase = true)) {
                        val mb = destFile.length() / (1024.0 * 1024.0)
                        onProgress(100, mb, mb, true)
                        return
                    }
                    deletePartialAndMeta(destFile)
                    throw IOException("Partial Ubuntu download was out of range; restarting cleanly.")
                }

                else -> {
                    // Preserve partial file so next retry can resume from existingBytes.
                    throw IOException("Ubuntu download interrupted (HTTP $code)")
                }
            }

            if (totalBytes > 0L && downloaded > 0L) {
                val initPct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                onProgress(
                    initPct,
                    downloaded / (1024.0 * 1024.0),
                    totalBytes / (1024.0 * 1024.0),
                    resumed
                )
            }

            val buffer = ByteArray(64 * 1024)
            var lastReportedPct = -1
            var unflushedBytes = 0L

            conn.inputStream.use { input ->
                FileOutputStream(destFile, appendMode).use { output ->
                    while (true) {
                        if (isCancelled()) {
                            output.flush()
                            throw InterruptedIOException("Download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        unflushedBytes += read
                        if (unflushedBytes >= 512 * 1024L) {
                            output.flush()
                            unflushedBytes = 0L
                        }
                        val pct = if (totalBytes > 0L) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        if (pct != lastReportedPct) {
                            lastReportedPct = pct
                            onProgress(
                                pct,
                                downloaded / (1024.0 * 1024.0),
                                if (totalBytes > 0L) totalBytes / (1024.0 * 1024.0) else -1.0,
                                resumed
                            )
                        }
                    }
                    output.flush()
                }
            }
        }

        if (totalBytes > 0L && downloaded < totalBytes) {
            // Preserve partial file so next retry resumes cleanly from downloaded offset.
            throw IOException("Ubuntu download ended early (${downloaded / (1024L * 1024L)} MB / ${totalBytes / (1024L * 1024L)} MB)")
        }

        val actualSha256 = computeSha256(destFile, isCancelled)
        if (!actualSha256.equals(asset.sha256, ignoreCase = true)) {
            deletePartialAndMeta(destFile)
            throw ChecksumMismatchException(
                "Ubuntu rootfs SHA-256 verification failed (expected ${asset.sha256.take(12)}..., got ${actualSha256.take(12)}...)"
            )
        }
    }

    private fun computeSha256(file: File, isCancelled: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                if (isCancelled()) {
                    throw InterruptedIOException("Checksum check cancelled")
                }
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun parseContentRangeTotal(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val m = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return -1L
        return m.groupValues[1].toLongOrNull() ?: -1L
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
            "var/lib/apt/lists/partial", "var/cache/apt/archives/partial",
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
            buildString {
                appendLine("APT::Sandbox::User \"root\";")
                appendLine("APT::Get::Fix-Broken \"true\";")
                appendLine("APT::Install-Recommends \"false\";")
                appendLine("APT::Install-Suggests \"false\";")
                appendLine("Acquire::Retries \"10\";")
                appendLine("Acquire::Retries::Delay::Maximum \"15\";")
                appendLine("Acquire::http::Timeout \"60\";")
                appendLine("Acquire::https::Timeout \"60\";")
                appendLine("Acquire::http::Pipeline-Depth \"0\";")
                appendLine("Acquire::Queue-Mode \"access\";")
                appendLine("Acquire::Languages \"none\";")
                appendLine("Dpkg::Options {")
                appendLine("   \"--force-confdef\";")
                appendLine("   \"--force-confold\";")
                appendLine("};")
            },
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

    private fun openHttpsGet(urlStr: String, rangeStart: Long? = null): CloseableConnection {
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
            conn.readTimeout = 45_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "OpenCodeMobile/0.1 (Android arm64)")
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (rangeStart != null && rangeStart > 0L) {
                conn.setRequestProperty("Range", "bytes=$rangeStart-")
            }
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
