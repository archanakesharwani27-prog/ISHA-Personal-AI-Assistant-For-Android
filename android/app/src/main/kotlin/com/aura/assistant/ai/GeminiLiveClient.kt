package com.aura.assistant.ai

import com.aura.assistant.execution.LocalCommandPlan
import kotlinx.coroutines.sync.withLock
import com.aura.assistant.execution.LocalStep

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import android.util.Log
import com.aura.assistant.audio.AuraDiagnostics
import com.aura.assistant.audio.AuraVadDetector
import com.aura.assistant.audio.MicOwnershipManager
import com.aura.assistant.audio.MicOwner
import com.aura.assistant.config.Secrets
import com.aura.assistant.config.IshaGatewayConfig
import com.aura.assistant.vision.ScreenFrameSampler
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import com.aura.assistant.IshaDynamicIsland
import com.aura.assistant.AuraDynamicIsland
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.sqrt

data class LiveVoiceTurn(
    val userText: String,
    val assistantText: String,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Holds the context of an interrupted turn so it can be merged with the
 * next user utterance — ChatGPT-style context-preserving barge-in.
 */
data class InterruptedContext(
    val userSaid: String,           // What user said before interrupting
    val assistantWasSaying: String, // What AURA was saying when interrupted
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Rolling buffer of recent conversation turns for in-session context.
 * Keeps up to [maxTurns] turns; oldest are dropped automatically.
 */
class ConversationTurnBuffer(private val maxTurns: Int = 30) {
    private val turns = ArrayDeque<LiveVoiceTurn>()

    fun add(turn: LiveVoiceTurn) {
        turns.addLast(turn)
        if (turns.size > maxTurns) turns.removeFirst()
    }

    fun recentTurns(): List<LiveVoiceTurn> = turns.toList()

    fun isEmpty(): Boolean = turns.isEmpty()

    fun clear() = turns.clear()
}

enum class AuraLiveState {
    IDLE,
    WAKE_LISTENING,
    WAKE_DETECTED,
    CONNECTING,
    CONNECTED,
    LISTENING,
    THINKING,
    SPEAKING,
    INTERRUPTED,
    RECOVERY,
    ERROR
}

/**
 * Ultra-low latency Native Gemini Live Client.
 *
 * Implements bidirectional real-time audio streaming (16kHz PCM input -> 24kHz PCM output)
 * over the official Google GenerativeService WebSocket (BidiGenerateContent) using strict camelCase schema.
 */
class GeminiLiveClient(private val context: Context) {

    companion object {
        private const val TAG = "GeminiLiveClient"
        private const val BASE_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        // ╔══════════════════════════════════════════════════════════════════════════════════╗
        // ║ 🔒 STRICTLY FROZEN - DO NOT MODIFY, REVERT, OR RENAME THESE LIVE MODELS          ║
        // ║ Verified & tested on real hardware via live Google Gemini Live WebSocket API.    ║
        // ╚══════════════════════════════════════════════════════════════════════════════════╝
        private const val PRIMARY_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-latest"
        private const val FALLBACK_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-latest"
        const val FROZEN_VOICE_NAME = "Aoede" // 🔒 FROZEN: Sweet natural female persona

        // ── Smart Inactivity Auto-Sleep Timeouts (Multi-Tier Silence Auto-Shutdown) ──
        private const val INITIAL_SILENCE_TIMEOUT_MS = 9_000L    // 9s: session start without spoken command
        private const val FOLLOWUP_SILENCE_TIMEOUT_MS = 12_000L  // 12s: after Isha finishes speaking / turn completes
        private const val BACKGROUND_SILENCE_TIMEOUT_MS = 7_000L // 7s: in background or screen dark/locked
    }

    // ── Smart Inactivity Auto-Sleep State ──────────────────────────────────────
    @Volatile private var lastActivityTimestamp = System.currentTimeMillis()
    @Volatile private var hasUserSpokenInSession = false
    var onInactivityTimeout: (() -> Unit)? = null
    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    fun hasUserSpoken(): Boolean = hasUserSpokenInSession

    private fun isBackgroundOrScreenOff(): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isInteractive = pm?.isInteractive ?: true
            val isForeground = IshaDynamicIsland.isAppInForeground || AuraDynamicIsland.isAppInForeground
            !isInteractive || !isForeground
        } catch (_: Exception) {
            false
        }
    }

    fun refreshActivityTimestamp() {
        lastActivityTimestamp = System.currentTimeMillis()
    }

    private var activeModel = PRIMARY_LIVE_MODEL
    private var isFallbackAttempt = false
    private var activeVoiceName: String = com.aura.assistant.ui.components.IshaSettingsManager.getSavedVoice(context)

    @Volatile
    private var initialChatContext: String = ""

    @Volatile
    var recentChatContext: String = ""
        private set

    fun setSessionHistory(snapshot: String) {
        initialChatContext = snapshot
        recentChatContext = snapshot
    }

    fun setActiveVoice(voice: String) {
        if (voice.isNotBlank()) {
            activeVoiceName = voice
            Log.i(TAG, "Gemini Live voice updated to: $voice")
        }
    }

    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // ── Mute State ────────────────────────────────────────────────────────────
    @Volatile
    private var isMuted = false

    fun setMuted(muted: Boolean) {
        isMuted = muted
        if (muted) {
            _amplitudeFlow.value = 0.0f
        }
    }

    fun isMuted(): Boolean = isMuted

    // ── State Flows for UI / ViewModels ───────────────────────────────────────
    private val _liveState = MutableStateFlow(AuraLiveState.IDLE)
    val liveState: StateFlow<AuraLiveState> = _liveState

    private val _transcriptFlow = MutableStateFlow("")
    val transcriptFlow: StateFlow<String> = _transcriptFlow

    private val _amplitudeFlow = MutableStateFlow(0.0f)
    val amplitudeFlow: StateFlow<Float> = _amplitudeFlow

    private val _turnCompletedFlow = MutableSharedFlow<LiveVoiceTurn>(extraBufferCapacity = 10)
    val turnCompletedFlow: SharedFlow<LiveVoiceTurn> = _turnCompletedFlow.asSharedFlow()

    private val currentUserTurnAccumulator = StringBuilder()
    private val voiceTurnId = java.util.concurrent.atomic.AtomicLong()
    private val voiceActionLock = kotlinx.coroutines.sync.Mutex()
    private val voiceActionResults = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()
    @Volatile private var voiceActionSummary: String? = null

    private val currentAssistantTurnAccumulator = StringBuilder()
    private val confirmationTranscriptBuffer = StringBuilder()

    // ── Context-Preserving Barge-In (ChatGPT style) ───────────────────────────
    // When user interrupts AURA mid-speech, the partial context is NOT discarded.
    // It is stored here and silently injected into the next user turn so AURA
    // always responds with full conversational awareness.
    @Volatile
    private var interruptedContext: InterruptedContext? = null

    // Fast barge-in state: when user interrupts, suppress residual incoming server audio chunks
    @Volatile
    private var isBargeInActive = false
    @Volatile
    private var bargeInActivatedAtMs = 0L

    // Rolling buffer of completed turns for in-session context continuity (up to 30 turns ~ 10-15 minutes)
    private val turnBuffer = ConversationTurnBuffer(maxTurns = 30)

    // Rolling record of tools executed in this voice session
    private val recentVoiceActions = ArrayDeque<String>()

    fun recordVoiceToolAction(toolName: String, argsSummary: String) {
        val entry = "Ran tool '$toolName' ($argsSummary)"
        if (recentVoiceActions.size >= 10) recentVoiceActions.removeFirst()
        recentVoiceActions.addLast(entry)
        updateRollingVoiceContext()
    }

    fun updateRollingVoiceContext() {
        val turns = turnBuffer.recentTurns()
        if (turns.isEmpty() && recentVoiceActions.isEmpty()) return

        val sb = StringBuilder()
        if (initialChatContext.isNotBlank()) {
            sb.appendLine(initialChatContext)
            sb.appendLine()
        }

        if (recentVoiceActions.isNotEmpty()) {
            sb.appendLine("⚡ RECENT ACTIONS EXECUTED IN THIS VOICE SESSION:")
            for (action in recentVoiceActions) {
                sb.appendLine("• $action")
            }
            sb.appendLine()
        }

        if (turns.isNotEmpty()) {
            sb.appendLine("💬 ROLLING VOICE SESSION TRANSCRIPT (${turns.size} TURNS):")
            for (turn in turns) {
                sb.appendLine("Boss: ${turn.userText}")
                sb.appendLine("Isha: ${turn.assistantText}")
            }
        }

        recentChatContext = sb.toString().trim().take(8192)
        Log.d(TAG, "Rolling voice context updated (${turns.size} turns, ${recentVoiceActions.size} actions, length=${recentChatContext.length})")
    }

    private val vadDetector = AuraVadDetector()
    private var micJob: Job? = null
    @Volatile private var isMicRecordingActive = false

    // ScreenFrameSampler: adaptive change-detection gating for screen/camera frames.
    // Drops visually identical or too-frequent frames to save Gemini Live token cost.
    private val screenFrameSampler = ScreenFrameSampler { jpegBytes ->
        sendImageChunk(jpegBytes)
    }

    // Adaptive noise floor for speaker barge-in
    private var noiseFloor = 0.02
    @Volatile private var playbackEndTime = 0L
    @Volatile private var bargeInCooldownUntil = 0L
    private var bargeInConsecutiveFrames = 0

    // Reconnection and silence keep-alive state
    @Volatile private var isAutoReconnecting = false
    private var reconnectJob: Job? = null
    @Volatile private var lastAudioSentTime = System.currentTimeMillis()

    // Progressive word streaming (prevents spoiling assistant transcript ahead of spoken audio)
    private val pendingAssistantWords = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private var wordStreamerJob: Job? = null
    private val displayedAssistantText = StringBuilder()

    // ── Pending text queue (for messages sent before LISTENING state) ──────────
    private val pendingTextMessages = ArrayDeque<String>()

    // ── Active Voice Language ("hinglish", "hindi", "english") ──────────────
    @Volatile private var activeLanguage: String = "hinglish"
    var onLanguageChanged: ((String) -> Unit)? = null

    fun setVoiceLanguage(lang: String) {
        val normalized = when (lang.trim().lowercase()) {
            "hindi", "hi", "हिंदी" -> "hindi"
            "english", "en", "अंग्रेजी" -> "english"
            else -> "hinglish"
        }
        val previous = activeLanguage
        activeLanguage = normalized
        Log.i(TAG, "Voice language switched from $previous to $normalized")
        onLanguageChanged?.invoke(normalized)

        if (_liveState.value == AuraLiveState.LISTENING || _liveState.value == AuraLiveState.CONNECTED) {
            val directive = when (normalized) {
                "hindi" -> "[SYSTEM INSTRUCTION: Switch immediately to speaking in fluent, warm Hindi, and provide output transcription in Hindi (Devanagari script). User requested: Hindi.]"
                "english" -> "[SYSTEM INSTRUCTION: Switch immediately to speaking in fluent, friendly English, and provide output transcription in English. User requested: English.]"
                else -> "[SYSTEM INSTRUCTION: Switch immediately to speaking in warm, natural Hinglish (Hindi in Roman script). User requested: Hinglish.]"
            }
            sendTextMessage(directive)
        }
    }

    fun getVoiceLanguage(): String = activeLanguage

    /**
     * Sends an immediate audioStreamEnd event to Gemini Live WebSocket.
     * Triggers instant server turn finalization without waiting for server silence timeout.
     */
    fun sendAudioStreamEnd() {
        if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) return
        val inputObj = JsonObject().apply {
            val realtime = JsonObject().apply {
                addProperty("audioStreamEnd", true)
            }
            add("realtimeInput", realtime)
        }
        webSocket?.send(inputObj.toString())
        Log.d(TAG, "Sent audioStreamEnd (Hybrid VAD fast turn finalization)")
    }

    // ── Native AudioTrack for Instant 24kHz PCM Playback ──────────────────────
    private var audioTrack: AudioTrack? = null
    @Volatile private var currentAudioTrackUsage: Int = -1
    @Volatile private var activeAudioRecord: AudioRecord? = null
    private val audioBufferSize = AudioTrack.getMinBufferSize(
        24000,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT
    )
    private val audioPlaybackChannel = kotlinx.coroutines.channels.Channel<ByteArray>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private var playbackJob: Job? = null

    init {
        initAudioTrack()
        startAudioPlaybackWorker()
        scope.launch {
            _liveState.collect { state ->
                try {
                    if (state == AuraLiveState.IDLE || state == AuraLiveState.ERROR) {
                        com.aura.assistant.AuraDynamicIsland.hide()
                    } else if (!com.aura.assistant.IshaDynamicIsland.isAppInForeground) {
                        com.aura.assistant.AuraDynamicIsland.updateLiveState(context, state, _amplitudeFlow.value)
                    }
                } catch (_: Exception) {}
            }
        }
        scope.launch {
            var lastUpdateMs = 0L
            _amplitudeFlow.collect { amp ->
                val now = System.currentTimeMillis()
                if (now - lastUpdateMs >= 120L) { // Throttle to 8fps max — prevents flooding MainLooper!
                    lastUpdateMs = now
                    try {
                        val st = _liveState.value
                        if (!com.aura.assistant.IshaDynamicIsland.isAppInForeground && (st == AuraLiveState.LISTENING || st == AuraLiveState.SPEAKING)) {
                            com.aura.assistant.AuraDynamicIsland.updateLiveState(context, st, amp)
                        }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun initAudioTrack() {
        try {
            val usage = if (com.aura.assistant.audio.IshaBluetoothAudioRouter.shouldUseCommunicationPlayback()) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            val existing = audioTrack
            if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED && currentAudioTrackUsage == usage) {
                com.aura.assistant.audio.IshaBluetoothAudioRouter.applyPreferredOutput(existing)
                return
            }
            existing?.release()
            currentAudioTrackUsage = usage
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setFlags(AudioAttributes.FLAG_LOW_LATENCY)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(24000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(audioBufferSize * 2, 4096))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            com.aura.assistant.audio.IshaBluetoothAudioRouter.applyPreferredOutput(audioTrack)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize native AudioTrack", e)
        }
    }

    private fun startAudioPlaybackWorker() {
        playbackJob?.cancel()
        playbackJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val chunk = kotlinx.coroutines.withTimeoutOrNull(600L) {
                    audioPlaybackChannel.receiveCatching().getOrNull()
                }
                if (chunk == null) {
                    try {
                        val track = audioTrack
                        if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.pause()
                        }
                    } catch (_: Exception) {}
                    val nextChunk = audioPlaybackChannel.receiveCatching().getOrNull() ?: break
                    writeChunkWithPrime(nextChunk)
                } else {
                    writeChunkWithPrime(chunk)
                }
            }
        }
    }

    private fun writeChunkWithPrime(chunk: ByteArray) {
        try {
            val track = audioTrack ?: return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                // Prime buffer cleanly before play() so Samsung AudioFlinger avoids onset underruns.
                track.write(chunk, 0, chunk.size)
                track.play()
            } else {
                track.write(chunk, 0, chunk.size)
            }
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack playback error", e)
        }
    }

    private fun flushAudioPlayback() {
        while (audioPlaybackChannel.tryReceive().isSuccess) {}
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.setVolume(1.0f)
        } catch (_: Exception) {}
        clearAssistantStreamer()
    }

    private fun enqueueAssistantText(text: String) {
        val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        for (tok in tokens) {
            pendingAssistantWords.add(tok)
        }
        startWordStreamerIfNeeded()
    }

    private fun startWordStreamerIfNeeded() {
        if (wordStreamerJob?.isActive == true) return
        wordStreamerJob = scope.launch(Dispatchers.Default) {
            while (isActive && pendingAssistantWords.isNotEmpty()) {
                val nextWord = pendingAssistantWords.poll() ?: break
                if (displayedAssistantText.isNotEmpty()) {
                    displayedAssistantText.append(" ")
                }
                displayedAssistantText.append(nextWord)
                _transcriptFlow.value = displayedAssistantText.toString()
                delay(175) // Natural human speaking cadence (~3.5 words per second)
            }
            wordStreamerJob = null
        }
    }

    private fun flushPendingAssistantText() {
        while (pendingAssistantWords.isNotEmpty()) {
            val nextWord = pendingAssistantWords.poll() ?: break
            if (displayedAssistantText.isNotEmpty()) {
                displayedAssistantText.append(" ")
            }
            displayedAssistantText.append(nextWord)
        }
        if (displayedAssistantText.isNotEmpty()) {
            _transcriptFlow.value = displayedAssistantText.toString()
        }
    }

    private fun clearAssistantStreamer() {
        wordStreamerJob?.cancel()
        wordStreamerJob = null
        pendingAssistantWords.clear()
        displayedAssistantText.clear()
    }

    private fun ensureAudioPlaybackReady() {
        if (audioTrack == null || audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
            initAudioTrack()
        }
        if (playbackJob == null || playbackJob?.isActive == false) {
            startAudioPlaybackWorker()
        }
    }

    /**
     * Connects to Gemini Live using the primary verified API key.
     */
    fun triggerAutoReconnect() {
        if (_liveState.value == AuraLiveState.IDLE) return
        if (isAutoReconnecting) return
        isAutoReconnecting = true

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            try {
                Log.i(TAG, "Transparent Gemini Live auto-reconnection starting...")
                _liveState.value = AuraLiveState.CONNECTING
                try { webSocket?.close(1000, "Reconnecting") } catch (_: Exception) {}
                webSocket = null
                IshaGatewayConfig.invalidateEphemeralToken()
                delay(300)
                connectInternal()
            } catch (e: Exception) {
                Log.e(TAG, "Auto-reconnect failed: ${e.message}")
            } finally {
                isAutoReconnecting = false
            }
        }
    }

    /**
     * Connects to Gemini Live using the primary verified API key.
     */
    fun connect() {
        if (_liveState.value == AuraLiveState.CONNECTED ||
            _liveState.value == AuraLiveState.CONNECTING ||
            _liveState.value == AuraLiveState.LISTENING ||
            _liveState.value == AuraLiveState.SPEAKING) return

        connectInternal()
    }

    private fun connectInternal() {
        if (!isAutoReconnecting) {
            hasUserSpokenInSession = false
        }
        refreshActivityTimestamp()
        val btRouteActive = com.aura.assistant.audio.IshaBluetoothAudioRouter.acquireVoiceRoute(context)
        com.aura.assistant.audio.IshaBluetoothAudioRouter.setOnRouteChangedListener {
            initAudioTrack()
            com.aura.assistant.audio.IshaBluetoothAudioRouter.applyPreferredInput(activeAudioRecord)
        }
        if (btRouteActive) {
            initAudioTrack()
        }
        ensureAudioPlaybackReady()
        _liveState.value = AuraLiveState.CONNECTING
        AuraDiagnostics.updateLive { it.copy(sessionState = AuraLiveState.CONNECTING, lastError = null) }

        scope.launch {
            val key = Secrets.getActiveGeminiKey(context)
            val url = IshaGatewayConfig.getLiveWsUrlAsync(context, key)
            val request = Request.Builder().url(url).build()

            Log.i(TAG, "Connecting to Gemini Live WS with model: $activeModel (url=${url.take(55)}...)")

            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i(TAG, "WebSocket connected successfully to Gemini Live ($activeModel)")
                    _liveState.value = AuraLiveState.CONNECTED
                    refreshActivityTimestamp()
                    lastAudioSentTime = System.currentTimeMillis()
                    AuraDiagnostics.updateLive { it.copy(wsConnected = true, sessionState = AuraLiveState.CONNECTED) }
                    sendSetupMessage()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    Log.d(TAG, "WS text message received: ${text.take(80)}")
                    handleServerMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val text = bytes.utf8()
                    if (!text.contains("audio/pcm")) {
                        Log.d(TAG, "WS binary message received (${bytes.size} bytes): ${text.take(80)}")
                    }
                    handleServerMessage(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.i(TAG, "WebSocket closing: $code / $reason")
                    webSocket.close(1000, null)
                    if (_liveState.value != AuraLiveState.IDLE) {
                        triggerAutoReconnect()
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.i(TAG, "WebSocket closed: $code / $reason")
                    if (_liveState.value != AuraLiveState.IDLE) {
                        triggerAutoReconnect()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    Log.w(TAG, "WebSocket failure on $activeModel: ${t.message}, HTTP=$code")
                    if (_liveState.value != AuraLiveState.IDLE) {
                        triggerAutoReconnect()
                    } else {
                        IshaGatewayConfig.invalidateEphemeralToken()
                        stopMicRecording()
                        _liveState.value = AuraLiveState.ERROR
                        AuraDiagnostics.updateLive { it.copy(wsConnected = false, lastError = t.message, sessionState = AuraLiveState.ERROR) }
                    }
                }
            })
        }
    }

    private fun sendSetupMessage() {
        val setupObj = JsonObject().apply {
            val setup = JsonObject().apply {
                addProperty("model", activeModel)

                val genConfig = JsonObject().apply {
                    val modalities = JsonArray().apply { add("AUDIO") }
                    add("responseModalities", modalities)

                    val speechConfig = JsonObject().apply {
                        val voiceConfig = JsonObject().apply {
                            val prebuilt = JsonObject().apply {
                                addProperty("voiceName", activeVoiceName)
                            }
                            add("prebuiltVoiceConfig", prebuilt)
                        }
                        add("voiceConfig", voiceConfig)
                    }
                    add("speechConfig", speechConfig)
                }
                add("generationConfig", genConfig)

                // System Instruction with permanent memories and cross-mode conversation context
                val sysInstruction = JsonObject().apply {
                    val parts = JsonArray().apply {
                        val part = JsonObject().apply {
                            val basePrompt = AuraMemoryManager.buildSystemPrompt(context, isVoiceMode = true, language = activeLanguage)
                            val crossModalContext = recentChatContext
                            val finalPrompt = if (crossModalContext.isNotBlank()) {
                                "$basePrompt\n\n💬 RECENT CONVERSATION HISTORY (VOICE-TEXT CONTINUITY):\nThe user was just interacting with you in this session. Here are the most recent exchanges for seamless context continuity:\n$crossModalContext"
                            } else {
                                basePrompt
                            }
                            addProperty("text", finalPrompt)
                        }
                        add(part)
                    }
                    add("parts", parts)
                }
                add("systemInstruction", sysInstruction)

                // Tools in official Bidi camelCase format: Lean core voice tools for sub-second live duplex
                val toolsArray = JsonArray().apply {
                    val toolHolder = JsonObject()
                    toolHolder.add("functionDeclarations", IshaToolRegistry.getPrunedLiveVoiceToolDeclarations())
                    add(toolHolder)
                }
                add("tools", toolsArray)

                // Explicitly enable input and output audio transcriptions with Indian Hindi/Hinglish/English language hints.
                val inputTxConfig = JsonObject().apply {
                    val langCodes = JsonArray()
                    when (activeLanguage) {
                        "hindi" -> langCodes.add("hi-IN")
                        "english" -> {
                            langCodes.add("en-IN")
                            langCodes.add("en-US")
                        }
                        else -> {
                            // Hinglish default: restrict detection to Hindi + Indian English so stray Indic/East-Asian scripts don't appear
                            langCodes.add("hi-IN")
                            langCodes.add("en-IN")
                        }
                    }
                    add("languageCodes", langCodes)
                }
                add("inputAudioTranscription", inputTxConfig)
                add("outputAudioTranscription", JsonObject())

                // Server-side VAD configuration tuned for natural speech pauses & crisp word onsets
                val realtimeInputConfig = JsonObject().apply {
                    val autoVad = JsonObject().apply {
                        addProperty("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        addProperty("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        addProperty("prefixPaddingMs", 300)
                        addProperty("silenceDurationMs", 650)
                    }
                    add("automaticActivityDetection", autoVad)
                }
                add("realtimeInputConfig", realtimeInputConfig)

                // Sliding-window context compression prevents 15-minute / token-limit termination
                val compressionConfig = JsonObject().apply {
                    add("slidingWindow", JsonObject())
                }
                add("contextWindowCompression", compressionConfig)
            }
            add("setup", setup)
        }

        webSocket?.send(setupObj.toString())
        Log.i(TAG, "Setup message sent to Gemini Live (language=$activeLanguage)")
    }

    private fun startMicRecording() {
        stopMicRecording()
        micJob = scope.launch(Dispatchers.IO) {
            // Give audio hardware 50ms to settle after WakeWordService released its AudioRecord.
            delay(50)

            // Acquire exclusive mic ownership from MicOwnershipManager
            if (!MicOwnershipManager.requestOwnership(MicOwner.GEMINI_LIVE)) {
                Log.w(TAG, "Mic not immediately available, waiting 300ms for release...")
                delay(300)
                if (!MicOwnershipManager.requestOwnership(MicOwner.GEMINI_LIVE)) {
                    Log.e(TAG, "Mic ownership denied to GEMINI_LIVE (held by ${MicOwnershipManager.currentOwner.value})")
                    _liveState.value = AuraLiveState.ERROR
                    AuraDiagnostics.updateLive { it.copy(lastError = "Mic ownership denied", sessionState = AuraLiveState.ERROR) }
                    return@launch
                }
            }
            AuraDiagnostics.updateLive { it.copy(micOwned = true, sessionState = _liveState.value) }

            val hasPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                Log.e(TAG, "RECORD_AUDIO permission missing! Cannot open microphone.")
                _liveState.value = AuraLiveState.ERROR
                return@launch
            }

            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            if (minBuf <= 0) {
                Log.e(TAG, "AudioRecord.getMinBufferSize returned $minBuf — hardware not ready")
                _liveState.value = AuraLiveState.ERROR
                return@launch
            }
            val bufferSize = maxOf(minBuf * 4, 16384)
            Log.i(TAG, "AudioRecord params: sampleRate=$sampleRate minBuf=$minBuf actualBuf=$bufferSize")

            var btCommRouteActive = com.aura.assistant.audio.IshaBluetoothAudioRouter.shouldUseCommunicationPlayback()
            if (btCommRouteActive) {
                com.aura.assistant.audio.IshaBluetoothAudioRouter.awaitVoiceRouteReady(context, 550L)
                btCommRouteActive = com.aura.assistant.audio.IshaBluetoothAudioRouter.shouldUseCommunicationPlayback()
                com.aura.assistant.audio.IshaBluetoothAudioRouter.applyPreferredOutput(audioTrack)
            }
            val audioSources = if (btCommRouteActive) {
                listOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, // Required for Bluetooth HFP SCO / LE Audio mic routing
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.DEFAULT
                )
            } else {
                listOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, // Far-field speech recognition (Google Assistant tuning)
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.DEFAULT
                )
            }

            // CRITICAL FIX: Retry loop — if another component (e.g. WakeWordService) held the
            // AudioRecord just before us, give the hardware up to 3 attempts with 200ms backoff.
            var record: AudioRecord? = null
            for (attempt in 1..3) {
                for (source in audioSources) {
                    try {
                        val r = AudioRecord(source, sampleRate, channelConfig, audioFormat, bufferSize)
                        if (r.state == AudioRecord.STATE_INITIALIZED) {
                            com.aura.assistant.audio.IshaBluetoothAudioRouter.applyPreferredInput(r)
                            record = r
                            activeAudioRecord = r
                            Log.i(TAG, "AudioRecord initialized (attempt $attempt, source=$source, btRoute=$btCommRouteActive, sessionId=${r.audioSessionId})")
                            break
                        } else {
                            Log.w(TAG, "AudioRecord STATE not initialized (attempt $attempt, source=$source, state=${r.state})")
                            r.release()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "AudioRecord init exception (attempt $attempt, source=$source): ${e.message}")
                    }
                }
                if (record != null) break
                if (attempt < 3) {
                    Log.w(TAG, "AudioRecord not ready yet — retrying in 200ms (attempt $attempt/3)")
                    delay(200)
                }
            }

            if (record == null) {
                Log.e(TAG, "FATAL: AudioRecord failed to initialize after 3 attempts. Mic unavailable.")
                _liveState.value = AuraLiveState.ERROR
                return@launch
            }

            // CRITICAL FIX: Only set isMicRecordingActive = true AFTER AudioRecord is confirmed initialized.
            isMicRecordingActive = true

            try {
                // Hardware AcousticEchoCanceler, AutomaticGainControl, and NoiseSuppressor.
                // Over Bluetooth HFP ANC/ENC headsets, avoid stacking redundant AEC+NS on top of the headset DSP.
                if (!btCommRouteActive) {
                    try {
                        if (AcousticEchoCanceler.isAvailable()) {
                            AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                                enabled = true
                                Log.i(TAG, "Hardware AcousticEchoCanceler enabled")
                            }
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "AcousticEchoCanceler attach skipped: ${e.message}")
                    }
                }
                try {
                    if (AutomaticGainControl.isAvailable()) {
                        AutomaticGainControl.create(record.audioSessionId)?.apply {
                            enabled = true
                            Log.i(TAG, "Hardware AutomaticGainControl enabled")
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "AutomaticGainControl attach skipped: ${e.message}")
                }
                if (!btCommRouteActive) {
                    try {
                        if (NoiseSuppressor.isAvailable()) {
                            NoiseSuppressor.create(record.audioSessionId)?.apply {
                                enabled = true
                                Log.i(TAG, "Hardware NoiseSuppressor enabled on session ${record.audioSessionId}")
                            }
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "NoiseSuppressor attach skipped: ${e.message}")
                    }
                }

                record.startRecording()
                Log.i(TAG, "✅ Microphone recording started. recordingState=${record.recordingState}")

                // Official Google Live API best practice: Stream audio in 40ms chunks (640 samples @ 16kHz)
                val shortBuf = ShortArray(640)
                val byteBuf = ByteArray(1280)

                // Hybrid VAD Turn Tracking for Instant End-of-Speech Finalization
                var hasSpokenInTurn = false
                var consecutiveSilenceFrames = 0

                // Pre-barge-in audio buffer to ensure the very first word spoken by the user is streamed to server
                val preBargeInBuffer = ArrayDeque<ByteArray>(3)

                // Rolling pre-roll buffer to keep last ~160ms (4 frames) of audio during silence
                val preRollBuffer = ArrayDeque<ByteArray>(4)

                while (isActive && isMicRecordingActive && webSocket != null) {
                    val readShorts = record.read(shortBuf, 0, shortBuf.size)
                    if (readShorts > 0) {
                        if (isMuted) {
                            _amplitudeFlow.value = 0.0f
                            continue
                        }

                        // Normalize lower-gain Bluetooth HFP SCO mic frames up toward handheld mic energy
                        if (btCommRouteActive) {
                            var peakAbs = 0
                            for (i in 0 until readShorts) {
                                val a = kotlin.math.abs(shortBuf[i].toInt())
                                if (a > peakAbs) peakAbs = a
                            }
                            if (peakAbs in 1..14000) {
                                for (i in 0 until readShorts) {
                                    shortBuf[i] = (shortBuf[i] * 1.6f).toInt().coerceIn(-32768, 32767).toShort()
                                }
                            }
                        }

                        // Compute local energy (RMS)
                        var sum = 0.0
                        for (i in 0 until readShorts) {
                            sum += (shortBuf[i].toLong() * shortBuf[i].toLong())
                        }
                        val rms = sqrt(sum / readShorts) / 32768.0

                        // Process VAD for human speech classification and UI visualizer
                        val vadResult = vadDetector.process(shortBuf, readShorts)

                        // ── 1. Acoustic Echo Gate & Adaptive User Barge-In ───
                        val isActivelyPlayingAudio = _liveState.value == AuraLiveState.SPEAKING || System.currentTimeMillis() < (playbackEndTime + 250L)
                        if (isActivelyPlayingAudio) {
                            refreshActivityTimestamp()
                            hasSpokenInTurn = false
                            consecutiveSilenceFrames = 0

                            // Strict echo-guard: speaker reflection into mic is RMS ~0.09 - 0.13.
                            // Interruption requires intentional, near-field speech: RMS >= 0.22 (or >= 0.30 if VAD misses)
                            val isIntentionalBargeIn = (vadResult.isSpeech && rms >= 0.22) || rms >= 0.30
                            if (isIntentionalBargeIn) {
                                bargeInConsecutiveFrames++
                                val frameCopy = ByteArray(readShorts * 2)
                                for (j in 0 until readShorts) {
                                    val s = shortBuf[j]
                                    frameCopy[j * 2] = (s.toInt() and 0xFF).toByte()
                                    frameCopy[j * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
                                }
                                if (preBargeInBuffer.size >= 3) preBargeInBuffer.removeFirst()
                                preBargeInBuffer.addLast(frameCopy)

                                if (bargeInConsecutiveFrames >= 4) { // 4 frames (~160ms) guarantees intentional human speech over speaker
                                    Log.i(TAG, "Confirmed intentional user barge-in (RMS=$rms, isSpeech=${vadResult.isSpeech}). Stopping assistant speech!")
                                    flushAudioPlayback()
                                    playbackEndTime = 0L
                                    bargeInActivatedAtMs = System.currentTimeMillis()
                                    isBargeInActive = true
                                    bargeInConsecutiveFrames = 0
                                    hasUserSpokenInSession = true
                                    refreshActivityTimestamp()
                                    _liveState.value = AuraLiveState.LISTENING

                                    val partialUser = currentUserTurnAccumulator.toString().trim()
                                    val partialAssistant = currentAssistantTurnAccumulator.toString().trim()
                                    if (partialUser.isNotBlank() && partialAssistant.length >= 25) {
                                        interruptedContext = InterruptedContext(
                                            userSaid = partialUser,
                                            assistantWasSaying = partialAssistant
                                        )
                                        val partialTurn = LiveVoiceTurn(
                                            userText = partialUser,
                                            assistantText = "$partialAssistant…"
                                        )
                                        _turnCompletedFlow.tryEmit(partialTurn)
                                        IshaVoiceContextBridge.recordVoiceTurn(partialTurn.userText, partialTurn.assistantText)
                                    }
                                    voiceTurnId.incrementAndGet()
                                    voiceActionResults.clear()
                                    voiceActionSummary = null
                                    currentUserTurnAccumulator.clear()
                                    currentAssistantTurnAccumulator.clear()
                                    AuraDiagnostics.updateLive {
                                        it.copy(
                                            interruptionCount = it.interruptionCount + 1,
                                            sessionState = AuraLiveState.LISTENING
                                        )
                                    }

                                    // Stream buffered speech frames so first syllable is preserved
                                    while (preBargeInBuffer.isNotEmpty()) {
                                        val b = preBargeInBuffer.removeFirst()
                                        sendAudioChunk(b, b.size)
                                    }
                                    hasSpokenInTurn = true
                                    consecutiveSilenceFrames = 0
                                }
                                continue
                            } else {
                                bargeInConsecutiveFrames = 0
                                preBargeInBuffer.clear()
                                continue
                            }
                        }

                        // ── Hybrid VAD: Near-Field Voice Gating & Background TV / External Media Rejection ──
                        // When external media (e.g. YouTube/Spotify) is playing while ISHA is backgrounded,
                        // enforce the near-field override gate so speaker audio doesn't hijack the mic or reset auto-sleep.
                        val isBgOrScreenOffNow = isBackgroundOrScreenOff()
                        val isExternalMediaPlaying = isBgOrScreenOffNow && !hasSpokenInTurn && (audioManager?.isMusicActive == true)
                        val isUserSpeaking = if (isExternalMediaPlaying) {
                            (vadResult.isSpeech && rms >= 0.22) || rms >= 0.30
                        } else {
                            (vadResult.isSpeech && rms >= 0.012) || rms >= 0.035
                        }
                        if (isUserSpeaking) {
                            hasUserSpokenInSession = true
                            refreshActivityTimestamp()
                            if (!hasSpokenInTurn) {
                                hasSpokenInTurn = true
                                consecutiveSilenceFrames = 0
                                // Flush pre-roll buffer so the beginning syllable/consonant is streamed cleanly
                                while (preRollBuffer.isNotEmpty()) {
                                    val preChunk = preRollBuffer.removeFirst()
                                    sendAudioChunk(preChunk, preChunk.size)
                                }
                            } else {
                                consecutiveSilenceFrames = 0
                            }
                        } else if (hasSpokenInTurn) {
                            consecutiveSilenceFrames++
                            if (consecutiveSilenceFrames == 9) { // 9 frames (~360ms) = ultra-snappy turn finalization
                                sendAudioStreamEnd()
                                hasSpokenInTurn = false
                                preRollBuffer.clear()
                            }
                        }

                        // ── 2. Background TV & Noise Suppression Audio Stream ──
                        val isSilenceEnding = hasSpokenInTurn && consecutiveSilenceFrames >= 4
                        val adaptiveGain = when {
                            isSilenceEnding -> 0.05f // Silence gate: starve server VAD of ambient noise to trigger immediate response!
                            rms < 0.008 -> 0.2f      // Ambient room floor
                            rms < 0.016 -> 0.7f      // Faint background TV/music attenuated
                            rms < 0.060 -> 1.5f      // Natural near-field user voice: clear and boosted
                            else -> 1.0f
                        }
                        for (i in 0 until readShorts) {
                            val sample = (shortBuf[i] * adaptiveGain).toInt().coerceIn(-32768, 32767)
                            byteBuf[i * 2] = (sample and 0xFF).toByte()
                            byteBuf[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
                        }

                        // Update UI orb with normalized amplitude (local orb stays completely alive)
                        _amplitudeFlow.value = if (vadResult.isSpeech) {
                            vadResult.normalizedEnergy.coerceIn(0.15f, 1.0f)
                        } else {
                            (rms * 4.0).toFloat().coerceIn(0.02f, 0.15f)
                        }

                        if (hasSpokenInTurn) {
                            // Stream user speech chunk
                            sendAudioChunk(byteBuf, readShorts * 2)
                        } else {
                            // Idle/silent: keep 4 frames (~160ms) in rolling pre-roll buffer
                            val frameCopy = ByteArray(readShorts * 2)
                            System.arraycopy(byteBuf, 0, frameCopy, 0, readShorts * 2)
                            if (preRollBuffer.size >= 4) preRollBuffer.removeFirst()
                            preRollBuffer.addLast(frameCopy)

                            val now = System.currentTimeMillis()

                            // ── Multi-Tier Silence Auto-Shutdown (Gemini Live / ChatGPT style) ──
                            val isBgOrScreenOff = isBackgroundOrScreenOff()
                            val maxIdleDuration = when {
                                isBgOrScreenOff -> BACKGROUND_SILENCE_TIMEOUT_MS
                                !hasUserSpokenInSession -> INITIAL_SILENCE_TIMEOUT_MS
                                else -> FOLLOWUP_SILENCE_TIMEOUT_MS
                            }

                            val currentState = _liveState.value
                            val isWaitingForUserInput = currentState == AuraLiveState.LISTENING || currentState == AuraLiveState.CONNECTED

                            if (isWaitingForUserInput && (now - lastActivityTimestamp > maxIdleDuration)) {
                                Log.i(TAG, "Inactivity timeout reached (${now - lastActivityTimestamp}ms idle > ${maxIdleDuration}ms, bgOrScreenOff=$isBgOrScreenOff, hasUserSpoken=$hasUserSpokenInSession). Auto-sleeping voice session.")
                                Handler(Looper.getMainLooper()).post {
                                    onInactivityTimeout?.invoke()
                                }
                                stopMicRecording()
                                break
                            }

                            // Heartbeat keepalive every 15s to guarantee WebSocket connection never drops during active conversation pauses
                            if (now - lastAudioSentTime > 15000L) {
                                sendKeepAlivePing()
                            }
                        }
                    } else if (readShorts < 0) {
                        Log.e(TAG, "AudioRecord.read() returned error code: $readShorts — stopping mic")
                        break
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in mic recording loop", e)
            } finally {
                isMicRecordingActive = false
                if (activeAudioRecord == record) {
                    activeAudioRecord = null
                }
                try { record.stop(); record.release() } catch (_: Exception) {}
                Log.i(TAG, "Microphone recording stopped and released")
            }
        }
    }

    private fun stopMicRecording() {
        isMicRecordingActive = false
        micJob?.cancel()
        micJob = null
        MicOwnershipManager.releaseOwnership(MicOwner.GEMINI_LIVE)
        AuraDiagnostics.updateLive { it.copy(micOwned = false) }
    }

    /**
     * Sends a user text prompt to Gemini Live.
     * If not yet connected, queues the message and connects.
     */
    fun sendTextMessage(text: String) {
        if (text.isBlank()) return
        hasUserSpokenInSession = true
        refreshActivityTimestamp()
        currentUserTurnAccumulator.append(text).append(" ")
        if (_liveState.value == AuraLiveState.LISTENING || _liveState.value == AuraLiveState.CONNECTED) {
            sendTextMessageInternal(text)
        } else {
            pendingTextMessages.addLast(text)
            if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) {
                connect()
            }
        }
    }

    /**
     * Sends a user text message to Gemini Live.
     *
     * If an [interruptedContext] is present (user interrupted AURA mid-speech),
     * the prior partial exchange is injected as multi-turn context BEFORE the
     * new user utterance. This gives Gemini full conversation awareness across
     * interruptions — ChatGPT-style seamless context preservation.
     *
     * Context injection format:
     *   [user: what they said before] → [model: what AURA was saying] → [user: NEW message]
     */
    private fun sendTextMessageInternal(text: String) {
        val ctx = interruptedContext

        val inputObj = JsonObject().apply {
            val clientContent = JsonObject().apply {
                val turns = JsonArray().apply {

                    // ── Inject interrupted context as prior turns ──────────────────────
                    // When user barge-in happened, we replay the partial exchange first
                    // so Gemini's next response is contextually continuous.
                    if (ctx != null) {
                        // Prior user utterance (what user said before interrupting)
                        if (ctx.userSaid.isNotBlank()) {
                            val priorUserTurn = JsonObject().apply {
                                addProperty("role", "user")
                                val parts = JsonArray().apply {
                                    add(JsonObject().apply {
                                        addProperty("text", ctx.userSaid)
                                    })
                                }
                                add("parts", parts)
                            }
                            add(priorUserTurn)
                        }

                        // Prior model response (what AURA was saying when interrupted)
                        if (ctx.assistantWasSaying.isNotBlank()) {
                            val priorModelTurn = JsonObject().apply {
                                addProperty("role", "model")
                                val parts = JsonArray().apply {
                                    add(JsonObject().apply {
                                        // Mark as interrupted so model knows it wasn't finished
                                        addProperty("text", "${ctx.assistantWasSaying} [interrupted]")
                                    })
                                }
                                add("parts", parts)
                            }
                            add(priorModelTurn)
                        }

                        Log.i(TAG, "Context-preserving barge-in: injecting prior turn into clientContent " +
                                "(userSaid='${ctx.userSaid.take(40)}', auraWasSaying='${ctx.assistantWasSaying.take(40)}')")
                    }

                    // ── Current new user utterance ─────────────────────────────────────
                    val newUserTurn = JsonObject().apply {
                        addProperty("role", "user")
                        val parts = JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("text", text)
                            })
                        }
                        add("parts", parts)
                    }
                    add(newUserTurn)
                }
                add("turns", turns)
                addProperty("turnComplete", true)
            }
            add("clientContent", clientContent)
        }

        webSocket?.send(inputObj.toString())
        Log.d(TAG, "Sent text via clientContent (withContext=${ctx != null}): $text")
    }

    /**
     * Streams real-time camera or screen capture JPEG frames to Gemini Live.
     */
    fun sendImageChunk(jpegBytes: ByteArray) {
        if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) return

        val base64Data = Base64.encodeToString(jpegBytes, 0, jpegBytes.size, Base64.NO_WRAP)
        val inputObj = JsonObject().apply {
            val realtime = JsonObject().apply {
                val chunks = JsonArray().apply {
                    val chunk = JsonObject().apply {
                        addProperty("mimeType", "image/jpeg")
                        addProperty("data", base64Data)
                    }
                    add(chunk)
                }
                add("mediaChunks", chunks)
            }
            add("realtimeInput", realtime)
        }
        webSocket?.send(inputObj.toString())
        refreshActivityTimestamp()
        Log.i(TAG, "Sent real-time image frame (${jpegBytes.size} bytes) to Gemini Live")
    }

    /**
     * Streams a raw [Bitmap] screen/camera frame through [ScreenFrameSampler] before sending
     * to Gemini Live. The sampler drops identical frames and throttles to ≤2fps automatically.
     *
     * @param bitmap The current screen or camera frame.
     * @param forceSend If true, bypasses change-detection (use on session start or scene changes).
     */
    fun sendScreenBitmap(bitmap: android.graphics.Bitmap, forceSend: Boolean = false) {
        if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) return
        screenFrameSampler.processBitmap(bitmap, forceSend)
    }

    /**
     * Streams pre-compressed JPEG screen bytes through [ScreenFrameSampler] before sending
     * to Gemini Live. Use this when the frame is already JPEG-encoded (e.g. from
     * [AuraAccessibilityService.takeOptimizedScreenCapture]) to avoid redundant decode+re-encode.
     *
     * The sampler hashes frame content to drop visually identical frames and throttles to ≤2fps.
     *
     * @param jpegBytes  JPEG-encoded screen frame.
     * @param forceSend  Bypass change-detection (use on session start or after major UI change).
     */
    fun resetVisualFrameSampler() {
        screenFrameSampler.reset()
        refreshActivityTimestamp()
    }

    fun sendScreenJpeg(jpegBytes: ByteArray, forceSend: Boolean = false) {
        if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) return
        screenFrameSampler.processJpeg(jpegBytes, forceSend)
    }


    /**
     * Sends a keepalive ping when user is silent to prevent edge proxy or server timeout.
     */
    fun sendKeepAlivePing() {
        if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) return
        val ws = webSocket ?: run {
            triggerAutoReconnect()
            return
        }
        val pingObj = JsonObject().apply {
            add("realtimeInput", JsonObject())
        }
        val sent = ws.send(pingObj.toString())
        if (!sent) {
            Log.w(TAG, "sendKeepAlivePing failed! Auto-reconnecting...")
            triggerAutoReconnect()
        } else {
            lastAudioSentTime = System.currentTimeMillis()
        }
    }

    /**
     * Streams raw 16kHz mono PCM audio to Gemini Live.
     */
    fun sendAudioChunk(pcmBytes: ByteArray, length: Int = pcmBytes.size) {
        if (_liveState.value == AuraLiveState.IDLE || _liveState.value == AuraLiveState.ERROR) return
        val ws = webSocket ?: run {
            triggerAutoReconnect()
            return
        }

        val base64Data = Base64.encodeToString(pcmBytes, 0, length, Base64.NO_WRAP)
        val inputObj = JsonObject().apply {
            val realtime = JsonObject().apply {
                val audioObj = JsonObject().apply {
                    addProperty("data", base64Data)
                    addProperty("mimeType", "audio/pcm;rate=16000")
                }
                add("audio", audioObj)
            }
            add("realtimeInput", realtime)
        }
        val sent = ws.send(inputObj.toString())
        if (sent) {
            lastAudioSentTime = System.currentTimeMillis()
            AuraDiagnostics.updateLive { it.copy(audioPacketsSent = it.audioPacketsSent + 1) }
        } else {
            Log.w(TAG, "sendAudioChunk failed (ws.send returned false), auto-reconnecting...")
            triggerAutoReconnect()
        }
    }

    private fun handleServerMessage(jsonText: String) {
        try {
            refreshActivityTimestamp()
            AuraDiagnostics.updateLive { it.copy(serverEventsReceived = it.serverEventsReceived + 1) }
            val root = JsonParser.parseString(jsonText).asJsonObject

            // 0. Setup Complete
            if (root.has("setupComplete")) {
                Log.i(TAG, "Gemini Live setupComplete received! Starting mic.")
                _liveState.value = AuraLiveState.LISTENING
                startMicRecording()

                while (pendingTextMessages.isNotEmpty()) {
                    val pending = pendingTextMessages.removeFirst()
                    sendTextMessageInternal(pending)
                }
                return
            }

            // 1. Server Content (Audio, Transcripts, Interruption)
            if (root.has("serverContent")) {
                val serverContent = root.getAsJsonObject("serverContent")

                // Server detected user interruption
                if (serverContent.has("interrupted") && serverContent.get("interrupted").asBoolean) {
                    Log.i(TAG, "Server acknowledged user interruption — preserving context (ChatGPT style)")
                    isBargeInActive = false
                    flushAudioPlayback()
                    val partialUser = currentUserTurnAccumulator.toString().trim()
                    val partialAssistant = currentAssistantTurnAccumulator.toString().trim()

                    // ── CONTEXT-PRESERVING BARGE-IN ──────────────────────────────────────
                    // Save interrupted context instead of discarding it. When user speaks
                    // next, we inject this as background context so AURA's response is
                    // continuous and aware — exactly like ChatGPT's behaviour.
                    if (partialUser.isNotBlank() || partialAssistant.isNotBlank()) {
                        interruptedContext = InterruptedContext(
                            userSaid = partialUser,
                            assistantWasSaying = partialAssistant
                        )
                        Log.i(TAG, "Interrupted context saved — user='${partialUser.take(60)}' " +
                                "assistant='${partialAssistant.take(60)}'")

                        // Emit partial turn for chat history UI ONLY if meaningful text exists (avoids single-word fragments)
                        if (partialUser.isNotBlank() && partialAssistant.length >= 25) {
                            val partialTurn = LiveVoiceTurn(
                                userText = partialUser,
                                assistantText = "$partialAssistant…"
                            )
                            _turnCompletedFlow.tryEmit(partialTurn)
                            IshaVoiceContextBridge.recordVoiceTurn(partialTurn.userText, partialTurn.assistantText)
                        }
                    }
                    // Reset accumulators for the NEXT turn (context is in interruptedContext)
                    voiceTurnId.incrementAndGet()
                    voiceActionResults.clear()
                    voiceActionSummary = null
                    currentUserTurnAccumulator.clear()
                    currentAssistantTurnAccumulator.clear()
                    _liveState.value = AuraLiveState.LISTENING
                    AuraDiagnostics.updateLive {
                        it.copy(
                            interruptionCount = it.interruptionCount + 1,
                            sessionState = AuraLiveState.LISTENING
                        )
                    }
                    return
                }

                // Spoken transcriptions
                if (serverContent.has("inputTranscription")) {
                    isBargeInActive = false
                    val inTx = serverContent.getAsJsonObject("inputTranscription")
                    val rawTx = inTx.get("text")?.asString ?: ""
                    val tx = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(
                        rawTx,
                        turnBuffer.recentTurns().map { it.userText }
                    )
                    if (tx.isNotBlank()) {
                        hasUserSpokenInSession = true
                        refreshActivityTimestamp()
                        clearAssistantStreamer()
                        _transcriptFlow.value = tx
                        currentUserTurnAccumulator.append(tx).append(" ")
                        if (com.aura.assistant.security.ConfirmationEngine.hasActiveConfirmation()) {
                            confirmationTranscriptBuffer.append(tx).append(" ")
                            com.aura.assistant.security.ConfirmationEngine.recordVoiceTranscription(
                                confirmationTranscriptBuffer.toString()
                            )
                        } else {
                            confirmationTranscriptBuffer.clear()
                        }
                        val lower = tx.lowercase()
                        if (lower.contains("hindi me baat") || lower.contains("hindi mein baat") || lower.contains("hindi me bolo") || lower.contains("hindi mein bolo") || lower.contains("shuddh hindi") || lower.contains("speak in hindi")) {
                            setVoiceLanguage("hindi")
                        } else if (lower.contains("english me bolo") || lower.contains("english mein bolo") || lower.contains("speak in english") || lower.contains("talk in english")) {
                            setVoiceLanguage("english")
                        } else if (lower.contains("hinglish me") || lower.contains("hinglish mein")) {
                            setVoiceLanguage("hinglish")
                        }
                        if (_liveState.value != AuraLiveState.SPEAKING) {
                            _liveState.value = AuraLiveState.THINKING
                        }
                    }
                }

                if (serverContent.has("outputTranscription")) {
                    val outTx = serverContent.getAsJsonObject("outputTranscription")
                    val tx = outTx.get("text")?.asString ?: ""
                    if (tx.isNotBlank()) {
                        enqueueAssistantText(tx)
                        currentAssistantTurnAccumulator.append(tx).append(" ")
                    }
                }

                // Discard residual model audio chunks briefly right after client barge-in, never muting subsequent turns
                if (isBargeInActive && serverContent.has("modelTurn")) {
                    if (System.currentTimeMillis() - bargeInActivatedAtMs <= 750L) {
                        return
                    }
                    isBargeInActive = false
                }

                // Audio chunks from model turn
                if (serverContent.has("modelTurn")) {
                    val modelTurn = serverContent.getAsJsonObject("modelTurn")
                    val parts = modelTurn.getAsJsonArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.size()) {
                            val part = parts.get(i).asJsonObject

                            if (part.has("inlineData")) {
                                val inline = part.getAsJsonObject("inlineData")
                                val mime = inline.get("mimeType")?.asString ?: ""
                                if (mime.startsWith("audio/pcm")) {
                                    val b64 = inline.get("data").asString
                                    val audioBytes = Base64.decode(b64, Base64.NO_WRAP)
                                    playAudioChunk(audioBytes)
                                }
                            }
                        }
                    }
                }

                if (serverContent.has("turnComplete") &&
                    serverContent.get("turnComplete").asBoolean) {
                    isBargeInActive = false
                    flushPendingAssistantText()
                    val recentTexts = turnBuffer.recentTurns().map { it.userText }
                    val userTurn = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(
                        currentUserTurnAccumulator.toString().trim(),
                        recentTexts
                    )
                    val assistantTurn = listOfNotNull(
                        currentAssistantTurnAccumulator.toString().trim().takeIf { it.isNotBlank() },
                        voiceActionSummary
                    ).joinToString("\n\n")
                    voiceActionSummary = null
                    voiceActionResults.clear()
                    if (userTurn.isNotBlank() || assistantTurn.isNotBlank()) {
                        val completedTurn = LiveVoiceTurn(
                            userText = if (userTurn.isNotBlank()) userTurn else "Spoken query",
                            assistantText = assistantTurn
                        )
                        _turnCompletedFlow.tryEmit(completedTurn)
                        IshaVoiceContextBridge.recordVoiceTurn(completedTurn.userText, completedTurn.assistantText)
                        // Add to rolling context buffer for future turns
                        turnBuffer.add(completedTurn)
                        // Successful turn completion clears any pending interrupted context
                        interruptedContext = null
                        updateRollingVoiceContext()
                        Log.d(TAG, "Turn complete — context buffer size=${turnBuffer.recentTurns().size}, context updated")
                    }
                    voiceTurnId.incrementAndGet()
                    voiceActionResults.clear()
                    voiceActionSummary = null
                    currentUserTurnAccumulator.clear()
                    currentAssistantTurnAccumulator.clear()

                    val remainingPlayback = playbackEndTime - System.currentTimeMillis()
                    if (remainingPlayback > 0) {
                        _liveState.value = AuraLiveState.SPEAKING
                        scope.launch {
                            delay(remainingPlayback + 200L)
                            if (_liveState.value == AuraLiveState.SPEAKING) {
                                _amplitudeFlow.value = 0.05f
                                _liveState.value = AuraLiveState.LISTENING
                                refreshActivityTimestamp()
                                Log.i(TAG, "Audio playback finished → back to LISTENING")
                            }
                        }
                    } else {
                        _amplitudeFlow.value = 0.05f
                        _liveState.value = AuraLiveState.LISTENING
                        refreshActivityTimestamp()
                        Log.i(TAG, "Turn complete → back to LISTENING")
                    }
                }
            }

            // 2. Tool Calls
            if (root.has("toolCall")) {
                val toolCall = root.getAsJsonObject("toolCall")
                val fnCalls = toolCall.getAsJsonArray("functionCalls") ?: return
                _liveState.value = AuraLiveState.THINKING
                AuraDiagnostics.updateLive {
                    it.copy(
                        toolCallsHandled = it.toolCallsHandled + fnCalls.size(),
                        sessionState = AuraLiveState.THINKING
                    )
                }

                val rawSpokenRequest = currentUserTurnAccumulator.toString().trim()
                val spokenRequest = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(
                    rawSpokenRequest,
                    turnBuffer.recentTurns().map { it.userText }
                )
                val requestTurnId = voiceTurnId.get()
                scope.launch {
                    val calls = (0 until fnCalls.size()).map { j ->
                        val call = fnCalls.get(j).asJsonObject
                        val name = call.get("name").asString
                        val id = call.get("id").asString
                        val args = call.getAsJsonObject("args") ?: JsonObject()
                        LocalStep(name, args, id)
                    }
                    val results = voiceActionLock.withLock {
                        if (requestTurnId != voiceTurnId.get()) return@launch
                        suspend fun executeStep(step: LocalStep): JsonObject = kotlinx.coroutines.withContext(Dispatchers.IO) {
                            if (requestTurnId != voiceTurnId.get()) throw kotlinx.coroutines.CancellationException("Voice turn ended")
                            com.aura.assistant.execution.ExecutionEngine.executeTool(
                                context = context,
                                toolName = step.name,
                                arguments = step.arguments,
                                scope = scope,
                                callId = step.id,
                                allowVoiceModelConfirmation = true
                            )
                        }
                        val local = com.aura.assistant.brain.LocalCommandPlanner.parse(spokenRequest)
                            ?.takeIf { it.size > 1 && it.map { step -> step.name }.distinct().size == it.size && calls.isNotEmpty() && calls.all { call ->
                                it.any { step -> step.name == IshaToolRegistry.normalizeToolName(call.name) }
                            } }
                        if (local != null) {
                            val canonical = local.associate { step ->
                                step.name to voiceActionResults["local:${step.name}"]
                            }
                            val outcomes = if (canonical.values.all { it != null }) {
                                local.map { it to checkNotNull(canonical[it.name]) }
                            } else {
                                com.aura.assistant.autonomy.LocalTasks.run(context, local, ::executeStep).also { executed ->
                                    executed.forEach { (step, result) -> voiceActionResults["local:${step.name}"] = result }
                                }
                            }
                            if (requestTurnId != voiceTurnId.get()) return@launch
                            voiceActionSummary = LocalCommandPlan.report(outcomes)
                            _transcriptFlow.value = voiceActionSummary.orEmpty()
                            calls.map { call ->
                                val matches = outcomes.filter { it.first.name == IshaToolRegistry.normalizeToolName(call.name) }
                                call to matches.first().second.deepCopy().apply {
                                    addProperty("local_task_results", voiceActionSummary)
                                }
                            }
                        } else {
                            val newCalls = calls.filterNot { voiceActionResults.containsKey(it.id) }.map { it.id }.toSet()
                            com.aura.assistant.autonomy.LocalTasks.run(context, calls) { step ->
                                voiceActionResults[step.id] ?: executeStep(step).also { voiceActionResults[step.id] = it }
                            }.also { outcomes ->
                                if (requestTurnId != voiceTurnId.get()) return@launch
                                val newOutcomes = outcomes.filter { it.first.id in newCalls }
                                if (newOutcomes.isNotEmpty()) {
                                    voiceActionSummary = listOfNotNull(voiceActionSummary, LocalCommandPlan.report(newOutcomes))
                                        .joinToString("\n")
                                }
                            }
                        }
                    }
                    if (requestTurnId != voiceTurnId.get()) return@launch
                    val responseArray = JsonArray()
                    results.forEach { (step, result) ->
                        val status = result.get("status")?.asString
                        if (status == "needs_confirmation") {
                            confirmationTranscriptBuffer.clear()
                        }
                        responseArray.add(JsonObject().apply {
                            addProperty("id", step.id)
                            addProperty("name", step.name)
                            add("response", JsonObject().apply { add("output", result) })
                        })
                        if (status == "success") {
                            recordVoiceToolAction(step.name, step.arguments.toString().take(60))
                        }
                    }

                    val toolResponseObj = JsonObject().apply {
                        val toolResponse = JsonObject().apply {
                            add("functionResponses", responseArray)
                        }
                        add("toolResponse", toolResponse)
                    }
                    webSocket?.send(toolResponseObj.toString())
                    Log.i(TAG, "Sent toolResponse to Gemini Live (${results.size} step results)")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling server message: ${e.message}")
        }
    }

    private fun playAudioChunk(pcmBytes: ByteArray) {
        _liveState.value = AuraLiveState.SPEAKING
        try {
            // 24kHz mono 16-bit PCM = 24000 samples/sec * 2 bytes = 48000 bytes/sec = 48 bytes/ms
            val chunkDurationMs = (pcmBytes.size.toLong() * 1000L) / 48000L
            val now = System.currentTimeMillis()
            playbackEndTime = maxOf(playbackEndTime, now) + chunkDurationMs

            var sum = 0.0
            val numShorts = pcmBytes.size / 2
            for (i in 0 until numShorts) {
                val lo = pcmBytes[i * 2].toInt() and 0xFF
                val hi = pcmBytes[i * 2 + 1].toInt()
                val sample = (hi shl 8) or lo
                sum += (sample * sample)
            }
            if (numShorts > 0) {
                val rms = sqrt(sum / numShorts)
                _amplitudeFlow.value = (rms / 12000.0).toFloat().coerceIn(0.15f, 1.0f)
            }

            audioPlaybackChannel.trySend(pcmBytes)
        } catch (e: Exception) {
            Log.e(TAG, "Error enqueuing audio chunk", e)
        }
    }

    fun disconnect() {
        try {
            _liveState.value = AuraLiveState.IDLE
            isAutoReconnecting = false
            reconnectJob?.cancel()
            reconnectJob = null
            hasUserSpokenInSession = false
            stopMicRecording()
            flushAudioPlayback()
            pendingTextMessages.clear()
            // Clear context buffers — stale context should not bleed across sessions
            interruptedContext = null
            isBargeInActive = false
            turnBuffer.clear()
            recentVoiceActions.clear()
            initialChatContext = ""
            voiceTurnId.incrementAndGet()
            voiceActionResults.clear()
            voiceActionSummary = null
            currentUserTurnAccumulator.clear()
            currentAssistantTurnAccumulator.clear()
            confirmationTranscriptBuffer.clear()
            com.aura.assistant.security.ConfirmationEngine.disarmVoiceConfirmation()
            IshaGatewayConfig.invalidateEphemeralToken()
            webSocket?.close(1000, "User disconnected")
            webSocket = null
            _amplitudeFlow.value = 0.0f
            com.aura.assistant.audio.IshaBluetoothAudioRouter.setOnRouteChangedListener(null)
            com.aura.assistant.audio.IshaBluetoothAudioRouter.releaseVoiceRoute(context)
        } catch (e: Exception) {
            Log.e(TAG, "Error disconnecting", e)
        }
    }

    fun release() {
        disconnect()
        playbackJob?.cancel()
        playbackJob = null
        micJob?.cancel()
        micJob = null
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
    }
}
