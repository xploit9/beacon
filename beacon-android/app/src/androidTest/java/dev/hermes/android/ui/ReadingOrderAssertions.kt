package dev.hermes.android.ui

import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry

internal fun ComposeTestRule.assertReadingStops(page: String) {
    val problems = readingStopProblems(page)
    check(problems.isEmpty()) { problems.joinToString("\n", prefix = "Reading stops with readable children:\n") }
}

/** The words a screen reader comes to one after the other, from the control named [first] on the page that holds [tag]. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun ComposeTestRule.spokenFrom(tag: String, first: String): List<String> {
    // Compose works out a reading order only for a running screen reader, which a test phone has not.
    val page = checkNotNull(onNodeWithTag(tag).fetchSemanticsNode().root)
    runOnUiThread { page.forceAccessibilityForTesting(true) }
    fun nodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(node)
        for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(nodes(it)) }
    }
    fun words(node: AccessibilityNodeInfo) = nodes(node).mapNotNull { it.contentDescription ?: it.text }.map { it.toString() }.firstOrNull(String::isNotBlank)
    val root = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow)
    val start = nodes(root).first { it.isClickable && words(it) == first }
    return generateSequence(start) { it.traversalBefore }.take(100).mapNotNull(::words).toList()
}

internal fun ComposeTestRule.readingStopProblems(page: String): List<String> {
    val roots = onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes()
    val problems = mutableListOf<String>()
    runOnUiThread {
        fun walk(node: SemanticsNode, parentTag: String, merged: Boolean): Boolean {
            val config = node.config
            if (node.boundsInRoot.isEmpty) return false
            val tag = config.getOrNull(SemanticsProperties.TestTag) ?: parentTag
            if (SemanticsProperties.HideFromAccessibility in config) {
                // TalkBack 16 stops silently at a list's row that holds hidden words outside a control: such words are cleared instead.
                if (!merged && SemanticsProperties.Text in config) problems += "$page / $tag: hidden words outside a control"
                return false
            }
            val merges = config.isMergingSemanticsOfDescendants
            val words = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                listOfNotNull(config.getOrNull(SemanticsProperties.StateDescription),
                    config.getOrNull(SemanticsActions.OnClick)?.label, config.getOrNull(SemanticsActions.OnLongClick)?.label) +
                config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
            val enabled = SemanticsProperties.Disabled !in config
            val acts = enabled && (SemanticsActions.OnClick in config || SemanticsActions.OnLongClick in config || SemanticsActions.CustomActions in config)
            val speaks = acts || words.any(String::isNotBlank) || SemanticsProperties.EditableText in config
            var children = false
            if (!config.isClearingSemantics) for (child in node.children) {
                if (SemanticsProperties.LinkTestMarker !in child.config && walk(child, tag, merged || merges)) children = true
            }
            // Compose represents inline links as test-only children of Text.
            val ownsSpeech = acts || SemanticsProperties.ContentDescription in config || SemanticsProperties.StateDescription in config
            if (enabled && speaks && children && !merges && (!merged || ownsSpeech))
                problems += "$page / $tag: ${words.joinToString().ifBlank { "unlabelled action" }}"
            return speaks || children || merges
        }
        roots.forEach { walk(it, "(no tag)", false) }
    }
    return problems
}
