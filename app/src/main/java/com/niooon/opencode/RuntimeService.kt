package com.niooon.opencode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class RuntimeService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runningGuard = AtomicBoolean(false)

    private lateinit var paths: RuntimePaths
    private lateinit var secretStore: SecretStore
    private lateinit var prootRunner: ProotRunner

    private var supervisorJob: Job? = null
    private var activeProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var stopRequested = false

    override fun onCreate() {
        super.onCreate()
        paths = RuntimePaths(this)
        secretStore = SecretStore(paths.authSecretFile)
        prootRunner = ProotRunner(paths)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested = true
                RuntimeStateHub.log("Stop requested by user.")
                stopRuntimeAndSelf()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                stopRequested = false
                RuntimeStateHub.log("Restarting OpenCode runtime...")
                restartSupervisor()
                return START_STICKY
            }

            else -> {
                stopRequested = false
                startForegroundSafe("Preparing Ubuntu & OpenCode...")
                acquireWakeLock()
                ensureSupervisorStarted()
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopRequested = true
        destroyActiveProcess()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafe(contentText: String) {
        val notification = buildNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 1, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, RuntimeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 2, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_opencode)
            .setContentTitle("OpenCode")
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, getString(R.string.action_stop), stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun ensureSupervisorStarted() {
        if (!runningGuard.compareAndSet(false, true)) return
        supervisorJob = serviceScope.launch {
            try {
                bootstrapAndSupervise()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = RuntimeStateHub.redact(t.message ?: t.javaClass.simpleName)
                RuntimeStateHub.log("ERROR: $msg")
                RuntimeStateHub.updateState(
                    RuntimeState.Error("Setup failed", msg)
                )
                updateNotification("Setup failed — tap to retry")
            } finally {
                runningGuard.set(false)
            }
        }
    }

    private fun restartSupervisor() {
        destroyActiveProcess()
        supervisorJob?.cancel()
        runningGuard.set(false)
        startForegroundSafe("Restarting OpenCode...")
        acquireWakeLock()
        ensureSupervisorStarted()
    }

    private suspend fun bootstrapAndSupervise() {
        paths.ensureBaseDirs()

        if (!Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }) {
            throw IllegalStateException("Unsupported device architecture. OpenCode requires 64-bit arm64-v8a.")
        }

        if (!paths.hasNativeProot()) {
            throw IllegalStateException(
                "Bundled proot runtime binaries are missing. Build the APK via GitHub Actions so arm64-v8a native libs are included."
            )
        }

        // Copy latest bundled shell scripts on every start so upgrades take effect immediately.
        installAssetsScripts()

        // Step 1: Ubuntu 24.04 Base rootfs (download + SHA-256 verify + safe extract)
        if (!paths.rootfsReadyStamp.exists()) {
            RuntimeStateHub.updateState(RuntimeState.Checking("Checking Ubuntu 24.04 arm64 release..."))
            RuntimeStateHub.log("Fetching Ubuntu 24.04 SHA256SUMS...")
            updateNotification("Downloading Ubuntu 24.04...")

            val asset = RootfsDownloader.fetchLatestArm64Asset()
            RuntimeStateHub.log("Selected ${asset.fileName}")

            RootfsDownloader.downloadAndVerify(asset, paths.rootfsArchiveFile) { pct, dlMb, totalMb ->
                val detail = if (totalMb > 0) "$dlMb MB / $totalMb MB · SHA-256 verified on finish" else "$dlMb MB"
                RuntimeStateHub.updateState(RuntimeState.DownloadingRootfs(pct, detail))
            }
            RuntimeStateHub.log("Ubuntu rootfs SHA-256 verified.")

            RuntimeStateHub.updateState(RuntimeState.ExtractingRootfs(0, "Unpacking Ubuntu filesystem..."))
            updateNotification("Extracting Ubuntu rootfs...")
            RootfsDownloader.extractTarGzSafely(paths.rootfsArchiveFile, paths.rootfsDir) { pct, entries ->
                RuntimeStateHub.updateState(
                    RuntimeState.ExtractingRootfs(pct, "$entries entries extracted")
                )
            }
            paths.rootfsArchiveFile.delete()
            RootfsDownloader.configureUbuntuBaseline(paths.rootfsDir)
            paths.rootfsReadyStamp.parentFile?.mkdirs()
            paths.rootfsReadyStamp.writeText(asset.fileName + "\n", Charsets.UTF_8)
            RuntimeStateHub.log("Ubuntu rootfs ready.")
        } else {
            RootfsDownloader.configureUbuntuBaseline(paths.rootfsDir)
        }

        // Step 2: Install git, gh, python3, Node.js 22 LTS, and @opencode/cli inside Ubuntu
        val stampMatches = paths.bootstrapStamp.exists() &&
            paths.bootstrapStamp.readText(Charsets.UTF_8).trim() == RuntimePaths.BOOTSTRAP_VERSION
        if (!stampMatches) {
            RuntimeStateHub.updateState(
                RuntimeState.InstallingTools("Installing Node.js 22, Git, GitHub CLI & OpenCode...")
            )
            updateNotification("Installing tools inside Ubuntu...")
            RuntimeStateHub.log("Running Ubuntu bootstrap script...")

            val exitCode = runBlockingProotScript(
                scriptPathInGuest = "/opt/opencode-scripts/runtime-setup.sh",
                extraEnv = mapOf("OPENCODE_BOOTSTRAP_VERSION" to RuntimePaths.BOOTSTRAP_VERSION)
            ) { line ->
                RuntimeStateHub.log(line)
                if (line.startsWith("[stage]")) {
                    val stageMsg = line.removePrefix("[stage]").trim()
                    RuntimeStateHub.updateState(RuntimeState.InstallingTools(stageMsg))
                    updateNotification(stageMsg)
                }
            }

            if (exitCode != 0) {
                throw IllegalStateException("Ubuntu setup script exited with code $exitCode. Check logs for details.")
            }
            RuntimeStateHub.log("All Ubuntu tools & OpenCode installed successfully.")
        }

        // Step 3: Supervise OpenCode server with bounded auto-restart backoff
        val serverPassword = secretStore.getOrCreateServerPassword()
        val backoffSteps = longArrayOf(250L, 500L, 1000L, 2000L, 5000L)
        var restarts = 0

        while (serviceScope.isActive && !stopRequested) {
            RuntimeStateHub.updateState(
                RuntimeState.StartingServer(
                    if (restarts == 0) "Starting OpenCode server..." else "Reconnecting (attempt $restarts)..."
                )
            )
            updateNotification("Starting OpenCode...")

            val pb = prootRunner.buildUbuntuCommand(
                innerCommand = listOf("/bin/bash", "/opt/opencode-scripts/start-opencode.sh"),
                workDir = "/root/workspace",
                extraGuestEnv = mapOf(
                    "OPENCODE_HOST" to RuntimePaths.OPENCODE_HOST,
                    "PROXY_HOST" to RuntimePaths.OPENCODE_HOST,
                    "PROXY_PORT" to RuntimePaths.PROXY_PORT.toString(),
                    "OPENCODE_PORT" to RuntimePaths.OPENCODE_PORT.toString(),
                    "OPENCODE_SERVER_PASSWORD" to serverPassword
                )
            )

            val process = pb.start()
            activeProcess = process

            // Stream stdout/stderr asynchronously (with secret redaction).
            val logJob = serviceScope.launch {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).useLines { lines ->
                        lines.forEach { RuntimeStateHub.log(it) }
                    }
                }
            }

            // Poll loopback health endpoint until Ready or process exits.
            var becameReady = false
            val authHeader = secretStore.buildBasicAuthHeader()
            while (serviceScope.isActive && !stopRequested && process.isAlive) {
                if (!becameReady && isServerHealthy(authHeader)) {
                    becameReady = true
                    RuntimeStateHub.log("OpenCode UI ready on 127.0.0.1:${RuntimePaths.PROXY_PORT} (backend ${RuntimePaths.OPENCODE_PORT}).")
                    RuntimeStateHub.updateState(RuntimeState.Ready(RuntimePaths.OPENCODE_URL, restarts))
                    updateNotification("Running · Ubuntu + OpenCode active")
                }
                delay(if (becameReady) 3_000L else 400L)
            }

            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            logJob.cancel()
            activeProcess = null

            if (stopRequested || !serviceScope.isActive) break

            val delayMs = backoffSteps[restarts.coerceAtMost(backoffSteps.lastIndex)]
            restarts++
            RuntimeStateHub.log("OpenCode exited (code $code). Restarting in ${delayMs}ms...")
            delay(delayMs)
        }
    }

    private fun runBlockingProotScript(
        scriptPathInGuest: String,
        extraEnv: Map<String, String>,
        onLine: (String) -> Unit
    ): Int {
        val pb = prootRunner.buildUbuntuCommand(
            innerCommand = listOf("/bin/bash", scriptPathInGuest),
            workDir = "/root/workspace",
            extraGuestEnv = extraEnv
        )
        val process = pb.start()
        activeProcess = process
        BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).useLines { lines ->
            lines.forEach { onLine(it) }
        }
        val code = process.waitFor()
        activeProcess = null
        return code
    }

    private fun installAssetsScripts() {
        val setup = assets.open("bootstrap/runtime-setup.sh").bufferedReader(Charsets.UTF_8).readText()
        val start = assets.open("bootstrap/start-opencode.sh").bufferedReader(Charsets.UTF_8).readText()
        prootRunner.installBundledScript(paths.setupScriptFile, setup)
        val proxy = assets.open("bootstrap/local-proxy.mjs").bufferedReader(Charsets.UTF_8).readText()
        prootRunner.installBundledScript(paths.startServerScriptFile, start)
        prootRunner.installBundledScript(paths.localProxyScriptFile, proxy)
    }

    private fun isServerHealthy(basicAuthHeader: String): Boolean {
        return try {
            val conn = URL(RuntimePaths.OPENCODE_HEALTH_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 1_500
            conn.readTimeout = 1_500
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", basicAuthHeader)
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Throwable) {
            false
        }
    }

    private fun destroyActiveProcess() {
        val proc = activeProcess ?: return
        activeProcess = null
        runCatching { proc.destroy() }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.waitFor(800, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    private fun stopRuntimeAndSelf() {
        supervisorJob?.cancel()
        destroyActiveProcess()
        releaseWakeLock()
        RuntimeStateHub.updateState(RuntimeState.Idle)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "OpenCodeMobile::RuntimeWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L) // Safe bounded 6h lock renewed on start/restart
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "opencode_runtime_channel"
        private const val NOTIFICATION_ID = 4096

        const val ACTION_START = "com.niooon.opencode.action.START"
        const val ACTION_STOP = "com.niooon.opencode.action.STOP"
        const val ACTION_RESTART = "com.niooon.opencode.action.RESTART"

        fun start(context: Context) {
            val intent = Intent(context, RuntimeService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun restart(context: Context) {
            val intent = Intent(context, RuntimeService::class.java).setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RuntimeService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
