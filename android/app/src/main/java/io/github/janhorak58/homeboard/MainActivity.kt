package io.github.janhorak58.homeboard

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/** The app: a full-screen WebView over the Home Board server. */
class MainActivity : Activity() {
    companion object {
        const val EXTRA_ROOM_ID = "room_id"
    }

    private var ready = false
    private lateinit var base: String
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var errorHolder: FrameLayout

    private var errorShown = false
    private var failedThisLoad = false
    private var failedUrl: String? = null
    private var sslFailed = false
    private var retrying = false
    private var pendingRoom: Int? = null

    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var backCallback: OnBackInvokedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saved = Prefs.baseUrl(this)
        if (saved == null) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        base = saved

        Edge.enable(this)
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        web = findViewById(R.id.web)
        errorHolder = findViewById(R.id.error_holder)
        Edge.pad(root)
        setUpWebView()
        buildErrorView()
        ready = true

        val room = roomExtra(intent)
        val restored = savedInstanceState != null && web.restoreState(savedInstanceState) != null
        if (!restored) {
            pendingRoom = room
            web.loadUrl(if (room != null) UrlRules.roomUrl(base, room) else base)
        } else if (room != null) {
            openRoom(room)
        }
        Refresh.ensureScheduled(this)
    }

    private fun roomExtra(i: Intent?): Int? =
        i?.takeIf { it.hasExtra(EXTRA_ROOM_ID) }?.getIntExtra(EXTRA_ROOM_ID, -1)?.takeIf { it >= 0 }

    @Suppress("DEPRECATION")
    private fun setUpWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        web.setBackgroundColor(getColor(R.color.bg))
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(false)
            setSupportMultipleWindows(false)
            userAgentString = "$userAgentString HomeBoardApp/${BuildConfig.VERSION_NAME}"
        }
        if (Build.VERSION.SDK_INT in 29..32) {
            // The page has its own dark theme. Do not let the system darken it a second time.
            web.settings.forceDark = WebSettings.FORCE_DARK_OFF
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, false)
        }
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val url = request.url.toString()
                if (UrlRules.isSettingsLink(url)) {
                    startActivity(Intent(this@MainActivity, SetupActivity::class.java))
                    return true
                }
                if (UrlRules.isInApp(base, url)) return false
                if (UrlRules.isWebLink(url)) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url).addCategory(Intent.CATEGORY_BROWSABLE))
                    } catch (_: ActivityNotFoundException) {
                        // No browser installed. Nothing to do.
                    }
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                failedThisLoad = false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                CookieManager.getInstance().flush()
                updateBackCallback()
                if (failedThisLoad) return
                hideError()
                val room = pendingRoom ?: return
                if (url != null && url.substringBefore('#') == base) {
                    if (!url.contains("room=$room")) setHash(room)
                    pendingRoom = null
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                updateBackCallback()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showError(request.url.toString(), ssl = false)
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame && errorResponse.statusCode >= 500) showError(request.url.toString(), ssl = false)
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel() // never bypass a bad certificate
                showError(error.url, ssl = true)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                runOnUiThread { recreate() }
                return true
            }
        }
    }

    // --- Error view ---

    private fun buildErrorView() {
        errorHolder.removeAllViews()
        val v = LayoutInflater.from(this).inflate(R.layout.view_error, errorHolder, false)
        errorHolder.addView(v)
        v.findViewById<TextView>(R.id.error_hint).setText(if (sslFailed) R.string.offline_hint_ssl else R.string.offline_hint)
        v.findViewById<TextView>(R.id.error_server).text = getString(R.string.server_label, base.removeSuffix("/"))
        val retry = v.findViewById<Button>(R.id.error_retry)
        retry.isEnabled = !retrying
        retry.setOnClickListener { retry() }
        v.findViewById<Button>(R.id.error_change).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
    }

    private fun showError(url: String?, ssl: Boolean) {
        failedThisLoad = true
        failedUrl = url?.takeIf { UrlRules.isInApp(base, it) } ?: base
        retrying = false
        if (ssl != sslFailed || !errorShown) {
            sslFailed = ssl
            buildErrorView()
        } else {
            errorHolder.findViewById<Button>(R.id.error_retry).isEnabled = true
        }
        errorShown = true
        errorHolder.visibility = View.VISIBLE
        web.visibility = View.INVISIBLE
    }

    private fun hideError() {
        if (!errorShown) return
        errorShown = false
        retrying = false
        errorHolder.visibility = View.GONE
        web.visibility = View.VISIBLE
    }

    private fun retry() {
        if (!errorShown || retrying) return
        retrying = true
        errorHolder.findViewById<Button>(R.id.error_retry)?.isEnabled = false
        failedThisLoad = false
        web.loadUrl(failedUrl ?: base)
    }

    // --- Rooms ---

    private fun setHash(room: Int) {
        web.evaluateJavascript("location.hash='room=$room'", null)
    }

    private fun openRoom(room: Int) {
        val current = web.url
        if (!errorShown && current != null && current.substringBefore('#') == base) {
            pendingRoom = null
            setHash(room) // same page, only the fragment changes
        } else {
            pendingRoom = room
            failedThisLoad = false
            web.loadUrl(UrlRules.roomUrl(base, room))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!ready) return
        val saved = Prefs.baseUrl(this)
        if (saved == null) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        val room = roomExtra(intent)
        if (saved != base) {
            // A different server: start clean.
            base = saved
            hideError()
            sslFailed = false
            buildErrorView()
            web.clearHistory()
            web.clearCache(true)
            pendingRoom = room
            web.loadUrl(if (room != null) UrlRules.roomUrl(base, room) else base)
            return
        }
        if (room != null) openRoom(room) else if (errorShown) retry()
    }

    // --- Lifecycle ---

    override fun onStart() {
        super.onStart()
        if (!ready) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread { if (errorShown) retry() }
            }
        }
        netCallback = cb
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
    }

    override fun onStop() {
        super.onStop()
        netCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        netCallback = null
    }

    override fun onResume() {
        super.onResume()
        if (!ready) return
        web.onResume()
        if (errorShown) retry()
    }

    override fun onPause() {
        super.onPause()
        if (!ready) return
        web.onPause()
        CookieManager.getInstance().flush()
        // Sign-in and sign-out happen in the page. Make the widgets notice at once.
        val signedIn = BoardClient.sessionCookie(this) != null
        if (!signedIn) {
            Cache.markSignedOut(this)
        } else if (Cache.status(this) == Status.SIGNED_OUT) {
            Cache.setStatus(this, Status.UNKNOWN)
        }
        Widgets.updateAll(this)
        if (signedIn) Refresh.refreshOnce(this)
    }

    override fun onDestroy() {
        if (ready) {
            unregisterBackCallback()
            web.destroy()
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (ready) web.saveState(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!ready) return
        // The activity is not recreated, so colors that came from resources are refreshed by hand.
        Edge.barIcons(this)
        web.setBackgroundColor(getColor(R.color.bg))
        root.setBackgroundColor(getColor(R.color.bg)) // the strips behind the system bars
        buildErrorView()
        root.requestApplyInsets()
    }

    // --- Back ---

    private fun handleBack() {
        if (web.canGoBack()) web.goBack() else finish()
    }

    @Deprecated("Used below Android 13")
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    @android.annotation.SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (!ready) {
            super.onBackPressed()
            return
        }
        handleBack()
    }

    /** On Android 13 and later the callback is only registered while there is history, so the system back animation still works at the first page. */
    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || !ready) return
        if (web.canGoBack()) {
            if (backCallback == null) {
                val cb = OnBackInvokedCallback { handleBack() }
                backCallback = cb
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            }
        } else {
            unregisterBackCallback()
        }
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        backCallback = null
    }
}
