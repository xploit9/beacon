package dev.hermes.android.ui.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

private const val TERMINAL_BASE_URL = "https://terminal.invalid/"
private const val MAX_PENDING_BYTES = 4 * 1024 * 1024

internal class TerminalWebView(context: Context) : WebView(context) {
    override fun performLongClick(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_VARIATION_PASSWORD or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        return connection
    }
}

internal class TerminalQueue {
    private val scripts = mutableListOf<String>()
    private val overflow = mutableSetOf<Int>()
    private var liveBytes = 0

    fun add(script: String, id: Int, bytes: Int, replay: Boolean) {
        if (replay) overflow.remove(id)
        else if (bytes > 0) {
            if (id in overflow || bytes > MAX_PENDING_BYTES - liveBytes) {
                overflow += id
                return
            }
            liveBytes += bytes
        }
        scripts += script
    }

    fun drain(send: (String) -> Unit, reattach: (Int) -> Unit) {
        scripts.forEach(send)
        overflow.forEach(reattach)
        clear()
    }

    fun clear() {
        scripts.clear()
        overflow.clear()
        liveBytes = 0
    }
}

internal class TerminalFrames(private val schedule: (() -> Unit) -> Unit, private val send: (String) -> Unit) {
    private val waiting = StringBuilder()
    private var scheduled = false

    fun write(call: String) {
        if (scheduled) {
            waiting.append(call).append(';')
            return
        }
        send(call)
        scheduled = true
        schedule(::flush)
    }

    private fun flush() {
        if (waiting.isEmpty()) {
            scheduled = false
            return
        }
        val calls = waiting.toString()
        waiting.clear()
        send(calls)
        schedule(::flush)
    }
}

