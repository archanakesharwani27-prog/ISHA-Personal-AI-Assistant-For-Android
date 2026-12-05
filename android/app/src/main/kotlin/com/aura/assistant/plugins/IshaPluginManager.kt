package com.aura.assistant.plugins

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.IshaNotificationListenerService
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Manages user plugin toggles, live permission & package health inspection,
 * persistent execution logs, and Universal App Controller workflow memory.
 */
object IshaPluginManager {

    private const val PREFS_NAME = "isha_plugin_store"
    private const val KEY_ENABLED_PREFIX = "plugin_enabled_"
    private const val KEY_EXECUTION_HISTORY = "plugin_execution_history_json"
    private const val KEY_SAVED_WORKFLOWS = "universal_app_workflows_json"
    private const val MAX_HISTORY_ITEMS = 60
    private const val MAX_WORKFLOWS = 30

    private val gson = Gson()
    private val lock = Any()

    private val _pluginSnapshots = MutableStateFlow<List<PluginRuntimeSnapshot>>(emptyList())
    val pluginSnapshots: StateFlow<List<PluginRuntimeSnapshot>> = _pluginSnapshots.asStateFlow()

    private val _executionHistory = MutableStateFlow<List<PluginExecutionEntry>>(emptyList())
    val executionHistory: StateFlow<List<PluginExecutionEntry>> = _executionHistory.asStateFlow()

    private val _savedWorkflows = MutableStateFlow<List<SavedAppWorkflow>>(emptyList())
    val savedWorkflows: StateFlow<List<SavedAppWorkflow>> = _savedWorkflows.asStateFlow()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isPluginEnabled(context: Context, pluginId: String): Boolean {
        val spec = IshaPluginRegistry.getPlugin(pluginId, context) ?: return false
        return try {
            prefs(context).getBoolean("$KEY_ENABLED_PREFIX$pluginId", spec.defaultEnabled)
        } catch (_: Throwable) {
            spec.defaultEnabled
        }
    }

    fun setPluginEnabled(context: Context, pluginId: String, enabled: Boolean): Boolean {
        IshaPluginRegistry.getPlugin(pluginId, context) ?: return false
        prefs(context).edit().putBoolean("$KEY_ENABLED_PREFIX$pluginId", enabled).apply()
        McpClientManager.serverIdFromPluginId(pluginId)?.let { serverId ->
            try {
                McpClientManager.setServerEnabled(context, serverId, enabled)
            } catch (_: Throwable) {}
        }
        refreshSnapshots(context)
        return true
    }

    /**
     * Checks whether a tool is permitted to execute under its owning plugin's enabled toggle.
     * Unowned core system tools (memory, calculate, execute_code) remain permitted.
     */
    fun isToolPermitted(context: Context, toolName: String): Pair<Boolean, String?> {
        val spec = IshaPluginRegistry.pluginForTool(toolName, context) ?: return Pair(true, null)
        if (!isPluginEnabled(context, spec.id)) {
            return Pair(
                false,
                "Plugin '${spec.name}' abhi disabled hai Boss. ISHA Plugins se ise enable karein."
            )
        }
        return Pair(true, null)
    }

    fun filterEnabledToolNames(context: Context?, toolNames: Set<String>): Set<String> {
        if (context == null || toolNames.isEmpty()) return toolNames
        return toolNames.filterTo(LinkedHashSet()) { name ->
            val plugin = IshaPluginRegistry.pluginForTool(name, context)
            plugin == null || isPluginEnabled(context, plugin.id)
        }
    }

