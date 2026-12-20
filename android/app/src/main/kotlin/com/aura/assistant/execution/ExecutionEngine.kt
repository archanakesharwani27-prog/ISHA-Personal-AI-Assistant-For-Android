package com.aura.assistant.execution

import kotlinx.coroutines.sync.withLock
import android.content.Context
import android.util.Log
import com.aura.assistant.memory.AuraExperienceDatabase
import com.aura.assistant.memory.ExperienceRecord
import com.aura.assistant.tools.AuthorizationResult
import com.aura.assistant.tools.AuraTool
import com.aura.assistant.tools.CapabilityStatus
import com.aura.assistant.tools.ToolContext
import com.aura.assistant.tools.ToolRegistry
import com.aura.assistant.tools.ToolResult
import com.aura.assistant.tools.ToolStatus
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Autonomous Tool Execution Engine for AURA Agent Core v4.
 *
 * Implements the 10-stage execution lifecycle:
 * DISCOVER → VALIDATE → AUTHORIZE → PREPARE → EXECUTE → OBSERVE → VERIFY → RECOVER → COMMIT → LEARN
 */
object ExecutionEngine {
    private val confirmationLock = kotlinx.coroutines.sync.Mutex()
    private const val TAG = "ExecutionEngine"

    private val TRANSIENT_SETTLE_METHODS = setOf(
        "foreground_transition_pending",
        "keyguard_still_locked",
        "youtube_autoplay_pending",
        "youtube_fg_loading",
        "media_playback_pending",
        "torch_state_pending",
        "next_alarm_clock",
        "whatsapp_send_pending",
        "type_dispatch_observed",
        "a11y_missing",
        "action_dispatch_contract"
    )

    private val ASYNC_IN_PROGRESS_METHODS = setOf(
        "youtube_autoplay_pending",
        "youtube_fg_loading",
        "youtube_unverified",
        "media_playback_pending",
        "whatsapp_send_pending"
    )

    private val EXTERNAL_UI_RETURN_TOOLS = setOf(
        "open_app",
        "search_internet",
        "youtube_search",
        "play_youtube",
        "navigate_maps",
        "google_maps",
        "chat_on_whatsapp",
        "whatsapp_type_message",
        "type_message",
        "send_sms",
        "send_email",
        "make_call",
        "universal_app_control",
        "perform_app_action",
        "run_routine",
        "create_alarm"
    )

    private val RETRYABLE_STATE_MISMATCH_METHODS = setOf(
        "AudioManager.getStreamVolume",
        "Settings.System.SCREEN_BRIGHTNESS",
        "NotificationManager.currentInterruptionFilter",
        "BluetoothManager.adapter.isEnabled",
        "WifiManager.isWifiEnabled",
        "torch_state_pending",
        "keyguard_still_locked",
        "foreground_transition_pending",
        "siren_state_check",
        "siren_stopped_check",
        "tool_contract_verify"
    )

