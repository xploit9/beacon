package dev.hermes.android.ui

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

internal const val ROLLBACK_DIFF_LIMIT = 4_000
private val statRenameBraces = Regex("""^(.*)\{([^{}]*?)\s+=>\s+([^{}]*?)\}(.*)$""")

internal enum class RollbackChangeKind { MODIFIED, NEW, DELETED, RENAMED }

internal data class RollbackFileChange(
    val path: String,
    val added: Int?,
    val removed: Int?,
    val kind: RollbackChangeKind,
    val binary: Boolean,
    val lines: List<InlineDiffLine>,
)

private data class RollbackStatFile(
    val path: String,
    val added: Int?,
    val removed: Int?,
    val renamed: Boolean,
    val binary: Boolean,
)

private data class RollbackSection(
    val raw: String,
    val path: String?,
    val kind: RollbackChangeKind,
    val binary: Boolean,
)

/** One Hermes rollback answer: the stat lists every file, the diff supplies its headers and changed lines. */
internal fun splitRollbackDiff(stat: String, diff: String): List<RollbackFileChange> {
    val statFiles = rollbackStat(stat)
    val shortened = diff.length >= ROLLBACK_DIFF_LIMIT
    val usable = if (shortened && diff.isNotEmpty() && !diff.endsWith('\n')) {
        val end = diff.lastIndexOf('\n')
        if (end < 0) "" else diff.substring(0, end + 1)
    } else diff
    val sections = rollbackSections(usable)
    val used = BooleanArray(sections.size)

    fun matching(index: Int, path: String?): RollbackSection? {
        val exact = sections.indices.firstOrNull { !used[it] && path != null && sections[it].path == path } ?: -1
        val sequential = if (exact < 0 && index < sections.size && !used[index]) index else exact
        return sequential.takeIf { it >= 0 }?.also { used[it] = true }?.let { sections[it] }
    }

    val out = ArrayList<RollbackFileChange>(statFiles.size + sections.size)
    statFiles.forEachIndexed { index, file ->
        val section = matching(index, file.path)
        val parsed = section?.let { parseInlineDiff(it.raw) }.orEmpty()
        val binary = file.binary || section?.binary == true
        val truncated = shortened && section === sections.lastOrNull()
        val counts = if (!binary && section != null && !truncated) {
            parsed.count { it.kind == InlineDiffKind.ADD } to parsed.count { it.kind == InlineDiffKind.REMOVE }
        } else {
            file.added to file.removed
        }
        val kind = when {
            section?.kind == RollbackChangeKind.NEW -> RollbackChangeKind.NEW
            section?.kind == RollbackChangeKind.DELETED -> RollbackChangeKind.DELETED
            section?.kind == RollbackChangeKind.RENAMED || file.renamed -> RollbackChangeKind.RENAMED
            else -> RollbackChangeKind.MODIFIED
        }
        // Git shortens a long path in its list, never in the file's own header.
        out += RollbackFileChange(section?.path?.takeIf(String::isNotBlank) ?: file.path, counts.first, counts.second, kind, binary, if (binary) emptyList() else parsed)
    }
    sections.forEachIndexed { index, section ->
        if (used[index]) return@forEachIndexed
        val parsed = parseInlineDiff(section.raw)
        val binary = section.binary
        val truncated = shortened && section === sections.lastOrNull()
        val counts = if (binary || truncated) null to null else parsed.count { it.kind == InlineDiffKind.ADD } to parsed.count { it.kind == InlineDiffKind.REMOVE }
        out += RollbackFileChange(section.path.orEmpty(), counts.first, counts.second, section.kind, binary, if (binary) emptyList() else parsed)
    }
    if (out.isEmpty() && diff.isNotBlank() && stat.isBlank()) {
        val parsed = parseInlineDiff(usable)
        val counts: Pair<Int?, Int?> = if (shortened) null to null else parsed.count { it.kind == InlineDiffKind.ADD } to parsed.count { it.kind == InlineDiffKind.REMOVE }
        out += RollbackFileChange("", counts.first, counts.second,
            RollbackChangeKind.MODIFIED, false, parsed)
    }
    return out
}

private fun rollbackStat(stat: String): List<RollbackStatFile> = stat.lineSequence().mapNotNull { raw ->
    val line = raw.trimStart()
    val divider = line.lastIndexOf(" | ")
    if (divider <= 0) return@mapNotNull null
    val pathText = line.substring(0, divider).trim()
    val graph = line.substring(divider + 3).trim()
    if (pathText.isBlank() || graph.isBlank()) return@mapNotNull null
    val (path, renamed) = statPath(pathText)
    if (path.isBlank()) return@mapNotNull null
    if (graph.startsWith("Bin ")) return@mapNotNull RollbackStatFile(path, null, null, renamed, true)
    val total = graph.takeWhile(Char::isDigit).toIntOrNull() ?: return@mapNotNull null
    val marks = graph.dropWhile(Char::isDigit).trim()
    val plus = marks.count { it == '+' }
    val minus = marks.count { it == '-' }
    val symbols = plus + minus
    val counts: Pair<Int?, Int?> = when {
        total == 0 -> 0 to 0
        plus == 0 && minus == 0 -> null to null
        plus == 0 -> 0 to total
        minus == 0 -> total to 0
        symbols == total -> plus to minus
        else -> null to null
    }
    RollbackStatFile(path, counts.first, counts.second, renamed, false)
}.toList()

