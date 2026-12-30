package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecentPhotosPickerTest {
    @Test fun theEmbeddedGridNeedsAndroid14AndExtension15() {
        assertFalse(embeddedPhotoPickerAvailable(33, 15))
        assertFalse(embeddedPhotoPickerAvailable(33, 99))
        assertFalse(embeddedPhotoPickerAvailable(34, 14))
        assertTrue(embeddedPhotoPickerAvailable(34, 15))
        assertTrue(embeddedPhotoPickerAvailable(35, 16))
        assertTrue(embeddedPhotoPickerAvailable(36, 15))
    }

    /** Row 258: the ticks live in Android's own grid, which no test can drive, so the hand-over is checked in the source. */
    @Test fun tickedPhotosAreHandedOverBeforeAnotherAttachmentOpens() {
        val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val picker = File(module, "src/main/java/dev/hermes/android/ui/RecentPhotosPicker.kt").readText()
        assertTrue(picker.contains("onClick = { if (selected.isNotEmpty()) onPickedNow.value(selected); action.open() }"))
    }
}