    fun resolveLayerForTool(context: Context, toolName: String): ControlLayer {
        if (McpClientManager.isMcpTool(toolName)) return ControlLayer.OFFICIAL_APP_API
        val spec = IshaPluginRegistry.pluginForTool(toolName, context)
            ?: return ControlLayer.NATIVE_ANDROID_API
        return when {
            toolName in setOf(
                "universal_app_control", "autonomous_ui_action", "cross_app_workflow",
                "find_and_tap", "screen_tap", "screen_scroll", "read_screen_text",
                "dismiss_screen_popups"
            ) -> ControlLayer.ACCESSIBILITY_AUTOMATION
            toolName in setOf("get_screen_context", "take_screenshot", "analyze_screen_vision") -> ControlLayer.AI_VISION_SCREEN
            toolName in setOf("search_internet", "get_weather", "get_latest_news", "list_mcp_servers", "sync_mcp_server") -> ControlLayer.OFFICIAL_APP_API
            else -> spec.preferredLayer
        }
    }

    fun recordPluginExecution(
        context: Context,
        toolName: String,
        layer: ControlLayer = resolveLayerForTool(context, toolName),
        success: Boolean,
        verified: Boolean,
        summary: String,
        durationMs: Long
    ) {
        val spec = IshaPluginRegistry.pluginForTool(toolName, context) ?: return
        val entry = PluginExecutionEntry(
            id = UUID.randomUUID().toString(),
            pluginId = spec.id,
            pluginName = spec.name,
            toolName = toolName,
            layerUsed = layer.shortLabel,
            success = success,
            verified = verified,
            summary = summary.trim().take(180),
            durationMs = durationMs.coerceAtLeast(0L),
            timestampMs = System.currentTimeMillis()
        )
        synchronized(lock) {
            val current = loadHistoryLocked(context).toMutableList()
            current.add(0, entry)
            val bounded = if (current.size > MAX_HISTORY_ITEMS) current.take(MAX_HISTORY_ITEMS) else current
            prefs(context).edit().putString(KEY_EXECUTION_HISTORY, gson.toJson(bounded)).apply()
            _executionHistory.value = bounded
        }
        refreshSnapshots(context)
    }

    fun clearExecutionHistory(context: Context, pluginId: String? = null) {
        synchronized(lock) {
            val filtered = if (pluginId == null) {
                emptyList()
            } else {
                loadHistoryLocked(context).filterNot { it.pluginId == pluginId }
            }
            prefs(context).edit().putString(KEY_EXECUTION_HISTORY, gson.toJson(filtered)).apply()
            _executionHistory.value = filtered
        }
        refreshSnapshots(context)
    }

    fun saveAppWorkflow(
        context: Context,
        packageName: String,
        appName: String,
        goalPattern: String,
        targetLabel: String,
        actionType: String,
        stepsSummary: String
    ): SavedAppWorkflow {
        val normPkg = packageName.trim()
        val normGoal = goalPattern.trim().lowercase()
        return synchronized(lock) {
            val list = loadWorkflowsLocked(context).toMutableList()
            val existingIdx = list.indexOfFirst {
                it.packageName.equals(normPkg, ignoreCase = true) &&
                    it.goalPattern.equals(normGoal, ignoreCase = true)
            }
            val now = System.currentTimeMillis()
            val updated = if (existingIdx >= 0) {
                val old = list.removeAt(existingIdx)
                old.copy(
                    appName = appName.ifBlank { old.appName },
                    targetLabel = targetLabel.ifBlank { old.targetLabel },
                    actionType = actionType.ifBlank { old.actionType },
                    stepsSummary = stepsSummary.ifBlank { old.stepsSummary },
                    successCount = old.successCount + 1,
                    lastSuccessAtMs = now
                )
            } else {
                SavedAppWorkflow(
                    id = UUID.randomUUID().toString(),
                    packageName = normPkg,
                    appName = appName.ifBlank { normPkg },
                    goalPattern = normGoal,
                    targetLabel = targetLabel,
                    actionType = actionType,
                    stepsSummary = stepsSummary,
                    successCount = 1,
                    lastSuccessAtMs = now
                )
            }
            list.add(0, updated)
            val bounded = if (list.size > MAX_WORKFLOWS) list.take(MAX_WORKFLOWS) else list
            prefs(context).edit().putString(KEY_SAVED_WORKFLOWS, gson.toJson(bounded)).apply()
            _savedWorkflows.value = bounded
            updated
        }
    }

