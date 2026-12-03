package dev.hermes.android.ui

import dev.hermes.android.data.validUploadName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime

class CameraPhotoNameTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun namesFromTheSameLocalSecondAreReservedInOrder() {
        val directory = temporary.root.resolve("camera")
        val second = LocalDateTime.of(2026, 12, 3, 9, 8, 7)
        val first = reserveCameraPhoto(directory, second)
        first.writeText("first photo bytes")
        val secondShot = reserveCameraPhoto(directory, second.plusNanos(1))
        val thirdShot = reserveCameraPhoto(directory, second.plusNanos(2))
        val nextSecond = reserveCameraPhoto(directory, second.plusSeconds(1))
        val photos = listOf(first, secondShot, thirdShot, nextSecond)
        assertEquals(listOf("IMG_20261203_090807.jpg", "IMG_20261203_090807_2.jpg", "IMG_20261203_090807_3.jpg", "IMG_20261203_090808.jpg"),
            photos.map { it.name })
        assertTrue(photos.all { it.isFile && validUploadName(it.name) })
        assertEquals("first photo bytes", first.readText())
    }
}
