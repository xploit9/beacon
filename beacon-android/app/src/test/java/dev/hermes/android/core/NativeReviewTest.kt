package dev.hermes.android.core

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import dev.hermes.android.Message
import dev.hermes.android.data.externalMediaRequest
import dev.hermes.android.ui.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.scilab.forge.jlatexmath.BeaconMathDefinitions

class NativeReviewTest {
    private val scope = Scope("https://hermes.example", "owner-a", "default", "session-a")

    @Test fun beaconAdmissionNeverAcceptsAnOldChatDuringResolutionFailureOrWrongProfile() {
        val owner = scope.copy(session = "")
        val draft = Draft("Keep my ordinary conversation draft", 4, 8, queued = listOf(QueuedMessage("later")))
        assertFalse(canonicalConversationReady(owner, scope, scope.session, true, "beacon-session"))
        val beacon = scope.session("beacon-session")
        assertFalse(canonicalConversationReady(owner, beacon, beacon.session, true, beacon.session, opening = true))
        assertFalse(canonicalConversationReady(owner, beacon, beacon.session, true, beacon.session, resolutionError = true))
        assertTrue(canonicalConversationReady(owner.copy(profile = "research"), beacon.copy(profile = "research"), beacon.session, true, beacon.session))
        assertFalse(canonicalConversationReady(owner, beacon.copy(profile = "research"), beacon.session, true, beacon.session))
        assertFalse(canonicalConversationReady(null, null, beacon.session, true, beacon.session))
        assertFalse(canonicalConversationReady(owner, beacon, scope.session, true, beacon.session))
        assertTrue(canonicalConversationReady(owner, beacon, beacon.session, true, beacon.session))
        assertTrue(canonicalConversationReady(owner, scope, scope.session, false, null))
        assertEquals(draft, Draft.decode(draft.encode()))
    }

    @Test fun editorCheckpointSettlementCannotPublishAcrossSessionAccountOrClientReplacement() {
        val client = Any()
        val token = ScopeSettlement(scope, client, 3, 4)
        assertTrue(token.current(scope, client, 3, 4))
        assertFalse(token.current(scope.session("b"), client, 3, 5))
        assertFalse(token.current(scope.copy(profile = "research"), client, 3, 4))
        assertFalse(token.current(scope, Any(), 3, 4))
        assertFalse(token.current(scope, client, 4, 4))
        assertFalse(token.current(null, null, 4, 5))
    }

