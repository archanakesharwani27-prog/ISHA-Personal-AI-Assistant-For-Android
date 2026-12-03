package com.aura.assistant.ai

import android.content.Context
import android.util.Log
import com.aura.assistant.config.ApiKeyManager
import com.aura.assistant.config.IshaGatewayConfig
import com.aura.assistant.config.Secrets
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Real-time web intelligence helper leveraging:
 * 1. User's Gemini API key with native `google_search` grounding (`GeminiChatService.CANDIDATE_MODELS`).
 * 2. Fallback extraction over live DuckDuckGo snippets using Groq / OpenRouter / NVIDIA NIM.
 */
object IshaSearchGroundingClient {

    private const val TAG = "IshaSearchGrounding"
    private const val GROQ_URL = "https://api.groq.com/openai/v1/chat/completions"
    private const val OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions"
    private const val NVIDIA_URL = "https://integrate.api.nvidia.com/v1/chat/completions"

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    @Volatile private var geminiGroundingCooldownUntilMs: Long = 0L
    @Volatile private var openRouterWebCooldownUntilMs: Long = 0L
    private val unavailableExtractorModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val genericTrackerDomains = setOf(
        "findandtrace.com", "tracephonenumbers.in", "indiatrace.com", "bharatiyamobile.com",
        "mobilenumbertracker.com", "trace.bharatiyamobile.com", "eyou.in", "phonevalidator.com"
    )

    data class GroundedCallerResult(
        val ownerName: String?,
        val category: String?,
        val locationOrCity: String?,
        val currentOperator: String?,
        val spamReported: Boolean,
        val evidenceSummary: String?,
        val sourceLabel: String
    )

    suspend fun lookupCallerViaGoogleSearch(
        context: Context,
        normalizedNumber: String,
        telecomHint: IndiaTelecomDirectory.TelecomPrefixInfo
    ): GroundedCallerResult? = withContext(Dispatchers.IO) {
        val localDigits = normalizedNumber.removePrefix("+91")
        val spacedDigits = if (localDigits.length == 10 && localDigits.all(Char::isDigit)) {
            "${localDigits.take(5)} ${localDigits.drop(5)}"
        } else localDigits

        val prompt = buildString {
            appendLine("Use Google Search to check public web pages, business directories (Justdial, IndiaMART, Google Maps, Sulekha), official helplines, social profiles, and public spam/scam reports for phone number: $normalizedNumber (also formatted as $localDigits or $spacedDigits).")
            telecomHint.allottedOperator?.let {
                appendLine("Telecom allocation hint: $it (${telecomHint.registeredCircle ?: telecomHint.numberType}).")
            }
            appendLine("CRITICAL RULES:")
            appendLine("- Report ONLY details that directly match this exact phone number on public search results.")
            appendLine("- If this number belongs to an organization, bank, helpline, government scheme, shop, doctor, or public individual, put that organization/scheme/owner title cleanly inside \"owner_name\" (do not leave owner_name null when the entity name is clear).")
            appendLine("- Do NOT invent, guess, or fabricate a private individual's name if no search result links this exact number to an owner or business.")
            appendLine("- Respond ONLY with a compact JSON object:")
            appendLine("""{"found":true/false,"owner_name":"exact name/business or null","category":"Business|Helpline|Government|Spam|Person|None","location":"city/address from web listing or null","verified_operator":"current ported carrier only if explicitly stated else null","spam_reported":true/false,"summary":"1 concise factual sentence with source site name if found"}""")
        }

        val grounded = callGeminiWithGoogleSearch(context, prompt)
        if (grounded != null) {
            parseGroundedCallerJson(grounded.first, grounded.second)?.let { return@withContext it }
        }

        // Tier-2 Live Web Search using user's OpenRouter API key with web plugin
        val openRouterGrounded = callOpenRouterWebSearch(context, prompt)
        if (!openRouterGrounded.isNullOrBlank()) {
            parseGroundedCallerJson(openRouterGrounded, "OpenRouter Web Search")?.let { return@withContext it }
        }

        // Tier-3 Fallback: Live DuckDuckGo search snippets summarized by Groq / OpenRouter / NVIDIA NIM
        val snippets = collectWebSnippetsForNumber(normalizedNumber, localDigits)
        if (snippets.isNotEmpty()) {
            val snippetText = snippets.take(5).joinToString("\n")
            val extractPrompt = buildString {
                appendLine("Analyze ONLY the live web search snippets below for phone number $normalizedNumber ($localDigits).")
                appendLine("Do NOT guess any name not explicitly backed by the exact number in these snippets.")
                appendLine("Return ONLY valid JSON: {\"found\":true/false,\"owner_name\":\"... or null\",\"category\":\"Business|Helpline|Spam|Person|None\",\"location\":\"... or null\",\"verified_operator\":null,\"spam_reported\":true/false,\"summary\":\"short verified fact\"}")
                appendLine()
                appendLine(snippetText)
            }
            val llmJson = callOpenAiCompatibleExtractor(context, extractPrompt)
            if (!llmJson.isNullOrBlank()) {
                parseGroundedCallerJson(llmJson, "Web + AI Search")?.let { return@withContext it }
            }
            extractDeterministicClue(snippets, localDigits)?.let { return@withContext it }
        }
        null
    }