    suspend fun execute(
        tool: AuraTool,
        arguments: JsonObject,
        context: Context,
        scope: CoroutineScope,
        callId: String = "",
        retryPolicy: RetryPolicy = RetryPolicy.DEFAULT,
        allowVoiceModelConfirmation: Boolean = false,
        recentPrompt: String? = null
    ): ToolResult {
        if (!recentPrompt.isNullOrBlank()) {
            com.aura.assistant.ai.IshaVoiceContextBridge.lastUserPrompt = recentPrompt
        }
        if (tool.name in EXTERNAL_UI_RETURN_TOOLS) {
            com.aura.assistant.ai.IshaVoiceContextBridge.suppressToolResetFor(20_000L)
        }
        val toolContext = ToolContext(
            applicationContext = context,
            scope = scope,
            callId = callId,
            timeoutMs = RetryPolicy.getToolTimeout(tool.name)
        )
        val startTime = System.currentTimeMillis()

        // ── Stage 0: PLUGIN GOVERNANCE ───────────────────────────────────
        val (pluginPermitted, pluginDeniedReason) = try {
            com.aura.assistant.plugins.IshaPluginManager.isToolPermitted(context, tool.name)
        } catch (_: Throwable) {
            Pair(true, null)
        }
        if (!pluginPermitted) {
            val msg = pluginDeniedReason ?: "Plugin for '${tool.name}' is disabled."
            try {
                com.aura.assistant.plugins.IshaPluginManager.recordPluginExecution(
                    context = context,
                    toolName = tool.name,
                    success = false,
                    verified = false,
                    summary = msg,
                    durationMs = System.currentTimeMillis() - startTime
                )
            } catch (_: Throwable) {}
            return ToolResult(
                toolId = tool.id,
                callId = callId,
                status = ToolStatus.UNAVAILABLE,
                message = msg
            )
        }

        // ── Stage 1: DISCOVER & Stage 2: VALIDATE ───────────────────────
        val availability = tool.isAvailable(toolContext)
        if (availability != CapabilityStatus.AVAILABLE) {
            Log.w(TAG, "Tool '${tool.name}' is not available: $availability")
            return ToolResult(
                toolId = tool.id,
                callId = callId,
                status = ToolStatus.UNAVAILABLE,
                message = "Tool '${tool.name}' unavailable in current device environment: $availability"
            )
        }

        // ── Stage 3: AUTHORIZE ──────────────────────────────────────────
        val policyAssessment = com.aura.assistant.security.PolicyEngine.assess(
            toolName = tool.name,
            riskLevel = tool.riskLevel,
            arguments = arguments,
            recentPrompt = recentPrompt
        )
        val policyDecision = policyAssessment.decision
        if (policyDecision == com.aura.assistant.security.PolicyDecision.DENY_UNSAFE) {
            Log.e(TAG, "Tool '${tool.name}' denied by PolicyEngine (CRITICAL risk).")
            return ToolResult.denied(tool.id, "Security policy denied critical/unsafe action '${tool.name}'.")
        }

        val auth = tool.authorize(toolContext)
        if (auth == AuthorizationResult.DENIED) {
            return ToolResult.denied(tool.id, "Android ya app settings ne action block kiya.")
        }
        if (policyDecision == com.aura.assistant.security.PolicyDecision.REQUIRE_CONFIRMATION ||
            auth == AuthorizationResult.NEEDS_CONFIRMATION) {
            val prompt = policyAssessment.clarificationPrompt ?: buildString {
                append(tool.name.replace('_', ' '))
                arguments.entrySet().filter { it.key != "confirmed" && !it.value.isJsonNull }.forEach { (key, value) ->
                    append("\n${key.replace('_', ' ')}: ")
                    append(if (value.isJsonPrimitive) value.asString else value.toString())
                }
            }
            if (allowVoiceModelConfirmation) {
                if (!com.aura.assistant.security.ConfirmationEngine.consumeVoiceApproval(tool.name, arguments)) {
                    com.aura.assistant.security.ConfirmationEngine.armVoiceConfirmation(tool.name, arguments, prompt)
                    return ToolResult(
                        toolId = tool.id,
                        callId = callId,
                        status = ToolStatus.NEEDS_CONFIRMATION,
                        message = prompt
                    )
                }
            } else {
                val approved = confirmationLock.withLock {
                    val decision = CompletableDeferred<Boolean>()
                    com.aura.assistant.security.ConfirmationEngine.request(
                        toolName = tool.name, promptText = prompt,
                        onConfirm = { decision.complete(true) }, onCancel = { decision.complete(false) }
                    )
                    try {
                        withTimeoutOrNull(25_000L) { decision.await() }
                    } finally {
                        if (!decision.isCompleted) com.aura.assistant.security.ConfirmationEngine.cancel()
                    }
                }
                if (approved != true) {
                    return ToolResult(toolId = tool.id, callId = callId,
                        status = if (approved == false) ToolStatus.CANCELLED else ToolStatus.NEEDS_CONFIRMATION,
                        message = if (approved == false) "Action cancelled." else "Open ISHA to confirm the requested action.")
                }
            }
        }

        // ── Stage 4: PREPARE ────────────────────────────────────────────
        var attempts = 0
        var currentBackoff = retryPolicy.initialBackoffMs
        var lastResult: ToolResult? = null

        val allowedRetries = minOf(retryPolicy.maxRetries, RetryPolicy.getPolicyForTool(tool.name).maxRetries)
        while (attempts <= allowedRetries) {
            attempts++
            Log.i(TAG, "Executing tool '${tool.name}' (attempt $attempts/${retryPolicy.maxRetries + 1})")

            // ── Stage 5: EXECUTE ────────────────────────────────────────
            val executionResult = withTimeoutOrNull(toolContext.timeoutMs) {
                try {
                    tool.execute(arguments, toolContext)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Exception during '${tool.name}' execution: ${e.message}", e)
                    ToolResult.failure(
                        toolId = tool.id,
                        message = "Execution failed: ${e.message}",
                        retryable = true
                    )
                }
            } ?: ToolResult(
                toolId = tool.id,
                callId = callId,
                status = ToolStatus.TIMEOUT,
                message = "Tool '${tool.name}' timed out after ${toolContext.timeoutMs}ms",
                retryable = true
            )

            // ── Stage 6: OBSERVE & Stage 7: VERIFY ──────────────────────
            var evidence = ExecutionVerifier.verify(
                context = context,
                tool = tool,
                arguments = arguments,
                executionResult = executionResult,
                toolContext = toolContext
            )

            // Non-blocking transient settle poll (e.g. Activity window transitions, keyguard dismiss animations, YouTube/WhatsApp typing)
            if (executionResult.status == ToolStatus.SUCCESS && !evidence.verified && evidence.method in TRANSIENT_SETTLE_METHODS) {
                val maxPolls = when (evidence.method) {
                    "youtube_autoplay_pending", "youtube_fg_loading", "media_playback_pending" -> 14
                    "action_dispatch_contract", "foreground_transition_pending", "type_dispatch_observed", "a11y_missing", "whatsapp_send_pending" -> 8
                    else -> 2
                }
                for (settleAttempt in 1..maxPolls) {
                    delay(450L)
                    evidence = ExecutionVerifier.verify(
                        context = context,
                        tool = tool,
                        arguments = arguments,
                        executionResult = executionResult,
                        toolContext = toolContext
                    )
                    if (evidence.verified) {
                        Log.i(TAG, "Tool '${tool.name}' state settled & verified on poll #$settleAttempt (${evidence.method})")
                        break
                    }
                }
            }

            val verifiedResult = executionResult.copy(
                evidence = evidence,
                durationMs = System.currentTimeMillis() - startTime
            )

            if (verifiedResult.status == ToolStatus.SUCCESS) {
                val shouldRetryUnverified = !evidence.verified &&
                    evidence.method !in ASYNC_IN_PROGRESS_METHODS &&
                    evidence.method in RETRYABLE_STATE_MISMATCH_METHODS &&
                    attempts <= allowedRetries

                if (!shouldRetryUnverified) {
                    if (!evidence.verified) {
                        Log.w(TAG, "Tool '${tool.name}' executed but verification remains UNVERIFIED: ${evidence.observedState}")
                    }
                    // ── Stage 9: COMMIT & Stage 10: LEARN ───────────────────
                    Log.i(TAG, "Tool '${tool.name}' successfully executed and observed in ${verifiedResult.durationMs}ms (verified: ${evidence.verified})")
                    recordLearning(context, tool, arguments, verifiedResult, evidence.verified)
                    return verifiedResult
                }

                Log.w(TAG, "Tool '${tool.name}' reported success but physical state mismatch (${evidence.method}: ${evidence.observedState}); triggering Stage 8 retry...")
                lastResult = verifiedResult.copy(retryable = true)
            } else {
                lastResult = verifiedResult
                if (!verifiedResult.retryable || attempts > allowedRetries) {
                    break
                }
            }

            // ── Stage 8: RECOVER (Backoff retry) ────────────────────────
            Log.w(TAG, "Retrying '${tool.name}' in ${currentBackoff}ms...")
            delay(currentBackoff)
            currentBackoff = (currentBackoff * retryPolicy.backoffMultiplier).toLong()
        }

        val fallbackResult = attemptSafeFallback(context, tool.name, arguments, scope, callId, lastResult)
        if (fallbackResult != null) {
            recordLearning(context, tool, arguments, fallbackResult, fallbackResult.status == ToolStatus.SUCCESS)
            return fallbackResult
        }

        val finalResult = lastResult ?: ToolResult.failure(
            toolId = tool.id,
            message = "Tool '${tool.name}' failed after $attempts attempts.",
            durationMs = System.currentTimeMillis() - startTime
        )

        recordLearning(context, tool, arguments, finalResult, false)
        return finalResult
    }

