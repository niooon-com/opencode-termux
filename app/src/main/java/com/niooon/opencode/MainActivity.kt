package com.niooon.opencode

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var bootstrapOverlay: LinearLayout
    private lateinit var floatingControl: FrameLayout
    private lateinit var floatingStatusDot: View
    private lateinit var floatingUpdateDot: View
    private lateinit var setupModeBadge: TextView
    private lateinit var statusText: TextView
    private lateinit var progressPercentText: TextView
    private lateinit var detailText: TextView
    private lateinit var progressMbText: TextView
    private lateinit var backgroundHintText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var retryButton: Button
    private lateinit var toggleLogsButton: Button
    private lateinit var copyLogsButton: Button
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView

    private lateinit var secretStore: SecretStore
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var webViewLoadedUrl: String? = null
    private var logsExpanded = false
    private var currentRuntimeState: RuntimeState = RuntimeState.Idle
    private var availableUpdate: UpdateChecker.Result.Available? = null
    private var updateCheckSummary: String = "v${BuildConfig.VERSION_NAME} · Tap to check"
    private var updateCheckInFlight = false

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        val pending = pendingWebPermissionRequest
        if (pending != null) {
            pendingWebPermissionRequest = null
            if (cameraGranted && isLocalOrigin(pending.origin)) {
                pending.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else {
                pending.deny()
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        cb.onReceiveValue(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        secretStore = SecretStore(RuntimePaths(this).authSecretFile)

        webView = findViewById(R.id.webview)
        bootstrapOverlay = findViewById(R.id.bootstrap_overlay)
        floatingControl = findViewById(R.id.floating_control)
        floatingStatusDot = findViewById(R.id.floating_status_dot)
        floatingUpdateDot = findViewById(R.id.floating_update_dot)
        setupModeBadge = findViewById(R.id.setup_mode_badge)
        statusText = findViewById(R.id.status_text)
        progressPercentText = findViewById(R.id.progress_percent_text)
        detailText = findViewById(R.id.detail_text)
        progressMbText = findViewById(R.id.progress_mb_text)
        backgroundHintText = findViewById(R.id.background_hint_text)
        progressBar = findViewById(R.id.progress_bar)
        retryButton = findViewById(R.id.retry_button)
        toggleLogsButton = findViewById(R.id.toggle_logs_button)
        copyLogsButton = findViewById(R.id.copy_logs_button)
        logScroll = findViewById(R.id.log_scroll)
        logText = findViewById(R.id.log_text)

        configureWebView()
        bindControls()
        requestAppPermissionsIfNeeded()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        observeRuntimeState()
        RuntimeService.start(this)
        checkForUpdatesAsync(userInitiated = false)
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestAppPermissionsIfNeeded() {
        val missing = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted) {
                missing.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (!hasCameraPermission()) {
            missing.add(Manifest.permission.CAMERA)
        }
        if (missing.isNotEmpty()) {
            runtimePermissionsLauncher.launch(missing.toTypedArray())
        }
    }

    private fun isLocalOrigin(origin: Uri?): Boolean {
        if (origin == null) return false
        val scheme = origin.scheme?.lowercase() ?: return false
        val host = origin.host?.lowercase() ?: return false
        val port = origin.port
        return scheme == "http" &&
            (host == RuntimePaths.OPENCODE_HOST || host == "localhost") &&
            (port == RuntimePaths.PROXY_PORT || port == RuntimePaths.OPENCODE_PORT)
    }

    private fun openInChromeWindow(uri: Uri) {
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return
        }
        val darkColors = CustomTabColorSchemeParams.Builder()
            .setToolbarColor(Color.parseColor("#0B0F14"))
            .setSecondaryToolbarColor(Color.parseColor("#121922"))
            .setNavigationBarColor(Color.parseColor("#0B0F14"))
            .build()

        val customTabsIntent = CustomTabsIntent.Builder()
            .setColorScheme(CustomTabsIntent.COLOR_SCHEME_DARK)
            .setDefaultColorSchemeParams(darkColors)
            .setShowTitle(true)
            .setShareState(CustomTabsIntent.SHARE_STATE_ON)
            .build()

        try {
            customTabsIntent.launchUrl(this, uri)
        } catch (_: Throwable) {
            // Fallback to default browser if no Custom Tabs provider is installed.
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.setBackgroundColor(Color.parseColor("#0B0F14"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                // Strictly answer auth challenges for the local loopback OpenCode server only.
                if (host == RuntimePaths.OPENCODE_HOST || host == "localhost") {
                    handler?.proceed(
                        RuntimePaths.OPENCODE_USERNAME,
                        secretStore.getOrCreateServerPassword()
                    )
                } else {
                    handler?.cancel()
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return true
                val scheme = uri.scheme?.lowercase() ?: return true

                if (isLocalOrigin(uri)) {
                    return false
                }

                // Open external HTTPS links inside an in-app Chrome Custom Tab window.
                if (scheme == "https") {
                    openInChromeWindow(uri)
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                // Only grant camera access to the local loopback OpenCode origin.
                if (!isLocalOrigin(request.origin)) {
                    request.deny()
                    return
                }
                val wantsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                if (!wantsCamera) {
                    request.deny()
                    return
                }
                if (hasCameraPermission()) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                } else {
                    pendingWebPermissionRequest?.deny()
                    pendingWebPermissionRequest = request
                    runtimePermissionsLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (pendingWebPermissionRequest == request) {
                    pendingWebPermissionRequest = null
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: return false
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Throwable) {
                    filePathCallback = null
                    false
                }
            }
        }
    }

    private fun bindControls() {
        retryButton.setOnClickListener {
            retryButton.visibility = View.GONE
            RuntimeService.restart(this)
        }

        toggleLogsButton.setOnClickListener {
            logsExpanded = !logsExpanded
            logScroll.visibility = if (logsExpanded) View.VISIBLE else View.GONE
            toggleLogsButton.text = getString(
                if (logsExpanded) R.string.action_hide_logs else R.string.action_logs
            )
            if (logsExpanded) {
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        copyLogsButton.setOnClickListener {
            copyLogsToClipboard()
        }

        floatingControl.setOnClickListener {
            showRuntimeDialog()
        }
    }

    private fun observeRuntimeState() {
        lifecycleScope.launch {
            RuntimeStateHub.state.collectLatest { state ->
                currentRuntimeState = state
                renderState(state)
            }
        }
        lifecycleScope.launch {
            RuntimeStateHub.logs.collectLatest { lines ->
                logText.text = lines.takeLast(80).joinToString("\n")
                if (logsExpanded) {
                    logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
    }

    private fun renderState(state: RuntimeState) {
        when (state) {
            is RuntimeState.Idle -> {
                showOverlay("Starting runtime...", "Waiting for background service", indeterminate = true, showRetry = false)
                setStatusDotColor("#94A3B8")
            }

            is RuntimeState.Checking -> {
                showOverlay("Preparing Ubuntu environment", state.detail, indeterminate = true, showRetry = false)
                setStatusDotColor("#F59E0B")
            }

            is RuntimeState.DownloadingRootfs -> {
                val mbText = formatMbReadout(state.downloadedMb, state.totalMb, isEstimate = false)
                showOverlay(
                    title = "Downloading Ubuntu 24.04",
                    detail = state.detail,
                    indeterminate = state.totalMb <= 0.0,
                    progress = state.percent,
                    showRetry = false,
                    badgeText = "DOWNLOAD",
                    mbText = mbText,
                    showBackgroundHint = true
                )
                setStatusDotColor("#38BDF8")
            }

            is RuntimeState.ExtractingRootfs -> {
                showOverlay(
                    title = "Extracting Ubuntu filesystem",
                    detail = state.detail,
                    indeterminate = false,
                    progress = state.percent,
                    showRetry = false,
                    badgeText = "EXTRACTING",
                    showBackgroundHint = true
                )
                setStatusDotColor("#38BDF8")
            }

            is RuntimeState.InstallingTools -> {
                val isDet = state.percent >= 0
                val mbText = formatMbReadout(state.downloadedMb, state.totalMb, isEstimate = state.isEstimate)
                val title = if (state.isDeltaUpdate) "Updating tools & features" else "Setting up tools & OpenCode"
                val badge = if (state.isDeltaUpdate) "UPDATE" else "SETUP"
                showOverlay(
                    title = title,
                    detail = state.detail,
                    indeterminate = !isDet,
                    progress = if (isDet) state.percent else 0,
                    showRetry = false,
                    badgeText = badge,
                    mbText = mbText,
                    showBackgroundHint = true
                )
                setStatusDotColor("#38BDF8")
            }

            is RuntimeState.StartingServer -> {
                showOverlay("Connecting to OpenCode", state.detail, indeterminate = true, showRetry = false)
                setStatusDotColor("#F59E0B")
            }

            is RuntimeState.Ready -> {
                bootstrapOverlay.visibility = View.GONE
                webView.visibility = View.VISIBLE
                floatingControl.visibility = View.VISIBLE
                setStatusDotColor("#10B981")

                if (webViewLoadedUrl != state.url) {
                    webViewLoadedUrl = state.url
                    webView.loadUrl(state.url)
                }
            }

            is RuntimeState.Error -> {
                showOverlay(
                    title = state.message,
                    detail = state.detail,
                    indeterminate = false,
                    progress = 0,
                    showRetry = true,
                    badgeText = "ERROR",
                    showBackgroundHint = false
                )
                setStatusDotColor("#EF4444")
            }
        }
    }

    private fun formatMbReadout(downloadedMb: Double, totalMb: Double, isEstimate: Boolean): String {
        if (downloadedMb < 0.0 && totalMb <= 0.0) return ""
        val done = downloadedMb.coerceAtLeast(0.0)
        return if (totalMb > 0.0) {
            val prefix = if (isEstimate) "~" else ""
            String.format(java.util.Locale.US, "%.1f / %s%.1f MB", done, prefix, totalMb)
        } else {
            String.format(java.util.Locale.US, "%.1f MB", done)
        }
    }

    private fun showOverlay(
        title: String,
        detail: String,
        indeterminate: Boolean,
        progress: Int = 0,
        showRetry: Boolean,
        badgeText: String = "SETUP",
        mbText: String = "",
        showBackgroundHint: Boolean = false
    ) {
        bootstrapOverlay.visibility = View.VISIBLE
        floatingControl.visibility = View.GONE
        setupModeBadge.text = badgeText
        statusText.text = title
        detailText.text = detail
        progressBar.isIndeterminate = indeterminate
        if (!indeterminate) {
            val clamped = progress.coerceIn(0, 100)
            progressBar.progress = clamped
            progressPercentText.text = "$clamped%"
            progressPercentText.visibility = View.VISIBLE
        } else {
            progressPercentText.visibility = View.GONE
        }
        if (mbText.isNotEmpty()) {
            progressMbText.text = mbText
            progressMbText.visibility = View.VISIBLE
        } else {
            progressMbText.visibility = View.GONE
        }
        backgroundHintText.visibility = if (showBackgroundHint) View.VISIBLE else View.GONE
        retryButton.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    private fun setStatusDotColor(hex: String) {
        val drawable = floatingStatusDot.background?.mutate()
        if (drawable is GradientDrawable) {
            drawable.setColor(Color.parseColor(hex))
        }
    }

    private fun checkForUpdatesAsync(userInitiated: Boolean, onUpdated: (() -> Unit)? = null) {
        if (updateCheckInFlight) return
        updateCheckInFlight = true
        if (userInitiated) {
            updateCheckSummary = "Checking GitHub..."
            onUpdated?.invoke()
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                UpdateChecker.checkForUpdate(BuildConfig.VERSION_NAME)
            }
            updateCheckInFlight = false
            when (result) {
                is UpdateChecker.Result.Available -> {
                    availableUpdate = result
                    updateCheckSummary = "v${result.latestVersion} available"
                    floatingUpdateDot.visibility = View.VISIBLE
                    floatingControl.alpha = 0.72f
                    if (userInitiated) {
                        Toast.makeText(
                            this@MainActivity,
                            "Update v${result.latestVersion} is available!",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                is UpdateChecker.Result.UpToDate -> {
                    availableUpdate = null
                    updateCheckSummary = "v${result.currentVersion} · Up to date"
                    floatingUpdateDot.visibility = View.GONE
                    floatingControl.alpha = 0.38f
                    if (userInitiated) {
                        Toast.makeText(
                            this@MainActivity,
                            "You are on the latest version (v${result.currentVersion})",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                is UpdateChecker.Result.Failed -> {
                    updateCheckSummary = "Tap to retry check"
                    if (userInitiated) {
                        Toast.makeText(
                            this@MainActivity,
                            "Could not check updates right now",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            onUpdated?.invoke()
        }
    }

    private fun showRuntimeDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_runtime_controls, null)
        dialog.setContentView(view)

        val subtitle = view.findViewById<TextView>(R.id.dialog_subtitle)
        val statusLabel = view.findViewById<TextView>(R.id.dialog_status_label)
        val statusDot = view.findViewById<View>(R.id.dialog_status_dot)
        val statusBadge = view.findViewById<LinearLayout>(R.id.dialog_status_badge)
        val updateBanner = view.findViewById<LinearLayout>(R.id.update_banner)
        val updateBannerTitle = view.findViewById<TextView>(R.id.update_banner_title)
        val updateBannerSubtitle = view.findViewById<TextView>(R.id.update_banner_subtitle)
        val batteryStatusText = view.findViewById<TextView>(R.id.battery_status_text)
        val batteryIconChip = view.findViewById<FrameLayout>(R.id.battery_icon_chip)
        val batteryIcon = view.findViewById<ImageView>(R.id.battery_icon)
        val updateCheckSubtitle = view.findViewById<TextView>(R.id.update_check_subtitle)

        subtitle.text = "Ubuntu 24.04 · arm64 · v${BuildConfig.VERSION_NAME}"
        val (labelText, accentHex, bgHex, borderHex) = when (currentRuntimeState) {
            is RuntimeState.Ready -> arrayOf("Running", "#10B981", "#1A10B981", "#4010B981")
            is RuntimeState.Error -> arrayOf("Error", "#EF4444", "#1AEF4444", "#40EF4444")
            is RuntimeState.Idle -> arrayOf("Stopped", "#94A3B8", "#1A94A3B8", "#4094A3B8")
            else -> arrayOf("Starting", "#F59E0B", "#1AF59E0B", "#40F59E0B")
        }
        statusLabel.text = labelText
        statusLabel.setTextColor(Color.parseColor(accentHex))
        (statusDot.background?.mutate() as? GradientDrawable)?.setColor(Color.parseColor(accentHex))
        (statusBadge.background?.mutate() as? GradientDrawable)?.apply {
            setColor(Color.parseColor(bgHex))
            setStroke((1 * resources.displayMetrics.density).toInt(), Color.parseColor(borderHex))
        }

        fun refreshDynamicCards() {
            val update = availableUpdate
            if (update != null) {
                updateBanner.visibility = View.VISIBLE
                updateBannerTitle.text = "Update Available · v${update.latestVersion}"
                updateBannerSubtitle.text = "Same signature · updates directly"
                updateBanner.setOnClickListener {
                    if (UpdateChecker.isAllowedReleaseUrl(update.releaseUrl)) {
                        dialog.dismiss()
                        openInChromeWindow(Uri.parse(update.releaseUrl))
                    }
                }
            } else {
                updateBanner.visibility = View.GONE
            }

            updateCheckSubtitle.text = updateCheckSummary

            val unrestricted = MaintenanceHelper.isBatteryOptimizationIgnored(this)
            if (unrestricted) {
                batteryStatusText.text = "Unrestricted"
                batteryStatusText.setTextColor(Color.parseColor("#10B981"))
                batteryIconChip.setBackgroundResource(R.drawable.bg_icon_chip_emerald)
                batteryIcon.setColorFilter(Color.parseColor("#10B981"))
            } else {
                batteryStatusText.text = "Optimized · tap"
                batteryStatusText.setTextColor(Color.parseColor("#F59E0B"))
                batteryIconChip.setBackgroundResource(R.drawable.bg_icon_chip_amber)
                batteryIcon.setColorFilter(Color.parseColor("#F59E0B"))
            }
        }

        refreshDynamicCards()

        view.findViewById<View>(R.id.row_reload).setOnClickListener {
            dialog.dismiss()
            webView.reload()
        }
        view.findViewById<View>(R.id.row_logs).setOnClickListener {
            dialog.dismiss()
            showLogsDialog()
        }
        view.findViewById<View>(R.id.tile_battery).setOnClickListener {
            dialog.dismiss()
            MaintenanceHelper.openBatteryOptimizationSettings(this)
            Toast.makeText(
                this,
                "Set OpenCode to Unrestricted to prevent background stops",
                Toast.LENGTH_LONG
            ).show()
        }
        view.findViewById<View>(R.id.tile_clear_cache).setOnClickListener {
            dialog.dismiss()
            val paths = RuntimePaths(this)
            val preservePartial = !paths.rootfsReadyStamp.exists()
            lifecycleScope.launch {
                val freed = withContext(Dispatchers.IO) {
                    MaintenanceHelper.clearSafeCaches(paths, preserveRootfsPartial = preservePartial)
                }
                val formatted = MaintenanceHelper.formatBytes(freed)
                RuntimeStateHub.log("Cleared temporary apt/npm cache ($formatted freed).")
                Toast.makeText(
                    this@MainActivity,
                    "Cleared cache · $formatted freed",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        view.findViewById<View>(R.id.tile_repair).setOnClickListener {
            dialog.dismiss()
            showRepairConfirmDialog()
        }
        view.findViewById<View>(R.id.tile_check_updates).setOnClickListener {
            checkForUpdatesAsync(userInitiated = true) {
                if (dialog.isShowing) {
                    refreshDynamicCards()
                }
            }
        }
        view.findViewById<View>(R.id.row_restart).setOnClickListener {
            dialog.dismiss()
            webViewLoadedUrl = null
            RuntimeService.restart(this)
        }
        view.findViewById<View>(R.id.row_stop).setOnClickListener {
            dialog.dismiss()
            webViewLoadedUrl = null
            RuntimeService.stop(this)
        }
        view.findViewById<View>(R.id.btn_dialog_close).setOnClickListener {
            dialog.dismiss()
        }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.72f)
            val width = (resources.displayMetrics.widthPixels * 0.90).toInt()
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
    }

    private fun showRepairConfirmDialog() {
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Repair Ubuntu Setup")
            .setMessage(
                "This safely repairs interrupted packages (dpkg/apt), checks required tools, and restarts OpenCode. Your /root/workspace files and chats will NOT be deleted."
            )
            .setNegativeButton(R.string.action_close, null)
            .setPositiveButton("Repair Now") { _, _ ->
                webViewLoadedUrl = null
                RuntimeService.repair(this)
            }
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(Color.parseColor("#0E141C"))
                setStroke((1 * resources.displayMetrics.density).toInt(), Color.parseColor("#243244"))
                cornerRadius = 20f * resources.displayMetrics.density
            }
        )
    }

    private fun showLogsDialog() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F14"))
        }
        val tv = TextView(this).apply {
            text = RuntimeStateHub.logs.value.joinToString("\n").ifEmpty { "No logs yet." }
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.parseColor("#0B0F14"))
            setTextIsSelectable(true)
            setPadding(32, 24, 32, 24)
        }
        scroll.addView(tv)
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Runtime Logs")
            .setView(scroll)
            .setNeutralButton(R.string.action_copy_logs) { _, _ ->
                copyLogsToClipboard()
            }
            .setPositiveButton(R.string.action_close, null)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(Color.parseColor("#111720"))
                setStroke((1 * resources.displayMetrics.density).toInt(), Color.parseColor("#233042"))
                cornerRadius = 18f * resources.displayMetrics.density
            }
        )
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyLogsToClipboard() {
        val text = RuntimeStateHub.logs.value.joinToString("\n")
        if (text.isBlank()) {
            Toast.makeText(this, "No logs to copy yet", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OpenCode Logs", text))
        Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = null
        filePathCallback?.onReceiveValue(null)
        webView.destroy()
        super.onDestroy()
    }
}
