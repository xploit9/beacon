package dev.hermes.android.trust

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.ConnectionDiary
import dev.hermes.android.data.ConnectionDrop
import dev.hermes.android.data.PairedDevice
import dev.hermes.android.data.PhoneMeasurement
import dev.hermes.android.ui.ConnectionDiaryRows
import dev.hermes.android.ui.DevicesList
import dev.hermes.android.ui.ErasePhoneConfirm
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.PhoneMeasurementSection
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The three screen states lane trust added that exist as their own composables, in the four looks the rules name: glass dark, glass
 * light, Arabic right to left, and 1.3x text. 218's signed-out bar (the shell and the same account's chats stay behind it), 139's
 * connection diary (the last seven days of drops, and a quiet week), and 265's "Remove other phones" row on the real phones list.
 * The words are read from the 15 translated catalogs; English is the app's own built-in copy.
 */
@RunWith(AndroidJUnit4::class)
class TrustS3ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val catalog by lazy { JSONObject().also { all ->
        app.assets.list("native-locales").orEmpty().sorted().forEach { name ->
            all.put(name.removeSuffix(".json"), app.assets.open("native-locales/$name").bufferedReader().use { JSONObject(it.readText()) })
        }
    } }
    private fun words(language: String, key: String) = if (language == "en") when (key) {
        "cold starts this week" -> "Cold starts this week"
        "everything beacon keeps on this phone goes, and beacon closes. it can't be undone." -> "Everything Beacon keeps on this phone goes, and Beacon closes. It can't be undone."
        "last 7 days" -> "Last 7 days"
        "no drops" -> "No drops"
        "phones" -> "Phones"
        "radio today" -> "Radio today"
        "remove all other phones" -> "Remove all other phones"
        "signed out · showing saved chats" -> "Signed out · showing saved chats"
        "this phone" -> "This phone"
        else -> key
    } else catalog.getJSONObject(language).getString(key)

    /** Which of the three frames this window draws: a test may set the content once, and every frame is drawn at the same size. */
    private var frame by mutableStateOf("devices")

    private val now = 1_789_000_000_000L
    private val diary = ConnectionDiary(listOf(
        ConnectionDrop(now - 40 * 60_000L, now - 40 * 60_000L + 95_000L, "wifi", vpn = false),
        ConnectionDrop(now - 26 * 3_600_000L, now - 26 * 3_600_000L + 8 * 60_000L, "cellular", vpn = true),
        ConnectionDrop(now - 5 * 24 * 3_600_000L, now - 5 * 24 * 3_600_000L + 30_000L, "none", vpn = false),
    ))
    /** 204: a fortnight of cold starts with a middle one just under a second, and the radio time of one day. */
    private val measured = PhoneMeasurement(radioMillis = 14 * 60_000L, coldStarts = 14, medianStartMillis = 900L,
        bytes = 48_200_000L, awakeMillis = 6 * 60_000L, jobs = 23)
    private val devices = listOf(
        PairedDevice("phone-this", "Pixel 8", "Just now", createdAt = now - 9 * 24 * 3_600_000L),
        PairedDevice("phone-old", "Pixel 6", "3 days ago", createdAt = now - 60 * 24 * 3_600_000L),
        PairedDevice("phone-spare", "Moto G", "2 weeks ago", createdAt = now - 200 * 24 * 3_600_000L),
    )

    private fun show(language: String, dark: Boolean, fontScale: Float, widthDp: Int, heightDp: Int) {
        compose.setContent {
            val density = LocalDensity.current
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val fit = minOf(density.density, constraints.maxWidth / widthDp.toFloat(), constraints.maxHeight / heightDp.toFloat())
                CompositionLocalProvider(LocalDensity provides Density(fit, fontScale),
                    LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    Box(Modifier.size(widthDp.dp, heightDp.dp).testTag("trust-s3-shot")) {
                        NativeLocalization(language) { BeaconTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(12.dp)) {
                                when (frame) {
                                    "diary" -> ConnectionDiaryRows(diary, now)
                                    "quiet" -> ConnectionDiaryRows(ConnectionDiary(emptyList()), now)
                                    "phone" -> PhoneMeasurementSection(measured)
                                    "no-reading" -> PhoneMeasurementSection(PhoneMeasurement(0L, 0, 0L))
                                    "erase" -> ErasePhoneConfirm(onConfirm = {}, onDismiss = {})
                                    else -> DevicesList(devices, thisDeviceId = "phone-this", onRemoveOthers = {}, onRemove = {})
                                }
                            }
                        } }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun select(name: String) {
        compose.runOnUiThread { frame = name }
        compose.waitForIdle()
    }

    private fun diaryShown(language: String) {
        compose.onNodeWithTag("settings-connection-diary").assertIsDisplayed()
        compose.onNodeWithTag("connection-diary-summary").assertExists()
        compose.onNodeWithTag("connection-diary-drop-0").assertExists()
        compose.onNodeWithText(words(language, "last 7 days")).assertIsDisplayed()
    }

    /** A week with no drops says so, instead of a section that could be a failed read. */
    private fun quietShown(language: String) {
        compose.onNodeWithTag("connection-diary-none").assertExists()
        compose.onNodeWithText(words(language, "no drops")).assertExists()
    }

    private fun devicesShown(language: String) {
        compose.onNodeWithTag("devices-remove-others").assertExists()
        compose.onNodeWithText(words(language, "remove all other phones")).assertExists()
        compose.onNodeWithText(words(language, "phones")).assertExists()
    }

    private fun phoneShown(language: String) {
        // The section and its two rows are drawn where the page puts them, and the words are this language's own.
        compose.onNodeWithTag("phone-measurement").assertIsDisplayed()
        compose.onNodeWithTag("phone-radio-today").assertIsDisplayed()
        compose.onNodeWithTag("phone-cold-starts").assertIsDisplayed()
        compose.onNodeWithText(words(language, "this phone")).assertIsDisplayed()
        // "Radio today: 14 min" and "Cold starts this week: 14 · median 1 min" — a row merges its label, so this is the text.
        compose.onNodeWithText(words(language, "radio today")).assertExists()
        compose.onNodeWithText(words(language, "cold starts this week")).assertExists()
    }

    private fun shot(name: String, tag: String = "trust-s3-shot") {
        if (InstrumentationRegistry.getArguments().getString("shots") != "1") return
        val dir = app.getExternalFilesDir("trust-s3-shots") ?: return
        dir.mkdirs()
        val image = compose.onNodeWithTag(tag).captureToImage()
        File(dir, "$name.png").outputStream().use { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun look(variant: String, language: String, dark: Boolean, fontScale: Float) {
        show(language, dark, fontScale, widthDp = 411, heightDp = 891)
        select("devices"); devicesShown(language); shot("remove-others-row-$variant")
        select("diary"); diaryShown(language); shot("connection-diary-$variant")
        select("quiet"); quietShown(language); shot("connection-diary-quiet-$variant")
        // 204: what the phone measures about itself, on the Logs page, and the same section before it has measured anything.
        select("phone"); shot("phone-measurement-$variant"); phoneShown(language)
        select("no-reading"); shot("phone-measurement-none-$variant"); compose.onNodeWithTag("phone-measurement-none").assertExists()
        select("erase")
        compose.onNodeWithText(words(language, "everything beacon keeps on this phone goes, and beacon closes. it can't be undone.")).assertIsDisplayed()
        shot("erase-confirm-$variant", "connection-erase-dialog")
        // Every word the three frames draw exists in every one of the 16 catalogs, not only the one this look speaks.
        listOf("signed out · showing saved chats", "sign in", "last 7 days", "no drops", "remove all other phones", "longest {0}",
            "this phone", "radio today", "cold starts this week", "median {0}", "no readings yet",
            "private screen", "block screenshots", "open release", "this release isn't signed by beacon's key.").forEach { key ->
            val languages = catalog.keys()
            while (languages.hasNext()) {
                val languageCode = languages.next()
                if (languageCode == "en") continue
                assertTrue("$languageCode is missing $key", catalog.getJSONObject(languageCode).has(key))
            }
        }
    }

    @Test fun glassDark() = look("dark", "en", dark = true, fontScale = 1f)

    @Test fun glassLight() = look("light", "en", dark = false, fontScale = 1f)

    @Test fun arabicRightToLeft() = look("ar", "ar", dark = true, fontScale = 1f)

    @Test fun largeText() = look("x13", "en", dark = true, fontScale = 1.3f)
}
