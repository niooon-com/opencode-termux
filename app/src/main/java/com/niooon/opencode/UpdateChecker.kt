package com.niooon.opencode

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

object UpdateChecker {
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/niooon-com/opencode-termux/releases/latest"
    private const val ALLOWED_RELEASE_PREFIX =
        "https://github.com/niooon-com/opencode-termux/releases/"
    private const val MAX_RESPONSE_BYTES = 128 * 1024

    sealed class Result {
        data class Available(
            val latestVersion: String,
            val releaseUrl: String,
            val releaseName: String
        ) : Result()

        data class UpToDate(val currentVersion: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    fun checkForUpdate(currentVersion: String): Result {
        var conn: HttpsURLConnection? = null
        return try {
            val url = URL(LATEST_RELEASE_API)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                return Result.Failed("Blocked non-HTTPS update check")
            }
            conn = (url.openConnection() as HttpsURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenCodeMobile/$currentVersion")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.Failed("HTTP $code")
            }
            val body = readBoundedUtf8(conn)
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim()
            val htmlUrl = json.optString("html_url", "").trim()
            val name = json.optString("name", tagName).trim()

            if (tagName.isEmpty() || !htmlUrl.startsWith(ALLOWED_RELEASE_PREFIX)) {
                return Result.Failed("Unexpected release metadata")
            }

            if (isNewerVersion(tagName, currentVersion)) {
                Result.Available(
                    latestVersion = normalizeVersion(tagName),
                    releaseUrl = htmlUrl,
                    releaseName = name.ifEmpty { tagName }
                )
            } else {
                Result.UpToDate(normalizeVersion(currentVersion))
            }
        } catch (t: Throwable) {
            Result.Failed(t.message ?: t.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun isAllowedReleaseUrl(url: String): Boolean {
        return url.startsWith(ALLOWED_RELEASE_PREFIX)
    }

    internal fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }

    internal fun isNewerVersion(candidate: String, current: String): Boolean {
        val cParts = parseVersionParts(candidate)
        val curParts = parseVersionParts(current)
        if (cParts.isEmpty() || curParts.isEmpty()) return false
        val maxLen = maxOf(cParts.size, curParts.size)
        for (i in 0 until maxLen) {
            val a = cParts.getOrElse(i) { 0 }
            val b = curParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val clean = normalizeVersion(raw).substringBefore("-").substringBefore("+")
        return clean.split('.').mapNotNull { it.trim().toIntOrNull() }
    }

    private fun readBoundedUtf8(conn: HttpsURLConnection): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        conn.inputStream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_RESPONSE_BYTES) {
                    throw IllegalStateException("Release metadata exceeded size limit")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
