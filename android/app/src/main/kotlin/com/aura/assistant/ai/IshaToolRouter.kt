package com.aura.assistant.ai

import com.aura.assistant.brain.IntentRouter
import com.google.gson.JsonArray
import java.util.regex.Pattern

/**
 * ⚡ Domain-Based Intent Tool Router for ISHA.
 *
 * Drastically cuts TTFT (Time-to-First-Token) and payload size:
 * - Pure conversation ("Hello", "Kaise ho", "Explain X", jokes, poetry) ➔ Returns NULL (0 Tools, <1KB payload).
 * - Complaints ("torch kharab hai", "awaz nahi aa rahi") ➔ Suppresses toggle tools via IntentRouter guard.
 * - Direct Screen Perception (when image is attached without interactive UI command) ➔ Returns NULL (0 Tools).
 * - Specific Action Intents ➔ Returns ONLY matched domain tools (~4-15 tools).
 * - Multi-Step Chained Intents ("aur", "phir", "then") ➔ Returns union of matched domain tools (~8-28 tools) instead of dumping all 112 tools.
 */
object IshaToolRouter {

    // ── 1. Domain Tool Bundles ───────────────────────────────────────────────────

    val MEDIA_TOOLS = setOf(
        "play_youtube",
        "play_media",
        "media_control",
        "youtube_interact",
        "spotify_control",
        "clear_youtube_history"
    )

    val HARDWARE_TOOLS = setOf(
        "toggle_flashlight",
        "set_volume",
        "set_brightness",
        "toggle_wifi",
        "toggle_bluetooth",
        "manage_bluetooth_assistant",
        "toggle_hotspot",
        "toggle_dark_mode",
        "set_dnd",
        "lock_device",
        "unlock_device",
        "open_system_settings",
        "press_system_key"
    )

    val COMMS_TOOLS = setOf(
        "make_call",
        "accept_call",
        "decline_call",
        "identify_caller",
        "send_sms",
        "read_recent_sms",
        "read_notifications",
        "clear_notifications",
        "send_whatsapp",
        "send_whatsapp_media",
        "delete_whatsapp_media",
        "type_message",
        "type_text",
        "chat_on_whatsapp",
        "start_continuous_chat",
        "stop_continuous_chat",
        "whatsapp_post_status",
        "whatsapp_trigger_backup",
        "whatsapp_open_settings",
        "share_media",
        "query_contact",
        "manage_contacts",
        "get_contacts_list",
        "remember_contact",
        "get_recent_calls",
        "read_screen_text",
        "send_email",
        "schedule_message_task",
        "toggle_message_announcements"
    )

    val SCREEN_INTERACTIVE_TOOLS = setOf(
        "read_screen_text",
        "get_screen_context",
        "screen_tap",
        "find_and_tap",
        "screen_scroll",
        "take_screenshot",
        "dismiss_screen_popups",
        "show_recent_media",
        "share_media",
        "get_clipboard_text",
        "set_clipboard",
        "unlock_device",
        "press_system_key",
        "autonomous_ui_action",
        "universal_app_control",
        "analyze_screen_vision",
        "discover_installed_apps",
        "list_app_workflows",
        "cross_app_workflow"
    )

    val MCP_META_TOOLS = setOf(
        "list_mcp_servers",
        "sync_mcp_server"
    )

    val VIDEO_STUDIO_TOOLS = setOf(
        "list_device_videos",
        "edit_video"
    )

    val TIME_PRODUCTIVITY_TOOLS = setOf(
        "create_alarm",
        "create_reminder",
        "schedule_message_task",
        "set_timer",
        "get_current_time",
        "add_calendar_event",
        "create_quick_note",
        "calculate",
        "remember_fact",
        "recall_memory", "forget_fact",
        "teach_command_rule"
    )

    val SYSTEM_DIAGNOSTICS_TOOLS = setOf(
        "jarvis_status_briefing",
        "get_daily_briefing",
        "get_battery_status",
        "get_storage_space",
        "get_media_storage_stats",
        "get_running_apps",
        "organize_gallery",
        "check_device_health",
        "check_internet_speed",
        "get_wifi_networks",
        "get_device_connectivity_and_usage",
        "read_notifications",
        "clear_notifications",
        "search_files",
        "delete_file",
        "empty_recycle_bin",
        "check_app_update",
        "set_navigation_mode",
        "manage_app_storage"
    )

