package dev.hermes.android.ui

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.PictureInPictureUiState
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import dev.hermes.android.BeaconTheme
import dev.hermes.android.push.serviceText
import java.io.File
import kotlinx.coroutines.launch

class ChatVideoActivity : ComponentActivity() {
    private var playback: ChatVideoPlayback? = null
    private var inPip by mutableStateOf(false)
    private var registered = false
    private var returningToChat = false
    private val lock = LockGate(this, pip = true)
    private val locked get() = lock.locked
    private val backToChat = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeToChat()
    }
    private val toggleAction get() = "$packageName.CHAT_VIDEO_TOGGLE"
    private val onPipAction = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == toggleAction && isInPictureInPictureMode) {
                if (locked) pauseForLock() else playback?.toggle()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lock.onCreate(savedInstanceState)
        val player = ChatVideoPlayback.current?.takeIf { it.full && !it.released } ?: run { finish(); return }
        playback = player
        pauseForLock()
        onBackPressedDispatcher.addCallback(this, backToChat)
        player.fullScreenArrived(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyBeaconWindowPrivacy(this)
        setImmersive()
        ContextCompat.registerReceiver(this, onPipAction, IntentFilter(toggleAction), ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        lifecycleScope.launch {
            snapshotFlow { locked }.collect { if (it) pauseForLock() }
        }
        lifecycleScope.launch {
            snapshotFlow { locked to inPip }.collect { backToChat.isEnabled = !inPip && !locked }
        }
        setContent {
            val language = nativeLanguageFor(androidx.compose.ui.platform.LocalConfiguration.current.locales[0])
            NativeLocalization(language) { BeaconTheme(player.dark, player.skin) {
                LaunchedEffect(player.playing, player.ratio, player.callActive, inPip, locked) {
                    if (player.playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    if (isInPictureInPictureMode && player.callActive) {
                        finish()
                        return@LaunchedEffect
                    }
                    if (supportsPip()) runCatching { setPictureInPictureParams(pipParams(player)) }
                }
                LaunchedEffect(player.ratio, inPip) {
                    if (!inPip && player.ratio > 1f) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                val title = uiText("Lock Beacon")
                if (locked) LockBeaconScreen(uiText("Beacon is locked. Unlock to watch videos."), uiText("Unlock")) {
                    askForUnlock(this@ChatVideoActivity, title) { lock.unlocked() }
                } else VideoStage(player, fullscreen = true, inPip = inPip, onFullscreen = {}, onClose = ::closeToChat) {
                    val materialize: suspend () -> File = {
                        player.pause()
                        player.export()
                    }
                    AttachmentActions(player.name, player.mime, materialize, foreground = Color.White) { actions, feedback ->
                        Column(Modifier.fillMaxWidth().background(Color(0xc6000000)).windowInsetsPadding(WindowInsets.displayCutout)) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = ::closeToChat) { Icon(Icons.Rounded.Close, uiText("Exit full screen"), tint = Color.White) }
                                FileName(player.name, Modifier.weight(1f), LocalTextStyle.current.copy(color = Color.White))
                                actions()
                            }
                            feedback()
                        }
                    }
                }
            } }
        }
    }

    override fun onStart() {
        super.onStart()
        lock.onStart()
        pauseForLock()
    }

    override fun onResume() {
        super.onResume()
        applyBeaconWindowPrivacy(this)
        inPip = isInPictureInPictureMode
        pauseForLock()
        backToChat.isEnabled = !inPip && !locked
        if (supportsPip()) playback?.let { runCatching { setPictureInPictureParams(pipParams(it)) } }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val player = playback ?: return
        if (!canPip() || !player.playing || player.callActive) return
        inPip = true
        backToChat.isEnabled = false
        if (Build.VERSION.SDK_INT < 31 && !runCatching { enterPictureInPictureMode(pipParams(player)) }.getOrDefault(false)) {
            inPip = false
            backToChat.isEnabled = true
        }
    }

    @androidx.annotation.RequiresApi(31)
    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= 35 && pipState.isTransitioningToPip) { inPip = true; backToChat.isEnabled = false }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        backToChat.isEnabled = !inPip && !locked
        lock.pictureInPicture(isInPictureInPictureMode)
        pauseForLock()
        if (inPip) {
            playback?.fullScreenLeftForeground()
        } else setImmersive()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isInPictureInPictureMode) setImmersive()
    }

    override fun onStop() {
        if (lock.onStop(!returningToChat)) {
            applyBeaconWindowPrivacy(this)
        }
        super.onStop()
        if (isChangingConfigurations || returningToChat) return
        playback?.fullScreenLeftForeground()
        if (!isInPictureInPictureMode) playback?.close()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lock.save(outState)
    }

    override fun onDestroy() {
        if (registered) unregisterReceiver(onPipAction)
        if (!isChangingConfigurations) {
            if (returningToChat) playback?.returnInline() else playback?.close()
        }
        super.onDestroy()
    }

    private fun closeToChat() {
        returningToChat = true
        finish()
    }

    private fun pauseForLock() {
        if (locked) playback?.pause()
    }

    private fun setImmersive() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun supportsPip() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun canPip(): Boolean = supportsPip() && !locked && LockLeaveStore.choice(this) == "off" &&
        !LockLeaveStore.privateScreen(this) && !LockLeaveStore.blockScreenshots(this)

    private fun pipParams(player: ChatVideoPlayback): PictureInPictureParams {
        val playing = player.playing
        val action = if (playing) serviceText(this, "Pause video") else serviceText(this, "Play video")
        val icon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val intent = PendingIntent.getBroadcast(this, 0, Intent(toggleAction).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val actions = if (locked) emptyList() else listOf(RemoteAction(Icon.createWithResource(this, icon), action, action, intent))
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((player.ratio.coerceIn(.44f, 2.38f) * 1000).toInt(), 1000))
            .setActions(actions)
        if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(canPip() && playing && !player.callActive)
        return builder.build()
    }
}
