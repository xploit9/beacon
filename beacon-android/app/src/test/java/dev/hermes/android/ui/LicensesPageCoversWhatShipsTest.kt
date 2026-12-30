package dev.hermes.android.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 178, owner 14 Dec 2026: CommonMark, OkHttp and Haze ship in the APK and `build.gradle.kts` lists them, but the licences page
 * did not, and CommonMark's BSD-2 licence asks for its notice in binaries. The page lists one row per shipped library; this check
 * fails when a runtime dependency's group has no row, so the page cannot fall behind the build again.
 */
class LicensesPageCoversWhatShipsTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    /**
     * The group of every runtime dependency, and the page row that names it. A group also matches its own sub-groups, so
     * `androidx.compose.ui`, `androidx.compose.material3` and `androidx.compose.material` all land on the Compose row. A new group
     * fails until its row exists.
     */
    private val rowForGroup = mapOf(
        "androidx.compose" to "Jetpack Compose",
        "androidx.core" to "AndroidX",
        "androidx.activity" to "AndroidX",
        "androidx.lifecycle" to "AndroidX",
        "androidx.profileinstaller" to "AndroidX",
        "androidx.window" to "AndroidX",
        "androidx.room" to "AndroidX",
        "androidx.datastore" to "AndroidX",
        "androidx.browser" to "AndroidX",
        "androidx.media3" to "Media3 1.11.1",
        "dev.chrisbanes.haze" to "Haze 1.6.10",
        "org.jetbrains.kotlinx" to "kotlinx-coroutines 1.10.2",
        "com.squareup.okhttp3" to "OkHttp 4.12.0",
        "org.commonmark" to "CommonMark 0.25.1",
        "org.jsoup" to "jsoup 1.23.2",
        "ru.noties" to "JLaTeXMath Android 0.2.0",
        "com.caverock" to "AndroidSVG 1.4",
        "com.google.firebase" to "Firebase Messaging",
    )

    /** The dependency groups the release APK ships. `platform(...)` pins versions and ships nothing by itself. */
    private fun runtimeGroups(): Set<String> {
        val text = File(module(), "build.gradle.kts").readText().replace("\r\n", "\n")
        return Regex("""^\s*implementation\("([^":]+):""", RegexOption.MULTILINE)
            .findAll(text).map { it.groupValues[1] }.toSet()
    }

    private fun page(): String = File(module(), "src/main/java/dev/hermes/android/ui/LicenseScreen.kt").readText().replace("\r\n", "\n")

    /** The page row for [group], itself or its nearest listed parent. */
    private fun rowFor(group: String): String? =
        rowForGroup[group] ?: rowForGroup.entries.firstOrNull { group.startsWith("${it.key}.") }?.value

    @Test fun everyRuntimeDependencyGroupHasARow() {
        val groups = runtimeGroups()
        assertTrue("the dependency list was not read", groups.size >= 10)
        assertTrue("no licence row for these dependency groups: ${groups.filter { rowFor(it) == null }}",
            groups.all { rowFor(it) != null })

        val works = page()
        val names = Regex("""LicensedWork\("([^"]+)"""")
            .findAll(works).map { it.groupValues[1] }.toSet()
        assertTrue("the page has no such row: ${groups.mapNotNull(::rowFor).toSet() - names}",
            groups.mapNotNull(::rowFor).all { it in names })
    }

    @Test fun theWorksTheOwnerMetAgainAreOnThePage() {
        val works = page()
        // CommonMark is BSD-2: its notice has to ship with the binary.
        assertTrue("CommonMark's row and licence", """LicensedWork("CommonMark 0.25.1", "BSD-2-Clause"""" in works)
        assertTrue("OkHttp's row", """LicensedWork("OkHttp 4.12.0", "Apache-2.0"""" in works)
        assertTrue("Haze's row", """LicensedWork("Haze 1.6.10", "Apache-2.0"""" in works)
        assertTrue("Media3's row", """LicensedWork("Media3 1.11.1", "Apache-2.0"""" in works)
        assertTrue("Media3's Guava dependency has a row", """LicensedWork("Guava", "Apache-2.0"""" in works)
        assertTrue("Firebase Messaging's row", """LicensedWork("Firebase Messaging", "Apache-2.0"""" in works)
        assertTrue("Hermes' row", """LicensedWork("Hermes", "GPL-3.0-only"""" in works)
        assertTrue("Conduit's row", """LicensedWork("Conduit", "MIT"""" in works)
        // Every row carries its notice, and the bundled licence texts stay reachable from the same page.
        assertTrue("the licence texts stay", "License texts" in works)
        assertTrue("a row is a name, a licence and a notice", works.contains("""LicensedWork("Beacon", "GPL-3.0-only", """))
    }
}
