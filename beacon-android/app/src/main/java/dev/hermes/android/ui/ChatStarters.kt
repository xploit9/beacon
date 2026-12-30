package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeSkill
import org.json.JSONObject

internal enum class StarterKind { LearnedSkill, Skill, Command, LastChat }

/** One chip in an empty chat: what it reads, and the words a tap puts in the composer. It never sends. The last chat has no words: a tap opens [chat]. */
internal data class ChatStarter(val id: String, val label: String, val fill: String, val kind: StarterKind, val chat: JSONObject? = null)

internal const val RecentLearnedSkillLimit = 3
internal const val StarterSkillLimit = 2
internal const val StarterCommandLimit = 3
private val starterSlugInvalid = Regex("[^\\p{L}\\p{N}_-]")
private val starterSlugHyphens = Regex("-{2,}")
private val starterUsefulCommands = listOf("learn", "plan", "review", "refine", "btw", "goal", "background", "compress")

/** Hermes' own `/command` slug for a skill (agent/skill_commands.py: slugify_skill_name). */
internal fun skillCommandSlug(name: String): String =
    starterSlugInvalid.replace(name.lowercase().replace(' ', '-').replace('_', '-'), "").let { starterSlugHyphens.replace(it, "-") }.trim('-')

internal fun skillCommand(name: String): String = "/" + skillCommandSlug(name)

/** Up to [limit] skills Hermes made or changed in the recent window, newest first. */
internal fun recentLearnedSkillStarters(skills: List<NativeSkill>, now: Long, limit: Int = RecentLearnedSkillLimit): List<ChatStarter> =
    justLearnedSkills(skills, now).filter { it.enabled }.take(limit).map { skill ->
        ChatStarter("learned-skill:" + skill.name, skillDisplayName(skill.name), skillCommand(skill.name), StarterKind.LearnedSkill)
    }

/** The newest chat the profile has in its own list, by its name (blank when it has none); archived, local-only, empty ones and the open chat stay out. */
internal fun lastChatStarter(sessions: List<JSONObject>, profile: String, openSessionId: String = ""): ChatStarter? {
    val row = sessions.filter { row ->
        val id = sessionRowId(row)
        id.isNotBlank() && id != openSessionId && !row.optBoolean("_local_deleted") && !row.optBoolean("archived") &&
            (row.opt("message_count") as? Number)?.toInt() != 0 &&
            (row.string("profile").isBlank() || row.string("profile") == profile)
    }.maxByOrNull(::rowActivityMillis) ?: return null
    return ChatStarter("last-chat:" + sessionRowId(row), row.string("title").trim(), "", StarterKind.LastChat, row)
}

/**
 * The profile's own starter chips: newly learned skills first (up to three), then other enabled skills, useful
 * commands and the last chat. Nothing comes from another profile, and no chip sends on its own.
 */
internal fun chatStarterChips(
    skills: List<NativeSkill>, commands: List<JSONObject>, sessions: List<JSONObject>, profile: String, now: Long, openSessionId: String = "",
): List<ChatStarter> {
    val chips = LinkedHashMap<String, ChatStarter>()
    fun add(starter: ChatStarter) { if (starter.fill.isNotBlank()) chips.putIfAbsent(starter.fill, starter) }
    recentLearnedSkillStarters(skills, now).forEach(::add)
    skills.filter { it.enabled }.sortedWith(compareByDescending<NativeSkill> { it.usage.uses }.thenBy { it.name })
        .map { ChatStarter("skill:" + it.name, skillDisplayName(it.name), skillCommand(it.name), StarterKind.Skill) }
        .filter { it.fill !in chips }.take(StarterSkillLimit).forEach(::add)
    val visible = mobileSlashCommands(commands)
    val byName = visible.associateBy { it.string("name").removePrefix("/").lowercase() }
    val ordered = (starterUsefulCommands.mapNotNull(byName::get) + visible.sortedBy { it.string("name") })
        .distinctBy { it.string("name").lowercase() }
    ordered.map { command ->
        val name = command.string("name").removePrefix("/").trim()
        ChatStarter("command:" + name.lowercase(), "/" + name, "/" + name + " ", StarterKind.Command)
    }.filter { it.fill !in chips }.take(StarterCommandLimit).forEach(::add)
    return chips.values + listOfNotNull(lastChatStarter(sessions, profile, openSessionId))
}

