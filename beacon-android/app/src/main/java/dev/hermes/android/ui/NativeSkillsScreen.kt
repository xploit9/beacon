@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.hermesStampMillis
import dev.hermes.android.data.NativeCurator
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillContent
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.data.WaitingMemoryReview
import dev.hermes.android.data.waitingChangeDetail
import kotlinx.coroutines.delay

data class NativeSkillsState(
    val profile: String = "", val skills: List<NativeSkill> = emptyList(), val search: String = "",
    val selected: NativeSkill? = null, val content: NativeSkillContent? = null,
    val draft: String = "", val editing: Boolean = false, val loading: Boolean = false,
    val saving: Boolean = false, val error: String? = null, val notice: String? = null,
    /** The skill whose switch is being saved: it changes at once, and only the switches wait for it. */
    val toggling: String? = null,
    /** Row 549: the hub skill Hermes is removing now, by its list name; null when none. */
    val removing: String? = null,
    /** Row 549: Hermes' refusal of the last removal, keyed to its skill's list name, shown under that skill's Remove row. */
    val removeError: Pair<String, String>? = null,
    /** 375: the skills whose unseen dot this phone has already spent, from its own cache, so a restart does not say "new" again. */
    val seen: Set<String> = emptySet(),
    /** Another page opened the selected skill: Back goes there, not to the list. */
    val alone: Boolean = false,
)

/** The state with one skill switched on or off right away, before Hermes confirms; the open skill follows. Calling it again with the old value is the rollback. */
internal fun NativeSkillsState.withSkillEnabled(name: String, enabled: Boolean): NativeSkillsState =
    copy(skills = skills.map { if (it.name == name) it.copy(enabled = enabled) else it }, selected = selected?.let { if (it.name == name) it.copy(enabled = enabled) else it })

/** Words that read as letters keep their capitals ("Autonomous AI Agents", "MCP Servers"). */
private val SkillNameAcronyms = setOf("ai", "api", "mcp", "pdf", "url", "sql", "ui", "ux", "llm", "csv", "json", "html", "css", "ocr", "tts", "seo", "sms", "id")
/** "apple-notes" reads "Apple Notes": skills are stored under slugs, people read names. */
internal fun skillDisplayName(name: String): String =
    name.split('-', '_').filter(String::isNotBlank).joinToString(" ") { word ->
        if (word.lowercase() in SkillNameAcronyms) word.uppercase() else word.replaceFirstChar(Char::titlecase)
    }.ifBlank { name }

/** The filter ids are "all", "on" (enabled) and "setup" (needs setup); a search matches the name as stored, as shown, the description and the category. */
internal fun skillMatches(skill: NativeSkill, filter: String, search: String): Boolean =
    (filter == "all" || filter == "on" && skillOn(skill) || filter == "setup" && skillNeedsSetup(skill)) &&
        (search.isBlank() || "${skill.name} ${skillDisplayName(skill.name)} ${skill.description} ${skill.category}".contains(search.trim(), ignoreCase = true))

/** What TalkBack reads for a skill's origin mark (idea 373). A bundled or unknown origin draws no mark, so it has no word here. */
internal fun skillOriginLabel(origin: HermesGlyphs.SkillOrigin): String = when (origin) {
    HermesGlyphs.SkillOrigin.Learned -> "Learned by Hermes"
    HermesGlyphs.SkillOrigin.Installed -> "Installed"
    HermesGlyphs.SkillOrigin.Linked -> "Linked"
}

/** The start of the plugin's note for a skill this host's platform cannot run (a macOS-only skill on Windows); Hermes writes the note in English. */
internal const val HostPlatformMismatch = "Host platform does not match"

/** A skill this computer cannot run: it is marked "Not available" and its switch stays off, instead of asking for a setup step. */
internal fun skillUnavailableHere(skill: NativeSkill): Boolean = skill.requirements.any { it.startsWith(HostPlatformMismatch) }

/** On, and able to run here: more skills can't be enabled than are installed. */
internal fun skillOn(skill: NativeSkill): Boolean = skill.enabled && !skillUnavailableHere(skill)

/** A skill with a setup step still open that this computer can take (a missing key, a missing app); one it cannot run is not counted here. */
internal fun skillNeedsSetup(skill: NativeSkill): Boolean = skill.requirements.isNotEmpty() && !skillUnavailableHere(skill)

/** The section that holds every skill this computer cannot run (idea 80), after the categories; no skill has this category. */
internal const val UnavailableSkillsSection = "\u0000unavailable"

/**
 * The skills as sections: enabled first, then by name. With two or more categories each category is a section (the key is the
 * category, blank for "Other"); with one the list is a single section whose key is null. Skills this computer cannot run
 * (a macOS-only skill on Windows) never make a category of their own: they fold into one [UnavailableSkillsSection] at the end.
 */
internal fun skillSections(skills: List<NativeSkill>): List<Pair<String?, List<NativeSkill>>> {
    val (runnable, unavailable) = skills.partition { !skillUnavailableHere(it) }
    val ordered = runnable.sortedWith(compareByDescending<NativeSkill> { it.enabled }.thenBy { it.name.lowercase() })
    val byCategory = ordered.groupBy { it.category.trim().lowercase() }
    val sections = if (byCategory.isEmpty()) emptyList()
    else if (byCategory.size <= 1) listOf(null to ordered)
    else byCategory.entries.sortedWith(compareBy({ it.key.isBlank() }, { it.key })).map { it.key to it.value }
    if (unavailable.isEmpty()) return sections
    return sections + (UnavailableSkillsSection to unavailable.sortedBy { it.name.lowercase() })
}

