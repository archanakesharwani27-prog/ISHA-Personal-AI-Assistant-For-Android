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
import com.aura.assistant.plugins.PluginHealthStatus
import com.aura.assistant.plugins.UniversalAppController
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
        assertEquals(10, plugins.size)
        assertEquals(plugins.size, plugins.map { it.id }.toSet().size)

        val claimedTools = mutableMapOf<String, String>()
        val declaredNames = (0 until IshaToolRegistry.getGeminiToolDeclarations().size()).mapNotNull { idx ->
            IshaToolRegistry.getGeminiToolDeclarations().get(idx).asJsonObject.get("name")?.asString
        }.toSet()

        assertTrue(declaredNames.contains("universal_app_control"))
        assertTrue(declaredNames.contains("discover_installed_apps"))
        assertTrue(declaredNames.contains("list_app_workflows"))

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
