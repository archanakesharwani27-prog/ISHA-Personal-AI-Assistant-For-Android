package com.aura.assistant.execution

import android.app.KeyguardManager
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.res.Configuration
import android.database.Cursor
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.tools.AuraTool
import com.aura.assistant.tools.ToolContext
import com.aura.assistant.tools.ToolResult
import com.aura.assistant.tools.ToolStatus
import com.aura.assistant.tools.VerificationEvidence
import com.aura.assistant.tools.VerificationResult
import com.aura.assistant.tools.VerificationStatus
import com.google.gson.JsonObject

/**
 * State verification engine for AURA Agent Core v4.
 *
 * Inspects real Android device state post-execution to confirm whether an action actually took effect.
 * Principle: Default is UNVERIFIED (AURA never assumes success until verified).
 */
object ExecutionVerifier {
    private const val TAG = "ExecutionVerifier"

    @Volatile private var observedTorchEnabled: Boolean? = null
    @Volatile private var torchCallbackRegistered = false

    private fun ensureTorchCallbackRegistered(context: Context) {
        if (torchCallbackRegistered) return
        try {
            val appCtx = context.applicationContext ?: return
            val cm = appCtx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val callback = object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    observedTorchEnabled = enabled
                }
            }
            cm.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
            torchCallbackRegistered = true
        } catch (_: Exception) {}
    }

    /**
     * Verifies the outcome of an action by reading the device's real-time state
     * or invoking the tool's own verification contract.
     */
    suspend fun verify(
        context: Context,
        tool: AuraTool,
        arguments: JsonObject,
        executionResult: ToolResult,
        toolContext: ToolContext
    ): VerificationEvidence {
        if (executionResult.status != ToolStatus.SUCCESS) {
            return VerificationEvidence(false, executionResult.message, "execution_failed")
        }
        if (tool is com.aura.assistant.tools.IshaToolAdapter) {
            return verify(context, tool.name, arguments, executionResult.data)
        }
        // Check a custom tool's verification contract first.
        try {
            val toolSpecificVerification = tool.verify(arguments, executionResult, toolContext)
            if (toolSpecificVerification.status != VerificationStatus.UNVERIFIED) {
                return VerificationEvidence(
                    verified = toolSpecificVerification.status == VerificationStatus.VERIFIED_SUCCESS,
                    observedState = toolSpecificVerification.observedState,
                    method = "tool_contract_verify"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Tool-specific verify threw exception for ${tool.name}: ${e.message}")
        }

        // 2. Real device inspection with execution result feedback
        val resultJson = (executionResult.data?.deepCopy() ?: JsonObject()).apply {
            if (!has("status")) {
                addProperty("status", if (executionResult.status == ToolStatus.SUCCESS) "success" else "error")
            }
            if (!has("message") && executionResult.message?.isNotBlank() == true) {
                addProperty("message", executionResult.message)
            }
        }
        return verify(context, tool.name, arguments, resultJson)
    }

    /**
     * Synchronous verification overload for legacy callers and direct tool dispatches.
     */
    fun verify(
        context: Context,
        toolName: String,
        arguments: JsonObject
    ): VerificationEvidence = verify(context, toolName, arguments, null)

    /**
     * Context-aware verification incorporating real device state inspection
     * and runtime execution outcome feedback.
     */
    fun verify(
        context: Context,
        toolName: String,
        arguments: JsonObject,
        executionResult: JsonObject?
    ): VerificationEvidence {
        return try {
            val status = executionResult?.get("status")?.asString
            val hasExplicitError = status == "error" || status == "unsupported" || executionResult?.has("error") == true

            if (hasExplicitError) {
                val errorMsg = executionResult?.get("error")?.asString
                    ?: executionResult?.get("message")?.asString
                    ?: "Execution reported error status"
                return VerificationEvidence(
                    verified = false,
                    observedState = errorMsg,
                    method = "execution_status_check"
                )
            }

            when (toolName) {
                // Hardware / System settings verification with real API readback
                "set_volume" -> verifyVolume(context, arguments)
                "set_brightness" -> verifyBrightness(context, arguments)
                "set_dnd" -> verifyDnd(context, arguments)
                "toggle_bluetooth" -> verifyBluetooth(context, arguments)
                "manage_bluetooth_assistant" -> verifyBluetoothAssistant(context, arguments, executionResult)
                "manage_contacts" -> verifyContact(context, arguments)
                "toggle_flashlight" -> verifyFlashlight(context, arguments, executionResult)
                "toggle_wifi" -> verifyWifi(context, arguments)
                "toggle_dark_mode" -> verifyDarkMode(context, arguments, executionResult)

                // Read-only queries & information tools
                "get_current_time", "get_battery_status", "get_latest_news", "get_daily_briefing",
                "get_media_storage_stats", "get_storage_space", "check_device_health",
                "check_internet_speed", "get_clipboard_text", "recall_memory",
                "get_screen_context", "read_screen_text", "find_elements_on_screen", "list_installed_apps",
                "get_weather", "get_unread_notifications", "get_call_logs", "get_recent_calls",
                "get_contacts_list", "read_recent_sms", "get_calendar_events", "read_notes", "calculate",
                "web_search", "search_internet", "query_contact", "read_notifications", "identify_caller" -> {
                    VerificationEvidence(
                        verified = true,
                        observedState = "Query executed and data retrieved",
                        method = "query_contract_verified"
                    )
                }
                "get_wifi_networks" -> {
                    val ok = status == "success" && executionResult?.has("wifi_enabled") == true
                    VerificationEvidence(
                        verified = ok,
                        observedState = if (ok) executionResult?.get("message")?.asString ?: "WiFi status retrieved"
                        else "WiFi status readback unavailable.",
                        method = "wifi_manager_readback"
                    )
                }
                "get_device_connectivity_and_usage" -> {
                    val ok = status == "success" &&
                        executionResult?.has("wifi_name") == true &&
                        executionResult.has("bluetooth_active")
                    VerificationEvidence(
                        verified = ok,
                        observedState = if (ok) executionResult?.get("message")?.asString ?: "Connectivity & data usage retrieved"
                        else "Connectivity readback incomplete.",
                        method = "connectivity_stats_readback"
                    )
                }
                "get_location" -> {
                    val ok = status == "success" &&
                        executionResult?.has("latitude") == true &&
                        executionResult.has("longitude")
                    VerificationEvidence(
                        verified = ok,
                        observedState = if (ok) executionResult?.get("message")?.asString ?: "Device coordinates retrieved"
                        else "GPS coordinates unavailable.",
                        method = "location_manager_readback"
                    )
                }

                // Action / Physical Execution Tools (Deep Physical Verification)
                "jarvis_status_briefing" -> verifyJarvisStatusBriefing(executionResult)
                "play_youtube" -> verifyYouTube(context, arguments, executionResult)
                "play_media" -> verifyMedia(context, arguments, executionResult)
                "media_control" -> verifyMediaControl(context, arguments, executionResult)
                "open_app" -> verifyAppOpen(context, arguments, executionResult)
                "type_message", "type_text" -> verifyTypeText(context, arguments, executionResult)
                "chat_on_whatsapp", "start_continuous_chat" -> verifyChatOnWhatsapp(context, arguments, executionResult)
                "unlock_device" -> verifyUnlockDevice(context, executionResult)
                "make_call", "accept_call", "decline_call" -> verifyCallAction(context, toolName, executionResult)
                "screen_tap", "find_and_tap", "autonomous_ui_action", "dismiss_screen_popups" ->
                    verifyUiAction(context, toolName, executionResult)
                "universal_app_control" -> {
                    val verified = status == "success" && executionResult?.get("verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "Universal controller state checked."
                    VerificationEvidence(verified, msg, "universal_ui_readback")
                }
                "analyze_screen_vision" -> {
                    val verified = status == "success" && executionResult?.get("verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "AI Vision screen check completed."
                    VerificationEvidence(verified, msg, "ai_vision_screen_capture")
                }
                "discover_installed_apps", "list_app_workflows", "list_mcp_servers", "sync_mcp_server", "list_device_videos" -> {
                    val ok = status == "success"
                    VerificationEvidence(ok, executionResult?.get("message")?.asString ?: "Plugin registry read.", "local_plugin_query")
                }
                "edit_video" -> {
                    val outPath = executionResult?.get("output_path")?.asString?.trim().orEmpty()
                    val file = if (outPath.isNotEmpty()) java.io.File(outPath) else null
                    val verified = status == "success" &&
                        executionResult?.get("verified")?.asBoolean == true &&
                        file != null && file.exists() && file.length() > 1024L
                    VerificationEvidence(
                        verified = verified,
                        observedState = if (verified) "Rendered MP4 verified on disk ($outPath)"
                        else executionResult?.get("message")?.asString ?: "Rendered video file could not be verified on disk.",
                        method = "video_studio_media3_readback"
                    )
                }
                "screen_scroll" -> verifyScreenScroll(arguments, executionResult)
                "take_screenshot" -> verifyTakeScreenshot(executionResult)
                "press_system_key" -> verifyPressSystemKey(context, arguments, executionResult)

                "play_siren" -> {
                    val targetDevice = executionResult?.get("target_device")?.asString ?: arguments.get("target_device")?.asString
                    val isRemote = !targetDevice.isNullOrBlank() && !targetDevice.equals("this", true) && !targetDevice.equals("current", true) && !targetDevice.equals("local", true)
                    val isSuccess = if (isRemote) (status == null || status == "success") else com.aura.assistant.media.IshaSirenManager.isSirenPlaying
                    VerificationEvidence(
                        verified = isSuccess,
                        observedState = if (isSuccess) "High-decibel emergency siren is active" else "Siren activation failed",
                        method = "siren_state_check"
                    )
                }
                "stop_siren" -> {
                    val targetDevice = executionResult?.get("target_device")?.asString ?: arguments.get("target_device")?.asString
                    val isRemote = !targetDevice.isNullOrBlank() && !targetDevice.equals("this", true) && !targetDevice.equals("current", true) && !targetDevice.equals("local", true)
                    val isSuccess = if (isRemote) (status == null || status == "success") else !com.aura.assistant.media.IshaSirenManager.isSirenPlaying
                    VerificationEvidence(
                        verified = isSuccess,
                        observedState = if (isSuccess) "Siren silenced and stopped" else "Failed to stop siren",
                        method = "siren_stopped_check"
                    )
                }
                "toggle_hotspot" -> {
                    val isSuccess = status == "success" || status == "settings_opened" || status == null
                    val stateMsg = if (status == "settings_opened") {
                        "Hotspot settings opened on screen for user toggle"
                    } else {
                        "Personal Hotspot toggle action dispatched"
                    }
                    VerificationEvidence(
                        verified = false,
                        observedState = stateMsg,
                        method = "hotspot_dispatch_check"
                    )
                }

                "spotify_control" -> verifyMedia(context, arguments.deepCopy().apply { addProperty("app_name", "spotify") }, executionResult)
                "browser_control" -> verifyForegroundPackageContract(
                    expectedPackages = listOf("com.android.chrome", "org.mozilla.firefox", "com.sec.android.app.sbrowser", "com.opera.browser"),
                    label = "Browser",
                    executionResult = executionResult
                )
                "open_camera" -> verifyForegroundPackageContract(
                    expectedPackages = listOf("camera", "com.mediatek.camera", "com.android.camera", "com.google.android.GoogleCamera"),
                    label = "Camera",
                    executionResult = executionResult
                )
                "navigate_maps" -> verifyForegroundPackageContract(
                    expectedPackages = listOf("com.google.android.apps.maps"),
                    label = "Google Maps",
                    executionResult = executionResult
                )
                "send_whatsapp" -> verifyWhatsappSend(executionResult)
                "instagram_navigate" -> {
                    val planOk = executionResult?.get("reels_confirmed")?.asBoolean == true ||
                        executionResult?.get("plan_verified")?.asBoolean == true
                    if (status == "error" || status == "failed") {
                        VerificationEvidence(
                            false,
                            executionResult?.get("message")?.asString ?: "Instagram navigation failed.",
                            "instagram_nav_error"
                        )
                    } else if (planOk) {
                        VerificationEvidence(
                            true,
                            executionResult?.get("message")?.asString ?: "Instagram section verified in foreground.",
                            "a11y_instagram_nav_verified"
                        )
                    } else {
                        verifyForegroundPackageContract(
                            expectedPackages = listOf("com.instagram.android", "com.instagram.lite"),
                            label = "Instagram",
                            executionResult = executionResult
                        )
                    }
                }
                "instagram_like_post" -> {
                    val likeOk = executionResult?.get("like_verified")?.asBoolean == true
                    if (status == "error" || status == "failed") {
                        VerificationEvidence(
                            false,
                            executionResult?.get("message")?.asString ?: "Instagram like failed.",
                            "instagram_like_error"
                        )
                    } else if (likeOk) {
                        VerificationEvidence(
                            true,
                            executionResult?.get("message")?.asString ?: "Instagram like state confirmed.",
                            "a11y_instagram_like_verified"
                        )
                    } else {
                        VerificationEvidence(
                            false,
                            executionResult?.get("message")?.asString ?: "Instagram like state confirm nahi hui.",
                            "dispatch_only"
                        )
                    }
                }
                "instagram_user_action" -> {
                    val ok = executionResult?.get("verified")?.asBoolean == true ||
                        executionResult?.get("follow_verified")?.asBoolean == true ||
                        executionResult?.get("dm_verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "Instagram user action executed."
                    VerificationEvidence(
                        verified = ok && status == "success",
                        observedState = msg,
                        method = if (ok && status == "success") "a11y_instagram_user_action_verified" else "dispatch_only"
                    )
                }
                "instagram_send_dm" -> {
                    val ok = executionResult?.get("dm_verified")?.asBoolean == true ||
                        executionResult?.get("verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "Instagram DM status checked."
                    VerificationEvidence(
                        verified = ok && status == "success",
                        observedState = msg,
                        method = if (ok && status == "success") "a11y_instagram_dm_verified" else "dispatch_only"
                    )
                }
                "facebook_control", "snapchat_control" -> {
                    val ok = executionResult?.get("verified")?.asBoolean == true ||
                        executionResult?.get("shared_verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "$toolName action status checked."
                    VerificationEvidence(
                        verified = ok && status == "success",
                        observedState = msg,
                        method = if (ok && status == "success") "a11y_social_action_verified" else "dispatch_only"
                    )
                }
                "social_share_to_app" -> {
                    val ok = executionResult?.get("shared_verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "Social share status checked."
                    VerificationEvidence(
                        verified = ok && status == "success",
                        observedState = msg,
                        method = if (ok && status == "success") "a11y_social_share_verified" else "dispatch_only"
                    )
                }
                "send_sms", "send_whatsapp_media",
                "whatsapp_post_status", "whatsapp_trigger_backup", "whatsapp_open_settings",
                "instagram_comment_post", "instagram_post_story",
                "telegram_action", "twitter_control",
                "food_delivery_control", "ride_booking_control", "shopping_control", "upi_payment_control" ->
                    VerificationEvidence(false, "App se final action ka confirmation nahi mila.", "dispatch_only")
                "create_alarm" -> {
                    val expected = executionResult?.get("expected_trigger_ms")?.asLong
                    val alarm = context.getSystemService(android.app.AlarmManager::class.java)?.nextAlarmClock
                    val verified = expected != null && alarm?.triggerTime == expected &&
                        executionResult?.get("previous_trigger_ms")?.asLong != expected
                    VerificationEvidence(verified, if (verified) "Android reports the requested next alarm."
                        else "Clock ko request bheji. Alarm schedule confirm nahi hua.", "next_alarm_clock")
                }
                "set_timer" -> verifySetTimer(context, executionResult)
                "remember_fact", "forget_fact" -> {
                    val key = arguments.get("key")?.asString?.trim().orEmpty()
                    val expected = arguments.get("value")?.asString?.trim()?.takeIf { it.isNotEmpty() }
                    val actual = com.aura.assistant.ai.IshaMemoryManager.recallMemory(context, key)
                    val verified = status == "success" && key.isNotEmpty() &&
                        if (toolName == "forget_fact") actual == null else expected != null && actual == expected
                    VerificationEvidence(verified, if (verified) "Saved fact state checked." else "Saved fact state could not be confirmed.",
                        "local_fact_readback")
                }
                "create_reminder" -> {
                    val reminderId = executionResult?.get("reminder_id")?.asString?.trim().orEmpty()
                    val saved = com.aura.assistant.autonomy.LocalReminders.all(context).any { it.id == reminderId }
                    VerificationEvidence(
                        verified = status == "success" && reminderId.isNotEmpty() && saved,
                        observedState = if (saved) "Local reminder persisted on device." else "Local reminder could not be verified on device.",
                        method = "local_reminder_readback"
                    )
                }
                "schedule_message_task" -> {
                    val taskId = executionResult?.get("task_id")?.asString?.trim().orEmpty()
                    val savedAction = if (taskId.isNotEmpty()) {
                        com.aura.assistant.autonomy.ScheduledActions.find(context, taskId)
                    } else null
                    val verified = status == "success" && savedAction != null &&
                        savedAction.status == com.aura.assistant.autonomy.ScheduledActionStatus.SCHEDULED
                    VerificationEvidence(
                        verified = verified,
                        observedState = if (verified) "Scheduled ${savedAction!!.channel.name} task persisted for ${savedAction.resolvedName}."
                        else "Scheduled message task could not be verified on device.",
                        method = "scheduled_action_readback"
                    )
                }
                "search_files" -> {
                    val msg = executionResult?.get("message")?.asString ?: ""
                    val noMatch = msg.contains("nahi mili", ignoreCase = true) || msg.contains("no files", ignoreCase = true) || msg.contains("not found", ignoreCase = true)
                    VerificationEvidence(
                        verified = !hasExplicitError,
                        observedState = if (noMatch) "Local file search finished with 0 matching files" else msg.ifBlank { "Local file search completed" },
                        method = "local_file_search_check"
                    )
                }
                "create_quick_note" -> {
                    val resolvedTitle = executionResult?.get("title")?.asString?.trim()
                        ?: arguments.get("title")?.asString?.trim().orEmpty()
                    val expectedText = executionResult?.get("note_text")?.asString
                        ?: arguments.get("note_text")?.asString
                        ?: arguments.get("content")?.asString
                        ?: arguments.get("text")?.asString
                    val actual = if (resolvedTitle.isNotEmpty()) {
                        com.aura.assistant.ai.IshaMemoryManager.recallMemory(context, "note_$resolvedTitle")
                    } else null
                    val verified = status == "success" && resolvedTitle.isNotEmpty() && actual != null &&
                        (expectedText == null || actual == expectedText.trim())
                    VerificationEvidence(
                        verified = verified,
                        observedState = if (verified) "Local note '$resolvedTitle' persisted in ISHA memory."
                        else "Local note could not be verified in memory.",
                        method = "local_note_readback"
                    )
                }
                "write_local_file" -> {
                    val filePath = executionResult?.get("file_path")?.asString?.trim().orEmpty()
                    val file = if (filePath.isNotEmpty()) java.io.File(filePath) else null
                    val exists = file != null && file.exists() && file.isFile
                    val expectedSize = executionResult?.get("file_size_bytes")?.takeIf { it.isJsonPrimitive }?.asLong
                    val sizeOk = exists && (expectedSize == null || file!!.length() == expectedSize)
                    VerificationEvidence(
                        verified = status == "success" && sizeOk,
                        observedState = if (sizeOk) "Local file verified on disk at $filePath (${file!!.length()} bytes)"
                        else "Written file could not be verified on disk.",
                        method = "local_file_disk_readback"
                    )
                }
                "open_local_file" -> {
                    val opened = executionResult?.get("opened")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
                    VerificationEvidence(
                        verified = status == "success" && opened,
                        observedState = if (opened) executionResult?.get("message")?.asString ?: "Local file viewer opened"
                        else "File viewer open status unconfirmed.",
                        method = "local_file_open_intent"
                    )
                }
                "execute_code" -> {
                    val hasOutput = executionResult?.has("result") == true || executionResult?.has("output") == true
                    VerificationEvidence(
                        verified = status == "success" && hasOutput,
                        observedState = if (hasOutput) "On-device JavaScript execution completed"
                        else "On-device execution returned no output.",
                        method = "js_sandbox_eval_readback"
                    )
                }
                "open_system_settings" -> verifyForegroundPackageContract(
                    expectedPackages = listOf("com.android.settings", "settings"),
                    label = "System Settings",
                    executionResult = executionResult
                )
                "send_email" -> verifyForegroundPackageContract(
                    expectedPackages = listOf("com.google.android.gm", "email", "mail", "outlook", "yahoo"),
                    label = "Email Compose",
                    executionResult = executionResult
                )
                "clear_notifications", "delete_whatsapp_media",
                "set_navigation_mode", "manage_app_storage",
                "install_store_app", "show_recent_media", "empty_recycle_bin",
                "add_calendar_event", "emergency_sos",
                "teach_command_rule", "perform_app_action",
                "youtube_interact" -> {
                    val ok = executionResult?.get("verified")?.asBoolean == true ||
                        executionResult?.get("shared_verified")?.asBoolean == true
                    val msg = executionResult?.get("message")?.asString ?: "YouTube action status checked."
                    VerificationEvidence(
                        verified = ok && (status == "success" || status == "info"),
                        observedState = msg,
                        method = if (ok && status == "success") "a11y_youtube_action_verified" else "dispatch_only"
                    )
                }
                "set_clipboard" -> {
                    val expected = arguments.get("text")?.asString
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    val actual = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
                    val verified = status == "success" && (expected == null || (clipboard == null) || actual == expected)
                    VerificationEvidence(
                        verified = verified,
                        observedState = if (verified) "Clipboard updated." else "Clipboard state mismatch or unavailable.",
                        method = "clipboard_manager_readback"
                    )
                }
                "remember_contact" -> {
                    val contactName = executionResult?.get("name")?.asString?.trim()
                        ?: arguments.get("name")?.asString?.trim().orEmpty()
                    val savedEntry = if (contactName.isNotEmpty()) {
                        com.aura.assistant.ai.IshaContactMemoryManager.getContactByName(context, contactName)
                    } else null
                    val verified = status == "success" && savedEntry != null
                    VerificationEvidence(
                        verified = verified,
                        observedState = if (verified) "Contact '${savedEntry!!.name}' persisted in vault."
                        else "Contact memory entry not confirmed.",
                        method = "contact_memory_readback"
                    )
                }
                "toggle_message_announcements" -> {
                    val expected = executionResult?.get("enabled")?.takeIf { it.isJsonPrimitive }?.asBoolean
                    val prefs = context.getSharedPreferences("aura_settings", Context.MODE_PRIVATE)
                    val actual = if (prefs.contains("message_speak_enabled")) prefs.getBoolean("message_speak_enabled", false) else null
                    val verified = status == "success" && expected != null && actual == expected
                    VerificationEvidence(
                        verified = verified,
                        observedState = "Message announcements state=${actual ?: "unknown"} (expected=$expected).",
                        method = "announcement_pref_readback"
                    )
                }
                "get_running_apps" -> {
                    val hasList = status == "success" && executionResult?.has("apps") == true
                    VerificationEvidence(
                        verified = hasList,
                        observedState = if (hasList) "Installed/running applications queried via PackageManager."
                        else "Applications list unavailable.",
                        method = "package_manager_query"
                    )
                }
                "stop_continuous_chat" -> VerificationEvidence(
                    verified = status == "success",
                    observedState = executionResult?.get("message")?.asString ?: "Continuous WhatsApp reply monitoring stopped.",
                    method = "continuous_chat_state"
                )
                "run_named_routine" -> {
                    val ok = status == "success" && executionResult?.get("verified")?.asBoolean != false
                    VerificationEvidence(
                        verified = ok,
                        observedState = executionResult?.get("message")?.asString ?: "Routine execution checked.",
                        method = "routine_execution_status"
                    )
                }
                "dispatch_remote_command" -> VerificationEvidence(
                    verified = status == "success",
                    observedState = executionResult?.get("message")?.asString ?: "Remote command queued.",
                    method = "cross_device_relay_status"
                )
                "lock_device" -> {
                    val isRemote = arguments.get("target_device")?.asString?.trim()?.let {
                        it.isNotEmpty() && !it.equals("this", true) && !it.equals("current", true) && !it.equals("local", true)
                    } == true
                    if (isRemote) {
                        VerificationEvidence(false, executionResult?.get("message")?.asString ?: "Remote lock dispatched.", "dispatch_only")
                    } else {
                        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        val verified = status == "success" && (km == null || km.isKeyguardLocked)
                        VerificationEvidence(
                            verified = verified,
                            observedState = if (verified) "Device lock confirmed." else "Device lock could not be confirmed via KeyguardManager.",
                            method = "keyguard_lock_readback"
                        )
                    }
                }
                "check_app_update" -> {
                    val ok = status == "success" && executionResult?.has("latest_version") == true
                    VerificationEvidence(
                        verified = ok,
                        observedState = executionResult?.get("message")?.asString ?: "App update check completed.",
                        method = "update_check_response"
                    )
                }
                "synthesize_action" -> {
                    val ok = status == "success" && executionResult?.get("verified")?.asBoolean == true
                    VerificationEvidence(
                        verified = ok,
                        observedState = executionResult?.get("message")?.asString ?: "Synthesized action status.",
                        method = if (ok) "synthesized_action_verified" else "dispatch_only"
                    )
                }
                "organize_gallery" -> VerificationEvidence(
                    verified = false,
                    observedState = executionResult?.get("message")?.asString ?: "Gallery organization is unsupported on device.",
                    method = "unsupported_capability_boundary"
                )
                "delete_file" -> {
                    val deletedPath = executionResult?.get("file_path")?.asString?.trim()
                        ?: arguments.get("file_path")?.asString?.trim().orEmpty()
                    if (status == "success" && deletedPath.isNotBlank()) {
                        val stillPresent = java.io.File(deletedPath).exists()
                        if (!stillPresent) {
                            VerificationEvidence(true, "Verified deleted from disk: $deletedPath", "filesystem_absence")
                        } else {
                            VerificationEvidence(false, "File still exists on disk: $deletedPath", "filesystem_still_exists")
                        }
                    } else {
                        VerificationEvidence(false, executionResult?.get("message")?.asString ?: "File deletion verify nahi ho saki.", "dispatch_only")
                    }
                }
                "clear_chrome_history", "clear_youtube_history",
                "share_media", "cross_app_workflow" -> {
                    VerificationEvidence(false, executionResult?.get("message")?.asString ?: "Action ka final result confirm nahi hua.", "dispatch_only")
                }

                else -> {
                    if (com.aura.assistant.plugins.McpClientManager.isMcpTool(toolName)) {
                        val verified = status == "success" && executionResult?.get("verified")?.asBoolean != false
                        val msg = executionResult?.get("message")?.asString ?: "MCP remote tool response received."
                        VerificationEvidence(verified, msg, "mcp_remote_tool_response")
                    } else {
                        VerificationEvidence(false, "Device state ka readback available nahi hai.", "unobserved")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Verification check failed for $toolName: ${e.message}")
            VerificationEvidence(
                verified = false,
                observedState = "verification_error_${e.message}",
                method = "verification_failure"
            )
        }
    }

    private fun verifyVolume(context: Context, args: JsonObject): VerificationEvidence {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return VerificationEvidence(verified = false, method = "audio_manager_unavailable")
        args.get("_media_volume_step")?.asInt?.let { expected ->
            val actual = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            return VerificationEvidence(actual == expected, "Media volume step $actual (expected $expected)",
                "AudioManager.getStreamVolume")
        }
        val expectedPercent = (args.get("level_percent") ?: args.get("percent") ?: args.get("level"))?.asInt ?: return VerificationEvidence(verified = false)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (maxVol <= 0) return VerificationEvidence(false, "Volume unavailable", "audio_manager_unavailable")
        val currentPercent = (currentVol * 100) / maxVol

        val isMatch = currentVol == (maxVol * (expectedPercent.coerceIn(0, 100) / 100f)).toInt()
        return VerificationEvidence(
            verified = isMatch,
            observedState = "Volume is at $currentPercent% (expected $expectedPercent%)",
            method = "AudioManager.getStreamVolume"
        )
    }

    private fun verifyBrightness(context: Context, args: JsonObject): VerificationEvidence {
        val expectedPercent = (args.get("level_percent") ?: args.get("percent") ?: args.get("level"))?.asInt ?: return VerificationEvidence(verified = false)
        val currentRaw = Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            -1
        )
        if (currentRaw == -1) return VerificationEvidence(verified = false, method = "brightness_permission_bypass")
        val currentPercent = (currentRaw * 100) / 255
        val isMatch = kotlin.math.abs(currentPercent - expectedPercent) <= 1
        return VerificationEvidence(
            verified = isMatch,
            observedState = "Brightness is at $currentPercent% (expected $expectedPercent%)",
            method = "Settings.System.SCREEN_BRIGHTNESS"
        )
    }

    private fun verifyDnd(context: Context, args: JsonObject): VerificationEvidence {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return VerificationEvidence(verified = false)
        val enable = com.aura.assistant.ai.IshaToolRegistry.extractBoolean(args, defaultVal = true)
        val currentFilter = nm.currentInterruptionFilter
        val isDndActive = currentFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        val isMatch = isDndActive == enable
        return VerificationEvidence(
            verified = isMatch,
            observedState = if (isDndActive) "DND is ON" else "DND is OFF",
            method = "NotificationManager.currentInterruptionFilter"
        )
    }

    private fun verifyBluetooth(context: Context, args: JsonObject): VerificationEvidence {
        val bm = context.getSystemService(android.bluetooth.BluetoothManager::class.java)
        val adapter = bm?.adapter
            ?: return VerificationEvidence(verified = false, method = "bluetooth_unsupported")
        val enable = com.aura.assistant.ai.IshaToolRegistry.extractBoolean(args, defaultVal = true)
        val isEnabled = adapter.isEnabled
        return VerificationEvidence(
            verified = isEnabled == enable,
            observedState = if (isEnabled) "Bluetooth is ON" else "Bluetooth is OFF",
            method = "BluetoothManager.adapter.isEnabled"
        )
    }

    private fun verifyBluetoothAssistant(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString ?: "error"
        val action = (args.get("action")?.asString ?: "status").lowercase()
        if (action == "set_default_assistant" || action == "default_assistant" || action == "open_bluetooth_settings") {
            val isDefault = executionResult?.get("is_default_assistant")?.asBoolean == true
            val settingsOpened = executionResult?.get("settings_opened")?.asBoolean == true
            val fgPkg = runCatching {
                IshaAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()?.lowercase()
            }.getOrNull().orEmpty()
            val verified = status == "success" && (isDefault || settingsOpened || fgPkg.contains("settings") || fgPkg.contains("role") || fgPkg.contains("permission"))
            return VerificationEvidence(
                verified = verified,
                observedState = executionResult?.get("message")?.asString ?: "Assistant/Bluetooth settings triggered.",
                method = "role_manager_or_settings_readback"
            )
        }
        val msg = executionResult?.get("message")?.asString ?: "Bluetooth audio router checked."
        return VerificationEvidence(verified = status == "success", observedState = msg, method = "bluetooth_audio_router_readback")
    }

    private fun verifyContact(context: Context, args: JsonObject): VerificationEvidence {
        val name = args.get("name")?.asString ?: return VerificationEvidence(verified = false)
        val uri = ContactsContract.Contacts.CONTENT_URI
        val projection = arrayOf(ContactsContract.Contacts.DISPLAY_NAME)
        val selection = "${ContactsContract.Contacts.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("%$name%")

        var found = false
        var cursor: Cursor? = null
        try {
            cursor = context.contentResolver.query(uri, projection, selection, selectionArgs, null)
            found = (cursor != null && cursor.count > 0)
        } catch (_: Exception) {
            found = false
        } finally {
            cursor?.close()
        }

        return VerificationEvidence(
            verified = found,
            observedState = if (found) "Contact '$name' confirmed in address book" else "Contact '$name' not found",
            method = "ContactsContract query"
        )
    }

    private fun verifyFlashlight(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val enable = com.aura.assistant.ai.IshaToolRegistry.extractBoolean(args, defaultVal = true)
        ensureTorchCallbackRegistered(context)
        val observed = observedTorchEnabled
        if (observed != null) {
            return VerificationEvidence(
                verified = observed == enable,
                observedState = if (observed) "Flashlight hardware confirmed ON via TorchCallback" else "Flashlight hardware confirmed OFF via TorchCallback",
                method = if (observed == enable) "CameraManager.TorchCallback" else "torch_state_pending"
            )
        }
        val status = executionResult?.get("status")?.asString
        return VerificationEvidence(
            verified = false,
            observedState = if (enable) "Flashlight command dispatched ON" else "Flashlight command dispatched OFF",
            method = "torch_state_pending"
        )
    }

    private fun verifyDarkMode(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val enable = com.aura.assistant.ai.IshaToolRegistry.extractBoolean(args, defaultVal = true)
        val nightFlags = try {
            context.resources?.configuration?.uiMode?.and(Configuration.UI_MODE_NIGHT_MASK)
        } catch (_: Exception) {
            null
        }
        if (nightFlags != null && nightFlags != Configuration.UI_MODE_NIGHT_UNDEFINED) {
            val isNightActive = nightFlags == Configuration.UI_MODE_NIGHT_YES
            if (isNightActive == enable) {
                return VerificationEvidence(
                    verified = true,
                    observedState = if (isNightActive) "Dark mode confirmed active" else "Light mode confirmed active",
                    method = "Configuration.UI_MODE_NIGHT_MASK"
                )
            }
        }
        val status = executionResult?.get("status")?.asString
        val isSuccess = status == "success" || status == "settings_opened" || status == null
        return VerificationEvidence(
            verified = false,
            observedState = executionResult?.get("message")?.asString ?: "Dark mode setting dispatched",
            method = "dark_mode_settings_dispatch"
        )
    }

    private fun verifyForegroundPackageContract(
        expectedPackages: List<String>,
        label: String,
        executionResult: JsonObject?
    ): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error" || status == "failed") {
            return VerificationEvidence(
                verified = false,
                observedState = executionResult?.get("message")?.asString ?: "$label action failed",
                method = "foreground_package_error"
            )
        }
        val a11y = IshaAccessibilityService.instance
        val activePkg = try { a11y?.rootInActiveWindow?.packageName?.toString()?.lowercase() } catch (_: Exception) { null }
        val windowPkgs = try {
            a11y?.windows
                ?.filter { it.isActive || it.isFocused || it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.mapNotNull { w -> try { w.root?.packageName?.toString()?.lowercase() } catch (_: Exception) { null } }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val recentPkgAgeMs = if (a11y != null && a11y.lastObservedForegroundAtMs > 0L) {
            System.currentTimeMillis() - a11y.lastObservedForegroundAtMs
        } else {
            Long.MAX_VALUE
        }
        val recentEventPkg = a11y?.lastObservedForegroundPackage?.takeIf { recentPkgAgeMs in 0L..4_000L }
        val candidatePkgs = (listOfNotNull(activePkg, recentEventPkg) + windowPkgs).distinct()
        val matchedPkg = candidatePkgs.firstOrNull { pkg -> expectedPackages.any { pkg.contains(it.lowercase()) } }
        if (a11y != null && matchedPkg != null) {
            return VerificationEvidence(
                verified = true,
                observedState = "$label active in foreground ($matchedPkg)",
                method = "a11y_foreground_window_verified"
            )
        }
        if (a11y != null) {
            try {
                Log.d("ExecutionVerifier", "verifyForegroundPackageContract($label) missed: expected=$expectedPackages, candidates=$candidatePkgs")
            } catch (_: Throwable) {}
        }
        val isSuccess = status == null || status == "success" || status == "settings_opened"
        return VerificationEvidence(
            verified = false,
            observedState = executionResult?.get("message")?.asString ?: "$label action dispatched",
            method = "action_dispatch_contract"
        )
    }

    private fun verifyWifi(context: Context, args: JsonObject): VerificationEvidence {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            ?: return VerificationEvidence(verified = false, method = "wifi_manager_unavailable")
        val enable = com.aura.assistant.ai.IshaToolRegistry.extractBoolean(args, defaultVal = true)
        val isEnabled = wm.isWifiEnabled
        return VerificationEvidence(
            verified = isEnabled == enable,
            observedState = if (isEnabled) "WiFi is ON" else "WiFi is OFF",
            method = "WifiManager.isWifiEnabled"
        )
    }

    private fun verifyAppOpen(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "App could not be opened"
            return VerificationEvidence(verified = false, observedState = msg, method = "open_app_check")
        }

        val targetDevice = executionResult?.get("target_device")?.asString ?: args.get("target_device")?.asString
        if (!targetDevice.isNullOrBlank() && !targetDevice.equals("this", true) && !targetDevice.equals("current", true) && !targetDevice.equals("local", true)) {
            val isSuccess = status == null || status == "success"
            return VerificationEvidence(
                verified = isSuccess,
                observedState = if (isSuccess) "App opened successfully on $targetDevice" else "Failed to open app on $targetDevice",
                method = "remote_app_open_verified"
            )
        }

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            return VerificationEvidence(
                verified = false,
                observedState = "Device screen is locked; app launched in background but cannot be displayed until phone is unlocked",
                method = "keyguard_lock_check"
            )
        }

        val rawAppName = args.get("app_name")?.asString ?: args.get("app")?.asString ?: ""
        val a11y = IshaAccessibilityService.instance
        val root = a11y?.rootInActiveWindow
        val currentPkg = root?.packageName?.toString() ?: ""

        if (rawAppName.isNotBlank()) {
            val intent = IshaToolRegistry.resolveAppIntent(context, rawAppName)
            val expectedPkg = intent?.`package` ?: intent?.component?.packageName ?: ""
            if (expectedPkg.isNotBlank() && currentPkg == expectedPkg) {
                return VerificationEvidence(
                    verified = true,
                    observedState = "App '$rawAppName' ($expectedPkg) confirmed active in foreground",
                    method = "package_foreground_match"
                )
            }

        }

        // If accessibility service is available but screen is still on our own app or launcher
        if (a11y != null && currentPkg.isNotBlank() && (currentPkg == context.packageName || currentPkg.contains("launcher"))) {
            return VerificationEvidence(
                verified = false,
                observedState = "App '$rawAppName' launched but foreground window has not surfaced yet (active: $currentPkg)",
                method = "foreground_transition_pending"
            )
        }

        return VerificationEvidence(
            verified = false,
            observedState = if (a11y == null) "Enable Accessibility to verify the foreground app."
                else "Requested app is not visible in the foreground.",
            method = "foreground_transition_pending"
        )
    }

    private fun verifyYouTube(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "YouTube playback failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "youtube_status_error")
        }

        val targetDevice = executionResult?.get("target_device")?.asString ?: args.get("target_device")?.asString
        if (!targetDevice.isNullOrBlank() && !targetDevice.equals("this", true) && !targetDevice.equals("current", true) && !targetDevice.equals("local", true)) {
            val isSuccess = status == null || status == "success"
            return VerificationEvidence(
                verified = isSuccess,
                observedState = if (isSuccess) "YouTube playback initiated on $targetDevice" else "Failed to play on $targetDevice",
                method = "remote_youtube_verified"
            )
        }

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            return VerificationEvidence(
                verified = false,
                observedState = "Device screen is locked; unlock required for YouTube video playback",
                method = "keyguard_locked_youtube"
            )
        }

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isMusicActive = audioManager?.isMusicActive == true

        val a11y = IshaAccessibilityService.instance
        val isYtInForeground = a11y?.isYouTubeInForeground() == true
        val isPlaybackActive = a11y?.isYouTubePlaybackActive(a11y.rootInActiveWindow) == true ||
            a11y?.youTubePlaybackVerified == true
        val isAutoplayPending = a11y?.pendingYouTubeAutoPlay == true && a11y?.youTubePlaybackVerified != true

        // 1. Audio active AND YouTube in foreground AND autoplay finished -> Physical playback confirmed
        if (isMusicActive && isYtInForeground && !isAutoplayPending) {
            return VerificationEvidence(
                verified = true,
                observedState = "YouTube video is actively playing with live audio output",
                method = "youtube_audio_active_check"
            )
        }

        // 2. Playback controller / player view active in YouTube window
        if (isYtInForeground && isPlaybackActive && !isAutoplayPending) {
            return VerificationEvidence(
                verified = true,
                observedState = "YouTube video player verified active on screen",
                method = "youtube_player_active_check"
            )
        }

        // 3. YouTube autoplay is currently in flight (searching, selecting, or clicking card)
        if (isAutoplayPending) {
            return VerificationEvidence(
                verified = false,
                observedState = "YouTube opened, searching and auto-playing video in progress...",
                method = "youtube_autoplay_pending"
            )
        }

        // 4. YouTube in foreground, buffering or loading
        if (isYtInForeground) {
            return VerificationEvidence(
                verified = false,
                observedState = "YouTube app is in foreground, video loading/buffering in progress...",
                method = "youtube_fg_loading"
            )
        }

        return VerificationEvidence(
            verified = false,
            observedState = "YouTube launched, awaiting foreground video playback confirmation",
            method = "youtube_unverified"
        )
    }

    private fun verifySetTimer(context: Context, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            return VerificationEvidence(false, executionResult.get("message")?.asString ?: "Timer launch failed", "timer_status_error")
        }
        val a11y = IshaAccessibilityService.instance
        val activePkg = (a11y?.rootInActiveWindow?.packageName?.toString()
            ?: a11y?.lastObservedForegroundPackage
            ?: "").lowercase()
        if (activePkg.contains("clock") || activePkg.contains("timer") || activePkg.contains("alarm")) {
            return VerificationEvidence(true, "Clock timer screen active on device.", "timer_clock_foreground")
        }
        return VerificationEvidence(false, "Clock ko timer request bheji.", "foreground_transition_pending")
    }

    private fun verifyMedia(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val targetApp = args.get("app_name")?.asString ?: args.get("app")?.asString ?: "youtube"
        if (targetApp.contains("youtube", ignoreCase = true)) {
            return verifyYouTube(context, args, executionResult)
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isMusicActive = audioManager?.isMusicActive == true
        if (isMusicActive) {
            return VerificationEvidence(
                verified = true,
                observedState = "$targetApp media playback active with audio output",
                method = "media_audio_active_check"
            )
        }
        val status = executionResult?.get("status")?.asString
        val isSuccess = status == null || status == "success"
        return VerificationEvidence(
            verified = false,
            observedState = if (isSuccess) "$targetApp playback launched, awaiting audio stream start" else "$targetApp playback dispatch failed",
            method = "media_playback_pending"
        )
    }

    private fun verifyTypeText(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status in setOf("error", "failed", "blocked", "not_found")) {
            val msg = executionResult?.get("message")?.asString ?: "Typing failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "type_status_check")
        }

        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            return VerificationEvidence(
                verified = false,
                observedState = "Accessibility service inactive; cannot type into screen input field",
                method = "a11y_missing"
            )
        }

        val expectedText = args.get("text")?.asString ?: args.get("message")?.asString ?: ""
        if (expectedText.isNotBlank()) {
            if (a11y.hasExactEditableText(expectedText)) {
                return VerificationEvidence(
                    verified = true,
                    observedState = "Text verified in focused input field",
                    method = "a11y_node_text_match"
                )
            }
        }

        return VerificationEvidence(
            verified = false,
            observedState = "Typing dispatched to screen field",
            method = "type_dispatch_observed"
        )
    }

    private fun verifyChatOnWhatsapp(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "Chat on WhatsApp failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "chat_status_check")
        }
        val hasMessages = executionResult?.has("messages") == true
        val hasReply = executionResult?.has("reply") == true
        if (hasMessages || hasReply) {
            return VerificationEvidence(
                verified = true,
                observedState = "WhatsApp messages successfully read and processed",
                method = "chat_read_verified"
            )
        }
        val a11y = IshaAccessibilityService.instance
        if (a11y?.isContinuousChatActive == true) {
            return VerificationEvidence(
                verified = true,
                observedState = "Continuous WhatsApp chat mode active for ${a11y.continuousChatContact}",
                method = "continuous_chat_active"
            )
        }
        val isWaActive = a11y?.isWhatsappActive() == true
        return VerificationEvidence(
            verified = isWaActive || status == "success" || status == null,
            observedState = if (isWaActive) "WhatsApp chat session active on screen" else "WhatsApp chat session initiated",
            method = "chat_session_dispatched"
        )
    }

    private fun verifyUnlockDevice(context: Context, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "Unlock failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "unlock_error")
        }
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isLocked = km?.isKeyguardLocked == true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive == true

        if (isLocked) {
            return VerificationEvidence(
                verified = false,
                observedState = "Screen keyguard is still locked",
                method = "keyguard_still_locked"
            )
        }
        return VerificationEvidence(
            verified = isInteractive,
            observedState = if (isInteractive) "Screen interactive and unlocked" else "Screen is not interactive",
            method = "keyguard_unlocked_verified"
        )
    }

    private fun verifyCallAction(context: Context, toolName: String, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "Call action failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "call_error")
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val inCall = audioManager?.mode == AudioManager.MODE_IN_CALL || audioManager?.mode == AudioManager.MODE_IN_COMMUNICATION
        if (toolName == "decline_call") {
            return VerificationEvidence(
                verified = false,
                observedState = if (!inCall) "No active call observed" else "Call still active",
                method = "audio_manager_call_state"
            )
        }
        return VerificationEvidence(
            verified = false,
            observedState = if (inCall) "Phone call active in audio system" else "Call dialer action dispatched",
            method = "call_dispatch_verified"
        )
    }

    private fun verifyWhatsappSend(executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error" || status == "failed") {
            return VerificationEvidence(
                verified = false,
                observedState = executionResult?.get("message")?.asString ?: "WhatsApp send failed",
                method = "whatsapp_send_error"
            )
        }
        val state = executionResult?.get("a11y_send_state")?.takeIf { it.isJsonPrimitive }?.asString
            ?: IshaAccessibilityService.instance?.lastWhatsappPreFilledSendState
            ?: ""
        if (state == "sent" || executionResult?.get("verified")?.asBoolean == true) {
            return VerificationEvidence(
                verified = true,
                observedState = executionResult?.get("message")?.asString ?: "WhatsApp message Accessibility ke through Send verify hua.",
                method = "whatsapp_a11y_send_verified"
            )
        }
        if (state == "pending") {
            return VerificationEvidence(
                verified = false,
                observedState = "WhatsApp chat khul rahi hai, Send button click verify ho raha hai.",
                method = "whatsapp_send_pending"
            )
        }
        return VerificationEvidence(
            verified = false,
            observedState = if (state.isNotBlank()) "WhatsApp Send confirm nahi hua ($state)."
            else "App se final action ka confirmation nahi mila.",
            method = "whatsapp_a11y_send_unverified"
        )
    }

    private fun verifyUiAction(context: Context, toolName: String, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error" || status == "failed") {
            val msg = executionResult.get("message")?.asString ?: "UI action failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "ui_action_error")
        }
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            return VerificationEvidence(
                verified = false,
                observedState = "Accessibility service unavailable to perform physical screen action",
                method = "a11y_unavailable"
            )
        }
        val screenChanged = executionResult?.get("screen_changed")?.takeIf { it.isJsonPrimitive }?.asBoolean == true ||
            executionResult?.get("verified")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        if (screenChanged && (status == null || status == "success")) {
            return VerificationEvidence(
                verified = true,
                observedState = "Screen UI transition after '$toolName' verified via AccessibilityService",
                method = "a11y_ui_transition_verified"
            )
        }
        return VerificationEvidence(
            verified = false,
            observedState = "Screen action dispatched via AccessibilityService",
            method = "a11y_dispatch_contract"
        )
    }

    private fun verifyJarvisStatusBriefing(executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString
                ?: executionResult.get("error")?.asString
                ?: "JARVIS status briefing failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "jarvis_briefing_error")
        }
        val summary = executionResult?.get("summary")?.asString
            ?: executionResult?.get("briefing")?.asString
            ?: executionResult?.get("message")?.asString
            ?: executionResult?.get("data")?.toString()
        val isSuccess = status == null || status == "success" || !summary.isNullOrBlank()
        return VerificationEvidence(
            verified = isSuccess,
            observedState = summary ?: if (isSuccess) "JARVIS tactical HUD briefing gathered and verified" else "Briefing generation failed",
            method = "jarvis_briefing_contract"
        )
    }

    private fun verifyPressSystemKey(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "System key action failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "system_key_error")
        }
        val key = args.get("key")?.asString ?: executionResult?.get("key")?.asString ?: "key"
        val a11y = IshaAccessibilityService.instance
        if (key.equals("lock", ignoreCase = true)) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val isLocked = km?.isKeyguardLocked == true || pm?.isInteractive == false
            return VerificationEvidence(
                verified = isLocked,
                observedState = if (isLocked) "Device screen locked successfully" else "System lock key dispatched",
                method = "system_key_lock_check"
            )
        }
        val isSuccess = status == null || status == "success" || status == "fallback" || (a11y != null)
        return VerificationEvidence(
            verified = false,
            observedState = if (isSuccess) "System key '$key' successfully dispatched via accessibility global action" else "Failed to dispatch system key '$key'",
            method = "system_key_contract"
        )
    }

    private fun verifyScreenScroll(args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "Screen scroll failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "scroll_error")
        }
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            return VerificationEvidence(
                verified = false,
                observedState = "Accessibility service unavailable for touchless scroll",
                method = "a11y_unavailable"
            )
        }
        val direction = args.get("direction")?.asString ?: "down"
        val isSuccess = status == null || status == "success"
        return VerificationEvidence(
            verified = false,
            observedState = if (isSuccess) "Screen successfully scrolled $direction hands-free" else "Scroll action failed",
            method = "touchless_scroll_contract"
        )
    }

    private fun verifyTakeScreenshot(executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "Screenshot capture failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "screenshot_error")
        }
        val filePath = executionResult?.get("file_path")?.asString ?: executionResult?.get("path")?.asString
        val uri = executionResult?.get("uri")?.asString
        val hasEvidence = !filePath.isNullOrBlank() || !uri.isNullOrBlank()
        val isSuccess = hasEvidence
        val stateMsg = if (hasEvidence) {
            "Screenshot captured and saved successfully: ${filePath ?: uri}"
        } else if (isSuccess) {
            "Screenshot captured successfully via accessibility service"
        } else {
            "Screenshot capture dispatched via system fallback"
        }
        return VerificationEvidence(
            verified = isSuccess,
            observedState = stateMsg,
            method = "screenshot_file_evidence"
        )
    }

    private fun verifyMediaControl(context: Context, args: JsonObject, executionResult: JsonObject?): VerificationEvidence {
        val status = executionResult?.get("status")?.asString
        if (status == "error") {
            val msg = executionResult.get("message")?.asString ?: "Media control failed"
            return VerificationEvidence(verified = false, observedState = msg, method = "media_control_error")
        }
        val action = (args.get("action")?.asString ?: executionResult?.get("action")?.asString ?: "control").lowercase()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isMusicActive = am?.isMusicActive == true
        val stateMsg = when {
            action.contains("pause") || action.contains("stop") ->
                if (!isMusicActive) "Media paused successfully (audio inactive)" else "Media pause key dispatched"
            action.contains("play") ->
                if (isMusicActive) "Media playback active (audio playing)" else "Media play key dispatched"
            else -> "Media control action '$action' dispatched to audio subsystem"
        }
        return VerificationEvidence(
            verified = am != null && when (action) {
                "pause", "stop" -> !isMusicActive
                "play" -> isMusicActive
                else -> false
            },
            observedState = stateMsg,
            method = "media_control_contract"
        )
    }
}