    @Test fun aggregateMathBudgetRejectsAllocationBeforeTheParagraphExceedsItsPixelCap() {
        val budget = MathBitmapBudget()
        assertTrue(budget.reserve(1024, 1024))
        assertTrue(budget.reserve(2048, 1024))
        assertEquals(3L * 1024 * 1024, budget.pixels)
        assertFalse(budget.reserve(1025, 1024))
        assertFalse(budget.reserve(4000, 1900))
        assertFalse(budget.reserve(Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(3L * 1024 * 1024, budget.pixels)
        assertTrue(budget.reserve(1024, 1024))
        assertFalse(budget.reserve(1, 1))
        assertEquals(MathBitmapBudget.MAX_PIXELS, budget.pixels)
        assertEquals(16L * 1024 * 1024, budget.pixels * 4)
    }

    @Test fun preparedNativeContentRejectsStaleSourceScopeAndNetworkClientBeforePublication() {
        data class Client(val origin: String)
        val client = Client(scope.origin)
        val source = "diagram source" to 0
        val prepared = PreparedContent(scope.key, source, "current bitmap and controls", client)
        assertEquals("current bitmap and controls", prepared.forContext(scope.key, source, client))
        listOf(scope.copy(owner = "b"), scope.copy(profile = "research"), scope.copy(origin = "https://other.example"), scope.session("b")).forEach { assertNull(prepared.forContext(it.key, source, client)) }
        assertNull(prepared.forContext(scope.key, "new source" to 0, client))
        assertNull(prepared.forContext(scope.key, "diagram source" to 1, client))
        assertEquals(client, Client(scope.origin))
        assertNull(prepared.forContext(scope.key, source, Client(scope.origin)))
        assertNull(prepared.forContext(scope.key, source))
        val decoded = PreparedContent(scope.key, source, "local decode")
        assertEquals("local decode", decoded.forContext(scope.key, source))
        assertNull(decoded.forContext(scope.copy(owner = "b").key, source))
        assertNull(decoded.forContext(scope.key, source, client))
    }

    @Test fun streamingMarkdownRetainsOnlyTheSameConversationsGrowingPrefix() {
        val parsed = PreparedContent(scope.key, "Hello", "rendered prefix")
        assertEquals("rendered prefix", parsed.forGrowingText(scope.key, "Hello there"))
        assertNull(parsed.forGrowingText(scope.key, "Replaced text"))
        assertNull(parsed.forGrowingText(scope.key, "Hell"))
        assertNull(parsed.forGrowingText(scope.copy(owner = "other").key, "Hello there"))
        assertNull(parsed.forGrowingText(scope.session("other").key, "Hello there"))
    }

    @Test fun scopedMathDefinitionsRestorePrivateMacrosColorsAndSizingEvenOnFailure() {
        val macros = mutableMapOf("builtin" to "original")
        val replacements = mutableMapOf("optional" to "default")
        val commands = mutableMapOf("builtin" to 1)
        val colors = mutableMapOf("black" to "black")
        val sizing = mutableMapOf("scriptfactor" to .7)
        val registries = listOf(macros, replacements, commands, colors, sizing)
        val original = registries.map { it.toMap() }
        fun definePrivate() { macros["private"] = "owner-a-secret"; macros["builtin"] = "overwritten"; replacements.clear(); commands["private"] = 2; colors["private"] = "red"; colors["black"] = "changed"; sizing["scriptfactor"] = 100.0 }
        assertEquals("owner-a-secret", BeaconMathDefinitions.restoreRegistries(registries) { definePrivate(); macros["private"] })
        assertEquals(original, registries)
        val result = runCatching { BeaconMathDefinitions.restoreRegistries(registries) { definePrivate(); error("Formula layout failed after definitions") } }
        assertTrue(result.isFailure)
        assertEquals(original, registries)
        assertFalse(macros.containsKey("private")); assertFalse(colors.containsKey("private"))
    }

    @Test fun mathDefinitionTransactionsSerializeParallelFormulaWork() {
        val registry = mutableMapOf("builtin" to "original")
        val firstEntered = CountDownLatch(1)
        val secondAttempt = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<String> { BeaconMathDefinitions.restoreRegistries(listOf(registry)) { registry["private"] = "first-owner"; firstEntered.countDown(); check(release.await(2, TimeUnit.SECONDS)); registry.getValue("private") } }
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            val second = executor.submit<Boolean> { secondAttempt.countDown(); BeaconMathDefinitions.restoreRegistries(listOf(registry)) { secondEntered.countDown(); !registry.containsKey("private") } }
            assertTrue(secondAttempt.await(2, TimeUnit.SECONDS))
            assertFalse(secondEntered.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertEquals("first-owner", first.get(2, TimeUnit.SECONDS))
            assertTrue(second.get(2, TimeUnit.SECONDS))
            assertEquals(mapOf("builtin" to "original"), registry)
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun nativeMacroBudgetPreservesOptionalLiteralSubstitutionAndStopsRecursiveExpandingWork() {
        val budget = BeaconMathDefinitions.MacroBudget()
        val args = arrayOfNulls<String>(12).apply { this[0] = "native"; this[1] = "literal \$ and \\ path" }
        assertEquals("[default]:literal \$ and \\ path", BeaconMathDefinitions.substituteMacro(budget, "[#1]:#2", "default", args))
        args[2] = "explicit"
        assertEquals("[explicit]:literal \$ and \\ path", BeaconMathDefinitions.substituteMacro(budget, "[#1]:#2", "default", args))
        fun rejects(block: () -> Unit) { assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException) }
        val recursive = BeaconMathDefinitions.MacroBudget()
        val noArgs = arrayOfNulls<String>(11).apply { this[0] = "loop" }
        repeat(BeaconMathDefinitions.MacroBudget.MAX_EXPANSIONS) { assertEquals("\\loop", BeaconMathDefinitions.substituteMacro(recursive, "\\loop", null, noArgs)) }
        rejects { BeaconMathDefinitions.substituteMacro(recursive, "\\loop", null, noArgs) }
        val expanding = BeaconMathDefinitions.MacroBudget()
        rejects { expanding.replace("#1#1", "#1", "x".repeat(BeaconMathDefinitions.MacroBudget.MAX_TEXT)) }
        val cumulative = BeaconMathDefinitions.MacroBudget()
        repeat(BeaconMathDefinitions.MacroBudget.MAX_REPLACEMENT_TEXT / BeaconMathDefinitions.MacroBudget.MAX_TEXT) { assertEquals(BeaconMathDefinitions.MacroBudget.MAX_TEXT, cumulative.replace("#1", "#1", "x".repeat(BeaconMathDefinitions.MacroBudget.MAX_TEXT)).length) }
        rejects { cumulative.replace("#1", "#1", "x") }
        val definitions = BeaconMathDefinitions.MacroBudget()
        repeat(BeaconMathDefinitions.MacroBudget.MAX_DEFINITIONS) { definitions.definition("finite") }
        rejects { definitions.definition("one too many") }
        rejects { BeaconMathDefinitions.MacroBudget().definition("x".repeat(4097)) }
        val lookups = BeaconMathDefinitions.MacroBudget()
        repeat(BeaconMathDefinitions.MacroBudget.MAX_LOOKUPS) { lookups.lookup() }
        rejects { lookups.lookup() }
    }

    @Test fun allNativeSkinInkMeetsContrastOnActualContainersSelectionsAndGlassHighlights() {
        val file = requireNotNull(listOf(File("src/main/assets/native-skins.json"), File("app/src/main/assets/native-skins.json"), File("beacon-android/app/src/main/assets/native-skins.json")).firstOrNull { it.isFile }) { "Run this palette check from the Beacon app, Android project or repository root." }
        val palettes = JSONObject(file.readText(Charsets.UTF_8))
        assertEquals(21, NativeSkins.count { it != "wallpaper" })
        NativeSkins.filter { it != "wallpaper" }.forEach { skin -> listOf(false, true).forEach { dark ->
            val scheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)
            val backgrounds = nativeRoleBackgrounds(scheme)
            assertTrue(backgrounds.contains(scheme.secondaryContainer))
            assertTrue(backgrounds.size >= 50)
            listOf(scheme.onSurface, scheme.onSurfaceVariant, scheme.primary, scheme.error).forEach { ink -> backgrounds.forEach { background -> assertTrue("$skin dark=$dark ink=$ink background=$background ratio=${nativeContrast(ink, background)}", nativeContrast(ink, background) >= 4.5f) } }
            assertTrue(nativeContrast(scheme.onPrimary, scheme.primary) >= 4.5f)
            assertTrue(nativeContrast(scheme.onError, scheme.error) >= 4.5f)
            // Field and outlined-button borders are non-text UI: 3:1 on every surface; the skin themes surfaceVariant and tertiary itself.
            backgrounds.forEach { background -> assertTrue("$skin dark=$dark outline=${scheme.outline} background=$background ratio=${nativeContrast(scheme.outline, background)}", nativeContrast(scheme.outline, background) >= 3f) }
            val material = if (dark) darkColorScheme() else lightColorScheme()
            assertTrue("$skin dark=$dark muted ink on surfaceVariant", nativeContrast(scheme.onSurfaceVariant, scheme.surfaceVariant) >= 4.5f)
            assertTrue("$skin dark=$dark surfaceVariant is the skin's own", scheme.surfaceVariant != material.surfaceVariant)
            assertTrue("$skin dark=$dark tertiary is the skin's own", scheme.tertiary != material.tertiary)
            backgrounds.forEach { background -> assertTrue("$skin dark=$dark tertiary=${scheme.tertiary} background=$background", nativeContrast(scheme.tertiary, background) >= 4.5f) }
            assertTrue(nativeContrast(scheme.onTertiary, scheme.tertiary) >= 4.5f)
        } }
    }

    /**
     * Default draws the glass scheme, so its real colours get the same sweep the 21 palette skins get. Two backgrounds are
     * not this skin's: the palette's ambient gradient (the glass skin paints its own field, measured from its tokens by the
     * lane's contrast check) and the chat's own bronze bubble, the only container with its own ink, checked as that pair the
     * same way this test checks every palette's on-primary and on-error pairs.
     */
    @Test fun theDefaultGlassSchemeInkMeetsContrastOnItsContainersAndGlassHighlights() {
        listOf(false, true).forEach { dark ->
            val scheme = glassColorScheme(if (dark) DarkGlassTokens else LightGlassTokens)
            val label = "glass dark=$dark"
            val fill = nativeGlassFill(scheme)
            val highlight = Color.White.copy(alpha = nativeGlassHighlightAlpha(scheme))
            val ownBubble = listOf(scheme.primaryContainer, fill.compositeOver(scheme.primaryContainer), highlight.compositeOver(fill.compositeOver(scheme.primaryContainer)))
            val backgrounds = nativeRoleBackgrounds(scheme, includeAmbient = false).filterNot { it in ownBubble }
            assertTrue(backgrounds.contains(scheme.secondaryContainer))
            assertTrue(backgrounds.size >= 50)
            listOf(scheme.onSurface, scheme.onSurfaceVariant, scheme.primary, scheme.error).forEach { ink -> backgrounds.forEach { background -> assertTrue("$label ink=$ink background=$background ratio=${nativeContrast(ink, background)}", nativeContrast(ink, background) >= 4.5f) } }
            assertTrue(nativeContrast(scheme.onPrimary, scheme.primary) >= 4.5f)
            assertTrue(nativeContrast(scheme.onError, scheme.error) >= 4.5f)
            assertTrue("$label own bubble ink", nativeContrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 4.5f)
            backgrounds.forEach { background -> assertTrue("$label outline=${scheme.outline} background=$background ratio=${nativeContrast(scheme.outline, background)}", nativeContrast(scheme.outline, background) >= 3f) }
            val material = if (dark) darkColorScheme() else lightColorScheme()
            assertTrue("$label muted ink on surfaceVariant", nativeContrast(scheme.onSurfaceVariant, scheme.surfaceVariant) >= 4.5f)
            assertTrue("$label surfaceVariant is the glass scheme's own", scheme.surfaceVariant != material.surfaceVariant)
            assertTrue("$label tertiary is the glass scheme's own", scheme.tertiary != material.tertiary)
            backgrounds.forEach { background -> assertTrue("$label tertiary=${scheme.tertiary} background=$background", nativeContrast(scheme.tertiary, background) >= 4.5f) }
            assertTrue(nativeContrast(scheme.onTertiary, scheme.tertiary) >= 4.5f)
            assertTrue("$label search mark ink", nativeContrast(scheme.onTertiaryContainer, scheme.tertiaryContainer) >= 4.5f)
        }
    }

    /**
     * Row 492: the bar over a call ("On a call", the gold mark, the icons) is drawn with the theme's own inks. It is see-through and only ever
     * lies over the app's backdrop, also when the call fills a folded phone: the call pane stands under the bar, never behind it.
     */
    @Test fun theBarOverACallReadsOnTheGlassInBothThemes() {
        listOf(false, true).forEach { dark ->
            val tokens = if (dark) DarkGlassTokens else LightGlassTokens
            val scheme = glassColorScheme(tokens)
            val bar = tokens.regular
            val lights = listOf(tokens.auroraOne, tokens.auroraTwo, tokens.auroraThree, Color.White.copy(alpha = if (dark) .055f else .12f))
            // Every stop of the backdrop under any of its lights at full strength; then the blurred bar and the solid one, with and without the shine.
            val behind = listOf(tokens.backgroundTop, tokens.backgroundMid, tokens.backgroundBottom).flatMap { stop ->
                (0 until 16).map { mask -> lights.filterIndexed { i, _ -> mask shr i and 1 == 1 }.fold(stop) { under, light -> light.compositeOver(under) } }
            }
            val bars = behind.flatMap { under -> listOf(listOfNotNull(bar.scrim, bar.tint).fold(under) { c, tint -> tint.color.compositeOver(c) }, bar.fallback.compositeOver(under)) }
                .flatMap { listOf(it, bar.highlight.compositeOver(it)) }
            for ((part, ink, least) in listOf(Triple("words", scheme.onSurfaceVariant, 4.5f), Triple("gold", scheme.primary, 4.5f), Triple("icons", scheme.onSurface, 3f))) {
                val worst = bars.minOf { nativeContrast(ink, it) }
                assertTrue("dark=$dark $part on the bar: $worst", worst >= least)
            }
        }
        val main = requireNotNull(listOf(File("src/main/java"), File("app/src/main/java"), File("beacon-android/app/src/main/java")).firstOrNull { it.isDirectory })
        assertFalse("the bar has no colours of its own", "MaterialTheme(" in File(main, "dev/hermes/android/ui/ChatScreen.kt").readText().substringBefore("testTag(\"chat-header\")").takeLast(600))
        assertEquals("the glass sees the backdrop and nothing else", listOf("GlassTheme.kt"),
            main.walk().filter { it.extension == "kt" && ".hazeSource(" in it.readText() }.map { it.name }.toList())
    }

    @Test fun messageMediaReferencesRetainExactSnapshotsAndCanonicalOriginatingSession() {
        val digest = "a".repeat(64)
        val message = Message.from(json("role" to "assistant", "content" to "MEDIA:C:/work/chart.png", "_media_snapshots" to json("C:/work/chart.png" to digest, "C:/work/chart.png.bak" to "b".repeat(64), "bad" to "not-a-digest")), 0, scope.session)
        assertEquals(scope.session, message.sessionId)
        assertEquals(2, message.mediaSnapshots.size)
        val a = resolveNativeReference("/api/media?path=C%3A%2Fwork%2Fchart.png&session_id=forged", scope, message.mediaSnapshots) as NativeReference.LocalMedia
        assertEquals(scope.session, a.sessionId); assertEquals(digest, a.query()["snap"])
        assertEquals("C:/work/chart.png", a.path)
        assertEquals(resolveNativeReference("MEDIA:C:/work/chart.png", scope, message.mediaSnapshots), resolveNativeReference("media:C:/work/chart.png", scope, message.mediaSnapshots))
        val noPrefix = resolveNativeReference("MEDIA:C:/work/chart.png.extra", scope, message.mediaSnapshots) as NativeReference.LocalMedia
        assertNull(noPrefix.snapshot)
        assertEquals(digest, (resolveNativeReference("https://hermes.example/api/media?path=C%3A%2Fwork%2Fchart.png", scope, message.mediaSnapshots) as NativeReference.LocalMedia).snapshot)
        assertEquals(scope.session, (resolveNativeReference("http://localhost:8080/api/media?path=C:/work/chart.png&session_id=forged", scope) as NativeReference.LocalMedia).sessionId)
        assertEquals("C:/work/chart.png", (resolveNativeReference("./api/media?path=C:/work/chart.png", scope) as NativeReference.LocalMedia).path)
    }

    @Test fun finiteMediaResolverSupportsWindowsFilesDataImagesAndInternalRoutesWithoutCredentials() {
        listOf("file:///C:/Users/A/chart.png", "file://C:/Users/A/chart.png", "file://localhost/C:/Users/A/chart.png").forEach { assertEquals("C:/Users/A/chart.png", (resolveNativeReference(it, scope) as NativeReference.LocalMedia).path) }
        assertEquals("C:/Users/A/my chart.png", (resolveNativeReference("file:///C:/Users/A/my%20chart.png", scope) as NativeReference.LocalMedia).path)
        assertEquals("C:/Users/A/chart.png", (resolveNativeReference("file://C:/Users/A/chart.png?download=1#preview", scope) as NativeReference.LocalMedia).path)
        assertEquals("C:/Users/A/chart#1.png", (resolveNativeReference("file://C:/Users/A/chart%231.png", scope) as NativeReference.LocalMedia).path)
        assertTrue(resolveNativeReference(scope.origin + "/#workspace=notes.md", scope.copy(session = ""), media = false) is NativeReference.Unsupported)
        assertEquals("session-b", (resolveNativeReference("session://session-b", scope, media = false) as NativeReference.Conversation).sessionId)
        assertEquals("session-b", (resolveNativeReference("/session/session-b", scope, media = false) as NativeReference.Conversation).sessionId)
        assertEquals(scope.session, (resolveNativeReference("workspace://docs/readme.md", scope, media = false) as NativeReference.Workspace).sessionId)
        val svg = resolveNativeReference("data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%2F%3E", scope) as NativeReference.DataImage
        assertTrue(svg.bytes().toString(Charsets.UTF_8).startsWith("<svg"))
        val png = resolveNativeReference("data:image/png;base64,AQID", scope) as NativeReference.DataImage
        assertArrayEquals(byteArrayOf(1, 2, 3), png.bytes())
        assertTrue(resolveNativeReference("data:image/png;base64," + "A".repeat(DATA_IMAGE_LIMIT), scope) is NativeReference.Unsupported)
        listOf("javascript:alert(1)", "data:text/html,evil", "http://cdn.example/a.png", "https://user:password@cdn.example/a.png", "file://other-server/a.png", "/api/media?path=%00evil", "workspace://%00evil", "session://%00evil").forEach { assertTrue(it, resolveNativeReference(it, scope) is NativeReference.Unsupported) }
        val external = resolveNativeReference("https://cdn.example/image?token=public-reference", scope) as NativeReference.ExternalMedia
        assertTrue("outside media waits for a tap", externalMediaNeedsTap(external, scope.origin.toHttpUrl()))
        assertFalse(externalMediaNeedsTap(NativeReference.ExternalMedia(scope.origin.toHttpUrl().resolve("/a.png")!!), scope.origin.toHttpUrl()))
        val request = externalMediaRequest(external.url)
        assertEquals(setOf("Accept"), request.headers.names())
        assertNull(request.header("Cookie")); assertNull(request.header("Authorization")); assertNull(request.header("X-Hermes-CSRF-Token")); assertNull(request.header("Referer"))
        assertTrue(runCatching { externalMediaRequest("http://cdn.example/a.png".toHttpUrl()) }.isFailure)
        assertTrue(runCatching { externalMediaRequest("https://u:p@cdn.example/a.png".toHttpUrl()) }.isFailure)
    }

    @Test fun nativeMarkdownMediaPassPreservesLiteralCodeStyledLinksAndImageDestinations() {
        val document = parseNativeMarkdown("MEDIA:C:/work/chart.png\n\n`MEDIA:C:/secret/code.png file:///C:/code.png`\n\n```text\nMEDIA:C:/literal.png\nfile:///C:/literal.png\n```\n\nBare file:///C:/work/other.png and **[open](session://session-b)** ![alt](/api/media?path=C:/work/image.png).")
        val nodes = document.descendants().toList()
        assertEquals(listOf("C:/work/chart.png", "file:///C:/work/other.png"), nodes.filterIsInstance<NativeMediaNode>().map { it.reference })
        assertEquals("MEDIA:C:/secret/code.png file:///C:/code.png", nodes.filterIsInstance<Code>().single().literal)
        assertTrue(nodes.filterIsInstance<FencedCodeBlock>().single().literal.contains("MEDIA:C:/literal.png"))
        assertEquals("/api/media?path=C:/work/image.png", nodes.filterIsInstance<Image>().single().destination)
        assertEquals("session://session-b", nodes.filterIsInstance<Link>().single().destination)
        val clicked = mutableListOf<String>()
        val annotations = inlineAnnotations(document.children().last(), Color.Blue, onLink = { clicked += it })
        val link = annotations.getLinkAnnotations(0, annotations.length).single().item as androidx.compose.ui.text.LinkAnnotation.Clickable
        link.linkInteractionListener!!.onClick(link)
        assertEquals(listOf("session://session-b"), clicked)
    }
}