// --- Idea 375: what Hermes made or changed lately ---

/** The window the strip reads Hermes' own timestamps over. */
internal const val JustLearnedDays = 14
/** A "new here" dot has done its job once the strip has been on screen this long. */
internal const val JustLearnedDotMs = 1_500L
/** The strip is a glance, not the list: the newest few; the page below it holds every skill. */
internal const val JustLearnedMax = 6

/**
 * The skills Hermes made or patched in the last [days], newest first (idea 375). Only the record's own stamps decide: a skill
 * with no record, a record with no date, or one older than the window stays in the list below and out of the strip.
 */
internal fun justLearnedSkills(skills: List<NativeSkill>, now: Long, days: Int = JustLearnedDays): List<NativeSkill> {
    if (now <= 0) return emptyList()
    val since = now - days * 24L * 60L * 60L * 1_000L
    return skills.mapNotNull { skill ->
        val made = skill.usage.createdBy.lowercase() in setOf("agent", "learn")
        val patchedAt = hermesStampMillis(skill.usage.lastPatchedAt)
        skill.takeIf { (made && skill.usage.newestAt >= since) || patchedAt >= since }
    }.sortedByDescending { it.usage.newestAt }.take(JustLearnedMax)
}

/**
 * Which of the strip's cards still wear their unseen dot: the ones whose mark this phone has not spent yet. The marks are
 * [NativeSkillsState.seen], read from the same screens cache the notes' digests live in, so the dot means "new" across a
 * restart as well as across a trip to another page.
 */
internal fun unseenLearned(learned: List<NativeSkill>, seen: Set<String>): Set<String> =
    learned.map { it.name }.filterNot { it in seen }.toSet()

/**
 * 375: the paragraph of [content] that holds what Hermes changed, or blank when the text is not in the skill any more. [changed]
 * is what the patch added, clipped, so the longest of its lines is looked for and the whole paragraph around it is shown. A line
 * that stands twice says nothing about which place changed.
 */
internal fun changedPassage(content: String, changed: String): String {
    val needle = changed.lineSequence().map(String::trim).maxByOrNull(String::length).orEmpty()
    if (needle.length < 4) return ""
    val lines = content.lines()
    val hit = lines.indices.singleOrNull { needle in lines[it] } ?: return ""
    var from = hit; while (from > 0 && lines[from - 1].isNotBlank()) from--
    var to = hit; while (to < lines.lastIndex && lines[to + 1].isNotBlank()) to++
    return lines.subList(from, to + 1).joinToString("\n")
}

/** 376: Pin is Hermes' own curator record, and only a skill it made may be pinned (hermes_cli/curator.py:229). */
internal fun skillCanPin(skill: NativeSkill): Boolean = skill.provenance.trim().lowercase() == "agent"

/** Row 549: only a hub-installed skill can be removed from its own page; bundled, external and Hermes-made skills cannot. */
internal fun skillCanRemove(skill: NativeSkill): Boolean = skill.provenance.trim().lowercase() == "hub"

/** Row 549: one skill's two names, its hub identifier and Hermes' list name/display name. */
internal fun sameSkillRemoval(a: String, b: String): Boolean =
    a.trim().equals(b.trim(), ignoreCase = true) ||
        skillDisplayName(a.trim()).equals(b.trim(), ignoreCase = true) ||
        skillDisplayName(b.trim()).equals(a.trim(), ignoreCase = true)

/** 376: the figures Hermes already counts, or absent where it counted nothing. */
internal data class SkillFigures(val uses: Int, val updatedAt: Long, val maker: String)

internal fun skillFigures(skill: NativeSkill): SkillFigures =
    SkillFigures(skill.usage.uses, skill.usage.newestAt, skillMaker(skill.usage.createdBy))

/** What the record's own `created_by` lets the page claim; an unmarked or unknown record claims nothing. */
internal fun skillMaker(createdBy: String): String = when (createdBy.trim().lowercase()) {
    "agent", "learn" -> "Made by Hermes"
    "installed", "hub" -> "Installed"
    else -> ""
}

/** Hermes' lifecycle word (tools/skill_usage.py:35); `active` is the ordinary case and draws no pill. */
internal fun skillStateLabel(state: String): String? = when (state.trim().lowercase()) {
    "stale" -> "Stale"
    "archived" -> "Archived"
    else -> null
}

/**
 * 377: what the Next run row says, in Beacon's own words rather than the phone's language (the same three cases Hermes'
 * schedule has): a moment still ahead reads "In 5 h", one already past reads "Due" because the curator also waits for idle
 * time before it runs (agent/curator.py:168-178), and a curator Hermes has turned off promises no run at all.
 */
internal fun nextRunKey(now: Long, next: Long, enabled: Boolean): String = when {
    !enabled -> "Off"
    now <= 0L || next <= 0L -> "Not set"
    next <= now -> "Due"
    else -> "In {0}"
}

/** The magnitude of a future moment in the one unit that needs no second number: 5 h, 20 min, 3 d. */
internal fun nextRunCount(now: Long, next: Long): Long = relativeAhead(now, next).count

/** The Next run row: "Due", "Off", or the wait Hermes' own interval leaves. */
@Composable internal fun nextRunText(now: Long, next: Long, enabled: Boolean): String =
    when (val key = nextRunKey(now, next, enabled)) {
        "In {0}" -> uiText(key).replace("{0}", uiText(agoFigure(relativeAhead(now, next)))
            .replace("{0}", nextRunCount(now, next).toString()))
        else -> uiText(key)
    }

