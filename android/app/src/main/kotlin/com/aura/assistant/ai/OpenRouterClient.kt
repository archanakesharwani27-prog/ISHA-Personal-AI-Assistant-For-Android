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
        private const val BILLING_COOLDOWN_MS = 10 * 60_000L
        private const val RATE_LIMIT_COOLDOWN_MS = 60_000L

        private val GROQ_MODELS = listOf(
            "llama-3.3-70b-versatile",
            "llama-3.1-8b-instant",
            "openai/gpt-oss-20b"
        )

        private val OPENROUTER_MODELS = listOf(
            "meta-llama/llama-3.3-70b-instruct",
            "meta-llama/llama-3.1-8b-instruct"
        )

        @Volatile internal var groqCooldownUntilMs: Long = 0L
        @Volatile internal var openRouterCooldownUntilMs: Long = 0L

        internal fun resetCooldownsForTest() {
            groqCooldownUntilMs = 0L
            openRouterCooldownUntilMs = 0L
        }
    }

    private val httpClient = customHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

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
        }
    }

    private fun extractHttpCode(e: Throwable?): Int? {
        val msg = e?.message ?: return null
        val match = Regex("HTTP\\s+(\\d{3})").find(msg) ?: return null
        return match.groupValues[1].toIntOrNull()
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

        if (!anyKeyConfigured) {
            throw IllegalStateException("Neither OpenRouter nor Groq API keys are available")
        }
        throw (lastError ?: IllegalStateException("Fast LLM providers currently in cooldown"))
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
                        onExecuteTool = onExecuteTool
                    )
                } catch (e: Exception) {
                    lastError = e
                    recordProviderFailure(OPENROUTER_URL, extractHttpCode(e))
                    Log.w(TAG, "OpenRouter tools attempt failed (${e.message})...")
                }
            }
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
        val recentHistory = history.takeLast(6)
        for (msg in recentHistory) {
            val role = when (msg.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                MessageRole.TOOL -> "assistant"
            }
            if (msg.text.isNotBlank()) {
                val formattedContent = if (msg.role == MessageRole.TOOL) {
                    val toolTag = if (!msg.toolName.isNullOrBlank()) "[Tool Result: ${msg.toolName}] " else "[Tool Result] "
                    "$toolTag${msg.text.take(400)}"
                } else {
                    msg.text.take(600)
                }
                messagesArray.add(JsonObject().apply {
                    addProperty("role", role)
                    addProperty("content", formattedContent)
                })
            }
        }
        messagesArray.add(JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", prompt)
        })
        return messagesArray
    }

    private suspend fun executeChatWithTools(
        url: String,
        apiKey: String,
        models: List<String>,
        extraHeaders: Map<String, String>,
        systemPrompt: String,
        history: List<ChatMessage>,
        prompt: String,
        tools: JsonArray,
        callback: ChatStreamCallback,
        onExecuteTool: suspend (name: String, args: JsonObject) -> JsonObject
    ): String = withContext(Dispatchers.IO) {
        val messagesArray = buildMessagesArray(systemPrompt, history, prompt)

        var lastException: Exception? = null

        for (model in models) {
            try {
                Log.i(TAG, "Requesting tool completion from model: $model at $url...")
                val activeMessages = messagesArray.deepCopy()
                var step = 0
                val maxToolSteps = 3
                var executedToolCount = 0
                val isMultiStepPrompt = prompt.contains(
                    Regex("\\b(aur|then|uske baad|phir|fir|also|and|bhejo|send|share|kar ke|karke|krke)\\b", RegexOption.IGNORE_CASE)
                ) || prompt.contains(",")

                while (step < maxToolSteps) {
                    step++
                    val root = JsonObject().apply {
                        addProperty("model", model)
                        add("messages", activeMessages)
                        add("tools", tools)
                        addProperty("tool_choice", "auto")
                        addProperty("stream", false)
                        addProperty("temperature", 0.3)
                        addProperty("max_tokens", 1024)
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
                        val results = LocalCommandPlan.run(steps) { command ->
                            executedToolCount++
                            onExecuteTool(command.name, command.arguments)
                        }
                        for ((command, toolResult) in results) {
                            val toolName = command.name
                            val callId = command.id
                            if (toolName in setOf("chat_on_whatsapp", "take_screenshot", "open_camera", "get_screen_context", "read_notifications")) {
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

                        if (results.all { it.second.get("status")?.asString == "success" } && step < maxToolSteps && (isMultiStepPrompt || needsFollowUpStep)) {
                            // Continue loop so the model retains `tools` and can chain next step cleanly
                            continue
                        }

                        // Stream final completion for sweet spoken Hindi response
                        return@withContext streamFinalCompletion(
                            url = url,
                            apiKey = apiKey,
                            model = model,
                            extraHeaders = extraHeaders,
                            messages = activeMessages,
                            callback = callback
                        )
                    } else {
                        // Model responded directly with conversation text (0 new tool calls this step)
                        val content = if (message.has("content") && !message.get("content").isJsonNull) {
                            message.get("content").asString
                        } else ""
                        if (content.isNotBlank()) {
                            if (executedToolCount == 0) {
                                val lowerContent = content.lowercase()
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
                            }

                            Log.i(TAG, "Model $model returned direct text (${content.length} chars, toolsExecuted=$executedToolCount)")
                            callback.onToken(content)
                            callback.onComplete(content)
                            return@withContext content
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Model $model tool execution error: ${e.message}")
                lastException = e
                val code = extractHttpCode(e)
                if (code == 401 || code == 402) {
                    break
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
        val root = JsonObject().apply {
            addProperty("model", model)
            add("messages", messages)
            addProperty("stream", true)
            addProperty("temperature", 0.4)
            addProperty("max_tokens", 2048)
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

        for (model in models) {
            val root = JsonObject().apply {
                addProperty("model", model)
                add("messages", messagesArray)
                addProperty("stream", true)
                addProperty("temperature", 0.5)
                addProperty("max_tokens", 2048)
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
                if (code == 401 || code == 402) {
                    break
                }
            }
        }

        throw (lastException ?: RuntimeException("All candidate models failed at $url"))
    }
}
