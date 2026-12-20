package com.aura.assistant.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import com.aura.assistant.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.aura.assistant.auth.UserProfile
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.ChatSession
import com.aura.assistant.data.MessageRole
import com.aura.assistant.ui.theme.*
import java.text.SimpleDateFormat
import java.util.*

// ── 1. ISHA TopBar ────────────────────────────────────────────────────────────
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IshaTopBar(
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
    onActionPositioned: ((Offset) -> Unit)? = null
) {
    val infiniteTransition = rememberInfiniteTransition(label = "TopBarOnlinePulse")
    val dotAlpha by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dotAlpha"
    )
    val dotScale by infiniteTransition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dotScale"
    )

    TopAppBar(
        modifier = modifier,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = ChatGptBackground,
            titleContentColor = ChatGptTextPrimary,
            navigationIconContentColor = ChatGptTextPrimary,
            actionIconContentColor = ChatGptTextPrimary
        ),
        navigationIcon = {
            Surface(
                color = ChatGptCard,
                shape = CircleShape,
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .padding(start = 12.dp)
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onOpenDrawer)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Menu,
                        contentDescription = "Open Sidebar",
                        tint = ChatGptTextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        },
        title = {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = ChatGptCard,
                    shape = RoundedCornerShape(20.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "ISHA 2.0",
                            style = AuraTypography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = ChatGptTextPrimary
                            )
                        )
                        Spacer(modifier = Modifier.width(7.dp))
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .graphicsLayer {
                                    scaleX = dotScale
                                    scaleY = dotScale
                                    alpha = dotAlpha
                                }
                                .clip(CircleShape)
                                .background(ChatGptAccentGreen)
                        )
                    }
                }
            }
        },
        actions = {
            var iconRotation by remember { mutableStateOf(0f) }
            val animatedRotation by animateFloatAsState(
                targetValue = iconRotation,
                animationSpec = tween(durationMillis = 800, easing = FastOutSlowInEasing),
                label = "newChatLotusSpin"
            )

            Surface(
                color = ChatGptCard,
                shape = CircleShape,
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .padding(end = 12.dp)
                    .size(38.dp)
                    .clip(CircleShape)
                    .onGloballyPositioned { coordinates ->
                        val bounds = coordinates.boundsInRoot()
                        onActionPositioned?.invoke(bounds.center)
                    }
                    .clickable {
                        iconRotation += 720f
                        onNewChat()
                    }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_isha_logo_master),
                        contentDescription = "New Chat",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(24.dp)
                            .graphicsLayer {
                                rotationZ = animatedRotation
                            }
                    )
                }
            }
        }
    )
}