    fun findMatchingWorkflow(context: Context, packageOrApp: String, goal: String): SavedAppWorkflow? {
        val needleApp = packageOrApp.trim().lowercase()
        val needleGoal = goal.trim().lowercase()
        if (needleApp.isBlank() || needleGoal.isBlank()) return null
        val workflows = synchronized(lock) { loadWorkflowsLocked(context) }
        return workflows.firstOrNull { wf ->
            (wf.packageName.equals(needleApp, ignoreCase = true) ||
                wf.appName.contains(needleApp, ignoreCase = true) ||
                needleApp.contains(wf.appName, ignoreCase = true)) &&
                (wf.goalPattern == needleGoal ||
                    needleGoal.contains(wf.goalPattern) ||
                    wf.goalPattern.contains(needleGoal))
        }
    }

    fun getSavedWorkflows(context: Context): List<SavedAppWorkflow> =
        synchronized(lock) {
            val loaded = loadWorkflowsLocked(context)
            _savedWorkflows.value = loaded
            loaded
        }

    fun clearSavedWorkflows(context: Context) {
        synchronized(lock) {
            prefs(context).edit().remove(KEY_SAVED_WORKFLOWS).apply()
            _savedWorkflows.value = emptyList()
        }
    }

    fun getExecutionHistory(context: Context): List<PluginExecutionEntry> =
        synchronized(lock) {
            val loaded = loadHistoryLocked(context)
            _executionHistory.value = loaded
            loaded
        }

    fun refreshSnapshots(context: Context): List<PluginRuntimeSnapshot> {
        val history = getExecutionHistory(context)
        getSavedWorkflows(context)
        val a11yReady = isAccessibilityReady(context)
        val notifReady = isNotificationAccessReady(context)
        val snapshots = IshaPluginRegistry.allPlugins(context).map { spec ->
            buildSnapshot(
                context = context,
                spec = spec,
                history = history,
                accessibilityReady = a11yReady,
                notificationAccessReady = notifReady
            )
        }
        _pluginSnapshots.value = snapshots
        return snapshots
    }

    fun buildSnapshot(
        context: Context,
        spec: IshaPluginSpec,
        history: List<PluginExecutionEntry>? = null,
        accessibilityReady: Boolean = isAccessibilityReady(context),
        notificationAccessReady: Boolean = isNotificationAccessReady(context)
    ): PluginRuntimeSnapshot {
        val enabled = isPluginEnabled(context, spec.id)
        val granted = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (perm in spec.requiredPermissions) {
            if (hasPermissionSafe(context, perm)) {
                granted.add(perm)
            } else {
                missing.add(perm)
            }
        }
        val installedPkgs = spec.requiredPackages.filter { isPackageInstalledSafe(context, it) }
        val pluginHistory = (history ?: getExecutionHistory(context)).filter { it.pluginId == spec.id }
        val failCount = pluginHistory.count { !it.success }

        val mcpServerId = McpClientManager.serverIdFromPluginId(spec.id)
        val mcpState = if (mcpServerId != null) {
            McpClientManager.getStates(context).firstOrNull { it.config.id == mcpServerId }
        } else null

        val (status, message) = when {
            !enabled -> Pair(PluginHealthStatus.DISABLED, "Disabled by user")
            mcpState != null && mcpState.status == McpConnectionStatus.ERROR ->
                Pair(PluginHealthStatus.DEGRADED, mcpState.lastError.ifBlank { "MCP sync failed" })
            mcpState != null ->
                Pair(PluginHealthStatus.HEALTHY, "Connected • ${mcpState.tools.size} remote tools ready")
            spec.requiredPackages.isNotEmpty() && installedPkgs.isEmpty() ->
                Pair(PluginHealthStatus.APP_NOT_INSTALLED, "Target app is not installed on this device")
            missing.isNotEmpty() -> {
                val shortMissing = missing.joinToString(", ") { it.substringAfterLast('.') }
                Pair(PluginHealthStatus.NEEDS_PERMISSION, "Missing permissions: $shortMissing")
            }
            spec.requiresAccessibility && !accessibilityReady ->
                Pair(PluginHealthStatus.NEEDS_PERMISSION, "Accessibility service OFF (needed for full UI automation)")
            spec.requiresNotificationAccess && !notificationAccessReady ->
                Pair(PluginHealthStatus.NEEDS_PERMISSION, "Notification Access OFF (needed for live alert readback)")
            spec.requiresOfficialOAuth ->
                Pair(PluginHealthStatus.OAUTH_NOT_CONFIGURED, spec.officialApiNote.ifBlank { "Active via intents/UI (OAuth not configured)" })
            else -> Pair(PluginHealthStatus.HEALTHY, "Ready on ${spec.preferredLayer.displayName}")
        }

        val activeLayer = when {
            spec.requiresAccessibility && accessibilityReady &&
                ControlLayer.ACCESSIBILITY_AUTOMATION in spec.supportedLayers &&
                spec.preferredLayer == ControlLayer.ACCESSIBILITY_AUTOMATION -> ControlLayer.ACCESSIBILITY_AUTOMATION
            else -> spec.preferredLayer
        }

        val latest = pluginHistory.firstOrNull()
        return PluginRuntimeSnapshot(
            spec = spec,
            enabled = enabled,
            healthStatus = status,
            healthMessage = message,
            grantedPermissions = granted,
            missingPermissions = missing,
            accessibilityReady = accessibilityReady,
            notificationAccessReady = notificationAccessReady,
            installedPackages = installedPkgs,
            activeLayer = activeLayer,
            executionCount = pluginHistory.size,
            failureCount = failCount,
            lastExecutedAtMs = latest?.timestampMs,
            lastExecutionSummary = latest?.summary,
            recentExecutions = pluginHistory.take(10)
        )
    }

