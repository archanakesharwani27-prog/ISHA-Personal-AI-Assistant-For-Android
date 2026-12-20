package com.aura.assistant.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.EventNote
import androidx.compose.material.icons.automirrored.filled.ScheduleSend
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aura.assistant.proactive.*
import com.aura.assistant.ui.components.AttachedImageThumbnail
import com.aura.assistant.ui.components.IshaThinkingIndicator
import com.aura.assistant.ui.contract.AttachedMedia
import com.aura.assistant.ui.theme.*
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun DotAvatarOrb(
    avatarStyle: DotAvatarStyle,
    themePrimary: Color,
    isPaused: Boolean = false,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "DotOrbPulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    val icon = when (avatarStyle) {
        DotAvatarStyle.CLOUD_ORB -> Icons.Default.Cloud
        DotAvatarStyle.SPARK_STAR -> Icons.Default.AutoAwesome
        DotAvatarStyle.HALO_WAVE -> Icons.Default.GraphicEq
        DotAvatarStyle.CALM_HEART -> Icons.Default.Favorite
    }

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                if (!isPaused) {
                    scaleX = pulseScale
                    scaleY = pulseScale
                }
            }
            .clip(CircleShape)
            .background(
                Brush.radialGradient(
                    listOf(
                        if (isPaused) Color(0xFF3A3F4B) else themePrimary.copy(alpha = 0.95f),
                        if (isPaused) Color(0xFF1F222A) else Color(0xFF1A2230)
                    )
                )
            )
            .border(
                1.dp,
                if (isPaused) ChatGptBorder else themePrimary.copy(alpha = 0.55f),
                CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = "ISHA Dot",
            tint = if (isPaused) ChatGptTextMuted else Color.White,
            modifier = Modifier.size(size * 0.52f)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IshaDotTopBar(
    config: DotConfig,
    themePrimary: Color,
    onOpenDrawer: () -> Unit,
    onOpenProfileOptions: () -> Unit,
    onCallDot: () -> Unit,
    modifier: Modifier = Modifier
) {
    val avatarStyle = remember(config.avatarStyle) { DotAvatarStyle.fromId(config.avatarStyle) }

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
                border = BorderStroke(1.dp, ChatGptBorder),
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
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, if (config.isPaused) ChatGptBorder else themePrimary.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .clickable(onClick = onOpenProfileOptions)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 8.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DotAvatarOrb(
                            avatarStyle = avatarStyle,
                            themePrimary = themePrimary,
                            isPaused = config.isPaused,
                            size = 24.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = config.displayName,
                            style = AuraTypography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = ChatGptTextPrimary
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (config.isPaused) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Paused",
                                color = Color(0xFFFFB74D),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        },
        actions = {
            Surface(
                color = ChatGptCard,
                shape = CircleShape,
                border = BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .padding(end = 12.dp)
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onCallDot)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Call,
                        contentDescription = "Call Dot",
                        tint = themePrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    )
}

@Composable
fun IshaDotFeedContent(
    messages: List<DotMessage>,
    config: DotConfig,
    isThinking: Boolean,
    themePrimary: Color,
    textSize: String,
    onQuickReplyClick: (String) -> Unit,
    onToggleReaction: (String) -> Unit,
    onResumeDot: () -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size, isThinking) {
        val total = messages.size + (if (isThinking) 1 else 0)
        if (total > 0) {
            listState.scrollToItem(total - 1)
        }
    }

    val fontSizeSp = when (textSize) {
        "Small" -> 13.5f
        "Large" -> 16.5f
        else -> 15f
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ChatGptBackground)
    ) {
        AnimatedVisibility(
            visible = config.isPaused,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Surface(
                color = Color(0xFF1A1D24),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, Color(0xFFFFB74D).copy(alpha = 0.4f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.PauseCircleOutline,
                        contentDescription = null,
                        tint = Color(0xFFFFB74D),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${config.displayName} proactive check-ins paused",
                        color = ChatGptTextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "Resume",
                        color = themePrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onResumeDot)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(messages, key = { _, m -> m.id }) { idx, msg ->
                val prev = if (idx > 0) messages[idx - 1] else null
                val showHeader = prev == null || (msg.timestamp - prev.timestamp) > 20 * 60 * 1000L

                if (showHeader) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp, bottom = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = formatDotTimestamp(msg.timestamp),
                            color = ChatGptTextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                if (msg.sender == DotSender.DOT) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            color = ChatGptCard,
                            shape = RoundedCornerShape(
                                topStart = 6.dp,
                                topEnd = 20.dp,
                                bottomEnd = 20.dp,
                                bottomStart = 20.dp
                            ),
                            border = BorderStroke(1.dp, ChatGptBorder),
                            modifier = Modifier
                                .widthIn(max = 310.dp)
                                .clickable { onToggleReaction(msg.id) }
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                                if (msg.category.isNotBlank() && msg.category != "Reply") {
                                    Text(
                                        text = msg.category.uppercase(Locale.ROOT),
                                        color = themePrimary,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.6.sp
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                }
                                Text(
                                    text = msg.text,
                                    color = ChatGptTextPrimary,
                                    fontSize = fontSizeSp.sp,
                                    lineHeight = (fontSizeSp * 1.4f).sp
                                )
                            }
                        }

                        if (!msg.reaction.isNullOrBlank()) {
                            Surface(
                                color = Color(0xFF262A33),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, ChatGptBorder),
                                modifier = Modifier
                                    .padding(start = 10.dp, top = 2.dp)
                                    .clickable { onToggleReaction(msg.id) }
                            ) {
                                Text(
                                    text = msg.reaction,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }

                        if (msg.quickReplies.isNotEmpty() && idx == messages.lastIndex) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                msg.quickReplies.forEach { replyLabel ->
                                    Surface(
                                        color = Color(0xFF1A222B),
                                        shape = RoundedCornerShape(18.dp),
                                        border = BorderStroke(1.dp, themePrimary.copy(alpha = 0.45f)),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(18.dp))
                                            .clickable { onQuickReplyClick(replyLabel) }
                                    ) {
                                        Text(
                                            text = replyLabel,
                                            color = ChatGptTextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.End
                    ) {
                        Box(contentAlignment = Alignment.TopStart) {
                            Surface(
                                color = themePrimary.copy(alpha = 0.2f),
                                shape = RoundedCornerShape(
                                    topStart = 20.dp,
                                    topEnd = 6.dp,
                                    bottomStart = 20.dp,
                                    bottomEnd = 20.dp
                                ),
                                border = BorderStroke(1.dp, themePrimary.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .padding(top = if (msg.reaction != null) 8.dp else 0.dp)
                                    .widthIn(max = 285.dp)
                                    .clickable { onToggleReaction(msg.id) }
                            ) {
                                Text(
                                    text = msg.text,
                                    color = Color.White,
                                    fontSize = fontSizeSp.sp,
                                    lineHeight = (fontSizeSp * 1.4f).sp,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                )
                            }

                            if (!msg.reaction.isNullOrBlank()) {
                                Surface(
                                    color = Color(0xFF262A33),
                                    shape = CircleShape,
                                    border = BorderStroke(1.dp, ChatGptBorder),
                                    modifier = Modifier
                                        .offset(x = (-6).dp, y = (-2).dp)
                                        .clickable { onToggleReaction(msg.id) }
                                ) {
                                    Text(
                                        text = msg.reaction,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }

                        if (msg.isSeen) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Seen",
                                color = ChatGptTextMuted,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }

            if (isThinking) {
                item(key = "dot_thinking_indicator") {
                    IshaThinkingIndicator(modifier = Modifier.padding(start = 6.dp, top = 4.dp))
                }
            }
        }
    }
}

@Composable
fun IshaDotComposerBar(
    dotName: String,
    isThinking: Boolean,
    themePrimary: Color,
    attachedMedia: AttachedMedia? = null,
    onClearAttachment: () -> Unit = {},
    onSendMessage: (String) -> Unit,
    onStopGenerating: () -> Unit,
    onVoiceCallClick: () -> Unit,
    onPulseCheckClick: () -> Unit,
    onAttachClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var text by remember { mutableStateOf("") }
    var showPlusMenu by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(ChatGptBackground)
            .imePadding()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        if (attachedMedia != null) {
            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, ChatGptBorder),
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
                    Text(
                        text = attachedMedia.name,
                        color = ChatGptTextPrimary,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onClearAttachment,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Remove attachment",
                            tint = ChatGptTextMuted,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        Surface(
            color = ChatGptInputBubble,
            shape = RoundedCornerShape(26.dp),
            border = BorderStroke(1.dp, ChatGptBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box {
                    IconButton(
                        onClick = { showPlusMenu = true },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Dot actions",
                            tint = if (attachedMedia != null) themePrimary else ChatGptTextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = showPlusMenu,
                        onDismissRequest = { showPlusMenu = false },
                        containerColor = ChatGptCard
                    ) {
                        DropdownMenuItem(
                            text = { Text("Run Check-in Now", color = ChatGptTextPrimary) },
                            leadingIcon = { Icon(Icons.Default.AutoAwesome, null, tint = themePrimary) },
                            onClick = {
                                showPlusMenu = false
                                onPulseCheckClick()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Aaj ka Agenda", color = ChatGptTextPrimary) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.EventNote, null, tint = ChatGptAccentCyan) },
                            onClick = {
                                showPlusMenu = false
                                onSendMessage("Aaj ka agenda batao")
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Attach Photo / File", color = ChatGptTextPrimary) },
                            leadingIcon = { Icon(Icons.Default.AttachFile, null, tint = ChatGptTextSecondary) },
                            onClick = {
                                showPlusMenu = false
                                onAttachClick()
                            }
                        )
                    }
                }

                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = {
                        Text(
                            text = "Message $dotName",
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
                )

                Spacer(modifier = Modifier.width(6.dp))

                if (isThinking) {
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
                            .background(themePrimary)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowUpward,
                            contentDescription = "Send to Dot",
                            tint = Color.Black,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else {
                    IconButton(
                        onClick = onVoiceCallClick,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(listOf(Color(0xFF282B33), Color(0xFF141519)))
                            )
                            .border(1.dp, ChatGptBorder, CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Voice Call Dot",
                            tint = themePrimary,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IshaDotProfileSheet(
    config: DotConfig,
    activities: List<DotActivityItem>,
    themePrimary: Color,
    onDismiss: () -> Unit,
    onUpdateIdentity: (String, DotAvatarStyle) -> Unit,
    onSetPaused: (Boolean) -> Unit,
    onSetAsStartScreen: (Boolean) -> Unit,
    onSetHideScheduled: (Boolean) -> Unit,
    onClearFeed: () -> Unit,
    onRunPulseNow: () -> Unit,
    onActivityItemClick: (DotActivityItem) -> Unit,
    onDismissActivity: (DotActivityItem) -> Unit = {}
) {
    var selectedFilter by remember { mutableStateOf(DotActivityFilter.ALL) }
    var showFilterMenu by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }

    val filteredActivities = remember(activities, selectedFilter, config.hideScheduled) {
        IshaDotEngine.filterActivities(activities, selectedFilter, config.hideScheduled)
    }

    BackHandler {
        if (showEditDialog) {
            showEditDialog = false
        } else {
            onDismiss()
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = ChatGptVoicePureBlack
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            // Header buttons matching Dot options modal (Close | Filter | Menu)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = ChatGptCard,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, ChatGptBorder),
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDismiss)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = ChatGptTextPrimary)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Filter activity dropdown
                    Box {
                        Surface(
                            color = ChatGptCard,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, ChatGptBorder),
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .clickable { showFilterMenu = true }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.FilterList, contentDescription = "Filter activity", tint = ChatGptTextPrimary)
                            }
                        }
                        DropdownMenu(
                            expanded = showFilterMenu,
                            onDismissRequest = { showFilterMenu = false },
                            containerColor = ChatGptCard
                        ) {
                            Text(
                                text = "Filter by",
                                color = ChatGptTextMuted,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                            )
                            DotActivityFilter.entries.forEach { filter ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = filter.label,
                                            color = if (filter == selectedFilter) themePrimary else ChatGptTextPrimary,
                                            fontWeight = if (filter == selectedFilter) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    trailingIcon = {
                                        if (filter == selectedFilter) {
                                            Icon(Icons.Default.Check, null, tint = themePrimary, modifier = Modifier.size(16.dp))
                                        }
                                    },
                                    onClick = {
                                        selectedFilter = filter
                                        showFilterMenu = false
                                    }
                                )
                            }
                            HorizontalDivider(color = ChatGptBorder)
                            DropdownMenuItem(
                                text = { Text("Hide scheduled", color = ChatGptTextPrimary) },
                                trailingIcon = {
                                    Icon(
                                        imageVector = if (config.hideScheduled) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = null,
                                        tint = if (config.hideScheduled) themePrimary else ChatGptTextMuted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                onClick = {
                                    onSetHideScheduled(!config.hideScheduled)
                                }
                            )
                        }
                    }

                    // More Menu dropdown (Edit, Set as start screen, Pause, Check-in, Clear)
                    Box {
                        Surface(
                            color = ChatGptCard,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, ChatGptBorder),
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .clickable { showMoreMenu = true }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.MoreVert, contentDescription = "Dot Menu", tint = ChatGptTextPrimary)
                            }
                        }
                        DropdownMenu(
                            expanded = showMoreMenu,
                            onDismissRequest = { showMoreMenu = false },
                            containerColor = ChatGptCard
                        ) {
                            DropdownMenuItem(
                                text = { Text("Edit name and avatar", color = ChatGptTextPrimary) },
                                leadingIcon = { Icon(Icons.Default.Edit, null, tint = ChatGptTextSecondary) },
                                onClick = {
                                    showMoreMenu = false
                                    showEditDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (config.setAsStartScreen) "Start screen: Dot (On)" else "Set as start screen",
                                        color = ChatGptTextPrimary
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Home,
                                        null,
                                        tint = if (config.setAsStartScreen) themePrimary else ChatGptTextSecondary
                                    )
                                },
                                onClick = {
                                    showMoreMenu = false
                                    onSetAsStartScreen(!config.setAsStartScreen)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Run check-in now", color = ChatGptTextPrimary) },
                                leadingIcon = { Icon(Icons.Default.AutoAwesome, null, tint = themePrimary) },
                                onClick = {
                                    showMoreMenu = false
                                    onRunPulseNow()
                                    onDismiss()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(if (config.isPaused) "Resume" else "Pause", color = ChatGptTextPrimary) },
                                leadingIcon = {
                                    Icon(
                                        if (config.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                        null,
                                        tint = Color(0xFFFFB74D)
                                    )
                                },
                                onClick = {
                                    showMoreMenu = false
                                    onSetPaused(!config.isPaused)
                                }
                            )
                            HorizontalDivider(color = ChatGptBorder)
                            DropdownMenuItem(
                                text = { Text("Clear feed", color = Color(0xFFFF5252)) },
                                leadingIcon = { Icon(Icons.Default.DeleteOutline, null, tint = Color(0xFFFF5252)) },
                                onClick = {
                                    showMoreMenu = false
                                    onClearFeed()
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Centered Dot Avatar + Name
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(contentAlignment = Alignment.BottomEnd) {
                    DotAvatarOrb(
                        avatarStyle = DotAvatarStyle.fromId(config.avatarStyle),
                        themePrimary = themePrimary,
                        isPaused = config.isPaused,
                        size = 78.dp
                    )
                    Surface(
                        color = ChatGptCard,
                        shape = CircleShape,
                        border = BorderStroke(1.dp, ChatGptBorder),
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable { showEditDialog = true }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Edit, contentDescription = "Edit identity", tint = ChatGptTextPrimary, modifier = Modifier.size(14.dp))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = config.displayName,
                    color = ChatGptTextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = buildString {
                        append(if (config.isPaused) "Proactive check-ins paused" else "Proactive companion active")
                        if (config.setAsStartScreen) append(" • Start screen")
                    },
                    color = ChatGptTextMuted,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = selectedFilter.label,
                    color = ChatGptTextSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${filteredActivities.size} items",
                    color = ChatGptTextMuted,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (filteredActivities.isEmpty()) {
                Surface(
                    color = ChatGptCard,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, ChatGptBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Koi matching activity nahi mili",
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Reminders, pending tasks ya scheduled messages yahan automatically track hote hain.",
                            color = ChatGptTextMuted,
                            fontSize = 12.sp
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredActivities, key = { it.id }) { item ->
                        val statusColor = when (item.status) {
                            DotActivityStatus.IN_PROGRESS -> ChatGptAccentCyan
                            DotActivityStatus.NEEDS_ATTENTION -> Color(0xFFFFB74D)
                            DotActivityStatus.COMPLETED -> ChatGptAccentGreen
                            DotActivityStatus.SCHEDULED -> ChatGptTextSecondary
                        }
                        Surface(
                            color = ChatGptCard,
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, ChatGptBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onActivityItemClick(item) }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        color = ChatGptTextPrimary,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = item.subtitle,
                                        color = ChatGptTextSecondary,
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Surface(
                                        color = statusColor.copy(alpha = 0.14f),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Text(
                                            text = "${item.status.label} • ${item.source}",
                                            color = statusColor,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Icon(
                                    imageVector = when (item.source) {
                                        "Task" -> Icons.Default.TaskAlt
                                        "Reminder" -> Icons.Default.NotificationsActive
                                        "Schedule" -> Icons.AutoMirrored.Filled.ScheduleSend
                                        else -> Icons.Default.Bolt
                                    },
                                    contentDescription = null,
                                    tint = statusColor,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                IconButton(
                                    onClick = { onDismissActivity(item) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Dismiss card",
                                        tint = ChatGptTextMuted,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEditDialog) {
        var nameInput by remember { mutableStateOf(config.displayName) }
        var styleInput by remember { mutableStateOf(DotAvatarStyle.fromId(config.avatarStyle)) }
        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            containerColor = ChatGptCard,
            title = {
                Text("Edit Dot Identity", color = ChatGptTextPrimary, fontWeight = FontWeight.Bold)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        singleLine = true,
                        label = { Text("Companion Name") },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = ChatGptTextPrimary,
                            unfocusedTextColor = ChatGptTextPrimary,
                            focusedBorderColor = themePrimary,
                            unfocusedBorderColor = ChatGptBorder
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Avatar Style", color = ChatGptTextSecondary, fontSize = 12.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DotAvatarStyle.entries.forEach { style ->
                            val selected = style == styleInput
                            FilterChip(
                                selected = selected,
                                onClick = { styleInput = style },
                                label = { Text(style.label, fontSize = 11.sp) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateIdentity(nameInput, styleInput)
                    showEditDialog = false
                }) {
                    Text("Save", color = themePrimary, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) {
                    Text("Cancel", color = ChatGptTextMuted)
                }
            }
        )
    }
}

private fun formatDotTimestamp(ts: Long): String {
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = ts }
    val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ts))
    return when {
        now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR) -> "Today $timeStr"
        now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) - target.get(Calendar.DAY_OF_YEAR) == 1 -> "Yesterday $timeStr"
        else -> SimpleDateFormat("dd MMM, h:mm a", Locale.getDefault()).format(Date(ts))
    }
}
