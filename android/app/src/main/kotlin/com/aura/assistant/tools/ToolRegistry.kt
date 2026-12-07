package com.aura.assistant.tools

import android.util.Log
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Central registry bridging IshaToolRegistry declarations to [AuraTool] contracts for [ExecutionEngine].
 */
object ToolRegistry {
    private const val TAG = "ToolRegistry"
    private val tools = ConcurrentHashMap<String, AuraTool>()

    private val initialized = java.util.concurrent.atomic.AtomicBoolean(false)

    private val CRITICAL_RISK_TOOLS = setOf(
        "uninstall_app", "wipe_user_data", "factory_reset", "erase_device"
    )

    private val HIGH_CONFIRM_TOOLS = setOf(
        "empty_recycle_bin", "manage_app_storage", "delete_whatsapp_media",
        "delete_file", "delete_local_file",
        "clear_chrome_history", "clear_youtube_history", "clear_whatsapp_chat", "clear_notifications",
        "emergency_sos", "send_sos",
        "upi_payment_control", "shopping_control", "food_delivery_control", "ride_booking_control",
        "send_whatsapp", "send_whatsapp_media", "send_sms", "send_email", "make_call",
        "schedule_message_task", "chat_on_whatsapp", "start_continuous_chat",
        "instagram_send_dm", "instagram_comment_post", "instagram_post_story",
        "whatsapp_post_status", "whatsapp_trigger_backup",
        "twitter_control", "telegram_action"
    )

    private fun resolveRiskProfile(name: String, isMcp: Boolean = false): Pair<RiskLevel, Boolean> = when {
        name in CRITICAL_RISK_TOOLS -> Pair(RiskLevel.CRITICAL, true)
        name in HIGH_CONFIRM_TOOLS -> Pair(RiskLevel.HIGH, true)
        isMcp && (
            name.contains("delete") || name.contains("drop") || name.contains("remove") ||
                name.contains("write") || name.contains("send") || name.contains("upload") || name.contains("export")
            ) -> Pair(RiskLevel.HIGH, true)
        isMcp -> Pair(RiskLevel.MEDIUM, false)
        name.startsWith("delete_") || name.startsWith("send_") || name.startsWith("clear_") -> Pair(RiskLevel.HIGH, true)
        name.startsWith("toggle_") || name.startsWith("set_") || name.startsWith("create_") -> Pair(RiskLevel.MEDIUM, false)
        else -> Pair(RiskLevel.LOW, false)
    }

    private fun ensureInitialized() {
        if (initialized.compareAndSet(false, true)) {
            try {
                val declarations = com.aura.assistant.ai.IshaToolRegistry.getGeminiToolDeclarations()
                for (i in 0 until declarations.size()) {
                    val decl = declarations.get(i).asJsonObject
                    val name = decl.get("name")?.asString ?: continue
                    val desc = decl.get("description")?.asString ?: ""

                    val category = when {
                        name.contains("whatsapp") || name.contains("call") || name.contains("sms") || name.contains("contact") -> ToolCategory.COMMUNICATION
                        name.contains("media") || name.contains("youtube") || name.contains("music") || name.contains("volume") || name.contains("song") -> ToolCategory.MEDIA
                        name.contains("map") || name.contains("location") || name.contains("cab") -> ToolCategory.NAVIGATION
                        name.contains("app") -> ToolCategory.APPS
                        name.contains("screen") || name.contains("tap") || name.contains("click") -> ToolCategory.AUTOMATION
                        name.contains("file") || name.contains("storage") || name.contains("pdf") -> ToolCategory.FILES
                        name.contains("alarm") || name.contains("timer") || name.contains("note") || name.contains("calendar") -> ToolCategory.PRODUCTIVITY
                        name.contains("camera") || name.contains("photo") || name.contains("vision") -> ToolCategory.VISION
                        else -> ToolCategory.SYSTEM
                    }

                    val (riskLevel, requiresConfirm) = resolveRiskProfile(name)

                    tools[name] = IshaToolAdapter(
                        id = name,
                        name = name,
                        description = desc,
                        category = category,
                        riskLevel = riskLevel,
                        requiresConfirmation = requiresConfirm
                    )
                }
                Log.i(TAG, "ToolRegistry auto-populated with ${tools.size} tools from IshaToolRegistry declarations.")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to auto-populate ToolRegistry: ${e.message}")
            }
        }
    }

    fun createDynamicTool(name: String): AuraTool {
        val mcpDesc = com.aura.assistant.plugins.McpClientManager.getToolDescriptor(exposedToolName = name)
        val (riskLevel, requiresConfirm) = resolveRiskProfile(name, isMcp = mcpDesc != null)
        val dynamicTool = IshaToolAdapter(
            id = name,
            name = name,
            description = mcpDesc?.description?.ifBlank { "MCP remote tool ${mcpDesc.remoteName}" } ?: "Dynamic action $name",
            category = ToolCategory.SYSTEM,
            riskLevel = riskLevel,
            requiresConfirmation = requiresConfirm
        )
        tools[name] = dynamicTool
        return dynamicTool
    }

    fun getTool(name: String): AuraTool? {
        ensureInitialized()
        val normalized = com.aura.assistant.ai.IshaToolRegistry.normalizeToolName(name)
        return tools[normalized] ?: tools[name] ?: createDynamicTool(normalized)
    }
}

/**
 * Universal adapter bridging IshaToolRegistry implementations to the AURA Agent Core v4 AuraTool contract.
 */
class IshaToolAdapter(
    override val id: String,
    override val name: String,
    override val description: String,
    override val category: ToolCategory = ToolCategory.SYSTEM,
    override val riskLevel: RiskLevel = RiskLevel.LOW,
    override val requiresConfirmation: Boolean = false
) : IshaTool {
    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        val permission = when (name) {
            "send_sms" -> android.Manifest.permission.SEND_SMS
            "read_recent_sms" -> android.Manifest.permission.READ_SMS
            "get_recent_calls" -> android.Manifest.permission.READ_CALL_LOG
            "get_contacts_list" -> android.Manifest.permission.READ_CONTACTS
            else -> null
        }
        if (permission != null && !context.hasPermission(permission)) {
            return ToolResult(toolId = id, status = ToolStatus.UNAVAILABLE,
                message = "Enable ${permission.substringAfterLast('.')} in Android app permissions for this action.")
        }
        val resultJson = com.aura.assistant.ai.IshaToolRegistry.executeTool(context.applicationContext, name, arguments)
        val status = resultJson.get("status")?.asString ?: "success"
        val message = resultJson.get("message")?.asString
            ?: resultJson.get("error")?.asString
            ?: status
        return if (status in setOf("error", "failed", "not_found", "unsupported", "not_supported", "permission_needed", "needs_clarification", "blocked", "cancelled")) {
            ToolResult(
                toolId = id,
                status = ToolStatus.FAILED,
                message = message,
                data = resultJson,
                retryable = status == "error" || status == "failed"
            )
        } else {
            ToolResult.success(
                toolId = id,
                message = message,
                data = resultJson
            )
        }
    }

    override suspend fun verify(
        arguments: JsonObject,
        result: ToolResult,
        context: ToolContext
    ): VerificationResult {
        val evidence = com.aura.assistant.execution.ExecutionVerifier.verify(
            context.applicationContext,
            name,
            arguments,
            result.data
        )
        return VerificationResult(
            status = if (evidence.verified) VerificationStatus.VERIFIED_SUCCESS else VerificationStatus.FAILED_VERIFICATION,
            observedState = evidence.observedState ?: "Observed after $name"
        )
    }
}