internal class HostTerminalSurface {
    var onOverflow: (Int) -> Unit = {}
    var onBinary: (Int, ByteArray) -> Unit = { _, _ -> }
    var onInput: (Int, String, Boolean) -> Unit = { _, _, _ -> }
    var onResize: (Int, Int, Int) -> Unit = { _, _, _ -> }
    var onSnapshot: (Int, String) -> Unit = { _, _ -> }
    var onPainted: (Int) -> Unit = {}
    var onGone: () -> Unit = {}

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var webView: WebView? = null
    private var session = 0
    private var sessionOpen = true
    private var ready = false
    private var fitPaused = false
    private var compact = false
    private var screenReaderMode = false
    private val pending = TerminalQueue()
    private val frames = TerminalFrames({ flush -> Choreographer.getInstance().postFrameCallback { flush() } }) { calls ->
        webView?.let { evaluate(it, calls) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun createWebView(context: Context, description: String): WebView {
        destroyCurrentWebView()
        val at = session
        val view = TerminalWebView(context)
        webView = view
        ready = false
        view.setBackgroundColor(Color.parseColor("#151C22"))
        // A WebView sized "wrap content" gives its page the height 0, and the terminal with it.
        view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        view.contentDescription = description
        view.isSaveEnabled = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) view.filterTouchesWhenObscured = true
        view.settings.apply {
            javaScriptEnabled = true
            textZoom = 100
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            databaseEnabled = false
            saveFormData = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
        }
        view.addJavascriptInterface(TerminalBridge(view, at), "BeaconBridge")
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.scheme != "https" || uri.host != "terminal.invalid") return blockedResponse()
                return when (uri.path) {
                    "/index.html" -> assetResponse(context, "index.html", "text/html")
                    "/xterm.css" -> assetResponse(context, "xterm.css", "text/css")
                    "/xterm.js" -> assetResponse(context, "xterm.js", "text/javascript")
                    "/addon-fit.js" -> assetResponse(context, "addon-fit.js", "text/javascript")
                    "/terminal.js" -> assetResponse(context, "terminal.js", "text/javascript")
                    else -> blockedResponse()
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                rendererGone(view)
                return true
            }
        }
        view.loadUrl(TERMINAL_BASE_URL + "index.html")
        return view
    }

    fun releaseWebView(view: WebView) {
        runOnMain { if (webView === view) destroyCurrentWebView() }
    }

    fun show(id: Int, fontSize: Float) = command("show($id,$fontSize)")
    fun close(id: Int) = command("close($id)")

    fun layout(paused: Boolean, compact: Boolean) {
        if (fitPaused == paused && this.compact == compact) return
        fitPaused = paused
        this.compact = compact
        command("layout($paused,$compact)")
    }

    fun screenReaderMode(enabled: Boolean) {
        if (screenReaderMode == enabled) return
        screenReaderMode = enabled
        if (ready) command("screenReaderMode($enabled)")
    }

    fun sink(tab: TerminalTab, divider: String) = object : HostTerminalSink {
        private var replace = false
        private var prefix = ""
        override fun reset(reconnected: Boolean) {
            replace = true
            prefix = if (!reconnected && tab.text.isNotEmpty()) {
                val lines = tab.text.replace("\n", "\r\n") + "\r\n" + divider + "\r\n"
                Base64.encodeToString(lines.toByteArray(), Base64.NO_WRAP)
            } else ""
        }

        override fun write(bytes: ByteArray) {
            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
            command("write('$encoded',${tab.number},$replace,'$prefix')", tab.number, bytes.size, replace)
            replace = false
            prefix = ""
        }

    }

    private fun command(script: String, id: Int = 0, bytes: Int = 0, replay: Boolean = false) {
        if (!sessionOpen) return
        val view = webView
        val call = "window.BeaconTerminal && window.BeaconTerminal.$script"
        if (!ready || view == null) pending.add(call, id, bytes, replay)
        else if (id != 0) frames.write(call)
        else evaluate(view, call)
    }

    fun detach() {
        runOnMain {
            session += 1
            sessionOpen = false
            ready = false
            pending.clear()
            destroyCurrentWebView()
        }
    }

    fun copyTextBase64(id: Int, onResult: (String?) -> Unit) {
        runOnMain {
            val view = webView
            if (!sessionOpen || !ready || view == null) {
                onResult(null)
                return@runOnMain
            }
            val at = session
            runCatching {
                view.evaluateJavascript("window.BeaconTerminal ? window.BeaconTerminal.copyTextBase64($id) : ''") { raw ->
                    val value = if (at == session && webView === view) {
                        raw?.removeSurrounding("\"")
                    } else null
                    onResult(value)
                }
            }.onFailure { onResult(null) }
        }
    }

    fun pasteBase64(id: Int, text: String) {
        if (!ready) return
        val encoded = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        command("pasteBase64($id,'$encoded')")
    }

    fun focusTerminal(id: Int) { if (ready) command("focus($id)") }

    private fun onBridgeReady() {
        if (!sessionOpen) return
        val view = webView ?: return
        ready = true
        if (screenReaderMode) command("screenReaderMode(true)")
        pending.drain({ evaluate(view, it) }, onOverflow)
    }

    private fun evaluate(view: WebView, script: String) {
        runCatching { view.evaluateJavascript(script, null) }
    }

    private fun destroyCurrentWebView() {
        val view = webView ?: return
        webView = null
        ready = false
        evaluate(view, "window.BeaconTerminal && window.BeaconTerminal.clear()")
        runCatching {
            view.stopLoading()
            view.loadUrl("about:blank")
            view.clearHistory()
            view.clearCache(true)
            view.clearFormData()
            view.removeJavascriptInterface("BeaconBridge")
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
    }

    private fun rendererGone(view: WebView) {
        if (webView !== view) return
        session += 1
        sessionOpen = false
        ready = false
        pending.clear()
        webView = null
        runCatching {
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        onGone()
    }

    private fun assetResponse(context: Context, name: String, mime: String): WebResourceResponse =
        runCatching { WebResourceResponse(mime, "UTF-8", context.assets.open("terminal/" + name)) }.getOrElse { blockedResponse() }

    private fun blockedResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap<String, String>(), ByteArrayInputStream(ByteArray(0)))

    private inner class TerminalBridge(private val attached: WebView, private val at: Int) {
        private fun post(block: () -> Unit) {
            mainHandler.post { if (at == session && webView === attached && sessionOpen) block() }
        }

        @JavascriptInterface
        fun ready() = post { onBridgeReady() }

        @JavascriptInterface
        fun painted(id: Int) = post { onPainted(id) }

        @JavascriptInterface
        fun snapshot(id: Int, value: String) {
            val text = terminalSnapshot(value)
            post { onSnapshot(id, text) }
        }

        @JavascriptInterface
        fun input(id: Int, value: String, user: Boolean) {
            val text = runCatching { String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() ?: return
            post { onInput(id, text, user) }
        }

        @JavascriptInterface
        fun binary(id: Int, value: String) {
            val bytes = runCatching { Base64.decode(value, Base64.DEFAULT) }.getOrNull() ?: return
            post { onBinary(id, bytes) }
        }

        @JavascriptInterface
        fun resize(id: Int, cols: Int, rows: Int) = post { onResize(id, cols, rows) }

        @JavascriptInterface
        fun select() = post { attached.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    }
}
