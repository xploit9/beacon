package dev.hermes.android.push

import android.app.Notification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 273: on a phone set to show all notification content, an alert holding a sign-in or bank code showed it on the lock screen. */
class SingleUseCodeAlertTest {
    @Test fun aCodeInEnglishOrArabicHidesTheAlertUntilThePhoneIsUnlocked() {
        assertTrue(holdsSingleUseCode("Your code is 482913"))
        assertTrue(holdsSingleUseCode("Your verification code: 5512"))
        assertTrue(holdsSingleUseCode("OTP 482913 expires in 5 minutes"))
        assertTrue(holdsSingleUseCode("رمز التحقق 482913"))
        assertTrue(holdsSingleUseCode("كود 55123"))
        // Arabic-Indic digits are what an Arabic keyboard and Hermes' own reply produce.
        assertTrue(holdsSingleUseCode("رمز الدخول ٤٨٢٩١٣"))
        assertEquals(Notification.VISIBILITY_SECRET, alertVisibility("Reply ready", "Your code is 482913"))
        assertEquals(Notification.VISIBILITY_SECRET, alertVisibility("رمز التحقق", "482913"))
    }

    @Test fun anOrdinaryReplyStaysPrivate() {
        assertFalse(holdsSingleUseCode("Here is a two-day plan."))
        assertFalse("no code word", holdsSingleUseCode("The number is 482913"))
        assertFalse("too short to be a code", holdsSingleUseCode("Order code 482"))
        assertFalse("too long to be a code", holdsSingleUseCode("Reference code 482913045"))
        assertFalse("the digits are on another line", holdsSingleUseCode("Your code is below\n482913"))
        assertEquals(Notification.VISIBILITY_PRIVATE, alertVisibility("Weekend in Lisbon", "Here is a two-day plan."))
    }

    @Test fun messageTextOffOrAnAlreadyQuietAlertSoundsTheFirstReplyWithoutHolding() {
        // Message text off: the first alert sounds at once, so nothing can be left held.
        assertEquals(FirstReplyAlert.Alert, firstReplyAlert(reply = true, messageText = false, carReadAloud = true, alreadySilent = false))
        // An already quiet alert (burst or Beacon in front) keeps its existing silence.
        assertEquals(FirstReplyAlert.Alert, firstReplyAlert(reply = true, messageText = true, carReadAloud = true, alreadySilent = true))
        assertEquals(FirstReplyAlert.Alert, firstReplyAlert(reply = true, messageText = true, carReadAloud = false, alreadySilent = false))
        assertEquals(FirstReplyAlert.Alert, firstReplyAlert(reply = false, messageText = true, carReadAloud = true, alreadySilent = false))
    }

    @Test fun aCarReplyWithMessageTextOnHoldsOnlyWhenItWouldOtherwiseSound() {
        assertEquals(FirstReplyAlert.Hold, firstReplyAlert(reply = true, messageText = true, carReadAloud = true, alreadySilent = false))
    }

    @Test fun aStillActiveCarRouteSoundsTheFetchedReplyOnce() {
        // Happy path: the car or earbud route is still active and the fetched reply is safe to read, so the preview sounds once.
        assertEquals(HeldAlertRelease.PreviewUpdate, heldAlertRelease(held = true, carActive = true, secret = false))
        // An already released or replaced notice is never sounded a second time.
        assertEquals(HeldAlertRelease.None, heldAlertRelease(held = false, carActive = true, secret = false))
    }

    @Test fun aRouteThatEndsBeforeThePreviewReleasesTheHeldAlertOnceThenSilencesTheUpdate() {
        // Route ended before the preview: the generic held alert sounds once, then the fetched text updates quietly.
        assertEquals(HeldAlertRelease.ReleaseThenSilent, heldAlertRelease(held = true, carActive = false, secret = false))
        assertEquals(HeldAlertRelease.None, heldAlertRelease(held = false, carActive = false, secret = false))
    }

    @Test fun aOneTimeCodeReleasesTheHeldAlertOnceBeforeItsSilentUpdate() {
        // A one-time code: the generic held alert sounds once before the secret code text posts quietly.
        assertEquals(HeldAlertRelease.ReleaseThenSilent, heldAlertRelease(held = true, carActive = true, secret = true))
        assertEquals(HeldAlertRelease.None, heldAlertRelease(held = false, carActive = false, secret = true))
        val silent = refreshSource().substringAfter("if (release == HeldAlertRelease.ReleaseThenSilent)")
        assertTrue("the generic alert sounds before the silent code update",
            silent.indexOf("releaseDeferredAlert(") in 0 until silent.indexOf("manager.notify("))
    }

