package com.aura.assistant.brain

import android.content.Context
import com.aura.assistant.plugins.IshaPluginManager
import com.aura.assistant.plugins.IshaPluginRegistry
import com.aura.assistant.plugins.IshaPluginSpec
import java.util.Locale

/**
 * Unified effort/thinking level selector (merged from ChatGPT 6.x Effort selector).
 */
enum class EffortMode(
    val id: String,
    val label: String,
    val shortLabel: String,
    val temperature: Double,
    val maxTokens: Int,
    val thinkingBudget: Int,
    val promptDirective: String
) {
    FAST(
        id = "fast",
        label = "Fast",
        shortLabel = "Fast",
        temperature = 0.2,
        maxTokens = 700,
        thinkingBudget = 0,
        promptDirective = "RESPONSE EFFORT (FAST): Reply crisp and concise (1-3 short lines max unless detail requested); execute actions immediately without long preambles."
    ),
    BALANCED(
        id = "balanced",
        label = "Balanced",
        shortLabel = "Auto",
        temperature = 0.35,
        maxTokens = 1400,
        thinkingBudget = 0,
        promptDirective = "RESPONSE EFFORT (BALANCED): Match ChatGPT/Gemini clarity — natural Hinglish warmth with clean bullets when structuring info."
    ),
    DEEP(
        id = "deep",
        label = "Deep Think",
        shortLabel = "Deep",
        temperature = 0.45,
        maxTokens = 2600,
        thinkingBudget = 2048,
        promptDirective = "RESPONSE EFFORT (DEEP THINK): Carefully verify constraints, compare options/tradeoffs briefly, double-check live/tool facts, and deliver a well-structured authoritative answer."
    );

    companion object {
        fun fromId(raw: String?): EffortMode {
            val norm = raw?.trim()?.lowercase(Locale.ROOT)
            return entries.firstOrNull { it.id == norm } ?: BALANCED
        }

        fun next(current: EffortMode): EffortMode = when (current) {
            FAST -> BALANCED
            BALANCED -> DEEP
            DEEP -> FAST
        }
    }
}

/**
 * Autocomplete item displayed in the unified `@` Skill / Plugin / Tool bar.
 */
data class MentionSuggestion(
    val trigger: String,
    val title: String,
    val subtitle: String,
    val category: String,
    val forcedTools: Set<String> = emptySet(),
    val promptDirective: String = "",
    val iconKey: String = "skill",
    val aliases: Set<String> = emptySet()
)

data class ParsedMentionPrompt(
    val cleanedPrompt: String,
    val matchedTriggers: List<String>,
    val forcedTools: Set<String>,
    val skillDirectives: List<String>
)

/**
 * Unified Gemini `@` Picker + `/` Migration Banner + ChatGPT Effort/Skill Router.
 */
object IshaUnifiedCommandHub {

    private val ACTIVE_AT_REGEX = Regex("""(?:^|\s)@([A-Za-z0-9_-]{0,28})$""")