/** What a tap on a chip leaves in the box: its command before his own words, in place of a chip's command already there. */
internal fun starterDraft(fill: String, box: String, chips: List<ChatStarter>): String {
    val first = box.trimStart().takeWhile { !it.isWhitespace() }
    val own = if (chips.any { it.fill.trim() == first }) box.trimStart().drop(first.length).trimStart() else box
    return if (own.isBlank()) fill else fill.trimEnd() + " " + own
}

/** Places the empty page's header first and only the fully fitting starter rows in the height left above it. */
@Composable
internal fun FittedStarterPage(maxHeight: Dp, header: @Composable () -> Unit, starters: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val viewport = with(LocalDensity.current) { maxHeight.roundToPx() }
    Layout(
        contents = listOf(header, starters),
        modifier = modifier,
    ) { (headerSlot, starterSlot), constraints ->
        val headerPlaceables = headerSlot.map {
            it.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        }
        val headerHeight = headerPlaceables.sumOf { it.height }
        val room = (viewport - headerHeight).coerceAtLeast(0)
        val starterPlaceables = if (room > 0) starterSlot.map {
            it.measure(constraints.copy(minHeight = 0, maxHeight = room))
        } else emptyList()
        layout(constraints.maxWidth, headerHeight + starterPlaceables.sumOf { it.height }) {
            var y = 0
            headerPlaceables.forEach { it.placeRelative(0, y); y += it.height }
            starterPlaceables.forEach { it.placeRelative(0, y); y += it.height }
        }
    }
}

/** Starter chips under an empty chat's heading. A tap puts the words in the composer and leaves the draft there; the last chat opens. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatStarterChips(vm: BeaconViewModel, modifier: Modifier = Modifier, openSessionId: String = "", privateChat: Boolean = false) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val skillState by vm.phoneSettings.skills.collectAsStateWithLifecycle()
    LaunchedEffect(ui.origin, ui.owner, ui.profile) { vm.phoneSettings.loadSkills(force = false) }
    val catalog = data["slash:catalog"]
    val chips = remember(skillState.skills, catalog, ui.sessions, ui.profile, openSessionId, privateChat) {
        chatStarterChips(skillState.skills, offeredCommands(catalog?.rows("commands").orEmpty(), privateChat), vm.withoutPrivateChats(ui.sessions), ui.profile, System.currentTimeMillis(), openSessionId)
    }
    if (chips.isEmpty()) return
    FlowRow(
        modifier.fillMaxWidth().testTag("chat-starters"),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        chips.forEach { chip ->
            Row(
                Modifier.testTag("starter-chip:" + chip.id).background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(50))
                    .clickable(role = Role.Button) {
                        if (chip.chat != null) vm.openConversation(chip.chat)
                        else starterDraft(chip.fill, vm.composerBase(), chips).let { vm.composer(TextFieldValue(it, TextRange(it.length)), fromEditor = true) }
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                // The mark a learned skill wears on the Skills page.
                if (chip.kind == StarterKind.LearnedSkill) Icon(HermesGlyphs.originGlyph(HermesGlyphs.SkillOrigin.Learned),
                    uiText(skillOriginLabel(HermesGlyphs.SkillOrigin.Learned)), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    if (chip.chat != null && vm.isAssistantChat(sessionRowId(chip.chat))) LocalAssistantName.current else chatTitleText(chip.label).ifBlank { uiText("Untitled chat") },
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
