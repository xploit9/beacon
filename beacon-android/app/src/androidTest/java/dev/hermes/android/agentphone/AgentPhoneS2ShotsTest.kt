package dev.hermes.android.agentphone

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.Scope
import dev.hermes.android.data.parseAgentPhonePolicy
import dev.hermes.android.data.parseAgentPhoneStatus
import dev.hermes.android.ui.AgentPhonePage
import dev.hermes.android.ui.AgentPhonePageActions
import dev.hermes.android.ui.AgentPhoneUi
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.ToolCard
import dev.hermes.android.ui.chatBeaconBackground
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * R2 #436's hint and #244's chips on the device, in the four looks the rules name: glass dark, glass light, Arabic right to left, and
 * 1.3x text. The settings frame is the real page over synthetic state (the row is the one the page draws, its hint included); the chips
 * are the real chat tool rows, one running and one finished. With `-e shots 1` each frame is saved, and the run's own checks read the
 * 15 translated catalogs for the words; English is the app's own built-in copy.
 */
@RunWith(AndroidJUnit4::class)
class AgentPhoneS2ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val catalog by lazy { allCatalogs(app) }
    private fun words(language: String, key: String) = if (language == "en") when (key) {
        "ask before" -> "Ask before"
        "asks before paying or sending, or before every step." -> "Asks before paying or sending, or before every step."
        "payments and sends" -> "Payments and sends"
        "watch" -> "Watch"
        "what it did" -> "What it did"
        else -> key
    } else catalog.getJSONObject(language).getString(key)

    private val scope = Scope("https://beacon.example.com", "owner-1", "default", "session-9")

    /** The page as an owner sees it with a phone in place: installed, its own, ready, and "Payments and sends" set. */
    private val state = AgentPhoneUi(
        status = parseAgentPhoneStatus(JSONObject().put("installed", true).put("yours", true).put("phone", "on")
            .put("profile", "default").put("helper", "ready").put("control_driver", "phonedriver")),
        loaded = true,
        policy = parseAgentPhonePolicy(JSONObject().put("enabled", true).put("ask", "payments_and_sends")),
    )

    private fun tool(name: String, vararg extra: Pair<String, Any>) = JSONObject().put("tid", "t-$name-$name").put("name", name).also { row ->
        extra.forEach { row.put(it.first, it.second) }
    }
    private var chip by mutableStateOf(false)
    private val running = tool("agent_phone", "status" to "running")
    private val finished = tool("agent_phone", "status" to "completed", "result" to "Placed the order · £12.40")

    /**
     * The one content of this test's window: the two frames switch on [chip], because a test may set the rule's content only once and
     * both frames are drawn at the same dp size (the phone the owner has).
     */
    private fun show(language: String, dark: Boolean, fontScale: Float, widthDp: Int, heightDp: Int) {
        compose.setContent {
            val density = LocalDensity.current
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val fit = minOf(density.density, constraints.maxWidth / widthDp.toFloat(), constraints.maxHeight / heightDp.toFloat())
                CompositionLocalProvider(LocalDensity provides Density(fit, fontScale),
                    LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalAssistantName provides "Maya") {
                    Box(Modifier.size(widthDp.dp, heightDp.dp).testTag("agent-phone-s2-shot")) {
                        NativeLocalization(language) { BeaconTheme(dark = dark) {
                            if (chip) Box(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)
                                .chatBeaconBackground()) {
                                Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ToolCard(running, streaming = true, scope = scope)
                                    ToolCard(finished, streaming = false, scope = scope)
                                }
                            } else AgentPhonePage(state, "Default", AgentPhonePageActions(), Modifier.fillMaxSize())
                        } }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun frame(chips: Boolean) {
        compose.runOnUiThread { chip = chips }
        compose.waitForIdle()
    }

    /**
     * The hint's own row is on screen, in this language, before the frame is taken: "Ask before" with the level it is set to. The two
     * levels themselves sit behind the row's menu (the long labels do not fit as segments at this width), so the shot shows the row
     * and its hint, which is what changed.
     */
    private fun hintShown(language: String) {
        compose.onNodeWithTag("agent-phone-page").performScrollToNode(hasTestTag("agent-phone-use"))
        compose.waitForIdle()
        compose.onNodeWithText(words(language, "ask before")).assertIsDisplayed()
        compose.onNodeWithText(words(language, "asks before paying or sending, or before every step.")).assertIsDisplayed()
        compose.onNodeWithText(words(language, "payments and sends")).assertExists()
    }

    /** A running row offers Watch; the finished one, in the same slot, offers what it did; nothing else has a chip. */
    private fun chipsShown(language: String) {
        compose.onAllNodesWithTag("tool-card-watch").assertCountEquals(1)
        compose.onAllNodesWithTag("tool-card-what").assertCountEquals(1)
        compose.onNodeWithText(words(language, "watch")).assertExists()
        compose.onNodeWithText(words(language, "what it did")).assertExists()
        assertTrue(words(language, "what it did") != words(language, "watch"))
    }

    private fun shot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("shots") != "1") return
        val dir = app.getExternalFilesDir("agent-phone-s2-shots") ?: return
        dir.mkdirs()
        val image = compose.onNodeWithTag("agent-phone-s2-shot").captureToImage()
        File(dir, "$name.png").outputStream().use { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun look(variant: String, language: String, dark: Boolean, fontScale: Float) {
        show(language, dark, fontScale, widthDp = 411, heightDp = 891)
        frame(chips = false)
        hintShown(language)
        shot("hint-$variant")
        frame(chips = true)
        chipsShown(language)
        shot("chip-$variant")
    }

    @Test fun glassDark() = look("dark", "en", dark = true, fontScale = 1f)

    @Test fun glassLight() = look("light", "en", dark = false, fontScale = 1f)

    @Test fun arabicRightToLeft() = look("ar", "ar", dark = true, fontScale = 1f)

    @Test fun largeText() = look("x13", "en", dark = true, fontScale = 1.3f)
/**
 * 199: the build writes one catalog file per language under `native-locales/`, so the 5.4 MB master is no longer an asset.
 * Every language is read here, which is what this check needs; the app itself reads only the phone's own.
 */
private fun allCatalogs(context: android.content.Context): JSONObject =
    JSONObject().also { all ->
        context.assets.list("native-locales").orEmpty().sorted().forEach { name ->
            val strings = context.assets.open("native-locales/$name").bufferedReader().use { JSONObject(it.readText()) }
            all.put(name.removeSuffix(".json"), strings)
        }
    }
}