    private val BUILT_IN_SKILLS = listOf(
        MentionSuggestion(
            trigger = "DeepResearch",
            title = "Deep Research",
            subtitle = "Multi-source live web verification & structured summary",
            category = "Skill",
            forcedTools = setOf("search_internet", "get_latest_news", "open_url_in_browser"),
            promptDirective = "SKILL [Deep Research]: Use live web search/news tools to gather current verified sources before answering. Present clear key findings with honest uncertainty if data conflicts.",
            iconKey = "research",
            aliases = setOf("deep_research", "deep research", "research", "websearch")
        ),
        MentionSuggestion(
            trigger = "ScreenVision",
            title = "Screen Context",
            subtitle = "Read active screen text & visually inspect UI",
            category = "Skill",
            forcedTools = setOf("get_screen_context", "read_screen_text", "analyze_screen_vision"),
            promptDirective = "SKILL [Screen Context]: Ground your answer in what is visible on Boss's active screen right now.",
            iconKey = "screen",
            aliases = setOf("screen", "screen_context", "screen context", "screen_vision", "vision")
        ),
        MentionSuggestion(
            trigger = "StudyQuiz",
            title = "Study Quiz",
            subtitle = "Interactive 1-question tutor with hints before revealing answer",
            category = "Skill",
            forcedTools = setOf("recall_memory", "remember_fact"),
            promptDirective = "SKILL [Study Quiz]: Act as a patient study coach. Ask ONE question at a time, wait for Boss's answer, give gentle hints on mistakes, and only reveal the answer when asked.",
            iconKey = "study",
            aliases = setOf("study", "quiz", "study_quiz", "study quiz")
        ),
        MentionSuggestion(
            trigger = "DailyBriefing",
            title = "Daily Briefing",
            subtitle = "Live time, weather, notifications & top headlines",
            category = "Skill",
            forcedTools = setOf("get_daily_briefing", "get_weather", "get_latest_news", "get_battery_status", "get_current_time"),
            promptDirective = "SKILL [Daily Briefing]: Gather live device time/battery, weather, notifications, and latest headlines via tools and deliver a tight, energetic Boss briefing.",
            iconKey = "briefing",
            aliases = setOf("briefing", "daily_briefing", "morning", "news")
        ),
        MentionSuggestion(
            trigger = "Summarize",
            title = "Summarize",
            subtitle = "Tight 3-bullet TL;DR + concrete next action",
            category = "Skill",
            forcedTools = setOf("read_screen_text", "read_notifications"),
            promptDirective = "SKILL [Summarize]: Distill the text, notification, or screen content into 3 concise bullets plus any immediate next step.",
            iconKey = "summarize",
            aliases = setOf("summary", "tldr")
        ),
        MentionSuggestion(
            trigger = "Coder",
            title = "Code & Files",
            subtitle = "Run on-device JS code, create HTML/notes & open in browser",
            category = "Skill",
            forcedTools = setOf("execute_code", "write_local_file", "open_local_file", "search_files"),
            promptDirective = "SKILL [Code & Files]: Prefer executing verified calculations or creating runnable local HTML/text artifacts instead of purely theoretical snippets when asked to build.",
            iconKey = "code",
            aliases = setOf("code", "coding", "html", "files")
        ),
        MentionSuggestion(
            trigger = "Weather",
            title = "Live Weather",
            subtitle = "Real-time temperature, sky & rain forecast",
            category = "Skill",
            forcedTools = setOf("get_weather", "search_internet"),
            promptDirective = "SKILL [Live Weather]: Call get_weather immediately for live real-time weather details without guessing.",
            iconKey = "weather",
            aliases = setOf("mausam", "forecast")
        ),
        MentionSuggestion(
            trigger = "Maps",
            title = "Google Maps",
            subtitle = "Directions, places & route navigation",
            category = "App",
            forcedTools = setOf("navigate_maps", "get_location", "cross_app_workflow"),
            promptDirective = "SKILL [Google Maps]: Use navigate_maps / cross_app_workflow to route accurately without starting unsafe actions unasked.",
            iconKey = "maps",
            aliases = setOf("googlemaps", "google_maps", "navigation", "route")
        )
    )

    private fun pluginToMention(spec: IshaPluginSpec): MentionSuggestion {
        val cleanTrigger = when (spec.id) {
            "whatsapp" -> "WhatsApp"
            "phone_contacts" -> "Phone"
            "calendar_scheduler" -> "Calendar"
            "device_control" -> "DeviceControl"
            "universal_controller" -> "AppControl"
            "file_manager" -> "Files"
            "browser_web" -> "WebSearch"
            "youtube_media" -> "YouTube"
            "instagram_social" -> "Instagram"
            "gmail_notifications" -> "Gmail"
            "video_studio" -> "VideoStudio"
            else -> spec.name.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { spec.id }
        }
        val extraAliases = when (spec.id) {
            "whatsapp" -> setOf("wa")
            "phone_contacts" -> setOf("call", "contacts", "sms", "phone_contacts")
            "calendar_scheduler" -> setOf("alarm", "timer", "reminder", "schedule", "calendar_scheduler")
            "device_control" -> setOf("device", "torch", "wifi", "bluetooth", "volume", "battery")
            "universal_controller" -> setOf("app", "universal", "tap")
            "browser_web" -> setOf("search", "chrome", "web", "google")
            "youtube_media" -> setOf("yt", "spotify", "music", "video")
            "instagram_social" -> setOf("insta", "social", "zomato", "swiggy", "uber", "ola", "amazon", "flipkart", "upi")
            "gmail_notifications" -> setOf("email", "mail", "notifications", "gmail_notifications")
            "video_studio" -> setOf("editvideo", "trim", "studio")
            else -> emptySet()
        }
        return MentionSuggestion(
            trigger = cleanTrigger,
            title = spec.name,
            subtitle = spec.subtitle,
            category = if (spec.id.startsWith("mcp_")) "MCP" else "Plugin",
            forcedTools = spec.toolNames,
            iconKey = spec.iconKey,
            aliases = extraAliases + spec.id.lowercase(Locale.ROOT)
        )
    }

    /**
     * Builds the unified list of `@` skills + enabled native/MCP plugins.
     */
    fun getCatalog(context: Context? = null, pluginsOverride: List<IshaPluginSpec>? = null): List<MentionSuggestion> {
        val rawPlugins = pluginsOverride ?: IshaPluginRegistry.allPlugins(context)
        val enabledPlugins = if (context != null && pluginsOverride == null) {
            rawPlugins.filter {
                try {
                    IshaPluginManager.isPluginEnabled(context, it.id)
                } catch (_: Throwable) {
                    it.defaultEnabled
                }
            }
        } else {
            rawPlugins
        }
        val pluginMentions = enabledPlugins.map(::pluginToMention)
        return BUILT_IN_SKILLS + pluginMentions
    }