/** Body only: the shared shell owns the toolbar, Back handling, and system insets. */
@Composable fun NativeSkillsScreen(
    state: NativeSkillsState, onSearch: (String) -> Unit, onOpen: (NativeSkill) -> Unit,
    onBack: () -> Unit, onToggle: (NativeSkill, Boolean) -> Unit,
    onEdit: (Boolean) -> Unit, onDraft: (String) -> Unit, onSave: () -> Unit,
    onRetry: () -> Unit, renderInstructions: @Composable (String) -> Unit = { SelectionContainer { Text(it) } }, readOnly: Boolean = false,
    hasSavedContent: (NativeSkill) -> Boolean = { false },
    /** 372: the writes Hermes is holding for this profile, the decisions taken on this visit, and what Hermes said it did. */
    waiting: List<WaitingChange> = emptyList(), decided: Map<String, Boolean> = emptyMap(), answers: Map<String, String> = emptyMap(),
    onDecide: (WaitingChange, Boolean) -> Unit = { _, _ -> },
    /** 375: the unseen dots this phone is spending now, and the strip's own report of them. */
    onSkillSeen: (List<String>) -> Unit = {},
    /** 377: Hermes' own tidy-up report, and its two controls; null until the page has read it. */
    curator: NativeCurator? = null, curatorBusy: Boolean = false, onCuratorRun: () -> Unit = {}, onCuratorPause: (Boolean) -> Unit = { _ -> },
    /** 377: the report could not be read and none is kept: the card says so, and a tap reads again. */
    curatorFailed: Boolean = false, onCuratorRetry: () -> Unit = {},
    /** 376: the two switches that are Hermes' own flags, not Beacon's. */
    onPin: (NativeSkill, Boolean) -> Unit = { _, _ -> }, onLock: (NativeSkill, Boolean) -> Unit = { _, _ -> },
    hub: @Composable () -> Unit = {},
    /** 372: Hermes' reason for each waiting change it would not apply or discard. */
    refused: Map<String, String> = emptyMap(),
    waitingLoading: Boolean = false,
    running: Set<String> = emptySet(),
    /** Row 549: removes a hub-installed skill from its own page. */
    onRemove: (NativeSkill) -> Unit = {},
    /** Row 549: the skill the catalogue is removing now, by Hermes' list name; null when none. */
    otherRemoving: String? = null,
) {
    // Read-only (saved copy, Hermes not reached): every control waits like it does for a save, with no progress bar.
    val working = state.loading || state.saving
    // A background read is not a save: the switches and rows it refreshes stay usable under the thin bar.
    val busy = state.saving || readOnly
    val enableLabel = uiText("Enable")
    var filter by rememberSaveable(state.profile) { mutableStateOf("all") }
    val selected = state.selected
    // Idea 375: worked out once per list, not on every frame of the page.
    val learned = remember(state.skills) { justLearnedSkills(state.skills, System.currentTimeMillis()) }
    val unseen = remember(learned, state.seen) { unseenLearned(learned, state.seen) }
    // 328: a skill Hermes writes while the page is up, or since the saved copy it opened with, gets the learned moment.
    val arrivals = remember(state.profile) { Arrivals() }.also { it.see(state.skills.map(NativeSkill::name)) }
    // 377: Hermes' own record of what it marked stale is the skills it already sent, not a field its report never carried.
    val stale = remember(state.skills) { state.skills.count { it.usage.state == "stale" } }
    // Cached skills stay on screen while a refresh or save runs; the thin bar is the only sign of it.
    // The list keeps its place while a skill is open, and a skill opens at its own top.
    val listPlace = rememberLazyListState()
    val place = if (selected == null) listPlace else key(selected.name) { rememberLazyListState() }
    SettingsList(refreshing = working && (state.skills.isNotEmpty() || selected != null), testTag = "skills-page", state = place) {
        state.notice?.takeIf { it.isNotBlank() }?.let { notice -> item(key = "notice") {
            SettingsSection { SettingsValueRow(uiText(notice), icon = Icons.Rounded.ErrorOutline) }
        } }
        // While instructions are being edited, a failed save shows beside the Save button, where the owner is looking.
        val editingInstructions = selected != null && state.editing && state.content != null
        state.error?.takeUnless { editingInstructions }?.let { error -> item(key = "error") { SettingsSection { ReadErrorRow(error, if (working || readOnly) null else onRetry) } } }
        if (selected == null) {
            state.removeError?.let { (name, message) -> item(key = "remove-error") { SettingsSection { ReadErrorRow("${skillDisplayName(name)}: ${uiText(message)}", null) } } }
            item(key = "skills-hub") { hub() }
            if (waitingLoading || waiting.isNotEmpty()) item(key = "waiting") { WaitingForYou(waiting, decided, busy, onDecide, answers, refused, waitingLoading, running) }
            skillList(state, filter, { filter = it }, busy, enableLabel, onSearch, onOpen, onToggle, hasSavedContent, learned, arrivals, unseen, onSkillSeen, stale,
                curator, curatorBusy, onCuratorRun, onCuratorPause, curatorFailed, onCuratorRetry)
        }
        else skillDetail(selected, state, busy, enableLabel, onToggle, onEdit, onDraft, onSave, renderInstructions, onPin, onLock,
            changedPassage(state.content?.takeIf { it.name == selected.name }?.content.orEmpty(), if (learned.any { it.name == selected.name }) selected.changed else ""), onRemove, otherRemoving)
    }
}

