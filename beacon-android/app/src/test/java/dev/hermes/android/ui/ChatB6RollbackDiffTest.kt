package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatB6RollbackDiffTest {
    @org.junit.Test fun blankSeparatorAfterACompleteHunkDoesNotBecomeContext() {
        val patch = "--- a/one\n+++ b/one\n@@ -1 +1 @@\n-old\n+new\n\n--- a/two\n+++ b/two\n@@ -1 +1 @@\n-before\n+after"
        org.junit.Assert.assertEquals(listOf("-old", "+new", "-before", "+after"), parseInlineDiff(patch).map { it.text })
        val overlong = patch.replace("+new\n\n", "+new\n explicit context\n")
        assertEquals(listOf("-old", "+new", " explicit context", "-before", "+after"), parseInlineDiff(overlong).map { it.text })
    }

    @Test fun twoFilesKeepTheirOwnCountsAndChangedLinesWithoutGitHeaders() {
        val stat = """
             src/a.kt | 2 +-
             src/b.kt | 1 +
             2 files changed, 2 insertions(+), 1 deletion(-)
        """.trimIndent()
        val diff = """
            diff --git a/src/a.kt b/src/a.kt
            index 1111111..2222222 100644
            --- a/src/a.kt
            +++ b/src/a.kt
            @@ -1,2 +1,2 @@
            -old
            +new
            diff --git a/src/b.kt b/src/b.kt
            index 3333333..4444444 100644
            new file mode 100644
            --- /dev/null
            +++ b/src/b.kt
            @@ -0,0 +1 @@
            +fresh
        """.trimIndent()

        val files = splitRollbackDiff(stat, diff)

        assertEquals(listOf("src/a.kt", "src/b.kt"), files.map { it.path })
        assertEquals(1 to 1, files[0].added to files[0].removed)
        assertEquals(1 to 0, files[1].added to files[1].removed)
        assertEquals(listOf("-old", "+new"), files[0].lines.map { it.text })
        assertEquals(listOf("+fresh"), files[1].lines.map { it.text })
        assertTrue(files.none { file -> file.lines.any { it.text.startsWith("diff --git") || it.text.startsWith("@@") } })
    }

    @Test fun newFileIsNamedAndMarked() {
        val files = splitRollbackDiff(
            " fresh.txt | 1 +\n 1 file changed, 1 insertion(+)",
            """
                diff --git a/fresh.txt b/fresh.txt
                new file mode 100644
                index 0000000..1111111
                --- /dev/null
                +++ b/fresh.txt
                @@ -0,0 +1 @@
                +fresh
            """.trimIndent(),
        )

        assertEquals(1, files.size)
        assertEquals("fresh.txt", files.single().path)
        assertEquals(RollbackChangeKind.NEW, files.single().kind)
        assertEquals(1 to 0, files.single().added to files.single().removed)
        assertEquals(listOf("+fresh"), files.single().lines.map { it.text })
    }

    @Test fun deletedFileIsNamedAndMarked() {
        val files = splitRollbackDiff(
            " gone.txt | 1 -\n 1 file changed, 1 deletion(-)",
            """
                diff --git a/gone.txt b/gone.txt
                deleted file mode 100644
                index 1111111..0000000
                --- a/gone.txt
                +++ /dev/null
                @@ -1 +0,0 @@
                -gone
            """.trimIndent(),
        )

        assertEquals(1, files.size)
        assertEquals("gone.txt", files.single().path)
        assertEquals(RollbackChangeKind.DELETED, files.single().kind)
        assertEquals(0 to 1, files.single().added to files.single().removed)
        assertEquals(listOf("-gone"), files.single().lines.map { it.text })
    }

    @Test fun renamedFileShowsItsDestinationAndMark() {
        val files = splitRollbackDiff(
            " old.txt => new.txt | 0\n 1 file changed, 0 insertions(+), 0 deletions(-)",
            """
                diff --git a/old.txt b/new.txt
                similarity index 100%
                rename from old.txt
                rename to new.txt
            """.trimIndent(),
        )

        assertEquals(1, files.size)
        assertEquals("new.txt", files.single().path)
        assertEquals(RollbackChangeKind.RENAMED, files.single().kind)
        assertTrue(files.single().lines.isEmpty())
    }

    @Test fun binaryFileKeepsItsNameAndCountsWithoutLineText() {
        val files = splitRollbackDiff(
            " image.png | Bin 0 -> 12 bytes\n 1 file changed, 0 insertions(+), 0 deletions(-)",
            """
                diff --git a/image.png b/image.png
                new file mode 100644
                index 0000000..1111111
                Binary files /dev/null and b/image.png differ
            """.trimIndent(),
        )

        assertEquals(1, files.size)
        assertEquals("image.png", files.single().path)
        assertEquals(RollbackChangeKind.NEW, files.single().kind)
        assertTrue(files.single().binary)
        assertNull(files.single().added)
        assertNull(files.single().removed)
        assertTrue(files.single().lines.isEmpty())
    }

    @Test fun aCutLastLineIsDroppedAndAStatOnlyFileStillStands() {
        val stat = """
             src/one.kt | 2 +-
             src/two.kt | 2 +
             src/three.kt | 3 +++
             3 files changed, 5 insertions(+), 1 deletion(-)
        """.trimIndent()
        val full = buildString {
            append("diff --git a/src/one.kt b/src/one.kt\n")
            append("--- a/src/one.kt\n+++ b/src/one.kt\n@@ -1 +1,2 @@\n one\n+changed\n")
            append("diff --git a/src/two.kt b/src/two.kt\n")
            append("--- a/src/two.kt\n+++ b/src/two.kt\n@@ -1 +1,5000 @@\n two\n+kept\n+")
            append("x".repeat(6_000))
        }
        val diff = full.take(4_000)

        val files = splitRollbackDiff(stat, diff)

        assertEquals(listOf("src/one.kt", "src/two.kt", "src/three.kt"), files.map { it.path })
        assertEquals(listOf(" two", "+kept"), files[1].lines.map { it.text })
        assertFalse(files[1].lines.any { it.text.length > 100 || it.text.startsWith("+xxxx") })
        assertTrue(files[2].lines.isEmpty())
    }

    @Test fun spacesAndArabicLettersDecodeToTheirNames() {
        val stat = """
             my file.txt | 1 +
             "\330\247\331\205\331\204.txt" | 1 +
             2 files changed, 2 insertions(+)
        """.trimIndent()
        val diff = """
            diff --git a/my file.txt b/my file.txt
            --- a/my file.txt
            +++ b/my file.txt
            @@ -1 +1,2 @@
             one
            +space
            diff --git "a/\330\247\331\205\331\204.txt" "b/\330\247\331\205\331\204.txt"
            --- "a/\330\247\331\205\331\204.txt"
            +++ "b/\330\247\331\205\331\204.txt"
            @@ -1 +1,2 @@
             one
            +arabic
        """.trimIndent()

        val files = splitRollbackDiff(stat, diff)

        assertEquals(listOf("my file.txt", "امل.txt"), files.map { it.path })
        assertEquals(listOf("+space"), files[0].lines.filter { it.kind == InlineDiffKind.ADD }.map { it.text })
        assertEquals(listOf("+arabic"), files[1].lines.filter { it.kind == InlineDiffKind.ADD }.map { it.text })
    }

    @Test fun anAddedLineThatStartsWithThreePlusesIsNotAFileHeader() {
        val files = splitRollbackDiff(
            " note.txt | 1 +\n 1 file changed, 1 insertion(+)",
            """
                diff --git a/note.txt b/note.txt
                --- a/note.txt
                +++ b/note.txt
                @@ -1 +1,2 @@
                 one
                +++ x
            """.trimIndent(),
        )

        assertEquals(listOf(" one", "+++ x"), files.single().lines.map { it.text })
        assertEquals(InlineDiffKind.ADD, files.single().lines.last().kind)
    }

    @Test fun changedLinesThatLookLikeAFileHeaderStayAndAShortenedPathIsShownWhole() {
        val path = "deep/" + "folder/".repeat(12) + "query.sql"
        val files = splitRollbackDiff(
            " .../folder/query.sql | 4 ++--\n 1 file changed, 2 insertions(+), 2 deletions(-)",
            listOf("diff --git a/$path b/$path", "--- a/$path", "+++ b/$path", "@@ -1,2 +1,2 @@",
                "--- old note", "+++ new note", "@@ -9 +9 @@", "-first", "+second").joinToString("\n"),
        )

        assertEquals(path, files.single().path)
        assertEquals(2 to 2, files.single().let { it.added to it.removed })
        assertEquals(listOf("--- old note", "+++ new note", "-first", "+second"), files.single().lines.map { it.text })
    }

    @Test fun topLevelPathsStartingWithAAndBKeepTheirPrefixes() {
        val stat = """
             a/source.txt | 2 +-
             b/target.txt | 2 +-
             2 files changed, 2 insertions(+), 2 deletions(-)
        """.trimIndent()
        val diff = """
            diff --git a/a/source.txt b/a/source.txt
            --- a/a/source.txt
            +++ b/a/source.txt
            @@ -1 +1 @@
            -old
            +new
            diff --git a/b/target.txt b/b/target.txt
            --- a/b/target.txt
            +++ b/b/target.txt
            @@ -1 +1 @@
            -old
            +new
        """.trimIndent()

        val files = splitRollbackDiff(stat, diff)

        assertEquals(listOf("a/source.txt", "b/target.txt"), files.map { it.path })
        assertEquals(listOf(1 to 1, 1 to 1), files.map { it.added to it.removed })
    }

    @Test fun renamePathsKeptWholeAndBinaryRenameStaysRenamed() {
        val diff = """
            diff --git a/old.txt b/b/new.txt
            similarity index 100%
            rename from old.txt
            rename to b/new.txt
            diff --git a/old.bin b/a/new.bin
            similarity index 90%
            rename from old.bin
            rename to a/new.bin
            Binary files a/old.bin and b/a/new.bin differ
            diff --git a/logo.png b/b/logo.png
            new file mode 100644
            Binary files /dev/null and b/b/logo.png differ
        """.trimIndent()

        val files = splitRollbackDiff("", diff)

        assertEquals(listOf("b/new.txt", "a/new.bin", "b/logo.png"), files.map { it.path })
        assertEquals(listOf(RollbackChangeKind.RENAMED, RollbackChangeKind.RENAMED, RollbackChangeKind.NEW), files.map { it.kind })
        assertEquals(listOf(false, true, true), files.map { it.binary })
    }

    @Test fun scaledStatGraphsDoNotGuessAndWholeSectionsGiveExactCounts() {
        val stat = """
             huge.kt | 100 +++--
             scaled.kt | 100 +++--
             big.txt | 120 ++++
             no-lines.kt | 80 ---
             4 files changed, 220 insertions(+), 80 deletions(-)
        """.trimIndent()
        val diff = """
            diff --git a/huge.kt b/huge.kt
            --- a/huge.kt
            +++ b/huge.kt
            @@ -1 +1 @@
            -old
            +new
        """.trimIndent()

        val files = splitRollbackDiff(stat, diff)

        assertEquals(listOf("huge.kt", "scaled.kt", "big.txt", "no-lines.kt"), files.map { it.path })
        assertEquals(listOf<Pair<Int?, Int?>>(1 to 1, null to null, 120 to 0, 0 to 80), files.map { it.added to it.removed })
    }

    @Test fun aCutSectionWithoutTrustworthyStatCountsShowsNoCounts() {
        val stat = " scaled.kt | 100 +++--\n 1 file changed, 100 insertions(+), 0 deletions(-)"
        val full = buildString {
            append("diff --git a/scaled.kt b/scaled.kt\n--- a/scaled.kt\n+++ b/scaled.kt\n@@ -1 +1,5000 @@\n-one\n+two\n+")
            append("x".repeat(5_000))
        }

        val files = splitRollbackDiff(stat, full.take(4_000))

        assertEquals(listOf("-one", "+two"), files.single().lines.map { it.text })
        assertNull(files.single().added)
        assertNull(files.single().removed)
    }

    @Test fun compactStatRenameBracesKeepTheirDestination() {
        val files = splitRollbackDiff(
            " dir/{old.txt => new.txt} | 0\n 1 file changed, 0 insertions(+), 0 deletions(-)",
            "diff --git a/dir/old.txt b/dir/new.txt\nsimilarity index 100%\nrename from dir/old.txt\nrename to dir/new.txt",
        )

        assertEquals("dir/new.txt", files.single().path)
        assertEquals(RollbackChangeKind.RENAMED, files.single().kind)
    }
}
