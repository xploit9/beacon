package dev.hermes.android.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.Context
import android.content.Intent
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.assist.AssistPurpose
import dev.hermes.android.assist.AssistTarget
import dev.hermes.android.assist.openBeaconIntent
import dev.hermes.android.share.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 302: the three App Functions, using the Android 16 platform API already present in compileSdk 36.
 *
 * The platform maps [APP_FUNCTION_ASK_HERMES], [APP_FUNCTION_SEND_TO_CHAT] and [APP_FUNCTION_START_CALL] to this service.
 * Each opens an existing Beacon screen and returns only its status; nothing is sent or called until the owner taps.
 *
 * shortcut: replace with androidx.appfunctions when the project moves to AGP 9.1+ and compileSdk 37.
 */
internal const val BEACON_APP_FUNCTIONS = "dev.hermes.android.appfunctions.BeaconAppFunctions"
internal const val APP_FUNCTION_ASK_HERMES = "$BEACON_APP_FUNCTIONS#askHermes"
internal const val APP_FUNCTION_SEND_TO_CHAT = "$BEACON_APP_FUNCTIONS#sendToChat"
internal const val APP_FUNCTION_START_CALL = "$BEACON_APP_FUNCTIONS#startCall"

internal enum class AppFunctionAction {
    /** Opens a new chat in the active profile with the prompt prefilled in the composer. Never sends it. */
    AskHermes,
    /** Opens the share chooser with the text ready to add to a chat. The owner picks the chat and taps Send. */
    SendToChat,
    /** Opens the assistant drawer with its Call Beacon button. The owner taps Call to start the call. */
    StartCall,
}

internal enum class AppFunctionLaunchRoute { NewChatDraft, ShareChooser, AssistantDrawer, SignIn }

internal data class AppFunctionLaunch(val route: AppFunctionLaunchRoute, val text: String = "") {
    val status: String get() = if (route == AppFunctionLaunchRoute.SignIn) "not_signed_in" else "opened"
}

/** Same cleanup the share chooser gives text before it reaches a composer, capped at the one shared limit (B5 review fix 9). */
internal fun appFunctionDraft(text: String): String {
    val kept = cleanLine(text).take(SHARE_TEXT_LIMIT)
    return if (kept.lastOrNull()?.isHighSurrogate() == true) kept.dropLast(1) else kept
}

internal fun appFunctionLaunch(action: AppFunctionAction, signedIn: Boolean, text: String = ""): AppFunctionLaunch {
    if (!signedIn) return AppFunctionLaunch(AppFunctionLaunchRoute.SignIn)
    return when (action) {
        AppFunctionAction.AskHermes -> AppFunctionLaunch(AppFunctionLaunchRoute.NewChatDraft, appFunctionDraft(text))
        AppFunctionAction.SendToChat -> AppFunctionLaunch(AppFunctionLaunchRoute.ShareChooser, appFunctionDraft(text))
        AppFunctionAction.StartCall -> AppFunctionLaunch(AppFunctionLaunchRoute.AssistantDrawer)
    }
}

/** The share sheet and the sign-in gate use the same cached sign-in read. Keep it off the binder's main thread. */
internal suspend fun appFunctionSignedIn(context: Context): Boolean = withContext(Dispatchers.IO) {
    val app = context.applicationContext as? BeaconApplication ?: return@withContext false
    try { shareScope(app) != null } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }
}

private fun beaconIntent(context: Context): Intent = Intent(context, BeaconActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

internal suspend fun openAppFunctionLaunch(context: Context, launch: AppFunctionLaunch) {
    when (launch.route) {
        AppFunctionLaunchRoute.NewChatDraft -> {
            val app = context.applicationContext as BeaconApplication
            val id = java.util.UUID.randomUUID().toString()
            val saved = withContext(Dispatchers.IO) { saveShare(app, SharedContent(launch.text, emptyList()), ShareTarget.NewChat, id) }
            context.startActivity(if (saved) beaconIntent(context).putExtra(SHARE_ID_EXTRA, id) else beaconIntent(context))
        }
        AppFunctionLaunchRoute.ShareChooser -> context.startActivity(Intent(context, ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, launch.text)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        AppFunctionLaunchRoute.AssistantDrawer -> context.startActivity(openBeaconIntent(context, AssistTarget(AssistPurpose.ReadyToCall)))
        AppFunctionLaunchRoute.SignIn -> context.startActivity(beaconIntent(context))
    }
}

@RequiresApi(36)
class BeaconAppFunctions : AppFunctionService() {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        work.cancel()
        super.onDestroy()
    }

    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        val action = when (request.functionIdentifier) {
            APP_FUNCTION_ASK_HERMES -> AppFunctionAction.AskHermes
            APP_FUNCTION_SEND_TO_CHAT -> AppFunctionAction.SendToChat
            APP_FUNCTION_START_CALL -> AppFunctionAction.StartCall
            else -> {
                callback.onError(AppFunctionException(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "Unknown app function."))
                return
            }
        }
        val text = runCatching {
            when (action) {
                AppFunctionAction.AskHermes -> request.parameters?.getPropertyString("prompt")
                AppFunctionAction.SendToChat -> request.parameters?.getPropertyString("text")
                AppFunctionAction.StartCall -> null
            }
        }.getOrNull().orEmpty()
        val app = applicationContext
        work.launch {
            val launch = appFunctionLaunch(action, appFunctionSignedIn(app), text)
            withContext(Dispatchers.Main) {
                if (cancellationSignal.isCanceled) {
                    callback.onError(AppFunctionException(AppFunctionException.ERROR_CANCELLED, "Cancelled."))
                    return@withContext
                }
                try {
                    openAppFunctionLaunch(app, launch)
                } catch (_: Exception) {
                    callback.onError(AppFunctionException(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, "Could not open Beacon."))
                    return@withContext
                }
                val result = GenericDocument.Builder<GenericDocument.Builder<*>>("", "", "dev.hermes.android.appfunctions.Response")
                    .setPropertyString(ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE, launch.status)
                    .build()
                callback.onResult(ExecuteAppFunctionResponse(result))
            }
        }
    }
}
