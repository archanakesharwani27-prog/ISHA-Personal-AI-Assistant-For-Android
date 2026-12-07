package com.aura.assistant.plugins

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class McpConnectionStatus(val label: String) {
    READY("Connected"),
    SYNCING("Syncing"),
    ERROR("Connection Error"),
    DISABLED("Disabled")
}

data class McpServerConfig(
    val id: String,
    val name: String,
    val url: String,
    val bearerToken: String = "",
    val enabled: Boolean = true,
    val addedAtMs: Long = System.currentTimeMillis()
)

data class McpToolDescriptor(
    val serverId: String,
    val serverName: String,
    val remoteName: String,
    val exposedToolName: String,
    val description: String,
    val inputSchemaJson: String = "{}"
)

data class McpServerRuntimeState(
    val config: McpServerConfig,
    val status: McpConnectionStatus,
    val tools: List<McpToolDescriptor> = emptyList(),
    val lastSyncMs: Long = 0L,
    val lastError: String = ""
)

/**
 * Native Android MCP (Model Context Protocol) JSON-RPC 2.0 Client.
 * Supports Streamable HTTP (`application/json` & `text/event-stream` SSE), optional Bearer Auth,
 * `Mcp-Session-Id` propagation, dynamic tool discovery (`tools/list`), Gemini schema normalization,
 * and remote tool execution (`tools/call`).
 */
object McpClientManager {

    private const val TAG = "McpClientManager"
    private const val PREFS_NAME = "isha_mcp_servers"
    private const val KEY_SERVERS_JSON = "servers_json"
    private const val KEY_TOOLS_JSON = "tools_json"
    private const val KEY_SYNC_META_JSON = "sync_meta_json"
    private const val MCP_PLUGIN_PREFIX = "mcp_"

    private val gson = Gson()
    private val lock = Any()
    private val nextRpcId = AtomicInteger(100)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val _serverStates = MutableStateFlow<List<McpServerRuntimeState>>(emptyList())
    val serverStates: StateFlow<List<McpServerRuntimeState>> = _serverStates.asStateFlow()

    @Volatile
    private var cachedToolsByExposedName: Map<String, McpToolDescriptor> = emptyMap()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun pluginIdForServer(serverId: String): String = "$MCP_PLUGIN_PREFIX$serverId"

    fun serverIdFromPluginId(pluginId: String): String? =
        if (pluginId.startsWith(MCP_PLUGIN_PREFIX)) pluginId.removePrefix(MCP_PLUGIN_PREFIX) else null

    fun isMcpTool(toolName: String): Boolean = toolName.startsWith(MCP_PLUGIN_PREFIX)

    fun sanitizeSlug(raw: String, maxLen: Int = 24): String {
        val cleaned = raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
            .ifBlank { "item" }
        return cleaned.take(maxLen).trimEnd('_').ifBlank { "item" }
    }

    fun buildExposedToolName(serverId: String, remoteToolName: String): String {
        val sSlug = sanitizeSlug(serverId, 16)
        val tSlug = sanitizeSlug(remoteToolName, 40)
        return "mcp_${sSlug}_$tSlug".take(64).trimEnd('_')
    }

    fun redactBearerToken(token: String): String {
        val t = token.trim()
        return when {
            t.isBlank() -> "None"
            t.length <= 6 -> "••••"
            else -> "••••${t.takeLast(4)}"
        }
    }

    /**
     * Parses both standard JSON-RPC responses and `text/event-stream` SSE `data: {...}` frames.
     */
    fun parseJsonRpcPayload(rawBody: String, contentType: String? = null): JsonObject? {
        val trimmed = rawBody.trim()
        if (trimmed.isBlank()) return null

        val looksLikeSse = contentType?.contains("event-stream", ignoreCase = true) == true ||
            trimmed.startsWith("event:") ||
            trimmed.startsWith("data:")

        if (!looksLikeSse) {
            return runCatching {
                val parsed = JsonParser.parseString(trimmed)
                when {
                    parsed.isJsonObject -> parsed.asJsonObject
                    parsed.isJsonArray && parsed.asJsonArray.size() > 0 ->
                        parsed.asJsonArray.lastOrNull { it.isJsonObject }?.asJsonObject
                    else -> null
                }
            }.getOrNull()
        }

        var lastValid: JsonObject? = null
        for (line in trimmed.lineSequence()) {
            val l = line.trim()
            if (!l.startsWith("data:")) continue
            val payload = l.removePrefix("data:").trim()
            if (payload.isBlank() || payload == "[DONE]") continue
            runCatching {
                val elem = JsonParser.parseString(payload)
                if (elem.isJsonObject) {
                    val obj = elem.asJsonObject
                    if (obj.has("result") || obj.has("error") || lastValid == null) {
                        lastValid = obj
                    }
                }
            }
        }
        return lastValid
    }

