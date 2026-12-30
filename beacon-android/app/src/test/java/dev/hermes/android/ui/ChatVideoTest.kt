package dev.hermes.android.ui

import android.media.AudioManager
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ChatVideoTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val source = File(module, "src/main/java/dev/hermes/android")

    @Test fun videoDoesNotTreatDeniedMediaFocusAsABeaconCall() {
        val controls = File(source, "ui/ChatVideoControls.kt").readText().substringAfter("if (player.failure || player.callActive || player.soundHeld)")
        assertTrue("only the Beacon call flag chooses the call wording", "if (player.callActive) \"End the call to play video\"" in controls)
        val play = File(source, "ui/ChatVideoPlayback.kt").readText().substringAfter("fun play()").substringBefore("fun pause()")
        assertTrue("starting playback clears the previous focus denial",
            play.indexOf("soundHeld = false", play.indexOf("player.start()")) > play.indexOf("player.start()"))
    }

    @Test fun theWarmUpRunsOnlyOnUnmeteredWifiWithNoSaverOn() {
        val clean = dev.hermes.android.data.WarmConditions()
        assertTrue(videoWarmAllowed(wifi = true, conditions = clean))
        assertFalse("mobile data", videoWarmAllowed(wifi = false, conditions = clean))
        assertFalse("metered Wi-Fi", videoWarmAllowed(wifi = true, conditions = clean.copy(metered = true)))
        assertFalse("Data Saver", videoWarmAllowed(wifi = true, conditions = clean.copy(dataSaver = true)))
        assertFalse("Battery Saver", videoWarmAllowed(wifi = true, conditions = clean.copy(powerSave = true)))
    }

    @Test fun videoKeepsPlayingWhenNotificationFocusCanDuck() {
        assertFalse(pauseVideoOnFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK))
        assertTrue(pauseVideoOnFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT))
        assertTrue(pauseVideoOnFocusChange(AudioManager.AUDIOFOCUS_LOSS))
        assertFalse(pauseVideoOnFocusChange(AudioManager.AUDIOFOCUS_GAIN))
    }

    @Test fun positionIdentityIncludesTheAccountProfileChatAndVideo() {
        val scope = Scope("https://example.com", "owner", "profile", "chat")
        val reference = NativeReference.LocalMedia("/tmp/video.mp4", "chat", null)
        val key = videoKey(scope, reference)
        assertTrue(key.startsWith(videoProfilePrefix(scope)))
        assertTrue(key.startsWith(videoChatPrefix(scope)))
        assertFalse(videoKey(scope.copy(session = "next"), reference).startsWith(videoChatPrefix(scope)))
        assertFalse(videoKey(scope.copy(profile = "work"), reference).startsWith(videoProfilePrefix(scope)))
        assertTrue(videoKey(scope.copy(profile = "work"), reference).startsWith(videoAccountPrefix(scope)))
        assertFalse(videoKey(scope.copy(owner = "another"), reference).startsWith(videoAccountPrefix(scope)))
        assertEquals(key, videoKey(scope.copy(), reference.copy()))
        listOf(scope.copy(owner = "another"), scope.copy(profile = "work"), scope.copy(session = "next"))
            .forEach { assertNotEquals(key, videoKey(it, reference)) }
        assertNotEquals(key, videoKey(scope, reference.copy(path = "/tmp/other.mp4")))
        assertNotEquals(key, videoKey(scope, reference.copy(snapshot = "version")))
    }

    @Test fun youTubeAcceptsRecognizedLinksAndLoadsOnlyOnTap() {
        val id = "AbCdEf_01-2"
        listOf("https://youtu.be/$id", "https://www.youtube.com/watch?v=$id",
            "https://m.youtube.com/shorts/$id", "https://www.youtube-nocookie.com/embed/$id")
            .forEach { assertEquals(id, youtubeVideoId(it)) }
        listOf("https://youtube.com.example.com/watch?v=$id", "https://youtube.com${'@'}evil.example/watch?v=$id",
            "https://youtube.com/watch?v=invalid", "https://youtu.be/$id/more")
            .forEach { assertNull(youtubeVideoId(it)) }
        assertNull(youtubePlaybackUrl(id, tapped = false))
        assertNull(youtubePlaybackUrl(id, tapped = true, callActive = true))
        assertEquals("https://www.youtube-nocookie.com/embed/$id?autoplay=1&playsinline=1",
            youtubePlaybackUrl(id, tapped = true))
    }

    @Test fun aLockedVideoPausesOnEveryDecisionAndNeverAutoResumes() {
        val video = File(source, "ui/ChatVideoActivity.kt").readText().replace("\r\n", "\n")
        val create = video.substringAfter("override fun onCreate(").substringBefore("setContent {")
        val decision = create.indexOf("lock.onCreate(savedInstanceState)")
        assertTrue("the lock is decided before the first video frame", decision >= 0)
        assertTrue("a locked create pauses the player before the cover composes",
            create.indexOf("pauseForLock()") > decision)
        assertTrue("the helper pauses only while locked",
            "private fun pauseForLock() {\n        if (locked) playback?.pause()\n    }" in video)
        val start = video.substringAfter("override fun onStart()").substringBefore("\n    }", "")
        assertTrue("a return check pauses after it applies the lock",
            "lock.onStart()" in start && start.indexOf("pauseForLock()") > start.indexOf("lock.onStart()"))
        val pip = video.substringAfter("override fun onPictureInPictureModeChanged(").substringBefore("\n    }", "")
        assertTrue("PiP entry and expansion apply the lock and pause",
            "lock.pictureInPicture(isInPictureInPictureMode)" in pip &&
                pip.indexOf("pauseForLock()") > pip.indexOf("lock.pictureInPicture(isInPictureInPictureMode)"))
        assertTrue("a shared lock that changes while video is alive also pauses it",
            "snapshotFlow { locked }.collect { if (it) pauseForLock() }" in create)
        assertTrue("a locked PiP action cannot resume video",
            "if (locked) pauseForLock() else playback?.toggle()" in video)
        assertTrue("a locked PiP window exposes no play or pause action",
            "if (locked) emptyList() else listOf(RemoteAction(" in video)
        assertTrue("auto-PiP requires the lock to be off and the screen unlocked",
            "supportsPip() && !locked && LockLeaveStore.choice(this) == \"off\"" in video &&
                "builder.setAutoEnterEnabled(canPip() && playing && !player.callActive)" in video)
        assertTrue("unlock clears the shared lock and records fresh grace without resuming",
            "askForUnlock(this@ChatVideoActivity, title) { lock.unlocked() }" in video)
        assertFalse("video activity never starts playback outside an explicit play control",
            "playback?.play()" in video || "player.play()" in video || "playback?.toggle()" in video.substringAfter("override fun onResume()").substringBefore("override fun onUserLeaveHint()"))

        val playback = File(source, "ui/ChatVideoPlayback.kt").readText().replace("\r\n", "\n")
        val pause = playback.substringAfter("fun pause()").substringBefore("private fun pauseDecoder()")
        val decoder = playback.substringAfter("private fun pauseDecoder()").substringBefore("private fun focusChanged")
        assertTrue("pause cancels queued playback and abandons focus",
            "wantsPlay = false" in pause && "pauseDecoder()" in pause && "abandonFocus()" in pause)
        assertTrue("pause stops the decoder and saves the position",
            "tick()" in decoder && "player.pause()" in decoder &&
                "positions.save(key, position, duration)" in decoder && "playing = false" in decoder)
        assertTrue("surface attachment, preparation and focus regain only play when still wanted",
            "if (wantsPlay) play()" in playback &&
                "if (ready && wantsPlay && !playing) play()" in playback &&
                "if (wantsPlay) play()" in playback.substringAfter("private fun focusChanged"))
    }
}