    val APPS_NAV_TOOLS = setOf(
        "open_app",
        "perform_app_action",
        "universal_app_control",
        "discover_installed_apps",
        "list_app_workflows",
        "install_store_app",
        "open_camera",
        "navigate_maps",
        "google_maps",
        "get_location",
        "emergency_sos",
        "play_siren",
        "stop_siren",
        "dispatch_remote_command",
        "run_named_routine"
    )

    val WEB_TOOLS = setOf(
        "search_internet",
        "get_weather",
        "web_search",
        "get_latest_news",
        "clear_chrome_history",
        "browser_control"
    )

    val EVERYDAY_COMMERCE_SOCIAL_TOOLS = setOf(
        "instagram_like_post",
        "instagram_comment_post",
        "instagram_send_dm",
        "instagram_post_story",
        "instagram_navigate",
        "instagram_user_action",
        "facebook_control",
        "social_share_to_app",
        "telegram_action",
        "twitter_control",
        "snapchat_control",
        "food_delivery_control",
        "ride_booking_control",
        "shopping_control",
        "upi_payment_control",
        "cross_app_workflow"
    )

    val CODE_AND_FILE_TOOLS = setOf(
        "write_local_file",
        "open_local_file",
        "execute_code",
        "synthesize_action"
    )

    // ── 2. Live Voice Core Tools (Lean Setup for Gemini Live WebSocket) ──────────
    val LIVE_VOICE_CORE_TOOLS = setOf(
        "remember_fact", "recall_memory", "forget_fact",
        "create_reminder",
        "schedule_message_task",
        "run_named_routine",
        "dispatch_remote_command",
        "open_app",
        "make_call",
        "accept_call",
        "decline_call",
        "identify_caller",
        "send_whatsapp",
        "chat_on_whatsapp",
        "type_message",
        "stop_continuous_chat",
        "toggle_flashlight",
        "set_volume",
        "set_brightness",
        "toggle_wifi",
        "toggle_bluetooth",
        "manage_bluetooth_assistant",
        "toggle_hotspot",
        "play_media",
        "play_youtube",
        "create_alarm",
        "set_timer",
        "get_current_time",
        "get_battery_status",
        "search_internet",
        "get_weather",
        "read_screen_text",
        "write_local_file",
        "open_local_file",
        "unlock_device",
        "lock_device",
        "open_system_settings",
        "screen_tap",
        // JARVIS Duplex Audio Core Additions
        "jarvis_status_briefing",
        "take_screenshot",
        "get_screen_context",
        "find_and_tap",
        "screen_scroll",
        "press_system_key",
        "media_control",
        "set_dnd",
        "open_camera",
        "read_notifications",
        "check_device_health",
        "clear_notifications",
        "read_recent_sms"
    )

    /**
     * Checks if a tool is supported in Gemini Live Duplex Audio session.
     */
    fun isToolSupportedInLiveVoice(toolName: String): Boolean {
        return toolName in LIVE_VOICE_CORE_TOOLS
    }

    // ── 3. Regex Patterns for Instant Intent Classification (<1ms) ───────────────