// ── 2. ISHA Navigation Drawer ─────────────────────────────────────────────────
@Composable
fun IshaDrawer(
    sessions: List<ChatSession>,
    activeSessionId: String,
    onSelectSession: (String) -> Unit,
    onNewChat: () -> Unit,
    onOpenDot: () -> Unit = {},
    dotName: String = "Dot",
    dotUnreadCount: Int = 0,
    onRenameSession: (String, String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onClearAllChats: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenApiKeyEntry: () -> Unit = {},
    onOpenPluginStore: () -> Unit = {},
    userProfile: UserProfile = UserProfile(),
    onLogout: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var searchQuery by remember { mutableStateOf("") }
    var sessionToRename by remember { mutableStateOf<ChatSession?>(null) }
    var renameText by remember { mutableStateOf("") }

    val filteredSessions = remember(sessions, searchQuery) {
        if (searchQuery.isBlank()) sessions
        else sessions.filter { it.title.contains(searchQuery, ignoreCase = true) }
    }

    // Grouping by date
    val now = System.currentTimeMillis()
    val oneDay = 24 * 60 * 60 * 1000L
    val todaySessions = filteredSessions.filter { now - it.updatedAt < oneDay }
    val yesterdaySessions = filteredSessions.filter { (now - it.updatedAt) in oneDay until (2 * oneDay) }
    val olderSessions = filteredSessions.filter { now - it.updatedAt >= (2 * oneDay) }

    Surface(
        modifier = modifier
            .fillMaxHeight()
            .width(310.dp),
        color = ChatGptSidebar
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 16.dp, bottom = 12.dp, start = 12.dp, end = 12.dp)
        ) {
            // New Chat Button
            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(24.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onNewChat)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        tint = ChatGptTextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "New chat",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.Medium,
                            fontSize = 15.sp
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Proactive Dot Companion Entry
            Surface(
                color = ChatGptCard.copy(alpha = 0.7f),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, ChatGptBorderSubtle),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenDot)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Cloud,
                        contentDescription = null,
                        tint = ChatGptAccentCyan,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = dotName,
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.Medium,
                            fontSize = 14.sp
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    if (dotUnreadCount > 0) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(ChatGptAccentGreen),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = dotUnreadCount.coerceAtMost(9).toString(),
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Search input
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = {
                    Text(
                        text = "Search chats...",
                        color = ChatGptTextMuted,
                        fontSize = 13.sp
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Search",
                        tint = ChatGptTextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ChatGptCard.copy(alpha = 0.5f),
                    unfocusedContainerColor = ChatGptCard.copy(alpha = 0.5f),
                    focusedBorderColor = ChatGptBorder,
                    unfocusedBorderColor = ChatGptBorderSubtle,
                    focusedTextColor = ChatGptTextPrimary,
                    unfocusedTextColor = ChatGptTextPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Chat History Section List
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (todaySessions.isNotEmpty()) {
                    item { DrawerSectionHeader("Today") }
                    items(todaySessions, key = { it.id }) { session ->
                        DrawerSessionRow(
                            session = session,
                            isActive = session.id == activeSessionId,
                            onClick = { onSelectSession(session.id) },
                            onRename = {
                                sessionToRename = session
                                renameText = session.title
                            },
                            onDelete = { onDeleteSession(session.id) }
                        )
                    }
                }

                if (yesterdaySessions.isNotEmpty()) {
                    item { DrawerSectionHeader("Yesterday") }
                    items(yesterdaySessions, key = { it.id }) { session ->
                        DrawerSessionRow(
                            session = session,
                            isActive = session.id == activeSessionId,
                            onClick = { onSelectSession(session.id) },
                            onRename = {
                                sessionToRename = session
                                renameText = session.title
                            },
                            onDelete = { onDeleteSession(session.id) }
                        )
                    }
                }

                if (olderSessions.isNotEmpty()) {
                    item { DrawerSectionHeader("Previous 7 Days & Older") }
                    items(olderSessions, key = { it.id }) { session ->
                        DrawerSessionRow(
                            session = session,
                            isActive = session.id == activeSessionId,
                            onClick = { onSelectSession(session.id) },
                            onRename = {
                                sessionToRename = session
                                renameText = session.title
                            },
                            onDelete = { onDeleteSession(session.id) }
                        )
                    }
                }
            }

            HorizontalDivider(color = ChatGptBorderSubtle, thickness = 1.dp, modifier = Modifier.padding(vertical = 10.dp))

            // ── Drawer Footer Items ────────────────────────────────────────────
            // ISHA Plugins Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenPluginStore)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(ChatGptCard)
                        .border(1.dp, ChatGptBorder, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Extension,
                        contentDescription = "ISHA Plugins",
                        tint = Color(0xFF38BDF8),
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ISHA Plugins",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontSize = 14.sp
                        )
                    )
                    Text(
                        text = "App connectors & automation",
                        style = AuraTypography.bodyMedium.copy(
                            color = ChatGptTextMuted,
                            fontSize = 11.sp
                        )
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForwardIos,
                    contentDescription = null,
                    tint = ChatGptTextSecondary,
                    modifier = Modifier.size(14.dp)
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Gemini API Key Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenApiKeyEntry)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(ChatGptCard)
                        .border(1.dp, ChatGptBorder, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Key,
                        contentDescription = "API Key",
                        tint = ChatGptAccentGreen,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ISHA API Key",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontSize = 14.sp
                        )
                    )
                    Text(
                        text = "Manage AI model key",
                        style = AuraTypography.bodyMedium.copy(
                            color = ChatGptTextMuted,
                            fontSize = 11.sp
                        )
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForwardIos,
                    contentDescription = null,
                    tint = ChatGptTextSecondary,
                    modifier = Modifier.size(14.dp)
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Settings Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenSettings)
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(ChatGptAccentGreen),
                    contentAlignment = Alignment.Center
                ) {
                    Text("I", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ISHA Settings",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontSize = 14.sp
                        )
                    )
                    Text(
                        text = "ISHA Neural Engine • Native",
                        style = AuraTypography.bodyMedium.copy(
                            color = ChatGptTextMuted,
                            fontSize = 11.sp
                        )
                    )
                }
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Settings",
                    tint = ChatGptTextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            // User Profile & Logout Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(userProfile.avatarColorHex)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = userProfile.avatarInitial,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = userProfile.name,
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = userProfile.email.ifBlank { "Personal Profile" },
                        style = AuraTypography.bodyMedium.copy(
                            color = ChatGptTextMuted,
                            fontSize = 11.sp
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onLogout,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Logout,
                        contentDescription = "Sign Out",
                        tint = Color(0xFFFF5252),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }

    // Rename Dialog
    if (sessionToRename != null) {
        AlertDialog(
            onDismissRequest = { sessionToRename = null },
            title = { Text("Rename Chat", color = ChatGptTextPrimary) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = ChatGptTextPrimary,
                        unfocusedTextColor = ChatGptTextPrimary
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val session = sessionToRename
                        if (session != null && renameText.isNotBlank()) {
                            onRenameSession(session.id, renameText)
                        }
                        sessionToRename = null
                    }
                ) {
                    Text("Save", color = ChatGptAccentGreen)
                }
            },
            dismissButton = {
                TextButton(onClick = { sessionToRename = null }) {
                    Text("Cancel", color = ChatGptTextSecondary)
                }
            },
            containerColor = ChatGptCard
        )
    }
}

@Composable
private fun DrawerSectionHeader(title: String) {
    Text(
        text = title,
        style = AuraTypography.bodyMedium.copy(
            color = ChatGptTextMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        ),
        modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp)
    )
}


@Composable
private fun DrawerSessionRow(
    session: ChatSession,
    isActive: Boolean,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = if (isActive) ChatGptCard else Color.Transparent,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.ChatBubbleOutline,
                contentDescription = null,
                tint = if (isActive) ChatGptTextPrimary else ChatGptTextMuted,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = session.title,
                style = AuraTypography.bodyMedium.copy(
                    color = if (isActive) ChatGptTextPrimary else ChatGptTextSecondary,
                    fontSize = 13.sp,
                    fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Options",
                        tint = ChatGptTextMuted,
                        modifier = Modifier.size(16.dp)
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    modifier = Modifier.background(ChatGptCard)
                ) {
                    DropdownMenuItem(
                        text = { Text("Rename", color = ChatGptTextPrimary, fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Default.Edit, null, tint = ChatGptTextPrimary, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Delete", color = Color(0xFFFF5252), fontSize = 13.sp) },
                        leadingIcon = { Icon(Icons.Default.Delete, null, tint = Color(0xFFFF5252), modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        }
                    )
                }
            }
        }
    }
}

// ── Thinking Indicator & Streaming Cursor ─────────────────────────────────────
@Composable
fun IshaThinkingIndicator(modifier: Modifier = Modifier) {
    val text = "Thinking..."
    val infiniteTransition = rememberInfiniteTransition(label = "ThinkingWave")
    val phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = text.length.toFloat() + 2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ThinkingPhase"
    )

    Row(
        modifier = modifier.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        text.forEachIndexed { index, char ->
            val dist = kotlin.math.abs(phase - index.toFloat())
            val alpha = (1.0f - (dist / 2.2f).coerceIn(0f, 1f)) * 0.75f + 0.25f
            Text(
                text = char.toString(),
                style = AuraTypography.bodyLarge.copy(
                    color = ChatGptTextSecondary.copy(alpha = alpha),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            )
        }
    }
}

