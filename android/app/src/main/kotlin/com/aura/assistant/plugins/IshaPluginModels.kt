package com.aura.assistant.plugins

/**
 * Five-layer Android control hierarchy ordered from highest reliability to fallback:
 * Official APIs -> Native Android APIs -> Intents & Deep Links -> Accessibility UI -> AI Vision/Screen.
 */
enum class ControlLayer(
    val displayName: String,
    val shortLabel: String,
    val priorityRank: Int
) {
    OFFICIAL_APP_API("Official Application APIs", "Official API", 1),
    NATIVE_ANDROID_API("Native Android APIs", "Native API", 2),
    INTENTS_DEEP_LINKS("Android Intents & Deep Links", "Intents", 3),
    ACCESSIBILITY_AUTOMATION("Accessibility Service", "Accessibility", 4),
    AI_VISION_SCREEN("AI Vision & Screen Understanding", "AI Screen", 5)
}

enum class PluginHealthStatus(val label: String) {
    HEALTHY("Healthy"),
    NEEDS_PERMISSION("Needs Setup"),
    APP_NOT_INSTALLED("App Missing"),
    OAUTH_NOT_CONFIGURED("Intent Only"),
    DEGRADED("Degraded"),
    DISABLED("Disabled")
}

enum class PluginFilterTab(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    DISABLED("Disabled"),
    NEEDS_SETUP("Needs Setup")
}

data class IshaPluginSpec(
    val id: String,
    val name: String,
    val category: String,
    val subtitle: String,
    val description: String,
    val iconKey: String,
    val supportedLayers: List<ControlLayer>,
    val preferredLayer: ControlLayer,
    val requiredPackages: List<String> = emptyList(),
    val requiredPermissions: List<String> = emptyList(),
    val requiresAccessibility: Boolean = false,
    val requiresNotificationAccess: Boolean = false,
    val requiresOfficialOAuth: Boolean = false,
    val officialApiNote: String = "",
    val toolNames: Set<String>,
    val defaultEnabled: Boolean = true
)

data class PluginExecutionEntry(
    val id: String,
    val pluginId: String,
    val pluginName: String,
    val toolName: String,
    val layerUsed: String,
    val success: Boolean,
    val verified: Boolean,
    val summary: String,
    val durationMs: Long,
    val timestampMs: Long
)

data class SavedAppWorkflow(
    val id: String,
    val packageName: String,
    val appName: String,
    val goalPattern: String,
    val targetLabel: String,
    val actionType: String,
    val stepsSummary: String,
    val successCount: Int,
    val lastSuccessAtMs: Long
)

data class PluginRuntimeSnapshot(
    val spec: IshaPluginSpec,
    val enabled: Boolean,
    val healthStatus: PluginHealthStatus,
    val healthMessage: String,
    val grantedPermissions: List<String>,
    val missingPermissions: List<String>,
    val accessibilityReady: Boolean,
    val notificationAccessReady: Boolean,
    val installedPackages: List<String>,
    val activeLayer: ControlLayer,
    val executionCount: Int,
    val failureCount: Int,
    val lastExecutedAtMs: Long?,
    val lastExecutionSummary: String?,
    val recentExecutions: List<PluginExecutionEntry>
)

