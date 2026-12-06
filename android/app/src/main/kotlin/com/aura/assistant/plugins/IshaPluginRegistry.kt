package com.aura.assistant.plugins

import android.Manifest
import android.os.Build

/**
 * Central catalog of all real plugins backed by genuinely implemented ISHA modules.
 * Core AI memory/calculator/code tools remain always active outside user-disabled app plugins.
 */
object IshaPluginRegistry {

    private val plugins: List<IshaPluginSpec> = listOf(
        IshaPluginSpec(
            id = "whatsapp",
            name = "WhatsApp",
            category = "Communication",
            subtitle = "Messages, scheduled wishes & reply flow",
            description = "Send direct messages, pre-filled scheduled wishes, media shares, and accessibility-assisted WhatsApp conversations.",
            iconKey = "whatsapp",
            supportedLayers = listOf(
                ControlLayer.INTENTS_DEEP_LINKS,
                ControlLayer.ACCESSIBILITY_AUTOMATION,
                ControlLayer.AI_VISION_SCREEN
            ),
            preferredLayer = ControlLayer.INTENTS_DEEP_LINKS,
            requiredPackages = listOf("com.whatsapp", "com.whatsapp.w4b"),
            requiredPermissions = listOf(Manifest.permission.READ_CONTACTS),
            requiresAccessibility = true,
            toolNames = setOf(
                "send_whatsapp",
                "send_whatsapp_media",
                "chat_on_whatsapp",
                "start_continuous_chat",
                "stop_continuous_chat",
                "type_message",
                "type_text",
                "whatsapp_post_status",
                "whatsapp_trigger_backup",
                "whatsapp_open_settings",
                "clear_whatsapp_chat"
            )
        ),
        IshaPluginSpec(
            id = "phone_contacts",
            name = "Phone & Contacts",
            category = "Communication",
            subtitle = "Calls, SMS, caller ID & contacts",
            description = "Native Android Telecom calling, DoT/directory caller identification, SMS sending & reading, and contact lookup.",
            iconKey = "phone",
            supportedLayers = listOf(
                ControlLayer.NATIVE_ANDROID_API,
                ControlLayer.INTENTS_DEEP_LINKS
            ),
            preferredLayer = ControlLayer.NATIVE_ANDROID_API,
            requiredPermissions = listOf(
                Manifest.permission.CALL_PHONE,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG
            ),
            toolNames = setOf(
                "make_call",
                "accept_call",
                "decline_call",
                "identify_caller",
                "send_sms",
                "read_recent_sms",
                "query_contact",
                "manage_contacts",
                "get_contacts_list",
                "remember_contact",
                "get_recent_calls",
                "emergency_sos",
                "play_siren",
                "stop_siren"
            )
        ),
        IshaPluginSpec(
            id = "calendar_scheduler",
            name = "Calendar & Scheduler",
            category = "Productivity",
            subtitle = "Alarms, reminders, events & scheduled wishes",
            description = "Persistent alarms, exact scheduled message tasks, local reminders, calendar events, and quick notes.",
            iconKey = "calendar",
            supportedLayers = listOf(ControlLayer.NATIVE_ANDROID_API),
            preferredLayer = ControlLayer.NATIVE_ANDROID_API,
            requiredPermissions = listOf(
                Manifest.permission.READ_CALENDAR,
                Manifest.permission.WRITE_CALENDAR
            ),
            toolNames = setOf(
                "create_alarm",
                "set_timer",
                "create_reminder",
                "schedule_message_task",
                "add_calendar_event",
                "get_current_time",
                "run_named_routine",
                "create_quick_note"
            )
        ),
        IshaPluginSpec(
            id = "device_control",
            name = "Device Control",
            category = "System",
            subtitle = "Battery, volume, connectivity & hardware",
            description = "Direct Android API controls for flashlight, volume, brightness, Wi-Fi/Bluetooth/DND, battery telemetry, and briefings.",
            iconKey = "device",
            supportedLayers = listOf(
                ControlLayer.NATIVE_ANDROID_API,
                ControlLayer.INTENTS_DEEP_LINKS
            ),
            preferredLayer = ControlLayer.NATIVE_ANDROID_API,
            toolNames = setOf(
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
                "press_system_key",
                "get_battery_status",
                "get_wifi_networks",
                "get_device_connectivity_and_usage",
                "check_device_health",
                "jarvis_status_briefing",
                "get_daily_briefing",
                "set_navigation_mode",
                "check_app_update",
                "dispatch_remote_command"
            )
        ),
        IshaPluginSpec(
            id = "universal_controller",
            name = "Universal App Controller",
            category = "AI Screen Automation",
            subtitle = "Discover installed apps & operate UI elements",
            description = "Inspects installed apps, active UI hierarchy, buttons and input boxes to act, verify screen changes, and remember app workflows.",
            iconKey = "universal",
            supportedLayers = listOf(
                ControlLayer.INTENTS_DEEP_LINKS,
                ControlLayer.ACCESSIBILITY_AUTOMATION,
                ControlLayer.AI_VISION_SCREEN
            ),
            preferredLayer = ControlLayer.ACCESSIBILITY_AUTOMATION,
            requiresAccessibility = true,
            toolNames = setOf(
                "universal_app_control",
                "analyze_screen_vision",
                "discover_installed_apps",
                "list_app_workflows",
                "list_mcp_servers",
                "sync_mcp_server",
                "autonomous_ui_action",
                "cross_app_workflow",
                "read_screen_text",
                "get_screen_context",
                "find_and_tap",
                "screen_tap",
                "screen_scroll",
                "take_screenshot",
                "dismiss_screen_popups",
                "open_app",
                "perform_app_action",
                "install_store_app",
                "get_clipboard_text",
                "set_clipboard",
                "share_media"
            )
        ),
        IshaPluginSpec(
            id = "file_manager",
            name = "File Manager",
            category = "Productivity",
            subtitle = "Create, search, inspect & clean local files",
            description = "Reads storage metrics, writes & opens documents in Documents/Download, searches local files, and checks media counts.",
            iconKey = "files",
            supportedLayers = listOf(
                ControlLayer.NATIVE_ANDROID_API,
                ControlLayer.INTENTS_DEEP_LINKS
            ),
            preferredLayer = ControlLayer.NATIVE_ANDROID_API,
            toolNames = setOf(
                "write_local_file",
                "open_local_file",
                "search_files",
                "delete_file",
                "empty_recycle_bin",
                "get_storage_space",
                "get_media_storage_stats",
                "manage_app_storage",
                "show_recent_media"
            )
        ),
        IshaPluginSpec(
            id = "browser_web",
            name = "Browser & Maps",
            category = "Information",
            subtitle = "Web search, weather, news & navigation",
            description = "Live DuckDuckGo & Open-Meteo weather answers, news lookup, Chrome control, speed check, and Google Maps navigation.",
            iconKey = "browser",
            supportedLayers = listOf(
                ControlLayer.OFFICIAL_APP_API,
                ControlLayer.INTENTS_DEEP_LINKS,
                ControlLayer.ACCESSIBILITY_AUTOMATION
            ),
            preferredLayer = ControlLayer.INTENTS_DEEP_LINKS,
            requiredPermissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            toolNames = setOf(
                "search_internet",
                "web_search",
                "get_weather",
                "get_latest_news",
                "browser_control",
                "check_internet_speed",
                "navigate_maps",
                "google_maps",
                "get_location"
            )
        ),
        IshaPluginSpec(
            id = "youtube_media",
            name = "YouTube & Media",
            category = "Entertainment",
            subtitle = "Play videos, music, Spotify & camera",
            description = "Launches and interacts with YouTube, Spotify, media playback keys, and device camera.",
            iconKey = "youtube",
            supportedLayers = listOf(
                ControlLayer.INTENTS_DEEP_LINKS,
                ControlLayer.ACCESSIBILITY_AUTOMATION,
                ControlLayer.NATIVE_ANDROID_API
            ),
            preferredLayer = ControlLayer.INTENTS_DEEP_LINKS,
            requiredPackages = listOf("com.google.android.youtube", "com.spotify.music"),
            toolNames = setOf(
                "play_youtube",
                "youtube_interact",
                "play_media",
                "media_control",
                "spotify_control",
                "open_camera"
            )
        ),
        IshaPluginSpec(
            id = "instagram_social",
            name = "Instagram & Social",
            category = "Social Media",
            subtitle = "App deep links & confirmation-gated actions",
            description = "Opens Instagram, Telegram, X, and Snapchat screens via intents & Accessibility (Official Graph OAuth API is not connected).",
            iconKey = "instagram",
            supportedLayers = listOf(
                ControlLayer.INTENTS_DEEP_LINKS,
                ControlLayer.ACCESSIBILITY_AUTOMATION
            ),
            preferredLayer = ControlLayer.INTENTS_DEEP_LINKS,
            requiredPackages = listOf("com.instagram.android", "org.telegram.messenger", "com.twitter.android", "com.snapchat.android"),
            requiresAccessibility = true,
            requiresOfficialOAuth = true,
            officialApiNote = "Runs via App Intents & Accessibility (no OAuth Graph API connected)",
            toolNames = setOf(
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
                "upi_payment_control"
            )
        ),
        IshaPluginSpec(
            id = "gmail_notifications",
            name = "Gmail & Notifications",
            category = "Email & Alerts",
            subtitle = "Email compose intents & live notifications",
            description = "Reads & clears active device notifications and launches Gmail compose intents (Official Gmail REST OAuth API is not connected).",
            iconKey = "gmail",
            supportedLayers = listOf(
                ControlLayer.NATIVE_ANDROID_API,
                ControlLayer.INTENTS_DEEP_LINKS
            ),
            preferredLayer = ControlLayer.NATIVE_ANDROID_API,
            requiredPackages = listOf("com.google.android.gm"),
            requiresNotificationAccess = true,
            requiresOfficialOAuth = true,
            officialApiNote = "Notification listener + mailto compose (no Gmail OAuth mailbox sync)",
            toolNames = setOf(
                "send_email",
                "read_notifications",
                "clear_notifications",
                "toggle_message_announcements"
            )
        ),
        IshaPluginSpec(
            id = "video_studio",
            name = "Video Studio",
            category = "Creative Tools",
            subtitle = "On-device trim, music mix, captions & MP4 render",
            description = "Hardware-accelerated Jetpack Media3 video editor for trimming clips, muting or mixing background music, burning text overlays, and adjusting speed.",
            iconKey = "video",
            supportedLayers = listOf(ControlLayer.NATIVE_ANDROID_API),
            preferredLayer = ControlLayer.NATIVE_ANDROID_API,
            requiredPermissions = if (Build.VERSION.SDK_INT >= 33) {
                listOf(Manifest.permission.READ_MEDIA_VIDEO)
            } else {
                listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            },
            toolNames = setOf(
                "list_device_videos",
                "edit_video"
            )
        )
    )

    private val byId: Map<String, IshaPluginSpec> = plugins.associateBy { it.id }

    private val toolToPlugin: Map<String, IshaPluginSpec> = buildMap {
        for (spec in plugins) {
            for (tool in spec.toolNames) {
                put(tool, spec)
            }
        }
    }

    fun allPlugins(): List<IshaPluginSpec> = plugins

    fun allPlugins(context: android.content.Context?): List<IshaPluginSpec> {
        if (context == null) return plugins
        val dynamic = try {
            McpClientManager.getDynamicPluginSpecs(context)
        } catch (_: Throwable) {
            emptyList()
        }
        return if (dynamic.isEmpty()) plugins else plugins + dynamic
    }

    fun getPlugin(id: String, context: android.content.Context? = null): IshaPluginSpec? =
        byId[id] ?: allPlugins(context).firstOrNull { it.id == id }

    fun pluginForTool(toolName: String, context: android.content.Context? = null): IshaPluginSpec? =
        toolToPlugin[toolName] ?: allPlugins(context).firstOrNull { toolName in it.toolNames }
}

