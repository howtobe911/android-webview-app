package com.second.risedie.challengeapp.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import com.second.risedie.challengeapp.BuildConfig
import com.second.risedie.challengeapp.R
import com.second.risedie.challengeapp.bridge.SecureBridgeTransport
import com.second.risedie.challengeapp.bridge.ChallengeAppBridge
import com.second.risedie.challengeapp.security.TrustedWebOrigin
import com.second.risedie.challengeapp.security.NativeAuthSession
import com.second.risedie.challengeapp.push.GraFitFirebaseMessagingService
import com.second.risedie.challengeapp.sync.HealthNetworkRecoveryMonitor
import com.second.risedie.challengeapp.sync.HealthSyncWorker
import org.json.JSONObject

class ChallengeWebViewActivity : ComponentActivity() {

    companion object {
        private const val LOG_TAG = "GrafitActivitySync"
        const val EXTRA_PUSH_ROUTE = "grafit_push_route"
        const val EXTRA_INBOX_ITEM_ID = "grafit_inbox_item_id"
        @Volatile var isInForeground: Boolean = false
    }

    private lateinit var webView: WebView
    // A new Activity/WebView instance is a new preview launch; a resumed Activity is not.
    private var activityPreviewLaunchId = java.util.UUID.randomUUID().toString()
    private lateinit var bridge: ChallengeAppBridge
    private lateinit var bridgeTransport: SecureBridgeTransport
    private val networkRecoveryMonitor by lazy {
        HealthNetworkRecoveryMonitor(applicationContext,
            onRestored = {
                runOnUiThread {
                    if (isInForeground && bridge.hasNativeSession()) {
                        // Coordinator polls pending historical detail requests in this same sync.
                        bridge.requestForegroundSync("network_restored")
                    } else {
                        // App is backgrounded: run via constrained, durable WorkManager.
                        HealthSyncWorker.enqueueImmediate(applicationContext)
                    }
                }
            },
            onDisconnected = {
                // The one-off worker survives leaving the app and waits for a connection.
                HealthSyncWorker.enqueueImmediate(applicationContext)
            },
        )
    }
    private var trustedDocumentReady = false
    private var webSessionRestored = false
    private var internalNavigationSequence = 0
    private var pendingInternalRoute: String? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var fileChooserGeneration = -1L

