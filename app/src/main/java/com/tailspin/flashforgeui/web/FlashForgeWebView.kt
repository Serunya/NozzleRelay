package com.tailspin.flashforgeui.web

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import com.tailspin.flashforgeui.auth.AuthProblem
import com.tailspin.flashforgeui.auth.ServerAddress
import kotlin.coroutines.resume

internal class BrowserSession(val server: ServerAddress, val token: String)

internal data class WebUiColors(val header: Int, val background: Int) {
    companion object {
        val Default = WebUiColors(header = 0xFF1A1A1A.toInt(), background = 0xFF1E1E1E.toInt())
    }
}

@SuppressLint("ViewConstructor") // Created by Compose with an authenticated session.
internal class FlashForgeWebView(
    context: Context,
    private val session: BrowserSession,
    private val onProblem: (AuthProblem) -> Unit,
    private val onLogout: () -> Unit,
    forceLegacyBootstrap: Boolean = false,
    private val onColors: (WebUiColors) -> Unit = {},
) : WebView(context) {
    private val server = session.server
    private val handler = Handler(Looper.getMainLooper())
    private val bootstrapTimeout = Runnable { fail(AuthProblem.WEB_VIEW) }
    private val updateColors = Runnable { readPageColors() }
    private var documentScript: ScriptHandler? = null
    private var closed = false
    private var colors = WebUiColors.Default

    init {
        configureForWebUi()
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setBackgroundColor(colors.background)
        settings.useWideViewPort = true
        val seed = storageScript(
            server,
            "localStorage.setItem('$TOKEN_KEY', ${JSONObject.quote(session.token)});",
        )

        if (!forceLegacyBootstrap && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            documentScript = WebViewCompat.addDocumentStartJavaScript(this, seed, setOf(server.origin))
            openWebUi()
        } else {
            handler.postDelayed(bootstrapTimeout, BOOTSTRAP_TIMEOUT_MS)
            prepareStorage(server, seed) { initialized ->
                handler.removeCallbacks(bootstrapTimeout)
                if (!closed) {
                    if (initialized) openWebUi() else fail(AuthProblem.WEB_VIEW)
                }
            }
        }
    }

    private fun openWebUi() {
        settings.blockNetworkLoads = false
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !server.matchesOrigin(request.url.toString())

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (!server.matchesOrigin(url)) {
                    view.stopLoading()
                    fail(AuthProblem.WEB_VIEW)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!closed && server.matchesOrigin(url)) scheduleColorUpdate()
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val url = request.url.toString()
                if (request.isForMainFrame && !server.matchesOrigin(url)) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArray(0).inputStream())
                }
                if (!server.matchesOrigin(url)) return null

                val path = url.toHttpUrlOrNull()?.encodedPath
                val authorization = request.requestHeaders.entries
                    .firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value
                if (authorization != "Bearer ${session.token}") return null

                if (request.method == "GET" && path == "/api/printer/status") {
                    // v1.2.1 has already read the token when it makes this request. Keep it
                    // available for same-origin reloads in this WebView's session storage.
                    handler.post { moveTokenToSessionStorage() }
                }
                if (request.method == "POST" && path == "/api/auth/logout") {
                    handler.post { if (!closed) onLogout() }
                    // Native logout owns both the server request and credential removal.
                    return WebResourceResponse(
                        "application/json", "UTF-8", """{"success":true}""".byteInputStream(),
                    )
                }
                return null
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) fail(AuthProblem.NETWORK)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (request.isForMainFrame) fail(AuthProblem.WEB_VIEW)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail(AuthProblem.WEB_VIEW)
                return true
            }
        }
        loadUrl(server.page.toString())
    }

    private fun moveTokenToSessionStorage() {
        if (closed || url?.let(server::matchesOrigin) != true) return
        evaluateJavascript(
            storageScript(
                server,
                """
                var token = localStorage.getItem('$TOKEN_KEY');
                if (token !== null) {
                    sessionStorage.setItem('$TOKEN_KEY', token);
                    localStorage.removeItem('$TOKEN_KEY');
                }
                """.trimIndent(),
            ),
            null,
        )
    }

    private fun fail(problem: AuthProblem) {
        if (!closed) onProblem(problem)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleColorUpdate()
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(updateColors)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        scheduleColorUpdate()
    }

    private fun scheduleColorUpdate() {
        handler.removeCallbacks(updateColors)
        if (!closed && isAttachedToWindow && windowVisibility == VISIBLE) handler.post(updateColors)
    }

    private fun readPageColors() {
        if (closed || !isAttachedToWindow || windowVisibility != VISIBLE) return
        if (url?.let(server::matchesOrigin) == true) {
            evaluateJavascript(
                """
                (function () {
                    if (window.top !== window || location.origin !== ${JSONObject.quote(server.origin)} || !document.body) return null;
                    var header = document.querySelector('#main-ui > .header');
                    var background = getComputedStyle(document.body).backgroundColor;
                    return [header ? getComputedStyle(header).backgroundColor : background, background];
                })()
                """.trimIndent(),
            ) { result ->
                if (closed) return@evaluateJavascript
                val sample = runCatching { JSONArray(result) }.getOrNull() ?: return@evaluateJavascript
                val background = opaqueCssColor(sample.optString(1)) ?: return@evaluateJavascript
                val next = WebUiColors(opaqueCssColor(sample.optString(0)) ?: background, background)
                if (colors != next) {
                    colors = next
                    setBackgroundColor(background)
                    onColors(next)
                }
            }
        }
        handler.postDelayed(updateColors, 1_500)
    }

    fun release() {
        closed = true
        handler.removeCallbacks(bootstrapTimeout)
        handler.removeCallbacks(updateColors)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            documentScript?.remove()
        }
        stopLoading()
        destroy()
    }
}

