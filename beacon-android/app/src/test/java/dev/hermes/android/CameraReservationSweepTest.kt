package dev.hermes.android

import java.io.File
import java.nio.file.Files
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
        val kept = File(cache, "keep-1.data").aged(now, 1)
        sweepTemporaryCache(cache, now) { true }
        assertFalse(temporary.exists())
        assertTrue(kept.isFile)
    }
}