    suspend fun lookupWeatherViaGoogleSearch(context: Context, locationQuery: String): String? = withContext(Dispatchers.IO) {
        val target = locationQuery.trim().ifBlank { "current location in India" }
        val prompt = "Use Google Search to give the exact current live weather in $target right now: temperature in Celsius, feels-like, sky condition, humidity %, wind speed, and rain chance today in concise plain Hinglish/English bullets (3 lines max)."
        val grounded = callGeminiWithGoogleSearch(context, prompt)
        grounded?.first?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun callGeminiWithGoogleSearch(context: Context, userPrompt: String): Pair<String, String>? {
        if (System.currentTimeMillis() < geminiGroundingCooldownUntilMs) return null
        val apiKey = Secrets.getActiveGeminiKey(context).trim()
        val base = IshaGatewayConfig.getGatewayBaseUrl(context)
        val useGateway = IshaGatewayConfig.isGatewayEnabled(context) &&
            !base.contains("isha-gateway.anshkesharwani0807.workers.dev")
        if (apiKey.isBlank() && !useGateway) return null

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", userPrompt) })
                    })
                })
            })
            add("tools", JsonArray().apply {
                add(JsonObject().apply { add("google_search", JsonObject()) })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.1)
                addProperty("maxOutputTokens", 450)
            })
        }.toString()

        var rateLimitHits = 0
        // Strictly read the frozen GeminiChatService.CANDIDATE_MODELS list without modifying it.
        for (model in GeminiChatService.CANDIDATE_MODELS) {
            val (url, headers) = if (useGateway || apiKey.isBlank()) {
                "$base/v1beta/models/$model:generateContent" to mapOf("X-Isha-App-Token" to IshaGatewayConfig.getAppSecret(context))
            } else {
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey" to emptyMap()
            }
            val reqBuilder = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            for ((k, v) in headers) reqBuilder.addHeader(k, v)

            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Gemini grounding $model HTTP ${resp.code}")
                        if (resp.code == 429) rateLimitHits++
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    val root = JsonParser.parseString(body).asJsonObject
                    val candidate = root.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject ?: return@use
                    val parts = candidate.getAsJsonObject("content")?.getAsJsonArray("parts") ?: return@use
                    val text = buildString {
                        for (p in parts) {
                            if (p.isJsonObject) {
                                p.asJsonObject.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let(::append)
                            }
                        }
                    }.trim()
                    if (text.isBlank()) return@use

                    val sources = candidate.getAsJsonObject("groundingMetadata")
                        ?.getAsJsonArray("groundingChunks")
                        ?.mapNotNull { chunk ->
                            chunk.takeIf { it.isJsonObject }?.asJsonObject
                                ?.getAsJsonObject("web")
                                ?.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                        }
                        ?.distinct()
                        ?.take(2)
                        .orEmpty()
                    val sourceLabel = if (sources.isNotEmpty()) {
                        "Google Search (${sources.joinToString(", ")})"
                    } else {
                        "Google Search Grounding"
                    }
                    return text to sourceLabel
                }
            } catch (e: Exception) {
                Log.w(TAG, "Gemini grounding error on $model: ${e.message}")
            }
        }
        if (rateLimitHits >= GeminiChatService.CANDIDATE_MODELS.size) {
            geminiGroundingCooldownUntilMs = System.currentTimeMillis() + 60_000L
        }
        return null
    }

    private fun callOpenRouterWebSearch(context: Context, prompt: String): String? {
        if (System.currentTimeMillis() < openRouterWebCooldownUntilMs) return null
        val openRouterKey = Secrets.getActiveOpenRouterKey(context).trim()
        if (openRouterKey.isBlank()) return null
        return try {
            val payload = JsonObject().apply {
                addProperty("model", "openrouter/free")
                addProperty("temperature", 0.0)
                addProperty("max_tokens", 320)
                add("plugins", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("id", "web")
                        addProperty("max_results", 3)
                    })
                })
                add("messages", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", prompt)
                    })
                })
            }.toString()
            val req = Request.Builder()
                .url(OPENROUTER_URL)
                .header("Authorization", "Bearer $openRouterKey")
                .header("HTTP-Referer", "https://github.com/archanakesharwani27-prog/ISHA-Personal-AI-Assistant-For-Android")
                .header("X-Title", "ISHA AI Assistant")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "OpenRouter web plugin HTTP ${resp.code}")
                    if (resp.code == 402 || resp.code == 401) {
                        openRouterWebCooldownUntilMs = System.currentTimeMillis() + 10 * 60_000L
                    }
                    return@use null
                }
                val body = resp.body?.string().orEmpty()
                val json = JsonParser.parseString(body).asJsonObject
                val content = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                    ?.getAsJsonObject("message")?.get("content")
                    ?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString?.trim()
                if (content.isNullOrBlank()) {
                    openRouterWebCooldownUntilMs = System.currentTimeMillis() + 10 * 60_000L
                    return@use null
                }
                content
            }
        } catch (e: Exception) {
            Log.w(TAG, "OpenRouter web search error: ${e.message}")
            openRouterWebCooldownUntilMs = System.currentTimeMillis() + 10 * 60_000L
            null
        }
    }

    private data class SnippetHit(val source: String, val title: String, val summary: String)

    private fun collectWebSnippetsForNumber(normalizedNumber: String, localDigits: String): List<SnippetHit> {
        val hits = mutableListOf<SnippetHit>()
        val queries = listOf(localDigits, normalizedNumber)
        val suffix6 = localDigits.takeLast(6)
        for (query in queries) {
            val data = IshaToolRegistry.performDirectWebSearch(query)
            val arr = data.getAsJsonArray("results") ?: continue
            for (el in arr) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val title = obj.get("title")?.asString.orEmpty()
                val sum = obj.get("summary")?.asString.orEmpty()
                val src = obj.get("source")?.asString.orEmpty()
                if (src.lowercase() in genericTrackerDomains) continue
                val digitsInText = "${title} ${sum}".filter(Char::isDigit)
                if (sum.contains(suffix6) || title.contains(suffix6) || digitsInText.contains(suffix6)) {
                    hits.add(SnippetHit(src, title, sum))
                }
            }
            if (hits.isNotEmpty()) break
        }
        return hits
    }

    private fun extractDeterministicClue(hits: List<SnippetHit>, localDigits: String): GroundedCallerResult? {
        val exactHits = hits.filter { hit ->
            val combined = "${hit.title} ${hit.summary}"
            combined.contains(localDigits) || combined.filter(Char::isDigit).contains(localDigits)
        }
        val first = exactHits.firstOrNull() ?: return null
        val joined = "${first.title} ${first.summary}".lowercase()
        if (Regex("""\b(trace|track|locator|location finder|series info|operator details)\b""").containsMatchIn(joined) &&
            !joined.contains("spam") && !joined.contains("scam") && !joined.contains("fraud")
        ) {
            return null
        }
        val isSpam = joined.contains("spam") || joined.contains("scam") || joined.contains("fraud") || joined.contains("telemarketer")
        val cleanSummary = "${first.title}: ${first.summary}".take(180).trim()
        return GroundedCallerResult(
            ownerName = null,
            category = if (isSpam) "Spam" else "Public Listing",
            locationOrCity = null,
            currentOperator = null,
            spamReported = isSpam,
            evidenceSummary = cleanSummary,
            sourceLabel = "Public Web Clue (${first.source.ifBlank { "Web" }})"
        )
    }

    private fun callOpenAiCompatibleExtractor(context: Context, prompt: String): String? {
        val providers = buildList {
            val groq = Secrets.getActiveGroqKey(context)
            if (groq.isNotBlank()) {
                add(Triple(GROQ_URL, "openai/gpt-oss-20b", groq))
                add(Triple(GROQ_URL, "openai/gpt-oss-120b", groq))
            }
            val openRouter = Secrets.getActiveOpenRouterKey(context)
            if (openRouter.isNotBlank()) {
                add(Triple(OPENROUTER_URL, "nvidia/nemotron-3.5-lightning:free", openRouter))
                add(Triple(OPENROUTER_URL, "google/gemma-4-31b-it:free", openRouter))
                add(Triple(OPENROUTER_URL, "nvidia/nemotron-3.5-super-vl:free", openRouter))
                add(Triple(OPENROUTER_URL, "openrouter/free", openRouter))
            }
            val nvidia = ApiKeyManager.getNvidiaKey(context)
            if (nvidia.isNotBlank()) {
                add(Triple(NVIDIA_URL, "nvidia/nemotron-3.5-bolt-e4b", nvidia))
                add(Triple(NVIDIA_URL, "nvidia/nemotron-3.5-lightning-30b-a3b", nvidia))
                add(Triple(NVIDIA_URL, "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning", nvidia))
            }
        }
        for ((url, model, key) in providers) {
            if ("$url|$model" in unavailableExtractorModels) continue
            try {
                val payload = JsonObject().apply {
                    addProperty("model", model)
                    addProperty("temperature", 0.0)
                    addProperty("max_tokens", 280)
                    add("messages", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("role", "user")
                            addProperty("content", prompt)
                        })
                    })
                }.toString()
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $key")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (url == OPENROUTER_URL) {
                    reqBuilder.header("HTTP-Referer", "https://github.com/archanakesharwani27-prog/ISHA-Personal-AI-Assistant-For-Android")
                    reqBuilder.header("X-Title", "ISHA AI Assistant")
                }
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Extractor $model HTTP ${resp.code}")
                        if (resp.code == 404 || resp.code == 410) unavailableExtractorModels.add("$url|$model")
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    val json = JsonParser.parseString(body).asJsonObject
                    val text = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                        ?.getAsJsonObject("message")?.get("content")?.asString?.trim()
                    if (!text.isNullOrBlank()) return text
                }
            } catch (e: Exception) {
                Log.w(TAG, "Extractor fallback error ($model at $url): ${e.message}")
            }
        }
        return null
    }

    internal fun parseGroundedCallerJson(rawText: String, defaultSource: String): GroundedCallerResult? {
        val cleaned = rawText
            .replace(Regex("```json\\s*", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val obj = JsonParser.parseString(cleaned.substring(start, end + 1)).asJsonObject
            fun str(key: String): String? = obj.get(key)
                ?.takeIf { it.isJsonPrimitive && !it.isJsonNull }
                ?.asString?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) && !it.equals("none", ignoreCase = true) }

            val found = obj.get("found")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val owner = str("owner_name")?.takeIf(IshaCallerVault::isValidCallerName)
            val category = str("category")
            val location = str("location")
            val verifiedOp = str("verified_operator")
            val spam = obj.get("spam_reported")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val summary = str("summary")

            if (!found && owner == null && !spam) return null
            if (owner == null && !spam && summary.isNullOrBlank()) return null

            GroundedCallerResult(
                ownerName = owner,
                category = category,
                locationOrCity = location,
                currentOperator = verifiedOp,
                spamReported = spam,
                evidenceSummary = summary,
                sourceLabel = defaultSource
            )
        } catch (_: Exception) {
            null
        }
    }
}
