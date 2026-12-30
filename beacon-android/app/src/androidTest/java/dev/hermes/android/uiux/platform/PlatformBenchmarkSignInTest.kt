package dev.hermes.android.uiux.platform

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Test
import java.io.File

/** Opt-in UI driver for signing the benchmark app into the isolated demo. */
class PlatformBenchmarkSignInTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private fun checkOptIn() { check(args.getString("platformBenchmarkDemo") == "1" && app.packageName == "dev.hermes.android.debug") }
    private fun nodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = buildList {
        add(root)
        for (index in 0 until root.childCount) root.getChild(index)?.let { addAll(nodes(it)) }
    }
    private fun activeRoot(): AccessibilityNodeInfo {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            instrumentation.uiAutomation.rootInActiveWindow?.let { return it }
            Thread.sleep(100)
        }
        error("No active UI window")
    }
    private fun click(label: String) {
        val root = activeRoot()
        val matches = nodes(root).filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
        val target = matches.asReversed().firstNotNullOfOrNull { match ->
            var current: AccessibilityNodeInfo? = match
            while (current != null && !current.isClickable) current = current.parent
            current?.takeIf { it.isEnabled }
        } ?: error("UI control not found: $label")
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "UI control did not respond: $label" }
    }
    private fun fields(): List<AccessibilityNodeInfo> = nodes(activeRoot())
        .filter { it.className?.toString() == "android.widget.EditText" && it.isVisibleToUser }
    private fun set(node: AccessibilityNodeInfo, text: String) {
        check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })) { "Could not fill sign-in field" }
    }
    private fun credentials(): Pair<File, JSONObject> {
        val file = File(app.filesDir, "live-auth.json")
        val json = JSONObject(file.readText())
        check(json.getString("purpose") == "beacon_visual_tour_demo")
        return file to json
    }
    @Test fun launch() {
        checkOptIn()
        val intent = checkNotNull(app.packageManager.getLaunchIntentForPackage("dev.hermes.android"))
        app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    @Test fun enterAddress() {
        checkOptIn()
        val (_, data) = credentials()
        val list = fields()
        check(list.size == 1) { "Expected one address field" }
        set(list.single(), data.getString("origin"))
        click("Continue")
    }
    @Test fun tap() { checkOptIn(); click(checkNotNull(args.getString("platformLabel"))) }
    @Test fun enterPassword() {
        checkOptIn()
        val (file, data) = credentials()
        val list = fields()
        check(list.size == 2) { "Expected username and password fields, found ${list.size}" }
        set(list[0], data.getString("username"))
        set(list[1], data.getString("password"))
        check(file.delete())
        click(checkNotNull(args.getString("platformLabel")))
    }
}