    private val CHAINING_PATTERN = Pattern.compile(
        "\\b(aur|aut|then|uske baad|phir|fir|also|dono|teeno|and|pehle.*phir|pehle.*fir)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val MEDIA_PATTERN = Pattern.compile(
        "\\b(song|gana|gaana|music|geet|play|baja|bajao|chala|chalao|youtube|spotify|shorts|short|subscribe|like video|skip ad|video|volume badhao|volume kam|pause|resume|next song)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val EXPLICIT_MUSIC_OR_PLAYBACK_PATTERN = Pattern.compile(
        "\\b(song|gana|gaana|music|geet|play|baja|bajao|chala|chalao|youtube|yt|spotify|shorts|short|subscribe|like video|skip ad|pause|resume|next song)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val CREATIVE_WRITING_ONLY_PATTERN = Pattern.compile(
        "\\b(title|titles|caption|captions|script|ideas|suggest|joke|jokes|chutkula|story|kahani|shayari|poem|kavita|quote|quotes)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val EXPLICIT_MEDIA_CONTROL_PATTERN = Pattern.compile(
        "\\b(play|baja|bajao|chala|chalao|youtube|spotify|pause|resume|next song|skip|like video|subscribe|shorts|short)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val HARDWARE_PATTERN = Pattern.compile(
        "\\b(torch|flashlight|wifi|wi-fi|bluetooth|earbud|earbuds|buds|earphone|earphones|airpods|headset|headphone|headphones|tws|neckband|default assistant|digital assistant|gemini|hotspot|dark mode|dnd|silent|vibrate|volume|brightness|lock|unlock|screen on|screen jalao|lock kholo|pin daalo|pin dalo|pattern daalo|pattern dalo|switch on|switch off|chalu|band kar|on kar|off kar|navigation mode|settings)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val UNLOCK_PATTERN = Pattern.compile(
        "\\b(unlock|screen on|screen jalao|lock kholo|kholo lock|lock open|pin daalo|pin dalo|pattern daalo|pattern dalo|enter pin|enter pattern|screen wake|wake screen|wake up|screen jagao)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val COMMS_PATTERN = Pattern.compile(
        "\\b(call|dial|whatsapp|whatsap|message|msg|sms|recent sms|email|mail|bhejo|bhej|send|share|text|kaat do|uthalo|contact|number|kiska|caller|spam|unknown|identify|pehechan|pahchan|reply|jawab|baat|baatein|likho|kaho|kah do|unse|unhe|usse|continuous|continue|continues|kya bola|kya likha|kya aaya|kya bheja|pucho|poocho|notification|notifications|clear notification|clear notifications|saaf kardo|status lagao|backup|inbox)\\b|\\b(?:phone\\s+(?:kar|karo|lagao|laga|mila|aaya|uthalo|uthao|kaat|kaato|number|pe)|kiska\\s+phone|chat\\s+(?:kar|karo|on|shuru|band|kholo|dekho|padho)|(?:se|par)\\s+chat|chatting)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val WHATSAPP_ONLY_PATTERN = Pattern.compile(
        "\\b(whatsapp|whatsap|chat|status lagao|backup|type_message|type_text|share|bhejo|send)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val CALL_PATTERN = Pattern.compile(
        "\\b(call|dial|caller|spam|unknown|identify|pehechan|pahchan|kaat do|uthalo|recent calls)\\b|\\b(?:phone\\s+(?:kar|karo|lagao|laga|mila|aaya|uthalo|uthao|kaat|kaato)|kiska\\s+phone)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val SMS_EMAIL_NOTIF_PATTERN = Pattern.compile(
        "\\b(sms|recent sms|email|mail|inbox|notification|notifications|clear notification|clear notifications|announce|announcement|announcements)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val TIME_PATTERN = Pattern.compile(
        "\\b(alarm|timer|time|samay|kitne baje|remind|reminder|calendar|meeting|schedule|scheduled|wish|birthday|midnight|aadhi raat|note|calculator|hisaab|calculate|yaad rakhna|remember|recall|teach|rule)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val FILE_PATTERN = Pattern.compile(
        "\\b(file|files|folder|documents|downloads|sdcard|storage/emulated|pdf|txt|html|recycle|trash|delete_file|search_files|write_local_file|open_local_file)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val DIAGNOSTICS_PATTERN = Pattern.compile(
        "\\b(battery|percentage|charge|charging|storage|space|ram|clean|photos count|videos count|internet speed|update|version|naya update|status report|briefing|daily briefing|hud|jarvis|diagnostics|device health|system report|phone status|wifi status|wifi name|wifi ka naam|bluetooth status|data usage|kitna data|hotspot status|connected devices|status batao|manage storage|running apps|background apps|gallery organize|organize gallery|sort gallery|youtube history|watch history|search history|chrome history)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val APPS_NAV_PATTERN = Pattern.compile(
        "\\b(open|kholo|khol|launch|install|play store|map|maps|rasta|location|kahan hai|direction|camera|photo khicho|selfie|sos|emergency|siren|routine|dusre phone|dusra phone|other phone|samsung|lava|installed|discover apps|discover_installed_apps|universal_app_control|list_app_workflows|workflow|workflows|universal controller)\\b|\\bapps?\\s+installed\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val MAPS_LOCATION_PATTERN = Pattern.compile(
        "\\b(map|maps|google maps|rasta|location|kahan hai|direction|directions|navigate|navigation)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val EMERGENCY_SIREN_PATTERN = Pattern.compile(
        "\\b(sos|emergency|siren|police|ambulance|danger|bacaho|bachao)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val REMOTE_ROUTINE_PATTERN = Pattern.compile(
        "\\b(routine|dusre phone|dusra phone|other phone|second phone|phone a|phone b|remote command|dispatch_remote_command|run_named_routine)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val CAMERA_LAUNCH_PATTERN = Pattern.compile(
        "\\b(camera|selfie|photo khicho|photo kheench|snap photo)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val STORE_INSTALL_PATTERN = Pattern.compile(
        "\\b(install|play store|download app)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val WEB_PATTERN = Pattern.compile(
        "\\b(search|google|dhoondo|pata karo|latest news|news|khabar|samachar|today news|weather|mausam|mosam|forecast|barish|rain|temperature|hawa|chrome|chrome history|browser|url|tab|incognito|bookmark|gold|silver|sona|chandi|petrol|diesel|cng|rate|price|bhav|mandi|cost|cricket|score|match|ipl|sensex|nifty|bitcoin|crypto|dollar|rupee|exchange rate|train|flight|pnr|meaning|matlab)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val EVERYDAY_COMMERCE_SOCIAL_PATTERN = Pattern.compile(
        "\\b(instagram|insta|reel|reels|dm|facebook|fb|snapchat|snap|spotlight|youtube|yt|follow|unfollow|subscribe|like|likes|comment|comments|profile|id search|id open|telegram|twitter|tweet|zomato|swiggy|khana|food|order track|uber|ola|rapido|cab|ride|book ride|amazon|flipkart|shopping|product|cart|gpay|phonepe|paytm|upi|qr scan|scan qr|paise bhejo|send money|bank balance|workflow)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val SCREEN_INTERACTIVE_PATTERN = Pattern.compile(
        "\\b(tap|tap on|click|click kar|touch|scroll|scroll down|scroll up|swipe|screenshot|screen shot|screen capture|popup|ad hatao|skip ad|dismiss|dialog|clipboard|button dabao|dabao|daba do|back jao|go back|home screen|home jao|recent apps|recents|notification bar|notifications|piche jao|screen dekho|screen par|inspect|ui elements|universal_app_control|analyze_screen_vision|ai vision|vision se|screen samjho)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val MCP_META_PATTERN = Pattern.compile(
        "\\b(mcp|connector|connectors|remote tool|remote tools|sync_mcp_server|list_mcp_servers)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val VIDEO_STUDIO_PATTERN = Pattern.compile(
        "\\b(trim video|cut video|video trim|video studio|mute video|video audio|text overlay|burn.*caption|slow motion|render video|list_device_videos|edit_video|latest video|gallery.*video|device videos?)\\b|\\b(?:phone|device|mere|apne|sabhi|saare|all|recent).*\\bvideos?\\b|\\bvideos?\\b.*\\b(?:list|dikhao|batao|hain?|check|edit\\s+(?:karo|kar\\s*do|kardo|karna)|trim\\s+(?:karo|kar\\s*do|kardo))\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val EXPLICIT_VIDEO_EDIT_ACTION_PATTERN = Pattern.compile(
        "\\b(trim|cut|mute|overlay|speed|render|edit_video|list_device_videos|video studio)\\b|\\b(?:edit\\s+(?:karo|kar\\s*do|kardo))\\b|\\bvideos?\\s+(?:list|dikhao|batao)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val CODE_AND_FILE_PATTERN = Pattern.compile(
        "\\b(html|file|save|write.*file|code|script|banao.*file|chrome.*open|calculator.*html|run.*code|execute|synthesize|self heal|macro|widget|calculator banao|game banao)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val FOLLOW_UP_PATTERN = Pattern.compile(
        "\\b(kya kya|kya bacha|aur kya|aur batao|aur dikhao|sab dikhao|list dikhao|kaun kaun|kaunsa|kaun sa|isse|isse bhi|isko|unko|inhe|inko|use|ise|iska|uska|unka|unse|wahi|wohi|phir|fir|delete karo|hatao|band karo|cancel karo|remove karo|clear karo|check karo|dekh kar|konsa|kon sa|kisko|kise|karo play|play karo|dobara|dubara|phir se|fir se|ek baar aur|replay|try again)\\b",
        Pattern.CASE_INSENSITIVE
    )

