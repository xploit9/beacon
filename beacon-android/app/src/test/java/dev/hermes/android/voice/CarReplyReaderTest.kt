package dev.hermes.android.voice

import android.content.res.Configuration
import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarReplyReaderTest {
    @Test fun onlyCarAndEarbudRoutesReadRepliesAloud() {
        assertTrue(carReplyAudioRoute(Configuration.UI_MODE_TYPE_CAR, emptySet()))
        assertTrue(carReplyAudioRoute(Configuration.UI_MODE_TYPE_NORMAL, setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)))
        assertTrue(carReplyAudioRoute(Configuration.UI_MODE_TYPE_NORMAL, setOf(AudioDeviceInfo.TYPE_BLE_HEADSET)))
        assertFalse(carReplyAudioRoute(Configuration.UI_MODE_TYPE_NORMAL, emptySet()))
        for (type in listOf(AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_USB_DEVICE)) {
            assertFalse("$type is not a car or earbud", carReplyAudioRoute(Configuration.UI_MODE_TYPE_NORMAL, setOf(type)))
        }
    }
}
