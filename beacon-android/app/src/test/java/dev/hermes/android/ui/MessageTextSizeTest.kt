package dev.hermes.android.ui

import dev.hermes.android.data.MessageTextSizes
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageTextSizeTest {
    @Test fun sizeReadsFromPhonePreferencesAndRejectsUnknownValues() {
        val key = stringPreferencesKey("message_text_size")
        assertEquals("normal", AppPreferences.read(mutablePreferencesOf()).messageTextSize)
        assertEquals("large", AppPreferences.read(mutablePreferencesOf(key to "large")).messageTextSize)
        assertEquals("normal", AppPreferences.read(mutablePreferencesOf(key to "invalid")).messageTextSize)
        assertEquals(1.25f, messageTextScale("large"), .001f)
        assertEquals(1f, messageTextScale("invalid"), .001f)
    }

    /** 286: five steps, each larger than the one before, and every one is kept by the phone. */
    @Test fun theFiveStepsGrowAndAreAllKept() {
        val key = stringPreferencesKey("message_text_size")
        assertEquals(5, MessageTextSizes.size)
        val scales = MessageTextSizes.map(::messageTextScale)
        assertEquals(scales.distinct().sorted(), scales)
        for (size in MessageTextSizes) assertEquals(size, AppPreferences.read(mutablePreferencesOf(key to size)).messageTextSize)
    }
}
