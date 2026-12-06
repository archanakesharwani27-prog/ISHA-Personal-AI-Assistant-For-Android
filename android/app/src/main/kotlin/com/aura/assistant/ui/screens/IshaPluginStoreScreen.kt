package com.aura.assistant.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.plugins.*
import com.aura.assistant.ui.theme.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IshaPluginStoreScreen(
    themePrimary: Color = ChatGptAccentGreen,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshots by IshaPluginManager.pluginSnapshots.collectAsState()
    val workflows by IshaPluginManager.savedWorkflows.collectAsState()
    val mcpStates by McpClientManager.serverStates.collectAsState()
    var selectedTab by remember { mutableStateOf(PluginFilterTab.ALL) }
    var selectedPluginId by remember { mutableStateOf<String?>(null) }
    var showAddMcpDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        McpClientManager.getStates(context)
        IshaPluginManager.refreshSnapshots(context)
    }

    val effectiveSnapshots = remember(snapshots) {
        snapshots.ifEmpty { IshaPluginManager.refreshSnapshots(context) }
    }
    val activeCount = effectiveSnapshots.count { it.enabled }
    val setupCount = effectiveSnapshots.count {
        it.enabled && (it.healthStatus == PluginHealthStatus.NEEDS_PERMISSION || it.healthStatus == PluginHealthStatus.APP_NOT_INSTALLED)
    }

    val filtered = remember(effectiveSnapshots, selectedTab) {
        when (selectedTab) {
            PluginFilterTab.ALL -> effectiveSnapshots
            PluginFilterTab.ACTIVE -> effectiveSnapshots.filter { it.enabled }
            PluginFilterTab.DISABLED -> effectiveSnapshots.filter { !it.enabled }
            PluginFilterTab.NEEDS_SETUP -> effectiveSnapshots.filter {
                it.healthStatus == PluginHealthStatus.NEEDS_PERMISSION ||
                    it.healthStatus == PluginHealthStatus.APP_NOT_INSTALLED ||
                    it.healthStatus == PluginHealthStatus.OAUTH_NOT_CONFIGURED
            }
        }
    }

    val selectedSnapshot = remember(effectiveSnapshots, selectedPluginId) {
        selectedPluginId?.let { id -> effectiveSnapshots.firstOrNull { it.spec.id == id } }
    }

    BackHandler {
        if (selectedSnapshot != null) {
            selectedPluginId = null
        } else {
            onBack()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = ChatGptBackground,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "ISHA Plugins",
                            style = AuraTypography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp,
                                color = ChatGptTextPrimary
                            )
                        )
                        Text(
                            text = "Extend your assistant's capabilities",
                            style = AuraTypography.bodySmall.copy(
                                color = ChatGptTextMuted,
                                fontSize = 11.5.sp
                            )
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = ChatGptTextPrimary
                        )
                    }
                },
                actions = {
                    Surface(
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .clickable { showAddMcpDialog = true },
                        shape = RoundedCornerShape(16.dp),
                        color = themePrimary.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, themePrimary.copy(alpha = 0.45f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Hub,
                                contentDescription = "Add MCP Server",
                                tint = themePrimary,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "+ MCP",
                                color = themePrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.5.sp
                            )
                        }
                    }
                    IconButton(onClick = {
                        McpClientManager.getStates(context)
                        IshaPluginManager.refreshSnapshots(context)
                    }) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Run Health Check",
                            tint = themePrimary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ChatGptBackground,
                    titleContentColor = ChatGptTextPrimary
                )
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Summary counters
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    PluginCounterCard(
                        label = "Available",
                        value = effectiveSnapshots.size.toString(),
                        accent = themePrimary,
                        modifier = Modifier.weight(1f)
                    )
                    PluginCounterCard(
                        label = "Active",
                        value = activeCount.toString(),
                        accent = ChatGptAccentGreen,
                        modifier = Modifier.weight(1f)
                    )
                    PluginCounterCard(
                        label = "Needs Setup",
                        value = setupCount.toString(),
                        accent = if (setupCount > 0) AuraAmberGold else ChatGptAccentGreen,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Filter tabs
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(PluginFilterTab.entries) { tab ->
                        val isSelected = selectedTab == tab
                        Surface(
                            modifier = Modifier.clickable { selectedTab = tab },
                            shape = RoundedCornerShape(20.dp),
                            color = if (isSelected) themePrimary.copy(alpha = 0.2f) else ChatGptCard,
                            border = BorderStroke(
                                1.dp,
                                if (isSelected) themePrimary else ChatGptBorder
                            )
                        ) {
                            Text(
                                text = tab.label,
                                color = if (isSelected) themePrimary else ChatGptTextSecondary,
                                fontSize = 12.5.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }

            if (filtered.isEmpty()) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = ChatGptCard,
                        border = BorderStroke(1.dp, ChatGptBorder)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.ExtensionOff,
                                contentDescription = null,
                                tint = ChatGptTextMuted,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "No plugins in '${selectedTab.label}'",
                                color = ChatGptTextSecondary,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            } else {
                items(filtered, key = { it.spec.id }) { snapshot ->
                    PluginCatalogCard(
                        snapshot = snapshot,
                        themePrimary = themePrimary,
                        onToggle = { enabled ->
                            IshaPluginManager.setPluginEnabled(context, snapshot.spec.id, enabled)
                        },
                        onClick = { selectedPluginId = snapshot.spec.id }
                    )
                }
            }
        }
    }

    // Plugin details modal (permissions, 5-layer stack, health check, execution logs, workflows)
    if (selectedSnapshot != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedPluginId = null },
            sheetState = sheetState,
            containerColor = ChatGptSidebar,
            contentColor = ChatGptTextPrimary,
            scrimColor = Color.Black.copy(alpha = 0.65f)
        ) {
            val dialogWindowProvider = LocalView.current.parent as? DialogWindowProvider
            SideEffect {
                dialogWindowProvider?.window?.let { win ->
                    @Suppress("DEPRECATION")
                    win.navigationBarColor = android.graphics.Color.BLACK
                    WindowCompat.getInsetsController(win, win.decorView).isAppearanceLightNavigationBars = false
                }
            }
            val matchingMcp = McpClientManager.serverIdFromPluginId(selectedSnapshot.spec.id)
                ?.let { sId -> mcpStates.firstOrNull { it.config.id == sId } }
            PluginDetailSheetContent(
                snapshot = selectedSnapshot,
                workflows = if (selectedSnapshot.spec.id == "universal_controller") workflows else emptyList(),
                mcpState = matchingMcp,
                themePrimary = themePrimary,
                onToggle = { enabled ->
                    IshaPluginManager.setPluginEnabled(context, selectedSnapshot.spec.id, enabled)
                },
                onHealthCheck = {
                    McpClientManager.getStates(context)
                    IshaPluginManager.refreshSnapshots(context)
                },
                onSyncMcp = { serverId ->
                    scope.launch {
                        McpClientManager.syncServer(context, serverId)
                        IshaToolRegistry.invalidateDynamicCaches()
                    }
                },
                onRemoveMcp = { serverId ->
                    McpClientManager.removeServer(context, serverId)
                    IshaToolRegistry.invalidateDynamicCaches()
                    selectedPluginId = null
                },
                onClearHistory = { IshaPluginManager.clearExecutionHistory(context, selectedSnapshot.spec.id) },
                onClearWorkflows = { IshaPluginManager.clearSavedWorkflows(context) },
                onOpenAppSettings = { openAppPermissionsSettings(context) },
                onOpenAccessibility = { openAccessibilitySettings(context) },
                onOpenNotificationAccess = { openNotificationAccessSettings(context) }
            )
        }
    }

    if (showAddMcpDialog) {
        AddMcpServerDialog(
            themePrimary = themePrimary,
            onDismiss = { showAddMcpDialog = false },
            onConnect = { name, url, token ->
                val res = McpClientManager.addOrUpdateServerAndSync(
                    context = context,
                    name = name,
                    url = url,
                    bearerToken = token
                )
                IshaToolRegistry.invalidateDynamicCaches()
                res
            }
        )
    }
}