private fun LazyListScope.skillList(
    state: NativeSkillsState, filter: String, onFilter: (String) -> Unit, busy: Boolean, enableLabel: String,
    onSearch: (String) -> Unit, onOpen: (NativeSkill) -> Unit, onToggle: (NativeSkill, Boolean) -> Unit,
    hasSavedContent: (NativeSkill) -> Boolean,
    learned: List<NativeSkill>, arrivals: Arrivals, unseen: Set<String>, onSkillSeen: (List<String>) -> Unit, stale: Int,
    curator: NativeCurator?, curatorBusy: Boolean, onCuratorRun: () -> Unit, onCuratorPause: (Boolean) -> Unit,
    curatorFailed: Boolean, onCuratorRetry: () -> Unit,
) {
    val all = state.skills
    if (all.isEmpty() && state.loading) { item(key = "skeleton") { SettingsSection { SettingsSkeletonRows(4) } }; return }
    item(key = "counts") { SettingsSection(testTag = "skills-counts") {
        // Idea 80: a skill this computer cannot run is not installed here, so the count leaves it out and its own section names it.
        val installed = all.count { !skillUnavailableHere(it) }
        SettingsMetricRow(listOf(uiText("Installed") to "$installed", uiText("Enabled") to "${all.count(::skillOn)}", uiText("Needs setup") to "${all.count(::skillNeedsSetup)}"))
    } }
    // Idea 375: the newest skills Hermes made or changed, above the list, so they are not buried alphabetically.
    if (learned.isNotEmpty()) item(key = "just-learned") { JustLearnedStrip(learned, unseen, onOpen, onSkillSeen) }
    item(key = "search") { SettingsSearchField(state.search, onSearch, uiText("Search skills"), testTag = "skills-search") }
    item(key = "filter") {
        val ids = listOf("all", "on", "setup")
        val labels = listOf(uiText("All"), uiText("Enabled"), uiText("Needs setup"))
        val tags = mapOf("all" to "skills-filter-all", "on" to "skills-filter-on", "setup" to "skills-filter-needs-setup")
        // Segments only where their words fit; wrapping chips keep every word whole (the pattern ReasoningChoice uses).
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (settingsSegmentsFit(widestLabelWidth(labels, MaterialTheme.typography.labelLarge), ids.size, maxWidth)) SegmentedChoice("skills", filter, ids, labels, onFilter, testTags = tags)
            else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ids.forEachIndexed { index, id ->
                    FilterChip(selected = filter == id, onClick = { if (filter != id) onFilter(id) }, label = { Text(labels[index]) },
                        leadingIcon = if (filter == id) ({ Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }) else null,
                        modifier = Modifier.heightIn(min = 48.dp).testTag(tags.getValue(id)))
                }
            }
        }
    }
    val visible = all.filter { skillMatches(it, filter, state.search) }
    if (visible.isEmpty() && !state.loading && !failedAndEmpty(state.error, all)) item(key = "empty") { SettingsSection {
        if (state.search.isNotBlank() || filter != "all") SettingsEmpty(uiText("No matching skills"), Icons.Rounded.SearchOff, action = SettingsAction(uiText("Clear search"), { onSearch(""); onFilter("all") }))
        else BeaconEmpty(
            title = uiText("No skills yet"),
            ghost = {
                Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    SettingsIconTile(HermesGlyphs.skillGlyph("booking"))
                    Text(uiText("Booking watch"), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.contentDirection(),
                        fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Switch(checked = true, onCheckedChange = null)
                }
            },
            testTag = "skills-empty",
        )
    } }
    skillSections(visible).filter { it.second.isNotEmpty() }.forEach { (category, skills) ->
        item(key = "section:${category.orEmpty()}:${category == null}") {
            SettingsSection(title = when {
                category == null -> ""
                category == UnavailableSkillsSection -> uiText("Not on this computer ({0})").replace("{0}", "${skills.size}")
                category.isBlank() -> uiText("Other")
                else -> skillDisplayName(category)
            }) {
                skills.forEachIndexed { index, skill ->
                    if (index > 0) SettingsDivider()
                    val canOpen = !state.saving && state.toggling == null && (!busy || hasSavedContent(skill))
                    LearnedArrival(arrivals, skill.name, eligible = learned.any { it.name == skill.name }) {
                        SkillRow(skill, busy, state.toggling != null, canOpen, enableLabel, { onOpen(skill) }) { onToggle(skill, it) }
                    }
                }
            }
        }
    }
    // 377: Hermes' tidy-up closes the page: what it did, when it runs next, and its two controls.
    if (curator != null) item(key = "tidy-up") { TidyUpCard(curator, stale, curatorBusy, onCuratorRun, onCuratorPause) }
    else if (curatorFailed) item(key = "tidy-up") { SettingsSection(uiText("Tidy-up"), testTag = "skills-tidy-up") {
        ReadErrorRow("Couldn't load", onCuratorRetry, "tidy-up-retry")
    } }
}

/** Past 1.15x text a skill's description takes two lines, so the meaning is not cut to a few words; below it, one line. */
internal fun skillDescriptionLines(fontScale: Float): Int = if (fontScale > 1.15f) 2 else 1

/** 372: why Hermes did not take a change, under the card or field it belongs to; read out when it arrives. */
@Composable internal fun Refusal(reason: String, testTag: String, modifier: Modifier = Modifier) =
    Text(uiText(reason), modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.testTag(testTag),
        style = MaterialTheme.typography.bodyMedium, color = rememberSettingsStatusWords().error, maxLines = 4)