    private val FILE_DOMAIN_TOOLS = setOf(
        "search_files", "write_local_file", "open_local_file", "delete_file", "empty_recycle_bin"
    )
    private val APPS_CORE_ROUTING_TOOLS = setOf(
        "open_app", "perform_app_action", "universal_app_control", "discover_installed_apps", "list_app_workflows"
    )
    private val MAPS_ROUTING_TOOLS = setOf("navigate_maps", "google_maps", "get_location")
    private val EMERGENCY_ROUTING_TOOLS = setOf("emergency_sos", "play_siren", "stop_siren")
    private val REMOTE_ROUTINE_ROUTING_TOOLS = setOf("dispatch_remote_command", "run_named_routine")
    private val HEALTH_DIAG_ROUTING_TOOLS = setOf(
        "get_battery_status", "get_storage_space", "get_media_storage_stats",
        "get_running_apps", "check_device_health", "jarvis_status_briefing",
        "get_daily_briefing", "check_app_update"
    )
    private val NET_DIAG_ROUTING_TOOLS = setOf(
        "get_wifi_networks", "get_device_connectivity_and_usage", "check_internet_speed", "set_navigation_mode"
    )
    private val WHATSAPP_ROUTING_TOOLS = setOf(
        "send_whatsapp", "send_whatsapp_media", "delete_whatsapp_media",
        "type_message", "type_text", "chat_on_whatsapp",
        "start_continuous_chat", "stop_continuous_chat",
        "whatsapp_post_status", "whatsapp_trigger_backup", "whatsapp_open_settings",
        "share_media", "query_contact", "manage_contacts", "get_contacts_list",
        "remember_contact", "schedule_message_task", "read_screen_text"
    )
    private val CALL_ROUTING_TOOLS = setOf(
        "make_call", "accept_call", "decline_call", "identify_caller", "get_recent_calls",
        "query_contact", "manage_contacts", "get_contacts_list", "remember_contact"
    )
    private val SMS_EMAIL_NOTIF_ROUTING_TOOLS = setOf(
        "send_sms", "read_recent_sms", "send_email",
        "read_notifications", "clear_notifications", "toggle_message_announcements"
    )

