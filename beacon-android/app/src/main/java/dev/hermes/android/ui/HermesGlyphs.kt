package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FolderSpecial
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.ViewKanban
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * One gold glyph for each Hermes thing (round 3, idea 318). Skills had two glyphs, the puzzle piece meant the committed Beacon
 * plugin, a setting and a tool family, and every tool step showed the same wrench. From here a skill is a sparkle everywhere,
 * and the same thing looks the same in the chat, the drawer, Settings, notifications and calls.
 *
 * The Beacon plugin is the exception on purpose: it is Beacon's own mark ([BeaconMark]), not a glyph from this file.
 */
internal object HermesGlyphs {
    /** The nouns Hermes and Beacon name, each with its one glyph. */
    internal enum class Noun { Skill, SkillUpdated, SkillRemoved, Memory, Profile, Schedule, Helper, Approval, Kanban, Project }

    private val nouns: Map<Noun, ImageVector> = mapOf(
        Noun.Skill to Icons.Rounded.AutoAwesome,
        Noun.SkillUpdated to Icons.Rounded.AutoFixHigh,
        Noun.SkillRemoved to Icons.Rounded.DeleteSweep,
        Noun.Memory to Icons.Rounded.Psychology,
        Noun.Profile to Icons.Rounded.Badge,
        Noun.Schedule to Icons.Rounded.Schedule,
        Noun.Helper to Icons.Rounded.AccountTree,
        Noun.Approval to Icons.Rounded.VerifiedUser,
        Noun.Kanban to Icons.Rounded.ViewKanban,
        Noun.Project to Icons.Rounded.FolderSpecial,
    )

    fun noun(noun: Noun): ImageVector = nouns.getValue(noun)

    /** Every noun, in the order a card lists them, for a scan to prove each maps to exactly one glyph. */
    val all: List<Pair<Noun, ImageVector>> get() = Noun.entries.map { it to nouns.getValue(it) }

    /** The tool families one tool step can belong to. */
    internal enum class ToolFamily { Terminal, Web, File, Browser, Phone, Image, Plan, Helper, Memory, Skill, Schedule, Message, Kanban, Question, Mcp, Other }

    private val tools: Map<ToolFamily, ImageVector> = mapOf(
        ToolFamily.Terminal to Icons.Rounded.Terminal,
        ToolFamily.Web to Icons.Rounded.TravelExplore,
        ToolFamily.File to Icons.Rounded.Description,
        ToolFamily.Browser to Icons.Rounded.Language,
        ToolFamily.Phone to Icons.Rounded.TouchApp,
        ToolFamily.Image to Icons.Rounded.Image,
        ToolFamily.Plan to Icons.Rounded.TaskAlt,
        ToolFamily.Helper to Icons.Rounded.AccountTree,
        ToolFamily.Memory to Icons.Rounded.Psychology,
        ToolFamily.Skill to Icons.Rounded.AutoAwesome,
        ToolFamily.Schedule to Icons.Rounded.Schedule,
        ToolFamily.Message to Icons.Rounded.SwapHoriz,
        ToolFamily.Kanban to Icons.Rounded.ViewKanban,
        ToolFamily.Question to Icons.Rounded.PendingActions,
        ToolFamily.Mcp to Icons.Rounded.Hub,
        ToolFamily.Other to Icons.Rounded.Extension,
    )

    fun tool(family: ToolFamily): ImageVector = tools.getValue(family)

    /**
     * Hermes' registered names, its legacy aliases (tools/calls.py), the Beacon plugin's tools, the app's call reads and the
     * opt-in Hermes toolsets, grouped into the families above. A name this file does not know is [ToolFamily.Other], which is
     * the only family the puzzle piece still means.
     */
    fun toolFamily(name: String): ToolFamily {
        val key = name.trim().lowercase()
        return when (key) {
            "terminal", "execute_code", "process", "process_manage", "read_terminal", "close_terminal" -> ToolFamily.Terminal
            "web_search", "web_extract", "x_search", "hermes_search" -> ToolFamily.Web
            "read_file", "write_file", "patch", "search_files", "desktop_project" -> ToolFamily.File
            "agent_phone", "computer_use", "beacon_call_user" -> ToolFamily.Phone
            "image_generate", "vision_analyze" -> ToolFamily.Image
            "todo_list", "todo" -> ToolFamily.Plan
            "delegate_task", "beacon_continue_call_work" -> ToolFamily.Helper
            "memory", "session_search", "hermes_memory", "hermes_context" -> ToolFamily.Memory
            "skill_manage", "skill_view", "skills_list", "hermes_skills", "manage_catalog" -> ToolFamily.Skill
            "cronjob_manage", "cronjob", "beacon_create_proactive_request", "schedule_callback", "hermes_callback" -> ToolFamily.Schedule
            // send_message remains for older sessions.
            "send_message", "text_to_speech", "message_agent", "beacon_event_notice", "beacon_events_checked", "react_to_message" -> ToolFamily.Message
            "clarify" -> ToolFamily.Question
            "manage_connections", "discover_tools", "tool_search", "tool_describe", "invoke_tool", "tool_status" -> ToolFamily.Mcp
            // Families whose real names share a prefix, plus Beacon's own tools and namespaced MCP tools.
            else -> when {
                key.contains("__") -> ToolFamily.Mcp
                key.startsWith("kanban_") -> ToolFamily.Kanban
                key.startsWith("browser_") || key.endsWith("_preview") || key == "beacon_pay_with_card" -> ToolFamily.Browser
                key.startsWith("phone_") -> ToolFamily.Phone
                key.startsWith("beacon_email_") || key.startsWith("discord") -> ToolFamily.Message
                key.startsWith("video_") || key.startsWith("xai_video_") -> ToolFamily.Image
                key.startsWith("a2a_") -> ToolFamily.Helper
                // Desktop-only GUI affordances have no corresponding Hermes tool family.
                else -> ToolFamily.Other
            }
        }
    }