@Composable
fun StreamingCursor(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "cursor")
    val alpha by transition.animateFloat(
        initialValue = 0.0f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(500, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "cursorAlpha"
    )
    Box(
        modifier = modifier
            .size(width = 3.dp, height = 15.dp)
            .clip(RoundedCornerShape(1.5.dp))
            .background(ChatGptAccentGreen.copy(alpha = alpha))
    )
}

// ── 2b. ChatGPT-style Live Tool Execution Step Pill ──────────────────────────
@Composable
fun ToolExecutionStepPill(
    message: ChatMessage,
    textScale: Float = 1.0f,
    modifier: Modifier = Modifier
) {
    val toolName = (message.toolName ?: "action").lowercase()
    var expanded by remember { mutableStateOf(false) }

    val icon: ImageVector = when {
        toolName.contains("flashlight") || toolName.contains("torch") -> Icons.Default.FlashlightOn
        toolName.contains("whatsapp") -> Icons.Outlined.Chat
        toolName.contains("app") -> Icons.Outlined.Apps
        toolName.contains("volume") -> Icons.Outlined.VolumeUp
        toolName.contains("brightness") -> Icons.Outlined.BrightnessMedium
        toolName.contains("wifi") -> Icons.Outlined.Wifi
        toolName.contains("bluetooth") -> Icons.Outlined.Bluetooth
        toolName.contains("remote") || toolName.contains("device") -> Icons.Outlined.Devices
        toolName.contains("call") || toolName.contains("phone") -> Icons.Outlined.Call
        toolName.contains("sms") || toolName.contains("message") -> Icons.Outlined.Send
        toolName.contains("alarm") || toolName.contains("timer") -> Icons.Outlined.Alarm
        toolName.contains("battery") -> Icons.Outlined.BatteryChargingFull
        toolName.contains("search") -> Icons.Outlined.Search
        else -> Icons.Outlined.CheckCircle
    }

    val title = when (toolName) {
        "toggle_flashlight" -> "Flashlight"
        "open_app" -> "Open App"
        "dispatch_remote_command" -> "Cross-Device Task"
        "set_volume" -> "Volume"
        "set_brightness" -> "Brightness"
        "toggle_wifi" -> "Wi-Fi"
        "toggle_bluetooth" -> "Bluetooth"
        "chat_on_whatsapp", "send_whatsapp" -> "WhatsApp"
        "set_alarm", "create_alarm" -> "Alarm"
        "set_timer" -> "Timer"
        "get_battery_status" -> "Battery Check"
        "make_call" -> "Phone Call"
        "take_screenshot" -> "Screenshot"
        "get_current_time" -> "Live Time"
        "get_storage_space" -> "Storage Space"
        "check_device_health" -> "Device Health"
        "get_location" -> "Location"
        "read_notifications" -> "Notifications"
        "type_message", "type_text" -> "Type Message"
        "autonomous_ui_action" -> "Screen Action"
        "find_and_tap" -> "Tap on Screen"
        "read_screen_text" -> "Read Screen"
        else -> toolName.replace('_', ' ').split(" ").joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
    }

    val resultSummary = (message.toolResult ?: message.text).trim()

    val isRunning = message.isStreaming
    val isError = !isRunning && (
        resultSummary.contains("error", ignoreCase = true) ||
        resultSummary.contains("fail", ignoreCase = true) ||
        resultSummary.contains("not found", ignoreCase = true) ||
        resultSummary.contains("nahi mila", ignoreCase = true) ||
        resultSummary.contains("nhi mila", ignoreCase = true) ||
        resultSummary.contains("nahi ho paya", ignoreCase = true) ||
        resultSummary.contains("nhi ho paya", ignoreCase = true) ||
        resultSummary.contains("timeout", ignoreCase = true) ||
        resultSummary.contains("denied", ignoreCase = true) ||
        resultSummary.contains("rejected", ignoreCase = true) ||
        resultSummary.contains("unsupported", ignoreCase = true) ||
        resultSummary.contains("unavailable", ignoreCase = true)
    )
    val statusText = when {
        isRunning -> "⏳ Running..."
        isError -> "✗ Failed"
        else -> "✓ Completed"
    }
    val statusBg = when {
        isRunning -> Color(0xFF2E2412)
        isError -> Color(0xFF3B1818)
        else -> Color(0xFF132F20)
    }
    val statusTint = when {
        isRunning -> Color(0xFFF6AD55)
        isError -> Color(0xFFEF4444)
        else -> ChatGptAccentGreen
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.Start
    ) {
        Surface(
            color = Color(0xFF1B1B1F),
            shape = RoundedCornerShape(12.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF2E2E36)),
            modifier = Modifier.clickable { expanded = !expanded }
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = statusTint,
                        modifier = Modifier.size((16 * textScale).dp)
                    )
                    Text(
                        text = title,
                        style = AuraTypography.bodySmall.copy(
                            color = ChatGptTextPrimary,
                            fontSize = (12 * textScale).sp,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(statusBg)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = statusText,
                            maxLines = 1,
                            softWrap = false,
                            style = AuraTypography.labelSmall.copy(
                                color = statusTint,
                                fontSize = (10 * textScale).sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        )
                    }
                }
                if ((expanded || isRunning) && resultSummary.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = resultSummary,
                        style = AuraTypography.bodySmall.copy(
                            color = ChatGptTextSecondary,
                            fontSize = (11 * textScale).sp
                        ),
                        modifier = Modifier.padding(start = 24.dp)
                    )
                }
            }
        }
    }
}