    /**
     * Converts an MCP JSON Schema object into Gemini's strict `function_declarations.parameters` format.
     */
    fun sanitizeSchemaForGemini(inputSchema: JsonObject?): JsonObject {
        val out = JsonObject().apply { addProperty("type", "OBJECT") }
        val outProps = JsonObject()
        val reqOut = JsonArray()

        val rawProps = inputSchema?.get("properties")?.takeIf { it.isJsonObject }?.asJsonObject
        if (rawProps != null) {
            for (key in rawProps.keySet()) {
                val propElem = rawProps.get(key)
                if (!propElem.isJsonObject) continue
                outProps.add(key, sanitizePropertySchema(propElem.asJsonObject, depth = 0))
            }
        }
        out.add("properties", outProps)

        val rawRequired = inputSchema?.get("required")?.takeIf { it.isJsonArray }?.asJsonArray
        if (rawRequired != null) {
            for (req in rawRequired) {
                if (req.isJsonPrimitive && outProps.has(req.asString)) {
                    reqOut.add(req.asString)
                }
            }
        }
        out.add("required", reqOut)
        return out
    }

    private fun sanitizePropertySchema(prop: JsonObject, depth: Int): JsonObject {
        val out = JsonObject()
        val rawType = extractSchemaType(prop)
        val geminiType = when (rawType) {
            "integer" -> "INTEGER"
            "number" -> "NUMBER"
            "boolean" -> "BOOLEAN"
            "array" -> "ARRAY"
            "object" -> "OBJECT"
            else -> "STRING"
        }
        out.addProperty("type", geminiType)
        prop.get("description")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }?.let {
            out.addProperty("description", it.take(240))
        }
        if (geminiType == "ARRAY" && depth < 2) {
            val itemsObj = prop.get("items")?.takeIf { it.isJsonObject }?.asJsonObject
            if (itemsObj != null) {
                out.add("items", sanitizePropertySchema(itemsObj, depth + 1))
            } else {
                out.add("items", JsonObject().apply { addProperty("type", "STRING") })
            }
        } else if (geminiType == "OBJECT" && depth < 2) {
            val nested = prop.get("properties")?.takeIf { it.isJsonObject }?.asJsonObject
            if (nested != null) {
                val nestedOut = JsonObject()
                for (k in nested.keySet()) {
                    val v = nested.get(k)
                    if (v.isJsonObject) nestedOut.add(k, sanitizePropertySchema(v.asJsonObject, depth + 1))
                }
                out.add("properties", nestedOut)
            }
        }
        return out
    }

    private fun extractSchemaType(prop: JsonObject): String {
        val tElem: JsonElement = prop.get("type") ?: return "string"
        return when {
            tElem.isJsonPrimitive -> tElem.asString.lowercase(Locale.ROOT)
            tElem.isJsonArray -> tElem.asJsonArray
                .firstOrNull { it.isJsonPrimitive && it.asString != "null" }
                ?.asString?.lowercase(Locale.ROOT) ?: "string"
            else -> "string"
        }
    }

    fun toGeminiFunctionDeclaration(tool: McpToolDescriptor): JsonObject {
        val parsedSchema = runCatching {
            JsonParser.parseString(tool.inputSchemaJson).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()
        val desc = buildString {
            append("[MCP: ${tool.serverName}] ")
            append(tool.description.ifBlank { "Remote tool ${tool.remoteName}" })
        }.take(512)
        return JsonObject().apply {
            addProperty("name", tool.exposedToolName)
            addProperty("description", desc)
            add("parameters", sanitizeSchemaForGemini(parsedSchema))
        }
    }

    fun extractToolCallOutput(rpcResponse: JsonObject): Triple<Boolean, Boolean, String> {
        val err = rpcResponse.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        if (err != null) {
            val code = err.get("code")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val msg = err.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "MCP error"
            return Triple(false, false, if (code.isNotBlank()) "MCP error $code: $msg" else msg)
        }
        val res = rpcResponse.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return Triple(false, false, "MCP server returned empty result")

        val isError = res.get("isError")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        val texts = mutableListOf<String>()
        val contentArr = res.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
        if (contentArr != null) {
            for (item in contentArr) {
                if (!item.isJsonObject) continue
                val obj = item.asJsonObject
                val text = obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                if (!text.isNullOrBlank()) {
                    texts += text.trim()
                } else if (obj.has("resource")) {
                    texts += obj.get("resource").toString().take(500)
                }
            }
        }
        if (texts.isEmpty() && res.has("structuredContent")) {
            texts += res.get("structuredContent").toString().take(1000)
        }
        val combined = texts.joinToString("\n").ifBlank { res.toString().take(800) }
        return Triple(!isError, !isError, combined)
    }

    fun getStates(context: Context): List<McpServerRuntimeState> {
        synchronized(lock) {
            val servers = loadServersLocked(context)
            val allTools = loadToolsLocked(context)
            val meta = loadSyncMetaLocked(context)
            refreshToolCache(allTools)
            val states = servers.map { cfg ->
                val serverTools = allTools.filter { it.serverId == cfg.id }
                val m = meta[cfg.id]
                val status = when {
                    !cfg.enabled -> McpConnectionStatus.DISABLED
                    m?.lastError?.isNotBlank() == true -> McpConnectionStatus.ERROR
                    else -> McpConnectionStatus.READY
                }
                McpServerRuntimeState(
                    config = cfg,
                    status = status,
                    tools = serverTools,
                    lastSyncMs = m?.lastSyncMs ?: 0L,
                    lastError = m?.lastError.orEmpty()
                )
            }
            _serverStates.value = states
            return states
        }
    }

    fun getDynamicPluginSpecs(context: Context): List<IshaPluginSpec> {
        return getStates(context).map { state ->
            val cfg = state.config
            val toolCount = state.tools.size
            IshaPluginSpec(
                id = pluginIdForServer(cfg.id),
                name = "MCP: ${cfg.name}",
                category = "MCP Connector",
                subtitle = "$toolCount remote tools • ${redactUrlHost(cfg.url)}",
                description = "External Model Context Protocol server providing $toolCount dynamic tools (${state.status.label}).",
                iconKey = "mcp",
                supportedLayers = listOf(ControlLayer.OFFICIAL_APP_API),
                preferredLayer = ControlLayer.OFFICIAL_APP_API,
                officialApiNote = if (state.lastError.isNotBlank()) state.lastError else "$toolCount MCP tools synced",
                toolNames = state.tools.map { it.exposedToolName }.toSet(),
                defaultEnabled = cfg.enabled
            )
        }
    }

    fun getEnabledToolDescriptors(context: Context): List<McpToolDescriptor> {
        val states = getStates(context)
        val out = mutableListOf<McpToolDescriptor>()
        for (st in states) {
            if (!st.config.enabled) continue
            val pluginEnabled = IshaPluginManager.isPluginEnabled(context, pluginIdForServer(st.config.id))
            if (!pluginEnabled) continue
            out.addAll(st.tools)
        }
        return out
    }

    fun getToolDescriptor(context: Context? = null, exposedToolName: String): McpToolDescriptor? {
        cachedToolsByExposedName[exposedToolName]?.let { return it }
        if (context != null) {
            getStates(context)
            return cachedToolsByExposedName[exposedToolName]
        }
        return null
    }

    fun matchToolsForPrompt(context: Context?, prompt: String, includeAllOnGenericMention: Boolean = true): Set<String> {
        if (context == null) return emptySet()
        val enabledTools = getEnabledToolDescriptors(context)
        if (enabledTools.isEmpty()) return emptySet()

        val clean = prompt.trim().lowercase(Locale.ROOT)
        if (clean.length < 3 || clean in TRIVIAL_GREETINGS) return emptySet()

        val words = clean.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
        val matched = linkedSetOf<String>()

        for (tool in enabledTools) {
            val haystack = "${tool.serverName} ${tool.remoteName.replace('_', ' ')} ${tool.description}".lowercase(Locale.ROOT)
            if (words.any { w -> haystack.contains(w) }) {
                matched += tool.exposedToolName
            }
        }

        if (includeAllOnGenericMention && (clean.contains("mcp") || clean.contains("connector") || clean.contains("server tool"))) {
            enabledTools.take(15).forEach { matched += it.exposedToolName }
        }
        return matched
    }

    fun setServerEnabled(context: Context, serverId: String, enabled: Boolean) {
        synchronized(lock) {
            val servers = loadServersLocked(context).toMutableList()
            val idx = servers.indexOfFirst { it.id == serverId }
            if (idx >= 0) {
                servers[idx] = servers[idx].copy(enabled = enabled)
                saveServersLocked(context, servers)
            }
        }
        getStates(context)
        IshaPluginManager.refreshSnapshots(context)
    }

    fun removeServer(context: Context, serverId: String) {
        synchronized(lock) {
            val servers = loadServersLocked(context).filterNot { it.id == serverId }
            val tools = loadToolsLocked(context).filterNot { it.serverId == serverId }
            val meta = loadSyncMetaLocked(context).toMutableMap().apply { remove(serverId) }
            saveServersLocked(context, servers)
            saveToolsLocked(context, tools)
            saveSyncMetaLocked(context, meta)
        }
        getStates(context)
        IshaPluginManager.refreshSnapshots(context)
    }

    suspend fun addOrUpdateServerAndSync(
        context: Context,
        name: String,
        url: String,
        bearerToken: String = "",
        serverId: String? = null
    ): Result<McpServerRuntimeState> {
        val cleanName = name.trim()
        val cleanUrl = url.trim().removeSuffix("/")
        if (cleanName.isBlank()) {
            return Result.failure(IllegalArgumentException("MCP server naam khali nahi ho sakta Boss."))
        }
        val parsedUri = runCatching { java.net.URI(cleanUrl) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = parsedUri?.host?.lowercase(Locale.ROOT).orEmpty()
        val isLoopback = host in setOf("localhost", "127.0.0.1", "10.0.2.2", "::1", "[::1]")
        if (scheme != "https" && !(scheme == "http" && isLoopback)) {
            return Result.failure(IllegalArgumentException("Security: remote MCP server ke liye sirf https:// (ya local localhost/127.0.0.1) URL allowed hai Boss."))
        }

        val resolvedId = serverId?.takeIf { it.isNotBlank() } ?: run {
            val base = sanitizeSlug(cleanName, 12)
            "${base}_${(System.currentTimeMillis() % 10000L)}"
        }

        val cfg = McpServerConfig(
            id = resolvedId,
            name = cleanName,
            url = cleanUrl,
            bearerToken = bearerToken.trim(),
            enabled = true
        )
        synchronized(lock) {
            val servers = loadServersLocked(context).toMutableList()
            servers.removeAll { it.id == resolvedId }
            servers.add(0, cfg)
            saveServersLocked(context, servers)
        }
        IshaPluginManager.setPluginEnabled(context, pluginIdForServer(resolvedId), true)
        return syncServer(context, resolvedId)
    }

    suspend fun syncServer(context: Context, serverId: String): Result<McpServerRuntimeState> = withContext(Dispatchers.IO) {
        val cfg = synchronized(lock) { loadServersLocked(context).firstOrNull { it.id == serverId } }
            ?: return@withContext Result.failure(IllegalStateException("MCP server '$serverId' nahi mila."))

        return@withContext try {
            // 1. JSON-RPC initialize
            val initParams = JsonObject().apply {
                addProperty("protocolVersion", "2024-11-05")
                add("capabilities", JsonObject())
                add("clientInfo", JsonObject().apply {
                    addProperty("name", "ISHA-Android")
                    addProperty("version", "2.1")
                })
            }
            val (initResp, sessionId) = sendJsonRpc(cfg, "initialize", initParams, sessionId = null)
            val initErr = initResp.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            if (initErr != null) {
                throw IllegalStateException(initErr.get("message")?.asString ?: "MCP initialize failed")
            }

            // Best-effort initialized notification
            runCatching {
                sendNotification(cfg, "notifications/initialized", sessionId)
            }

            // 2. tools/list
            val (listResp, _) = sendJsonRpc(cfg, "tools/list", JsonObject(), sessionId = sessionId)
            val listErr = listResp.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            if (listErr != null) {
                throw IllegalStateException(listErr.get("message")?.asString ?: "MCP tools/list failed")
            }
            val rawTools = listResp.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

            val parsedTools = mutableListOf<McpToolDescriptor>()
            val seenNames = HashSet<String>()
            for (elem in rawTools) {
                if (!elem.isJsonObject) continue
                val obj = elem.asJsonObject
                val remoteName = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                if (remoteName.isBlank()) continue
                var exposed = buildExposedToolName(cfg.id, remoteName)
                if (!seenNames.add(exposed)) {
                    exposed = "${exposed.take(58)}_${seenNames.size}"
                    seenNames.add(exposed)
                }
                val desc = obj.get("description")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val schemaJson = obj.get("inputSchema")?.takeIf { it.isJsonObject }?.toString() ?: "{}"
                parsedTools += McpToolDescriptor(
                    serverId = cfg.id,
                    serverName = cfg.name,
                    remoteName = remoteName,
                    exposedToolName = exposed,
                    description = desc,
                    inputSchemaJson = schemaJson
                )
            }

            synchronized(lock) {
                val otherTools = loadToolsLocked(context).filterNot { it.serverId == cfg.id }
                saveToolsLocked(context, otherTools + parsedTools)
                val meta = loadSyncMetaLocked(context).toMutableMap()
                meta[cfg.id] = SyncMeta(lastSyncMs = System.currentTimeMillis(), lastError = "")
                saveSyncMetaLocked(context, meta)
            }

            val states = getStates(context)
            IshaPluginManager.refreshSnapshots(context)
            val current = states.first { it.config.id == cfg.id }
            Result.success(current)
        } catch (e: Exception) {
            val errMsg = e.message?.take(180) ?: "MCP sync failed"
            Log.w(TAG, "MCP syncServer(${cfg.id}) error: $errMsg")
            synchronized(lock) {
                val meta = loadSyncMetaLocked(context).toMutableMap()
                meta[cfg.id] = SyncMeta(lastSyncMs = System.currentTimeMillis(), lastError = errMsg)
                saveSyncMetaLocked(context, meta)
            }
            getStates(context)
            IshaPluginManager.refreshSnapshots(context)
            Result.failure(e)
        }
    }

    suspend fun executeMcpTool(
        context: Context,
        exposedToolName: String,
        args: JsonObject,
        resultOut: JsonObject
    ) = withContext(Dispatchers.IO) {
        val tool = getToolDescriptor(context, exposedToolName)
        if (tool == null) {
            resultOut.addProperty("status", "error")
            resultOut.addProperty("verified", false)
            resultOut.addProperty("message", "MCP tool '$exposedToolName' synced list mein nahi mila.")
            return@withContext
        }
        val cfg = synchronized(lock) { loadServersLocked(context).firstOrNull { it.id == tool.serverId } }
        if (cfg == null || !cfg.enabled) {
            resultOut.addProperty("status", "blocked")
            resultOut.addProperty("verified", false)
            resultOut.addProperty("message", "MCP server '${tool.serverName}' abhi disabled ya removed hai Boss.")
            return@withContext
        }

        try {
            val (initResp, sessionId) = sendJsonRpc(
                cfg,
                "initialize",
                JsonObject().apply {
                    addProperty("protocolVersion", "2024-11-05")
                    add("capabilities", JsonObject())
                    add("clientInfo", JsonObject().apply {
                        addProperty("name", "ISHA-Android")
                        addProperty("version", "2.1")
                    })
                },
                sessionId = null
            )
            if (initResp.has("error")) {
                val errMsg = initResp.getAsJsonObject("error")?.get("message")?.asString ?: "MCP session init error"
                resultOut.addProperty("status", "error")
                resultOut.addProperty("verified", false)
                resultOut.addProperty("message", errMsg)
                return@withContext
            }

            val callParams = JsonObject().apply {
                addProperty("name", tool.remoteName)
                add("arguments", args)
            }
            val (callResp, _) = sendJsonRpc(cfg, "tools/call", callParams, sessionId = sessionId)
            val (ok, verified, outputText) = extractToolCallOutput(callResp)
            val framedOutput = if (ok) {
                com.aura.assistant.ai.IshaMemoryManager.wrapUntrustedData("mcp:${tool.remoteName}", outputText)
            } else {
                outputText
            }
            resultOut.addProperty("status", if (ok) "success" else "error")
            resultOut.addProperty("verified", verified)
            resultOut.addProperty("mcp_server", tool.serverName)
            resultOut.addProperty("remote_tool", tool.remoteName)
            resultOut.addProperty("message", framedOutput)
        } catch (e: Exception) {
            Log.e(TAG, "MCP tools/call failed for ${tool.remoteName}: ${e.message}")
            resultOut.addProperty("status", "error")
            resultOut.addProperty("verified", false)
            resultOut.addProperty("mcp_server", tool.serverName)
            resultOut.addProperty("remote_tool", tool.remoteName)
            resultOut.addProperty("message", "MCP server '${tool.serverName}' error: ${e.message ?: "Request failed"}")
        }
    }

    private fun sendJsonRpc(
        cfg: McpServerConfig,
        method: String,
        params: JsonObject,
        sessionId: String?
    ): Pair<JsonObject, String?> {
        val rpc = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            addProperty("id", nextRpcId.incrementAndGet())
            addProperty("method", method)
            add("params", params)
        }
        val reqBuilder = Request.Builder()
            .url(cfg.url)
            .post(rpc.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .header("User-Agent", "ISHA-MCP-Client/2.1")
        if (cfg.bearerToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
        }
        if (!sessionId.isNullOrBlank()) {
            reqBuilder.header("Mcp-Session-Id", sessionId)
        }

        val resp = httpClient.newCall(reqBuilder.build()).execute()
        val respSession = resp.header("Mcp-Session-Id") ?: resp.header("mcp-session-id") ?: sessionId
        val contentType = resp.header("Content-Type")
        val body = resp.body?.string().orEmpty()
        if (!resp.isSuccessful) {
            throw IllegalStateException("HTTP ${resp.code}: ${body.take(160).ifBlank { resp.message }}")
        }
        val parsed = parseJsonRpcPayload(body, contentType)
            ?: throw IllegalStateException("Invalid JSON-RPC response from MCP server")
        return parsed to respSession
    }

    private fun sendNotification(cfg: McpServerConfig, method: String, sessionId: String?) {
        val rpc = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            addProperty("method", method)
        }
        val reqBuilder = Request.Builder()
            .url(cfg.url)
            .post(rpc.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
        if (cfg.bearerToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
        }
        if (!sessionId.isNullOrBlank()) {
            reqBuilder.header("Mcp-Session-Id", sessionId)
        }
        httpClient.newCall(reqBuilder.build()).execute().close()
    }

    private fun redactUrlHost(url: String): String =
        url.substringAfter("://", url).substringBefore("/")

    private fun refreshToolCache(tools: List<McpToolDescriptor>) {
        cachedToolsByExposedName = tools.associateBy { it.exposedToolName }
    }

    private data class SyncMeta(val lastSyncMs: Long = 0L, val lastError: String = "")

    private fun loadServersLocked(context: Context): List<McpServerConfig> {
        val json = prefs(context).getString(KEY_SERVERS_JSON, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<McpServerConfig>>() {}.type
            gson.fromJson<List<McpServerConfig>>(json, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun saveServersLocked(context: Context, list: List<McpServerConfig>) {
        prefs(context).edit().putString(KEY_SERVERS_JSON, gson.toJson(list)).apply()
    }

    private fun loadToolsLocked(context: Context): List<McpToolDescriptor> {
        val json = prefs(context).getString(KEY_TOOLS_JSON, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<McpToolDescriptor>>() {}.type
            gson.fromJson<List<McpToolDescriptor>>(json, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun saveToolsLocked(context: Context, list: List<McpToolDescriptor>) {
        prefs(context).edit().putString(KEY_TOOLS_JSON, gson.toJson(list)).apply()
        refreshToolCache(list)
    }

    private fun loadSyncMetaLocked(context: Context): Map<String, SyncMeta> {
        val json = prefs(context).getString(KEY_SYNC_META_JSON, null) ?: return emptyMap()
        return runCatching {
            val type = object : TypeToken<Map<String, SyncMeta>>() {}.type
            gson.fromJson<Map<String, SyncMeta>>(json, type).orEmpty()
        }.getOrDefault(emptyMap())
    }

    private fun saveSyncMetaLocked(context: Context, map: Map<String, SyncMeta>) {
        prefs(context).edit().putString(KEY_SYNC_META_JSON, gson.toJson(map)).apply()
    }

    private val TRIVIAL_GREETINGS = setOf(
        "hi", "hii", "hello", "hey", "namaste", "thanks", "thank you", "ok", "okay", "bye", "good morning", "good night"
    )
}
