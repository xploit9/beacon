package dev.hermes.android.ui

import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rows 57 and 319: a corner size or speed that screens share is read by its name. */
class G7SweepTest {
    private val main = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it, "src/main/java/dev/hermes/android") }.firstOrNull { it.isDirectory }) { "the app module is above this test" }

    private fun stray(literal: Regex) = main.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
        file.readLines().asSequence().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
            .flatMap { line -> literal.findAll(line).map { "${file.name}: ${it.value}" } }
    }.toList()

    @Test fun row57SharedCornersAreReadByName() {
        // A miss here after a merge: run release-1211/g7-replace.py again.
        val shared = "(?:2|6|8|10|12|14|15|16|18|20|24|26|28)"
        val found = stray(Regex("""(?:RoundedCornerShape|CornerRadius)\((?:[^()]*?(?<![\w.]))?$shared\.dp"""))
        assertTrue("shared corner sizes written as numbers: $found", found.isEmpty())
        assertEquals(listOf(2.dp, 8.dp, 12.dp, 16.dp, 20.dp, 24.dp, 28.dp),
            with(BeaconCorners) { listOf(Hair, Chip, Field, Card, Bubble, Panel, Sheet) })
    }

    @Test fun row319SharedSpeedsAreReadByName() {
        val found = stray(Regex("""\btween(?:<\w+>)?\((?:durationMillis = )?(?:110|120|150|160|180|200|220|260|280|360)(?![\w.])"""))
        assertTrue("shared speeds written as numbers: $found", found.isEmpty())
    }
}