// ── 2c. ChatGPT-style Collapsible Tool Group Accordion ───────────────────────
@Composable
fun CollapsibleToolGroup(
    tools: List<ChatMessage>,
    textSize: String = "Default",
    modifier: Modifier = Modifier
) {
    if (tools.isEmpty()) return
    val textScale = when (textSize) {
        "Small" -> 0.85f
        "Large" -> 1.25f
        else -> 1.0f
    }

    if (tools.size == 1) {
        ToolExecutionStepPill(message = tools.first(), textScale = textScale, modifier = modifier)
        return
    }

    val isAnyRunning = tools.any { it.isStreaming }
    val errorCount = tools.count { msg ->
        val result = (msg.toolResult ?: msg.text).trim()
        !msg.isStreaming && (
            result.contains("error", ignoreCase = true) ||
            result.contains("fail", ignoreCase = true) ||
            result.contains("denied", ignoreCase = true) ||
            result.contains("unavailable", ignoreCase = true)
        )
    }
    val successCount = tools.size - errorCount

    var manuallyExpanded by remember { mutableStateOf<Boolean?>(null) }
    val isExpanded = manuallyExpanded ?: isAnyRunning

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Surface(
            color = Color(0xFF16161A),
            shape = RoundedCornerShape(12.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF282830)),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { manuallyExpanded = !isExpanded }
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(if (isAnyRunning) Color(0xFF2E2412) else Color(0xFF132F20)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isAnyRunning) Icons.Outlined.Build else Icons.Outlined.CheckCircle,
                                contentDescription = null,
                                tint = if (isAnyRunning) Color(0xFFF6AD55) else ChatGptAccentGreen,
                                modifier = Modifier.size(14.dp)
                            )
                        }

                        val firstTime = tools.minOfOrNull { it.timestamp } ?: 0L
                        val lastTime = tools.maxOfOrNull { it.timestamp } ?: 0L
                        val elapsedSec = maxOf(1L, (lastTime - firstTime) / 1000L)
                        val durationStr = if (elapsedSec < 60) "${elapsedSec}s" else "${elapsedSec / 60}m ${elapsedSec % 60}s"

                        Column {
                            val headerTitle = if (isAnyRunning) {
                                val currentTool = tools.lastOrNull { it.isStreaming }?.toolName?.replace('_', ' ') ?: "actions"
                                "Working on $currentTool..."
                            } else {
                                "Worked for $durationStr"
                            }
                            Text(
                                text = headerTitle,
                                style = AuraTypography.labelMedium.copy(
                                    color = ChatGptTextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = (13.5 * textScale).sp
                                )
                            )
                            val statusSubtitle = if (isAnyRunning) {
                                "${tools.count { !it.isStreaming }}/${tools.size} completed"
                            } else if (errorCount == 0) {
                                "All ${tools.size} actions completed"
                            } else {
                                "$successCount passed, $errorCount issues"
                            }
                            Text(
                                text = statusSubtitle,
                                style = AuraTypography.bodySmall.copy(
                                    color = if (errorCount > 0 && !isAnyRunning) Color(0xFFEF4444) else ChatGptTextSecondary,
                                    fontSize = (11 * textScale).sp
                                )
                            )
                        }
                    }

                    Icon(
                        imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = if (isExpanded) "Collapse" else "Expand",
                        tint = ChatGptTextMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }

                AnimatedVisibility(
                    visible = isExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(
                        modifier = Modifier.padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        tools.forEach { toolMsg ->
                            ToolExecutionStepPill(
                                message = toolMsg,
                                textScale = textScale * 0.95f
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── 3. ChatGPT Message Bubble / Markdown Item ────────────────────────────────
@Composable
fun ChatMessageItem(
    message: ChatMessage,
    onSpeak: (String) -> Unit,
    onRegenerate: () -> Unit,
    onEditPrompt: ((String) -> Unit)? = null,
    textSize: String = "Default",
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isUser = message.role == MessageRole.USER
    val isTool = message.role == MessageRole.TOOL
    val textScale = when (textSize) {
        "Small" -> 0.85f
        "Large" -> 1.25f
        else -> 1.0f
    }

    val coroutineScope = rememberCoroutineScope()
    var isCopied by remember { mutableStateOf(false) }

    if (isTool) {
        ToolExecutionStepPill(message = message, textScale = textScale, modifier = modifier)
        return
    }

    // Do not render empty assistant bubbles when stopped/not streaming
    if (!isUser && !message.isStreaming && message.text.isBlank()) {
        return
    }

    if (isUser) {
        // Right-aligned User Bubble with optional Edit button
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.Bottom
        ) {
            if (onEditPrompt != null && message.text.isNotBlank() && message.text != "Attached image") {
                IconButton(
                    onClick = { onEditPrompt(message.text) },
                    modifier = Modifier
                        .size(32.dp)
                        .padding(end = 4.dp, bottom = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "Edit message",
                        tint = ChatGptTextSecondary.copy(alpha = 0.5f),
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            Surface(
                color = Color.Transparent,
                shape = RoundedCornerShape(
                    topStart = 20.dp,
                    topEnd = 20.dp,
                    bottomStart = 20.dp,
                    bottomEnd = 4.dp
                ),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF2E323D)),
                modifier = Modifier
                    .widthIn(max = 295.dp)
                    .background(
                        brush = Brush.verticalGradient(
                            listOf(Color(0xFF252730), Color(0xFF1B1C22))
                        ),
                        shape = RoundedCornerShape(
                            topStart = 20.dp,
                            topEnd = 20.dp,
                            bottomStart = 20.dp,
                            bottomEnd = 4.dp
                        )
                    )
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (!message.imageUri.isNullOrBlank()) {
                        AttachedImageThumbnail(
                            uriString = message.imageUri,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 200.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                        if (message.text.isNotBlank() && message.text != "Attached image") {
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                    }
                    if (message.text.isNotBlank() && (message.text != "Attached image" || message.imageUri.isNullOrBlank())) {
                        Text(
                            text = message.text,
                            style = AuraTypography.bodyLarge.copy(
                                color = ChatGptTextPrimary,
                                fontSize = (15 * textScale).sp,
                                lineHeight = (22 * textScale).sp
                            )
                        )
                    }
                }
            }
        }
    } else {
        // Left-aligned Assistant Message (Authentic ChatGPT Clean Layout)
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
        ) {
            if (message.isStreaming && message.text.isBlank()) {
                IshaThinkingIndicator()
            } else {
                SelectionContainer {
                    RenderMarkdownText(text = message.text, textScale = textScale)
                }

                if (message.isStreaming) {
                    Spacer(modifier = Modifier.height(4.dp))
                    StreamingCursor()
                }
            }

            // Perplexity-style Live Source Citations Row
            val sources = remember(message.text) { extractMarkdownCitations(message.text) }
            if (sources.isNotEmpty() && !message.isStreaming) {
                SourcesCitationsRow(sources = sources) { url ->
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        Toast.makeText(context, "Could not open link", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            // Action Buttons Row (Copy, Read Aloud, Regenerate)
            if (!message.isStreaming && message.text.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Copy button with animated checkmark confirmation
                    IconButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("ISHA Message", message.text))
                            Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                            isCopied = true
                            coroutineScope.launch {
                                delay(2000L)
                                isCopied = false
                            }
                        },
                        modifier = Modifier.size(if (isCopied) 56.dp else 24.dp)
                    ) {
                        AnimatedContent(targetState = isCopied, label = "CopyAnim") { copied ->
                            if (copied) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(ChatGptAccentGreen.copy(alpha = 0.15f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = "Copied",
                                        tint = ChatGptAccentGreen,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(
                                        text = "Copied",
                                        color = ChatGptAccentGreen,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = "Copy",
                                    tint = ChatGptTextMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    // Read Aloud (TTS)
                    IconButton(
                        onClick = { onSpeak(message.text) },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VolumeUp,
                            contentDescription = "Read Aloud",
                            tint = ChatGptTextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    // Regenerate
                    IconButton(
                        onClick = onRegenerate,
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Regenerate",
                            tint = ChatGptTextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

// ── Markdown Parser & Formatter ──────────────────────────────────────────────
private val MD_LINK_REGEX = Regex("""\[([^\]]+)\]\((https?://[^\s\)]+)\)""")
private val RAW_URL_REGEX = Regex("""https?://[^\s\),]+""")

private sealed interface MarkdownBlock {
    data class Heading1(val text: String) : MarkdownBlock
    data class Heading2(val text: String) : MarkdownBlock
    data class Bullet(val text: String) : MarkdownBlock
    data class Body(val text: String) : MarkdownBlock
    data class Code(val code: String) : MarkdownBlock
    data object SpacerLine : MarkdownBlock
}

private fun parseMarkdownBlocks(text: String): List<MarkdownBlock> {
    val lines = text.split("\n")
    val blocks = ArrayList<MarkdownBlock>(lines.size)
    var inCodeBlock = false
    val codeBlockBuilder = StringBuilder()

    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.startsWith("```")) {
            if (inCodeBlock) {
                blocks.add(MarkdownBlock.Code(codeBlockBuilder.toString()))
                codeBlockBuilder.clear()
                inCodeBlock = false
            } else {
                inCodeBlock = true
                codeBlockBuilder.clear()
            }
            continue
        }
        if (inCodeBlock) {
            codeBlockBuilder.append(line).append("\n")
            continue
        }
        when {
            trimmed.startsWith("# ") -> blocks.add(MarkdownBlock.Heading1(trimmed.removePrefix("# ").trim()))
            trimmed.startsWith("## ") -> blocks.add(MarkdownBlock.Heading2(trimmed.removePrefix("## ").trim()))
            trimmed.startsWith("- ") || trimmed.startsWith("* ") ->
                blocks.add(MarkdownBlock.Bullet(cleanInlineMarkdown(trimmed.substring(2))))
            trimmed.isNotBlank() -> blocks.add(MarkdownBlock.Body(cleanInlineMarkdown(trimmed)))
            else -> blocks.add(MarkdownBlock.SpacerLine)
        }
    }
    if (inCodeBlock && codeBlockBuilder.isNotEmpty()) {
        blocks.add(MarkdownBlock.Code(codeBlockBuilder.toString()))
    }
    return blocks
}

@Composable
fun RenderMarkdownText(text: String, textScale: Float = 1.0f) {
    val context = LocalContext.current
    val blocks = remember(text) { parseMarkdownBlocks(text) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (block in blocks) {
            when (block) {
                is MarkdownBlock.Code -> CodeBlockCard(code = block.code, onCopy = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Code", block.code))
                    Toast.makeText(context, "Code copied", Toast.LENGTH_SHORT).show()
                })
                is MarkdownBlock.Heading1 -> Text(
                    text = block.text,
                    style = AuraTypography.headlineMedium.copy(
                        color = ChatGptTextPrimary,
                        fontSize = (18 * textScale).sp,
                        fontWeight = FontWeight.Bold
                    )
                )
                is MarkdownBlock.Heading2 -> Text(
                    text = block.text,
                    style = AuraTypography.titleMedium.copy(
                        color = ChatGptTextPrimary,
                        fontSize = (16 * textScale).sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )
                is MarkdownBlock.Bullet -> Row(modifier = Modifier.padding(start = 4.dp)) {
                    Text(text = "• ", color = ChatGptAccentGreen, fontSize = (14 * textScale).sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = block.text,
                        style = AuraTypography.bodyLarge.copy(
                            color = ChatGptTextPrimary,
                            fontSize = (14 * textScale).sp,
                            lineHeight = (20 * textScale).sp
                        )
                    )
                }
                is MarkdownBlock.Body -> Text(
                    text = block.text,
                    style = AuraTypography.bodyLarge.copy(
                        color = ChatGptTextPrimary,
                        fontSize = (14 * textScale).sp,
                        lineHeight = (21 * textScale).sp
                    )
                )
                MarkdownBlock.SpacerLine -> Spacer(modifier = Modifier.height(4.dp))
            }
        }
    }
}

data class CitationSource(
    val title: String,
    val url: String,
    val domain: String
)

private fun extractMarkdownCitations(text: String): List<CitationSource> {
    if (text.isBlank()) return emptyList()
    val results = mutableListOf<CitationSource>()
    val seenUrls = mutableSetOf<String>()

    // 1. Matches markdown links: [Title](url)
    for (match in MD_LINK_REGEX.findAll(text)) {
        val title = match.groupValues[1].trim()
        val url = match.groupValues[2].trim()
        if (url.isNotBlank() && seenUrls.add(url)) {
            val domain = try {
                val host = java.net.URI(url).host ?: "Web"
                host.removePrefix("www.").removePrefix("m.")
            } catch (_: Exception) { "Web" }
            results.add(CitationSource(title = title, url = url, domain = domain))
        }
    }

    // 2. Matches standalone raw URLs if no markdown links found
    if (results.isEmpty()) {
        for (match in RAW_URL_REGEX.findAll(text)) {
            val url = match.value.trim()
            if (seenUrls.add(url)) {
                val domain = try {
                    val host = java.net.URI(url).host ?: "Web"
                    host.removePrefix("www.").removePrefix("m.")
                } catch (_: Exception) { "Web" }
                results.add(CitationSource(title = domain, url = url, domain = domain))
            }
        }
    }
    return results
}

@Composable
fun SourcesCitationsRow(
    sources: List<CitationSource>,
    onOpenUrl: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.padding(bottom = 6.dp)
        ) {
            Text(
                text = "⚡ SOURCES (${sources.size})",
                style = AuraTypography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp,
                    color = ChatGptTextMuted
                )
            )
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            items(sources) { source ->
                Surface(
                    color = Color(0xFF1E2028),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0xFF2E323D)),
                    modifier = Modifier.clickable { onOpenUrl(source.url) }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "🌐",
                            fontSize = 11.sp
                        )
                        Text(
                            text = source.domain.ifBlank { source.title }.take(22),
                            style = AuraTypography.bodySmall.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = ChatGptTextPrimary
                            )
                        )
                        Text(
                            text = "↗",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = ChatGptAccentGreen
                        )
                    }
                }
            }
        }
    }
}

private fun cleanInlineMarkdown(input: String): String {
    // Strip markdown links [Title](url) -> Title for clean inline reading
    val withoutLinks = input.replace(MD_LINK_REGEX, "$1")
    // Strip **bold** and `code` markers for clean reading
    return withoutLinks.replace("**", "").replace("`", "")
}

@Composable
private fun CodeBlockCard(code: String, onCopy: () -> Unit) {
    Surface(
        color = Color(0xFF141414),
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1E1E1E))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Code",
                    style = AuraTypography.labelSmall.copy(color = ChatGptTextMuted, fontSize = 11.sp)
                )
                Text(
                    text = "Copy code",
                    style = AuraTypography.labelSmall.copy(
                        color = ChatGptAccentGreen,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    modifier = Modifier.clickable(onClick = onCopy)
                )
            }
            Text(
                text = code.trimEnd(),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = Color(0xFFE6E6E6),
                lineHeight = 17.sp,
                modifier = Modifier.padding(12.dp)
            )
        }
    }
}


// ── 5. Ultra-Clean Minimal Empty State (ChatGPT / Gemini Style) ───────────────
@Composable
fun IshaEmptyState(
    onPromptClick: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val currentHour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val greeting = remember(currentHour) {
        when (currentHour) {
            in 5..11 -> "Good Morning, Boss ☀️"
            in 12..16 -> "Good Afternoon, Boss ⚡"
            in 17..21 -> "Good Evening, Boss 🌙"
            else -> "Good Night, Boss 🌌"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = greeting,
            style = AuraTypography.headlineMedium.copy(
                color = ChatGptTextPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.3.sp
            ),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "ISHA 2.0 Engine Active",
            style = AuraTypography.bodyMedium.copy(
                color = ChatGptTextMuted,
                fontSize = 13.sp,
                letterSpacing = 0.5.sp
            ),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

// ── 5. ChatGPT Capsule Bottom Input Bar ───────────────────────────────────────
// ── Thumbnail Image Loader ──────────────────────────────────────────────────
@Composable
fun AttachedImageThumbnail(
    uriString: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val bitmapState = produceState<Bitmap?>(initialValue = null, uriString) {
        value = withContext(Dispatchers.IO) {
            try {
                val uri = Uri.parse(uriString)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                        val maxDim = 800
                        val sample = maxOf(1, maxOf(info.size.width, info.size.height) / maxDim)
                        decoder.setTargetSampleSize(sample)
                    }
                } else {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }
    bitmapState.value?.let { bmp ->
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = "Attached Image",
            modifier = modifier,
            contentScale = ContentScale.Crop
        )
    }
}

// ── 5. ISHA Capsule Bottom Input Bar ──────────────────────────────────────────
@Composable
fun IshaBottomBar(
    onSendMessage: (String) -> Unit,
    onVoiceClick: () -> Unit,
    onStopGenerating: () -> Unit,
    onPlusClick: () -> Unit,
    isGenerating: Boolean,
    attachedMedia: com.aura.assistant.ui.contract.AttachedMedia? = null,
    onClearAttachment: () -> Unit = {},
    initialText: String = "",
    onTextConsumed: () -> Unit = {},
    effortMode: com.aura.assistant.brain.EffortMode = com.aura.assistant.brain.EffortMode.BALANCED,
    onCycleEffortMode: () -> Unit = {},
    applyNavBarPadding: Boolean = true,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }

    LaunchedEffect(initialText) {
        if (initialText.isNotBlank()) {
            text = initialText
            onTextConsumed()
        }
    }

    val activeMentionQuery = remember(text) {
        com.aura.assistant.brain.IshaUnifiedCommandHub.detectActiveMentionQuery(text)
    }
    val mentionSuggestions = remember(activeMentionQuery) {
        if (activeMentionQuery != null) {
            com.aura.assistant.brain.IshaUnifiedCommandHub.filterSuggestions(activeMentionQuery, context, limit = 7)
        } else {
            emptyList()
        }
    }
    val showSlashHint = remember(text) {
        com.aura.assistant.brain.IshaUnifiedCommandHub.isSlashMigrationHintVisible(text)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(ChatGptBackground)
            .let { if (applyNavBarPadding) it.navigationBarsPadding() else it }
            .imePadding()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        // Gemini-style `/` -> `@` discovery banner
        AnimatedVisibility(
            visible = showSlashHint && activeMentionQuery == null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, ChatGptAccentCyan.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clickable {
                        text = com.aura.assistant.brain.IshaUnifiedCommandHub.replaceLeadingSlashWithAt(text)
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.AlternateEmail,
                        contentDescription = null,
                        tint = ChatGptAccentCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "/ is now @ — Tap to pick tools, skills & plugins",
                        style = AuraTypography.bodySmall.copy(
                            color = ChatGptTextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "Use @",
                        style = AuraTypography.bodySmall.copy(
                            color = ChatGptAccentCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
            }
        }

        // Gemini-style unified `@` inline autocomplete drawer (Skills, Apps, Plugins, MCP)
        AnimatedVisibility(
            visible = activeMentionQuery != null && mentionSuggestions.isNotEmpty(),
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .padding(vertical = 4.dp)
                ) {
                    items(mentionSuggestions, key = { it.trigger }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    text = com.aura.assistant.brain.IshaUnifiedCommandHub.applyMentionSelection(text, item)
                                }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                color = when (item.category) {
                                    "Skill" -> ChatGptAccentCyan.copy(alpha = 0.14f)
                                    "MCP" -> Color(0xFFA855F7).copy(alpha = 0.16f)
                                    else -> ChatGptAccentGreen.copy(alpha = 0.14f)
                                },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = item.category,
                                    color = when (item.category) {
                                        "Skill" -> ChatGptAccentCyan
                                        "MCP" -> Color(0xFFD8B4FE)
                                        else -> ChatGptAccentGreen
                                    },
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "@${item.trigger}  •  ${item.title}",
                                    style = AuraTypography.bodyMedium.copy(
                                        color = ChatGptTextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.subtitle,
                                    style = AuraTypography.bodySmall.copy(
                                        color = ChatGptTextSecondary,
                                        fontSize = 11.sp
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
        // Attachment Thumbnail Preview Card (ChatGPT / Gemini style)
        if (attachedMedia != null) {
            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AttachedImageThumbnail(
                        uriString = attachedMedia.uri.toString(),
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(8.dp))
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = attachedMedia.name,
                            style = AuraTypography.bodyMedium.copy(
                                color = ChatGptTextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Ready to send with prompt",
                            style = AuraTypography.bodySmall.copy(
                                color = ChatGptAccentGreen,
                                fontSize = 11.sp
                            )
                        )
                    }
                    IconButton(
                        onClick = onClearAttachment,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Remove attachment",
                            tint = ChatGptTextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        val hasContent = text.isNotBlank() || attachedMedia != null
        val activeBorder = if (hasContent) {
            androidx.compose.foundation.BorderStroke(1.dp, ChatGptAccentGreen.copy(alpha = 0.55f))
        } else {
            androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder)
        }

        // Input pill bar
        Surface(
            color = ChatGptInputBubble,
            shape = RoundedCornerShape(26.dp),
            border = activeBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Plus '+' tools / attachment button
                IconButton(
                    onClick = onPlusClick,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Add Attachment",
                        tint = if (attachedMedia != null) ChatGptAccentGreen else ChatGptTextSecondary,
                        modifier = Modifier.size(21.dp)
                    )
                }

                // Compact Effort selector pill (Fast / Auto / Deep) inspired by ChatGPT
                val effortColor = when (effortMode) {
                    com.aura.assistant.brain.EffortMode.FAST -> ChatGptAccentGreen
                    com.aura.assistant.brain.EffortMode.DEEP -> ChatGptAccentCyan
                    else -> ChatGptTextSecondary
                }
                Surface(
                    color = effortColor.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, effortColor.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .padding(start = 2.dp, end = 2.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onCycleEffortMode() }
                ) {
                    Text(
                        text = effortMode.shortLabel,
                        color = effortColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.width(2.dp))

                // Text Input Field
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = {
                        Text(
                            text = if (attachedMedia != null) "Ask about this image..." else "Message ISHA (@ for skills)...",
                            color = ChatGptTextMuted,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedTextColor = ChatGptTextPrimary,
                        unfocusedTextColor = ChatGptTextPrimary
                    ),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        capitalization = KeyboardCapitalization.Sentences,
                        autoCorrectEnabled = true,
                        imeAction = ImeAction.Send
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (text.isNotBlank() || attachedMedia != null) {
                                onSendMessage(text)
                                text = ""
                            }
                        }
                    ),
                    maxLines = 4,
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 2.dp)
                        .onFocusChanged { focusState ->
                            if (focusState.isFocused) {
                                com.aura.assistant.MainActivity.instance?.ensureUnlockedForTextInput()
                            }
                        }
                )

                Spacer(modifier = Modifier.width(6.dp))

                // Dynamic Action Button (Headphones / Stop / Send)
                if (isGenerating) {
                    IconButton(
                        onClick = onStopGenerating,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(ChatGptTextPrimary)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .background(Color.Black, RoundedCornerShape(2.dp))
                        )
                    }
                } else if (text.isNotBlank() || attachedMedia != null) {
                    IconButton(
                        onClick = {
                            if (text.isNotBlank() || attachedMedia != null) {
                                onSendMessage(text)
                                text = ""
                            }
                        },
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(ChatGptAccentGreen)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowUpward,
                            contentDescription = "Send",
                            tint = Color.Black,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    IconButton(
                        onClick = onVoiceClick,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    listOf(Color(0xFF282B33), Color(0xFF141519))
                                )
                            )
                            .border(1.dp, ChatGptBorder, CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Headphones,
                            contentDescription = "Voice Mode",
                            tint = ChatGptAccentCyan,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun IshaHomeBottomTabBar(
    activeTab: com.aura.assistant.ui.contract.IshaHomeTab,
    dotName: String,
    dotUnreadCount: Int,
    themePrimary: Color,
    onSelectChat: () -> Unit,
    onSelectDot: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = ChatGptBackground,
        modifier = modifier.fillMaxWidth()
    ) {
        Column {
            HorizontalDivider(color = ChatGptBorderSubtle, thickness = 1.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 28.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val isChat = activeTab == com.aura.assistant.ui.contract.IshaHomeTab.CHAT
                val isDot = activeTab == com.aura.assistant.ui.contract.IshaHomeTab.DOT

                Surface(
                    color = if (isChat) ChatGptCard else Color.Transparent,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(onClick = onSelectChat)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isChat) Icons.Filled.Home else Icons.Outlined.Home,
                            contentDescription = "Chat",
                            tint = if (isChat) ChatGptTextPrimary else ChatGptTextMuted,
                            modifier = Modifier.size(21.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Chat",
                            color = if (isChat) ChatGptTextPrimary else ChatGptTextMuted,
                            fontSize = 12.sp,
                            fontWeight = if (isChat) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }

                Surface(
                    color = if (isDot) ChatGptCard else Color.Transparent,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(onClick = onSelectDot)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box {
                            Icon(
                                imageVector = if (isDot) Icons.Filled.Cloud else Icons.Outlined.Cloud,
                                contentDescription = dotName,
                                tint = if (isDot) themePrimary else ChatGptTextMuted,
                                modifier = Modifier.size(21.dp)
                            )
                            if (dotUnreadCount > 0 && !isDot) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 3.dp, y = (-2).dp)
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(ChatGptAccentGreen)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = dotName,
                            color = if (isDot) themePrimary else ChatGptTextMuted,
                            fontSize = 12.sp,
                            fontWeight = if (isDot) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}


// ── 6. Attachment & Device Tools Bottom Sheet ─────────────────────────────────
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IshaAttachmentBottomSheet(
    onTakePhoto: () -> Unit,
    onPickGallery: () -> Unit,
    onPickDocument: () -> Unit,
    onToolSelected: (prompt: String) -> Unit,
    onDismiss: () -> Unit
) = AuraAttachmentBottomSheet(onTakePhoto, onPickGallery, onPickDocument, onToolSelected, onDismiss)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuraAttachmentBottomSheet(
    onTakePhoto: () -> Unit,
    onPickGallery: () -> Unit,
    onPickDocument: () -> Unit,
    onToolSelected: (prompt: String) -> Unit,
    onDismiss: () -> Unit
) {
    var showDeviceTools by remember { mutableStateOf(false) }

    val tools = remember {
        listOf(
            Triple("🔦 Flashlight", Icons.Default.FlashlightOn, "Toggle the flashlight"),
            Triple("📱 WhatsApp", Icons.Default.PhoneAndroid, "Open WhatsApp"),
            Triple("📞 Phone Call", Icons.Default.Call, "Make a phone call"),
            Triple("⏰ Alarm", Icons.Default.Alarm, "Set an alarm for 7:00 AM"),
            Triple("🔊 Volume", Icons.Default.VolumeUp, "Set media volume to 80%"),
            Triple("📂 Files", Icons.Default.Folder, "Show recent downloaded files"),
            Triple("⚡ Battery", Icons.Default.BatteryChargingFull, "Check device battery level")
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = ChatGptCard,
        contentColor = ChatGptTextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            if (!showDeviceTools) {
                Text(
                    text = "Add Attachment",
                    style = AuraTypography.titleMedium.copy(
                        color = ChatGptTextPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
                Spacer(modifier = Modifier.height(16.dp))

                // 1. Camera
                Surface(
                    color = ChatGptSidebar,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            onTakePhoto()
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Default.CameraAlt, contentDescription = null, tint = ChatGptAccentGreen, modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(14.dp))
                        Column {
                            Text(text = "Take Photo", style = AuraTypography.bodyLarge.copy(color = ChatGptTextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
                            Text(text = "Capture a picture to analyze or ask about", style = AuraTypography.bodySmall.copy(color = ChatGptTextSecondary, fontSize = 12.sp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // 2. Photos / Gallery
                Surface(
                    color = ChatGptSidebar,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            onPickGallery()
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Default.Image, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(14.dp))
                        Column {
                            Text(text = "Photos & Gallery", style = AuraTypography.bodyLarge.copy(color = ChatGptTextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
                            Text(text = "Choose an image from your device storage", style = AuraTypography.bodySmall.copy(color = ChatGptTextSecondary, fontSize = 12.sp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // 3. Document / Files
                Surface(
                    color = ChatGptSidebar,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            onPickDocument()
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Default.Description, contentDescription = null, tint = Color(0xFFA855F7), modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(14.dp))
                        Column {
                            Text(text = "Document & Files", style = AuraTypography.bodyLarge.copy(color = ChatGptTextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
                            Text(text = "Pick file, screenshot, or document", style = AuraTypography.bodySmall.copy(color = ChatGptTextSecondary, fontSize = 12.sp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // 4. Device Controls Option
                Surface(
                    color = ChatGptSidebar,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            showDeviceTools = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Default.Settings, contentDescription = null, tint = Color(0xFFFFB74D), modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "Device Tools & Controls", style = AuraTypography.bodyLarge.copy(color = ChatGptTextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
                            Text(text = "Flashlight, volume, alarms, apps & system actions", style = AuraTypography.bodySmall.copy(color = ChatGptTextSecondary, fontSize = 12.sp))
                        }
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowForwardIos, contentDescription = null, tint = ChatGptTextSecondary, modifier = Modifier.size(16.dp))
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showDeviceTools = false }) {
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = ChatGptTextPrimary)
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Device Tools & Actions",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(tools) { (label, icon, prompt) ->
                        Surface(
                            color = ChatGptSidebar,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onToolSelected(prompt)
                                    onDismiss()
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(imageVector = icon, contentDescription = null, tint = ChatGptAccentGreen, modifier = Modifier.size(22.dp))
                                Spacer(modifier = Modifier.width(14.dp))
                                Text(text = label, style = AuraTypography.bodyLarge.copy(color = ChatGptTextPrimary, fontSize = 14.sp))
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

