package dev.hermes.android

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R7B MUST 2 and MUST 3, where the code that keeps and sends the phone log decides which sign-in owns a row and which route
 * a failed request names. The device and the plugin prove what reaches Hermes; these pin the wiring they cannot see.
 */
class R7bLogsSourceTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")
    private val vm by lazy { source("src/main/java/dev/hermes/android/BeaconViewModel.kt") }
    private val log by lazy { source("src/main/java/dev/hermes/android/data/AppLog.kt") }

    private fun body(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = text.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return text.substring(start, end)
    }

    /** A row's sign-in is the account on the server that collected it; every way a sign-in ends drops the old one's rows. */
    @Test fun everyWayASignInEndsDropsTheOldSignInsRows() {
        val fail = body(vm, "private fun fail(error: Throwable) {", "fun connect(input: String) = connect(input, null)")
        val expired = fail.indexOf("if (error is NativeAuthExpiredException) {")
        val relinked = fail.indexOf("if (endsSignIn(error)) {")
        val first = fail.indexOf("forgetAppLog()")
        val second = fail.indexOf("forgetAppLog()", first + 1)
        assertTrue("the expired sign-in drops its rows inside its own branch", expired >= 0 && expired < first)
        assertTrue("so does the return to sign-in", relinked >= 0 && relinked < second && first < second)
        assertTrue("nothing else in fail() drops them by accident", fail.indexOf("forgetAppLog()", second + 1) < 0)
        val out = body(vm, "fun logout() = viewModelScope.launch", "reachProbe?.cancel()")
        assertTrue("an explicit sign-out clears them as it did", out.contains("forgetAppLog()"))
        val helper = body(vm, "private fun forgetAppLog() {", "}")
        assertTrue("the sender goes with them", helper.contains("AppLog.detachSender()"))
        assertTrue("and the rows and both files go", helper.contains("AppLog.clear()"))
        val started = body(vm, "internal fun startAppLog(", "/** Settings > Logs > Send now")
        val bound = started.indexOf("AppLog.bind(")
        assertTrue("the sign-in that will send the rows binds them first", bound >= 0)
        assertTrue("before a sender exists for it", bound < started.indexOf("sendWithResult"))
    }

    /** A request that fails names a fixed route template, and every path the app builds with a value names one of them. */
    @Test fun everyPathTheAppBuildsNamesATemplateOfTheLogsOwnRoutes() {
        val table = body(log, "private val PATH_VALUES = listOf(", "private const val ALLOWED")
        val templates = Regex("\"(/api/[^\"]+)\" to").findAll(table).map { it.groupValues[1] }.toList()
        assertTrue("the log declares every route it calls with a value in the path: " + table, templates.size >= 10)
        val built = mainSources().flatMap { file ->
            Regex("\"(/api/[^\"\n]*[$][^\"\n]*)\"").findAll(file.readText().replace("\r\n", "\n")).map { file.name to it.groupValues[1] }
        }
        assertTrue("the app builds its paths with values in them", built.size >= 20)
        val uncovered = built.filter { (_, path) -> templates.none { path.startsWith(it) } }
        assertTrue("a path with a value names a template, so no name or id is logged; these do not: " + uncovered, uncovered.isEmpty())
    }

    private fun mainSources(): List<File> {
        val root = File(module(), "src/main/java/dev/hermes/android")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }
}
