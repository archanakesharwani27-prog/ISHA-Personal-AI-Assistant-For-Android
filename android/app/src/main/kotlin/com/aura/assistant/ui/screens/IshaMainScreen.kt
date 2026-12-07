package com.aura.assistant.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import com.aura.assistant.R
import com.aura.assistant.ui.components.*
import com.aura.assistant.ui.contract.IshaAssistantViewModel
import com.aura.assistant.ui.contract.AuraAssistantViewModel
import com.aura.assistant.ui.theme.ChatGptBackground
import com.aura.assistant.ui.theme.ChatGptAccentCyan
import com.aura.assistant.ui.theme.ChatGptAccentGreen
import com.aura.assistant.auth.UserProfile
import kotlinx.coroutines.launch

sealed class ChatUiItem(val key: String) {
    data class SingleMessage(val message: com.aura.assistant.data.ChatMessage) : ChatUiItem(message.id)
    data class ToolGroup(val tools: List<com.aura.assistant.data.ChatMessage>) : ChatUiItem("group_" + (tools.firstOrNull()?.id ?: java.util.UUID.randomUUID().toString()))
}

/**
 * Main Screen for ISHA Assistant.
 * Pure black clean aesthetic.
 */
@Composable
fun IshaMainScreen(
    viewModel: IshaAssistantViewModel,
    userProfile: UserProfile = UserProfile(),
    onLogout: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val coroutineScope = rememberCoroutineScope()

    val sessions by viewModel.sessions.collectAsState()
    val activeSessionId by viewModel.activeSessionId.collectAsState()
    val chatMessages by viewModel.chatMessages.collectAsState()
    val isGenerating by viewModel.isGenerating.collectAsState()

    val isVoiceModeActive by viewModel.isVoiceModeActive.collectAsState()
    val liveState by viewModel.voiceState.collectAsState()
    val isLiveScreenSharing by viewModel.isLiveScreenSharing.collectAsState()
    val isLiveCameraActive by viewModel.isLiveCameraActive.collectAsState()
    val context = LocalContext.current

    val selectedAttachment by viewModel.selectedAttachment.collectAsState()

    val isToolsSheetVisible by viewModel.isToolsSheetVisible.collectAsState()
    val isSettingsVisible by viewModel.isSettingsVisible.collectAsState()
    val isWakeWordEnabled by viewModel.isWakeWordEnabled.collectAsState()
    val isShakeEnabled by viewModel.isShakeEnabled.collectAsState()
    val isMessageSpeakEnabled by viewModel.isMessageSpeakEnabled.collectAsState()
    val textSize by viewModel.textSize.collectAsState()
    val selectedVoice by viewModel.selectedVoice.collectAsState()
    val selectedLanguage by viewModel.selectedLanguage.collectAsState()
    val voiceLanguage by viewModel.voiceLanguage.collectAsState()
    val isSoundEnabled by viewModel.isSoundEnabled.collectAsState()
    val bluetoothStatus by viewModel.bluetoothAudioStatus.collectAsState()
    val isApiKeyScreenVisible by viewModel.isApiKeyScreenVisible.collectAsState()
    val isPluginStoreVisible by viewModel.isPluginStoreVisible.collectAsState()
    val settingsState by viewModel.settingsState.collectAsState()
    val personaConfig by viewModel.personaConfig.collectAsState()
    var isDiagnosticsVisible by remember { mutableStateOf(false) }
    var isOpeningActive by remember { mutableStateOf(true) }
    var actionIconCenter by remember { mutableStateOf<Offset?>(null) }

    // Activity Launchers for Attachments
    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.attachFromUri(uri)
        }
    }

    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }

    val fullResCameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success: Boolean ->
        val uri = pendingCameraUri
        if (success && uri != null) {
            viewModel.attachFromUri(uri)
        }
        pendingCameraUri = null
    }

    fun launchFullResChatCamera() {
        try {
            val file = java.io.File(context.cacheDir, "isha_chat_cam_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            pendingCameraUri = uri
            fullResCameraLauncher.launch(uri)
        } catch (_: Exception) {}
    }

    val chatCameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) launchFullResChatCamera()
    }

    val documentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.attachFromUri(uri)
        }
    }

    val listState = rememberLazyListState()
    var editingPrompt by remember { mutableStateOf("") }

    val isImeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    val groupedItems = remember(chatMessages) {
        val result = mutableListOf<ChatUiItem>()
        var currentTools = mutableListOf<com.aura.assistant.data.ChatMessage>()
        for (msg in chatMessages) {
            if (msg.role == com.aura.assistant.data.MessageRole.TOOL) {
                currentTools.add(msg)
            } else {
                if (currentTools.isNotEmpty()) {
                    result.add(ChatUiItem.ToolGroup(currentTools.toList()))
                    currentTools = mutableListOf()
                }
                result.add(ChatUiItem.SingleMessage(msg))
            }
        }
        if (currentTools.isNotEmpty()) {
            result.add(ChatUiItem.ToolGroup(currentTools.toList()))
        }
        result
    }

    // Auto-scroll on new messages or when keyboard opens - settled boolean avoids per-frame IME thrashing
    LaunchedEffect(groupedItems.size, isImeVisible) {
        if (groupedItems.isNotEmpty()) {
            listState.scrollToItem(groupedItems.size - 1)
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                drawerContentColor = androidx.compose.ui.graphics.Color.White
            ) {
                IshaDrawer(
                    sessions = sessions,
                    activeSessionId = activeSessionId,
                    onSelectSession = { id ->
                        viewModel.selectSession(id)
                        coroutineScope.launch { drawerState.close() }
                    },
                    onNewChat = {
                        viewModel.createNewChat()
                        coroutineScope.launch { drawerState.close() }
                    },
                    onRenameSession = { id, title -> viewModel.renameSession(id, title) },
                    onDeleteSession = { id ->
                        viewModel.deleteSession(id)
                    },
                    onClearAllChats = {
                        viewModel.clearAllChats()
                        coroutineScope.launch { drawerState.close() }
                    },
                    onOpenSettings = {
                        coroutineScope.launch { drawerState.close() }
                        viewModel.showSettings()
                    },
                    onOpenApiKeyEntry = {
                        coroutineScope.launch { drawerState.close() }
                        viewModel.showApiKeyScreen()
                    },
                    onOpenPluginStore = {
                        coroutineScope.launch { drawerState.close() }
                        viewModel.showPluginStore()
                    },
                    userProfile = userProfile,
                    onLogout = {
                        coroutineScope.launch { drawerState.close() }
                        onLogout()
                    }
                )
            }
        }
    ) {
        Box(modifier = modifier.fillMaxSize()) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = ChatGptBackground,
                topBar = {
                    IshaTopBar(
                        onOpenDrawer = {
                            coroutineScope.launch { drawerState.open() }
                        },
                        onNewChat = {
                            viewModel.createNewChat()
                        },
                        onActionPositioned = { center ->
                            actionIconCenter = center
                        }
                    )
                },
                bottomBar = {
                    IshaBottomBar(
                        onSendMessage = { query -> viewModel.onSendTextMessage(query) },
                        onVoiceClick = { viewModel.startVoiceMode() },
                        onStopGenerating = { viewModel.stopGeneration() },
                        onPlusClick = { viewModel.showToolsSheet() },
                        isGenerating = isGenerating,
                        attachedMedia = selectedAttachment,
                        onClearAttachment = { viewModel.clearAttachment() },
                        initialText = editingPrompt,
                        onTextConsumed = { editingPrompt = "" }
                    )
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .background(ChatGptBackground)
                ) {
                    if (chatMessages.isEmpty()) {
                        IshaEmptyState(
                            onPromptClick = { prompt -> viewModel.onSendTextMessage(prompt) }
                        )
                    } else {


                        val onSpeakItem = remember(viewModel) { { text: String -> viewModel.speakText(text) } }
                        val onRegenerateItem = remember(viewModel) { { viewModel.regenerateLastMessage() } }
                        val onEditPromptItem = remember { { prompt: String -> editingPrompt = prompt } }

                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 14.dp),
                            contentPadding = PaddingValues(vertical = 12.dp)
                        ) {
                            items(
                                items = groupedItems,
                                key = { it.key },
                                contentType = { if (it is ChatUiItem.SingleMessage) "message" else "tool_group" }
                            ) { item ->
                                when (item) {
                                    is ChatUiItem.SingleMessage -> ChatMessageItem(
                                        message = item.message,
                                        onSpeak = onSpeakItem,
                                        onRegenerate = onRegenerateItem,
                                        onEditPrompt = onEditPromptItem,
                                        textSize = textSize
                                    )
                                    is ChatUiItem.ToolGroup -> CollapsibleToolGroup(
                                        tools = item.tools,
                                        textSize = textSize
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (isOpeningActive) {
                IshaOpeningLaunchAnimation(
                    targetOffset = actionIconCenter,
                    onDismiss = { isOpeningActive = false }
                )
            }

            // ── Full-Screen Voice Mode Overlay ────────────────────────────────
            AnimatedVisibility(
                visible = isVoiceModeActive,
                enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
                exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 })
            ) {
                val amplitude by viewModel.audioAmplitude.collectAsState()
                val liveTranscript by viewModel.liveTranscript.collectAsState()

                IshaVoiceScreen(
                    liveState = liveState,
                    amplitude = amplitude,
                    liveTranscript = liveTranscript,
                    onCloseVoiceMode = { viewModel.stopVoiceMode() },
                    onToggleMute = { muted -> viewModel.setVoiceMuted(muted) },
                    onStartListening = { viewModel.retryConnection() },
                    onSendCameraImage = { bytes ->
                        viewModel.sendImageToLive(bytes, "Analyze what is in this camera frame")
                    },
                    isCameraActive = isLiveCameraActive,
                    onStartLiveCamera = {
                        viewModel.startLiveCamera()
                    },
                    onStopLiveCamera = {
                        viewModel.stopLiveCamera()
                    },
                    onLiveCameraFrame = { bitmap ->
                        viewModel.onLiveCameraFrame(bitmap)
                    },
                    onSendScreenCapture = {
                        viewModel.startLiveScreenShare()
                    },
                    isScreenSharing = isLiveScreenSharing,
                    onStopScreenSharing = {
                        viewModel.stopLiveScreenShare()
                    },
                    userName = "Ansh",
                    selectedLanguage = voiceLanguage,
                    onSelectLanguage = { viewModel.setVoiceLanguage(it) },
                    bluetoothStatus = bluetoothStatus,
                    onToggleBluetoothRoute = { viewModel.toggleBluetoothSpeakerRoute() }
                )
            }

            // ── Modern Attachment & Quick Tools Bottom Sheet ──────────────────
            if (isToolsSheetVisible) {
                IshaAttachmentBottomSheet(
                    onTakePhoto = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            launchFullResChatCamera()
                        } else {
                            chatCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    onPickGallery = {
                        try { galleryLauncher.launch("image/*") } catch (_: Exception) {}
                    },
                    onPickDocument = {
                        try { documentLauncher.launch(arrayOf("*/*")) } catch (_: Exception) {}
                    },
                    onToolSelected = { prompt -> viewModel.onSendTextMessage(prompt) },
                    onDismiss = { viewModel.hideToolsSheet() }
                )
            }

            // ── Settings Screen ───────────────────────────────────────────────
            AnimatedVisibility(
                visible = isSettingsVisible,
                enter = fadeIn() + slideInHorizontally(initialOffsetX = { it }),
                exit = fadeOut() + slideOutHorizontally(targetOffsetX = { it })
            ) {
                IshaSettingsSheet(
                    isWakeWordEnabled = isWakeWordEnabled,
                    isShakeEnabled = isShakeEnabled,
                    isMessageSpeakEnabled = isMessageSpeakEnabled,
                    isCallAnnouncementEnabled = settingsState.isCallAnnouncementEnabled,
                    userProfile = userProfile,
                    selectedVoice = selectedVoice,
                    selectedLanguage = selectedLanguage,
                    textSize = textSize,
                    isSoundEnabled = isSoundEnabled,
                    personaConfig = personaConfig,
                    onSalutationChange = { title, custom -> viewModel.setSalutation(title, custom) },
                    onArchetypeChange = { viewModel.setArchetype(it) },
                    onThemePaletteChange = { viewModel.setThemePalette(it) },
                    onCustomAboutMeChange = { viewModel.setCustomAboutMe(it) },
                    onCustomResponseStyleChange = { viewModel.setCustomResponseStyle(it) },
                    onWakeWordToggle = { viewModel.setWakeWordEnabled(it) },
                    onShakeToggle = { viewModel.setShakeEnabled(it) },
                    onMessageSpeakToggle = { viewModel.setMessageSpeakEnabled(it) },
                    onCallAnnouncementToggle = { viewModel.setCallAnnouncementEnabled(it) },
                    onVoiceChange = { viewModel.setSelectedVoice(it) },
                    onLanguageChange = { viewModel.setSelectedLanguage(it) },
                    onTextSizeChange = { viewModel.setTextSize(it) },
                    onSoundToggle = { viewModel.setSoundEnabled(it) },
                    bluetoothStatus = bluetoothStatus,
                    onBluetoothRoutingToggle = { viewModel.setBluetoothAudioRoutingEnabled(it) },
                    onSetDefaultAssistant = { viewModel.openDefaultAssistantChooser() },
                    onClearAllChats = { viewModel.clearAllChats() },
                    onOpenDiagnostics = { isDiagnosticsVisible = true },
                    onOpenApiKeyEntry = { viewModel.showApiKeyScreen() },
                    onOpenPluginStore = { viewModel.showPluginStore() },
                    onLogout = onLogout,
                    onDismiss = { viewModel.hideSettings() }
                )
            }

            // ── Diagnostics Screen ───────────────────────────────────────────
            if (isDiagnosticsVisible) {
                IshaDiagnosticsScreen(
                    onBack = { isDiagnosticsVisible = false }
                )
            }

            // ── API Key Entry Screen ─────────────────────────────────────────
            if (isApiKeyScreenVisible) {
                IshaApiKeyScreen(
                    onBack = { viewModel.hideApiKeyScreen() }
                )
            }

            // ── ISHA Plugin Store Screen ─────────────────────────────────────
            AnimatedVisibility(
                visible = isPluginStoreVisible,
                enter = fadeIn() + slideInHorizontally(initialOffsetX = { it }),
                exit = fadeOut() + slideOutHorizontally(targetOffsetX = { it })
            ) {
                IshaPluginStoreScreen(
                    themePrimary = personaConfig.themePalette.primaryColor,
                    onBack = { viewModel.hidePluginStore() }
                )
            }

            // ── Security Governance Confirmation Dialog ───────────────────────
            val pendingConfirmation by viewModel.pendingConfirmation.collectAsState()
            pendingConfirmation?.let { conf ->
                AlertDialog(
                    onDismissRequest = { viewModel.cancelPendingAction() },
                    title = {
                        Text(
                            text = "Security Confirmation",
                            color = androidx.compose.ui.graphics.Color.White,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                        )
                    },
                    text = {
                        Text(
                            text = conf.promptText,
                            color = androidx.compose.ui.graphics.Color.LightGray
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = { viewModel.confirmPendingAction() }
                        ) {
                            Text("Confirm", color = androidx.compose.ui.graphics.Color(0xFF10A37F))
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { viewModel.cancelPendingAction() }
                        ) {
                            Text("Cancel", color = androidx.compose.ui.graphics.Color.Gray)
                        }
                    },
                    containerColor = androidx.compose.ui.graphics.Color(0xFF202123)
                )
            }
        }
    }
}