@Composable
private fun PluginCounterCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = ChatGptCard,
        border = BorderStroke(1.dp, ChatGptBorder)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = value,
                color = accent,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 20.sp
            )
            Text(
                text = label,
                color = ChatGptTextMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PluginCatalogCard(
    snapshot: PluginRuntimeSnapshot,
    themePrimary: Color,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val (badgeText, badgeColor) = healthBadge(snapshot.healthStatus)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = ChatGptCard,
        border = BorderStroke(
            1.dp,
            if (snapshot.enabled) ChatGptBorder else ChatGptBorderSubtle
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (snapshot.enabled) themePrimary.copy(alpha = 0.16f)
                            else ChatGptBackground
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = iconForPlugin(snapshot.spec.iconKey),
                        contentDescription = snapshot.spec.name,
                        tint = if (snapshot.enabled) themePrimary else ChatGptTextMuted,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = snapshot.spec.name,
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        StatusPill(text = badgeText, color = badgeColor)
                    }
                    Text(
                        text = "${snapshot.spec.category} • ${snapshot.activeLayer.shortLabel}",
                        color = ChatGptTextMuted,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = snapshot.enabled,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = themePrimary
                    )
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = snapshot.spec.description,
                color = ChatGptTextSecondary,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (snapshot.healthStatus == PluginHealthStatus.HEALTHY) {
                        "Runs: ${snapshot.executionCount} • Tap for layers & logs"
                    } else {
                        snapshot.healthMessage
                    },
                    color = if (snapshot.healthStatus == PluginHealthStatus.NEEDS_PERMISSION) AuraAmberGold else ChatGptTextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = "Details",
                    tint = ChatGptTextMuted,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun PluginDetailSheetContent(
    snapshot: PluginRuntimeSnapshot,
    workflows: List<SavedAppWorkflow>,
    mcpState: McpServerRuntimeState?,
    themePrimary: Color,
    onToggle: (Boolean) -> Unit,
    onHealthCheck: () -> Unit,
    onSyncMcp: (String) -> Unit,
    onRemoveMcp: (String) -> Unit,
    onClearHistory: () -> Unit,
    onClearWorkflows: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit
) {
    val (badgeText, badgeColor) = healthBadge(snapshot.healthStatus)
    val timeFmt = remember { SimpleDateFormat("hh:mm a", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 32.dp)
    ) {
        // Header
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(themePrimary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = iconForPlugin(snapshot.spec.iconKey),
                    contentDescription = null,
                    tint = themePrimary,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = snapshot.spec.name,
                    color = ChatGptTextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
                Text(
                    text = "${snapshot.spec.category} • ${snapshot.spec.toolNames.size} tools",
                    color = ChatGptTextMuted,
                    fontSize = 12.sp
                )
            }
            Switch(
                checked = snapshot.enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = themePrimary
                )
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Health Check card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = ChatGptCard,
            border = BorderStroke(1.dp, ChatGptBorder)
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Health Status",
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.5.sp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        StatusPill(text = badgeText, color = badgeColor)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = snapshot.healthMessage,
                        color = ChatGptTextSecondary,
                        fontSize = 12.sp
                    )
                }
                TextButton(onClick = onHealthCheck) {
                    Text("Check", color = themePrimary, fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Control Layers
        Text(
            text = "Supported Control Layers",
            color = ChatGptTextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 13.5.sp
        )
        Spacer(modifier = Modifier.height(6.dp))
        snapshot.spec.supportedLayers.sortedBy { it.priorityRank }.forEach { layer ->
            val isPrimary = layer == snapshot.activeLayer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (isPrimary) ChatGptAccentGreen else ChatGptTextMuted)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "0${layer.priorityRank} • ${layer.displayName}",
                    color = if (isPrimary) ChatGptTextPrimary else ChatGptTextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                if (isPrimary) {
                    StatusPill(text = "Active", color = ChatGptAccentGreen)
                } else if (layer == ControlLayer.OFFICIAL_APP_API && snapshot.spec.requiresOfficialOAuth) {
                    StatusPill(text = "Not Connected", color = AuraAmberGold)
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Permission Manager
        Text(
            text = "Permissions & Requirements",
            color = ChatGptTextPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 13.5.sp
        )
        Spacer(modifier = Modifier.height(6.dp))
        if (snapshot.spec.requiredPermissions.isEmpty() && !snapshot.spec.requiresAccessibility && !snapshot.spec.requiresNotificationAccess) {
            Text(
                text = "No extra runtime permissions required.",
                color = ChatGptTextMuted,
                fontSize = 12.sp
            )
        } else {
            snapshot.spec.requiredPermissions.forEach { perm ->
                val granted = perm in snapshot.grantedPermissions
                PermissionStatusRow(
                    label = perm.substringAfterLast('.'),
                    ready = granted
                )
            }
            if (snapshot.spec.requiresAccessibility) {
                PermissionStatusRow(
                    label = "Accessibility Service",
                    ready = snapshot.accessibilityReady
                )
            }
            if (snapshot.spec.requiresNotificationAccess) {
                PermissionStatusRow(
                    label = "Notification Access",
                    ready = snapshot.notificationAccessReady
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (snapshot.missingPermissions.isNotEmpty()) {
                    OutlinedButton(onClick = onOpenAppSettings) {
                        Text("App Permissions", fontSize = 11.5.sp)
                    }
                }
                if (snapshot.spec.requiresAccessibility && !snapshot.accessibilityReady) {
                    OutlinedButton(onClick = onOpenAccessibility) {
                        Text("Enable Accessibility", fontSize = 11.5.sp)
                    }
                }
                if (snapshot.spec.requiresNotificationAccess && !snapshot.notificationAccessReady) {
                    OutlinedButton(onClick = onOpenNotificationAccess) {
                        Text("Notification Access", fontSize = 11.5.sp)
                    }
                }
            }
        }

        // Connected MCP Server tools & actions
        if (mcpState != null) {
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "MCP Connector (${mcpState.tools.size} tools)",
                    color = ChatGptTextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onSyncMcp(mcpState.config.id) }) {
                        Text("Sync Now", color = themePrimary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    }
                    TextButton(onClick = { onRemoveMcp(mcpState.config.id) }) {
                        Text("Remove", color = AuraAlertRed, fontSize = 11.5.sp)
                    }
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = ChatGptCard
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = "Endpoint: ${mcpState.config.url}",
                        color = ChatGptTextSecondary,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Bearer Auth: ${McpClientManager.redactBearerToken(mcpState.config.bearerToken)}",
                        color = ChatGptTextMuted,
                        fontSize = 11.sp
                    )
                }
            }
            if (mcpState.tools.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                mcpState.tools.take(12).forEach { tool ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = ChatGptCard
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = tool.remoteName,
                                color = ChatGptTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                            if (tool.description.isNotBlank()) {
                                Text(
                                    text = tool.description,
                                    color = ChatGptTextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        // Universal App Controller Saved Workflows
        if (snapshot.spec.id == "universal_controller") {
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Saved App Workflows (${workflows.size})",
                    color = ChatGptTextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp
                )
                if (workflows.isNotEmpty()) {
                    TextButton(onClick = onClearWorkflows) {
                        Text("Clear", color = ChatGptTextMuted, fontSize = 11.5.sp)
                    }
                }
            }
            if (workflows.isEmpty()) {
                Text(
                    text = "Successful Universal App Controller actions are remembered here automatically.",
                    color = ChatGptTextMuted,
                    fontSize = 12.sp
                )
            } else {
                workflows.take(6).forEach { wf ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = ChatGptCard
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "${wf.appName} • ${wf.goalPattern}",
                                color = ChatGptTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                            Text(
                                text = "${wf.stepsSummary} (${wf.successCount}x)",
                                color = ChatGptTextMuted,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Execution History
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Execution History (${snapshot.executionCount})",
                color = ChatGptTextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 13.5.sp
            )
            if (snapshot.recentExecutions.isNotEmpty()) {
                TextButton(onClick = onClearHistory) {
                    Text("Clear", color = ChatGptTextMuted, fontSize = 11.5.sp)
                }
            }
        }
        if (snapshot.recentExecutions.isEmpty()) {
            Text(
                text = "No executions logged yet for this plugin.",
                color = ChatGptTextMuted,
                fontSize = 12.sp
            )
        } else {
            snapshot.recentExecutions.forEach { entry ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = ChatGptCard
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = when {
                                entry.verified -> Icons.Default.CheckCircle
                                entry.success -> Icons.Default.Schedule
                                else -> Icons.Default.ErrorOutline
                            },
                            contentDescription = null,
                            tint = when {
                                entry.verified -> ChatGptAccentGreen
                                entry.success -> AuraAmberGold
                                else -> AuraAlertRed
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${entry.toolName} (${entry.layerUsed})",
                                color = ChatGptTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                            Text(
                                text = entry.summary,
                                color = ChatGptTextMuted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = "${entry.durationMs}ms • ${timeFmt.format(Date(entry.timestampMs))}",
                            color = ChatGptTextMuted,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionStatusRow(label: String, ready: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (ready) Icons.Default.CheckCircle else Icons.Default.WarningAmber,
            contentDescription = null,
            tint = if (ready) ChatGptAccentGreen else AuraAmberGold,
            modifier = Modifier.size(15.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            color = ChatGptTextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = if (ready) "Ready" else "Missing",
            color = if (ready) ChatGptAccentGreen else AuraAmberGold,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.5.sp
        )
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = color.copy(alpha = 0.16f)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

private fun healthBadge(status: PluginHealthStatus): Pair<String, Color> = when (status) {
    PluginHealthStatus.HEALTHY -> "Healthy" to ChatGptAccentGreen
    PluginHealthStatus.NEEDS_PERMISSION -> "Needs Setup" to AuraAmberGold
    PluginHealthStatus.APP_NOT_INSTALLED -> "App Missing" to Color(0xFF94A3B8)
    PluginHealthStatus.OAUTH_NOT_CONFIGURED -> "Intent Only" to AuraElectricBlue
    PluginHealthStatus.DEGRADED -> "Degraded" to AuraAmberGold
    PluginHealthStatus.DISABLED -> "Disabled" to AuraAlertRed
}

private fun iconForPlugin(iconKey: String): ImageVector = when (iconKey) {
    "whatsapp" -> Icons.AutoMirrored.Filled.Chat
    "phone" -> Icons.Default.Phone
    "calendar" -> Icons.Default.CalendarMonth
    "device" -> Icons.Default.DevicesOther
    "universal" -> Icons.Default.AutoFixHigh
    "files" -> Icons.Default.FolderOpen
    "browser" -> Icons.Default.Public
    "youtube" -> Icons.Default.PlayCircleOutline
    "instagram" -> Icons.Default.PhotoCamera
    "gmail" -> Icons.Default.Email
    "video" -> Icons.Default.MovieCreation
    "mcp" -> Icons.Default.Hub
    else -> Icons.Default.Extension
}

@Composable
private fun AddMcpServerDialog(
    themePrimary: Color,
    onDismiss: () -> Unit,
    onConnect: suspend (name: String, url: String, token: String) -> Result<McpServerRuntimeState>
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var bearerToken by remember { mutableStateOf("") }
    var isSyncing by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!isSyncing) onDismiss() },
        containerColor = ChatGptSidebar,
        titleContentColor = ChatGptTextPrimary,
        textContentColor = ChatGptTextSecondary,
        title = {
            Text("Connect MCP Server", fontWeight = FontWeight.Bold, fontSize = 17.sp)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Add a Streamable HTTP MCP JSON-RPC 2.0 server to discover and run external tools inside ISHA.",
                    color = ChatGptTextMuted,
                    fontSize = 12.sp
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; errorMsg = null },
                    label = { Text("Server Name (e.g. GitHub MCP)") },
                    singleLine = true,
                    enabled = !isSyncing,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; errorMsg = null },
                    label = { Text("Endpoint URL (https://.../mcp)") },
                    singleLine = true,
                    enabled = !isSyncing,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = bearerToken,
                    onValueChange = { bearerToken = it; errorMsg = null },
                    label = { Text("Bearer Token (Optional)") },
                    singleLine = true,
                    enabled = !isSyncing,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg.orEmpty(),
                        color = AuraAlertRed,
                        fontSize = 11.5.sp
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    scope.launch {
                        isSyncing = true
                        errorMsg = null
                        val res = onConnect(name, url, bearerToken)
                        isSyncing = false
                        if (res.isSuccess) {
                            onDismiss()
                        } else {
                            errorMsg = res.exceptionOrNull()?.message ?: "Failed to sync MCP server"
                        }
                    }
                },
                enabled = !isSyncing && name.isNotBlank() && url.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = themePrimary)
            ) {
                if (isSyncing) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Syncing...", color = Color.White)
                } else {
                    Text("Connect & Sync", color = Color.White)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSyncing) {
                Text("Cancel", color = ChatGptTextMuted)
            }
        }
    )
}

private fun openAppPermissionsSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}

private fun openAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}

private fun openNotificationAccessSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}