    /**
     * Returns active `@query` string if the composer caret/tail is currently inside an `@` mention,
     * excluding email addresses like `user@gmail.com`.
     */
    fun detectActiveMentionQuery(text: String): String? {
        val match = ACTIVE_AT_REGEX.find(text) ?: return null
        return match.groupValues[1]
    }

    /**
     * Mirrors Gemini's `/ -> @` discovery UX: displays a non-blocking migration banner
     * when user types `/` at the start of a command.
     */
    fun isSlashMigrationHintVisible(text: String): Boolean {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return false
        if (trimmed == "/") return true
        return trimmed.startsWith("/") && !trimmed.contains(" ") && trimmed.length <= 16
    }

    fun replaceLeadingSlashWithAt(text: String): String {
        val idx = text.indexOf('/')
        if (idx == -1) return text
        return text.substring(0, idx) + "@" + text.substring(idx + 1)
    }

    fun filterSuggestions(
        query: String,
        context: Context? = null,
        pluginsOverride: List<IshaPluginSpec>? = null,
        limit: Int = 8
    ): List<MentionSuggestion> {
        val catalog = getCatalog(context, pluginsOverride)
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return catalog.take(limit)

        val exactAndPrefix = mutableListOf<MentionSuggestion>()
        val substringMatches = mutableListOf<MentionSuggestion>()
        for (item in catalog) {
            val trigLower = item.trigger.lowercase(Locale.ROOT)
            val titleLower = item.title.lowercase(Locale.ROOT)
            val aliasHit = item.aliases.any { it.contains(q) }
            when {
                trigLower.startsWith(q) || titleLower.startsWith(q) -> exactAndPrefix.add(item)
                trigLower.contains(q) || titleLower.contains(q) ||
                    item.subtitle.lowercase(Locale.ROOT).contains(q) || aliasHit -> substringMatches.add(item)
            }
        }
        return (exactAndPrefix + substringMatches).distinctBy { it.trigger }.take(limit)
    }

    fun applyMentionSelection(currentText: String, suggestion: MentionSuggestion): String {
        val match = ACTIVE_AT_REGEX.find(currentText) ?: return "$currentText@${suggestion.trigger} "
        val prefix = currentText.substring(0, match.range.first)
        val leadingSpace = match.value.takeWhile { it.isWhitespace() }
        return "$prefix$leadingSpace@${suggestion.trigger} "
    }

    /**
     * Parses `@Tag` triggers from a user prompt (e.g. `@WhatsApp Samar ko hi bhejo`,
     * `@DeepResearch Android 16 features`) while preserving ordinary emails untouched.
     */
    fun parsePromptMentions(
        context: Context? = null,
        prompt: String,
        pluginsOverride: List<IshaPluginSpec>? = null
    ): ParsedMentionPrompt {
        val trimmed = prompt.trim()
        if (!trimmed.contains("@")) {
            return ParsedMentionPrompt(trimmed, emptyList(), emptySet(), emptyList())
        }

        val catalog = getCatalog(context, pluginsOverride)
        val byKey = linkedMapOf<String, MentionSuggestion>()
        for (item in catalog) {
            byKey[item.trigger.lowercase(Locale.ROOT)] = item
            byKey[item.title.lowercase(Locale.ROOT).replace(" ", "")] = item
            for (alias in item.aliases) {
                byKey.putIfAbsent(alias.lowercase(Locale.ROOT), item)
            }
        }

        val tagRegex = Regex("""(^|\s)@([A-Za-z0-9_-]{2,32})\b""")
        val matched = mutableListOf<MentionSuggestion>()
        val cleanedBuilder = StringBuilder()
        var lastIndex = 0

        for (m in tagRegex.findAll(trimmed)) {
            val token = m.groupValues[2].lowercase(Locale.ROOT)
            val resolved = byKey[token] ?: continue
            matched.add(resolved)
            val tokenStart = m.range.first + m.groupValues[1].length
            cleanedBuilder.append(trimmed, lastIndex, tokenStart)
            // Keep semantic hint in text only if the tag itself carries the target app/subject meaningfully
            lastIndex = m.range.last + 1
        }
        cleanedBuilder.append(trimmed, lastIndex, trimmed.length)

        val forced = linkedSetOf<String>()
        val directives = mutableListOf<String>()
        val triggers = mutableListOf<String>()
        for (item in matched.distinctBy { it.trigger }) {
            triggers.add(item.trigger)
            forced.addAll(item.forcedTools)
            if (item.promptDirective.isNotBlank()) {
                directives.add(item.promptDirective)
            }
        }

        val cleanedText = cleanedBuilder.toString().replace(Regex("\\s+"), " ").trim()
        val finalCleaned = cleanedText.ifBlank {
            // User sent bare "@Briefing" or "@Weather" without extra words
            triggers.joinToString(" ")
        }
        return ParsedMentionPrompt(
            cleanedPrompt = finalCleaned,
            matchedTriggers = triggers,
            forcedTools = forced,
            skillDirectives = directives
        )
    }
}