private val OpaqueCssRgb = Regex("rgb\\((\\d+),\\s*(\\d+),\\s*(\\d+)\\)")

private fun opaqueCssColor(value: String): Int? {
    val (red, green, blue) = OpaqueCssRgb.matchEntire(value)?.destructured ?: return null
    return Color.rgb(red.toInt(), green.toInt(), blue.toInt())
}

internal suspend fun clearWebToken(context: Context, server: ServerAddress) {
    val view = WebView(context).apply { configureForWebUi() }
    val cleared = try {
        withTimeoutOrNull(BOOTSTRAP_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                view.prepareStorage(
                    server,
                    storageScript(
                        server,
                        """
                        localStorage.removeItem('$TOKEN_KEY');
                        sessionStorage.removeItem('$TOKEN_KEY');
                        """.trimIndent(),
                    ),
                ) { if (continuation.isActive) continuation.resume(it) }
            }
        } == true
    } finally {
        view.stopLoading()
        view.destroy()
    }
    if (!cleared) {
        // On older providers deleteOrigin only covers Web SQL. This app has one WebView profile.
        WebStorage.getInstance().deleteAllData()
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.configureForWebUi() {
    WebView.setWebContentsDebuggingEnabled(false)
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
    }
    if (Build.VERSION.SDK_INT >= 26) importantForAutofill = WebView.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    webChromeClient = object : WebChromeClient() {
        // Chromium console diagnostics can include a WebSocket URL containing the token.
        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
    }
}

private fun WebView.prepareStorage(server: ServerAddress, script: String, done: (Boolean) -> Unit) {
    val bootstrapUrl = "${server.origin}/.flashforge-android"
    settings.blockNetworkLoads = true
    webViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String) {
            if (url != bootstrapUrl) return
            view.webViewClient = WebViewClient()
            view.evaluateJavascript(
                """
                (function () {
                    if (document.documentElement.id !== 'flashforge-android') return false;
                    return $script;
                })()
                """.trimIndent(),
            ) { done(it == "true") }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            done(false)
            return true
        }
    }
    loadDataWithBaseURL(
        bootstrapUrl,
        """<!doctype html><html id="flashforge-android"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'"></html>""",
        "text/html",
        "UTF-8",
        bootstrapUrl,
    )
}

private fun storageScript(server: ServerAddress, operation: String): String =
    """
    (function () {
        if (window.top !== window || window.location.origin !== ${JSONObject.quote(server.origin)}) return false;
        try {
            $operation
            return true;
        } catch (_) {
            return false;
        }
    })()
    """.trimIndent()

private const val TOKEN_KEY = "webui-token"
private const val BOOTSTRAP_TIMEOUT_MS = 4_000L
