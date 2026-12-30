package dev.hermes.android.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.cameraPendingMarker
import dev.hermes.android.deleteCameraReservation
import dev.hermes.android.data.TOO_MANY_PICTURES_LINE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun reserveCameraPhoto(directory: File, now: LocalDateTime = LocalDateTime.now()): File {
    directory.mkdirs()
    val stem = now.format(DateTimeFormatter.ofPattern("'IMG_'yyyyMMdd_HHmmss", Locale.ROOT))
    var file = File(directory, "$stem.jpg")
    var next = 2
    while (!file.createNewFile()) {
        file = File(directory, "${stem}_$next.jpg")
        next++
    }
    return file
}

private fun Context.cameraTaskId(): Int? {
    var current: Context? = this
    while (current != null) {
        if (current is Activity) return current.taskId
        current = (current as? ContextWrapper)?.baseContext
    }
    return null
}

@Composable
internal fun chatCameraAction(vm: BeaconViewModel, ui: AppState, chat: ComposerChat, hasRoom: () -> Boolean): AttachAction {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun directory() = File(vm.app.cacheDir, "camera")
    var photo by rememberSaveable { mutableStateOf<String?>(null) }
    var request by rememberSaveable { mutableStateOf<String?>(null) }
    var takenEarly by rememberSaveable { mutableStateOf(false) }
    var reserving by remember { mutableStateOf(false) }

    fun canAttach() = vm.authenticatedScope() != null && (vm.client != null || vm.restoredScope() != null)
    fun finish(taken: Boolean) {
        val name = photo
        photo = null
        request = null
        takenEarly = false
        if (name == null) return
        vm.viewModelScope.launch(Dispatchers.IO) {
            val file = File(directory(), name)
            if (taken) vm.attachCameraReservation(file) else deleteCameraReservation(file)
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        if (taken && photo != null && !canAttach()) takenEarly = true else finish(taken)
    }
    LaunchedEffect(ui.connected, takenEarly, chat.sessionId, ui.restoringSession, ui.authenticated) {
        if (takenEarly && (canAttach() || ui.authenticated && !ui.restoringSession && vm.authenticatedScope() == null)) finish(true)
    }

    fun takePhoto() {
        val admitted = request
        val chatScope = vm.authenticatedScope()
        if (admitted == null || chatScope == null || admitted != vm.attachmentPickerRequest()) {
            request = null
            vm.notice("The chat changed. Attach it again.")
            return
        }
        reserving = true
        scope.launch {
            var reservation: File? = null
            try {
                val task = context.cameraTaskId() ?: -1
                val uri = withContext(Dispatchers.IO) {
                    val file = reserveCameraPhoto(directory()).also { reservation = it }
                    cameraPendingMarker(file).writeText("$task\n$admitted\n${java.util.UUID.randomUUID()}\n${chatScope.copy(profile = "", session = "").key}")
                    FileProvider.getUriForFile(context, context.packageName + ".files", file)
                }
                photo = reservation?.name
                launcher.launch(uri)
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.IO) { reservation?.let(::deleteCameraReservation) }
                photo = null
                request = null
                if (e is CancellationException) throw e
                vm.notice("No camera app is available")
            } finally { reserving = false }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePhoto() else { request = null; vm.notice("Allow camera access to take a photo.") }
    }
    return AttachAction("Camera", Icons.Rounded.PhotoCamera, "camera", photo == null && !reserving) {
        if (!hasRoom()) { vm.notice(TOO_MANY_PICTURES_LINE); return@AttachAction }
        request = vm.attachmentPickerRequest()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) takePhoto()
        else permission.launch(Manifest.permission.CAMERA)
    }
}