    /**
     * Resolves the minimal, deterministic set of tool names needed for a prompt.
     * Used by both [routeToolsForPrompt] and prompt builders to keep token counts small.
     */
    fun resolveToolNamesForPrompt(
        prompt: String,
        hasImage: Boolean = false,
        hasPendingToolTurn: Boolean = false,
        recentTools: List<String> = emptyList(),
        recentUserPrompts: List<String> = emptyList(),
        context: android.content.Context? = null
    ): Set<String> {
        val rawClean = prompt
            .substringBefore("\n\n[Decisions from this chat]")
            .substringBefore("\n\n[Active Screen Context]")
            .substringBefore("\n\n[Relevant Past Conversation Context]")
            .trim()
        if (rawClean.isEmpty()) return emptySet()
        val mentionParse = com.aura.assistant.brain.IshaUnifiedCommandHub.parsePromptMentions(context, rawClean)
        val effectiveRawPrompt = mentionParse.cleanedPrompt.ifBlank { rawClean }
        val repairedPrompt = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(effectiveRawPrompt, recentUserPrompts)
        val clean = com.aura.assistant.brain.IshaSpeechCorrector.normalizeForRouting(repairedPrompt)
            .ifBlank { effectiveRawPrompt }

        // 1. Direct Multimodal Screen / Camera Perception (unless explicit @ mention requested tools):
        if (hasImage && mentionParse.forcedTools.isEmpty() && !SCREEN_INTERACTIVE_PATTERN.matcher(clean).find() && !COMMS_PATTERN.matcher(clean).find()) {
            return emptySet()
        }

        // 2. Canonical Complaint Guard (e.g. "torch kharab hai", "awaz nahi aa rahi"):
        // Never attach hardware/media/comms toggles on complaints unless explicit read/web/diagnostics requested.
        val isComplaint = IntentRouter.isComplaintOrProblem(clean)

        // 3. Domain Intent Matching (Focused sub-bundles keep tool count sharp: ~2-16 tools vs 40-50)
        val selectedNames = mutableSetOf<String>()
        if (mentionParse.forcedTools.isNotEmpty() && !isComplaint) {
            selectedNames.addAll(mentionParse.forcedTools)
        }

        val isCreativeVideoPrompt = CREATIVE_WRITING_ONLY_PATTERN.matcher(clean).find() &&
            !EXPLICIT_MEDIA_CONTROL_PATTERN.matcher(clean).find()
        val hasExplicitVideoEditAction = EXPLICIT_VIDEO_EDIT_ACTION_PATTERN.matcher(clean).find()
        val isVideoStudioTask = !isComplaint && (!isCreativeVideoPrompt || hasExplicitVideoEditAction) &&
            VIDEO_STUDIO_PATTERN.matcher(clean).find()
        if (isVideoStudioTask) {
            selectedNames.addAll(VIDEO_STUDIO_TOOLS)
        }
        val shouldAttachMedia = !isComplaint && !isCreativeVideoPrompt &&
            MEDIA_PATTERN.matcher(clean).find() &&
            (!isVideoStudioTask || EXPLICIT_MUSIC_OR_PLAYBACK_PATTERN.matcher(clean).find())
        if (shouldAttachMedia) {
            selectedNames.addAll(MEDIA_TOOLS)
        }
        if (!isComplaint && (HARDWARE_PATTERN.matcher(clean).find() || UNLOCK_PATTERN.matcher(clean).find())) {
            selectedNames.addAll(HARDWARE_TOOLS)
        }
        val isWhatsappOpen = try {
            com.aura.assistant.IshaAccessibilityService.instance?.isWhatsappChatOpen() == true
        } catch (_: Exception) { false }
        if ((!isComplaint && COMMS_PATTERN.matcher(clean).find()) || isWhatsappOpen) {
            val isWaMatch = WHATSAPP_ONLY_PATTERN.matcher(clean).find() || isWhatsappOpen
            val isCallMatch = CALL_PATTERN.matcher(clean).find()
            val isSmsOrMailMatch = SMS_EMAIL_NOTIF_PATTERN.matcher(clean).find()
            if (isWaMatch) selectedNames.addAll(WHATSAPP_ROUTING_TOOLS)
            if (isCallMatch) selectedNames.addAll(CALL_ROUTING_TOOLS)
            if (isSmsOrMailMatch) selectedNames.addAll(SMS_EMAIL_NOTIF_ROUTING_TOOLS)
            if (!isWaMatch && !isCallMatch && !isSmsOrMailMatch) {
                selectedNames.addAll(WHATSAPP_ROUTING_TOOLS)
                selectedNames.addAll(CALL_ROUTING_TOOLS)
            }
        }
        if (TIME_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(TIME_PRODUCTIVITY_TOOLS)
        }
        val isPureVideoEditPath = isVideoStudioTask &&
            !clean.contains(Regex("\\b(txt|pdf|html|documents|downloads|recycle|trash|search_files|write_local_file|open_local_file)\\b", RegexOption.IGNORE_CASE))
        if (!isPureVideoEditPath && FILE_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(FILE_DOMAIN_TOOLS)
        }
        if (DIAGNOSTICS_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(HEALTH_DIAG_ROUTING_TOOLS)
            if (clean.contains(Regex("\\b(wifi|wi-fi|bluetooth|hotspot|data|internet|network|speed|navigation)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.addAll(NET_DIAG_ROUTING_TOOLS)
            }
            if (clean.contains(Regex("\\b(gallery|organize|sort|recycle)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.add("organize_gallery")
                selectedNames.add("empty_recycle_bin")
            }
            if (clean.contains(Regex("\\b(manage storage|app storage|cache)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.add("manage_app_storage")
            }
            if (clean.contains(Regex("\\b(notification|notifications)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.add("read_notifications")
                selectedNames.add("clear_notifications")
            }
            if (clean.contains(Regex("\\b(youtube|chrome|watch history|search history)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.add("clear_youtube_history")
                selectedNames.add("clear_chrome_history")
            }
        }
        if (!isComplaint && APPS_NAV_PATTERN.matcher(clean).find()) {
            val isNegativeOpenOnly = clean.contains(Regex("\\bopen\\s+mat\\s+(?:kar|karna|kro|karo)\\b", RegexOption.IGNORE_CASE))
            if (!isNegativeOpenOnly) {
                selectedNames.addAll(APPS_CORE_ROUTING_TOOLS)
            }
            if (MAPS_LOCATION_PATTERN.matcher(clean).find()) selectedNames.addAll(MAPS_ROUTING_TOOLS)
            if (CAMERA_LAUNCH_PATTERN.matcher(clean).find()) selectedNames.add("open_camera")
            if (STORE_INSTALL_PATTERN.matcher(clean).find()) selectedNames.add("install_store_app")
            if (EMERGENCY_SIREN_PATTERN.matcher(clean).find()) selectedNames.addAll(EMERGENCY_ROUTING_TOOLS)
            if (REMOTE_ROUTINE_PATTERN.matcher(clean).find()) selectedNames.addAll(REMOTE_ROUTINE_ROUTING_TOOLS)
        }
        if (WEB_PATTERN.matcher(clean).find() || IntentRouter.isLiveWebInfoQuery(clean)) {
            selectedNames.addAll(WEB_TOOLS)
        }
        if (!isComplaint && EVERYDAY_COMMERCE_SOCIAL_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(EVERYDAY_COMMERCE_SOCIAL_TOOLS)
            selectedNames.add("universal_app_control")
            selectedNames.add("analyze_screen_vision")
            if (clean.contains(Regex("\\b(youtube|yt|shorts|subscribe)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.add("youtube_interact")
            }
            if (clean.contains(Regex("\\b(whatsapp|share|bhej|bhejo|send)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.add("send_whatsapp")
            }
        }
        if (SCREEN_INTERACTIVE_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(SCREEN_INTERACTIVE_TOOLS)
        }
        if (CODE_AND_FILE_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(CODE_AND_FILE_TOOLS)
            if (clean.contains(Regex("\\b(file|documents|downloads|save|folder)\\b", RegexOption.IGNORE_CASE))) {
                selectedNames.addAll(FILE_DOMAIN_TOOLS)
            }
        }
        if (MCP_META_PATTERN.matcher(clean).find()) {
            selectedNames.addAll(MCP_META_TOOLS)
        }
        if (!isComplaint) {
            try {
                selectedNames.addAll(com.aura.assistant.plugins.McpClientManager.matchToolsForPrompt(context, clean))
            } catch (_: Throwable) {}
        }

        // Cross-domain status bridge: only network/health status tools, never file/gallery/remote clutter
        if (clean.contains(Regex("\\b(status|connected|usage|naam|name|kiska|kitna|kitni)\\b", RegexOption.IGNORE_CASE)) &&
            clean.contains(Regex("\\b(wifi|wi-fi|bluetooth|hotspot|data|battery|storage|network)\\b", RegexOption.IGNORE_CASE))) {
            selectedNames.addAll(HEALTH_DIAG_ROUTING_TOOLS)
            selectedNames.addAll(NET_DIAG_ROUTING_TOOLS)
        }

        // 4. Contextual Continuity & Follow-Up Resolution (Anaphora / Ellipsis):
        val isFollowUp = FOLLOW_UP_PATTERN.matcher(clean).find()
        val isShortEllipsis = clean.split(Regex("\\s+")).size <= 3

        if (selectedNames.isEmpty() && !isComplaint && (isFollowUp || (hasPendingToolTurn && isShortEllipsis))) {
            for (t in recentTools) {
                when {
                    MEDIA_TOOLS.contains(t) -> selectedNames.addAll(MEDIA_TOOLS)
                    HARDWARE_TOOLS.contains(t) -> selectedNames.addAll(HARDWARE_TOOLS)
                    COMMS_TOOLS.contains(t) -> selectedNames.addAll(COMMS_TOOLS)
                    TIME_PRODUCTIVITY_TOOLS.contains(t) -> selectedNames.addAll(TIME_PRODUCTIVITY_TOOLS)
                    SYSTEM_DIAGNOSTICS_TOOLS.contains(t) -> selectedNames.addAll(SYSTEM_DIAGNOSTICS_TOOLS)
                    APPS_NAV_TOOLS.contains(t) -> selectedNames.addAll(APPS_NAV_TOOLS)
                    WEB_TOOLS.contains(t) -> selectedNames.addAll(WEB_TOOLS)
                    EVERYDAY_COMMERCE_SOCIAL_TOOLS.contains(t) -> selectedNames.addAll(EVERYDAY_COMMERCE_SOCIAL_TOOLS)
                    SCREEN_INTERACTIVE_TOOLS.contains(t) -> selectedNames.addAll(SCREEN_INTERACTIVE_TOOLS)
                    CODE_AND_FILE_TOOLS.contains(t) -> selectedNames.addAll(CODE_AND_FILE_TOOLS)
                    VIDEO_STUDIO_TOOLS.contains(t) -> selectedNames.addAll(VIDEO_STUDIO_TOOLS)
                }
            }

            if (selectedNames.isEmpty()) {
                for (prevPrompt in recentUserPrompts.reversed()) {
                    val prevClean = com.aura.assistant.brain.IshaSpeechCorrector.normalizeForRouting(prevPrompt.trim())
                        .ifBlank { prevPrompt.trim() }
                    if (TIME_PATTERN.matcher(prevClean).find()) selectedNames.addAll(TIME_PRODUCTIVITY_TOOLS)
                    if (HARDWARE_PATTERN.matcher(prevClean).find()) selectedNames.addAll(HARDWARE_TOOLS)
                    if (COMMS_PATTERN.matcher(prevClean).find()) selectedNames.addAll(COMMS_TOOLS)
                    if (MEDIA_PATTERN.matcher(prevClean).find()) selectedNames.addAll(MEDIA_TOOLS)
                    if (DIAGNOSTICS_PATTERN.matcher(prevClean).find()) selectedNames.addAll(SYSTEM_DIAGNOSTICS_TOOLS)
                    if (APPS_NAV_PATTERN.matcher(prevClean).find()) selectedNames.addAll(APPS_NAV_TOOLS)
                    if (WEB_PATTERN.matcher(prevClean).find()) selectedNames.addAll(WEB_TOOLS)
                    if (selectedNames.isNotEmpty()) break
                }
            }

            if (selectedNames.isEmpty() && isFollowUp) {
                selectedNames.addAll(TIME_PRODUCTIVITY_TOOLS)
                selectedNames.addAll(HARDWARE_TOOLS)
                selectedNames.addAll(COMMS_TOOLS)
                selectedNames.addAll(SYSTEM_DIAGNOSTICS_TOOLS)
            }
        }

        // 5. Pure Conversation / Greetings / Complaints / QA -> emptySet() (0 Tools)
        if (selectedNames.isEmpty()) {
            return emptySet()
        }

        // 6. Chained Action Union (WITHOUT exploding to all 112 tools on Hindi "aur"!)
        // If chaining keywords ("aur", "phir", "then") appear AND tools matched, include open_app/screen_context
        // if interactive chaining is likely, keeping total schema lean (~6-25 tools instead of ~165KB/112 tools).
        if (CHAINING_PATTERN.matcher(clean).find()) {
            if ("take_screenshot" in selectedNames || "open_camera" in selectedNames) {
                selectedNames.addAll(setOf("send_whatsapp_media", "share_media"))
            }
            if ("write_local_file" in selectedNames) {
                selectedNames.add("open_local_file")
            }
        }

        return try {
            com.aura.assistant.plugins.IshaPluginManager.filterEnabledToolNames(context, selectedNames)
        } catch (_: Throwable) {
            selectedNames
        }
    }

    /**
     * Determines the optimal, minimal set of tool declarations for a given prompt.
     */
    fun routeToolsForPrompt(
        prompt: String,
        hasImage: Boolean = false,
        hasPendingToolTurn: Boolean = false,
        recentTools: List<String> = emptyList(),
        recentUserPrompts: List<String> = emptyList(),
        context: android.content.Context? = null
    ): JsonArray? {
        val selectedNames = resolveToolNamesForPrompt(
            prompt = prompt,
            hasImage = hasImage,
            hasPendingToolTurn = hasPendingToolTurn,
            recentTools = recentTools,
            recentUserPrompts = recentUserPrompts,
            context = context
        )
        if (selectedNames.isEmpty()) return null
        return IshaToolRegistry.getSpecificToolDeclarations(selectedNames, context)
    }
}