    private val healthPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            bridge.onPermissionsFlowFinished()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            bridge.onNotificationPermissionResult(granted)
            com.second.risedie.challengeapp.push.PushTokenRegistrar.synchronizePermission(applicationContext)
            if (granted) com.second.risedie.challengeapp.push.PushTokenRegistrar.activateIfPermitted(applicationContext)
        }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback ?: return@registerForActivityResult
            fileChooserCallback = null
            val current = fileChooserGeneration == NativeAuthSession.sessionGeneration() && trustedDocumentReady && bridge.hasNativeSession()
            callback.onReceiveValue(if (current) WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data) else null)
        }

    private val activityRecognitionPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            bridge.onActivityRecognitionPermissionResult(granted)
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Configuration recreation is the same app launch, not a fresh preview session.
        activityPreviewLaunchId = savedInstanceState?.getString("activity_preview_launch_id")
            ?: activityPreviewLaunchId
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_challenge_webview)

        webView = findViewById(R.id.challengeWebView)

        // The app is edge-to-edge (targetSdk 36), so the WebView itself must be
        // kept inside the real system-bar area. Otherwise fixed web controls are
        // rendered underneath Android's status/navigation bars on devices where
        // those bars are taller (notably 3-button navigation).
        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updateLayoutParams<FrameLayout.LayoutParams> {
                topMargin = systemBars.top
                bottomMargin = systemBars.bottom
                leftMargin = systemBars.left
                rightMargin = systemBars.right
            }
            insets
        }
        ViewCompat.requestApplyInsets(webView)

        bridge = ChallengeAppBridge(
            activity = this,
            onLaunchPermissions = { intent -> runTrustedUiAction { healthPermissionLauncher.launch(intent) } },
            onLaunchActivityRecognitionPermission = {
                runTrustedUiAction {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    bridge.onActivityRecognitionPermissionResult(true)
                } else {
                    activityRecognitionPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                }
                }
            },
            isActivityRecognitionGranted = { isActivityRecognitionGranted() },
            onNotifyJavascript = { eventJson -> dispatchJavascriptEvent(eventJson) },
            onDebugJavascript = { eventJson -> dispatchJavascriptDebugEvent(eventJson) },
            onActivitySyncJavascript = { eventJson -> dispatchActivitySyncEvent(eventJson) },
            onPrerequisitesJavascript = { eventJson -> dispatchPrerequisitesEvent(eventJson) },
            onBackgroundReadinessJavascript = { eventJson -> dispatchBackgroundReadinessEvent(eventJson) },
            onLaunchNotificationPermission = {
                runTrustedUiAction {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
        )

        configureWebView(webView)
        bridgeTransport = SecureBridgeTransport(webView, bridge)
        if (!bridgeTransport.install()) {
            android.widget.Toast.makeText(this, "Обновите Android System WebView для безопасной работы GraFit.", android.widget.Toast.LENGTH_LONG).show()
        }

        Thread {
            runCatching { NativeAuthSession(applicationContext).restoreWebSession() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                webSessionRestored = true
                if (savedInstanceState == null) {
                    val launchUrl = Uri.parse(BuildConfig.APP_WEB_URL)
                        .buildUpon()
                        .appendQueryParameter("app_version", BuildConfig.VERSION_NAME)
                        .appendQueryParameter("app_build", BuildConfig.VERSION_CODE.toString())
                        .build()
                        .toString()
                    val resolvedLaunchUrl = resolvePushLaunchUrl(launchUrl, intent)
                    if (BuildConfig.DEBUG) Log.d(LOG_TAG, "webview:loadUrl url=$resolvedLaunchUrl")
                    webView.loadUrl(resolvedLaunchUrl)
                } else {
                    val restored = webView.restoreState(savedInstanceState)
                    if (restored == null || !TrustedWebOrigin.isTrustedUrl(webView.url)) webView.loadUrl(BuildConfig.APP_WEB_URL)
                    pendingInternalRoute?.let { navigateInternalOrLoad(it) }
                }
                pendingInternalRoute = null
            }
        }.start()

        onBackPressedDispatcher.addCallback(this) {
            webView.evaluateJavascript("Boolean(window.GrafitModal && window.GrafitModal.closeTop())") { closed ->
                if (closed != "true") {
                    if (webView.canGoBack()) webView.goBack() else finish()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        createNotificationChannel()
        com.second.risedie.challengeapp.push.PushTokenRegistrar.synchronizePermission(applicationContext)
        bridge.onHostResumed()
        networkRecoveryMonitor.start()
    }

    override fun onStop() {
        isInForeground = false
        bridge.onHostStopped()
        super.onStop()
    }


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val route = sanitizePushRoute(intent.getStringExtra(EXTRA_PUSH_ROUTE) ?: intent.getStringExtra("route")) ?: return
        navigateInternalOrLoad(route)
    }

    private fun navigateInternalOrLoad(rawRoute: String) {
        val route = sanitizePushRoute(rawRoute) ?: return
        // A push arriving during cold auth restore is consumed by the initial load.
        if (!webSessionRestored) { pendingInternalRoute = route; return }
        val target = Uri.parse(route)
        val url = Uri.parse(BuildConfig.APP_WEB_URL).buildUpon()
            .encodedPath(target.encodedPath).encodedQuery(target.encodedQuery)
            .encodedFragment(target.encodedFragment).build().toString()
        if (!isAllowedInternalUrl(Uri.parse(url))) return
        val navigationId = ++internalNavigationSequence
        val fallback = {
            if (navigationId == internalNavigationSequence && !isFinishing && !isDestroyed) webView.loadUrl(url)
        }
        val current = webView.url
        if (!trustedDocumentReady || current == null || !isAllowedInternalUrl(Uri.parse(current))) {
            fallback(); return
        }
        val quotedRoute = JSONObject.quote(route)
        val quotedUrl = JSONObject.quote(url)
        val script = """
            (function() {
                try {
                    if (document.readyState === 'loading' || typeof window.GrafitNavigateInternal !== 'function') return false;
                    window.GrafitNavigateInternal($quotedRoute, {fallback:true}).catch(function() { window.location.assign($quotedUrl); });
                    return true;
                } catch (_) { return false; }
            })();
        """.trimIndent()
        try {
            webView.evaluateJavascript(script) { result -> if (result != "true") fallback() }
        } catch (_: Exception) { fallback() }
    }

    private fun runTrustedUiAction(action: () -> Unit) {
        val generation = NativeAuthSession.sessionGeneration()
        runOnUiThread {
            if (generation == NativeAuthSession.sessionGeneration() && trustedDocumentReady &&
                TrustedWebOrigin.isTrustedUrl(webView.url) && bridge.hasNativeSession() && !isFinishing && !isDestroyed) {
                action()
            } else {
                bridge.onPermissionLaunchAborted()
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(android.app.NotificationChannel(GraFitFirebaseMessagingService.CHANNEL_ID, "GraFit", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun resolvePushLaunchUrl(defaultUrl: String, intent: Intent?): String {
        val route = sanitizePushRoute(intent?.getStringExtra(EXTRA_PUSH_ROUTE) ?: intent?.getStringExtra("route")) ?: return defaultUrl
        val target = Uri.parse(route)
        return Uri.parse(defaultUrl).buildUpon().encodedPath(target.encodedPath).encodedQuery(target.encodedQuery).encodedFragment(target.encodedFragment).build().toString()
    }

    private fun sanitizePushRoute(route: String?): String? {
        val value = route?.trim().orEmpty()
        return value.takeIf { it.startsWith("/web/") && !it.startsWith("//") && !it.contains("://") && !it.contains("\\") && it.none { ch -> ch.code < 32 } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(target: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(target, false)

        with(target.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = false
            displayZoomControls = false
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = userAgentString + " ChallengeAppWebView/3.0 GraFitDistribution/" + BuildConfig.BILLING_CHANNEL
        }

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        target.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                if (!trustedDocumentReady || !TrustedWebOrigin.isTrustedUrl(webView?.url) || !bridge.hasNativeSession()) {
                    filePathCallback?.onReceiveValue(null)
                    return true
                }
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                fileChooserGeneration = NativeAuthSession.sessionGeneration()

                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/jpeg", "image/png", "image/webp"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                }

                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (error: ActivityNotFoundException) {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = null
                    false
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage?.let {
                    if (BuildConfig.DEBUG) Log.d(LOG_TAG, "webconsole:${it.messageLevel()} ${it.message()} @${it.sourceId()}:${it.lineNumber()}")
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
        target.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return true
                if (!request.isForMainFrame) return true
                if (isAllowedInternalUrl(url)) return false
                if (request.hasGesture()) openExternal(url)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                trustedDocumentReady = false
                bridgeTransport.invalidateDocument()
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = null
                if (!TrustedWebOrigin.isTrustedUrl(url)) view?.stopLoading()
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                trustedDocumentReady = url != null && url == view?.url && isAllowedInternalUrl(Uri.parse(url))
                if (trustedDocumentReady) bridgeTransport.attachDocument(url)
                // The JS page can be restored with old sessionStorage. Reset only on a new
                // native WebView instance, and reload only if an old preview was active.
                if (trustedDocumentReady) {
                    val launchJson = JSONObject.quote(activityPreviewLaunchId)
                    val resetPreview = """(function(){try{var k='grafit.activityPreview.nativeLaunch.v1';var n=$launchJson;if(sessionStorage.getItem(k)===n)return false;var old=false;for(var i=sessionStorage.length-1;i>=0;i--){var key=sessionStorage.key(i);if(key&&key.indexOf('grafit.activityPreview.session.v1:')===0){sessionStorage.removeItem(key);old=true;}}sessionStorage.setItem(k,n);return old;}catch(e){return false;}})()"""
                    view?.evaluateJavascript(resetPreview) { didReset ->
                        if (didReset == "true" && !isFinishing && !isDestroyed && view === webView) {
                            webView.reload()
                        }
                    }
                }
                if (BuildConfig.DEBUG) Log.d(LOG_TAG, "webview:onPageFinished url=$url")
                notifyBridgeReady()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    trustedDocumentReady = false
                    bridgeTransport.invalidateDocument()
                    dispatchJavascriptEvent(
                        JSONObject()
                            .put("available", true)
                            .put("granted", false)
                            .put("pending", false)
                            .put("message", error?.description?.toString() ?: "Не удалось загрузить приложение.")
                            .toString()
                    )
                }
            }
        }
    }

    private fun dispatchJavascriptEvent(eventJson: String) {
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "dispatchJavascriptEvent payload=$eventJson")
        val quoted = JSONObject.quote(eventJson)
        val script = """
            (function() {
                var payload = JSON.parse($quoted);
                window.dispatchEvent(new CustomEvent('challengeapp:permissions-changed', { detail: payload }));
            })();
        """.trimIndent()

        webView.post {
            if (trustedDocumentReady && TrustedWebOrigin.isTrustedUrl(webView.url) && bridge.hasNativeSession() && !isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }





    private fun dispatchActivitySyncEvent(eventJson: String) {
        val sessionGeneration = NativeAuthSession.sessionGeneration()
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "dispatchActivitySyncEvent payload=$eventJson")
        val quoted = JSONObject.quote(eventJson)
        val script = """
            (function() {
                var payload = JSON.parse($quoted);
                window.dispatchEvent(new CustomEvent('grafit:activity-sync', { detail: payload }));
            })();
        """.trimIndent()

        webView.post {
            if (sessionGeneration == NativeAuthSession.sessionGeneration() && trustedDocumentReady && TrustedWebOrigin.isTrustedUrl(webView.url) && bridge.hasNativeSession() && !isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun dispatchPrerequisitesEvent(eventJson: String) {
        runOnUiThread {
            if (!trustedDocumentReady || !TrustedWebOrigin.isTrustedUrl(webView.url) || !bridge.hasNativeSession() || isDestroyed) return@runOnUiThread
            val quoted = JSONObject.quote(eventJson)
            webView.evaluateJavascript(
                """
                (function() {
                    try {
                        var payload = JSON.parse($quoted);
                        window.dispatchEvent(new CustomEvent('challengeapp:prerequisites-changed', { detail: payload }));
                    } catch (_) {}
                })();
                """.trimIndent(),
                null,
            )
        }
    }

    private fun dispatchBackgroundReadinessEvent(eventJson: String) {
        runOnUiThread {
            if (!trustedDocumentReady || !TrustedWebOrigin.isTrustedUrl(webView.url) || !bridge.hasNativeSession() || isDestroyed) return@runOnUiThread
            val quoted = JSONObject.quote(eventJson)
            webView.evaluateJavascript(
                """
                (function() {
                    try {
                        var payload = JSON.parse($quoted);
                        window.dispatchEvent(new CustomEvent('challengeapp:background-readiness-changed', { detail: payload }));
                    } catch (_) {}
                })();
                """.trimIndent(),
                null,
            )
        }
    }

    private fun dispatchJavascriptDebugEvent(eventJson: String) {
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "dispatchJavascriptDebugEvent payload=$eventJson")
        val quoted = JSONObject.quote(eventJson)
        val script = """
            (function() {
                var payload = JSON.parse($quoted);
                window.dispatchEvent(new CustomEvent('challengeapp:debug-log', { detail: payload }));
            })();
        """.trimIndent()

        webView.post {
            if (trustedDocumentReady && TrustedWebOrigin.isTrustedUrl(webView.url) && bridge.hasNativeSession() && !isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun notifyBridgeReady() {
        val script = "window.dispatchEvent(new CustomEvent('grafit-native-bridge-ready'));true;"
        webView.post {
            if (trustedDocumentReady && TrustedWebOrigin.isTrustedUrl(webView.url) && bridge.hasNativeSession() && !isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun isAllowedInternalUrl(uri: Uri): Boolean = TrustedWebOrigin.isTrustedUrl(uri.toString())

    private fun isActivityRecognitionGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return true
        }

        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACTIVITY_RECOGNITION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun openExternal(uri: Uri) {
        if (uri.scheme?.lowercase() !in setOf("https", "http", "mailto", "tel")) return
        if (uri.userInfo != null) return
        val intent = Intent(Intent.ACTION_VIEW, uri)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("activity_preview_launch_id", activityPreviewLaunchId)
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        networkRecoveryMonitor.stop()
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        bridgeTransport.dispose()
        webView.stopLoading()
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = WebViewClient()
        bridge.dispose()
        webView.destroy()
        super.onDestroy()
    }
}