    private suspend fun attemptSafeFallback(
        context: Context,
        toolName: String,
        arguments: JsonObject,
        scope: CoroutineScope,
        callId: String,
        failedResult: ToolResult?
    ): ToolResult? {
        if (failedResult?.status == ToolStatus.SUCCESS) return null
        val fallbackName = when (toolName) {
            "web_search" -> if (arguments.has("query")) "search_internet" else null
            else -> null
        } ?: return null

        val fallbackTool = ToolRegistry.getTool(fallbackName) ?: return null
        Log.w(TAG, "Recovering '$toolName' via safe fallback tool '$fallbackName'")
        val fallbackExec = execute(
            tool = fallbackTool,
            arguments = arguments.deepCopy(),
            context = context,
            scope = scope,
            callId = callId,
            retryPolicy = RetryPolicy(maxRetries = 0)
        )
        return if (fallbackExec.status == ToolStatus.SUCCESS) fallbackExec else null
    }

    private fun recordLearning(
        context: Context,
        tool: AuraTool,
        arguments: JsonObject,
        result: ToolResult,
        success: Boolean
    ) {
        val reason = result.error?.message ?: result.message
        try {
            val layerUsed = com.aura.assistant.plugins.IshaPluginManager.resolveLayerForTool(context, tool.name)
            com.aura.assistant.plugins.IshaPluginManager.recordPluginExecution(
                context = context,
                toolName = tool.name,
                layer = layerUsed,
                success = success,
                verified = result.evidence?.verified == true,
                summary = reason?.takeIf { it.isNotBlank() } ?: tool.name,
                durationMs = result.durationMs
            )
        } catch (_: Throwable) {}
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                com.aura.assistant.memory.ExperienceMemory.recordExecutionLesson(
                    context = context,
                    toolName = tool.name,
                    success = success && result.evidence?.verified != false,
                    durationMs = result.durationMs,
                    evidenceMethod = result.evidence?.method,
                    failureReason = reason
                )
            } catch (_: Throwable) {}
            try {
                AuraExperienceDatabase.getInstance(context).recordExecution(
                    ExperienceRecord(
                        normalizedIntent = tool.name,
                        userInput = tool.description,
                        tool = tool.name,
                        arguments = arguments.toString(),
                        executionStatus = result.status.name,
                        verificationStatus = if (result.evidence?.verified == true) "VERIFIED_SUCCESS" else "UNVERIFIED",
                        failureReason = reason,
                        latencyMs = result.durationMs
                    )
                )
            } catch (_: Throwable) {}
        }
    }

    /**
     * Executes a tool through the full 10-stage autonomous lifecycle:
     * DISCOVER → VALIDATE → AUTHORIZE (PolicyEngine) → PREPARE → EXECUTE (Timeout) →
     * OBSERVE → VERIFY (ExecutionVerifier) → RECOVER (Retry & Fallback) → COMMIT → LEARN (ExperienceDatabase)
     *
     * Returns a structured JsonObject preserving exact REST schema for Gemini and internal services.
     */
    suspend fun executeTool(
        context: Context,
        toolName: String,
        arguments: JsonObject,
        scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.Dispatchers.IO),
        callId: String = "",
        allowVoiceModelConfirmation: Boolean = false,
        recentPrompt: String? = null
    ): JsonObject {
        val (normalizedName, normalizedArgs) = com.aura.assistant.ai.IshaToolRegistry.normalizeToolCall(toolName, arguments.deepCopy())
        normalizedArgs.remove("_media_volume_step")
        if (normalizedName == "set_volume" && normalizedArgs.has("relative_direction")) {
            val audio = context.getSystemService(android.media.AudioManager::class.java)
            val stream = android.media.AudioManager.STREAM_MUSIC
            val max = audio.getStreamMaxVolume(stream)
            if (max <= 0 || audio.isVolumeFixed) return JsonObject().apply {
                addProperty("status", "error")
                addProperty("message", "Is device par media volume adjust nahi ho sakta.")
            }
            val change = normalizedArgs.remove("relative_direction").asInt.coerceIn(-1, 1)
            val target = (audio.getStreamVolume(stream) + change).coerceIn(0, max)
            normalizedArgs.addProperty("_media_volume_step", target)
        }
        normalizedArgs.remove("confirmed")
        com.aura.assistant.ai.IshaToolRegistry.bindLocalRecipient(context, normalizedName, normalizedArgs)?.let { return it }
        val tool = ToolRegistry.getTool(normalizedName) ?: ToolRegistry.createDynamicTool(normalizedName)
        val policy = RetryPolicy.getPolicyForTool(normalizedName)
        val toolResult = execute(
            tool = tool,
            arguments = normalizedArgs,
            context = context,
            scope = scope,
            callId = callId,
            retryPolicy = policy,
            allowVoiceModelConfirmation = allowVoiceModelConfirmation,
            recentPrompt = recentPrompt
        )

        val output = JsonObject()
        val isVerified = toolResult.evidence?.verified == true
        val observedState = toolResult.evidence?.observedState

        when (toolResult.status) {
            ToolStatus.SUCCESS -> {
                if (isVerified) {
                    output.addProperty("status", "success")
                    output.addProperty("message", toolResult.message)
                    toolResult.data?.entrySet()?.forEach { (k, v) ->
                        if (!output.has(k)) output.add(k, v)
                    }
                    if (!output.has("_task_guidance")) {
                        val stateInfo = if (!observedState.isNullOrBlank()) " ($observedState)" else ""
                        output.addProperty(
                            "_task_guidance",
                            "Tool '$toolName' finished and physically verified$stateInfo. Give a short, sweet spoken Hindi/Hinglish confirmation to Boss."
                        )
                    }
                } else {
                    // Action dispatched or in-progress, but physical evidence is NOT yet verified
                    output.addProperty("status", "unverified")
                    output.addProperty("message", "Request bheji. Result confirm nahi hua." + observedState?.let { " $it" }.orEmpty())
                    toolResult.data?.entrySet()?.forEach { (k, v) ->
                        if (!output.has(k)) output.add(k, v)
                    }
                    val guidanceMsg = if (!observedState.isNullOrBlank()) observedState else "action in progress"
                    output.addProperty(
                        "_task_guidance",
                        "CRITICAL VERIFICATION NOTICE: Tool '$toolName' is in progress but NOT yet physically verified ($guidanceMsg). " +
                                "DO NOT say 'Done', 'Ho gaya', 'Play kar diya', ya 'Bhej diya'! " +
                                "Acknowledge the ongoing action honestly in natural Hindi/Hinglish (e.g. '$toolName open karke play kar rahi hoon...' ya 'process chal rahi hai...')."
                    )
                }
            }
            ToolStatus.NEEDS_CONFIRMATION -> {
                output.addProperty("status", "needs_confirmation")
                output.addProperty("message", toolResult.message)
                output.addProperty("tool_name", toolName)
                output.addProperty("requires_confirmation", true)
                output.addProperty(
                    "_task_guidance",
                    "CRITICAL CONFIRMATION REQUIRED: Sensitive action '$toolName' is PAUSED and NOT executed yet (${toolResult.message}). " +
                        "Ask Boss briefly in natural Hindi/Hinglish to confirm the exact action, and DO NOT claim it succeeded. " +
                        "As soon as Boss says Haan/Yes/Kar do, IMMEDIATELY call '$toolName' again with the same parameters. " +
                        "If Boss says Nahi/Cancel, confirm cancellation without calling the tool again."
                )
            }
            ToolStatus.UNAVAILABLE -> {
                output.addProperty("status", "error")
                output.addProperty("message", toolResult.message)
            }
            ToolStatus.DENIED -> {
                output.addProperty("status", "error")
                output.addProperty("message", toolResult.message)
            }
            else -> {
                output.addProperty("status", "error")
                output.addProperty("message", toolResult.message)
                if (toolResult.error != null) {
                    output.addProperty("error", toolResult.error.message)
                }
                toolResult.data?.entrySet()?.forEach { (k, v) ->
                    if (!output.has(k)) output.add(k, v)
                }
            }
        }
        toolResult.evidence?.let {
            output.addProperty("verified", it.verified)
            if (it.observedState != null) {
                output.addProperty("observedState", it.observedState)
            }
        }
        return output
    }
}
