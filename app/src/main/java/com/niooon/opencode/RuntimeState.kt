package com.niooon.opencode

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class RuntimeState {
    data object Idle : RuntimeState()
    data class Checking(val detail: String = "Checking environment...") : RuntimeState()
    data class DownloadingRootfs(
        val percent: Int,
        val detail: String,
        val downloadedMb: Double = -1.0,
        val totalMb: Double = -1.0,
        val resumed: Boolean = false
    ) : RuntimeState()
    data class ExtractingRootfs(val percent: Int, val detail: String) : RuntimeState()
    data class InstallingTools(
        val detail: String,
        val percent: Int = -1,
        val downloadedMb: Double = -1.0,
        val totalMb: Double = -1.0,
        val isEstimate: Boolean = false,
        val isDeltaUpdate: Boolean = false
    ) : RuntimeState()
    data class StartingServer(val detail: String = "Starting OpenCode server...") : RuntimeState()
    data class Ready(val url: String = RuntimePaths.OPENCODE_URL, val restarts: Int = 0) : RuntimeState()
    data class Error(val message: String, val detail: String = "") : RuntimeState()
}

object RuntimeStateHub {
    private const val MAX_LOG_LINES = 250
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val secretPatterns = listOf(
        Regex("""(gh[pousr]_[A-Za-z0-9_]{12,})"""),
        Regex("""(github_pat_[A-Za-z0-9_]{12,})"""),
        Regex("""(sk-[A-Za-z0-9_-]{12,})"""),
        Regex("""(AIza[0-9A-Za-z_-]{16,})"""),
        Regex("""(xox[baprs]-[A-Za-z0-9-]{12,})"""),
        Regex("""(?i)(Authorization:\s*Basic\s+)[A-Za-z0-9+/=]+"""),
        Regex("""(?i)(Bearer\s+)[A-Za-z0-9._-]+""")
    )

    private val _state = MutableStateFlow<RuntimeState>(RuntimeState.Idle)
    val state: StateFlow<RuntimeState> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    @Volatile
    private var activeServerSecret: String = ""

    fun setActiveServerSecret(secret: String) {
        activeServerSecret = secret
    }

    fun updateState(next: RuntimeState) {
        _state.value = next
    }

    fun redact(raw: String): String {
        var clean = raw
        val secret = activeServerSecret
        if (secret.length >= 8 && clean.contains(secret)) {
            clean = clean.replace(secret, "[REDACTED]")
        }
        for (pattern in secretPatterns) {
            clean = pattern.replace(clean) { match ->
                if (match.groupValues.size >= 3) {
                    "${match.groupValues[1]}[REDACTED]"
                } else {
                    "[REDACTED]"
                }
            }
        }
        return clean
    }

    fun log(line: String) {
        val trimmed = redact(line.trim())
        if (trimmed.isEmpty()) return
        val timestamp = synchronized(timeFmt) { timeFmt.format(Date()) }
        val entry = "[$timestamp] $trimmed"
        synchronized(this) {
            val updated = ArrayList<String>(_logs.value.size + 1)
            updated.addAll(_logs.value)
            updated.add(entry)
            while (updated.size > MAX_LOG_LINES) {
                updated.removeAt(0)
            }
            _logs.value = updated
        }
    }

    fun clearLogs() {
        synchronized(this) {
            _logs.value = emptyList()
        }
    }
}