    @Test fun onlyTheStillHeldNoticeForTheSameEventIsReleased() {
        assertTrue(heldAlertOwns("event_1", "event_1", deferred = true))
        assertFalse("a replaced notice for another event is left alone", heldAlertOwns("event_1", "event_2", deferred = true))
        assertFalse("an already released notice is never sounded again", heldAlertOwns("event_1", "event_1", deferred = false))
        assertFalse("a notice without the event mark is not ours", heldAlertOwns(null, "event_1", deferred = true))
    }

    @Test fun aFailedPreviewFetchLeavesTheHeldAlertForTheSharedFinallyRelease() {
        val refresh = refreshSource()
        val guarded = refresh.substringAfter("try {").substringBefore("} finally {")
        assertTrue(guarded.contains("noticeTextThenChatCopy"))
        assertTrue(guarded.contains("client.nativeRequest("))
        assertTrue(refresh.substringAfter("} finally {").contains("releaseDeferredAlert(context, manager, tag, event)"))
    }

    @Test fun aPreviewTimeoutLeavesTheHeldAlertForTheSharedFinallyRelease() {
        val source = source("push/NotificationPreviewJob.kt")
        assertTrue(source.contains("withTimeout(INLINE_PREVIEW_MILLIS) { refreshNotificationPreview("))
        assertTrue(source.contains("catch (error: TimeoutCancellationException)"))
        val refresh = refreshSource()
        assertTrue(refresh.substringAfter("try {").substringBefore("} finally {").contains("withTimeout(20000)"))
        assertTrue(refresh.substringAfter("} finally {").contains("releaseDeferredAlert(context, manager, tag, event)"))
    }

    @Test fun everyReleaseUsesTheOneSharedHelper() {
        val source = source("push/NotificationPreviewJob.kt")
        assertEquals("one shared release helper", 1, Regex("""private fun releaseDeferredAlert\(""").findAll(source).count())
        val release = source.substringAfter("private fun releaseDeferredAlert(").substringBefore("fun boundedNotificationText")
        assertTrue(release.contains("heldAlertOwns("))
        assertTrue(release.contains("CAR_READ_DEFERRED_EXTRA"))
        assertTrue(release.contains("quietly(false)"))
        assertTrue(release.contains("putBoolean(CAR_READ_DEFERRED_EXTRA, false)"))
        // The inline thread gives up at 8 seconds and the deferred job takes over; both reach refreshNotificationPreview's finally.
        assertTrue(source.contains("withTimeout(INLINE_PREVIEW_MILLIS) { refreshNotificationPreview("))
        assertTrue(source.contains("catch (error: TimeoutCancellationException)"))
    }

    @Test fun everyPreviewExitReachesTheSharedFinallyRelease() {
        val refresh = refreshSource()
        val source = source("push/NotificationPreviewJob.kt")
        val guarded = refresh.substringAfter("try {").substringBefore("} finally {")
        // Fetch failure (exception), timeout (cancellation) and early returns all leave the try through the same finally.
        assertTrue(guarded.contains("if (!noticeReadsRoute(kind, messageText, activity)) return"))
        assertTrue(guarded.contains("val route = if (carried != null && !carriedNeedsDetail(kind)) carried else run {"))
        assertTrue(refresh.substringAfter("} finally {").contains("releaseDeferredAlert(context, manager, tag, event)"))
        assertEquals("one shared release helper", 1, Regex("""private fun releaseDeferredAlert\(""").findAll(source).count())
    }

    @Test fun theCarReplyPathStaysPrivateWithARedactedPublicVersion() {
        val source = source("push/NotificationPreviewJob.kt")
        assertFalse("a reply is never made public", source.contains("VISIBILITY_PUBLIC"))
        assertTrue("a redacted public version is supplied", source.contains("setPublicVersion("))
        assertTrue("car alert behaviour is gated on a non-secret reply", source.contains("alertVisibility(title, body) == Notification.VISIBILITY_SECRET"))
        assertTrue("the initial alert records that it was held for the preview", source.contains("CAR_READ_DEFERRED_EXTRA"))
    }

    private fun source(relative: String): String {
        val root = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        return File(root, "src/main/java/dev/hermes/android/$relative").readText().replace("\r\n", "\n")
    }

    private fun refreshSource(): String = source("push/NotificationPreviewJob.kt")
        .substringAfter("suspend fun refreshNotificationPreview(").substringBefore("private suspend fun writeNoticeChatCopy")
}
