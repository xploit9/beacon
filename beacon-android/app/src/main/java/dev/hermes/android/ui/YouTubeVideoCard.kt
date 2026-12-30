package dev.hermes.android.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconApplication
import kotlinx.coroutines.delay

@Composable internal fun YouTubeVideoCard(id: String, title: String) {
    val context = LocalContext.current
    val links = androidx.compose.ui.platform.LocalUriHandler.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val call by (context.applicationContext as BeaconApplication).calls.state.collectAsStateWithLifecycle()
    var tapped by remember(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    var ready by remember(id, tapped) { mutableStateOf(false) }
    var playing by remember(id, tapped) { mutableStateOf(false) }
    var custom by remember(id) { mutableStateOf<View?>(null) }
    var hideCustom by remember(id) { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    fun closeFullScreen() {
        hideCustom?.onCustomViewHidden()
        custom = null
        hideCustom = null
    }
    fun stopEmbed() {
        closeFullScreen()
        tapped = false
    }
    val url = youtubePlaybackUrl(id, tapped && !failed, call.active)
    LaunchedEffect(call.active, failed) { if (call.active || failed) stopEmbed() }
    DisposableEffect(lifecycle, id) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stopEmbed()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); closeFullScreen() }
    }
    LaunchedEffect(url, ready) {
        if (url != null && !ready) { delay(16_000); failed = true }
    }
    val openLabel = uiText("Open YouTube")
    val playLabel = uiText("Play YouTube video")
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        if (url == null || failed) {
            Column(Modifier.fillMaxWidth().aspectRatio(16f / 9).testTag(if (failed) "youtube-video-fallback" else "youtube-video-card")
                .clickable(enabled = !call.active, role = Role.Button, onClickLabel = if (failed) openLabel else playLabel) {
                    if (failed) openYouTube(context, links, id) else tapped = true
                }.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(Icons.Rounded.PlayCircleOutline, null, Modifier.size(60.dp), tint = MaterialTheme.colorScheme.primary)
                Text(title.ifBlank { playLabel }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (failed) Text(openLabel, style = MaterialTheme.typography.labelMedium)
            }
        } else {
            AndroidView(factory = { host ->
                youtubeView(host, url, onReady = { ready = true }, onPlaying = { playing = true }, onError = { failed = true }, onCustomView = { full, callback ->
                    custom = full
                    hideCustom = callback
                })
            }, onRelease = { it.stopLoading(); it.destroy() },
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9).testTag(if (playing) "youtube-video-playing" else "youtube-video-embed"))
            TextButton(onClick = { stopEmbed(); openYouTube(context, links, id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(openLabel) }
        }
    }
    custom?.takeUnless { call.active || failed }?.let { video ->
        Dialog(onDismissRequest = ::closeFullScreen,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            AndroidView(factory = { host -> FrameLayout(host).apply {
                (video.parent as? ViewGroup)?.removeView(video)
                addView(video, FrameLayout.LayoutParams(-1, -1))
            } }, onRelease = { it.removeAllViews() }, modifier = Modifier.fillMaxSize().background(Color.Black))
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun youtubeView(
    context: Context, embed: String, onReady: () -> Unit, onPlaying: () -> Unit, onError: () -> Unit,
    onCustomView: (View?, WebChromeClient.CustomViewCallback?) -> Unit,
): WebView = WebView(context).apply {
    val base = "https://${context.packageName}"
    settings.javaScriptEnabled = true
    settings.mediaPlaybackRequiresUserGesture = false
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
    webChromeClient = object : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) = onCustomView(view, callback)
        override fun onHideCustomView() = onCustomView(null, null)
    }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return request.url.scheme != "https"
            when (request.url.toString()) {
                "$base/player-ready" -> onReady()
                "$base/player-playing" -> onPlaying()
                "$base/player-error" -> onError()
            }
            return true
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (request.isForMainFrame) onError()
        }
    }
    loadDataWithBaseURL(base, """
        <!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
        <meta name="referrer" content="strict-origin-when-cross-origin">
        <style>html,body,iframe{margin:0;width:100%;height:100%;border:0;background:#000}</style>
        <iframe id="video" title="YouTube video" src="$embed&amp;enablejsapi=1&amp;origin=$base" allow="autoplay; encrypted-media; picture-in-picture" allowfullscreen></iframe>
        <script src="https://www.youtube.com/iframe_api"></script>
        <script>
        function onYouTubeIframeAPIReady() {
          new YT.Player('video', {events:{
            onReady:function(){location.href='/player-ready';},
            onStateChange:function(e){if(e.data===1){location.href='/player-playing';}},
            onError:function(){location.href='/player-error';}
          }});
        }
        </script>
    """.trimIndent(), "text/html", "UTF-8", null)
}

private fun openYouTube(context: Context, links: androidx.compose.ui.platform.UriHandler, id: String) {
    val uri = Uri.parse("https://www.youtube.com/watch?v=$id")
    val intent = Intent(Intent.ACTION_VIEW, uri)
    try { context.startActivity(Intent(intent).setPackage("com.google.android.youtube")) }
    catch (_: ActivityNotFoundException) { links.openUri(uri.toString()) }
}