internal fun waitingMemoryTitle(review: WaitingMemoryReview): String {
    val first = review.changes.firstOrNull()?.op ?: return "Review changes"
    val single = review.changes.size == 1 && !review.incomplete
    return when {
        review.incomplete -> "Review changes"
        first == "add" && review.changes.all { it.op == "add" } -> if (single) "Add a note" else "Add notes"
        first == "remove" && review.changes.all { it.op == "remove" } -> if (single) "Remove note" else "Remove notes"
        single -> "Change a note"
        else -> "Change notes"
    }
}

private const val WaitingNotesShown = 3
@Composable private fun WaitingMemoryWords(review: WaitingMemoryReview) {
    val oldLabel = uiText("To remove")
    val newLabel = uiText("To add")
    var all by remember(review) { mutableStateOf(false) }
    for (change in if (all) review.changes else review.changes.take(WaitingNotesShown)) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (change.old.isNotEmpty()) Text("$oldLabel\n${change.old}", style = MaterialTheme.typography.bodySmall.contentDirection())
        if (change.new.isNotEmpty()) Text("$newLabel\n${change.new}", style = MaterialTheme.typography.bodySmall.contentDirection())
    }
    if (review.changes.size > WaitingNotesShown) TextButton({ all = !all }, Modifier.testTag("waiting-show-all")) {
        Text(if (all) uiText("Show less") else "${uiText("Show all")} (${review.changes.size})")
    }
    if (review.incomplete) {
        Text(uiText("Can't show this change. Review it on your computer."), style = MaterialTheme.typography.bodySmall)
    }
}

internal val LocalWaitingRefusalPage = androidx.compose.runtime.staticCompositionLocalOf<Pair<BeaconViewModel, dev.hermes.android.core.Scope?>?> { null }

@Composable private fun WaitingRowRefusal(id: String, line: String) {
    val page = LocalWaitingRefusalPage.current
    var inWindow by remember(id) { mutableStateOf(false) }
    val visible = page?.first?.let { dev.hermes.android.waitingFeedbackVisible(it) } == true
    LaunchedEffect(page, id, line, visible, inWindow) {
        if (visible && inWindow && page != null) page.second?.let { page.first.waitingRowSaid(it, id, line) }
    }
    Refusal(line, "waiting-refusal:$id", Modifier.padding(start = 28.dp, end = 16.dp).onGloballyPositioned {
        inWindow = !it.boundsInWindow().isEmpty
    })
}

/** A tap decides; the same title stays on the folded receipt. */
@Composable internal fun WaitingForYou(changes: List<WaitingChange>, decided: Map<String, Boolean>, busy: Boolean, onDecide: (WaitingChange, Boolean) -> Unit, answers: Map<String, String> = emptyMap(), refused: Map<String, String> = emptyMap(), loading: Boolean = false, running: Set<String> = emptySet()) {
    val applyWord = uiText("Apply")
    val discardWord = uiText("Discard")
    val appliedWord = uiText("Applied")
    val discardedWord = uiText("Discarded")
    val plural = pluralTextLookup()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("waiting-for-you")) {
            Text(uiText("Waiting for you"), Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (loading && changes.isEmpty()) SettingsSection { SettingsSkeletonRows(1) }
            changes.forEach { change ->
                val outcome = decided[change.id]
                val patched = change.action.contains("patch", true) || change.action.contains("updat", true)
                val kind = when {
                    change.subsystem == "memory" -> BeaconEventKind.Memory
                    patched -> BeaconEventKind.SkillEdited
                    else -> BeaconEventKind.Skill
                }
                val memory = change.memory
                val skill = change.skill
                val title = when {
                    memory != null -> remember(memory) { waitingMemoryTitle(memory) }
                    skill != null -> "Skill change"
                    else -> ""
                }
                val detail = when {
                    memory != null -> when (memory.target) {
                        "user" -> uiText("About you")
                        "memory" -> uiText("Notes")
                        else -> ""
                    }
                    skill != null && skill.count > 1 -> if (skill.files) uiText("{0} files").replace("{0}", "${skill.count}") else plural("{n} skills", skill.count)
                    skill != null -> change.name.ifBlank { skill.names.firstOrNull().orEmpty() }
                    else -> waitingChangeDetail(change)
                }
                val spoken = if (memory == null && skill == null) change.summary else ""
                val removals = skill?.removals.orEmpty()
                val preview = when {
                    memory != null -> ""
                    skill == null -> change.gist
                    skill.count > 1 -> skill.names.filterNot { it in removals }.joinToString(", ")
                    else -> skill.description
                }
                val answer = answers[change.id].orEmpty()
                if (change.noLongerWaiting) {
                    WaitingRowRefusal(change.id, refused[change.id].orEmpty())
                } else if (outcome == null && change.id !in running) {
                    BeaconEventCard(
                        BeaconEvent(change.id, BeaconEventKind.Waiting, detail = detail, state = BeaconEventState.NeedsYou,
                            title = title, spoken = spoken, preview = preview,
                            actions = listOf(
                                BeaconEventAction(if ((memory?.changes?.size ?: 0) > WaitingNotesShown) "$applyWord (${memory?.changes?.size})" else applyWord, { onDecide(change, true) }, enabled = !busy && !change.incomplete, testTag = "waiting-apply:${change.id}"),
                                BeaconEventAction(discardWord, { onDecide(change, false) }, enabled = !busy, testTag = "waiting-discard:${change.id}"),
                            )),
                        maxWidth = androidx.compose.ui.unit.Dp.Infinity,
                        // 372: the card that asks for a decision opens with its two buttons, so the tap is the decision itself.
                        initiallyOpen = true,
                        review = when {
                            memory != null -> { { WaitingMemoryWords(memory) } }
                            removals.isNotEmpty() || change.incomplete -> { {
                                for (path in removals) Text("${uiText("To remove")}\n$path", style = MaterialTheme.typography.bodySmall.contentDirection())
                                if (preview.isNotBlank()) Text(preview, style = nativeMetadataStyle())
                                if (change.incomplete) Text(uiText("Can't show this change. Review it on your computer."), style = MaterialTheme.typography.bodySmall)
                            } }
                            else -> null
                        },
                    )
                    refused[change.id]?.let { WaitingRowRefusal(change.id, it) }
                } else {
                    BeaconEventRow(
                        BeaconEvent(change.id, kind, detail = detail, state = if (outcome == null) BeaconEventState.Working else BeaconEventState.Done,
                            title = title, spoken = spoken, time = when (outcome) { null -> uiText("Working"); true -> appliedWord; false -> discardedWord }),
                        maxWidth = androidx.compose.ui.unit.Dp.Infinity,
                    )
                    if (outcome == true && memory == null && answer.isNotBlank()) Text(answer,
                        Modifier.fillMaxWidth().padding(start = 28.dp, end = 16.dp, bottom = 4.dp).testTag("waiting-answer:${change.id}"),
                        style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 6)
                }
            }
        }
    }
}