private fun statPath(raw: String): Pair<String, Boolean> {
    val decoded = decodeGitPath(raw)
    val braced = statRenameBraces.matchEntire(decoded)
    if (braced != null) return (braced.groupValues[1] + braced.groupValues[3] + braced.groupValues[4]).trim() to true
    val arrow = decoded.lastIndexOf(" => ")
    return if (arrow >= 0) decoded.substring(arrow + 4).trim() to true else decoded.trim() to false
}

private fun rollbackSections(diff: String): List<RollbackSection> {
    if (diff.isBlank()) return emptyList()
    val chunks = ArrayList<StringBuilder>()
    var current: StringBuilder? = null
    diff.lineSequence().forEach { line ->
        if (line.startsWith("diff --git ")) {
            current = StringBuilder().also { chunks += it }
        } else if (current == null && line.isNotBlank()) {
            current = StringBuilder().also { chunks += it }
        }
        current?.append(line)?.append('\n')
    }
    return chunks.mapNotNull { chunk ->
        val raw = chunk.toString()
        val lines = raw.lineSequence().toList()
        var path: String? = null
        var kind: RollbackChangeKind? = null
        var renamed = false
        var binary = false
        var inHunk = false
        for (line in lines) {
            if (line.startsWith("@@")) {
                inHunk = true
                continue
            }
            if (inHunk) continue
            when {
                line.startsWith("new file mode ") -> kind = RollbackChangeKind.NEW
                line.startsWith("deleted file mode ") -> kind = RollbackChangeKind.DELETED
                line.startsWith("rename from ") -> renamed = true
                line.startsWith("rename to ") -> {
                    renamed = true
                    path = gitHeaderPath(line.removePrefix("rename to "), null)
                }
                line.startsWith("+++ ") -> gitHeaderPath(line.removePrefix("+++ "), 'b')?.let { path = it }
                line.startsWith("--- ") && path == null -> gitHeaderPath(line.removePrefix("--- "), 'a')?.let { path = it }
                line.startsWith("Binary files ") -> {
                    binary = true
                    path = binaryPath(line) ?: path
                }
                line == "GIT binary patch" -> binary = true
            }
        }
        val resolved = when {
            renamed -> RollbackChangeKind.RENAMED
            kind != null -> kind!!
            else -> RollbackChangeKind.MODIFIED
        }
        RollbackSection(raw, path, resolved, binary)
    }
}

private fun binaryPath(line: String): String? {
    val target = line.substringAfterLast(" and ").substringBeforeLast(" differ")
    return gitHeaderPath(target, 'b')
}

private fun gitHeaderPath(raw: String, prefix: Char?): String? {
    val cleaned = raw.trimEnd('\t').trim()
    if (cleaned == "/dev/null") return null
    val decoded = decodeGitPath(cleaned)
    val expected = prefix?.let { "$it/" }
    return (if (expected != null && decoded.startsWith(expected)) decoded.removePrefix(expected) else decoded).ifBlank { null }
}

/** Git C-quotes spaces and non-ASCII bytes in --stat and diff headers. */
private fun decodeGitPath(raw: String): String {
    val text = raw.trim()
    if (text.length < 2 || !text.startsWith('"') || !text.endsWith('"')) return text
    val bytes = ByteArrayOutputStream()
    var index = 1
    while (index < text.length - 1) {
        val char = text[index]
        if (char != '\\') {
            val next = if (Character.isHighSurrogate(char) && index + 1 < text.length - 1) text.codePointAt(index) else char.code
            bytes.write(String(Character.toChars(next)).toByteArray(StandardCharsets.UTF_8))
            index += if (Character.isHighSurrogate(char)) 2 else 1
            continue
        }
        index++
        if (index >= text.length - 1) break
        val escaped = text[index]
        val byte = if (escaped in '0'..'7') {
            var end = index
            while (end < text.length - 1 && end < index + 3 && text[end] in '0'..'7') end++
            Integer.parseInt(text.substring(index, end), 8).also { index = end }
        } else {
            index++
            when (escaped) {
                'n' -> '\n'.code
                'r' -> '\r'.code
                't' -> '\t'.code
                'b' -> '\b'.code
                'f' -> 12
                'v' -> 11
                else -> escaped.code
            }
        }
        bytes.write(byte)
    }
    return String(bytes.toByteArray(), StandardCharsets.UTF_8)
}
