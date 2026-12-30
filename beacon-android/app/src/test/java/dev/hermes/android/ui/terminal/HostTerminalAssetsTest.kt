package dev.hermes.android.ui.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HostTerminalAssetsTest {
    private fun module(): File = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    private fun asset(name: String) = File(module(), "src/main/assets/terminal/$name")

    @Test fun firstEchoIsImmediateAndABurstUsesOneCallPerFrame() {
        val frames = ArrayDeque<() -> Unit>()
        val calls = mutableListOf<String>()
        val batch = TerminalFrames({ frames.addLast(it) }) { calls += it }
        batch.write("echo")
        assertTrue(calls == listOf("echo"))
        batch.write("a")
        batch.write("b")
        assertTrue(calls.size == 1)
        frames.removeFirst().invoke()
        assertTrue(calls == listOf("echo", "a;b;"))
        frames.removeFirst().invoke()
        batch.write("next")
        assertTrue(calls.last() == "next")
    }

    @Test fun overflowKeepsBothReplaysAndRequestsOnlyTheAffectedShellOnce() {
        val queue = TerminalQueue()
        queue.add("first", 1, 0, true)
        queue.add("second", 2, 1024, true)
        queue.add("live", 2, 4 * 1024 * 1024, false)
        repeat(2) { queue.add("over", 1, 1, false) }
        val sent = mutableListOf<String>()
        val retries = mutableListOf<Int>()
        queue.drain({ sent += it }, { retries += it })
        queue.drain({ sent += it }, { retries += it })
        assertTrue(sent == listOf("first", "second", "live"))
        assertTrue(retries == listOf(1))
    }

    @Test fun terminalPageIsLocalOnlyAndUsesVendoredXterm() {
        val html = asset("index.html").readText().replace("\r\n", "\n")
        assertTrue(html.contains("Content-Security-Policy"))
        assertTrue(html.contains("default-src 'none'"))
        assertTrue(html.contains("connect-src 'none'"))
        assertTrue(html.contains("script-src 'self'"))
        assertFalse("No remote resources", html.contains("http://") || html.contains("https://"))
        for (asset in listOf("xterm.js", "xterm.css", "addon-fit.js", "terminal.js")) assertTrue("$asset referenced", html.contains(asset))
        val script = asset("terminal.js").readText()
        for (hook in listOf("window.BeaconTerminal", "ready", "copyTextBase64", "pasteBase64", "write", "clear", "focus")) {
            assertTrue("terminal.js wires $hook", script.contains(hook))
        }
        for (method in listOf("copyTextBase64", "pasteBase64", "focus")) assertTrue(script.contains("$method: function (id"))
        assertFalse(script.contains("reset: function") || script.contains("id == null"))
        val signal = "terminal._core.coreService.onUserInput(function () { user = true; });"
        assertTrue("The vendored user-input signal must remain wired", script.lineSequence().any { it.trim() == signal })
        val rest = script.replaceFirst(signal, "")
        assertFalse("No other private xterm fields", rest.contains("terminal._") || rest.contains(".xterm-decorator"))
        assertFalse("No console logging of terminal data", script.contains("console."))
        assertFalse("No network calls in terminal.js", script.contains("fetch(") || script.contains("XMLHttpRequest") || script.contains("WebSocket"))
    }

    @Test fun touchExplorationControlsTheExistingAndFutureXtermTrees() {
        val script = asset("terminal.js").readText()
        val vendor = asset("xterm.js").readText()
        assertTrue("The vendored default is off", vendor.contains("screenReaderMode:!1"))
        assertTrue("The viewer starts with the reader off", script.contains("var screenReaderMode = false"))
        assertTrue("The selected tab gets the reader setting", script.contains("activeTab.screenReaderMode(screenReaderMode)"))
        assertTrue("Switching away disposes the former reader", script.contains("activeTab?.screenReaderMode(false)") ||
            script.contains("if (activeTab) activeTab.screenReaderMode(false)"))
        assertTrue("The mode change updates the selected xterm", script.contains("terminal.options.screenReaderMode = enabled"))
        assertTrue("Hidden tabs keep their visibility boundary", script.contains("""root.style.visibility = selected ? "visible" : "hidden""""))
        assertTrue("The output rows keep their touch path", asset("index.html").readText().contains(".xterm .xterm-rows { pointer-events: none; }"))
    }

    @Test fun vendoredXtermRuntimeStaysUnderTheDependencyBudgetAndShipsMitNotices() {
        val runtime = listOf("xterm.js", "xterm.css", "addon-fit.js")
        val notices = listOf("xterm-LICENSE.txt", "xterm-addon-fit-LICENSE.txt")
        val bytes = (runtime.map(::asset) + notices.map { File(module(), "src/main/assets/licenses/$it") }).sumOf { file ->
            assertTrue("$file is missing or empty", file.isFile && file.length() > 0)
            file.length()
        }
        assertTrue("Vendored xterm runtime and licences must stay under 500 KB, were $bytes bytes", bytes < 500_000)
        for (notice in notices) {
            val text = File(module(), "src/main/assets/licenses/$notice").readText()
            assertTrue(text.contains("Permission is hereby granted"))
            assertTrue(text.contains("The xterm.js authors"))
        }
        val licensePage = File(module(), "src/main/java/dev/hermes/android/ui/LicenseScreen.kt").readText()
        for (notice in notices) assertTrue("$notice is reachable from the licences page", licensePage.contains(notice))
        assertTrue(licensePage.contains("""LicensedWork("xterm.js 5.5.0", "MIT""""))
        assertTrue(licensePage.contains("""LicensedWork("xterm addon-fit 0.10.0", "MIT""""))
        assertTrue("addon-fit links to the current xterm.js addon path", licensePage.contains("https://github.com/xtermjs/xterm.js/tree/main/addons/addon-fit"))
        val provenance = File(module(), "src/main/assets/licenses/xterm-PROVENANCE.txt").readText()
        assertTrue(provenance.contains("sha512-hqJHYaQb5OptNunnyAnkHyM8aCjZ1MEIDTQu1iIbbTD/xops91NB5yq1ZK/dC2JDbVWtF23zUtl9JE2NqwT87A=="))
        assertTrue(provenance.contains("sha512-UFYkDm4HUahf2lnEyHvio51TNGiLK66mqP2JoATy7hRZeXaGMRDr00JiSF7m63vR5WKATF605yEggJKsw0JpMQ=="))
        assertTrue(provenance.contains("/* gitleaks:allow */"))
    }
}
