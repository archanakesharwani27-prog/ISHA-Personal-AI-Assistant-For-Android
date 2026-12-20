package com.aura.assistant.ui.contract

import com.aura.assistant.data.ConversationContext
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aura.assistant.IshaDynamicIsland
import com.aura.assistant.WakeWordService
import com.aura.assistant.ai.AuraLiveState
import com.aura.assistant.ai.AuraMemoryManager
import com.aura.assistant.ai.ChatStreamCallback
import com.aura.assistant.ai.GeminiChatService
import com.aura.assistant.ai.GeminiLiveClient
import com.aura.assistant.data.AuraChatRepository
import com.aura.assistant.data.IshaChatRepository
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.ChatSession
import com.aura.assistant.data.MessageRole
import android.content.ContentResolver
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.util.Locale
import java.util.UUID

data class AttachedMedia(
    val uri: Uri,
    val bytes: ByteArray,
    val name: String,
    val mimeType: String = "image/jpeg",
    val isImage: Boolean = true
)

data class IshaChatMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val sender: MessageSender = MessageSender.ISHA,
    val text: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

typealias AuraChatMessage = IshaChatMessage

enum class MessageSender {
    USER,
    ISHA,
    AURA,
    TOOL_SYSTEM
}

enum class IshaHomeTab {
    CHAT,
    DOT
}

/**
 * Main ViewModel for ISHA.
 * Orchestrates multi-session persistence, Gemini 2.0 Flash token streaming,
 * native tool execution, and Gemini Live Advanced Voice Mode.
 */
class IshaAssistantViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "IshaViewModel"
    }

    private val prefs = application.getSharedPreferences("aura_settings", Context.MODE_PRIVATE)
    private val repository = AuraChatRepository(application.applicationContext)
    private val chatService = GeminiChatService(application.applicationContext)
    private val liveClient = GeminiLiveClient(application.applicationContext)

    // ── TTS Engine ─────────────────────────────────────────────────────────────
    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    // ── Sessions & Active Chat State ───────────────────────────────────────────
    private val _sessions = MutableStateFlow<List<ChatSession>>(emptyList())
    val sessions: StateFlow<List<ChatSession>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow("")
    val activeSessionId: StateFlow<String> = _activeSessionId.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    // ── Voice Mode State ───────────────────────────────────────────────────────
    private val _isVoiceModeActive = MutableStateFlow(false)
    val isVoiceModeActive: StateFlow<Boolean> = _isVoiceModeActive.asStateFlow()

    private val _offlineVoiceState = MutableStateFlow<AuraLiveState?>(null)
    private val _offlineVoiceTranscript = MutableStateFlow<String?>(null)
    private val _offlineVoiceAmplitude = MutableStateFlow<Float?>(null)
    private var offlineRecognizer: SpeechRecognizer? = null

    val voiceState: StateFlow<AuraLiveState> = combine(liveClient.liveState, _offlineVoiceState) { live, offline ->
        offline ?: live
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AuraLiveState.IDLE)
    val liveTranscript: StateFlow<String> = combine(liveClient.transcriptFlow, _offlineVoiceTranscript) { live, offline ->
        offline ?: live
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val audioAmplitude: StateFlow<Float> = combine(liveClient.amplitudeFlow, _offlineVoiceAmplitude) { live, offline ->
        offline ?: live
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0f)

    // ── Voice Language Preference ("hinglish", "hindi", "english") ────────────
    private val _voiceLanguage = MutableStateFlow(
        prefs.getString("voice_language", "hinglish") ?: "hinglish"
    )
    val voiceLanguage: StateFlow<String> = _voiceLanguage.asStateFlow()

    fun setVoiceLanguage(lang: String) {
        val normalized = when (lang.trim().lowercase()) {
            "hindi", "hi", "हिंदी" -> "hindi"
            "english", "en", "अंग्रेजी" -> "english"
            else -> "hinglish"
        }
        _voiceLanguage.value = normalized
        prefs.edit().putString("voice_language", normalized).apply()
        liveClient.setVoiceLanguage(normalized)
    }

    // ── Attached Media State ──────────────────────────────────────────────────
    private val _selectedAttachment = MutableStateFlow<AttachedMedia?>(null)
    val selectedAttachment: StateFlow<AttachedMedia?> = _selectedAttachment.asStateFlow()

    // ── Live Screen Share & Camera Vision State ─────────────────────────────────
    private val _isLiveScreenSharing = MutableStateFlow(false)
    val isLiveScreenSharing: StateFlow<Boolean> = _isLiveScreenSharing.asStateFlow()
    private var screenShareJob: Job? = null

    private val _isLiveCameraActive = MutableStateFlow(false)
    val isLiveCameraActive: StateFlow<Boolean> = _isLiveCameraActive.asStateFlow()
    @Volatile private var sentFirstLiveCameraFrame = false

    // ── Quick Tools Bottom Sheet ───────────────────────────────────────────────
    private val _isToolsSheetVisible = MutableStateFlow(false)
    val isToolsSheetVisible: StateFlow<Boolean> = _isToolsSheetVisible.asStateFlow()

    private val _isWakeWordEnabled = MutableStateFlow(prefs.getBoolean("wake_word_enabled", true))
    val isWakeWordEnabled: StateFlow<Boolean> = _isWakeWordEnabled.asStateFlow()

    private val _isShakeEnabled = MutableStateFlow(prefs.getBoolean("shake_enabled", true))
    val isShakeEnabled: StateFlow<Boolean> = _isShakeEnabled.asStateFlow()

    private val _isMessageSpeakEnabled = MutableStateFlow(false)
    val isMessageSpeakEnabled: StateFlow<Boolean> = _isMessageSpeakEnabled.asStateFlow()

    private val _isSettingsVisible = MutableStateFlow(false)
    val isSettingsVisible: StateFlow<Boolean> = _isSettingsVisible.asStateFlow()

    private val _isApiKeyScreenVisible = MutableStateFlow(false)
    val isApiKeyScreenVisible: StateFlow<Boolean> = _isApiKeyScreenVisible.asStateFlow()

    private val _isPluginStoreVisible = MutableStateFlow(false)
    val isPluginStoreVisible: StateFlow<Boolean> = _isPluginStoreVisible.asStateFlow()

    // ── Proactive Dot Companion Tab ───────────────────────────────────────────
    private val _activeHomeTab = MutableStateFlow(IshaHomeTab.CHAT)
    val activeHomeTab: StateFlow<IshaHomeTab> = _activeHomeTab.asStateFlow()

    val dotConfig = com.aura.assistant.proactive.IshaDotEngine.config
    val dotMessages = com.aura.assistant.proactive.IshaDotEngine.messages
    val dotActivities = com.aura.assistant.proactive.IshaDotEngine.activities
    val isDotThinking = com.aura.assistant.proactive.IshaDotEngine.isThinking
    val dotUnreadCount = com.aura.assistant.proactive.IshaDotEngine.unreadCount

    private var dotGenerationJob: Job? = null

    // ── Reactive Settings State ───────────────────────────────────────────────
    val settingsState = com.aura.assistant.ui.components.IshaSettingsManager.settingsState
    val personaConfig = com.aura.assistant.data.IshaPersonaPreferences.personaConfigFlow
    val textSize = MutableStateFlow(com.aura.assistant.ui.components.IshaSettingsManager.getSavedTextSize(application))
    val selectedVoice = MutableStateFlow(com.aura.assistant.ui.components.IshaSettingsManager.getSavedVoice(application))
    val selectedLanguage = MutableStateFlow(com.aura.assistant.ui.components.IshaSettingsManager.getSavedLanguage(application))
    val isSoundEnabled = MutableStateFlow(com.aura.assistant.ui.components.IshaSettingsManager.settingsState.value.isSoundEnabled)
    val bluetoothAudioStatus = com.aura.assistant.audio.IshaBluetoothAudioRouter.status

    data class AssistantPreflightStatus(
        val isAccessibilityEnabled: Boolean = true,
        val isDefaultAssistant: Boolean = true
    )

    private val _preflightStatus = MutableStateFlow(AssistantPreflightStatus())
    val preflightStatus: StateFlow<AssistantPreflightStatus> = _preflightStatus.asStateFlow()
    private var a11yRecheckJob: Job? = null

    fun refreshPreflightStatus() {
        val app = getApplication<Application>()
        val isBound = com.aura.assistant.IshaAccessibilityService.instance != null
        val isSettingOn = com.aura.assistant.IshaAccessibilityService.isEnabledInSettings(app)
        val isDefault = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = app.getSystemService(Context.ROLE_SERVICE) as? android.app.role.RoleManager
                rm?.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT) == true
            } else {
                true
            }
        } catch (_: Throwable) {
            true
        }
        // If Accessibility is ON in Settings but OS hasn't finished cold-start binding yet,
        // avoid flashing a false warning banner; re-verify after 1.5s once binding settles.
        val effectiveAccessibilityUp = isBound || isSettingOn
        _preflightStatus.value = AssistantPreflightStatus(
            isAccessibilityEnabled = effectiveAccessibilityUp,
            isDefaultAssistant = isDefault
        )
        a11yRecheckJob?.cancel()
        if (isSettingOn && !isBound) {
            a11yRecheckJob = viewModelScope.launch {
                delay(1500L)
                val nowBound = com.aura.assistant.IshaAccessibilityService.instance != null
                if (!nowBound) {
                    _preflightStatus.value = _preflightStatus.value.copy(isAccessibilityEnabled = false)
                }
            }
        }
    }

    fun openAccessibilitySettings() {
        try {
            val app = getApplication<Application>()
            com.aura.assistant.ai.IshaVoiceContextBridge.suppressFreshResetFor(90_000L)
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open Accessibility settings: ${e.message}")
        }
    }

    fun cycleEffortMode() {
        com.aura.assistant.ui.components.IshaSettingsManager.cycleEffortMode(getApplication())
        triggerLightHaptic()
    }

    init {
        prefs.edit().putBoolean("message_speak_enabled", false).apply()
        com.aura.assistant.auth.IshaAuthManager.init(application)
        com.aura.assistant.ui.components.IshaSettingsManager.init(application)
        com.aura.assistant.data.IshaPersonaPreferences.init(application)
        com.aura.assistant.ui.components.IshaSettingsManager.setMessageSpeak(application, false)
        com.aura.assistant.ai.IshaContactMemoryManager.init(application)
        com.aura.assistant.sync.IshaDeviceRegistry.init(application)
        com.aura.assistant.sync.IshaCrossDeviceBridge.init(application)
        com.aura.assistant.sync.IshaCloudSyncBridge.init(application)
        com.aura.assistant.audio.IshaBluetoothAudioRouter.init(application)
        com.aura.assistant.proactive.IshaDotEngine.init(application)
        if (com.aura.assistant.proactive.IshaDotEngine.config.value.setAsStartScreen) {
            _activeHomeTab.value = IshaHomeTab.DOT
        }
        refreshPreflightStatus()
        viewModelScope.launch {
            com.aura.assistant.IshaAccessibilityService.isConnectedFlow.collect { connected ->
                if (connected) {
                    a11yRecheckJob?.cancel()
                    _preflightStatus.value = _preflightStatus.value.copy(isAccessibilityEnabled = true)
                } else {
                    refreshPreflightStatus()
                }
            }
        }
        // initTts() disabled: User strictly requested no TTS speech

        liveClient.onLanguageChanged = { lang ->
            _voiceLanguage.value = lang
            prefs.edit().putString("voice_language", lang).apply()
        }
        liveClient.setVoiceLanguage(_voiceLanguage.value)

        // Smart Inactivity Auto-Sleep (Multi-Tier Silence Auto-Shutdown)
        liveClient.onInactivityTimeout = {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                Log.i(TAG, "Live Voice auto-sleep triggered due to inactivity. Stopping voice mode to save battery.")
                stopVoiceMode()
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Log.i(TAG, "Live Voice auto-sleep triggered due to inactivity. Stopping voice mode to save battery.")
                    stopVoiceMode()
                }
            }
        }

        // Forward real-time Gemini Live states to Dynamic Island floating overlay
        viewModelScope.launch {
            liveClient.liveState.collect { state ->
                IshaDynamicIsland.updateLiveState(application, state, liveClient.amplitudeFlow.value)
            }
        }
        viewModelScope.launch {
            liveClient.amplitudeFlow.collect { amp ->
                if (!IshaDynamicIsland.isAppInForeground && _isVoiceModeActive.value) {
                    IshaDynamicIsland.updateLiveState(application, liveClient.liveState.value, amp)
                }
            }
        }

        val currentProfile = com.aura.assistant.auth.IshaAuthManager.sessionState.value
        val initialUid = if (currentProfile.isLoggedIn && currentProfile.provider != "GUEST" && currentProfile.uid.isNotBlank() && !currentProfile.uid.startsWith("guest")) {
            currentProfile.uid
        } else {
            "guest"
        }
        repository.switchUser(initialUid)
        loadInitialSessions()

        // Sync completed Gemini Live turns into current chat session
        viewModelScope.launch {
            liveClient.turnCompletedFlow.collect { turn ->
                val userTextClean = turn.userText.trim()
                val asstTextClean = turn.assistantText.trim()
                if (userTextClean.isBlank() && asstTextClean.isBlank()) return@collect

                val currentSessionId = if (_activeSessionId.value.isNotBlank()) {
                    _activeSessionId.value
                } else {
                    val promptTitle = if (userTextClean.isNotBlank() && userTextClean != "Spoken query") userTextClean else "Voice Conversation"
                    val autoTitle = if (promptTitle.length > 28) promptTitle.take(25) + "..." else promptTitle
                    val newSess = repository.createSession(autoTitle)
                    repository.setActiveChat(newSess.id)
                    _activeSessionId.value = newSess.id
                    _sessions.value = repository.getAllSessions()
                    newSess.id
                }

                val finalUserMsgText = if (userTextClean == "Spoken query" || userTextClean.isBlank()) "Voice input" else userTextClean
                val newMsgs = mutableListOf<ChatMessage>()
                newMsgs.add(
                    ChatMessage(
                        sessionId = currentSessionId,
                        role = MessageRole.USER,
                        text = finalUserMsgText,
                        titleChoice = ConversationContext.prepare(currentSessionId, _chatMessages.value, finalUserMsgText).selection
                    )
                )
                if (asstTextClean.isNotBlank()) {
                    newMsgs.add(
                        ChatMessage(
                            sessionId = currentSessionId,
                            role = MessageRole.ASSISTANT,
                            text = asstTextClean
                        )
                    )
                }

                val updated = _chatMessages.value.toMutableList().apply { addAll(newMsgs) }
                _chatMessages.value = updated
                repository.saveMessages(currentSessionId, updated)
                _sessions.value = repository.getAllSessions()

                // Extract implicit facts from voice conversation (e.g., preferences, rules, names)
                if (userTextClean.isNotBlank() && userTextClean != "Spoken query" && userTextClean != "Voice input") {
                    AuraMemoryManager.extractAndSaveImplicitFacts(getApplication<Application>(), userTextClean)
                }

                // Synchronize rolling chat context back to liveClient so reconnects retain 100% context
                liveClient.setSessionHistory(ConversationContext.prepare(currentSessionId, updated, "").voiceText())

                // Auto-title if session title is generic
                val session = _sessions.value.find { it.id == currentSessionId }
                if (session != null && (session.title == "New Chat" || session.title == "Voice Conversation") && userTextClean.isNotBlank() && userTextClean != "Spoken query") {
                    val autoTitle = if (userTextClean.length > 28) userTextClean.take(25) + "..." else userTextClean
                    repository.renameSession(currentSessionId, autoTitle)
                    _sessions.value = repository.getAllSessions()
                }

                val finalSession = _sessions.value.find { it.id == currentSessionId }
                if (finalSession != null) {
                    com.aura.assistant.sync.IshaCloudSyncBridge.syncSessionToCloud(application, finalSession, updated)
                }
            }
        }

        // Real-Time Cloud Sessions Synchronization across devices (Phone A <-> Phone B)
        viewModelScope.launch {
            com.aura.assistant.auth.IshaAuthManager.sessionState.collect { user ->
                val targetUid = if (user.isLoggedIn && user.provider != "GUEST" && user.uid.isNotBlank() && !user.uid.startsWith("guest")) {
                    user.uid
                } else {
                    "guest"
                }
                val sanitizedTarget = IshaChatRepository.sanitizeUserId(targetUid)
                if (repository.getCurrentUserId() != sanitizedTarget) {
                    Log.i(TAG, "Switching user partition strictly: ${repository.getCurrentUserId()} -> $sanitizedTarget")
                    com.aura.assistant.sync.IshaCloudSyncBridge.stopSessionsListener()
                    resetAccountContext()
                    repository.switchUser(targetUid)
                    _activeSessionId.value = ""
                    _chatMessages.value = emptyList()
                    loadInitialSessions()
                }

                if (targetUid != "guest") {
                    com.aura.assistant.sync.IshaCloudSyncBridge.syncAllLocalSessionsToCloud(application, repository)
                    com.aura.assistant.sync.IshaCloudSyncBridge.startSessionsListener(application, repository) {
                        reloadSessionsFromDisk()
                    }
                } else {
                    com.aura.assistant.sync.IshaCloudSyncBridge.stopSessionsListener()
                }
            }
        }
    }

    private fun initTts() {
        tts = TextToSpeech(getApplication()) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setSpeechRate(0.95f)
                isTtsReady = true
            }
        }
    }

    private var sessionReloadJob: Job? = null

    private fun reloadSessionsFromDisk() {
        sessionReloadJob?.cancel()
        sessionReloadJob = viewModelScope.launch(Dispatchers.IO) {
            delay(180L)
            val updatedSessions = repository.getAllSessions()
            val activeId = _activeSessionId.value
            val activeMsgs = if (activeId.isNotBlank()) repository.getMessages(activeId) else null
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                _sessions.value = updatedSessions
                if (activeMsgs != null) {
                    _chatMessages.value = activeMsgs
                }
            }
        }
    }

    private fun resetAccountContext() {
        synchronized(pendingCommandQueue) { pendingCommandQueue.clear() }
        textPrepJob?.cancel()
        chatService.cancelCurrentGeneration()
        chatService.resetChatContext()
        _isGenerating.value = false
        stopVoiceMode()
        liveClient.setSessionHistory("")
        com.aura.assistant.ai.IshaVoiceContextBridge.clear()
        AuraMemoryManager.lastAction = null
        AuraMemoryManager.lastToggleAction = null
        _selectedAttachment.value = null
        sessionReloadJob?.cancel()
    }

    private fun loadInitialSessions() {
        val owner = repository.getCurrentUserId()
        viewModelScope.launch(Dispatchers.IO) {
            val all = repository.getAllSessions()
            // Clean up any empty ghost sessions (sessions with 0 messages)
            for (s in all) {
                if (repository.getMessages(s.id).isEmpty()) {
                    repository.deleteSession(s.id)
                }
            }
            val remaining = repository.getAllSessions()
            repository.setActiveChat("")
            withContext(Dispatchers.Main) {
                if (owner != repository.getCurrentUserId()) return@withContext
                _sessions.value = remaining
                if (_activeSessionId.value.isBlank() && _chatMessages.value.isEmpty()) {
                    _activeSessionId.value = ""
                    _chatMessages.value = emptyList()
                    com.aura.assistant.ai.IshaVoiceContextBridge.clear()
                    chatService.resetChatContext()
                }
            }
        }
    }

    // ── Chat Session Management ────────────────────────────────────────────────

    /**
     * Opens a clean, Gemini-style fresh chat page on app restart or Assistant/Voice activation,
     * preserving all previous conversations in Sidebar history and protecting active turns.
     */
    fun openFreshChatOnActivation(keepVoiceActive: Boolean = false): Boolean {
        val hasQueued = synchronized(pendingCommandQueue) { pendingCommandQueue.isNotEmpty() }
        val hasPendingConfirm = com.aura.assistant.security.ConfirmationEngine.pending.value != null
        if (_isGenerating.value || hasQueued || hasPendingConfirm ||
            _isLiveScreenSharing.value || _isLiveCameraActive.value ||
            com.aura.assistant.IshaBackgroundWorkService.hasUnseenBackgroundCompletion
        ) {
            return false
        }
        if (!keepVoiceActive && _isVoiceModeActive.value) {
            stopVoiceMode()
        }
        repository.setActiveChat("")
        chatService.resetChatContext()
        com.aura.assistant.ai.IshaVoiceContextBridge.clear()
        if (keepVoiceActive) {
            liveClient.setSessionHistory("")
        }
        _selectedAttachment.value = null
        _isSettingsVisible.value = false
        _isToolsSheetVisible.value = false
        _isPluginStoreVisible.value = false
        _isApiKeyScreenVisible.value = false
        _activeSessionId.value = ""
        _chatMessages.value = emptyList()
        return true
    }

    fun createNewChat() {
        if (_isVoiceModeActive.value) stopVoiceMode()
        synchronized(pendingCommandQueue) { pendingCommandQueue.clear() }
        viewModelScope.launch(Dispatchers.IO) {
            stopGeneration()
            chatService.resetChatContext()
            repository.setActiveChat("")
            com.aura.assistant.ai.IshaVoiceContextBridge.clear()
            // Fresh screen for new chat: lazy creation, do not insert into SQLite until first prompt sent
            _activeSessionId.value = ""
            _chatMessages.value = emptyList()
        }
    }

    fun selectSession(sessionId: String) {
        if (_isVoiceModeActive.value) stopVoiceMode()
        viewModelScope.launch(Dispatchers.IO) {
            stopGeneration()
            chatService.resetChatContext()
            repository.setActiveChat(sessionId)
            com.aura.assistant.ai.IshaVoiceContextBridge.clear()
            _activeSessionId.value = sessionId
            _chatMessages.value = repository.getMessages(sessionId)
        }
    }

    fun renameSession(sessionId: String, newTitle: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.renameSession(sessionId, newTitle)
            val updated = repository.getAllSessions()
            _sessions.value = updated
            updated.find { it.id == sessionId }?.let { sess ->
                val msgs = repository.getMessages(sessionId)
                com.aura.assistant.sync.IshaCloudSyncBridge.syncSessionToCloud(getApplication(), sess, msgs)
            }
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteSession(sessionId)
            com.aura.assistant.sync.IshaCloudSyncBridge.deleteSessionFromCloud(getApplication(), sessionId)
            val updated = repository.getAllSessions()
            _sessions.value = updated
            if (_activeSessionId.value == sessionId) {
                val next = updated.firstOrNull()
                if (next != null) {
                    selectSession(next.id)
                } else {
                    createNewChat()
                }
            }
        }
    }

    fun clearChat() {
        val currentSessionId = _activeSessionId.value
        if (currentSessionId.isNotBlank()) {
            _chatMessages.value = emptyList()
            com.aura.assistant.ai.IshaVoiceContextBridge.clear()
            viewModelScope.launch(Dispatchers.IO) {
                repository.saveMessages(currentSessionId, emptyList())
            }
        }
    }

    fun clearAllChats() {
        com.aura.assistant.ai.IshaVoiceContextBridge.clear()
        viewModelScope.launch(Dispatchers.IO) {
            val oldSessions = repository.getAllSessions()
            for (s in oldSessions) {
                com.aura.assistant.sync.IshaCloudSyncBridge.deleteSessionFromCloud(getApplication(), s.id)
            }
            val defaultSession = repository.clearAllSessions()
            _sessions.value = listOf(defaultSession)
            _activeSessionId.value = defaultSession.id
            _chatMessages.value = emptyList()
        }
    }

    // ── Attachment Handling ───────────────────────────────────────────────────

    fun setAttachment(media: AttachedMedia?) {
        _selectedAttachment.value = media
    }

    fun clearAttachment() {
        _selectedAttachment.value = null
    }

    fun attachFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val context = getApplication<Application>()
                val cr = context.contentResolver
                val mimeType = cr.getType(uri) ?: "image/jpeg"
                val name = getFileNameFromUri(cr, uri) ?: "attachment.jpg"
                val bytes = cr.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null && bytes.isNotEmpty()) {
                    // Persist to local cache so image is permanently readable across follow-up turns without permission revocation
                    val ext = if (mimeType.contains("png")) "png" else if (mimeType.contains("webp")) "webp" else "jpg"
                    val cacheFile = File(context.cacheDir, "gallery_attachment_${System.currentTimeMillis()}.$ext")
                    cacheFile.writeBytes(bytes)
                    val persistentUri = Uri.fromFile(cacheFile)

                    _selectedAttachment.value = AttachedMedia(
                        uri = persistentUri,
                        bytes = bytes,
                        name = name,
                        mimeType = mimeType,
                        isImage = mimeType.startsWith("image/")
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach from URI: $uri", e)
            }
        }
    }

    fun attachFromBitmap(bitmap: Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val context = getApplication<Application>()
                val file = File(context.cacheDir, "camera_attachment_${System.currentTimeMillis()}.jpg")
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream)
                val bytes = stream.toByteArray()
                file.writeBytes(bytes)
                val uri = Uri.fromFile(file)
                _selectedAttachment.value = AttachedMedia(
                    uri = uri,
                    bytes = bytes,
                    name = "Photo_${System.currentTimeMillis() % 10000}.jpg",
                    mimeType = "image/jpeg",
                    isImage = true
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach from Bitmap", e)
            }
        }
    }

    private fun getFileNameFromUri(cr: ContentResolver, uri: Uri): String? {
        if (uri.scheme == "content") {
            try {
                cr.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex != -1) return cursor.getString(nameIndex)
                    }
                }
            } catch (_: Exception) {}
        }
        return uri.lastPathSegment
    }

    // ── Text Chat & Gemini Streaming Pipeline ──────────────────────────────────

    private val pendingCommandQueue = mutableListOf<Pair<String, AttachedMedia?>>()
    private var textPrepJob: Job? = null

    private fun processNextPendingCommand() {
        if (_isGenerating.value) return
        val next = synchronized(pendingCommandQueue) {
            if (pendingCommandQueue.isNotEmpty()) pendingCommandQueue.removeAt(0) else null
        }
        if (next != null) {
            viewModelScope.launch(Dispatchers.Main) {
                delay(350)
                _selectedAttachment.value = next.second
                onSendTextMessage(next.first, alreadyInUi = true)
            }
        }
    }

    private fun triggerLightHaptic() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getApplication<Application>().getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getApplication<Application>().getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(android.os.VibrationEffect.createOneShot(18, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(18)
            }
        } catch (_: Exception) {}
    }

    private fun getFriendlyToolLabel(toolName: String): String {
        return when (toolName.lowercase()) {
            "toggle_flashlight" -> "Flashlight toggle kar rahi hoon..."
            "get_battery_status" -> "Battery status check kar rahi hoon..."
            "make_call" -> "Phone call connect kiya ja raha hai..."
            "send_whatsapp", "chat_on_whatsapp" -> "WhatsApp message bheja ja raha hai..."
            "type_message", "type_text" -> "Input box mein type kar rahi hoon..."
            "open_app" -> "App open kiya ja raha hai..."
            "take_screenshot" -> "Screenshot capture kiya ja raha hai..."
            "show_recent_media" -> "Recent photo open kar rahi hoon..."
            "set_volume" -> "Volume adjust ho raha hai..."
            "set_brightness" -> "Brightness adjust ho rahi hai..."
            "create_alarm", "set_alarm" -> "Alarm set kiya ja raha hai..."
            "schedule_message_task" -> "Scheduled message save kiya ja raha hai..."
            "set_timer" -> "Timer lagaya ja raha hai..."
            "toggle_wifi" -> "Wi-Fi toggle ho raha hai..."
            "toggle_bluetooth" -> "Bluetooth toggle ho raha hai..."
            "toggle_hotspot" -> "Personal Hotspot toggle ho raha hai..."
            "get_wifi_networks" -> "Wi-Fi network check ho raha hai..."
            "get_current_time" -> "Time check kiya ja raha hai..."
            "get_storage_space" -> "Phone storage check ho rahi hai..."
            "check_device_health" -> "Device health diagnose ho rahi hai..."
            "get_location" -> "Current location find kar rahi hoon..."
            "read_notifications" -> "Notifications check kiye ja rahe hain..."
            "clear_notifications" -> "Notifications clear ho rahe hain..."
            "dispatch_remote_command" -> "Remote device par command dispatch ho raha hai..."
            "autonomous_ui_action" -> "Screen action execute kiya ja raha hai..."
            "find_and_tap" -> "Button find karke tap kar rahi hoon..."
            "read_screen_text", "get_screen_context" -> "Screen content padh rahi hoon..."
            "analyze_screen_vision" -> "Screen ko visually inspect kar rahi hoon..."
            "search_internet" -> "Live web par search kar rahi hoon..."
            "get_weather" -> "Live mausam check kar rahi hoon..."
            "get_latest_news" -> "Taaza headlines nikal rahi hoon..."
            "get_daily_briefing" -> "Aaj ka daily briefing joda ja raha hai..."
            "edit_video" -> "Video studio mein render kar rahi hoon..."
            "execute_code" -> "Code run karke result verify kar rahi hoon..."
            "write_local_file" -> "File save kar rahi hoon..."
            "send_email" -> "Email draft open kar rahi hoon..."
            "remember_fact", "teach_command_rule" -> "Permanent memory update kar rahi hoon..."
            else -> "Kaam execute kar rahi hoon..."
        }
    }

    fun onSendTextMessage(prompt: String, alreadyInUi: Boolean = false) {
        val trimmed = prompt.trim()
        val attached = _selectedAttachment.value
        if (trimmed.isBlank() && attached == null) return
        triggerLightHaptic()

        val currentSessionId = if (_activeSessionId.value.isNotBlank()) {
            _activeSessionId.value
        } else {
            val autoTitle = if (trimmed.isNotBlank()) {
                if (trimmed.length > 28) trimmed.take(25) + "..." else trimmed
            } else "New Chat"
            val newSess = repository.createSession(autoTitle)
            repository.setActiveChat(newSess.id)
            _activeSessionId.value = newSess.id
            _sessions.value = repository.getAllSessions()
            newSess.id
        }

        if (_isGenerating.value) {
            Log.i(TAG, "⚡ [QUEUE] Assistant busy generating, queuing command: \"$trimmed\"")
            _selectedAttachment.value = null
            // Display immediately on screen so user sees their message was received!
            val queuedUserMsg = ChatMessage(
                sessionId = currentSessionId,
                role = MessageRole.USER,
                text = trimmed.ifBlank { "Attached image" },
                imageUri = attached?.uri?.toString()
            )
            _chatMessages.value = _chatMessages.value + queuedUserMsg
            synchronized(pendingCommandQueue) {
                pendingCommandQueue.add(Pair(trimmed, attached))
            }
            return
        }

        _selectedAttachment.value = null // consume attachment
        _isGenerating.value = true

        val userMsg = ChatMessage(
            sessionId = currentSessionId,
            role = MessageRole.USER,
            text = trimmed.ifBlank { "Attached image" },
            imageUri = attached?.uri?.toString()
        )

        // Preserve conversation history PRIOR to current user turn
        val previousHistory = if (alreadyInUi) _chatMessages.value.dropLast(1) else _chatMessages.value

        // Render user message immediately on Main so UI feels instantaneous (<16ms)
        if (!alreadyInUi) {
            _chatMessages.value = _chatMessages.value + userMsg
        }

        // Dispatch heavy memory/DB/screen capture & reflex work off the Main UI thread
        textPrepJob?.cancel()
        textPrepJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                var promptToSend = if (trimmed.isNotBlank()) trimmed else "Describe this attached image and help me understand it."

                // Implicit memory auto-extraction: continuously learn user facts from chat
                if (trimmed.isNotBlank()) {
                    AuraMemoryManager.extractAndSaveImplicitFacts(getApplication<Application>(), trimmed)
                }

                // Cross-session context search if user asks about past conversations or memory
                val lowerPrompt = trimmed.lowercase()
                val crossChatTriggers = listOf(
                    "pichhli chat", "pichli chat", "pichhli baar", "pichli baar", "previous chat",
                    "past conversation", "purani chat", "pehle baat", "pehle wali chat",
                    "doosri chat", "dusri chat", "last chat", "earlier chat",
                    "kya decide hua tha", "maine pehle bataya", "maine last time", "yaad hai pichli"
                )
                if (crossChatTriggers.any(lowerPrompt::contains)) {
                    val pastSnippets = repository.searchPastConversations(
                        query = trimmed,
                        excludeSessionId = currentSessionId
                    )
                    if (pastSnippets.isNotEmpty()) {
                        val pastContext = pastSnippets.joinToString("\n")
                        promptToSend = "$promptToSend\n\n[Relevant Past Conversation Context]:\n$pastContext"
                    }
                }

                // Exclude explicit screenshot/capture tool actions or external app actions from auto screen capture
                val isScreenshotAction = lowerPrompt.contains("screenshot") || lowerPrompt.contains("screen shot") || lowerPrompt.contains("screen capture")
                val isExternalAppAction = lowerPrompt.contains("whatsapp") || lowerPrompt.contains("whatsap") ||
                        lowerPrompt.contains("call") || lowerPrompt.contains("dial") ||
                        lowerPrompt.contains("phone") || lowerPrompt.contains("youtube") ||
                        lowerPrompt.contains("instagram") || lowerPrompt.contains("telegram") ||
                        lowerPrompt.contains("meta ai") || lowerPrompt.contains("meta se")

                // If user asks about understanding/reading the screen and hasn't manually attached an image, inject active screen context & visual capture
                val isScreenRelated = !isScreenshotAction && !isExternalAppAction && attached == null && (
                    lowerPrompt.contains("screen") ||
                    lowerPrompt.contains("ye kya chal raha") ||
                    lowerPrompt.contains("dekh kar") ||
                    lowerPrompt.contains("dekh kr") ||
                    lowerPrompt.contains("ye page") ||
                    lowerPrompt.contains("page padho") ||
                    lowerPrompt.contains("padh kar") ||
                    lowerPrompt.contains("padh kr") ||
                    lowerPrompt.contains("padh do") ||
                    lowerPrompt.contains("padh lo") ||
                    lowerPrompt.contains("padho") ||
                    lowerPrompt.contains("kya likha") ||
                    lowerPrompt.contains("kya likha hai") ||
                    lowerPrompt.contains("summarize") ||
                    lowerPrompt.contains("read this") ||
                    lowerPrompt.contains("read screen") ||
                    lowerPrompt.contains("what's on screen") ||
                    lowerPrompt.contains("what is on my screen") ||
                    lowerPrompt.contains("batao isme") ||
                    lowerPrompt.contains("kiski post") ||
                    lowerPrompt.contains("kisne bheja") ||
                    lowerPrompt.contains("ye dekho")
                )
                var autoScreenCaptureBytes: ByteArray? = null
                if (isScreenRelated) {
                    val a11y = com.aura.assistant.IshaAccessibilityService.instance
                    if (a11y != null) {
                        val screenSummary = a11y.getScreenTextHierarchy()
                        if (screenSummary.isNotBlank() && !screenSummary.startsWith("Screen is empty")) {
                            promptToSend = "$promptToSend\n\n[Active Screen Context]:\n$screenSummary"
                        }
                        autoScreenCaptureBytes = withTimeoutOrNull(600L) {
                            suspendCancellableCoroutine<ByteArray?> { cont ->
                                a11y.takeOptimizedScreenCapture(maxDim = 640, quality = 60) { bytes ->
                                    if (cont.isActive) cont.resume(bytes)
                                }
                            }
                        }
                    } else {
                        // Gemini-style Assist fallback when Accessibility Service is disabled
                        val assistSnap = com.aura.assistant.ai.IshaVoiceContextBridge.peekPendingAssistSnapshot(consume = true)
                        if (assistSnap != null) {
                            if (!assistSnap.screenText.isNullOrBlank()) {
                                promptToSend = "$promptToSend\n\n[Active Screen Context (Assist)]:\n${assistSnap.screenText}"
                            }
                            if (assistSnap.screenshotJpeg != null && assistSnap.screenshotJpeg.isNotEmpty()) {
                                autoScreenCaptureBytes = assistSnap.screenshotJpeg
                            }
                        }
                    }
                }

                val contextPlan = ConversationContext.prepare(currentSessionId, previousHistory, promptToSend)
                userMsg.titleChoice = contextPlan.selection
                if (contextPlan.notes.isNotBlank()) {
                    promptToSend += "\n\n[Decisions from this chat]\n" + contextPlan.notes
                }

                // ⚡ Tier 0: Zero-Latency On-Device Reflex Engine (non-blocking suspend execution off Main thread)
                if (attached == null && trimmed.isNotBlank()) {
                    val reflex = contextPlan.answer?.let {
                        com.aura.assistant.brain.OfflineReflexResult("conversation_context", it, true)
                    } ?: com.aura.assistant.autonomy.ReminderFollowup.answer(
                        getApplication(), currentSessionId, previousHistory, trimmed)?.let {
                        com.aura.assistant.brain.OfflineReflexResult("reminder_followup", it.text, true, it.id)
                    } ?: com.aura.assistant.brain.OfflineReflexEngine.tryExecute(getApplication(), trimmed)
                    if (reflex != null) {
                        withContext(Dispatchers.Main) {
                            executeOfflineReflexTurn(currentSessionId, reflex)
                            _isGenerating.value = false
                            processNextPendingCommand()
                        }
                        return@launch
                    }
                }

                // 2. Prepare streaming Assistant Message on Main
                val assistantMsgId = UUID.randomUUID().toString()
                val assistantMsg = ChatMessage(
                    id = assistantMsgId,
                    sessionId = currentSessionId,
                    role = MessageRole.ASSISTANT,
                    text = "",
                    isStreaming = true
                )
                withContext(Dispatchers.Main) {
                    _chatMessages.value = _chatMessages.value + assistantMsg
                }

                // 3. Initiate Stream with history prior to current prompt
                chatService.sendChatStream(
                    history = contextPlan.history,
                    newPrompt = promptToSend,
                    imageBytes = attached?.bytes ?: autoScreenCaptureBytes,
                    callback = object : ChatStreamCallback {
                        override fun onToken(chunk: String) {
                            viewModelScope.launch(Dispatchers.Main) {
                                val current = _chatMessages.value.toMutableList()
                                val idx = current.indexOfFirst { it.id == assistantMsgId }
                                if (idx != -1) {
                                    val existing = current[idx]
                                    current[idx] = existing.copy(text = existing.text + chunk, isStreaming = true)
                                    _chatMessages.value = current
                                }
                            }
                        }

                        override fun onToolStart(toolName: String, args: String) {
                            val friendly = getFriendlyToolLabel(toolName)
                            com.aura.assistant.IshaBackgroundWorkService.updateProgress(getApplication(), friendly)
                            viewModelScope.launch(Dispatchers.Main) {
                                val toolMsg = ChatMessage(
                                    sessionId = currentSessionId,
                                    role = MessageRole.TOOL,
                                    text = friendly,
                                    toolName = toolName,
                                    toolArgs = args,
                                    toolResult = null,
                                    isStreaming = true
                                )
                                val current = _chatMessages.value.toMutableList()
                                val assistantIdx = current.indexOfFirst { it.id == assistantMsgId }
                                if (assistantIdx != -1) {
                                    current.add(assistantIdx, toolMsg)
                                } else {
                                    current.add(toolMsg)
                                }
                                _chatMessages.value = current
                            }
                        }

                        override fun onToolExecution(toolName: String, args: String, result: String) {
                            viewModelScope.launch(Dispatchers.Main) {
                                val current = _chatMessages.value.toMutableList()
                                val pendingToolIdx = current.indexOfLast { it.role == MessageRole.TOOL && it.toolName == toolName && it.isStreaming }
                                if (pendingToolIdx != -1) {
                                    val existing = current[pendingToolIdx]
                                    current[pendingToolIdx] = existing.copy(
                                        text = result,
                                        toolResult = result,
                                        isStreaming = false
                                    )
                                } else {
                                    val toolMsg = ChatMessage(
                                        sessionId = currentSessionId,
                                        role = MessageRole.TOOL,
                                        text = result,
                                        toolName = toolName,
                                        toolArgs = args,
                                        toolResult = result,
                                        isStreaming = false
                                    )
                                    val assistantIdx = current.indexOfFirst { it.id == assistantMsgId }
                                    if (assistantIdx != -1) {
                                        current.add(assistantIdx, toolMsg)
                                    } else {
                                        current.add(toolMsg)
                                    }
                                }
                                _chatMessages.value = current
                            }
                        }

                        override fun onComplete(fullText: String) {
                            val completedCopy = fullText
                            viewModelScope.launch(Dispatchers.Main) {
                                val current = _chatMessages.value.toMutableList()
                                val idx = current.indexOfFirst { it.id == assistantMsgId }
                                var finalDisplay = completedCopy
                                if (idx != -1) {
                                    val existing = current[idx]
                                    finalDisplay = if (existing.text.isNotBlank()) existing.text else completedCopy
                                    current[idx] = existing.copy(text = finalDisplay, isStreaming = false)
                                    _chatMessages.value = current
                                }
                                _isGenerating.value = false
                                com.aura.assistant.ai.IshaVoiceContextBridge.clearToolResetSuppression()
                                com.aura.assistant.IshaBackgroundWorkService.finish(
                                    context = getApplication(),
                                    previewText = finalDisplay,
                                    notifyUser = !com.aura.assistant.AuraDynamicIsland.isAppInForeground
                                )
                                saveCurrentMessages()
                                processNextPendingCommand()
                            }
                        }

                        override fun onError(errorMessage: String) {
                            viewModelScope.launch(Dispatchers.Main) {
                                val current = _chatMessages.value.toMutableList()
                                val idx = current.indexOfFirst { it.id == assistantMsgId }
                                if (idx != -1) {
                                    val existing = current[idx]
                                    val errorDisplay = if (existing.text.isNotBlank()) existing.text else "⚠️ $errorMessage"
                                    current[idx] = existing.copy(text = errorDisplay, isStreaming = false)
                                    _chatMessages.value = current
                                }
                                _isGenerating.value = false
                                com.aura.assistant.ai.IshaVoiceContextBridge.clearToolResetSuppression()
                                com.aura.assistant.IshaBackgroundWorkService.cancel(getApplication())
                                saveCurrentMessages()
                                processNextPendingCommand()
                            }
                        }
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "onSendTextMessage async dispatch failed: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    _isGenerating.value = false
                    com.aura.assistant.ai.IshaVoiceContextBridge.clearToolResetSuppression()
                    processNextPendingCommand()
                }
            }
        }
    }

    fun stopGeneration() {
        textPrepJob?.cancel()
        textPrepJob = null
        com.aura.assistant.IshaBackgroundWorkService.cancel(getApplication())
        if (_isGenerating.value) {
            chatService.cancelCurrentGeneration()
            _isGenerating.value = false
            com.aura.assistant.ai.IshaVoiceContextBridge.clearToolResetSuppression()
            val current = _chatMessages.value.toMutableList()
            val iterator = current.listIterator()
            while (iterator.hasNext()) {
                val msg = iterator.next()
                if (msg.isStreaming) {
                    if (msg.role == MessageRole.ASSISTANT && msg.text.isBlank()) {
                        iterator.remove()
                    } else {
                        iterator.set(msg.copy(isStreaming = false))
                    }
                }
            }
            _chatMessages.value = current
            saveCurrentMessages()
            processNextPendingCommand()
        }
    }

    fun setCallAnnouncementEnabled(enabled: Boolean) {
        com.aura.assistant.ui.components.IshaSettingsManager.setCallAnnouncement(getApplication(), enabled)
    }

    fun regenerateLastMessage() {
        val msgs = _chatMessages.value
        val lastUserMsg = msgs.lastOrNull { it.role == MessageRole.USER } ?: return
        val lastUserIdx = msgs.indexOf(lastUserMsg)
        _chatMessages.value = msgs.take(lastUserIdx)
        onSendTextMessage(lastUserMsg.text)
    }

    private fun saveCurrentMessages() {
        val currentSessionId = _activeSessionId.value
        if (currentSessionId.isNotBlank()) {
            val msgs = _chatMessages.value
            viewModelScope.launch(Dispatchers.IO) {
                repository.saveMessages(currentSessionId, msgs)
                val all = repository.getAllSessions()
                _sessions.value = all
                all.find { it.id == currentSessionId }?.let { sess ->
                    com.aura.assistant.sync.IshaCloudSyncBridge.syncSessionToCloud(getApplication(), sess, msgs)
                }
            }
        }
    }

    // ── Voice Mode Controls ────────────────────────────────────────────────────

    private fun isNetworkConnected(): Boolean {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun stopOfflineRecognizer() {
        _offlineVoiceState.value = null
        _offlineVoiceTranscript.value = null
        _offlineVoiceAmplitude.value = null
        val rec = offlineRecognizer ?: return
        offlineRecognizer = null
        viewModelScope.launch(Dispatchers.Main) {
            try {
                rec.cancel()
                rec.destroy()
            } catch (_: Exception) {}
            if (voiceState.value == AuraLiveState.IDLE || voiceState.value == AuraLiveState.ERROR) {
                com.aura.assistant.audio.IshaBluetoothAudioRouter.releaseVoiceRoute(getApplication())
            }
        }
    }

    private fun startOfflineVoiceFallback() {
        val app = getApplication<Application>()
        val hasMic = ContextCompat.checkSelfPermission(
            app, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic || !SpeechRecognizer.isRecognitionAvailable(app)) {
            stopOfflineRecognizer()
            _offlineVoiceState.value = AuraLiveState.ERROR
            _offlineVoiceTranscript.value = "Offline voice unavailable — text command type karein."
            return
        }
        viewModelScope.launch(Dispatchers.Main) {
            try {
                offlineRecognizer?.destroy()
                val hasBtRoute = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val routed = com.aura.assistant.audio.IshaBluetoothAudioRouter.acquireVoiceRoute(app)
                    if (routed) {
                        com.aura.assistant.audio.IshaBluetoothAudioRouter.awaitVoiceRouteReady(app, 400L)
                    }
                    routed
                }
                val rec = SpeechRecognizer.createSpeechRecognizer(app)
                offlineRecognizer = rec
                _offlineVoiceState.value = AuraLiveState.LISTENING
                _offlineVoiceTranscript.value = "Listening..."
                _offlineVoiceAmplitude.value = 0.2f

                rec.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _offlineVoiceState.value = AuraLiveState.LISTENING
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {
                        _offlineVoiceAmplitude.value = ((rmsdB + 2f) / 12f).coerceIn(0.08f, 1.0f)
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        _offlineVoiceState.value = AuraLiveState.THINKING
                    }
                    override fun onError(error: Int) {
                        stopOfflineRecognizer()
                        _offlineVoiceState.value = AuraLiveState.ERROR
                        _offlineVoiceTranscript.value = "Offline voice samajh nahi aaya — tap karke dubara bolein."
                    }
                    override fun onResults(results: Bundle?) {
                        val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val recentTopics = _chatMessages.value.takeLast(4).map { it.text }
                        val spoken = com.aura.assistant.brain.IshaSpeechCorrector.selectBestRecognitionCandidate(
                            candidates,
                            recentTopics
                        )
                        stopOfflineRecognizer()
                        stopVoiceMode()
                        if (spoken.isNotBlank()) {
                            onSendTextMessage(spoken)
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim()
                        if (!partial.isNullOrBlank()) {
                            _offlineVoiceTranscript.value = partial
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val langTag = when (_voiceLanguage.value) {
                    "hindi" -> "hi-IN"
                    else -> "en-IN"
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                }
                rec.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Offline voice fallback failed: ${e.message}")
                stopOfflineRecognizer()
                _offlineVoiceState.value = AuraLiveState.ERROR
            }
        }
    }

    private fun connectVoiceOrOfflineFallback() {
        if (isNetworkConnected()) {
            stopOfflineRecognizer()
            liveClient.connect()
        } else {
            startOfflineVoiceFallback()
        }
    }

    fun openChatTab() {
        _activeHomeTab.value = IshaHomeTab.CHAT
    }

    fun openDotTab(runCheckInIfDue: Boolean = true) {
        val app = getApplication<Application>()
        com.aura.assistant.proactive.IshaDotEngine.init(app)
        com.aura.assistant.proactive.IshaDotEngine.markAllSeen(app)
        _activeHomeTab.value = IshaHomeTab.DOT
        if (runCheckInIfDue) {
            viewModelScope.launch(Dispatchers.IO) {
                com.aura.assistant.proactive.IshaDotEngine.runProactiveCheckIn(
                    context = app,
                    force = false,
                    notifyIfBackgrounded = false
                )
            }
        }
    }

    fun triggerDotPulseNow() {
        val app = getApplication<Application>()
        dotGenerationJob?.cancel()
        dotGenerationJob = viewModelScope.launch(Dispatchers.IO) {
            com.aura.assistant.proactive.IshaDotEngine.runProactiveCheckIn(
                context = app,
                force = true,
                notifyIfBackgrounded = false
            )
        }
    }

    fun toggleDotReaction(messageId: String) {
        com.aura.assistant.proactive.IshaDotEngine.toggleMessageReaction(getApplication(), messageId)
    }

    fun updateDotIdentity(name: String, style: com.aura.assistant.proactive.DotAvatarStyle) {
        com.aura.assistant.proactive.IshaDotEngine.updateIdentity(getApplication(), name, style)
    }

    fun setDotPaused(paused: Boolean) {
        com.aura.assistant.proactive.IshaDotEngine.setPaused(getApplication(), paused)
    }

    fun setDotAsStartScreen(enabled: Boolean) {
        com.aura.assistant.proactive.IshaDotEngine.setAsStartScreen(getApplication(), enabled)
    }

    fun setDotPushEnabled(enabled: Boolean) {
        com.aura.assistant.proactive.IshaDotEngine.setPushEnabled(getApplication(), enabled)
    }

    fun setDotHideScheduled(hide: Boolean) {
        com.aura.assistant.proactive.IshaDotEngine.setHideScheduled(getApplication(), hide)
    }

    fun clearDotFeed() {
        com.aura.assistant.proactive.IshaDotEngine.clearMessages(getApplication())
    }

    fun dismissDotActivity(item: com.aura.assistant.proactive.DotActivityItem) {
        com.aura.assistant.proactive.IshaDotEngine.dismissActivityItem(getApplication(), item)
    }

    fun stopDotGeneration() {
        dotGenerationJob?.cancel()
        dotGenerationJob = null
        chatService.cancelCurrentGeneration()
        com.aura.assistant.proactive.IshaDotEngine.setThinking(false)
    }

    fun sendDotMessage(prompt: String) {
        val app = getApplication<Application>()
        val trimmed = prompt.trim()
        val attached = _selectedAttachment.value
        if (trimmed.isBlank() && attached == null) return
        _selectedAttachment.value = null
        triggerLightHaptic()

        val displayUserText = trimmed.ifBlank { "Attached image" }
        com.aura.assistant.proactive.IshaDotEngine.appendUserMessage(app, displayUserText, attached?.uri?.toString())
        val lower = trimmed.lowercase(Locale.ROOT)

        dotGenerationJob?.cancel()
        dotGenerationJob = viewModelScope.launch(Dispatchers.IO) {
            com.aura.assistant.proactive.IshaDotEngine.setThinking(true)
            try {
                if (trimmed.isNotBlank()) {
                    AuraMemoryManager.extractAndSaveImplicitFacts(app, trimmed)
                }

                // Instant built-in Dot actions
                if (attached == null && (lower == "check-in karo" || lower == "pulse check" || lower == "dot check-in")) {
                    com.aura.assistant.proactive.IshaDotEngine.runProactiveCheckIn(app, force = true)
                    return@launch
                }
                if (attached == null && (lower == "abhi nahi" || lower == "baad mein" || lower == "later")) {
                    val salutation = AuraMemoryManager.getResolvedSalutation(app)
                    com.aura.assistant.proactive.IshaDotEngine.appendDotReply(
                        context = app,
                        text = "Bilkul $salutation, koi jaldi nahi! Jab zaroorat ho bas ping kar dena.",
                        category = "Reply"
                    )
                    return@launch
                }
                if (attached == null && (lower == "aaj ka agenda batao" || lower == "schedule details" || lower == "pending tasks dikhao")) {
                    val snap = com.aura.assistant.proactive.IshaDotEngine.collectSignals(app)
                    val summary = com.aura.assistant.proactive.IshaDotEngine.buildOfflinePulse(
                        AuraMemoryManager.getResolvedSalutation(app),
                        snap
                    )
                    com.aura.assistant.proactive.IshaDotEngine.appendDotReply(
                        context = app,
                        text = summary,
                        category = "Agenda",
                        quickReplies = listOf("Check-in karo", "Open in Chat")
                    )
                    return@launch
                }
                if (lower == "open in chat") {
                    withContext(Dispatchers.Main) { openChatTab() }
                    return@launch
                }

                if (attached == null && trimmed.isNotBlank()) {
                    val cleanupMsg = com.aura.assistant.proactive.IshaDotEngine.clearStaleTasksAndReminders(app, trimmed)
                    if (cleanupMsg != null) {
                        com.aura.assistant.proactive.IshaDotEngine.appendDotReply(
                            context = app,
                            text = cleanupMsg,
                            category = "Action",
                            quickReplies = listOf("Check-in karo", "Thik hai")
                        )
                        return@launch
                    }
                }

                if (attached == null && trimmed.isNotBlank()) {
                    val reflex = com.aura.assistant.brain.OfflineReflexEngine.tryExecute(app, trimmed)
                    if (reflex != null) {
                        com.aura.assistant.proactive.IshaDotEngine.appendDotReply(
                            context = app,
                            text = reflex.naturalResponse,
                            category = "Action",
                            quickReplies = listOf("Thik hai")
                        )
                        com.aura.assistant.proactive.IshaDotEngine.refreshActivities(app)
                        return@launch
                    }
                }

                val history = com.aura.assistant.proactive.IshaDotEngine.messages.value
                    .dropLast(1)
                    .takeLast(8)
                    .map { m ->
                        ChatMessage(
                            sessionId = "isha_dot",
                            role = if (m.sender == com.aura.assistant.proactive.DotSender.USER) MessageRole.USER else MessageRole.ASSISTANT,
                            text = m.text,
                            timestamp = m.timestamp
                        )
                    }

                val signals = com.aura.assistant.proactive.IshaDotEngine.collectSignals(app)
                val dotPrompt = buildString {
                    appendLine(displayUserText)
                    appendLine()
                    appendLine("[ISHA Dot Context]: Reply inside Dot companion mode concisely (1-4 natural sentences, friend-like Roman Hinglish). Use feminine Hindi/Hinglish verbs ('karti hoon', 'bhejti hoon', 'batati hoon') — never masculine. Active local status: ${signals.agendaSummary}")
                    if (signals.attentionItems.isNotEmpty()) {
                        appendLine("Needs attention: ${signals.attentionItems.joinToString("; ")}")
                    }
                }

                val replyDeferred = CompletableDeferred<String>()
                chatService.sendChatStream(
                    history = history,
                    newPrompt = dotPrompt,
                    imageBytes = attached?.bytes,
                    callback = object : ChatStreamCallback {
                        val buf = StringBuilder()
                        override fun onToken(chunk: String) { buf.append(chunk) }
                        override fun onToolExecution(toolName: String, args: String, result: String) {}
                        override fun onComplete(fullText: String) {
                            val finalMsg = if (fullText.isNotBlank()) fullText else buf.toString()
                            if (!replyDeferred.isCompleted) replyDeferred.complete(finalMsg.trim())
                        }
                        override fun onError(errorMessage: String) {
                            if (!replyDeferred.isCompleted) {
                                replyDeferred.complete("⚠️ ${errorMessage.ifBlank { "Abhi connect nahi ho pa rahi hoon." }}")
                            }
                        }
                    }
                )
                val finalReply = withTimeoutOrNull(45_000L) { replyDeferred.await() }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { com.aura.assistant.proactive.IshaDotEngine.enforceFemaleSelfGrammar(it) }
                    ?: "Thodi network problem lag rahi hai Boss, ek baar phir try karein?"

                com.aura.assistant.proactive.IshaDotEngine.appendDotReply(
                    context = app,
                    text = finalReply,
                    category = "Reply"
                )
                com.aura.assistant.proactive.IshaDotEngine.refreshActivities(app)
            } finally {
                com.aura.assistant.proactive.IshaDotEngine.setThinking(false)
            }
        }
    }

    fun startVoiceMode() {
        startVoiceModeWithHistory(
            ConversationContext.prepare(_activeSessionId.value, _chatMessages.value, "").voiceText()
        )
    }

    fun startDotVoiceCall() {
        startVoiceModeWithHistory(com.aura.assistant.proactive.IshaDotEngine.buildDotVoiceContext())
    }

    private fun startVoiceModeWithHistory(sessionHistoryText: String) {
        _isVoiceModeActive.value = true

        // 🔗 Unbroken Context Bridge: Carry recent conversation or Dot companion turns into Voice Mode
        liveClient.setSessionHistory(sessionHistoryText)

        val app = getApplication<Application>()
        runCatching { com.aura.assistant.audio.IshaBluetoothAudioRouter.acquireVoiceRoute(app) }
        runCatching {
            com.aura.assistant.audio.IshaBluetoothMediaSession.setVoiceSessionActive(app, true) {
                stopVoiceMode()
            }
        }
        try {
            val pauseIntent = Intent(app, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_PAUSE
            }
            app.startService(pauseIntent)
        } catch (_: Exception) {}
        // Fast startup: 100ms is sufficient for AudioRecord mic release and binder IPC.
        viewModelScope.launch {
            kotlinx.coroutines.delay(100)
            connectVoiceOrOfflineFallback()
            val assistSnap = com.aura.assistant.ai.IshaVoiceContextBridge.peekPendingAssistSnapshot(consume = true)
            if (assistSnap != null && (assistSnap.screenshotJpeg != null || !assistSnap.screenText.isNullOrBlank())) {
                val liveReady = withTimeoutOrNull(4500L) {
                    liveClient.liveState.first {
                        it == AuraLiveState.LISTENING || it == AuraLiveState.SPEAKING
                    }
                }
                if (liveReady != null && _isVoiceModeActive.value) {
                    assistSnap.screenshotJpeg?.let { jpeg ->
                        liveClient.sendScreenJpeg(jpeg, forceSend = true)
                    }
                    val screenTxt = assistSnap.screenText?.take(900).orEmpty()
                    if (screenTxt.isNotBlank()) {
                        liveClient.sendTextMessage(
                            "[Assist Screen Context from ${assistSnap.packageName ?: "active app"}]: $screenTxt. Use this ONLY if Boss asks about their screen right now."
                        )
                    }
                }
            }
        }
    }

    fun stopVoiceMode() {
        stopOfflineRecognizer()
        stopLiveScreenShare()
        stopLiveCamera()
        _isVoiceModeActive.value = false
        liveClient.disconnect()
        IshaDynamicIsland.hide()
        com.aura.assistant.AuraDynamicIsland.hide()
        val app = getApplication<Application>()
        runCatching { com.aura.assistant.audio.IshaBluetoothMediaSession.setVoiceSessionActive(app, false) }
        runCatching { com.aura.assistant.audio.IshaBluetoothAudioRouter.releaseVoiceRoute(app) }
        try {
            val resumeIntent = Intent(app, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_RESUME
            }
            app.startService(resumeIntent)
        } catch (_: Exception) {}
    }

    fun setBluetoothAudioRoutingEnabled(enabled: Boolean) {
        val app = getApplication<Application>()
        com.aura.assistant.ui.components.IshaSettingsManager.setBluetoothAudioRoutingEnabled(app, enabled)
        if (!enabled) {
            com.aura.assistant.audio.IshaBluetoothAudioRouter.releaseVoiceRoute(app)
        } else {
            com.aura.assistant.audio.IshaBluetoothAudioRouter.refreshStatus(app)
        }
    }

    fun toggleBluetoothSpeakerRoute() {
        com.aura.assistant.audio.IshaBluetoothAudioRouter.toggleSpeakerOverride(getApplication())
    }

    fun openDefaultAssistantChooser() {
        com.aura.assistant.audio.IshaBluetoothAudioRouter.launchDefaultAssistantSettings(getApplication())
    }

    fun onMicButtonPressed() {
        if (_isVoiceModeActive.value) {
            stopVoiceMode()
        } else {
            startVoiceMode()
        }
    }

    fun retryConnection() {
        liveClient.disconnect()
        viewModelScope.launch {
            kotlinx.coroutines.delay(300)
            connectVoiceOrOfflineFallback()
        }
    }

    fun setVoiceMuted(muted: Boolean) {
        liveClient.setMuted(muted)
    }

    fun sendImageToLive(jpegBytes: ByteArray, prompt: String = "") {
        liveClient.sendImageChunk(jpegBytes)
        if (prompt.isNotBlank()) {
            liveClient.sendTextMessage(prompt)
        }
    }

    // ── Gemini Live True Screen Share (Continuous Real-time View) ───────────────

    fun startLiveScreenShare() {
        if (_isLiveScreenSharing.value) return
        if (_isLiveCameraActive.value) stopLiveCamera()
        _isLiveScreenSharing.value = true
        liveClient.resetVisualFrameSampler()

        // Ensure voice mode / Live connection is active
        if (!_isVoiceModeActive.value) {
            startVoiceMode()
        }

        screenShareJob?.cancel()
        screenShareJob = viewModelScope.launch(Dispatchers.IO) {
            var isFirstFrame = true
            while (isActive && _isLiveScreenSharing.value) {
                val a11y = com.aura.assistant.IshaAccessibilityService.instance
                if (a11y != null) {
                    val frameDeferred = CompletableDeferred<ByteArray?>()
                    a11y.takeOptimizedScreenCapture(maxDim = 640, quality = 60) { bytes: ByteArray? ->
                        frameDeferred.complete(bytes)
                    }
                    val bytes = withTimeoutOrNull(1800L) { frameDeferred.await() }
                    if (bytes != null && bytes.isNotEmpty() && _isLiveScreenSharing.value) {
                        // Ultra-fast 640px JPEG (~25KB) stream matching official Google Gemini Live
                        liveClient.sendScreenJpeg(bytes, forceSend = isFirstFrame)
                        if (isFirstFrame) {
                            isFirstFrame = false
                            val quickText = a11y.getScreenTextHierarchy().take(1200)
                            liveClient.sendTextMessage(
                                "Boss has started live screen sharing. You are now seeing their device screen in real-time. " +
                                "Active screen content: $quickText. Greet Boss briefly, tell them what you see on screen, and let them know you are watching and ready to help."
                            )
                        }
                    }
                }
                delay(900L) // Continuous live stream at ~1 FPS matching Gemini Live
            }
        }
    }

    fun stopLiveScreenShare() {
        if (!_isLiveScreenSharing.value) return
        _isLiveScreenSharing.value = false
        screenShareJob?.cancel()
        screenShareJob = null
        try {
            com.aura.assistant.AuraDynamicIsland.hide()
        } catch (_: Exception) {}
        liveClient.sendTextMessage("Boss has stopped screen sharing.")
    }

    fun toggleLiveScreenShare() {
        if (_isLiveScreenSharing.value) {
            stopLiveScreenShare()
        } else {
            startLiveScreenShare()
        }
    }

    // ── Gemini Live Real-Time CameraX Video Stream ─────────────────────────────

    fun startLiveCamera() {
        if (_isLiveCameraActive.value) return
        if (_isLiveScreenSharing.value) stopLiveScreenShare()
        sentFirstLiveCameraFrame = false
        _isLiveCameraActive.value = true
        liveClient.resetVisualFrameSampler()
        if (!_isVoiceModeActive.value) {
            startVoiceMode()
        }
    }

    fun stopLiveCamera() {
        if (!_isLiveCameraActive.value) return
        _isLiveCameraActive.value = false
        sentFirstLiveCameraFrame = false
        liveClient.sendTextMessage("Boss has turned off live camera video.")
    }

    fun onLiveCameraFrame(bitmap: Bitmap) {
        if (!_isLiveCameraActive.value || bitmap.isRecycled) return
        val state = liveClient.liveState.value
        if (state == AuraLiveState.IDLE || state == AuraLiveState.CONNECTING || state == AuraLiveState.ERROR) return
        val isFirst = !sentFirstLiveCameraFrame
        if (isFirst) {
            sentFirstLiveCameraFrame = true
        }
        liveClient.sendScreenBitmap(bitmap, forceSend = isFirst)
        if (isFirst) {
            liveClient.sendTextMessage(
                "Boss has turned on live camera video. You can now see what their camera is looking at in real time. Briefly greet them or describe what you see."
            )
        }
    }

    fun captureAndSendScreenToLive(onResult: (Boolean) -> Unit = {}) {
        startLiveScreenShare()
        onResult(true)
    }

    fun sendLivePrompt(prompt: String) {
        liveClient.sendTextMessage(prompt)
    }

    // ── Text-to-Speech (Read Aloud) ────────────────────────────────────────────
    // Disabled: User strictly requested no TTS speech
    fun speakText(text: String) {
        tts?.stop()
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    // ── Bottom Sheet & Settings ────────────────────────────────────────────────

    fun showToolsSheet() { _isToolsSheetVisible.value = true }
    fun hideToolsSheet() { _isToolsSheetVisible.value = false }

    fun showSettings() { _isSettingsVisible.value = true }
    fun hideSettings() { _isSettingsVisible.value = false }

    fun showApiKeyScreen() { _isApiKeyScreenVisible.value = true }
    fun hideApiKeyScreen() { _isApiKeyScreenVisible.value = false }

    fun showPluginStore() { _isPluginStoreVisible.value = true }
    fun hidePluginStore() { _isPluginStoreVisible.value = false }

    fun setWakeWordEnabled(enabled: Boolean) {
        _isWakeWordEnabled.value = enabled
        prefs.edit().putBoolean("wake_word_enabled", enabled).apply()
        val app = getApplication<Application>()
        try {
            app.getSharedPreferences("isha_app_settings", Context.MODE_PRIVATE)
                .edit().putBoolean("wake_word_enabled", enabled).apply()
        } catch (_: Exception) {}
        try {
            val serviceIntent = Intent(app, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_CONFIG
                putExtra(WakeWordService.EXTRA_WAKE_ENABLED, enabled)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(serviceIntent)
            } else {
                app.startService(serviceIntent)
            }
        } catch (_: Exception) {}
        app.sendBroadcast(Intent("com.aura.assistant.WAKE_WORD_TOGGLE").apply {
            putExtra("enabled", enabled)
            setPackage(app.packageName)
        })
    }

    fun setShakeEnabled(enabled: Boolean) {
        _isShakeEnabled.value = enabled
        prefs.edit().putBoolean("shake_enabled", enabled).apply()
        val app = getApplication<Application>()
        try {
            val serviceIntent = Intent(app, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_CONFIG
                putExtra(WakeWordService.EXTRA_SHAKE_ENABLED, enabled)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(serviceIntent)
            } else {
                app.startService(serviceIntent)
            }
        } catch (_: Exception) {}
        app.sendBroadcast(Intent("com.aura.assistant.SHAKE_TOGGLE").apply {
            putExtra("enabled", enabled)
            setPackage(app.packageName)
        })
    }

    fun setMessageSpeakEnabled(enabled: Boolean) {
        _isMessageSpeakEnabled.value = enabled
        com.aura.assistant.ui.components.IshaSettingsManager.setMessageSpeak(getApplication(), enabled)
    }

    fun setTextSize(size: String) {
        com.aura.assistant.ui.components.IshaSettingsManager.setTextSize(getApplication(), size)
        textSize.value = size
    }

    fun setSelectedVoice(voice: String) {
        com.aura.assistant.ui.components.IshaSettingsManager.setVoice(getApplication(), voice)
        selectedVoice.value = voice
        liveClient.setActiveVoice(voice)
    }

    fun setSelectedLanguage(lang: String) {
        com.aura.assistant.ui.components.IshaSettingsManager.setLanguage(getApplication(), lang)
        selectedLanguage.value = lang
        try {
            val loc = when (lang) {
                "Hindi" -> Locale("hi", "IN")
                "English" -> Locale.US
                else -> Locale("en", "IN")
            }
            tts?.language = loc
        } catch (_: Exception) {}
    }

    fun setSoundEnabled(enabled: Boolean) {
        com.aura.assistant.ui.components.IshaSettingsManager.setSoundEnabled(getApplication(), enabled)
        isSoundEnabled.value = enabled
    }

    // ── Persona & Profile Form Setters ─────────────────────────────────────────
    fun setPersonaConfig(config: com.aura.assistant.data.IshaPersonaConfig) {
        com.aura.assistant.data.IshaPersonaPreferences.savePersonaConfig(getApplication(), config)
    }

    fun setAgeGroup(ageGroup: com.aura.assistant.data.UserAgeGroup) {
        com.aura.assistant.data.IshaPersonaPreferences.setAgeGroup(getApplication(), ageGroup)
    }

    fun setSalutation(title: com.aura.assistant.data.SalutationTitle, customTitle: String = "") {
        com.aura.assistant.data.IshaPersonaPreferences.setSalutation(getApplication(), title, customTitle)
    }

    fun setArchetype(archetype: com.aura.assistant.data.PersonaArchetype) {
        com.aura.assistant.data.IshaPersonaPreferences.setArchetype(getApplication(), archetype)
    }

    fun setThemePalette(paletteId: String) {
        com.aura.assistant.data.IshaPersonaPreferences.setThemePalette(getApplication(), paletteId)
    }

    fun setCustomAboutMe(aboutMe: String) {
        com.aura.assistant.data.IshaPersonaPreferences.setCustomAboutMe(getApplication(), aboutMe)
    }

    fun setCustomResponseStyle(style: String) {
        com.aura.assistant.data.IshaPersonaPreferences.setCustomResponseStyle(getApplication(), style)
    }

    /**
     * Switched active user partition: Clears previous user's chat memory and loads target user's private sessions!
     */
    fun switchUser(userProfile: com.aura.assistant.auth.UserProfile) {
        val targetUid = if (userProfile.isLoggedIn && userProfile.provider != "GUEST" && userProfile.uid.isNotBlank() && !userProfile.uid.startsWith("guest")) {
            userProfile.uid
        } else {
            "guest"
        }
        val sanitizedTarget = IshaChatRepository.sanitizeUserId(targetUid)
        if (repository.getCurrentUserId() != sanitizedTarget) {
            Log.i(TAG, "Switching user partition strictly in ViewModel: ${repository.getCurrentUserId()} -> $sanitizedTarget")
            com.aura.assistant.sync.IshaCloudSyncBridge.stopSessionsListener()
            resetAccountContext()
            repository.switchUser(targetUid)
            com.aura.assistant.proactive.IshaDotEngine.reloadForCurrentAccount(getApplication())
            _activeSessionId.value = ""
            _chatMessages.value = emptyList()
            loadInitialSessions()
            if (targetUid != "guest") {
                com.aura.assistant.sync.IshaCloudSyncBridge.syncAllLocalSessionsToCloud(getApplication(), repository)
                com.aura.assistant.sync.IshaCloudSyncBridge.startSessionsListener(getApplication(), repository) {
                    reloadSessionsFromDisk()
                }
            }
        }
    }

    // ── Offline Reflex & Speech Execution ──────────────────────────────────────

    private fun executeOfflineReflexTurn(sessionId: String, reflex: com.aura.assistant.brain.OfflineReflexResult) {
        val toolMsg = ChatMessage(
            sessionId = sessionId,
            role = MessageRole.TOOL,
            text = getFriendlyToolLabel(reflex.toolName),
            toolName = reflex.toolName,
            toolArgs = reflex.referenceId,
            toolResult = if (reflex.success) "success" else "failed",
            isStreaming = false
        )
        val assistantMsg = ChatMessage(
            sessionId = sessionId,
            role = MessageRole.ASSISTANT,
            text = reflex.naturalResponse,
            isStreaming = false
        )
        val updated = _chatMessages.value.toMutableList().apply {
            add(toolMsg)
            add(assistantMsg)
        }
        _chatMessages.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            repository.saveMessages(sessionId, updated)
            _sessions.value = repository.getAllSessions()
        }

        // Automatic TTS voice playback disabled per user requirement: "tts nhi chahiye mujhe tumse"
        // if (_isMessageSpeakEnabled.value) {
        //     speakResponse(reflex.naturalResponse)
        // }
        triggerLightHaptic()
    }

    fun speakResponse(text: String) {
        // Explicitly disabled: User strictly requested no TTS voice playback
        return
    }

    // ── Security Governance (ConfirmationEngine) ───────────────────────────────

    val pendingConfirmation = com.aura.assistant.security.ConfirmationEngine.pending

    fun confirmPendingAction() {
        com.aura.assistant.security.ConfirmationEngine.confirm()
    }

    fun cancelPendingAction() {
        com.aura.assistant.security.ConfirmationEngine.cancel()
    }

    // ── Routine Engine ─────────────────────────────────────────────────────────

    fun evaluateActiveRoutines(): List<com.aura.assistant.autonomy.RoutineEngine.RoutineType> {
        return com.aura.assistant.autonomy.RoutineEngine.evaluateRoutines(getApplication())
    }

    override fun onCleared() {
        super.onCleared()
        stopOfflineRecognizer()
        liveClient.release()
        val app = getApplication<Application>()
        try {
            val resumeIntent = Intent(app, WakeWordService::class.java).apply {
                action = WakeWordService.ACTION_RESUME
            }
            app.startService(resumeIntent)
        } catch (_: Exception) {}
        chatService.cancelCurrentGeneration()
        tts?.shutdown()
    }
}

/** Backward compatibility alias for AuraAssistantViewModel */
typealias AuraAssistantViewModel = IshaAssistantViewModel