/** 375: a strip of the newest skills, each with the figure its own record gives it and a dot until it has been seen. */
@Composable private fun JustLearnedStrip(skills: List<NativeSkill>, unseenNames: Set<String>, onOpen: (NativeSkill) -> Unit, onSeen: (List<String>) -> Unit) {
    val names = remember(skills) { skills.map { it.name } }
    var unseen by remember(names, unseenNames) { mutableStateOf(unseenNames) }
    // The dot is a first-sight mark: 1.5 s on screen is all it needs, and the mark is spent in the phone's own cache, so a
    // restart (or the Honor phone killing the process) does not call the same skill new again for fourteen days.
    LaunchedEffect(names, unseen, onSeen) {
        if (unseen.isEmpty()) return@LaunchedEffect
        delay(JustLearnedDotMs)
        unseen = emptySet()
        onSeen(names)
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(uiText("Just learned"), Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.testTag("skills-just-learned")) {
            items(skills, key = { it.name }) { skill -> JustLearnedCard(skill, skill.name in unseen) { onOpen(skill) } }
        }
    }
}

/** One skill of the strip: its category glyph, its name, the figure Hermes counted, and the gold dot until it is seen. */
@Composable private fun JustLearnedCard(skill: NativeSkill, unseen: Boolean, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(BeaconCorners.Card)
    val dotInk = rememberBeaconHues().ink(BeaconState.Learned)
    val uses = skill.usage.uses
    Surface(
        Modifier.widthIn(min = 148.dp, max = 220.dp).heightIn(min = SettingsKit.TouchMin)
            .clip(shape).clickable(role = Role.Button, onClick = onOpen).testTag("just-learned:${skill.name}"),
        shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .7f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f)),
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsIconTile(HermesGlyphs.skillGlyph(skill.category), size = 32.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(skillDisplayName(skill.name), style = MaterialTheme.typography.labelLarge.contentDirection(), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // The one figure Hermes counted, in two words; a skill it never ran says what it is instead of a zero.
                Text(
                    if (uses > 0) uiText("Used {0}×").replace("{0}", "$uses") else skillStateLabel(skill.usage.state)?.let { uiText(it) }.orEmpty(),
                    style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                )
            }
            if (unseen) Box(Modifier.size(8.dp).clip(CircleShape).background(dotInk).testTag("just-learned-dot:${skill.name}"))
        }
    }
}

/**
 * 377: Hermes' tidy-up as its own card: when it last ran and when it runs next (the two are its interval apart), what it left
 * behind, and a tap on Run now or Pause that changes Hermes' own state. The two words of state are Hermes': paused, or due.
 */
@Composable private fun TidyUpCard(curator: NativeCurator, stale: Int, busy: Boolean, onRun: () -> Unit, onPause: (Boolean) -> Unit) {
    val now = remember(curator.lastRunAt, stale) { System.currentTimeMillis() }
    val last = curator.lastRunMillis
    val next = curator.nextRunMillis
    val paused = curator.paused
    val is24Hour = android.text.format.DateFormat.is24HourFormat(androidx.compose.ui.platform.LocalContext.current)
    val locale = uiLocale()
    val savedCopy = if (curator.savedAt > 0) uiText("Showing a saved copy{date}").replace("{date}", " · " + chatListTime(curator.savedAt, locale = locale, is24Hour = is24Hour)) else ""
    SettingsSection(uiText("Tidy-up"), footer = savedCopy, testTag = "skills-tidy-up") {
        SettingsValueRow(uiText("Last run"), icon = Icons.Rounded.History, value = if (last > 0) agoText(now, last) else uiText("Never"), testTag = "tidy-up-last")
        SettingsDivider()
        // Beacon says this in its own language, not the phone's: "Due" when the moment has passed, "Off" when Hermes
        // has turned the curator off, and the wait its interval leaves otherwise.
        SettingsValueRow(uiText("Next run"), icon = Icons.Rounded.Schedule, value = when {
            paused -> uiText("Paused")
            else -> nextRunText(now, next, curator.enabled)
        }, testTag = "tidy-up-next")
        SettingsDivider()
        // Hermes' own lifecycle word on the skills it already sent (tools/skill_usage.py:35): what it marked stale.
        SettingsValueRow(uiText("Stale skills"), icon = HermesGlyphs.noun(HermesGlyphs.Noun.Skill), value = "$stale",
            status = if (stale > 0) SettingsStatus.Attention else SettingsStatus.Ok, statusLabel = uiText(if (stale > 0) "Waiting" else "None"), testTag = "tidy-up-stale")
        SettingsDivider()
        SettingsActionRow(uiText("Run now"), onRun, icon = Icons.Rounded.PlayArrow, enabled = !busy && !paused, busy = busy, testTag = "tidy-up-run")
        SettingsDivider()
        SettingsActionRow(uiText(if (paused) "Resume" else "Pause"), { onPause(!paused) }, icon = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
            value = if (paused) uiText("Off") else uiText("On"), enabled = !busy, testTag = "tidy-up-pause")
    }
}