    /**
     * Compact plugin awareness summary injected into ISHA's system prompt
     * so the brain knows which plugins & control capabilities are enabled.
     */
    fun formatActivePluginsForPrompt(context: Context): String {
        val snapshots = refreshSnapshots(context)
        val active = snapshots.filter { it.enabled }
        val disabled = snapshots.filter { !it.enabled }
        val activeNames = active.joinToString(", ") { snap ->
            "${snap.spec.name}[${snap.activeLayer.shortLabel}:${snap.healthStatus.label}]"
        }
        val disabledClause = if (disabled.isNotEmpty()) {
            " | Disabled(do NOT run tools for these): ${disabled.joinToString(", ") { it.spec.name }}"
        } else {
            ""
        }
        return "ACTIVE PLUGINS (${active.size}/${snapshots.size}): $activeNames$disabledClause"
    }

    private fun isAccessibilityReady(context: Context): Boolean {
        if (IshaAccessibilityService.instance != null) return true
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.contains(context.packageName, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isNotificationAccessReady(context: Context): Boolean {
        if (IshaNotificationListenerService.instance != null) return true
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            enabled.contains(context.packageName, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasPermissionSafe(context: Context, perm: String): Boolean = try {
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun isPackageInstalledSafe(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Throwable) {
        false
    }

    private fun loadHistoryLocked(context: Context): List<PluginExecutionEntry> {
        return try {
            val raw = prefs(context).getString(KEY_EXECUTION_HISTORY, null).orEmpty()
            if (raw.isBlank()) return emptyList()
            val type = object : TypeToken<List<PluginExecutionEntry>>() {}.type
            gson.fromJson<List<PluginExecutionEntry>>(raw, type).orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun loadWorkflowsLocked(context: Context): List<SavedAppWorkflow> {
        return try {
            val raw = prefs(context).getString(KEY_SAVED_WORKFLOWS, null).orEmpty()
            if (raw.isBlank()) return emptyList()
            val type = object : TypeToken<List<SavedAppWorkflow>>() {}.type
            gson.fromJson<List<SavedAppWorkflow>>(raw, type).orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }
}