@Composable
fun AuraMainScreen(
    viewModel: AuraAssistantViewModel,
    userProfile: UserProfile = UserProfile(),
    onLogout: () -> Unit = {},
    modifier: Modifier = Modifier
) = IshaMainScreen(
    viewModel = viewModel,
    userProfile = userProfile,
    onLogout = onLogout,
    modifier = modifier
)

/**
 * Isha App Opening Animation:
 * 1. Centered Original Master Round Icon (R.mipmap.ic_launcher_round) blooms and spins smoothly (0 -> 360 deg)
 *    with a glowing cyan/emerald halo on AMOLED pitch-black background.
 * 2. As the spin concludes (~730ms), the icon smoothly shifts and scales down towards the top-right
 *    header action button (targetOffset), docking seamlessly into place.
 * 3. The black splash scrim cross-fades out to reveal the clean, minimal chat screen.
 * Dismisses immediately upon tap so the user is never blocked.
 */
@Composable
fun IshaOpeningLaunchAnimation(
    targetOffset: Offset? = null,
    onDismiss: () -> Unit
) {
    val progress = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        // Settle first frame so cold-start rendering does not skip spin animation
        kotlinx.coroutines.delay(100)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = 2100,
                easing = LinearEasing
            )
        )
        onDismiss()
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    if (progress.value > 0.45f) {
                        onDismiss()
                    }
                }
            )
    ) {
        val density = LocalDensity.current
        val screenWidthPx = with(density) { maxWidth.toPx() }
        val screenHeightPx = with(density) { maxHeight.toPx() }

        val startCenter = Offset(screenWidthPx / 2f, screenHeightPx / 2f)
        val endCenter = targetOffset ?: Offset(
            screenWidthPx - with(density) { 31.dp.toPx() },
            with(density) { 56.dp.toPx() }
        )

        val p = progress.value

        // Phase 1 (0f..0.60f ~ 1260ms): Centered turbine spin & bloom
        // Phase 2 (0.60f..1.0f ~ 840ms): Graceful shift to top-right & dock into header
        val phase1Frac = (p / 0.60f).coerceIn(0f, 1f)
        val phase2Frac = ((p - 0.60f) / 0.40f).coerceIn(0f, 1f)

        val easeP1 = FastOutSlowInEasing.transform(phase1Frac)
        val easeP2 = FastOutSlowInEasing.transform(phase2Frac)

        // Splash background cross-fades out during Phase 2
        val scrimAlpha = (1f - easeP2).coerceIn(0f, 1f)

        // Rotation: 720 deg in Phase 1 (2 full 360 deg spins) + 360 deg in Phase 2 = 1080 deg total (ends 0 deg upright)
        val currentRotation = (easeP1 * 720f) + (easeP2 * 360f)

        // Interpolated center position
        val currentX = startCenter.x + (endCenter.x - startCenter.x) * easeP2
        val currentY = startCenter.y + (endCenter.y - startCenter.y) * easeP2

        // Size & Scale: Blooms from 70dp to 110dp during Phase 1, then scales down to 24dp as it docks into header
        val baseSizeDp = 110.dp
        val startScale = 0.65f + 0.35f * easeP1
        val targetScale = 24f / 110f // dock into top bar size (~0.218)
        val currentScale = if (phase2Frac > 0f) {
            startScale + (targetScale - startScale) * easeP2
        } else {
            startScale
        }

        // Floating icon alpha
        val iconAlpha = if (phase2Frac >= 0.96f) {
            ((1f - phase2Frac) / 0.04f).coerceIn(0f, 1f)
        } else {
            (phase1Frac / 0.20f).coerceIn(0f, 1f)
        }

        // AMOLED Black Splash Background
        if (scrimAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = scrimAlpha }
                    .background(ChatGptBackground)
            )
        }

        // Shifting Original Master Icon
        if (iconAlpha > 0.01f) {
            val baseSizePx = with(density) { baseSizeDp.toPx() }
            val unscaledHalfPx = baseSizePx / 2f

            Box(
                modifier = Modifier
                    .offset {
                        androidx.compose.ui.unit.IntOffset(
                            (currentX - unscaledHalfPx).toInt(),
                            (currentY - unscaledHalfPx).toInt()
                        )
                    }
                    .size(baseSizeDp)
                    .graphicsLayer {
                        scaleX = currentScale
                        scaleY = currentScale
                        alpha = iconAlpha
                    },
                contentAlignment = Alignment.Center
            ) {
                // Soft Cyan-Emerald radial halo glow behind the icon during Phase 1
                if (phase2Frac < 0.7f) {
                    val haloAlpha = ((1f - phase2Frac * 1.4f) * 0.6f).coerceIn(0f, 0.6f)
                    val pulse = 1f + 0.08f * kotlin.math.sin(phase1Frac * Math.PI.toFloat())
                    Box(
                        modifier = Modifier
                            .size(140.dp)
                            .graphicsLayer {
                                scaleX = pulse
                                scaleY = pulse
                                alpha = haloAlpha
                            }
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(
                                        ChatGptAccentCyan.copy(alpha = 0.50f),
                                        ChatGptAccentGreen.copy(alpha = 0.25f),
                                        Color.Transparent
                                    )
                                ),
                                shape = CircleShape
                            )
                    )
                }

                Image(
                    painter = painterResource(id = R.drawable.ic_isha_logo_master),
                    contentDescription = "ISHA",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(baseSizeDp)
                        .graphicsLayer {
                            rotationZ = currentRotation
                        }
                        .clip(CircleShape)
                )
            }
        }
    }
}

