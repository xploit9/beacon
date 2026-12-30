package dev.hermes.android.agentphone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize

/**
 * The screen the agent phone's plugin sent for an accessibility service (R2 #298): the labelled elements of the tree the agent
 * already reads, already masked by the plugin exactly as the agent sees them. The live view draws the phone's picture as one image;
 * these turn it into nodes an accessibility service can swipe through, so TalkBack reads "Place order, button" and its double-tap
 * taps that element.
 *
 * [bounds] are the element's pixels in the screen the plugin measured ([ViewUi.elementSize]), left, top, right, bottom.
 */
internal data class PhoneElement(val label: String, val role: String, val bounds: List<Int>)

/** One element as a node: where it sits on the drawn picture, in view pixels, and where its centre is on the phone (0-1 fractions). */
internal data class ElementNode(
    val label: String,
    val role: Role?,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val x: Double,
    val y: Double,
)

/** The role an accessibility service names for one of the plugin's role words (its tree's class); null reads as a plain node. */
internal fun elementRole(word: String): Role? = when (word) {
    "button" -> Role.Button
    "checkbox" -> Role.Checkbox
    "switch" -> Role.Switch
    "radio" -> Role.RadioButton
    "dropdown" -> Role.DropdownList
    else -> null
}

/**
 * Where each element sits on the picture as it is drawn, and the fraction of the phone a tap on its centre is: the same fraction a
 * control-mode tap of the owner's finger sends, so a double-tap goes through the same `touch` message and every check that follows it.
 * An element with no area, no label or no place inside the picture is dropped: a node nobody can find is worse than none.
 */
internal fun placeElements(elements: List<PhoneElement>, screen: IntSize, fit: Fit): List<ElementNode> {
    if (screen.width <= 0 || screen.height <= 0 || fit.empty) return emptyList()
    val out = ArrayList<ElementNode>(elements.size)
    for (element in elements) {
        val label = element.label.trim()
        if (label.isEmpty() || element.bounds.size != 4) continue
        val (l, t, r, b) = element.bounds
        if (r <= l || b <= t) continue
        val left = fit.left + Math.round(l.toDouble() * fit.width / screen.width).toInt()
        val top = fit.top + Math.round(t.toDouble() * fit.height / screen.height).toInt()
        val right = fit.left + Math.round(r.toDouble() * fit.width / screen.width).toInt()
        val bottom = fit.top + Math.round(b.toDouble() * fit.height / screen.height).toInt()
        val width = right - left
        val height = bottom - top
        if (width <= 0 || height <= 0) continue
        val centreX = ((l.toDouble() + r) / 2 / screen.width).coerceIn(0.0, 1.0)
        val centreY = ((t.toDouble() + b) / 2 / screen.height).coerceIn(0.0, 1.0)
        out.add(ElementNode(label, elementRole(element.role), left, top, width, height, centreX, centreY))
    }
    return out
}

/** The tap a double-tap on a node sends: down and up in one `touch` message, on the node's centre — a control-mode tap. */
internal fun tapOf(node: ElementNode): List<TouchPoint> = listOf(
    TouchPoint(0, node.x, node.y, "down"),
    TouchPoint(0, node.x, node.y, "up"),
)

/**
 * The elements as nodes over the picture. Each one is a transparent, sized node where the element is drawn — nothing of it is painted,
 * and it takes no finger: the picture's own pointer input still gets the owner's touches, so a finger on the screen behaves exactly as
 * before. An accessibility service reads the label and its role, and its click action sends [tapOf] through the same `touch` path a
 * control-mode tap takes: the plugin's own checks follow it. Only while the owner holds control and the phone takes input.
 */
@Composable
internal fun ScreenElements(
    elements: List<PhoneElement>,
    screen: IntSize,
    frame: ShownFrame?,
    enabled: Boolean,
    onTap: (ElementNode) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (frame == null || elements.isEmpty() || screen.width <= 0 || screen.height <= 0) return
    var area by remember { mutableStateOf(IntSize.Zero) }
    val nodes = remember(elements, screen, frame.width, frame.height, area) {
        placeElements(elements, screen, fitFrame(area.width, area.height, frame.width, frame.height))
    }
    Layout(
        content = {
            for (node in nodes) {
                Box(
                    Modifier.semantics {
                        contentDescription = node.label
                        node.role?.let { role = it }
                        if (enabled) onClick(label = node.label) { onTap(node); true } else disabled()
                    },
                )
            }
        },
        modifier = modifier.fillMaxSize().onSizeChanged { area = it },
    ) { measurables, constraints ->
        layout(constraints.maxWidth, constraints.maxHeight) {
            measurables.forEachIndexed { i, measurable ->
                val node = nodes[i]
                measurable.measure(Constraints.fixed(node.width, node.height)).place(node.left, node.top)
            }
        }
    }
}
