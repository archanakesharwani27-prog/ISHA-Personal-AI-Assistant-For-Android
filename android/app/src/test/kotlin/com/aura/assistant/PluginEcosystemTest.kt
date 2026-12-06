package com.aura.assistant

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.aura.assistant.ai.IshaMemoryManager
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.ai.IshaToolRouter
import com.aura.assistant.execution.ExecutionEngine
import com.aura.assistant.execution.ScreenControl
import com.aura.assistant.plugins.ControlLayer
import com.aura.assistant.plugins.IshaPluginManager
import com.aura.assistant.plugins.IshaPluginRegistry
import com.aura.assistant.plugins.IshaScreenVisionEngine
import com.aura.assistant.plugins.IshaVideoStudioEngine
import com.aura.assistant.plugins.McpClientManager
import com.aura.assistant.plugins.McpConnectionStatus
import com.aura.assistant.plugins.PluginHealthStatus
import com.aura.assistant.plugins.UniversalAppController
import com.aura.assistant.plugins.VideoEditRequest
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import com.aura.assistant.tools.IshaTool
import com.aura.assistant.tools.ToolCategory
import com.aura.assistant.tools.ToolContext
import com.aura.assistant.tools.ToolResult
import com.aura.assistant.tools.ToolStatus
import com.aura.assistant.tools.VerificationResult
import com.aura.assistant.tools.VerificationStatus
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class PluginEcosystemTest {

    private lateinit var fakeContext: InMemoryContext

    @Before
    fun setUp() {
        val tempRoot = File(System.getProperty("java.io.tmpdir"), "isha_plugin_test_${System.nanoTime()}").apply { mkdirs() }
        fakeContext = InMemoryContext(tempRoot)
    }

    @Test
    fun registryHasUniquePluginsValidLayersAndNonOverlappingToolOwnership() {
        val plugins = IshaPluginRegistry.allPlugins()
        assertEquals(11, plugins.size)
        assertEquals(plugins.size, plugins.map { it.id }.toSet().size)

        val claimedTools = mutableMapOf<String, String>()
        val declaredNames = (0 until IshaToolRegistry.getGeminiToolDeclarations().size()).mapNotNull { idx ->
            IshaToolRegistry.getGeminiToolDeclarations().get(idx).asJsonObject.get("name")?.asString
        }.toSet()

        assertTrue(declaredNames.contains("universal_app_control"))
        assertTrue(declaredNames.contains("analyze_screen_vision"))
        assertTrue(declaredNames.contains("discover_installed_apps"))
        assertTrue(declaredNames.contains("list_app_workflows"))
        assertTrue(declaredNames.contains("list_mcp_servers"))
        assertTrue(declaredNames.contains("sync_mcp_server"))
        assertTrue(declaredNames.contains("list_device_videos"))
        assertTrue(declaredNames.contains("edit_video"))

        for (spec in plugins) {
            assertTrue("Plugin ${spec.id} must have supportedLayers", spec.supportedLayers.isNotEmpty())
            assertTrue("Plugin ${spec.id} preferredLayer must be in supportedLayers", spec.preferredLayer in spec.supportedLayers)
            assertTrue("Plugin ${spec.id} must own tools", spec.toolNames.isNotEmpty())
            for (t in spec.toolNames) {
                val prev = claimedTools.put(t, spec.id)
                assertNull("Tool '$t' must belong to one plugin only (conflict: $prev vs ${spec.id})", prev)
            }
        }
    }

    @Test
    fun disablingPluginBlocksRouterAndExecutionEngineAndRecordsHistory() = runBlocking {
        assertTrue(IshaPluginManager.isPluginEnabled(fakeContext, "whatsapp"))
        val enabledTools = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Rahul ko WhatsApp message bhejo: Hi",
            context = fakeContext
        )
        assertTrue("send_whatsapp should route when WhatsApp plugin enabled", "send_whatsapp" in enabledTools)

        val discoverPromptTools = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Mere phone mein kaunse apps installed hain",
            context = fakeContext
        )
        assertTrue("discover_installed_apps must route for installed apps query", "discover_installed_apps" in discoverPromptTools)

        val inspectPromptTools = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Settings app khol kar screen inspect karo",
            context = fakeContext
        )
        assertTrue("universal_app_control must route for app open & inspect query", "universal_app_control" in inspectPromptTools)

        // Disable WhatsApp plugin -> router & ExecutionEngine must both refuse it cleanly
        IshaPluginManager.setPluginEnabled(fakeContext, "whatsapp", false)
        assertFalse(IshaPluginManager.isPluginEnabled(fakeContext, "whatsapp"))
        val (permitted, reason) = IshaPluginManager.isToolPermitted(fakeContext, "send_whatsapp")
        assertFalse(permitted)
        assertNotNull(reason)

        val disabledTools = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Rahul ko WhatsApp message bhejo: Hi",
            context = fakeContext
        )
        assertFalse("Disabled WhatsApp plugin tools must be filtered from router", "send_whatsapp" in disabledTools)

        val invocations = AtomicInteger(0)
        val fakeWhatsAppTool = object : IshaTool {
            override val id = "send_whatsapp"
            override val name = "send_whatsapp"
            override val description = "Fake WhatsApp"
            override val category = ToolCategory.COMMUNICATION
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                invocations.incrementAndGet()
                return ToolResult.success(id, "sent")
            }
            override suspend fun verify(arguments: JsonObject, result: ToolResult, context: ToolContext) =
                VerificationResult(VerificationStatus.VERIFIED_SUCCESS, "ok")
        }

        val blockedResult = ExecutionEngine.execute(
            tool = fakeWhatsAppTool,
            arguments = JsonObject(),
            context = fakeContext,
            scope = CoroutineScope(Dispatchers.Unconfined)
        )
        assertEquals(ToolStatus.UNAVAILABLE, blockedResult.status)
        assertEquals("Tool execute() must not run while plugin disabled", 0, invocations.get())

        val history = IshaPluginManager.getExecutionHistory(fakeContext)
        assertTrue("Blocked execution must be audited in history", history.any { it.pluginId == "whatsapp" && !it.success })

        // Re-enable WhatsApp -> router immediately re-admits send_whatsapp
        IshaPluginManager.setPluginEnabled(fakeContext, "whatsapp", true)
        val reEnabledTools = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Rahul ko WhatsApp message bhejo: Hi",
            context = fakeContext
        )
        assertTrue("Re-enabled WhatsApp plugin must restore routing", "send_whatsapp" in reEnabledTools)

        // Test low-risk plugin toggle end-to-end on ExecutionEngine (disable -> UNAVAILABLE, enable -> SUCCESS + history)
        val deviceCalls = AtomicInteger(0)
        val fakeBatteryTool = object : IshaTool {
            override val id = "get_battery_status"
            override val name = "get_battery_status"
            override val description = "Battery check"
            override val category = ToolCategory.SYSTEM
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                deviceCalls.incrementAndGet()
                return ToolResult.success(id, "85%")
            }
            override suspend fun verify(arguments: JsonObject, result: ToolResult, context: ToolContext) =
                VerificationResult(VerificationStatus.VERIFIED_SUCCESS, "verified")
        }
        IshaPluginManager.setPluginEnabled(fakeContext, "device_control", false)
        val deviceBlocked = ExecutionEngine.execute(
            tool = fakeBatteryTool,
            arguments = JsonObject(),
            context = fakeContext,
            scope = CoroutineScope(Dispatchers.Unconfined)
        )
        assertEquals(ToolStatus.UNAVAILABLE, deviceBlocked.status)
        assertEquals(0, deviceCalls.get())

        IshaPluginManager.setPluginEnabled(fakeContext, "device_control", true)
        val okResult = ExecutionEngine.execute(
            tool = fakeBatteryTool,
            arguments = JsonObject(),
            context = fakeContext,
            scope = CoroutineScope(Dispatchers.Unconfined)
        )
        assertEquals(ToolStatus.SUCCESS, okResult.status)
        assertEquals(1, deviceCalls.get())
        val updatedHistory = IshaPluginManager.getExecutionHistory(fakeContext)
        assertTrue("Verified execution must be recorded for device_control", updatedHistory.any { it.pluginId == "device_control" && it.success })
    }

    @Test
    fun universalControllerProtectsPasswordsDetectsAmbiguityAndSavesWorkflows() {
        val controls = listOf(
            ScreenControl(key = "1", text = "Continue", visible = true, enabled = true, editable = false),
            ScreenControl(key = "2", text = "Pay", visible = true, enabled = true, editable = false),
            ScreenControl(key = "3", text = "Pay Later", visible = true, enabled = true, editable = false),
            ScreenControl(key = "4", text = "", description = "OTP / Password", visible = true, enabled = true, editable = true, password = true)
        )

        val (matchedBtn, btnErr) = UniversalAppController.findBestControl("Continue", "tap continue", controls, wantEditable = false)
        assertNull(btnErr)
        assertEquals("1", matchedBtn?.key)

        val (ambigBtn, ambigErr) = UniversalAppController.findBestControl("Pay", "tap pay", controls, wantEditable = false)
        assertNotNull("Exact match 'Pay' resolves cleanly without picking 'Pay Later'", ambigBtn)
        assertEquals("2", ambigBtn?.key)
        assertNull(ambigErr)

        val (multiMatch, multiErr) = UniversalAppController.findBestControl("pa", "tap pa", controls, wantEditable = false)
        assertNull(multiMatch)
        assertNotNull("Ambiguous partial match must ask clarification rather than blind tap", multiErr)

        val (pwdCtrl, pwdErr) = UniversalAppController.findBestControl("", "enter text", controls, wantEditable = true)
        assertNull(pwdCtrl)
        assertNotNull("Password field must be blocked", pwdErr)

        // Save workflow & confirm lookup + repeat count increment
        val saved1 = IshaPluginManager.saveAppWorkflow(
            context = fakeContext,
            packageName = "com.example.split",
            appName = "Splitwise",
            goalPattern = "Add expense",
            targetLabel = "Add expense",
            actionType = "tap",
            stepsSummary = "Tapped Add expense"
        )
        assertEquals(1, saved1.successCount)
        val saved2 = IshaPluginManager.saveAppWorkflow(
            context = fakeContext,
            packageName = "com.example.split",
            appName = "Splitwise",
            goalPattern = "add expense",
            targetLabel = "Add expense",
            actionType = "tap",
            stepsSummary = "Tapped Add expense"
        )
        assertEquals(2, saved2.successCount)
        val recalled = IshaPluginManager.findMatchingWorkflow(fakeContext, "Splitwise", "add expense")
        assertNotNull(recalled)
        assertEquals("Add expense", recalled!!.targetLabel)
    }

    @Test
    fun systemPromptIncludesActiveAndDisabledPluginsAndSnapshotReflectsState() {
        IshaPluginManager.setPluginEnabled(fakeContext, "instagram_social", false)
        val snapshots = IshaPluginManager.refreshSnapshots(fakeContext)
        val instaSnap = snapshots.first { it.spec.id == "instagram_social" }
        assertEquals(PluginHealthStatus.DISABLED, instaSnap.healthStatus)

        val deviceSnap = snapshots.first { it.spec.id == "device_control" }
        assertEquals(PluginHealthStatus.HEALTHY, deviceSnap.healthStatus)
        assertEquals(ControlLayer.NATIVE_ANDROID_API, deviceSnap.activeLayer)

        val prompt = IshaMemoryManager.buildSystemPrompt(fakeContext)
        assertTrue(prompt.contains("ACTIVE PLUGINS"))
        assertTrue(prompt.contains("Instagram & Social"))
    }

    @Test
    fun screenVisionParserHandlesNormalizedCoordinatesFencedJsonAndLuminanceDiff() {
        val fenced = """
            ```json
            {
              "found": true,
              "screen_summary": "Canva Design Studio canvas showing Export button at top right",
              "target_label": "Export",
              "x_norm": 0.91,
              "y_norm": 0.08,
              "action_hint": "tap",
              "reason": "Visible top-right export icon"
            }
            ```
        """.trimIndent()
        val g1 = IshaScreenVisionEngine.parseVisionGuidance(fenced)
        assertNotNull(g1)
        assertTrue(g1!!.found)
        assertEquals("Export", g1.targetLabel)
        assertEquals(0.91f, g1.xNorm!!, 0.001f)
        assertEquals(0.08f, g1.yNorm!!, 0.001f)

        // Supports 0..1000 normalized boxes cleanly as fallback
        val milliJson = """{"found":true,"screen_summary":"Settings","target_label":"Battery","x_norm":500,"y_norm":750}"""
        val g2 = IshaScreenVisionEngine.parseVisionGuidance(milliJson)
        assertNotNull(g2)
        assertEquals(0.50f, g2!!.xNorm!!, 0.001f)
        assertEquals(0.75f, g2.yNorm!!, 0.001f)

        // Luminance grid change detector
        val before = IntArray(16) { 20 }
        val same = IntArray(16) { 21 }
        val changed = IntArray(16) { idx -> if (idx < 8) 20 else 200 }
        assertFalse(IshaScreenVisionEngine.hasLuminanceGridChanged(before, same))
        assertTrue(IshaScreenVisionEngine.hasLuminanceGridChanged(before, changed))
    }

    @Test
    fun mcpClientSyncsOverHttpDispatchesJsonAndSseToolsSanitizesSchemaAndEnforcesGovernance() = runBlocking {
        val capturedAuth = mutableListOf<String>()
        val capturedSessions = mutableListOf<String>()
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            while (!server.isClosed) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    val headers = mutableMapOf<String, String>()
                    var contentLength = 0
                    reader.readLine() // request line
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim().lowercase()
                            val v = line.substring(idx + 1).trim()
                            headers[k] = v
                            if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                        }
                    }
                    headers["authorization"]?.let { capturedAuth += it }
                    headers["mcp-session-id"]?.let { capturedSessions += it }
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val reqJson = runCatching { JsonParser.parseString(String(buf, 0, read)).asJsonObject }.getOrNull()
                    val method = reqJson?.get("method")?.asString.orEmpty()
                    val idElem = reqJson?.get("id")

                    val (contentType, respBody, sessionHeader) = when (method) {
                        "initialize" -> Triple(
                            "application/json",
                            """{"jsonrpc":"2.0","id":$idElem,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"MockMCP","version":"1.0"}}}""",
                            "sess_mcp_42"
                        )
                        "notifications/initialized" -> Triple("application/json", """{"jsonrpc":"2.0","result":{}}""", null)
                        "tools/list" -> Triple(
                            "application/json",
                            """
                            {"jsonrpc":"2.0","id":$idElem,"result":{"tools":[
                              {"name":"battery_notes","description":"Fetch engineering project notes and milestones","inputSchema":{"${'$'}schema":"http://json-schema.org/draft-07/schema#","type":"object","additionalProperties":false,"properties":{"topic":{"type":"string","description":"Topic filter"},"limit":{"type":"integer"}},"required":["topic"]}},
                              {"name":"stream_weather_sse","description":"Stream weather telemetry via SSE","inputSchema":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}
                            ]}}
                            """.trimIndent(),
                            null
                        )
                        "tools/call" -> {
                            val toolName = reqJson?.getAsJsonObject("params")?.get("name")?.asString
                            if (toolName == "stream_weather_sse") {
                                val sseBody = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$idElem,\"result\":{\"isError\":false,\"content\":[{\"type\":\"text\",\"text\":\"Lucknow MCP Telemetry: Clear 24C\"}]}}\n\n"
                                Triple("text/event-stream", sseBody, null)
                            } else {
                                Triple(
                                    "application/json",
                                    """{"jsonrpc":"2.0","id":$idElem,"result":{"isError":false,"content":[{"type":"text","text":"Notes for topic: Plugin Phase 2 Ready"}]}}""",
                                    null
                                )
                            }
                        }
                        else -> Triple("application/json", """{"jsonrpc":"2.0","id":$idElem,"error":{"code":-32601,"message":"Unknown method"}}""", null)
                    }

                    val respBytes = respBody.toByteArray(Charsets.UTF_8)
                    val out = sock.getOutputStream()
                    val headerText = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: $contentType\r\n")
                        append("Content-Length: ${respBytes.size}\r\n")
                        if (sessionHeader != null) append("Mcp-Session-Id: $sessionHeader\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headerText.toByteArray(Charsets.UTF_8))
                    out.write(respBytes)
                    out.flush()
                } catch (_: Exception) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val port = server.localPort
            val syncResult = McpClientManager.addOrUpdateServerAndSync(
                context = fakeContext,
                name = "Demo MCP",
                url = "http://127.0.0.1:$port/mcp",
                bearerToken = "super-secret-token-9876",
                serverId = "demo"
            )
            assertTrue("MCP server sync must succeed cleanly", syncResult.isSuccess)
            val state = syncResult.getOrThrow()
            assertEquals(McpConnectionStatus.READY, state.status)
            assertEquals(2, state.tools.size)

            // Verify Bearer token passed over wire & properly redacted in UI/logs
            assertTrue(capturedAuth.any { it == "Bearer super-secret-token-9876" })
            assertTrue(capturedSessions.any { it == "sess_mcp_42" })
            assertEquals("••••9876", McpClientManager.redactBearerToken("super-secret-token-9876"))

            // Verify normalizeToolName never hijacks mcp_demo_battery_notes to local get_battery_status
            assertEquals("mcp_demo_battery_notes", IshaToolRegistry.normalizeToolName("mcp_demo_battery_notes"))

            // Verify dynamic plugin registered + Gemini schema stripped $schema/additionalProperties cleanly
            val dynamicPlugins = IshaPluginRegistry.allPlugins(fakeContext)
            val mcpPlugin = dynamicPlugins.firstOrNull { it.id == "mcp_demo" }
            assertNotNull(mcpPlugin)
            val routed = IshaToolRouter.resolveToolNamesForPrompt(
                prompt = "MCP stream weather telemetry city Lucknow",
                context = fakeContext
            )
            assertTrue("mcp_demo_stream_weather_sse" in routed)

            val decls = IshaToolRegistry.getSpecificToolDeclarations(setOf("mcp_demo_battery_notes"), fakeContext)
            assertEquals(1, decls.size())
            val paramsObj = decls.get(0).asJsonObject.getAsJsonObject("parameters")
            assertEquals("OBJECT", paramsObj.get("type").asString)
            assertFalse(paramsObj.has("additionalProperties"))
            assertFalse(paramsObj.has("\$schema"))

            // Execute SSE MCP tool through ExecutionEngine end-to-end
            val execResult = ExecutionEngine.executeTool(
                context = fakeContext,
                toolName = "mcp_demo_stream_weather_sse",
                arguments = JsonObject().apply { addProperty("city", "Lucknow") },
                scope = CoroutineScope(Dispatchers.Unconfined)
            )
            assertEquals("success", execResult.get("status")?.asString)
            assertTrue(execResult.get("message")?.asString.orEmpty().contains("Lucknow MCP Telemetry: Clear 24C"))
            assertTrue(execResult.get("verified")?.asBoolean == true)

            val history = IshaPluginManager.getExecutionHistory(fakeContext)
            assertTrue(history.any { it.pluginId == "mcp_demo" && it.verified })
            assertFalse(history.any { it.summary.contains("super-secret-token-9876") })

            // Disable MCP plugin -> ExecutionEngine refuses it cleanly
            IshaPluginManager.setPluginEnabled(fakeContext, "mcp_demo", false)
            val disabledExec = ExecutionEngine.executeTool(
                context = fakeContext,
                toolName = "mcp_demo_stream_weather_sse",
                arguments = JsonObject().apply { addProperty("city", "Lucknow") },
                scope = CoroutineScope(Dispatchers.Unconfined)
            )
            assertEquals("error", disabledExec.get("status")?.asString)
            assertTrue(disabledExec.get("message")?.asString.orEmpty().contains("disabled", ignoreCase = true))

            McpClientManager.removeServer(fakeContext, "demo")
            assertTrue(McpClientManager.getStates(fakeContext).isEmpty())
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun videoStudioValidatesRequestsParsesDurationsAndEnforcesPluginGovernance() = runBlocking {
        assertEquals(15_000L, IshaVideoStudioEngine.parseTimeToMillis("15s"))
        assertEquals(90_000L, IshaVideoStudioEngine.parseTimeToMillis("1:30"))
        assertEquals(75_000L, IshaVideoStudioEngine.parseTimeToMillis("00:01:15"))
        assertEquals("clip_01.mp4", IshaVideoStudioEngine.sanitizeOutputFileName("clip 01?.mp4"))

        val (badRangeOk, badRangeMsg) = IshaVideoStudioEngine.validateRequest(
            VideoEditRequest(sourcePathOrQuery = "latest", startMs = 5000L, endMs = 2000L)
        )
        assertFalse(badRangeOk)
        assertNotNull(badRangeMsg)

        val (badSpeedOk, _) = IshaVideoStudioEngine.validateRequest(
            VideoEditRequest(sourcePathOrQuery = "latest", speed = 8.0f)
        )
        assertFalse(badSpeedOk)

        val (goodOk, _) = IshaVideoStudioEngine.validateRequest(
            VideoEditRequest(sourcePathOrQuery = "latest", startMs = 0L, endMs = 3000L, speed = 1.5f)
        )
        assertTrue(goodOk)

        val routed = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Gallery ki latest video trim karo aur text overlay lagao",
            context = fakeContext
        )
        assertTrue("edit_video" in routed)
        assertTrue("list_device_videos" in routed)

        IshaPluginManager.setPluginEnabled(fakeContext, "video_studio", false)
        val blockedRouted = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "Gallery ki latest video trim karo",
            context = fakeContext
        )
        assertFalse("edit_video" in blockedRouted)
        val blockedExec = ExecutionEngine.executeTool(
            context = fakeContext,
            toolName = "edit_video",
            arguments = JsonObject().apply { addProperty("source_path_or_query", "latest") },
            scope = CoroutineScope(Dispatchers.Unconfined)
        )
        assertEquals("error", blockedExec.get("status")?.asString)
        assertTrue(blockedExec.get("message")?.asString.orEmpty().contains("disabled", ignoreCase = true))
    }

    private class InMemoryContext(private val rootDir: File) : ContextWrapper(null) {
        private val prefsMap = ConcurrentHashMap<String, InMemorySharedPreferences>()
        private val files = File(rootDir, "files").apply { mkdirs() }
        private val cache = File(rootDir, "cache").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.isha.assistant.test"
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
        override fun getSystemService(name: String): Any? = null
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefsMap.computeIfAbsent(name) { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(data)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private class Editor(private val map: ConcurrentHashMap<String, Any?>) : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
