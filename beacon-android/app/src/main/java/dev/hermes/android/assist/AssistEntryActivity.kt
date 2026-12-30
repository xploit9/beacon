package dev.hermes.android.assist

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import dev.hermes.android.BeaconActivity
import dev.hermes.android.phone.deviceLockedNow
import dev.hermes.android.voice.carReplyAudioRoute

/**
 * The phone's assist gesture (hold power, corner swipe, assistant button) lands here when Beacon is the default assistant.
 * So do the headset voice buttons the owner chose Beacon for: the Bluetooth earbud's voice key and a wired headset's long press
 * on the lock screen. A headset press starts a call only while a headset, Bluetooth or car route is connected; without one,
 * or without a proven caller, Beacon opens the assistant drawer ready to call. Locked, a call-at-once target uses the overlay
 * when Beacon is the assistant, and everything else asks for the unlock first.
 */
class AssistEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreated entry has already handed its gesture over; only a fresh launch makes a token.
        if (savedInstanceState == null) {
            // Any app can open this entry with ASSIST, so only the system's own gesture starts a call there; the headset buttons
            // need a connected audio route to prove a real press before they start a call at once.
            val headset = isHeadsetVoiceAction(intent?.action) && carReplyAudioRoute(this)
            val target = assistEntryTarget(intent?.action, fromSystemAssist(), headset)
            val locked = deviceLockedNow(this)
            if (locked && target.purpose == AssistPurpose.Call && BeaconVoiceInteractionService.show()) {
                // The fresh overlay conversation talks untrusted over the lock screen; no full app opens behind it.
            } else if (locked) {
                AssistUnlockActivity.open(this, target)
            } else {
                startActivity(
                    Intent(this, BeaconActivity::class.java)
                        .setAction(ACTION_ASSIST_CALL)
                        .putExtra(EXTRA_ASSIST_TOKEN, AssistGestures.issue(target = target))
                        // A headset button starts a call without Beacon having to be the phone's chosen assistant.
                        // Other non-default purposes ride along only so a process restart restores them; only Call skips the role check.
                        .apply { if (headset || target.purpose != AssistPurpose.Call) putExtra(EXTRA_ASSIST_PURPOSE, target.purpose.name) }
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }
    }

    /** The platform's assist gesture comes from the system server, System UI, or the phone's current home/assistant host. */
    private fun fromSystemAssist(): Boolean {
        // Only the launched-from package is set by the system; a referrer is caller-supplied and can be forged on older versions.
        val caller = if (Build.VERSION.SDK_INT >= 34) launchedFromPackage else null
        val home = runCatching {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY,
            )?.activityInfo?.packageName
        }.getOrNull()
        return assistCallerTrusted(caller, home, packageName)
    }
}
