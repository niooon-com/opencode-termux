package com.niooon.opencode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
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
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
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
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var forceRepairRequested = false

    @Volatile
    private var lastNotificationUpdateMs = 0L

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
                forceRepairRequested = false
                RuntimeStateHub.log("Stop requested by user.")
                stopRuntimeAndSelf()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                stopRequested = false
                forceRepairRequested = false
                RuntimeStateHub.log("Restarting OpenCode runtime...")
                restartSupervisor()
                return START_STICKY
            }

            ACTION_REPAIR -> {
                stopRequested = false
                forceRepairRequested = true
                RuntimeStateHub.log("Repair & component sync requested by user (workspace preserved).")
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
        releaseWifiLock()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafe(contentText: String) {
        val notification = buildNotification("OpenCode", contentText, progress = -1, indeterminate = false)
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

    private fun updateNotification(
        contentText: String,
        title: String = "OpenCode",
        progress: Int = -1,
        indeterminate: Boolean = false,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && progress in 1..99 && (now - lastNotificationUpdateMs) < 400L) {
            return
        }
        lastNotificationUpdateMs = now
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title, contentText, progress, indeterminate))
    }

    private fun buildNotification(
        title: String,
        contentText: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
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

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_opencode)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.action_stop), stopPending)

        if (indeterminate) {
            builder.setProgress(100, 0, true)
        } else if (progress in 0..100) {
            builder.setProgress(100, progress, false)
        }
        return builder.build()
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
                if (stopRequested) return@launch
                val msg = RuntimeStateHub.redact(t.message ?: t.javaClass.simpleName)
                RuntimeStateHub.log("ERROR: $msg")
                RuntimeStateHub.updateState(
                    RuntimeState.Error("Setup failed", msg)
                )
                updateNotification("Setup failed — tap to retry", force = true)
            } finally {
                releaseWifiLock()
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

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    private suspend fun waitForNetwork(onWaiting: (String) -> Unit) {
        if (isNetworkAvailable()) return
        val msg = "Waiting for internet connection to resume..."
        RuntimeStateHub.log(msg)
        onWaiting(msg)
        updateNotification("Waiting for internet...", indeterminate = true, force = true)
        while (serviceScope.isActive && !stopRequested && !isNetworkAvailable()) {
            delay(2_000L)
        }
        if (serviceScope.isActive && !stopRequested) {
            RuntimeStateHub.log("Internet connection detected. Resuming automatically...")
        }
    }

    private suspend fun downloadAndPrepareRootfsResumable() {
        var attempt = 0
        var checksumFailures = 0
        var cachedAsset: RootfsDownloader.ReleaseAsset? = null

        while (serviceScope.isActive && !stopRequested) {
            attempt++
            try {
                waitForNetwork { msg ->
                    RuntimeStateHub.updateState(RuntimeState.Checking(msg))
                }
                if (stopRequested || !serviceScope.isActive) return

                val asset = cachedAsset ?: run {
                    RuntimeStateHub.updateState(
                        RuntimeState.Checking(
                            if (attempt == 1) "Checking Ubuntu 24.04 arm64 release..."
                            else "Reconnecting to Ubuntu release server (attempt $attempt/$MAX_DOWNLOAD_ATTEMPTS)..."
                        )
                    )
                    RuntimeStateHub.log("Fetching Ubuntu 24.04 SHA256SUMS...")
                    updateNotification("Checking Ubuntu 24.04...", indeterminate = true, force = true)
                    val fetched = RootfsDownloader.fetchLatestArm64Asset()
                    RuntimeStateHub.log("Selected ${fetched.fileName}")
                    cachedAsset = fetched
                    fetched
                }

                val existingBytes = if (paths.rootfsArchiveFile.exists()) paths.rootfsArchiveFile.length() else 0L
                if (existingBytes > 0L) {
                    RuntimeStateHub.log(
                        String.format(Locale.US, "Resuming Ubuntu download from %.1f MB...", existingBytes / (1024.0 * 1024.0))
                    )
                }

                RootfsDownloader.downloadAndVerify(
                    asset = asset,
                    destFile = paths.rootfsArchiveFile,
                    isCancelled = { stopRequested || !serviceScope.isActive }
                ) { pct, dlMb, totalMb, resumed ->
                    val prefix = if (resumed) "Resumed · " else ""
                    val mbLabel = if (totalMb > 0.0) {
                        String.format(Locale.US, "%.1f MB / %.1f MB", dlMb, totalMb)
                    } else {
                        String.format(Locale.US, "%.1f MB", dlMb)
                    }
                    val detail = "${prefix}SHA-256 verified on finish"
                    RuntimeStateHub.updateState(
                        RuntimeState.DownloadingRootfs(
                            percent = pct,
                            detail = detail,
                            downloadedMb = dlMb,
                            totalMb = totalMb,
                            resumed = resumed
                        )
                    )
                    updateNotification(
                        contentText = "$pct% · $mbLabel",
                        title = "Downloading Ubuntu 24.04",
                        progress = pct,
                        indeterminate = totalMb <= 0.0,
                        force = pct == 100
                    )
                }
                RuntimeStateHub.log("Ubuntu rootfs SHA-256 verified.")

                RuntimeStateHub.updateState(RuntimeState.ExtractingRootfs(0, "Unpacking Ubuntu filesystem..."))
                updateNotification("0% · Unpacking Ubuntu filesystem...", title = "Extracting Ubuntu 24.04", progress = 0, force = true)
                RootfsDownloader.extractTarGzSafely(paths.rootfsArchiveFile, paths.rootfsDir) { pct, entries ->
                    RuntimeStateHub.updateState(
                        RuntimeState.ExtractingRootfs(pct, "$entries entries extracted")
                    )
                    updateNotification(
                        contentText = "$pct% · $entries entries",
                        title = "Extracting Ubuntu 24.04",
                        progress = pct,
                        force = pct == 100
                    )
                }
                RootfsDownloader.deletePartialAndMeta(paths.rootfsArchiveFile)
                RootfsDownloader.configureUbuntuBaseline(paths.rootfsDir)
                paths.rootfsReadyStamp.parentFile?.mkdirs()
                paths.rootfsReadyStamp.writeText(asset.fileName + "\n", Charsets.UTF_8)
                RuntimeStateHub.log("Ubuntu rootfs ready.")
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (iioe: InterruptedIOException) {
                if (stopRequested || !serviceScope.isActive) return
                if (attempt >= MAX_DOWNLOAD_ATTEMPTS) throw iioe
                val delayMs = DOWNLOAD_RETRY_BACKOFF_MS[(attempt - 1).coerceAtMost(DOWNLOAD_RETRY_BACKOFF_MS.lastIndex)]
                RuntimeStateHub.log("Ubuntu download stalled (${iioe.message ?: "timeout"}). Auto-resuming in ${delayMs / 1000L}s...")
                RuntimeStateHub.updateState(
                    RuntimeState.Checking("Connection paused — auto-resuming download ($attempt/$MAX_DOWNLOAD_ATTEMPTS)...")
                )
                updateNotification("Auto-resuming Ubuntu download...", indeterminate = true, force = true)
                delay(delayMs)
            } catch (cme: RootfsDownloader.ChecksumMismatchException) {
                checksumFailures++
                if (checksumFailures >= 2 || attempt >= MAX_DOWNLOAD_ATTEMPTS) throw cme
                RuntimeStateHub.log("Downloaded archive checksum mismatch; restarting download cleanly...")
                RuntimeStateHub.updateState(
                    RuntimeState.Checking("Checksum mismatch — re-downloading cleanly...")
                )
                cachedAsset = null
                delay(3_000L)
            } catch (se: SecurityException) {
                throw se
            } catch (t: Throwable) {
                if (stopRequested || !serviceScope.isActive) return
                if (attempt >= MAX_DOWNLOAD_ATTEMPTS) throw t
                val delayMs = DOWNLOAD_RETRY_BACKOFF_MS[(attempt - 1).coerceAtMost(DOWNLOAD_RETRY_BACKOFF_MS.lastIndex)]
                val reason = RuntimeStateHub.redact(t.message ?: t.javaClass.simpleName)
                RuntimeStateHub.log("Download hiccup ($reason). Keeping partial file and auto-resuming in ${delayMs / 1000L}s...")
                RuntimeStateHub.updateState(
                    RuntimeState.Checking("Network hiccup — auto-resuming download ($attempt/$MAX_DOWNLOAD_ATTEMPTS)...")
                )
                updateNotification("Auto-resuming Ubuntu download...", indeterminate = true, force = true)
                delay(delayMs)
            }
        }
    }

    private suspend fun runBootstrapScriptWithAutoRecovery(
        plan: ComponentManifest.PendingPlan,
        forceSync: Boolean
    ) {
        val isDelta = plan.isDeltaUpdate && !forceSync
        val titlePrefix = if (isDelta) "Updating OpenCode tools" else "Setting up tools & OpenCode"
        val onlyIdsCsv = if (isDelta) plan.pending.joinToString(",") { it.id } else ""

        var attempt = 0
        while (serviceScope.isActive && !stopRequested) {
            attempt++
            waitForNetwork { msg ->
                RuntimeStateHub.updateState(
                    RuntimeState.InstallingTools(
                        detail = msg,
                        percent = 0,
                        downloadedMb = 0.0,
                        totalMb = plan.estimatedMb,
                        isEstimate = true,
                        isDeltaUpdate = isDelta
                    )
                )
            }
            if (stopRequested || !serviceScope.isActive) return

            val initialDetail = when {
                attempt > 1 -> "Auto-repairing & resuming (attempt $attempt/$MAX_SETUP_ATTEMPTS)..."
                isDelta -> "Updating ${plan.pending.size} new component${if (plan.pending.size == 1) "" else "s"}..."
                else -> "Preparing package installer..."
            }

            var currentPct = 1
            var currentLabel = initialDetail
            var baseDoneMb = 0.0
            var aptGetBytes = 0L
            var currentTotalMb = plan.estimatedMb.coerceAtLeast(1.0)
            var currentIsEstimate = true

            fun publishProgress(forceNotif: Boolean = false) {
                val liveMb = (baseDoneMb + (aptGetBytes / (1024.0 * 1024.0))).coerceAtLeast(0.0)
                if (liveMb > currentTotalMb && currentPct < 96) {
                    currentTotalMb = liveMb + 5.0
                }
                val safePct = currentPct.coerceIn(0, 100)
                RuntimeStateHub.updateState(
                    RuntimeState.InstallingTools(
                        detail = currentLabel,
                        percent = safePct,
                        downloadedMb = liveMb,
                        totalMb = currentTotalMb,
                        isEstimate = currentIsEstimate,
                        isDeltaUpdate = isDelta
                    )
                )
                val mbSummary = formatMbPair(liveMb, currentTotalMb, currentIsEstimate)
                updateNotification(
                    contentText = "$safePct% · $mbSummary",
                    title = titlePrefix,
                    progress = safePct,
                    indeterminate = false,
                    force = forceNotif
                )
            }

            publishProgress(forceNotif = true)
            RuntimeStateHub.log(
                if (attempt == 1) {
                    if (isDelta) "Syncing ${plan.pending.size} new/updated component(s): $onlyIdsCsv"
                    else "Running Ubuntu bootstrap script..."
                } else {
                    "Auto-resuming Ubuntu bootstrap script (attempt $attempt/$MAX_SETUP_ATTEMPTS)..."
                }
            )

            val envMap = HashMap<String, String>()
            envMap["OPENCODE_BOOTSTRAP_VERSION"] = RuntimePaths.BOOTSTRAP_VERSION
            envMap["OPENCODE_FORCE_SYNC"] = if (forceSync) "1" else "0"
            if (onlyIdsCsv.isNotEmpty()) {
                envMap["OPENCODE_ONLY_IDS"] = onlyIdsCsv
            }

            val exitCode = try {
                runBlockingProotScript(
                    scriptPathInGuest = "/opt/opencode-scripts/runtime-setup.sh",
                    extraEnv = envMap
                ) { line ->
                    if (line.startsWith("[progress]")) {
                        val parts = line.removePrefix("[progress]").trim().split("|")
                        if (parts.size >= 5) {
                            val pct = parts[0].toIntOrNull()
                            val done = parts[1].toDoubleOrNull()
                            val total = parts[2].toDoubleOrNull()
                            val isEst = parts[3] == "1"
                            val label = parts.subList(4, parts.size).joinToString("|").trim()
                            if (pct != null && pct >= currentPct) currentPct = pct
                            if (done != null && done >= 0.0) {
                                baseDoneMb = done
                                aptGetBytes = 0L
                            }
                            if (total != null && total > 0.0) {
                                currentTotalMb = total
                            }
                            currentIsEstimate = isEst
                            if (label.isNotEmpty()) currentLabel = label
                            publishProgress(forceNotif = pct == 100)
                        }
                        return@runBlockingProotScript
                    }

                    RuntimeStateHub.log(line)

                    if (line.startsWith("[stage]")) {
                        val stageMsg = line.removePrefix("[stage]").trim()
                        if (stageMsg.isNotEmpty()) {
                            currentLabel = stageMsg
                            publishProgress(forceNotif = true)
                        }
                        return@runBlockingProotScript
                    }

                    // Parse live apt-get download sizes so user sees real MB moving during updates/installs
                    val getMatch = APT_GET_SIZE_REGEX.find(line)
                    if (getMatch != null) {
                        val bytes = parseSizeBytes(getMatch.groupValues[1], getMatch.groupValues[2])
                        if (bytes > 0L) {
                            aptGetBytes += bytes
                            val liveMb = baseDoneMb + (aptGetBytes / (1024.0 * 1024.0))
                            val estPct = ((liveMb / currentTotalMb) * 94.0).toInt().coerceIn(0, 95)
                            if (estPct > currentPct) currentPct = estPct
                            publishProgress()
                        }
                        return@runBlockingProotScript
                    }

                    val needMatch = APT_NEED_GET_REGEX.find(line)
                    if (needMatch != null) {
                        val needBytes = parseSizeBytes(needMatch.groupValues[1], needMatch.groupValues[2])
                        if (needBytes > 0L) {
                            val needMb = needBytes / (1024.0 * 1024.0)
                            if (!currentIsEstimate || (baseDoneMb + needMb) > currentTotalMb) {
                                currentTotalMb = baseDoneMb + needMb
                            }
                            currentLabel = String.format(Locale.US, "Downloading %.1f MB of packages...", needMb)
                            publishProgress(forceNotif = true)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (stopRequested || !serviceScope.isActive) return
                val reason = RuntimeStateHub.redact(t.message ?: t.javaClass.simpleName)
                RuntimeStateHub.log("Bootstrap runner interrupted: $reason")
                -1
            }

            if (stopRequested || !serviceScope.isActive) return

            if (exitCode == 0) {
                currentPct = 100
                currentLabel = if (isDelta) "New components ready!" else "All tools installed!"
                publishProgress(forceNotif = true)
                RuntimeStateHub.log("All Ubuntu tools & OpenCode components are up to date.")
                return
            }

            if (attempt >= MAX_SETUP_ATTEMPTS) {
                throw IllegalStateException(
                    "Ubuntu setup could not complete after $attempt automatic attempts (last exit code $exitCode). Check logs for details."
                )
            }

            val delayMs = SETUP_RETRY_BACKOFF_MS[(attempt - 1).coerceAtMost(SETUP_RETRY_BACKOFF_MS.lastIndex)]
            val reasonHint = when (exitCode) {
                137 -> "Android paused a background step"
                100 -> "package manager was interrupted"
                else -> "exit code $exitCode"
            }
            RuntimeStateHub.log("Setup interrupted ($reasonHint). Auto-repairing and continuing in ${delayMs / 1000L}s...")
            currentLabel = "Interrupted ($reasonHint) — auto-resuming in ${delayMs / 1000L}s..."
            publishProgress(forceNotif = true)
            delay(delayMs)
        }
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

        // Copy latest bundled shell scripts & component manifest on every start so updates apply cleanly.
        val manifestRaw = installAssetsScripts()
        val components = ComponentManifest.parse(manifestRaw)

        // Step 1: Ubuntu 24.04 Base rootfs (resumable download + SHA-256 verify + safe extract)
        if (!paths.rootfsReadyStamp.exists()) {
            acquireWifiLock()
            downloadAndPrepareRootfsResumable()
            if (stopRequested || !serviceScope.isActive) return
        } else {
            RootfsDownloader.configureUbuntuBaseline(paths.rootfsDir)
        }

        // Step 2: Modular delta component check — only downloads & merges new or bumped CLIs/features!
        val hadLegacyStamp = paths.legacyBootstrapStamp.exists()
        val plan = ComponentManifest.buildPendingPlan(
            components = components,
            stampsDir = paths.componentsStampDir,
            hadLegacyBootstrapStamp = hadLegacyStamp
        )
        val shouldForceSync = forceRepairRequested
        forceRepairRequested = false

        if (shouldForceSync || plan.pending.isNotEmpty()) {
            acquireWifiLock()
            runBootstrapScriptWithAutoRecovery(plan, forceSync = shouldForceSync)
            releaseWifiLock()
            if (stopRequested || !serviceScope.isActive) return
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
            updateNotification("Starting OpenCode...", indeterminate = true, force = true)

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

            val logJob = serviceScope.launch {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).useLines { lines ->
                        lines.forEach { RuntimeStateHub.log(it) }
                    }
                }
            }

            var becameReady = false
            val authHeader = secretStore.buildBasicAuthHeader()
            while (serviceScope.isActive && !stopRequested && process.isAlive) {
                if (!becameReady && isServerHealthy(authHeader)) {
                    becameReady = true
                    releaseWifiLock()
                    RuntimeStateHub.log("OpenCode UI ready on 127.0.0.1:${RuntimePaths.PROXY_PORT} (backend ${RuntimePaths.OPENCODE_PORT}).")
                    RuntimeStateHub.updateState(RuntimeState.Ready(RuntimePaths.OPENCODE_URL, restarts))
                    updateNotification("Running · Ubuntu + OpenCode active", force = true)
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

    private fun installAssetsScripts(): String {
        val setup = assets.open("bootstrap/runtime-setup.sh").bufferedReader(Charsets.UTF_8).readText()
        val start = assets.open("bootstrap/start-opencode.sh").bufferedReader(Charsets.UTF_8).readText()
        val proxy = assets.open("bootstrap/local-proxy.mjs").bufferedReader(Charsets.UTF_8).readText()
        val manifest = assets.open("bootstrap/components.manifest").bufferedReader(Charsets.UTF_8).readText()
        prootRunner.installBundledScript(paths.setupScriptFile, setup)
        prootRunner.installBundledScript(paths.startServerScriptFile, start)
        prootRunner.installBundledScript(paths.localProxyScriptFile, proxy)
        paths.componentsManifestFile.parentFile?.mkdirs()
        paths.componentsManifestFile.writeText(manifest.replace("\r\n", "\n"), Charsets.UTF_8)
        return manifest
    }

    private fun parseSizeBytes(numStr: String, unit: String): Long {
        val value = numStr.toDoubleOrNull() ?: return 0L
        return when (unit.lowercase(Locale.US)) {
            "b" -> value.toLong()
            "kb" -> (value * 1_000.0).toLong()
            "mb" -> (value * 1_000_000.0).toLong()
            "gb" -> (value * 1_000_000_000.0).toLong()
            else -> 0L
        }
    }

    private fun formatMbPair(doneMb: Double, totalMb: Double, isEstimate: Boolean): String {
        val prefix = if (isEstimate) "~" else ""
        return if (totalMb > 0.0) {
            String.format(Locale.US, "%.1f MB / %s%.1f MB", doneMb, prefix, totalMb)
        } else {
            String.format(Locale.US, "%.1f MB", doneMb)
        }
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
        releaseWifiLock()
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
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "OpenCodeMobile::BootstrapWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    companion object {
        private const val CHANNEL_ID = "opencode_runtime_channel"
        private const val NOTIFICATION_ID = 4096

        private const val MAX_DOWNLOAD_ATTEMPTS = 12
        private const val MAX_SETUP_ATTEMPTS = 10
        private val DOWNLOAD_RETRY_BACKOFF_MS = longArrayOf(2_000L, 4_000L, 6_000L, 10_000L, 15_000L, 20_000L, 30_000L)
        private val SETUP_RETRY_BACKOFF_MS = longArrayOf(3_000L, 5_000L, 8_000L, 12_000L, 15_000L, 20_000L, 25_000L, 30_000L)

        private val APT_GET_SIZE_REGEX = Regex("""^Get:\d+\s+\S+.*\[([\d.]+)\s*(B|kB|MB|GB)\]""", RegexOption.IGNORE_CASE)
        private val APT_NEED_GET_REGEX = Regex("""Need to get\s+(?:[\d.]+\s*(?:B|kB|MB|GB)/)?([\d.]+)\s*(B|kB|MB|GB)""", RegexOption.IGNORE_CASE)

        const val ACTION_START = "com.niooon.opencode.action.START"
        const val ACTION_STOP = "com.niooon.opencode.action.STOP"
        const val ACTION_RESTART = "com.niooon.opencode.action.RESTART"
        const val ACTION_REPAIR = "com.niooon.opencode.action.REPAIR"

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

        fun repair(context: Context) {
            val intent = Intent(context, RuntimeService::class.java).setAction(ACTION_REPAIR)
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