/** A skill: its name, its description (one line, two at large text) and, when it can't work yet, a "Needs setup" pill. The row opens it; the switch is its own target. */
@Composable private fun SkillRow(skill: NativeSkill, busy: Boolean, switchSaving: Boolean, canOpen: Boolean, enableLabel: String, onOpen: () -> Unit, onToggle: (Boolean) -> Unit) {
    val descriptionLines = skillDescriptionLines(LocalDensity.current.fontScale)
    val haptics = rememberBeaconHaptics()
    val unavailable = skillUnavailableHere(skill)
    // Idea 374: the quiet gold tile stays and only the glyph says which category the skill is; one this host cannot run gets the
    // kit's off ink, so the wall of rows reads by kind instead of by one puzzle piece 62 times.
    val offInk = rememberBeaconHues().ink(BeaconState.Off)
    // 373: Hermes calls every local skill it did not ship or install "agent"; only its own record says it wrote one.
    val origin = HermesGlyphs.skillOrigin(skill.provenance).takeUnless { it == HermesGlyphs.SkillOrigin.Learned && skillMaker(skill.usage.createdBy) != "Made by Hermes" }
    // 373: a skill Hermes marked stale fades; the word is for a screen reader, which cannot see the fade.
    val stale = skill.usage.state == "stale"
    val fade = if (stale) .65f else 1f
    val staleWord = uiText("Stale")
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).clickable(enabled = canOpen, role = Role.Button, onClick = onOpen).semantics { if (stale) stateDescription = staleWord }.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp).testTag("skill-row-${skill.name}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.alpha(fade)) { SettingsIconTile(HermesGlyphs.skillGlyph(skill.category), tint = if (unavailable) offInk else null) }
        Column(Modifier.weight(1f).alpha(fade), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Idea 373: where the skill came from, as one small mark; a bundled skill is the ordinary case and draws none.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(skillDisplayName(skill.name), modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge.contentDirection(), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                origin?.let { Icon(HermesGlyphs.originGlyph(it), uiText(skillOriginLabel(it)), Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (skill.usage.locked) Icon(Icons.Rounded.Lock, uiText("Locked"), Modifier.size(13.dp).testTag("skill-locked:${skill.name}"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // 373: how often and how lately Hermes used it, one line under the name; a skill it never used says nothing.
            if (skill.usage.uses > 0) {
                val last = hermesStampMillis(skill.usage.lastUsedAt)
                val now = remember(skill.usage.lastUsedAt) { System.currentTimeMillis() }
                Text(listOfNotNull(uiText("Used {0}×").replace("{0}", "${skill.usage.uses}"), if (last > 0) agoText(now, last) else null).joinDots(),
                    Modifier.testTag("skill-used:${skill.name}"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Text(skill.description.ifBlank { uiText("No description") }, style = MaterialTheme.typography.bodyMedium.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = descriptionLines, overflow = TextOverflow.Ellipsis)
            if (unavailable) SettingsStatusPill(SettingsStatus.Off, uiText("Not available"))
            else if (skillNeedsSetup(skill)) SettingsStatusPill(SettingsStatus.Attention, uiText("Needs setup"))
            else if (skill.essential) SettingsStatusPill(SettingsStatus.Off, uiText("Always on"))
        }
        BeaconSwitch(skill.enabled, { haptics.toggled(it); onToggle(it) }, enabled = !busy && !switchSaving && !skill.essential && !unavailable,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$enableLabel ${skill.name}" })
    }
}

private fun LazyListScope.skillDetail(
    skill: NativeSkill, state: NativeSkillsState, busy: Boolean, enableLabel: String, onToggle: (NativeSkill, Boolean) -> Unit,
    onEdit: (Boolean) -> Unit, onDraft: (String) -> Unit, onSave: () -> Unit, renderInstructions: @Composable (String) -> Unit,
    onPin: (NativeSkill, Boolean) -> Unit, onLock: (NativeSkill, Boolean) -> Unit, changed: String,
    onRemove: (NativeSkill) -> Unit, otherRemoving: String?,
) {
    val unavailable = skillUnavailableHere(skill)
    val ready = skill.requirements.isEmpty()
    val status = when { unavailable -> SettingsStatus.Off; ready -> SettingsStatus.Ok; else -> SettingsStatus.Attention }
    item(key = "hero") {
        SettingsStatusHero(status, skillDisplayName(skill.name), icon = HermesGlyphs.skillGlyph(skill.category), line = skill.description.ifBlank { uiText("No description") },
            meta = { SettingsStatusPill(status, uiText(when { unavailable -> "Not available"; ready -> "Ready"; else -> "Needs setup" })) }, testTag = "skill-hero")
    }
    // 375: a skill Hermes lately changed opens at the change, before the rest of the page.
    if (changed.isNotBlank()) item(key = "changed") { SettingsSection(uiText("What changed"), testTag = "skill-changed") {
        Box(Modifier.fillMaxWidth().padding(16.dp)) { renderInstructions(changed) }
    } }
    // 376: the figures Hermes already counts, then its lifecycle word; a record that counted nothing shows no figure at all.
    item(key = "figures") {
        val figures = skillFigures(skill)
        val stateWord = skillStateLabel(skill.usage.state)
        val now = remember(skill.name, figures.updatedAt) { System.currentTimeMillis() }
        SettingsSection(testTag = "skill-figures") {
            if (figures.uses > 0 || figures.updatedAt > 0 || figures.maker.isNotBlank() || stateWord != null) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (figures.uses > 0) SettingsBadge(uiText("Used {0}×").replace("{0}", "${figures.uses}"), testTag = "skill-uses")
                    if (stateWord != null) SettingsStatusPill(if (skill.usage.state == "archived") SettingsStatus.Off else SettingsStatus.Attention, uiText(stateWord), testTag = "skill-state")
                    Spacer(Modifier.weight(1f))
                }
            }
            if (figures.updatedAt > 0) {
                SettingsValueRow(uiText("Updated"), icon = Icons.Rounded.History, value = agoText(now, figures.updatedAt), testTag = "skill-updated")
                SettingsDivider()
            }
            if (figures.maker.isNotBlank()) SettingsValueRow(uiText(figures.maker), icon = HermesGlyphs.noun(HermesGlyphs.Noun.Skill), testTag = "skill-made-by")
        }
    }
    item(key = "enabled") { SettingsSection {
        SettingsSwitchRow(uiText("Enabled"), skill.enabled, { onToggle(skill, it) }, Modifier.semantics { contentDescription = "$enableLabel ${skill.name}" }, icon = Icons.Rounded.PowerSettingsNew,
            summary = if (skill.essential) uiText("Always on") else "", enabled = !busy && state.toggling == null && !skill.essential && !unavailable, testTag = "skill-enabled")
    } }
    // 376: two switches that are Hermes' own records, not Beacon's settings: a tap is the decision, and the row shows how it stands.
    item(key = "keep") { SettingsSection(uiText("Keep it"), testTag = "skill-keep") {
        // 376: Pin is Hermes' curator record, and Hermes pins only the skills it made (hermes_cli/curator.py:229); on a
        // bundled, hub or external skill the switch would flip on, flip back and apologise. Lock is not curation-gated.
        val pinWord = uiText("Pin")
        val lockWord = uiText("Lock")
        if (skillCanPin(skill)) {
            SettingsSwitchRow(uiText("Pin"), skill.usage.pinned, { onPin(skill, it) }, Modifier.semantics { contentDescription = "$pinWord ${skill.name}" },
                icon = Icons.Rounded.PushPin, summary = uiText("Stays when Hermes tidies up"), enabled = !busy, testTag = "skill-pin")
            SettingsDivider()
        }
        SettingsSwitchRow(uiText("Lock"), skill.usage.locked, { onLock(skill, it) }, Modifier.semantics { contentDescription = "$lockWord ${skill.name}" },
            icon = Icons.Rounded.Lock, summary = uiText("Hermes stops rewriting it"), enabled = !busy, testTag = "skill-lock")
    } }
    // A skill this computer cannot run shows its one status, not Hermes' platform note.
    if (!ready && !unavailable) item(key = "needs") { SettingsSection(title = uiText("Needs"), testTag = "skill-needs") {
        skill.requirements.forEachIndexed { index, requirement ->
            if (index > 0) SettingsDivider()
            val secret = skill.secrets[requirement]
            SettingsValueRow(if (secret == null) requirement else uiText("Add {0} to this profile's secrets on the Hermes computer").replace("{0}", secret.name),
                icon = Icons.Rounded.Key, value = secret?.note.orEmpty(), valueMaxLines = 6)
        }
    } }
    // Above the instructions: they can be many screens long.
    if (skillCanRemove(skill)) item(key = "remove") { SettingsSection {
        val same = otherRemoving != null && sameSkillRemoval(skill.name, otherRemoving)
        SkillRemoveAction(
            identity = skill.name,
            enabled = !busy && state.removing == null && state.toggling == null && otherRemoving == null,
            busy = state.removing == skill.name || same,
            rowTestTag = "skill-remove",
            confirmTestTag = "skill-remove-confirm",
            onRemove = { onRemove(skill) },
            error = state.removeError?.takeIf { it.first == skill.name }?.second.orEmpty(),
        )
    } }
    val content = state.content
    if (content != null) item(key = "instructions") { SettingsSection(title = uiText("Instructions")) {
        if (state.editing) Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            var typed by remember(state.profile, state.selected?.name) { mutableStateOf(state.draft) }   // as the notes editor holds it
            OutlinedTextField(value = typed, onValueChange = { typed = it; onDraft(it) }, enabled = !state.saving, label = { Text(uiText("Skill instructions")) }, minLines = 8, maxLines = 16, modifier = Modifier.fillMaxWidth())
            state.error?.let { error -> SettingsErrorRow(uiText(error), null, uiText("Retry"), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            Button(onClick = onSave, enabled = !busy && state.draft.isNotBlank() && state.draft != content.content, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(uiText("Save instructions")) }
            TextButton(onClick = { onEdit(false) }, enabled = !state.saving, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Cancel")) }
        } else {
            SettingsActionRow(uiText("Edit instructions"), { onEdit(true) }, icon = Icons.Rounded.Edit, enabled = !busy, testTag = "skill-edit")
            SettingsDivider()
            Box(Modifier.fillMaxWidth().padding(16.dp)) { renderInstructions(content.content) }
        }
    } }
    else if (state.loading) item(key = "instructions-loading") { SettingsSection(title = uiText("Instructions")) { SettingsSkeletonRows(2) } }
}
