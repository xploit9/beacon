package dev.hermes.android

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraReservationSweepTest {
    private fun folder(): File = Files.createTempDirectory("beacon-camera-sweep").toFile().apply { deleteOnExit() }

    private fun File.aged(now: Long, hours: Long, bytes: Int = 8): File = apply {
        if (bytes > 0) writeBytes(ByteArray(bytes) { 1 }) else createNewFile()
        setLastModified(now - hours * 60 * 60 * 1000)
    }

    private fun pending(reservation: File, owner: String): File =
        cameraPendingMarker(reservation).apply { writeText(owner) }

    @Test fun purgingAChatAndItsAccountLeavesOtherOriginalsAlone() {
        val root = folder()
        val camera = File(root, "camera").apply { mkdirs() }
        val account = dev.hermes.android.core.Scope("https://hermes.example.com", "first", "work")
        val other = account.copy(owner = "second")
        fun shot(index: Int, chat: dev.hermes.android.core.Scope): File =
            File(camera, "IMG_20200101_00000$index.jpg").aged(System.currentTimeMillis(), 1).also {
                pending(it, "7\nadmission:${chat.key}\n${java.util.UUID.randomUUID()}\n${chat.copy(profile = "", session = "").key}")
            }
        val first = shot(1, account.session("first"))
        val second = shot(2, account.session("second"))
        val unrelated = shot(3, other.session("first"))
        assertEquals(3, cameraReservations(root).size)
        purgeCameraReservations(root, account.session("first"))
        assertFalse(first.exists())
        assertTrue(second.exists())
        purgeCameraReservations(root, account)
        assertFalse(second.exists())
        assertTrue(unrelated.exists())
        deleteCameraReservation(unrelated)
        assertTrue(cameraReservations(root).isEmpty())
    }

    @Test fun aCapturedReservationStaysWhileItsTaskCanStillDeliverTheResult() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val shot = File(camera, "IMG_20200101_000001.jpg").aged(now, 25)
        val marker = pending(shot, "7")
        sweepTemporaryCache(camera.parentFile, now) { it == 7 }
        assertTrue(shot.isFile)
        assertTrue(marker.isFile)
    }

    @Test fun aCapturedReservationGoesOnceItsTaskIsGone() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val shot = File(camera, "IMG_20200101_000001.jpg").aged(now, 25)
        val marker = pending(shot, "7")
        sweepTemporaryCache(camera.parentFile, now) { false }
        assertFalse(shot.exists())
        assertFalse(marker.exists())
    }

    @Test fun aShareCutShortLeavesNoCopyAfterEitherSweep() {
        val now = System.currentTimeMillis()
        val cache = folder()
        val first = File(cache, "share123.data").aged(now, 1)
        sweepTemporaryCache(cache, now) { false }
        assertFalse(first.exists())
        val second = File(cache, "share456.data").aged(now, 1)
        forgetUnfinishedInput(cache, now)
        assertFalse(second.exists())
    }

    @Test fun anAgedEmptyReservationIsSweptEvenWithALiveMarker() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val reservation = File(camera, "IMG_20200101_000001.jpg").aged(now, 25, bytes = 0)
        val marker = pending(reservation, "7")
        sweepTemporaryCache(camera.parentFile, now) { it == 7 }
        assertFalse(reservation.exists())
        assertFalse(marker.exists())
    }

    @Test fun anAgedCaptureWithoutAMarkerFollowsTheTwentyFourHourRule() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val olderBuild = File(camera, "IMG_20200101_000001.jpg").aged(now, 25)
        sweepTemporaryCache(camera.parentFile, now) { true }
        assertFalse(olderBuild.exists())
    }

    @Test fun aYoungReservationStaysEvenWhenItsTaskIsGone() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val young = File(camera, "IMG_20200101_000001.jpg").aged(now, 23)
        val marker = pending(young, "7")
        sweepTemporaryCache(camera.parentFile, now) { false }
        assertTrue(young.isFile)
        assertTrue(marker.isFile)
    }

    @Test fun aMarkerWithNoReservationGoes() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val orphan = File(camera, "IMG_20200101_000001.jpg.pending").aged(now, 25, bytes = 2)
        sweepTemporaryCache(camera.parentFile, now) { true }
        assertFalse(orphan.exists())
    }

    @Test fun aMarkedReservationWithAGarbageOwnerIsAbandoned() {
        val now = System.currentTimeMillis()
        val camera = File(folder(), "camera").apply { mkdirs() }
        val shot = File(camera, "IMG_20200101_000001.jpg").aged(now, 25)
        val marker = pending(shot, "not-a-task")
        sweepTemporaryCache(camera.parentFile, now) { true }
        assertFalse(shot.exists())
        assertFalse(marker.exists())
    }

    @Test fun ordinaryTemporaryFilesStillFollowTheStartupCutoff() {
        val now = System.currentTimeMillis()
        val cache = folder()
        val temporary = File(cache, "upload-1.data").aged(now, 1)
        val voice = File(cache, "voice-note-1.m4a").aged(now, 1)
        val kept = File(cache, "keep-1.data").aged(now, 1)
        sweepTemporaryCache(cache, now) { true }
        assertFalse(temporary.exists())
        assertFalse("a voice note left in the cache is swept", voice.exists())
        assertTrue(kept.isFile)
    }
}
