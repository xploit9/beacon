package dev.hermes.android.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ext.SdkExtensions
import android.view.SurfaceView
import android.view.View
import android.widget.photopicker.EmbeddedPhotoPickerClient
import android.widget.photopicker.EmbeddedPhotoPickerFeatureInfo
import android.widget.photopicker.EmbeddedPhotoPickerProviderFactory
import android.widget.photopicker.EmbeddedPhotoPickerSession
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresExtension
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicBoolean

/** Row 258: Android 14+ with SDK extension 15 has the embedded recent-photo grid; everything else keeps PickVisualMedia. */
internal const val EMBEDDED_PICKER_MIN_SDK = 34
internal const val EMBEDDED_PICKER_MIN_EXTENSION = 15
private const val EMBEDDED_PICKER_SERVICE = "com.android.photopicker.core.embedded.EmbeddedService.BIND"

internal fun embeddedPhotoPickerAvailable(sdkInt: Int, extensionVersion: Int): Boolean =
    sdkInt >= EMBEDDED_PICKER_MIN_SDK && extensionVersion >= EMBEDDED_PICKER_MIN_EXTENSION

/** Reads the device's real SDK extension without crashing on the API 29 floor. */
@SuppressLint("NewApi")
@ChecksSdkIntAtLeast(api = EMBEDDED_PICKER_MIN_SDK, extension = EMBEDDED_PICKER_MIN_EXTENSION)
internal fun embeddedPhotoPickerOnDevice(context: Context? = null): Boolean {
    if (Build.VERSION.SDK_INT < EMBEDDED_PICKER_MIN_SDK) return false
    val extension = runCatching { SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) }.getOrDefault(0)
    if (!embeddedPhotoPickerAvailable(Build.VERSION.SDK_INT, extension)) return false
    return context == null || runCatching {
        context.packageManager.queryIntentServices(Intent(EMBEDDED_PICKER_SERVICE), 0).isNotEmpty()
    }.getOrDefault(false)
}

/** One more thing to attach: a row of the + panel and, over the recent photos, a chip. */
internal class AttachAction(val label: String, val icon: ImageVector, val tag: String, val enabled: Boolean, val open: () -> Unit)

private const val PICKER_KEEPS_KEYS_MS = 1_000L

/**
 * The picker is a window of its own inside this view, and a touch in it takes the keys. Android 14 then never tells the sheet of a Back, and later
 * versions drop one that is older than 100 ms. So the sheet takes the keys back, once the picker's search has no keyboard open.
 */
