// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.whisp.data.DlsiteLoginRequired
import app.whisp.data.DlsiteSession
import app.whisp.system.AppLockAuthenticator
import app.whisp.ui.Cream
import app.whisp.ui.Ink
import app.whisp.ui.Muted
import app.whisp.ui.WhispIcons
import app.whisp.ui.WhispTheme
import app.whisp.ui.WindowExperiencePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Official pages own the login form; the app receives only the completed session. */
class DlsiteLoginActivity : ComponentActivity() {
    companion object {
        const val SOURCE = "dlsite-source"
        private const val BROWSER_STATE = "dlsite-browser-state"
        private const val SESSION_READY = "dlsite-session-ready"
        private const val PROCESS_SESSION = "dlsite-process-session"
        private const val BACKGROUNDED_AT_ELAPSED = "dlsite-backgrounded-at-elapsed"
        private const val LOGIN_URL = "https://play.dlsite.com/login/?to=%2Flibrary"
        private var activeInstanceId = 0L
        private var nextInstanceId = 0L
    }

    private var instanceId = 0L
    private var browser: WebView? = null
    private var canGoBack by mutableStateOf(false)
    private var checking by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var pageLoadError by mutableStateOf(false)
    private var failedPageUrl: String? = null
    private var webViewKey by mutableIntStateOf(0)
    private var socialLogin by mutableStateOf(false)
    private var closing = false
    private var ready by mutableStateOf(false)
    private var backgroundedAtElapsedMs = 0L
    private var relocked by mutableStateOf(false)

    private fun shouldRelockAfterBackground(): Boolean {
        val graph = (application as WhispApp).graph
        if (!graph.settings.hasLoadedSettings) return false
        val effectiveBg =
            graph.appBackgroundedAtElapsedMs.takeIf { it > 0L } ?: backgroundedAtElapsedMs
        val appLockEnabled = graph.settings.settings.value.appLockEnabled
        val deviceSecure = AppLockAuthenticator.isDeviceSecure(this)
        return (graph.pendingAppRelock && appLockEnabled && deviceSecure) ||
            WindowExperiencePolicy.shouldRelockOnResume(
                appLockEnabled = appLockEnabled,
                appLocked = false,
                backgroundedAtElapsedMs = effectiveBg,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                deviceSecure = deviceSecure,
            )
    }

    private fun enforceRelockAndClose() {
        if (relocked || closing) return
        relocked = true
        closing = true
        ready = false
        browser?.stopLoading()
        val graph = (application as WhispApp).graph
        graph.pendingAppRelock = true
        graph.secrets.clearCache()
        graph.sources.clearSensitiveCaches()
        clearWebSession()
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun verify(showFailure: Boolean = false) {
        if (!ready || relocked || checking || closing) return
        val manager = CookieManager.getInstance()
        val snapshot =
            DlsiteSession.fromBrowser(
                DlsiteSession.origins.associateWith { manager.getCookie(it).orEmpty() },
            )
        checking = true
        lifecycleScope.launch {
            try {
                val graph = (application as WhispApp).graph
                val id = graph.sources.acceptDlsiteLogin(snapshot, intent.getStringExtra(SOURCE))
                if (relocked || closing) return@launch
                graph.sync.scheduleScan(id, force = true)
                closing = true
                setResult(RESULT_OK, Intent().putExtra(SOURCE, id))
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: DlsiteLoginRequired) {
                if (showFailure) {
                    pageLoadError = false
                    error = "请先完成官方账号登录"
                }
            } catch (_: kotlinx.serialization.SerializationException) {
                if (showFailure || !pageLoadError) {
                    pageLoadError = false
                    error = "登录验证失败，请重试"
                }
            } catch (e: IllegalArgumentException) {
                if (showFailure || !pageLoadError) {
                    pageLoadError = false
                    error = e.message?.takeIf(String::isNotBlank) ?: "登录验证失败，请重试"
                }
            } catch (_: Exception) {
                if (showFailure || !pageLoadError) {
                    pageLoadError = false
                    error = "登录验证失败，请重试"
                }
            } finally {
                checking = false
            }
        }
    }

    private fun clearWebSession(onCleared: () -> Unit = {}) {
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            onCleared()
        }
    }