    fun toolGlyph(name: String): ImageVector = tool(toolFamily(name))

    /** The categories Hermes files a skill under; the tile's glyph says which one a row is (idea 374). */
    internal enum class SkillCategory { Code, Mail, Research, Media, Home, Data, Writing, Support, Apple, Agents, Creative, DevOps, Productivity, Social, Web, Security, Other }

    internal val categories: Map<SkillCategory, ImageVector> = mapOf(
        SkillCategory.Code to Icons.Rounded.Terminal,
        SkillCategory.Mail to Icons.Rounded.Mail,
        SkillCategory.Research to Icons.Rounded.TravelExplore,
        SkillCategory.Media to Icons.Rounded.Image,
        SkillCategory.Home to Icons.Rounded.Home,
        SkillCategory.Data to Icons.Rounded.Hub,
        SkillCategory.Writing to Icons.Rounded.Description,
        SkillCategory.Support to Icons.Rounded.TouchApp,
        SkillCategory.Apple to Icons.Rounded.LaptopMac,
        SkillCategory.Agents to Icons.Rounded.AccountTree,
        SkillCategory.Creative to Icons.Rounded.Palette,
        SkillCategory.DevOps to Icons.Rounded.Dns,
        SkillCategory.Productivity to Icons.Rounded.TaskAlt,
        SkillCategory.Social to Icons.Rounded.Forum,
        SkillCategory.Web to Icons.Rounded.Language,
        SkillCategory.Security to Icons.Rounded.VerifiedUser,
        SkillCategory.Other to Icons.Rounded.AutoAwesome,
    )

    /** The category Hermes' own word means; a category this build does not know reads as [SkillCategory.Other]. */
    fun skillCategory(category: String): SkillCategory = when (category.trim().lowercase()) {
        "code", "dev", "developer", "development", "programming", "engineering", "cli", "software-development" -> SkillCategory.Code
        "mail", "email", "inbox", "messaging" -> SkillCategory.Mail
        "research", "search", "browsing" -> SkillCategory.Research
        "web", "web-development" -> SkillCategory.Web
        "apple" -> SkillCategory.Apple
        "autonomous-ai-agents" -> SkillCategory.Agents
        "creative" -> SkillCategory.Creative
        "devops" -> SkillCategory.DevOps
        "productivity" -> SkillCategory.Productivity
        "social-media", "communication" -> SkillCategory.Social
        "security" -> SkillCategory.Security
        "media", "image", "images", "video", "audio", "music", "photo", "photos" -> SkillCategory.Media
        "home", "smart home", "smart-home", "smarthome", "iot", "devices" -> SkillCategory.Home
        "data", "data-science", "analytics", "database", "metrics", "finance", "mcp" -> SkillCategory.Data
        "writing", "docs", "documentation", "notes", "note-taking", "content" -> SkillCategory.Writing
        "support", "crm", "sales", "booking", "scheduling" -> SkillCategory.Support
        else -> SkillCategory.Other
    }

    fun skillGlyph(category: String): ImageVector = categories.getValue(skillCategory(category))

    /** Where a skill came from, drawn as the small mark beside its name (idea 373). */
    internal enum class SkillOrigin { Learned, Installed, Linked }

    internal val origins: Map<SkillOrigin, ImageVector> = mapOf(
        SkillOrigin.Learned to Icons.Rounded.AutoFixHigh,
        SkillOrigin.Installed to Icons.Rounded.FileDownload,
        SkillOrigin.Linked to Icons.Rounded.Link,
    )

    /**
     * The origin Hermes' `provenance` means, or null when a mark says nothing new: a bundled skill is the ordinary case, and an
     * unknown word is not worth a mark.
     */
    fun skillOrigin(provenance: String): SkillOrigin? = when (provenance.trim().lowercase()) {
        "learned", "hermes", "agent", "created", "self-taught" -> SkillOrigin.Learned
        "installed", "marketplace", "downloaded", "added", "hub" -> SkillOrigin.Installed
        "linked", "url", "remote", "mcp", "external" -> SkillOrigin.Linked
        else -> null
    }

    fun originGlyph(origin: SkillOrigin): ImageVector = origins.getValue(origin)
}
