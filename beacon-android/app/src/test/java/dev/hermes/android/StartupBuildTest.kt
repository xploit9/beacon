package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What the build and app start promise: a shipped startup profile, resource shrinking that stays safe, and a main thread kept for the first frame. */
class StartupBuildTest {
    // Gradle runs unit tests from the app module; the other roots cover the Android project and the repository.
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "build.gradle.kts").isFile && File(it, "src/main/AndroidManifest.xml").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private val main = File(app, "src/main")
    private val sources = File(main, "java/dev/hermes/android")
    private val gradle = File(app, "build.gradle.kts").readText()

    private fun sourceFiles() = main.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()

    @Test fun aStartupProfileShipsWithTheApp() {
        assertTrue("profileinstaller is a direct dependency, so the profile is installed on first run", gradle.contains("androidx.profileinstaller:profileinstaller:"))
        // The wildcard profile was replaced by the Baseline Profile plugin's generated aggregate:
        // the journey in :baselineprofile covers cold start, opening a chat, scrolling and the drawer.
        val rules = File(main, "baselineProfiles/baseline-prof.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue("the generated profile is a full aggregate, not a wildcard stub", rules.size > 10_000)
        val shape = Regex("""^[HSP]{0,3}L[^;]+;""")
        assertTrue("every rule names a class: ${rules.filterNot { shape.containsMatchIn(it) }.take(5)}", rules.all { shape.containsMatchIn(it) })
        assertTrue("the generated profile carries startup rules", rules.count { it.startsWith("SPL") || it.startsWith("HSP") } > 5_000)
        val named = rules.joinToString("\n")
        // The journey measures cold start, opening a chat, a long scroll and the drawer; More is not on it.
        listOf("BeaconApplication", "BeaconActivity", "BeaconViewModel", "ui/ChatScreenKt", "ui/BeaconSettings", "data/BeaconClient").forEach {
            assertTrue("$it is in the startup profile", named.contains("dev/hermes/android/$it"))
        }
    }

    @Test fun everyProfileRuleNamesCodeThatExists() {
        val rules = File(main, "baselineProfiles/baseline-prof.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        rules.forEach { rule ->
            val cls = rule.trimStart('H', 'S', 'P').removePrefix("L").substringBefore(';')
            if (!cls.startsWith("dev/hermes/android/")) return@forEach
            val pattern = cls.removePrefix("dev/hermes/android/")
            val directory = File(sources, pattern.substringBeforeLast('/', ""))
            val simple = pattern.substringAfterLast('/')
            val base = simple.substringBefore('$')
            // Room's generated DAO/database implementations and R are build output, not sources.
            if (base == "R" || base == "BuildConfig" || base.endsWith("_Impl")) return@forEach
            val leaf = if (simple.startsWith("ComposableSingletons$")) simple.substringAfter('$').substringBefore('$').removeSuffix("Kt") else base
            if (leaf.isBlank()) return@forEach
            assertTrue("$rule: no such package", directory.isDirectory)
            val name = leaf.removeSuffix("Kt")
            val files = directory.listFiles { file -> file.extension == "kt" || file.extension == "java" }.orEmpty()
            val exists = files.any { it.nameWithoutExtension.startsWith(name) } ||
                files.any { Regex("""\b(class|object|interface)\s+${Regex.escape(name)}""").containsMatchIn(it.readText()) }
            assertTrue("$rule: nothing in ${directory.path} is called $name", exists)
        }
    }

    @Test fun resourceShrinkingStaysSafeBecauseNothingIsLookedUpByName() {
        assertTrue("release and stable shrink resources", Regex("""release\s*\{[^}]*isShrinkResources\s*=\s*true""").containsMatchIn(gradle))
        // The shrinker keeps only resources it can see used; a lookup by name would hide one from it.
        val lookups = Regex("""\b(getIdentifier|getResourceName|getResourceEntryName|getResourcePackageName|getResourceTypeName)\b""")
        val offenders = sourceFiles().filter { lookups.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals("resources are looked up by name in $offenders; keep them in res/raw/keep.xml first", emptyList<String>(), offenders)
        assertTrue("the app has no raw or string resources to hide", File(main, "res").walkTopDown().none { it.isFile && (it.parentFile.name.startsWith("raw") || it.name == "strings.xml") })
    }

    @Test fun debugBuildsLogMainThreadIoAndNeverCrashOnIt() {
        val application = File(sources, "BeaconApplication.kt").readText()
        val policy = application.lineSequence().single { it.contains("StrictMode.setThreadPolicy") }
        assertTrue("only debug builds", policy.contains("BuildConfig.DEBUG"))
        listOf("detectDiskReads()", "detectDiskWrites()", "detectNetwork()", "penaltyLog()").forEach { assertTrue(it, policy.contains(it)) }
        assertFalse(policy.contains("penaltyDeath"))
        assertFalse(policy.contains("permitAll"))
    }
}