private class PickerSurface(context: Context) : SurfaceView(context) {
    private val takeKeysBack = object : Runnable {
        override fun run() {
            if (ViewCompat.getRootWindowInsets(this@PickerSurface)?.isVisible(WindowInsetsCompat.Type.ime()) == true) postDelayed(this, PICKER_KEEPS_KEYS_MS)
            // SurfaceView's own way to say so: it hands the keys to the picker with its focus, and back without it.
            else onFocusChanged(false, View.FOCUS_DOWN, null)
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        removeCallbacks(takeKeysBack)
        if (!hasWindowFocus) postDelayed(takeKeysBack, PICKER_KEEPS_KEYS_MS)
    }
}

/** Row 258: the system's own recent-photo grid in a half-height sheet, up to [room] at once, with the other things to attach above it. */
@SuppressLint("NewApi")
@Suppress("DEPRECATION")
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
@RequiresExtension(extension = Build.VERSION_CODES.UPSIDE_DOWN_CAKE, version = 15)
@Composable
internal fun EmbeddedRecentPhotosPicker(room: Int, onPicked: (List<Uri>) -> Unit, onComplete: () -> Unit, onError: () -> Unit, onDismiss: () -> Unit, actions: List<AttachAction>) {
    val context = LocalContext.current
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val displayId = remember(view) { view.display?.displayId ?: 0 }
    val provider = remember(context) { EmbeddedPhotoPickerProviderFactory.create(context.applicationContext) }
    var hostToken by remember { mutableStateOf<IBinder?>(null) }
    var surfaceSize by remember { mutableStateOf(IntSize.Zero) }
    var session by remember { mutableStateOf<EmbeddedPhotoPickerSession?>(null) }
    var selected by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val onPickedNow = rememberUpdatedState(onPicked)
    val onCompleteNow = rememberUpdatedState(onComplete)
    val onErrorNow = rememberUpdatedState(onError)
    val onDismissNow = rememberUpdatedState(onDismiss)
    val ready = hostToken != null && surfaceSize.width > 0 && surfaceSize.height > 0
    // Android's grid in Beacon's own colour and theme, which may differ from the phone's. Its picker reads the accent as hex RGB, not as the packed
    // colour the parameter names, and fails on one close to black or white.
    val accent = MaterialTheme.colorScheme.primary
    val night = if (MaterialTheme.colorScheme.background.luminance() < .5f) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    val featureInfo = remember {
        EmbeddedPhotoPickerFeatureInfo.Builder().setMimeTypes(listOf("image/*")).setMaxSelectionLimit(room).setOrderedSelection(true).setThemeNightMode(night)
            .apply { if (accent.luminance() in .06f..0.89f) setAccentColor(accent.toArgb().toLong() and 0xFFFFFF) }.build()
    }
    LaunchedEffect(ready, hostToken, provider) {
        val token = hostToken ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        val active = AtomicBoolean(true)
        // A new grid starts with nothing ticked.
        selected = emptyList()
        var failureReported = false
        var openedSession: EmbeddedPhotoPickerSession? = null
        try {
            val opened = CompletableDeferred<EmbeddedPhotoPickerSession?>()
            val client = object : EmbeddedPhotoPickerClient {
                // The page may be gone before Android answers: the grid it opened is closed either way.
                override fun onSessionOpened(arrived: EmbeddedPhotoPickerSession) { if (active.get()) { openedSession = arrived; opened.complete(arrived) } else runCatching { arrived.close() } }
                override fun onSessionError(throwable: Throwable) {
                    if (active.get() && !failureReported) { failureReported = true; onErrorNow.value() }
                    if (!opened.isCompleted) opened.complete(null)
                }
                override fun onUriPermissionGranted(uris: List<Uri>) { if (active.get()) selected = (selected + uris).distinct() }
                override fun onUriPermissionRevoked(uris: List<Uri>) { if (active.get()) selected = selected.filterNot { it in uris } }
                override fun onSelectionComplete() { if (active.get()) { onPickedNow.value(selected); onCompleteNow.value() } }
            }
            val openedNow = try {
                provider.openSession(token, displayId, surfaceSize.width, surfaceSize.height, featureInfo, Dispatchers.Main.immediate.asExecutor(), client)
                opened.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (openedNow == null) {
                if (active.get() && !failureReported) { failureReported = true; onErrorNow.value() }
                return@LaunchedEffect
            }
            session = openedNow
            openedNow.notifyPhotoPickerExpanded(true)
            awaitCancellation()
        } finally {
            active.set(false)
            val ended = openedSession
            if (ended != null) {
                runCatching { ended.close() }
                if (session === ended) session = null
            }
        }
    }
    LaunchedEffect(session, surfaceSize) {
        session?.notifyResized(surfaceSize.width, surfaceSize.height)
    }
    LaunchedEffect(session, configuration) {
        session?.notifyConfigurationChanged(configuration)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { onDismissNow.value() } })
            Surface(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight(.55f).testTag("recent-photos-picker"),
                shape = RoundedCornerShape(topStart = BeaconCorners.Panel, topEnd = BeaconCorners.Panel), color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.navigationBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            actions.forEach { action ->
                                // Row 258: the ticked photos are handed over before Files, Camera or Contact opens.
                                AssistChip(onClick = { if (selected.isNotEmpty()) onPickedNow.value(selected); action.open() }, label = { Text(uiText(action.label)) }, enabled = action.enabled,
                                    leadingIcon = { Icon(action.icon, null, Modifier.size(18.dp)) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("photos-${action.tag}"))
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("recent-photos-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
                    }
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f).onSizeChanged { surfaceSize = IntSize(it.width, it.height) },
                        factory = { hostContext ->
                            val surface = PickerSurface(hostContext).apply {
                                setZOrderOnTop(true)
                            }
                            surface.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                                override fun onViewAttachedToWindow(attached: View) { hostToken = surface.hostToken }
                                override fun onViewDetachedFromWindow(detached: View) { hostToken = null }
                            })
                            surface
                        },
                        update = { hostView -> session?.surfacePackage?.let { hostView.setChildSurfacePackage(it) } },
                    )
                }
            }
        }
    }
}

/** Keeps the API 34 / extension 15 composable behind the same device check that selects it. */
@SuppressLint("NewApi")
@Composable
internal fun EmbeddedRecentPhotosPickerIfAvailable(room: Int, onPicked: (List<Uri>) -> Unit, onComplete: () -> Unit, onError: () -> Unit, onDismiss: () -> Unit, actions: List<AttachAction>) {
    val context = LocalContext.current
    val available = remember { embeddedPhotoPickerOnDevice(context) }
    if (!available) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    EmbeddedRecentPhotosPicker(room, onPicked, onComplete, onError, onDismiss, actions)
}
