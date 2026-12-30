package dev.hermes.android.appfunctions

import dev.hermes.android.share.SHARE_TEXT_LIMIT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AppFunctionProviderTest {
    private val ns = "http://schemas.android.com/apk/res/android"
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/AndroidManifest.xml").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val providerPath = "src/main/java/dev/hermes/android/appfunctions/BeaconAppFunctions.kt"
    private val ids = listOf(
        "dev.hermes.android.appfunctions.BeaconAppFunctions#askHermes",
        "dev.hermes.android.appfunctions.BeaconAppFunctions#sendToChat",
        "dev.hermes.android.appfunctions.BeaconAppFunctions#startCall",
    )

    private fun parse(file: File): Document =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)

    private fun children(parent: Element, tag: String): List<Element> =
        (0 until parent.childNodes.length).mapNotNull { parent.childNodes.item(it) as? Element }.filter { it.tagName == tag }

    private fun childText(parent: Element, tag: String): String = children(parent, tag).single().textContent.trim()

    private fun descendants(parent: Element, tag: String): List<Element> =
        (0 until parent.getElementsByTagName(tag).length).map { parent.getElementsByTagName(tag).item(it) as Element }

    private fun source(path: String): String = File(app, path).readText().replace("\r\n", "\n")

    @Test fun manifestDeclaresThePlatformServiceAndItsLegacyInventory() {
        val document = parse(File(app, "src/main/AndroidManifest.xml"))
        val service = descendants(document.documentElement, "service")
            .firstOrNull { it.getAttributeNS(ns, "name") == ".appfunctions.BeaconAppFunctions" }
        assertNotNull("the platform AppFunction service is declared", service)
        assertEquals("true", service!!.getAttributeNS(ns, "exported"))
        assertEquals("android.permission.BIND_APP_FUNCTION_SERVICE", service.getAttributeNS(ns, "permission"))

        val actions = descendants(service, "action").map { it.getAttributeNS(ns, "name") }
        assertEquals("only Android's AppFunction binder reaches the service", listOf("android.app.appfunctions.AppFunctionService"), actions)
        val properties = descendants(service, "property").associate {
            it.getAttributeNS(ns, "name") to it.getAttributeNS(ns, "value")
        }
        assertEquals(mapOf("android.app.appfunctions" to "beacon_app_functions-v1.xml"), properties)
    }

    @Test fun inventoryNamesOnlyTheThreeConfirmedFunctions() {
        assertFalse("no v2 schema is shipped while the schema parser flag is off", File(app, "src/main/assets/app_functions_schema.xsd").exists())
        assertFalse("no v2 inventory is shipped while the schema parser flag is off", File(app, "src/main/assets/beacon_app_functions.xml").exists())
        val v1 = File(app, "src/main/assets/beacon_app_functions-v1.xml")
        assertTrue("the legacy inventory exists", v1.isFile)
        assertTrue("the legacy inventory records the v2 parser upgrade trigger",
            "enable_app_functions_schema_parser" in source("src/main/assets/beacon_app_functions-v1.xml"))

        val legacy = parse(v1)
        val legacyFunctions = children(legacy.documentElement, "appfunction")
        assertEquals(ids, legacyFunctions.map { childText(it, "function_id") })
        assertTrue("the three functions are enabled by default", legacyFunctions.all { childText(it, "enabled_by_default") == "true" })
    }

    @Test fun providerUsesTheCompileSdk36PlatformApiWithoutJetpack() {
        val build = source("build.gradle.kts")
        assertFalse("no Jetpack AppFunctions dependency", "androidx.appfunctions" in build)
        assertFalse("no Jetpack AppFunctions compiler", "appfunctions-compiler" in build)
        val provider = source(providerPath)
        assertFalse("the provider does not import Jetpack AppFunctions", "import androidx.appfunctions" in provider)
        assertTrue("the provider imports the platform service", "import android.app.appfunctions.AppFunctionService" in provider)
        assertTrue("the provider extends the platform service", "class BeaconAppFunctions : AppFunctionService()" in provider)
        assertTrue("the provider overrides onExecuteFunction", "override fun onExecuteFunction(" in provider)
        assertTrue("the provider uses the platform request and response",
            "import android.app.appfunctions.ExecuteAppFunctionRequest" in provider && "import android.app.appfunctions.ExecuteAppFunctionResponse" in provider)
        assertTrue("the provider uses the platform AppSearch document", "import android.app.appsearch.GenericDocument" in provider)
        assertTrue("the provider records the upgrade shortcut",
            "shortcut: replace with androidx.appfunctions when the project moves to AGP 9.1+ and compileSdk 37" in provider)
        assertTrue("the provider derives the generated Jetpack-format identifiers",
            "dev.hermes.android.appfunctions.BeaconAppFunctions" in provider)
        for (name in listOf("askHermes", "sendToChat", "startCall")) assertTrue("the inventory names $name", ids.any { it.endsWith("#$name") })
    }

    @Test fun functionsChooseOnlyTheConfirmedOpeningSurfaceAndReturnOnlyStatus() {
        assertEquals(AppFunctionLaunchRoute.NewChatDraft,
            appFunctionLaunch(AppFunctionAction.AskHermes, signedIn = true, text = "hello").route)
        assertEquals(AppFunctionLaunchRoute.ShareChooser,
            appFunctionLaunch(AppFunctionAction.SendToChat, signedIn = true, text = "hello").route)
        assertEquals(AppFunctionLaunchRoute.AssistantDrawer,
            appFunctionLaunch(AppFunctionAction.StartCall, signedIn = true).route)

        for (action in AppFunctionAction.entries) {
            val signedOut = appFunctionLaunch(action, signedIn = false, text = "private words")
            assertEquals(AppFunctionLaunchRoute.SignIn, signedOut.route)
            assertEquals("not_signed_in", signedOut.status)
            assertEquals("signed-out launches carry no prompt or text", "", signedOut.text)
            assertTrue(signedOut.status in setOf("opened", "not_signed_in"))
        }
        assertEquals("opened", appFunctionLaunch(AppFunctionAction.AskHermes, signedIn = true, text = "hi").status)
        assertEquals("opened", appFunctionLaunch(AppFunctionAction.SendToChat, signedIn = true, text = "hi").status)
        assertEquals("empty caller input never reaches startCall", "",
            appFunctionLaunch(AppFunctionAction.StartCall, signedIn = true, text = "private words").text)
    }

    @Test fun promptAndTextAreCleanedAndCappedAtTheSharedLimit() {
        val long = "x".repeat(SHARE_TEXT_LIMIT + 250)
        assertEquals(SHARE_TEXT_LIMIT, appFunctionLaunch(AppFunctionAction.AskHermes, signedIn = true, text = long).text.length)
        assertEquals(50_000, appFunctionLaunch(AppFunctionAction.SendToChat, signedIn = true, text = long).text.length)
        assertEquals("safe text", appFunctionDraft(" safe \u0000text \n"))
        assertEquals(40_001, appFunctionDraft("x".repeat(40_001)).length)
        assertEquals(50_000, appFunctionDraft("x".repeat(50_000)).length)
        assertEquals(50_000, appFunctionDraft("x".repeat(50_001)).length)
        val split = "x".repeat(SHARE_TEXT_LIMIT - 1) + "\uD83D\uDE00"
        val cut = appFunctionDraft(split)
        assertEquals(SHARE_TEXT_LIMIT - 1, cut.length)
        assertFalse("a cut never leaves half a surrogate pair", cut.last().isHighSurrogate())
    }

    @Test fun launchingNeverSendsPrivateDataOrStartsACallDirectly() {
        val provider = source(providerPath)
        assertTrue("startCall uses the assistant drawer ready-to-call route", "AssistTarget(AssistPurpose.ReadyToCall)" in provider)
        assertFalse("startCall does not use the assistant chat", "AssistTarget(AssistPurpose.OpenAssistant)" in provider)
        assertFalse("startCall does not use the immediate-call purpose", "AssistPurpose.Call" in provider)
        assertFalse("the provider never calls callBeacon", "callBeacon" in provider)
        assertFalse("the provider never sends as the owner", "sendAsOwner" in provider)
        assertFalse("the provider never calls a Hermes route", "nativeRequest" in provider)
        assertTrue("the response carries only the status property",
            "ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE, launch.status" in provider)
        assertTrue("sign-in is read from the cache off the main thread",
            "withContext(Dispatchers.IO)" in provider && "shareScope(app) != null" in provider)
    }
}
