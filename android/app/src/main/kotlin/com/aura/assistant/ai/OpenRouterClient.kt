package com.aura.assistant.ai

import com.aura.assistant.execution.LocalCommandPlan
import com.aura.assistant.execution.LocalStep

import android.content.Context
import android.util.Log
import com.aura.assistant.config.Secrets
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.MessageRole
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * ⚡ Ultra-Low Latency Fast LLM Client (Groq LPU & OpenRouter Gateway).
 *
 * Provides ~80ms to 500ms sub-second text chat and instant native tool calling:
 * - Direct SSE streaming from Groq (api.groq.com) and OpenRouter (openrouter.ai).
 * - Full OpenAI Function Calling schema support for native Android tools.
 * - Used autonomously by ISHA for fast conversational turns and sub-second tool execution.
 */
class OpenRouterClient(
    private val context: Context,
    customHttpClient: OkHttpClient? = null
) {

    companion object {
        private const val TAG = "FastLlmClient"
        private const val GROQ_URL = "https://api.groq.com/openai/v1/chat/completions"
        private const val OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"
        private const val NVIDIA_URL = "https://integrate.api.nvidia.com/v1/chat/completions"
        private const val BILLING_COOLDOWN_MS = 10 * 60_000L
        private const val RATE_LIMIT_COOLDOWN_MS = 60_000L

        private val GROQ_MODELS = listOf(
            "openai/gpt-oss-20b",
            "openai/gpt-oss-120b",
            "qwen/qwen3.8-27b"
        )

        private val OPENROUTER_MODELS = listOf(
            "nvidia/nemotron-3.5-lightning:free",
            "google/gemma-4-31b-it:free",
            "nvidia/nemotron-3.5-super-vl:free",
            "openrouter/free"
        )

        private val NVIDIA_MODELS = listOf(
            "nvidia/nemotron-3.5-bolt-e4b",
            "nvidia/nemotron-3.5-lightning-30b-a3b",
            "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning"
        )

        @Volatile internal var groqCooldownUntilMs: Long = 0L
        @Volatile internal var openRouterCooldownUntilMs: Long = 0L
        @Volatile internal var nvidiaCooldownUntilMs: Long = 0L
        private val unavailableModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        internal fun resetCooldownsForTest() {
            groqCooldownUntilMs = 0L
            openRouterCooldownUntilMs = 0L
            nvidiaCooldownUntilMs = 0L
            unavailableModels.clear()
        }

        internal val COMPOSITE_WORKFLOW_TOOLS = setOf(
            "play_youtube",
            "play_media",
            "instagram_like_post",
            "instagram_user_action",
            "facebook_control",
            "youtube_interact",
            "snapchat_control",
            "social_share_to_app",
            "instagram_send_dm",
            "send_whatsapp",
            "send_email",
            "navigate_maps",
            "manage_bluetooth_assistant"
        )

        /**
         * Returns true ONLY when the prompt clearly asks for another independent
         * action/domain that has not yet been satisfied by [records].
         */
        internal fun hasIndependentFollowUpClause(
            prompt: String,
            records: List<TurnToolRecord>
        ): Boolean {
            if (records.isEmpty()) return true
            val p = prompt.lowercase()
            val hasConjunction = p.contains(",") || p.contains(
                Regex("\\b(aur|aut|and|then|uske baad|phir|fir|also)\\b", RegexOption.IGNORE_CASE)
            )
            if (!hasConjunction) return false

            val executedNames = records.filter { it.status == "success" }.map { it.toolName }.toSet()
            if (executedNames.isEmpty()) return true

            val needsUtilityFollowUp = p.contains(
                Regex("\\b(torch|flash|flashlight|wifi|bluetooth|volume|brightness|dnd|silent|alarm|timer|call|email|gmail|maps|navigate|battery|screenshot|settings|calculator)\\b")
            ) && executedNames.none {
                it.startsWith("set_") || it.contains("alarm") || it.contains("timer") ||
                    it.contains("call") || it == "send_email" || it == "navigate_maps" ||
                    it == "get_battery_status" || it == "take_screenshot" ||
                    it == "universal_app_control" || it == "open_app"
            }
            if (needsUtilityFollowUp) return true

            val needsSeparateMessaging = p.contains(Regex("\\b(whatsapp|wa|sms|text message)\\b")) &&
                executedNames.none { it == "social_share_to_app" || it == "send_whatsapp" || it == "send_sms" || it == "chat_on_whatsapp" }
            if (needsSeparateMessaging) return true

            val asksFollow = p.contains(Regex("\\bfollow\\b"))
            val asksBatchLike = p.contains(Regex("\\b(like|pasand)\\b"))
            if (p.contains(Regex("\\b(instagram|insta)\\b")) && asksFollow && asksBatchLike) {
                val combinedFollowAndLikeDone = records.any { r ->
                    r.status == "success" && r.toolName == "instagram_user_action" &&
                        r.payloadJson.contains("follow_verified") && r.payloadJson.contains("liked_count")
                }
                val igActionsCount = records.count {
                    it.status == "success" && (it.toolName == "instagram_user_action" || it.toolName == "instagram_like_post")
                }
                if (!combinedFollowAndLikeDone && igActionsCount < 2) return true
            }

            if (p.contains(Regex("\\byoutube\\b")) && executedNames.none { it == "play_youtube" || it == "youtube_interact" }) return true
            if (p.contains(Regex("\\b(facebook|fb)\\b")) && executedNames.none { it == "facebook_control" }) return true
            if (p.contains(Regex("\\b(snapchat|snap)\\b")) && executedNames.none { it == "snapchat_control" }) return true

            return false
        }
    }

    private val httpClient = customHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun isTimeoutFailure(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            if (cur is java.net.SocketTimeoutException || cur is java.io.InterruptedIOException) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun openRouterHeaders(): Map<String, String> = mapOf(
        "HTTP-Referer" to "https://github.com/archanakesharwani27-prog/ISHA-Personal-AI-Assistant-For-Android",
        "X-Title" to "ISHA AI Assistant"
    )

    private fun recordProviderFailure(url: String, code: Int?) {
        val now = System.currentTimeMillis()
        val cooldown = when (code) {
            402, 401 -> BILLING_COOLDOWN_MS
            429 -> RATE_LIMIT_COOLDOWN_MS
            else -> 0L
        }
        if (cooldown <= 0L) return
        if (url == OPENROUTER_URL) {
            openRouterCooldownUntilMs = now + cooldown
            Log.w(TAG, "Cooling down OpenRouter for ${cooldown / 1000}s after HTTP $code")
        } else if (url == GROQ_URL) {
            groqCooldownUntilMs = now + cooldown
            Log.w(TAG, "Cooling down Groq for ${cooldown / 1000}s after HTTP $code")
        } else if (url == NVIDIA_URL) {
            nvidiaCooldownUntilMs = now + cooldown
            Log.w(TAG, "Cooling down NVIDIA NIM for ${cooldown / 1000}s after HTTP $code")
        }
    }

    private fun extractHttpCode(e: Throwable?): Int? {
        val msg = e?.message ?: return null
        val match = Regex("HTTP\\s+(\\d{3})").find(msg) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun currentEffortMode(): com.aura.assistant.brain.EffortMode = try {
        com.aura.assistant.ui.components.IshaSettingsManager.getEffortMode(context)
    } catch (_: Throwable) {
        com.aura.assistant.brain.EffortMode.BALANCED
    }

    /**
     * Autonomously streams chat response using Groq (Tier 0: ~80ms) or OpenRouter (Tier 1: ~150ms).
     */
    suspend fun streamFastChat(
        systemPrompt: String,
        history: List<ChatMessage>,
        prompt: String,
        callback: ChatStreamCallback
    ): String = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        var anyKeyConfigured = false
        val now = System.currentTimeMillis()

        val groqKey = Secrets.getActiveGroqKey(context)
        if (groqKey.isNotBlank()) {
            anyKeyConfigured = true
            if (now >= groqCooldownUntilMs) {
                try {
                    Log.i(TAG, "⚡ Attempting Tier-0 Groq LPU streaming (<100ms)...")
                    return@withContext executeChatStream(
                        url = GROQ_URL,
                        apiKey = groqKey,
                        models = GROQ_MODELS,
                        extraHeaders = emptyMap(),
                        systemPrompt = systemPrompt,
                        history = history,
                        prompt = prompt,
                        callback = callback
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(GROQ_URL, extractHttpCode(e))
                    Log.w(TAG, "Groq streaming attempt failed (${e.message}), trying OpenRouter...")
                }
            }
        }

        val openRouterKey = Secrets.getActiveOpenRouterKey(context)
        if (openRouterKey.isNotBlank()) {
            anyKeyConfigured = true
            if (now >= openRouterCooldownUntilMs) {
                try {
                    Log.i(TAG, "⚡ Attempting Tier-1 OpenRouter streaming (<200ms)...")
                    return@withContext executeChatStream(
                        url = OPENROUTER_URL,
                        apiKey = openRouterKey,
                        models = OPENROUTER_MODELS,
                        extraHeaders = openRouterHeaders(),
                        systemPrompt = systemPrompt,
                        history = history,
                        prompt = prompt,
                        callback = callback
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(OPENROUTER_URL, extractHttpCode(e))
                    Log.w(TAG, "OpenRouter streaming attempt failed (${e.message})...")
                }
            }
        }

        val nvidiaKey = com.aura.assistant.config.ApiKeyManager.getNvidiaKey(context)
        if (nvidiaKey.isNotBlank()) {
            anyKeyConfigured = true
            if (now >= nvidiaCooldownUntilMs) {
                try {
                    Log.i(TAG, "⚡ Attempting Tier-2 NVIDIA NIM streaming...")
                    return@withContext executeChatStream(
                        url = NVIDIA_URL,
                        apiKey = nvidiaKey,
                        models = NVIDIA_MODELS,
                        extraHeaders = emptyMap(),
                        systemPrompt = systemPrompt,
                        history = history,
                        prompt = prompt,
                        callback = callback
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(NVIDIA_URL, extractHttpCode(e))
                    Log.w(TAG, "NVIDIA NIM streaming attempt failed (${e.message})...")
                }
            }
        }

        if (!anyKeyConfigured) {
            throw IllegalStateException("Neither OpenRouter nor Groq API keys are available")
        }
        throw (lastError ?: IllegalStateException("Fast LLM providers currently in cooldown"))
    }

    internal data class TurnToolRecord(
        val toolName: String,
        val status: String,
        val summary: String,
        val payloadJson: String
    )

    internal class TurnToolState {
        val executedBySig = linkedMapOf<String, JsonObject>()
        val records = mutableListOf<TurnToolRecord>()
        var sideEffectExecuted: Boolean = false

        fun record(toolName: String, args: JsonObject, result: JsonObject) {
            val sig = "$toolName|${canonicalArgs(args)}"
            executedBySig[sig] = result
            val status = result.get("status")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase() ?: "success"
            val summary = result.get("message")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val compactPayload = result.deepCopy().apply { remove("_task_guidance") }.toString().take(900)
            records.add(TurnToolRecord(toolName, status, summary, compactPayload))
            if (status == "success" && isSideEffectTool(toolName)) {
                sideEffectExecuted = true
            }
        }

        fun lookup(toolName: String, args: JsonObject): JsonObject? {
            return executedBySig["$toolName|${canonicalArgs(args)}"]
        }

        fun joinedSummary(): String? {
            val parts = records.mapNotNull { r ->
                r.summary.takeIf { it.isNotBlank() }
            }.distinct()
            return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        fun buildGroundingNote(): String {
            val lines = records.mapNotNull { r ->
                val detail = r.payloadJson.ifBlank { r.summary.ifBlank { r.status } }
                "- ${r.toolName} (${r.status}): $detail"
            }.distinct()
            return buildString {
                append("[Verified tool results ALREADY executed in this turn — use ONLY these exact facts; do NOT fabricate names, numbers, or timestamps]:\n")
                append(lines.joinToString("\n"))
            }
        }

        private fun canonicalArgs(args: JsonObject): String {
            val sorted = JsonObject()
            for (k in args.keySet().sorted()) {
                sorted.add(k, args.get(k))
            }
            return sorted.toString()
        }

        private fun isSideEffectTool(toolName: String): Boolean {
            return toolName.startsWith("send_") || toolName.startsWith("schedule_") ||
                toolName.startsWith("create_") || toolName.startsWith("delete_") ||
                toolName.startsWith("toggle_") || toolName.startsWith("set_") ||
                toolName.startsWith("play_") || toolName.startsWith("write_") ||
                toolName.startsWith("remember_") || toolName.startsWith("forget_") ||
                toolName.startsWith("screen_") || toolName.startsWith("mcp_") ||
                toolName.startsWith("instagram_") || toolName.startsWith("facebook_") ||
                toolName.startsWith("youtube_") || toolName.startsWith("snapchat_") ||
                toolName.startsWith("social_") ||
                toolName in setOf(
                    "make_call", "accept_call", "decline_call", "edit_video",
                    "universal_app_control", "find_and_tap", "autonomous_ui_action",
                    "cross_app_workflow", "open_system_settings", "open_app"
                )
        }
    }

    /**
     * Executes fast chat with OpenAI-compatible tool calling support using Groq or OpenRouter.
     */
    suspend fun streamChatWithTools(
        systemPrompt: String,
        history: List<ChatMessage>,
        prompt: String,
        tools: JsonArray?,
        callback: ChatStreamCallback,
        onExecuteTool: suspend (name: String, args: JsonObject) -> JsonObject
    ): String = withContext(Dispatchers.IO) {
        if (tools == null || tools.size() == 0) {
            return@withContext streamFastChat(systemPrompt, history, prompt, callback)
        }

        var lastError: Exception? = null
        var anyKeyConfigured = false
        val now = System.currentTimeMillis()
        val turnState = TurnToolState()

        val groqKey = Secrets.getActiveGroqKey(context)
        if (groqKey.isNotBlank()) {
            anyKeyConfigured = true
            if (now >= groqCooldownUntilMs) {
                try {
                    Log.i(TAG, "⚡ Attempting Tier-0 Groq LPU with ${tools.size()} tools...")
                    return@withContext executeChatWithTools(
                        url = GROQ_URL,
                        apiKey = groqKey,
                        models = GROQ_MODELS,
                        extraHeaders = emptyMap(),
                        systemPrompt = systemPrompt,
                        history = history,
                        prompt = prompt,
                        tools = tools,
                        callback = callback,
                        turnState = turnState,
                        onExecuteTool = onExecuteTool
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(GROQ_URL, extractHttpCode(e))
                    Log.w(TAG, "Groq tools attempt failed (${e.message}), trying OpenRouter...")
                }
            }
        }

        val openRouterKey = Secrets.getActiveOpenRouterKey(context)
        if (openRouterKey.isNotBlank()) {
            anyKeyConfigured = true
            if (now >= openRouterCooldownUntilMs) {
                try {
                    Log.i(TAG, "⚡ Attempting Tier-1 OpenRouter with ${tools.size()} tools...")
                    return@withContext executeChatWithTools(
                        url = OPENROUTER_URL,
                        apiKey = openRouterKey,
                        models = OPENROUTER_MODELS,
                        extraHeaders = openRouterHeaders(),
                        systemPrompt = systemPrompt,
                        history = history,
                        prompt = prompt,
                        tools = tools,
                        callback = callback,
                        turnState = turnState,
                        onExecuteTool = onExecuteTool
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(OPENROUTER_URL, extractHttpCode(e))
                    Log.w(TAG, "OpenRouter tools attempt failed (${e.message})...")
                }
            }
        }

        val nvidiaKey = com.aura.assistant.config.ApiKeyManager.getNvidiaKey(context)
        if (nvidiaKey.isNotBlank()) {
            anyKeyConfigured = true
            if (now >= nvidiaCooldownUntilMs) {
                try {
                    Log.i(TAG, "⚡ Attempting Tier-2 NVIDIA NIM with ${tools.size()} tools...")
                    return@withContext executeChatWithTools(
                        url = NVIDIA_URL,
                        apiKey = nvidiaKey,
                        models = NVIDIA_MODELS,
                        extraHeaders = emptyMap(),
                        systemPrompt = systemPrompt,
                        history = history,
                        prompt = prompt,
                        tools = tools,
                        callback = callback,
                        turnState = turnState,
                        onExecuteTool = onExecuteTool
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(NVIDIA_URL, extractHttpCode(e))
                    Log.w(TAG, "NVIDIA NIM tools attempt failed (${e.message})...")
                }
            }
        }

        turnState.joinedSummary()?.takeIf { turnState.records.any { r -> r.status == "success" } }?.let { summary ->
            Log.w(TAG, "All fast tool providers failed after partial tool execution; returning verified summary directly.")
            callback.onToken(summary)
            callback.onComplete(summary)
            return@withContext summary
        }

        if (!anyKeyConfigured) {
            throw IllegalStateException("Neither OpenRouter nor Groq API keys are available")
        }
        throw (lastError ?: IllegalStateException("Fast LLM tool providers currently in cooldown"))
    }

    private fun buildMessagesArray(
        systemPrompt: String,
        history: List<ChatMessage>,
        prompt: String
    ): JsonArray {
        val messagesArray = JsonArray()
        if (systemPrompt.isNotBlank()) {
            messagesArray.add(JsonObject().apply {
                addProperty("role", "system")
                addProperty("content", systemPrompt)
            })
        }
        val candidates = history.filter { it.text.isNotBlank() }
        val recalledOlder = if (candidates.size > 8) candidates.dropLast(8).takeLast(5) else emptyList()
        val recentTail = candidates.takeLast(8)

        fun formatMsg(msg: ChatMessage): Pair<String, String> {
            val role = when (msg.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                MessageRole.TOOL -> "assistant"
            }
            val content = if (msg.role == MessageRole.TOOL) {
                val toolTag = if (!msg.toolName.isNullOrBlank()) "[Tool Result: ${msg.toolName}] " else "[Tool Result] "
                "$toolTag${msg.text.take(320)}"
            } else {
                msg.text.take(550)
            }
            return role to content
        }

        val olderPacked = mutableListOf<Pair<String, String>>()
        var olderBytes = 0
        for (msg in recalledOlder) {
            val pair = formatMsg(msg)
            val cost = pair.second.toByteArray().size + 32
            if (olderBytes + cost <= 1600) {
                olderPacked.add(pair)
                olderBytes += cost
            }
        }

        val recentPacked = mutableListOf<Pair<String, String>>()
        var recentBytes = 0
        val recentBudget = 5200 - olderBytes
        for (msg in recentTail.asReversed()) {
            val pair = formatMsg(msg)
            val cost = pair.second.toByteArray().size + 32
            if (recentBytes + cost > recentBudget && recentPacked.isNotEmpty()) break
            recentPacked.add(pair)
            recentBytes += cost
        }
        recentPacked.reverse()

        for ((role, content) in (olderPacked + recentPacked)) {
            messagesArray.add(JsonObject().apply {
                addProperty("role", role)
                addProperty("content", content)
            })
        }
        messagesArray.add(JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", prompt)
        })
        return messagesArray
    }

    internal suspend fun executeChatWithTools(
        url: String,
        apiKey: String,
        models: List<String>,
        extraHeaders: Map<String, String>,
        systemPrompt: String,
        history: List<ChatMessage>,
        prompt: String,
        tools: JsonArray,
        callback: ChatStreamCallback,
        turnState: TurnToolState = TurnToolState(),
        stepRunner: suspend (List<LocalStep>, suspend (LocalStep) -> JsonObject) -> List<Pair<LocalStep, JsonObject>> = { steps, exec ->
            com.aura.assistant.autonomy.LocalTasks.run(context, steps, exec)
        },
        onExecuteTool: suspend (name: String, args: JsonObject) -> JsonObject
    ): String = withContext(Dispatchers.IO) {
        val messagesArray = buildMessagesArray(systemPrompt, history, prompt)
        val isMultiStepPrompt = prompt.contains(
            Regex("\\b(aur|aut|then|uske baad|phir|fir|also|and|bhejo|send|share|kar ke|karke|krke)\\b", RegexOption.IGNORE_CASE)
        ) || prompt.contains(",") || prompt.contains(
            Regex("\\b(open|kholo|khol|launch|start|jao|chalo|chalao)\\b.*\\b(like|comment|dm|message|reply|follow|share|post|scroll|tap|click|search|type|play|reel|reels|subscribe|videos|sari|sabhi)\\b", RegexOption.IGNORE_CASE)
        )
        val isInteractiveAppPrompt = prompt.contains(
            Regex("\\b(instagram|insta|youtube|yt|facebook|fb|snapchat|snap|reel|reels|follow|subscribe|like|comment|dm|profile|share|universal|screen|tap|click|scroll|swipe|videos|sari|sabhi)\\b", RegexOption.IGNORE_CASE)
        )

        var lastException: Exception? = null
        var timeoutFailures = 0

        for (model in models) {
            if ("$url|$model" in unavailableModels) continue
            try {
                Log.i(TAG, "Requesting tool completion from model: $model at $url...")
                val activeMessages = messagesArray.deepCopy()
                val seededPriorTools = turnState.records.isNotEmpty()
                if (seededPriorTools) {
                    activeMessages.add(JsonObject().apply {
                        addProperty("role", "system")
                        addProperty("content", turnState.buildGroundingNote())
                    })
                }
                var step = 0
                val maxToolSteps = if (isMultiStepPrompt || isInteractiveAppPrompt) 12 else 4
                var executedToolCount = 0

                while (step < maxToolSteps) {
                    step++
                    val effort = currentEffortMode()
                    val root = JsonObject().apply {
                        addProperty("model", model)
                        add("messages", activeMessages)
                        add("tools", tools)
                        addProperty("tool_choice", "auto")
                        addProperty("stream", false)
                        addProperty("temperature", minOf(effort.temperature, 0.35))
                        addProperty("max_tokens", effort.maxTokens.coerceAtLeast(768))
                    }

                    val body = root.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .addHeader("Authorization", "Bearer $apiKey")
                        .addHeader("User-Agent", "ISHA-Assistant/2.1 (Android)")
                        .post(body)

                    for ((k, v) in extraHeaders) {
                        reqBuilder.addHeader(k, v)
                    }

                    val responseBody = httpClient.newCall(reqBuilder.build()).execute().use { response ->
                        if (!response.isSuccessful) {
                            val err = response.body?.string() ?: ""
                            Log.w(TAG, "Model $model returned HTTP ${response.code}: $err")
                            throw RuntimeException("HTTP ${response.code}: $err")
                        }
                        response.body?.string() ?: throw RuntimeException("Empty response body")
                    }
                    val parsed = JsonParser.parseString(responseBody).asJsonObject
                    val choices = parsed.getAsJsonArray("choices")
                    if (choices == null || choices.size() == 0) {
                        throw RuntimeException("No choices in model response")
                    }

                    val choice = choices[0].asJsonObject
                    val message = choice.getAsJsonObject("message")
                    val toolCalls = if (message.has("tool_calls") && !message.get("tool_calls").isJsonNull) {
                        message.getAsJsonArray("tool_calls")
                    } else null

                    // If model requested tool calls:
                    if (toolCalls != null && toolCalls.size() > 0) {
                        Log.i(TAG, "Model $model requested ${toolCalls.size()} tool call(s) at step $step")
                        activeMessages.add(message) // Add assistant turn with tool_calls

                        var needsFollowUpStep = false
                        val steps = toolCalls.map { element ->
                            val call = element.asJsonObject
                            val fn = call.getAsJsonObject("function")
                            LocalStep(fn.get("name").asString,
                                JsonParser.parseString(fn.get("arguments")?.asString ?: "{}").asJsonObject,
                                call.get("id").asString)
                        }
                        val results = stepRunner(steps) { command ->
                            executedToolCount++
                            turnState.lookup(command.name, command.arguments) ?: onExecuteTool(command.name, command.arguments).also { res ->
                                turnState.record(command.name, command.arguments, res)
                            }
                        }
                        for ((command, toolResult) in results) {
                            val toolName = command.name
                            val callId = command.id
                            if (toolName in setOf(
                                    "chat_on_whatsapp", "take_screenshot", "open_camera", "get_screen_context",
                                    "read_notifications", "instagram_navigate", "universal_app_control",
                                    "analyze_screen_vision", "find_and_tap", "screen_scroll", "read_screen_text"
                                ) ||
                                (toolName == "open_app" && (isMultiStepPrompt || isInteractiveAppPrompt))
                            ) {
                                needsFollowUpStep = true
                            }

                            val toolRespMsg = JsonObject().apply {
                                addProperty("role", "tool")
                                addProperty("tool_call_id", callId)
                                addProperty("name", toolName)
                                addProperty("content", toolResult.toString())
                            }
                            activeMessages.add(toolRespMsg)
                        }

                        val shouldContinueAfterSuccess = results.all { it.second.get("status")?.asString == "success" } &&
                            step < maxToolSteps &&
                            (needsFollowUpStep ||
                                (isMultiStepPrompt &&
                                    (results.none { it.first.name in COMPOSITE_WORKFLOW_TOOLS } ||
                                        hasIndependentFollowUpClause(prompt, turnState.records))))
                        if (shouldContinueAfterSuccess) {
                            // Continue loop so the model retains `tools` and can chain next step cleanly
                            continue
                        }

                        val blockingPrompt = results.asSequence()
                            .mapNotNull { (_, res) ->
                                val st = res.get("status")?.takeIf { it.isJsonPrimitive }?.asString?.lowercase()
                                val msg = res.get("message")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                                if (st in setOf("needs_clarification", "needs_confirmation", "cancelled", "denied") && !msg.isNullOrBlank()) msg else null
                            }
                            .firstOrNull()
                        if (blockingPrompt != null) {
                            Log.i(TAG, "Returning authoritative tool clarification/guard directly without LLM rewrite.")
                            callback.onToken(blockingPrompt)
                            callback.onComplete(blockingPrompt)
                            return@withContext blockingPrompt
                        }

                        // Stream final completion for sweet spoken Hindi response; fall back to direct tool summary if final stream hits rate/credit limits
                        return@withContext try {
                            streamFinalCompletion(
                                url = url,
                                apiKey = apiKey,
                                model = model,
                                extraHeaders = extraHeaders,
                                messages = activeMessages,
                                callback = callback
                            )
                        } catch (streamErr: Exception) {
                            val fallbackText = turnState.joinedSummary()
                            if (!fallbackText.isNullOrBlank()) {
                                Log.w(TAG, "Final stream failed after tool execution (${streamErr.message}), returning verified tool summary directly.")
                                callback.onToken(fallbackText)
                                callback.onComplete(fallbackText)
                                fallbackText
                            } else {
                                throw streamErr
                            }
                        }
                    } else {
                        // Model responded directly with conversation text (0 new tool calls this step)
                        val content = if (message.has("content") && !message.get("content").isJsonNull) {
                            message.get("content").asString
                        } else ""
                        if (content.isNotBlank()) {
                            val lowerContent = content.lowercase()
                            val hasPriorToolResults = turnState.records.any { it.status == "success" && it.summary.isNotBlank() }
                            val contradictsSuccess = hasPriorToolResults && Regex(
                                """\b(koi\s+bhi\s+.*\s+nahi\s+mil|no\s+video|not\s+found|nahi\s+mila|nahi\s+mili|empty|khali\s+hai|unable\s+to\s+find)\b""",
                                RegexOption.IGNORE_CASE
                            ).containsMatchIn(lowerContent)
                            if (contradictsSuccess) {
                                Log.w(TAG, "Model $model contradicted prior verified tool output ($content); returning verified summary.")
                                val safeText = turnState.joinedSummary()!!
                                callback.onToken(safeText)
                                callback.onComplete(safeText)
                                return@withContext safeText
                            }
                            if (executedToolCount == 0 && turnState.records.isEmpty()) {
                                val lowerPrompt = prompt.lowercase()
                                val isActionIntent = lowerPrompt.contains("bhej") || lowerPrompt.contains("send") || lowerPrompt.contains("share") ||
                                        lowerPrompt.contains("play") || lowerPrompt.contains("torch") || lowerPrompt.contains("type") ||
                                        lowerPrompt.contains("call") || lowerPrompt.contains("alarm") || lowerPrompt.contains("timer") ||
                                        lowerPrompt.contains("set") || lowerPrompt.contains("turn") || lowerPrompt.contains("karo")
                                val isFakeActionText = lowerContent.contains("kar rahi hoon") || lowerContent.contains("bhej rahi") ||
                                        lowerContent.contains("send kar rahi") || lowerContent.contains("fetch kar rahi") ||
                                        lowerContent.contains("maps.google.com/?q=23.") ||
                                        lowerContent.contains("bhej diya") || lowerContent.contains("send ho gaya") || lowerContent.contains("send kar diya") ||
                                        lowerContent.contains("type kar diya") || lowerContent.contains("likh diya") || lowerContent.contains("call mila di") ||
                                        lowerContent.contains("call kar di") || lowerContent.contains("laga diya") || lowerContent.contains("set kar diya") ||
                                        lowerContent.contains("on kar diya") || lowerContent.contains("off kar diya") || lowerContent.contains("kar diya hai") ||
                                        lowerContent.contains("kar diya boss") || lowerContent.contains("ho gaya boss")
                                if (isActionIntent && isFakeActionText) {
                                    Log.w(TAG, "Fast LLM hallucinated action without tool execution: $content")
                                    throw IllegalStateException("Fast LLM hallucinated action narrative without calling tool")
                                }
                            } else if (executedToolCount == 0 && seededPriorTools && isMultiStepPrompt && turnState.executedBySig.size < 2 && hasIndependentFollowUpClause(prompt, turnState.records)) {
                                Log.w(TAG, "Fallback model $model skipped remaining tool call on compound prompt after partial prior execution; failing over.")
                                throw IllegalStateException("Fallback model skipped remaining tool on compound prompt")
                            }

                            Log.i(TAG, "Model $model returned direct text (${content.length} chars, toolsExecuted=$executedToolCount, prior=${turnState.records.size})")
                            callback.onToken(content)
                            callback.onComplete(content)
                            return@withContext content
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Model $model tool execution error: ${e.message}")
                val fallbackSummary = turnState.joinedSummary()
                val singleCompositeSatisfied = turnState.records.any {
                    it.status == "success" && it.toolName in COMPOSITE_WORKFLOW_TOOLS
                } && !hasIndependentFollowUpClause(prompt, turnState.records)
                if (turnState.sideEffectExecuted && (!isMultiStepPrompt || singleCompositeSatisfied) && !fallbackSummary.isNullOrBlank()) {
                    Log.w(TAG, "Side-effecting single-step tool already succeeded before model/provider failure; returning verified summary directly.")
                    callback.onToken(fallbackSummary)
                    callback.onComplete(fallbackSummary)
                    return@withContext fallbackSummary
                }
                lastException = e
                val code = extractHttpCode(e)
                if (code == 404 || code == 410) {
                    unavailableModels.add("$url|$model")
                } else if (code == 401 ||
                    (code == 402 && (model.endsWith(":free") || model == "openrouter/free"))
                ) {
                    break
                } else if (isTimeoutFailure(e)) {
                    timeoutFailures++
                    if (timeoutFailures >= 1) break
                }
            }
        }

        throw (lastException ?: RuntimeException("All candidate models failed with tools at $url"))
    }

    private suspend fun streamFinalCompletion(
        url: String,
        apiKey: String,
        model: String,
        extraHeaders: Map<String, String>,
        messages: JsonArray,
        callback: ChatStreamCallback
    ): String = withContext(Dispatchers.IO) {
        val effort = currentEffortMode()
        val root = JsonObject().apply {
            addProperty("model", model)
            add("messages", messages)
            addProperty("stream", true)
            addProperty("temperature", effort.temperature)
            addProperty("max_tokens", effort.maxTokens.coerceAtLeast(1536))
        }

        val body = root.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val reqBuilder = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("User-Agent", "ISHA-Assistant/2.1 (Android)")
            .post(body)

        for ((k, v) in extraHeaders) {
            reqBuilder.addHeader(k, v)
        }

        val fullResponse = httpClient.newCall(reqBuilder.build()).execute().use { response ->
            consumeSseResponse(response, callback, "Final stream error ")
        }
        if (fullResponse.isNotBlank()) {
            callback.onComplete(fullResponse)
            return@withContext fullResponse
        }

        throw RuntimeException("Empty final completion response from model $model")
    }

    private fun consumeSseResponse(
        response: okhttp3.Response,
        callback: ChatStreamCallback,
        errorPrefix: String = ""
    ): String {
        if (!response.isSuccessful) {
            val err = response.body?.string() ?: ""
            throw RuntimeException("${errorPrefix}HTTP ${response.code}: $err")
        }
        val stream = response.body?.byteStream() ?: throw RuntimeException("Null response stream")
        val accumulator = StringBuilder()
        BufferedReader(InputStreamReader(stream)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val current = line ?: break
                if (current.startsWith("data: ")) {
                    val data = current.removePrefix("data: ").trim()
                    if (data == "[DONE]") break
                    try {
                        val json = JsonParser.parseString(data).asJsonObject
                        val choices = json.getAsJsonArray("choices")
                        if (choices != null && choices.size() > 0) {
                            val delta = choices[0].asJsonObject.getAsJsonObject("delta")
                            if (delta != null && delta.has("content") && !delta.get("content").isJsonNull) {
                                val token = delta.get("content").asString
                                accumulator.append(token)
                                callback.onToken(token)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }
        return accumulator.toString().trim()
    }

    private suspend fun executeChatStream(
        url: String,
        apiKey: String,
        models: List<String>,
        extraHeaders: Map<String, String>,
        systemPrompt: String,
        history: List<ChatMessage>,
        prompt: String,
        callback: ChatStreamCallback
    ): String = withContext(Dispatchers.IO) {
        val messagesArray = buildMessagesArray(systemPrompt, history, prompt)

        var lastException: Exception? = null
        var timeoutFailures = 0

        val effort = currentEffortMode()
        for (model in models) {
            if ("$url|$model" in unavailableModels) continue
            val root = JsonObject().apply {
                addProperty("model", model)
                add("messages", messagesArray)
                addProperty("stream", true)
                addProperty("temperature", effort.temperature)
                addProperty("max_tokens", effort.maxTokens)
            }

            val body = root.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("User-Agent", "ISHA-Assistant/2.1 (Android)")
                .post(body)

            for ((k, v) in extraHeaders) {
                reqBuilder.addHeader(k, v)
            }

            try {
                Log.i(TAG, "Streaming from model: $model at $url...")
                val fullResponse = httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    consumeSseResponse(response, callback)
                }
                if (fullResponse.isNotBlank()) {
                    Log.i(TAG, "Fast LLM completed successfully (${fullResponse.length} chars)")
                    callback.onComplete(fullResponse)
                    return@withContext fullResponse
                }
            } catch (e: Exception) {
                Log.w(TAG, "Fast LLM model $model error: ${e.message}")
                lastException = e
                val code = extractHttpCode(e)
                if (code == 404 || code == 410) {
                    unavailableModels.add("$url|$model")
                } else if (code == 401 ||
                    (code == 402 && (model.endsWith(":free") || model == "openrouter/free"))
                ) {
                    break
                } else if (isTimeoutFailure(e)) {
                    timeoutFailures++
                    if (timeoutFailures >= 1) break
                }
            }
        }

        throw (lastException ?: RuntimeException("All candidate models failed at $url"))
    }
}
