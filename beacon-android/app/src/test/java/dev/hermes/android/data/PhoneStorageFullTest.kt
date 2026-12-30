package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Item 171: a full phone says the phone is full, with Free up space, not that Hermes is unreachable. */
class PhoneStorageFullTest {
    @Test fun aWriteThatRanOutOfSpaceIsThePhonesOwnLine() {
        listOf(
            IOException("write failed: ENOSPC (No space left on device)"),
            IOException("No space left on device"),
            RuntimeException("disk I/O error: database or disk is full"),
        ).forEach { error ->
            assertTrue(error.message, phoneStorageFull(error))
            assertEquals(PHONE_STORAGE_FULL_ERROR, appErrorText(error))
            assertEquals(PHONE_STORAGE_FULL_ERROR, appErrorText(IOException("copy", error)))
        }
        assertFalse(phoneStorageFull(IOException("Connection reset")))
        assertEquals(APP_CONNECTION_ERROR, appErrorText(IOException("Connection reset")))
    }

    @Test fun theChipShowsFreeUpSpaceAndOpensTheStorageSettings() {
        val file = listOf(File("src/main/java/dev/hermes/android/ui/ChatScreen.kt"), File("app/src/main/java/dev/hermes/android/ui/ChatScreen.kt"),
            File("beacon-android/app/src/main/java/dev/hermes/android/ui/ChatScreen.kt")).first { it.isFile }.readText()
        assertTrue(file.contains("uiText(\"Free up space\")"))
        assertTrue(file.contains("Settings.ACTION_INTERNAL_STORAGE_SETTINGS"))
    }

    @Test fun hermesOwnDiskIsNotThePhonesStorage() {
        val hermes = ApiFailure(500, "No space left on device")
        assertFalse(phoneStorageFull(hermes))
        assertFalse(phoneStorageFull(IOException("copy", hermes)))
        assertFalse(appErrorText(hermes) == PHONE_STORAGE_FULL_ERROR)
    }
}
