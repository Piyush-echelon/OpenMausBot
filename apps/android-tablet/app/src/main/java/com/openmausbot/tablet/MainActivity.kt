package com.openmausbot.tablet

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.openmausbot.tablet.OpenMausBotServerService.EngineState
import com.openmausbot.tablet.databinding.ActivityMainBinding
import com.openmausbot.tablet.databinding.ItemSavedServerBinding
import java.util.concurrent.Executors
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val executor = Executors.newSingleThreadExecutor()

    private var currentServerUrl: String? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var waitingForLocalEngine = false

    private val engineListener = OpenMausBotServerService.StateListener { state, message ->
        runOnUiThread { handleEngineState(state, message) }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Notification denial does not block the embedded server. */ }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val request = pendingPermissionRequest ?: return@registerForActivityResult
        pendingPermissionRequest = null
        val grantedResources = mutableListOf<String>()
        for (resource in request.resources) {
            when (resource) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                    if (grants[Manifest.permission.RECORD_AUDIO] == true || hasPermission(Manifest.permission.RECORD_AUDIO)) {
                        grantedResources.add(resource)
                    }
                }
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    if (grants[Manifest.permission.CAMERA] == true || hasPermission(Manifest.permission.CAMERA)) {
                        grantedResources.add(resource)
                    }
                }
            }
        }
        if (grantedResources.isNotEmpty()) {
            request.grant(grantedResources.toTypedArray())
        } else {
            request.deny()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyConnectCardWidth()
        applyKeepScreenAwake(ServerConfig.isKeepScreenAwake(this))
        configureWebView()
        wireConnectUi()
        wireBackNavigation()
        OpenMausBotServerService.addListener(engineListener)

        val deepLinkUrl = extractDeepLinkUrl(intent)
        val lastUrl = ServerConfig.getLastUrl(this)
        when {
            deepLinkUrl != null -> connectWithHealthCheck(deepLinkUrl, ServerConfig.defaultLabelForUrl(deepLinkUrl))
            lastUrl != null && lastUrl != OpenMausBotServerService.LOCAL_SERVER_URL -> {
                binding.urlInput.setText(lastUrl)
                openWorkspace(lastUrl)
            }
            OpenMausBotServerService.hasEmbeddedRuntime(this) -> startEmbeddedEngineAndOpen()
            lastUrl != null -> {
                binding.urlInput.setText(lastUrl)
                openWorkspace(lastUrl)
            }
            else -> showConnectHub()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val deepLinkUrl = extractDeepLinkUrl(intent) ?: return
        connectWithHealthCheck(deepLinkUrl, ServerConfig.defaultLabelForUrl(deepLinkUrl))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyConnectCardWidth()
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        OpenMausBotServerService.removeListener(engineListener)
        executor.shutdownNow()
        binding.webView.stopLoading()
        binding.webView.destroy()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val ctrl = event.isCtrlPressed
            val shift = event.isShiftPressed
            if (event.keyCode == KeyEvent.KEYCODE_F5 || (ctrl && !shift && event.keyCode == KeyEvent.KEYCODE_R)) {
                if (binding.workspaceContainer.visibility == View.VISIBLE) {
                    binding.webView.reload()
                    return true
                }
            }
            if (ctrl && shift && event.keyCode == KeyEvent.KEYCODE_S) {
                showConnectHub()
                return true
            }
            if (ctrl && shift && event.keyCode == KeyEvent.KEYCODE_K) {
                toggleKeepScreenAwake()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startEmbeddedEngineAndOpen() {
        requestNotificationsIfNeeded()
        waitingForLocalEngine = true
        ServerConfig.setLastUrl(this, OpenMausBotServerService.LOCAL_SERVER_URL)
        binding.connectContainer.visibility = View.GONE
        binding.workspaceContainer.visibility = View.GONE
        binding.startupOverlay.visibility = View.VISIBLE
        binding.startupSpinner.visibility = View.VISIBLE
        binding.startupActions.visibility = View.GONE
        binding.startupStatus.setText(R.string.startup_subtitle)
        OpenMausBotServerService.start(this)
    }

    private fun handleEngineState(state: EngineState, message: String) {
        if (!waitingForLocalEngine) return
        when (state) {
            EngineState.STARTING -> {
                binding.startupSpinner.visibility = View.VISIBLE
                binding.startupActions.visibility = View.GONE
                binding.startupStatus.text = message.ifBlank { getString(R.string.startup_subtitle) }
            }
            EngineState.READY -> {
                waitingForLocalEngine = false
                binding.startupOverlay.visibility = View.GONE
                openWorkspace(OpenMausBotServerService.LOCAL_SERVER_URL)
            }
            EngineState.ERROR -> {
                binding.startupSpinner.visibility = View.GONE
                binding.startupActions.visibility = View.VISIBLE
                binding.startupStatus.text = message.ifBlank { getString(R.string.engine_error_title) }
            }
            EngineState.STOPPED -> Unit
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun applyConnectCardWidth() {
        val density = resources.displayMetrics.density
        val maxPx = (720f * density).toInt()
        val horizontalPaddingPx = (56f * density).toInt()
        val availablePx = (resources.displayMetrics.widthPixels - horizontalPaddingPx).coerceAtLeast(320)
        binding.connectCard.layoutParams = binding.connectCard.layoutParams.apply {
            width = min(availablePx, maxPx)
        }
    }

    private fun wireConnectUi() {
        binding.termuxPresetCard.setOnClickListener {
            if (OpenMausBotServerService.hasEmbeddedRuntime(this)) {
                startEmbeddedEngineAndOpen()
            } else {
                connectWithHealthCheck(ServerConfig.TERMUX_LOCAL_URL, "This tablet (Termux)")
            }
        }
        binding.termuxGuideButton.setOnClickListener {
            showTermuxGuide()
        }
        binding.connectButton.setOnClickListener {
            submitManualUrl()
        }
        binding.urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                submitManualUrl()
                true
            } else {
                false
            }
        }
        binding.controlsFab.setOnClickListener {
            showTabletControlsMenu()
        }
        binding.startupRetryButton.setOnClickListener {
            waitingForLocalEngine = true
            binding.startupSpinner.visibility = View.VISIBLE
            binding.startupActions.visibility = View.GONE
            binding.startupStatus.setText(R.string.startup_subtitle)
            OpenMausBotServerService.restart(this)
        }
        binding.startupLogsButton.setOnClickListener { showServerLogsDialog() }
        binding.startupRemoteButton.setOnClickListener {
            waitingForLocalEngine = false
            showConnectHub()
        }
        refreshSavedServers()
    }

    private fun wireBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (binding.workspaceContainer.visibility == View.VISIBLE && binding.webView.canGoBack()) {
                        binding.webView.goBack()
                    } else if (binding.workspaceContainer.visibility == View.VISIBLE) {
                        showConnectHub()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val webView = binding.webView
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            textZoom = ServerConfig.getTextZoom(this@MainActivity)
            userAgentString = "$userAgentString OpenMausBotTablet/0.1.217"
        }

        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.omb_bg))

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val targetUri = request.url
                val baseUri = currentServerUrl?.let { Uri.parse(it) }
                if (isSameOrigin(targetUri, baseUri)) {
                    return false
                }
                openExternalUrl(targetUri)
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.webProgress.progress = newProgress
                binding.webProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                val hit = view.hitTestResult.extra ?: return false
                openExternalUrl(Uri.parse(hit))
                return false
            }

            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params.createIntent()
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val needed = mutableListOf<String>()
                for (resource in request.resources) {
                    when (resource) {
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                                needed.add(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                            if (!hasPermission(Manifest.permission.CAMERA)) {
                                needed.add(Manifest.permission.CAMERA)
                            }
                        }
                    }
                }
                if (needed.isEmpty()) {
                    request.grant(request.resources)
                } else {
                    pendingPermissionRequest?.deny()
                    pendingPermissionRequest = request
                    mediaPermissionLauncher.launch(needed.toTypedArray())
                }
            }
        }

        webView.setDownloadListener(
            DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                try {
                    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val request = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimeType)
                        setTitle(fileName)
                        addRequestHeader("User-Agent", userAgent)
                        CookieManager.getInstance().getCookie(url)?.let { cookie ->
                            addRequestHeader("Cookie", cookie)
                        }
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                    }
                    val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    manager.enqueue(request)
                    Toast.makeText(this, getString(R.string.download_started, fileName), Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                    openExternalUrl(Uri.parse(url))
                }
            },
        )
    }

    private fun submitManualUrl() {
        val raw = binding.urlInput.text?.toString().orEmpty()
        val normalized = ServerConfig.normalizeUrl(raw)
        if (normalized == null) {
            showStatus(getString(R.string.invalid_url), isError = true)
            return
        }
        val label = binding.nameInput.text?.toString()?.trim().orEmpty()
        connectWithHealthCheck(normalized, label.ifBlank { ServerConfig.defaultLabelForUrl(normalized) })
    }

    private fun connectWithHealthCheck(url: String, label: String) {
        if (ServerConfig.isPlainHttpRemote(url)) {
            showStatus(getString(R.string.http_warning), isError = false)
        } else {
            showStatus(getString(R.string.connecting, url), isError = false)
        }
        binding.connectButton.isEnabled = false

        executor.execute {
            val result = ServerHealthChecker.check(url)
            runOnUiThread {
                binding.connectButton.isEnabled = true
                if (result.ok) {
                    binding.statusText.visibility = View.GONE
                    ServerConfig.saveServer(this, label, url)
                    refreshSavedServers()
                    openWorkspace(url)
                } else {
                    showStatus(getString(R.string.health_failed, url, result.detail), isError = true)
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.connect_title)
                        .setMessage(getString(R.string.health_failed, url, result.detail))
                        .setNegativeButton(R.string.cancel, null)
                        .setNeutralButton(R.string.termux_setup_button) { _, _ -> showTermuxGuide() }
                        .setPositiveButton(R.string.connect_anyway) { _, _ ->
                            ServerConfig.saveServer(this, label, url)
                            refreshSavedServers()
                            openWorkspace(url)
                        }
                        .show()
                }
            }
        }
    }

    private fun openWorkspace(url: String) {
        currentServerUrl = url
        binding.startupOverlay.visibility = View.GONE
        binding.connectContainer.visibility = View.GONE
        binding.workspaceContainer.visibility = View.VISIBLE
        if (url == OpenMausBotServerService.LOCAL_SERVER_URL && !LocalBrowserSession.hasSessionCookie(url)) {
            executor.execute {
                val result = runCatching { LocalBrowserSession.ensurePaired(url) }
                runOnUiThread {
                    if (currentServerUrl != url) return@runOnUiThread
                    result.onFailure {
                        Toast.makeText(
                            this,
                            it.message ?: "Failed to sign in to local server",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    binding.webView.loadUrl(url)
                }
            }
            return
        }
        if (binding.webView.url?.startsWith(url) != true) {
            binding.webView.loadUrl(url)
        }
    }

    private fun showConnectHub() {
        waitingForLocalEngine = false
        refreshSavedServers()
        binding.startupOverlay.visibility = View.GONE
        binding.workspaceContainer.visibility = View.GONE
        binding.connectContainer.visibility = View.VISIBLE
        currentServerUrl?.let { binding.urlInput.setText(it) }
    }

    private fun refreshSavedServers() {
        val servers = ServerConfig.loadServers(this)
        binding.savedServersContainer.removeAllViews()
        binding.emptyServersText.visibility = if (servers.isEmpty()) View.VISIBLE else View.GONE
        for (server in servers) {
            val row = ItemSavedServerBinding.inflate(layoutInflater, binding.savedServersContainer, false)
            row.serverName.text = server.name
            row.serverUrl.text = server.url
            row.root.setOnClickListener {
                connectWithHealthCheck(server.url, server.name)
            }
            row.removeButton.setOnClickListener {
                ServerConfig.removeServer(this, server.url)
                refreshSavedServers()
            }
            binding.savedServersContainer.addView(row.root)
        }
    }

    private fun showTabletControlsMenu() {
        val awake = ServerConfig.isKeepScreenAwake(this)
        val zoom = ServerConfig.getTextZoom(this)
        val cuaOn = MausAccessibilityService.isEnabled()
        val hasLocal = OpenMausBotServerService.hasEmbeddedRuntime(this)

        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (hasLocal) {
            entries.add(getString(R.string.action_use_local_engine) to { startEmbeddedEngineAndOpen() })
            entries.add(getString(R.string.action_restart_engine) to {
                waitingForLocalEngine = true
                binding.workspaceContainer.visibility = View.GONE
                binding.startupOverlay.visibility = View.VISIBLE
                binding.startupSpinner.visibility = View.VISIBLE
                binding.startupActions.visibility = View.GONE
                OpenMausBotServerService.restart(this)
            })
            entries.add(getString(R.string.action_server_logs) to { showServerLogsDialog() })
        }
        entries.add(
            getString(if (cuaOn) R.string.action_cua_on else R.string.action_cua_off) to {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
        )
        entries.add(getString(R.string.action_remote_server) to { showConnectHub() })
        entries.add(getString(R.string.action_reload) to { binding.webView.reload() })
        entries.add(getString(R.string.action_open_browser) to {
            currentServerUrl?.let { openExternalUrl(Uri.parse(binding.webView.url ?: it)) }
        })
        entries.add(getString(R.string.action_copy_url) to {
            copyToClipboard("OpenMausBot URL", binding.webView.url ?: currentServerUrl.orEmpty())
        })
        entries.add(
            getString(if (awake) R.string.action_keep_awake_on else R.string.action_keep_awake_off) to {
                toggleKeepScreenAwake()
            },
        )
        entries.add(getString(R.string.action_zoom, zoom) to { showZoomPicker() })
        entries.add(getString(R.string.action_termux_guide) to { showTermuxGuide() })

        val labels = entries.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(currentServerUrl ?: getString(R.string.app_name))
            .setItems(labels) { _, which -> entries[which].second() }
            .show()
    }

    private fun showServerLogsDialog() {
        val logs = OpenMausBotServerService.recentLogs()
        val scroll = ScrollView(this)
        val textView = TextView(this).apply {
            text = logs
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(48, 32, 48, 32)
            setTextIsSelectable(true)
        }
        scroll.addView(textView)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_server_logs)
            .setView(scroll)
            .setNeutralButton(R.string.copy_command) { _, _ -> copyToClipboard("OpenMausBot logs", logs) }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun showZoomPicker() {
        val levels = intArrayOf(85, 95, 100, 110, 125, 140)
        val labels = levels.map { "$it%" }.toTypedArray()
        val current = levels.indexOf(ServerConfig.getTextZoom(this)).takeIf { it >= 0 } ?: 2
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.action_zoom, ServerConfig.getTextZoom(this)))
            .setSingleChoiceItems(labels, current) { dialog, idx ->
                val zoom = levels[idx]
                ServerConfig.setTextZoom(this, zoom)
                binding.webView.settings.textZoom = zoom
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showTermuxGuide() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.termux_guide_title)
            .setMessage(R.string.termux_guide_body)
            .setNeutralButton(R.string.copy_command) { _, _ ->
                copyToClipboard("Termux setup", ServerConfig.TERMUX_SETUP_COMMAND)
            }
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun toggleKeepScreenAwake() {
        val next = !ServerConfig.isKeepScreenAwake(this)
        ServerConfig.setKeepScreenAwake(this, next)
        applyKeepScreenAwake(next)
        Toast.makeText(
            this,
            getString(if (next) R.string.action_keep_awake_on else R.string.action_keep_awake_off),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun applyKeepScreenAwake(awake: Boolean) {
        if (awake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun showStatus(message: String, isError: Boolean) {
        binding.statusText.text = message
        binding.statusText.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.omb_error else R.color.omb_warning),
        )
        binding.statusText.visibility = View.VISIBLE
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, R.string.copied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun openExternalUrl(uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            try {
                CustomTabsIntent.Builder().build().launchUrl(this, uri)
                return
            } catch (_: Exception) {
                // Fall back to default viewer below.
            }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            // Ignore unhandleable URIs cleanly.
        }
    }

    private fun isSameOrigin(target: Uri, base: Uri?): Boolean {
        if (base == null) return false
        return target.scheme.equals(base.scheme, ignoreCase = true) &&
            target.host.equals(base.host, ignoreCase = true) &&
            effectivePort(target) == effectivePort(base)
    }

    private fun effectivePort(uri: Uri): Int {
        if (uri.port != -1) return uri.port
        return if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun extractDeepLinkUrl(intent: Intent?): String? {
        val data = intent?.data ?: return null
        if (data.scheme != "openmausbot" || data.host != "connect") return null
        return data.getQueryParameter("url")?.let { ServerConfig.normalizeUrl(it) }
    }
}