    // Official account pages require JavaScript; file access and app bridges are disabled.
    @OptIn(ExperimentalMaterial3Api::class)
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        instanceId = ++nextInstanceId
        activeInstanceId = instanceId
        val graph = (application as WhispApp).graph
        val sameProcess =
            savedInstanceState != null &&
                savedInstanceState.getString(PROCESS_SESSION) == WhispApp.processSessionId
        val recreatedAcrossProcess = savedInstanceState != null && !sameProcess
        backgroundedAtElapsedMs =
            if (sameProcess) savedInstanceState.getLong(BACKGROUNDED_AT_ELAPSED, 0L) else 0L
        if (shouldRelockAfterBackground()) {
            enforceRelockAndClose()
            return
        }
        val restoredBrowser = if (sameProcess) savedInstanceState.getBundle(BROWSER_STATE) else null
        if (recreatedAcrossProcess) {
            lifecycleScope.launch {
                val appLockEnabled = graph.settings.settingsUpdates.first().appLockEnabled
                if (
                    appLockEnabled && AppLockAuthenticator.isDeviceSecure(this@DlsiteLoginActivity)
                ) {
                    enforceRelockAndClose()
                } else {
                    clearWebSession {
                        if (
                            activeInstanceId == instanceId &&
                                !isFinishing &&
                                !isDestroyed &&
                                !relocked
                        ) {
                            ready = true
                        }
                    }
                }
            }
        } else if (sameProcess && savedInstanceState.getBoolean(SESSION_READY)) {
            ready = true
        } else {
            clearWebSession {
                if (activeInstanceId == instanceId && !isFinishing && !isDestroyed && !relocked) {
                    ready = true
                }
            }
        }
        setContent {
            val userSettings by graph.settings.settings.collectAsStateWithLifecycle()
            WhispTheme(
                reduceMotion = userSettings.reduceMotion,
                amoledBlack = userSettings.amoledBlack,
            ) {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = {
                        Column {
                            TopAppBar(
                                colors =
                                    TopAppBarDefaults.topAppBarColors(
                                        containerColor = MaterialTheme.colorScheme.background,
                                    ),
                                navigationIcon = {
                                    IconButton(onClick = { finish() }) {
                                        Icon(
                                            WhispIcons.AutoMirrored.Outlined.ArrowBack,
                                            "返回",
                                            tint = Cream,
                                        )
                                    }
                                },
                                title = {
                                    Column {
                                        Text(
                                            "DLsite 登录",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = Cream,
                                        )
                                        Text(
                                            "login.dlsite.com",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Muted,
                                        )
                                    }
                                },
                                actions = {
                                    TextButton(
                                        enabled = ready && !relocked && !checking,
                                        onClick = { verify(true) },
                                    ) {
                                        Text("完成")
                                    }
                                },
                            )
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                    },
                ) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                        if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                        error?.let {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    it,
                                    Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.error,
                                )
                                TextButton(
                                    onClick = {
                                        val reloadPage = pageLoadError
                                        val targetUrl = failedPageUrl
                                        error = null
                                        pageLoadError = false
                                        failedPageUrl = null
                                        if (reloadPage) {
                                            val view = browser
                                            if (view != null) {
                                                val safeTarget = targetUrl?.takeIf { url ->
                                                    val parsed = url.toUri()
                                                    val host = parsed.host?.lowercase().orEmpty()
                                                    parsed.scheme.equals("https", true) &&
                                                        (host == "dlsite.com" ||
                                                            host.endsWith(".dlsite.com"))
                                                }
                                                val loadTarget =
                                                    safeTarget
                                                        ?: view.url?.takeIf { it.isNotBlank() }
                                                        ?: LOGIN_URL
                                                if (loadTarget == view.url) view.reload()
                                                else view.loadUrl(loadTarget)
                                            } else {
                                                canGoBack = false
                                                webViewKey++
                                            }
                                        } else if (browser == null) {
                                            canGoBack = false
                                            webViewKey++
                                        } else {
                                            verify(true)
                                        }
                                    },
                                ) {
                                    Text("重试")
                                }
                            }
                        }
                        if (ready && !relocked)
                            key(webViewKey) {
                                AndroidView(
                                    modifier = Modifier.weight(1f),
                                    factory = { context ->
                                        WebView(context).apply {
                                            browser = this
                                            setBackgroundColor(Ink.toArgb())
                                            with(settings) {
                                                javaScriptEnabled = true
                                                domStorageEnabled = true
                                                setGeolocationEnabled(false)
                                                cacheMode = WebSettings.LOAD_NO_CACHE
                                                allowFileAccess = false
                                                allowContentAccess = false
                                                if (Build.VERSION.SDK_INT < 30) {
                                                    @Suppress("DEPRECATION")
                                                    allowFileAccessFromFileURLs = false
                                                    @Suppress("DEPRECATION")
                                                    allowUniversalAccessFromFileURLs = false
                                                }
                                                mixedContentMode =
                                                    WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                            }
                                            CookieManager.getInstance()
                                                .setAcceptThirdPartyCookies(this, false)
                                            webViewClient =
                                                object : WebViewClient() {
                                                    private var activeMainFrameUrl: String? =
                                                        LOGIN_URL

                                                    override fun onPageStarted(
                                                        view: WebView,
                                                        url: String?,
                                                        favicon: android.graphics.Bitmap?,
                                                    ) {
                                                        if (!url.isNullOrBlank()) {
                                                            activeMainFrameUrl = url
                                                        }
                                                        if (pageLoadError) {
                                                            pageLoadError = false
                                                            failedPageUrl = null
                                                            error = null
                                                        }
                                                    }

                                                    override fun onReceivedError(
                                                        view: WebView,
                                                        request: WebResourceRequest,
                                                        error: android.webkit.WebResourceError,
                                                    ) {
                                                        if (request.isForMainFrame) {
                                                            pageLoadError = true
                                                            failedPageUrl = request.url?.toString()
                                                            this@DlsiteLoginActivity.error =
                                                                "登录页加载失败，请检查网络后重试"
                                                        }
                                                    }

                                                    override fun onRenderProcessGone(
                                                        view: WebView,
                                                        detail:
                                                            android.webkit.RenderProcessGoneDetail,
                                                    ): Boolean {
                                                        if (browser === view) {
                                                            browser = null
                                                            canGoBack = false
                                                        }
                                                        view.tag = "destroyed"
                                                        (view.parent as? ViewGroup)?.removeView(
                                                            view,
                                                        )
                                                        try {
                                                            view.destroy()
                                                        } catch (_: Exception) {}
                                                        pageLoadError = false
                                                        failedPageUrl = null
                                                        this@DlsiteLoginActivity.error =
                                                            "登录页渲染进程异常退出，请点击重试重新加载"
                                                        return true
                                                    }

                                                    override fun onReceivedSslError(
                                                        view: WebView,
                                                        handler: SslErrorHandler,
                                                        error: android.net.http.SslError,
                                                    ) {
                                                        handler.cancel()
                                                        val failedUrl = error.url
                                                        val isMainFrame =
                                                            failedUrl == null ||
                                                                failedUrl == activeMainFrameUrl ||
                                                                failedUrl == view.url ||
                                                                view.url.isNullOrBlank()
                                                        if (isMainFrame) {
                                                            pageLoadError = true
                                                            failedPageUrl =
                                                                activeMainFrameUrl
                                                                    ?: view.url
                                                                    ?: LOGIN_URL
                                                            this@DlsiteLoginActivity.error =
                                                                "安全连接验证失败，请检查网络环境"
                                                        }
                                                    }

                                                    override fun shouldOverrideUrlLoading(
                                                        view: WebView,
                                                        request: WebResourceRequest,
                                                    ): Boolean {
                                                        val uri = request.url
                                                        val scheme = uri.scheme?.lowercase()
                                                        val host = uri.host?.lowercase().orEmpty()
                                                        if (
                                                            scheme == "https" &&
                                                                (host == "dlsite.com" ||
                                                                    host.endsWith(".dlsite.com"))
                                                        ) {
                                                            if (request.isForMainFrame) {
                                                                activeMainFrameUrl = uri.toString()
                                                            }
                                                            return false
                                                        }
                                                        if (request.isForMainFrame)
                                                            socialLogin = true
                                                        return true
                                                    }

                                                    override fun doUpdateVisitedHistory(
                                                        view: WebView,
                                                        url: String?,
                                                        isReload: Boolean,
                                                    ) {
                                                        canGoBack = view.canGoBack()
                                                    }

                                                    override fun onPageFinished(
                                                        view: WebView,
                                                        url: String?,
                                                    ) {
                                                        canGoBack = view.canGoBack()
                                                        if (pageLoadError) return
                                                        val parsed =
                                                            url?.takeIf(String::isNotBlank)?.toUri()
                                                                ?: return
                                                        val path = parsed.path.orEmpty()
                                                        if (
                                                            parsed.scheme.equals("https", true) &&
                                                                parsed.host.equals(
                                                                    "play.dlsite.com",
                                                                    true,
                                                                ) &&
                                                                !path.startsWith("/login")
                                                        ) {
                                                            verify()
                                                        }
                                                    }
                                                }
                                            if (
                                                webViewKey > 0 ||
                                                    restoredBrowser == null ||
                                                    restoreState(restoredBrowser) == null
                                            )
                                                loadUrl(LOGIN_URL)
                                        }
                                    },
                                    onRelease = { view ->
                                        if (browser === view) {
                                            browser = null
                                            canGoBack = false
                                        }
                                        if (view.tag != "destroyed") {
                                            view.tag = "destroyed"
                                            (view.parent as? ViewGroup)?.removeView(view)
                                            try {
                                                view.stopLoading()
                                            } catch (_: Exception) {}
                                            try {
                                                view.clearHistory()
                                            } catch (_: Exception) {}
                                            try {
                                                view.clearCache(true)
                                            } catch (_: Exception) {}
                                            try {
                                                view.destroy()
                                            } catch (_: Exception) {}
                                        }
                                    },
                                )
                            }
                    }
                }
                BackHandler(enabled = canGoBack && browser != null) { browser?.goBack() }
                if (socialLogin)
                    AlertDialog(
                        onDismissRequest = { socialLogin = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        title = { Text("使用 viviON ID 登录") },
                        text = { Text("在 DLsite 账号管理中设置登录 ID 和密码，然后返回登录。") },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    socialLogin = false
                                    try {
                                        startActivity(
                                            Intent(
                                                Intent.ACTION_VIEW,
                                                "https://login.dlsite.com/".toUri(),
                                            ),
                                        )
                                    } catch (_: Exception) {}
                                },
                            ) {
                                Text("账号管理")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { socialLogin = false }) { Text("返回") }
                        },
                    )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val graph = (application as WhispApp).graph
        graph.markUiStarted()
        if (shouldRelockAfterBackground()) {
            enforceRelockAndClose()
        }
    }

    override fun onResume() {
        super.onResume()
        val graph = (application as WhispApp).graph
        if (shouldRelockAfterBackground()) {
            enforceRelockAndClose()
        } else if (graph.settings.hasLoadedSettings) {
            backgroundedAtElapsedMs = 0L
            graph.appBackgroundedAtElapsedMs = 0L
        }
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onStop() {
        val graph = (application as WhispApp).graph
        graph.markUiStopped(isChangingConfigurations)
        if (!isChangingConfigurations && !closing && !graph.hasActiveUi()) {
            backgroundedAtElapsedMs =
                graph.appBackgroundedAtElapsedMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        } else if (!isChangingConfigurations) {
            backgroundedAtElapsedMs = 0L
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        val graph = (application as WhispApp).graph
        val savedBackgroundedAt =
            if (!graph.hasActiveUi()) {
                graph.appBackgroundedAtElapsedMs.takeIf { it > 0L } ?: backgroundedAtElapsedMs
            } else {
                0L
            }
        outState.putString(PROCESS_SESSION, WhispApp.processSessionId)
        outState.putLong(BACKGROUNDED_AT_ELAPSED, savedBackgroundedAt)
        outState.putBoolean(SESSION_READY, ready && !relocked)
        // Only preserve WebView navigation state across in-process configuration changes (e.g.
        // rotation), never across process death where Android persists Activity Bundles to disk.
        if (isChangingConfigurations && !relocked) {
            browser?.let { view ->
                val state = Bundle()
                if (view.saveState(state) != null) outState.putBundle(BROWSER_STATE, state)
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        closing = true
        browser?.stopLoading()
        // Rotation replaces the view, while the official login session remains active.
        // Clear browser credentials and storage only if this instance still owns the global
        // WebView session so a delayed destroy never wipes a newly opened login activity.
        if (!isChangingConfigurations && activeInstanceId == instanceId) clearWebSession()
        super.onDestroy()
    }
}
