package com.aura.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import android.os.*
import kotlinx.coroutines.Job
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.text.TextUtils
import android.util.Log
import android.view.*
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.aura.assistant.ai.IndiaTelecomDirectory
import com.aura.assistant.ai.IshaCallerLookupEngine
import com.aura.assistant.ai.IshaCallerVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * ISHA Comprehensive Call Announcer & Hand / Voice Accept/Decline Manager.
 *
 * Mechanisms supported:
 *  1. Hand Wave Gesture: Waving hand over phone's proximity sensor accepts call immediately.
 *  2. Hand Hover / Cover: Covering proximity sensor for > 2s declines call.
 *  3. Interactive Heads-Up Touch HUD: Floating overlay with large Accept (green) and Decline (red) buttons for direct hand tap.
 *  4. Hands-Free Voice Response: Listens for "Accept" / "Decline" / "Haan" / "Kaat do" right after caller name announcement.
 *  5. Bulletproof Multi-tier Execution: TelecomManager + Notification Action + Accessibility click & swipe + MediaButton.
 */
object IshaCallAnnouncerManager {

    private const val TAG = "IshaCallAnnouncer"
    private const val UTTERANCE_CALL_ANNOUNCE = "ISHA_CALL_ANNOUNCE"

    @Volatile var isRinging = false
        private set
    @Volatile var currentCallerName = ""
        private set
    @Volatile var currentCallerNumber = ""
        private set

    private var nativeTts: TextToSpeech? = null
    private var isTtsReady = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // Proximity Sensor state (Hand Wave & Hand Hover)
    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var proximityListener: SensorEventListener? = null
    private var handNearTimestamp: Long = 0L

    // Voice Response Recognition
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListeningVoiceResponse = false

    // Interactive Floating Call HUD Overlay
    private var windowManager: WindowManager? = null
    private var floatingCallView: View? = null

    private var callGeneration = 0L
    private var lookupJob: Job? = null
    private var fallbackAnnounceRunnable: Runnable? = null
    private var currentAnnouncement: CallerAnnouncement? = null
    private const val CALLER_NOTICE = 47321
    @Volatile private var voiceRetryCount = 0

    @Volatile private var isSpeakingAnnouncement = false
    @Volatile private var lastEndedCallKey = ""
    @Volatile private var lastEndedTimestamp = 0L

    internal fun isActiveCallOrOutgoingAudio(context: Context): Boolean = try {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val isOffhook = if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            @Suppress("DEPRECATION")
            tm?.callState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
        } else {
            false
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val mode = am?.mode ?: AudioManager.MODE_NORMAL
        isOffhook || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    } catch (_: Exception) {
        false
    }

    fun init(context: Context) {
        if (nativeTts == null) {
            try {
                nativeTts = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val result = nativeTts?.setLanguage(Locale("en", "IN"))
                        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                            nativeTts?.setLanguage(Locale.US)
                        }
                        nativeTts?.setSpeechRate(1.20f) // Snappy, crisp announcement
                        isTtsReady = true
                        Log.i(TAG, "nativeTts initialized and ready for Truecaller-style announcement")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "TTS initialization error", e)
            }
        }
    }

    /**
     * Triggered when an incoming cellular or VoIP call starts ringing.
     */
    fun onCallRinging(context: Context, callerName: String, number: String, isVoip: Boolean = false) {
        if (isActiveCallOrOutgoingAudio(context)) {
            Log.i(TAG, "Ignoring call announcement because call is already OFFHOOK / IN_CALL / IN_COMMUNICATION")
            if (isRinging) onCallEnded(context)
            return
        }
        val normalized = IshaCallerLookupEngine.normalize(number)
        val callNumber = normalized ?: number.trim()
        val suppliedName = callerName.takeIf { it.isNotBlank() && IshaCallerVault.isValidCallerName(it) }
        val dedupeKey = callNumber.ifBlank { suppliedName.orEmpty().lowercase(Locale.ROOT) }
        if (isVoip && dedupeKey.isNotBlank() && dedupeKey == lastEndedCallKey &&
            (System.currentTimeMillis() - lastEndedTimestamp) < 12_000L
        ) {
            Log.i(TAG, "Ignoring stale VoIP call re-notification inside 12s post-end cooldown for $dedupeKey")
            return
        }
        if (isRinging && (callNumber == currentCallerNumber || callNumber.isBlank())) {
            // If ringing is already active and new callerName arrived (e.g. from SCREENED/Notification), update live
            if (suppliedName != null) {
                onLiveCallerBannerUpdated(context, suppliedName, currentCallerNumber.ifBlank { callNumber }, "Live Caller ID")
            }
            return
        }
        // Android 9+ may broadcast EXTRA_STATE_RINGING with blank number first before populated number arrives:
        // upgrade number in-place without re-creating announcement if blank session hasn't spoken yet.
        if (isRinging && currentCallerNumber.isBlank() && callNumber.isNotBlank() && !isSpeakingAnnouncement) {
            onCallEnded(context)
        }
        val isEnabled = com.aura.assistant.ui.components.IshaSettingsManager.isCallAnnouncementEnabled(context)
        if (!isEnabled) {
            Log.i(TAG, "Call announcement disabled in settings — skipping.")
            return
        }

        if (isRinging) onCallEnded(context)
        val generation = ++callGeneration
        voiceRetryCount = 0
        isRinging = true
        currentCallerNumber = callNumber
        currentCallerName = suppliedName ?: "Unknown Caller"
        Log.i(TAG, "onCallRinging: number=$callNumber suppliedName=$suppliedName")
        startProximityHandSensor(context)

        val quickDoT = normalized?.let { IndiaTelecomDirectory.lookup(it) }
        val announcement = CallerAnnouncement(callNumber)
        currentAnnouncement = announcement
        val app = context.applicationContext

        fun announce(
            name: String?,
            operator: String? = quickDoT?.allottedOperator,
            circle: String? = quickDoT?.registeredCircle,
            spamReported: Boolean = false
        ) {
            if (generation != callGeneration || !isRinging) return
            fallbackAnnounceRunnable?.let { mainHandler.removeCallbacks(it) }
            fallbackAnnounceRunnable = null
            announcement.speech(name, operator, circle, spamReported)?.let {
                announceCallerWithPrompt(app, it)
            }
        }

        if (suppliedName != null) {
            showCallerInfo(
                app,
                IshaCallerLookupEngine.CallerIdentityResult(
                    number = callNumber.ifBlank { suppliedName },
                    source = "Live Caller ID",
                    name = suppliedName,
                    currentOperator = null,
                    telecomCircle = quickDoT?.registeredCircle,
                    allottedOperator = quickDoT?.allottedOperator,
                    isTelemarketer = quickDoT?.isTelemarketer == true,
                    status = "found"
                )
            )
            announce(suppliedName, quickDoT?.allottedOperator, quickDoT?.registeredCircle, false)
            return
        }

        if (normalized == null) {
            if (callNumber.isNotBlank()) announce(null, null, null, false)
            return
        }

        // Render immediate preliminary Truecaller-style HUD with offline DoT Telecom Company & SIM Circle
        showCallerInfo(
            app,
            IshaCallerLookupEngine.CallerIdentityResult(
                number = normalized,
                source = "Identifying caller...",
                name = null,
                allottedOperator = quickDoT?.allottedOperator,
                telecomCircle = quickDoT?.registeredCircle,
                isTelemarketer = quickDoT?.isTelemarketer == true,
                status = "searching"
            )
        )

        val fallback = Runnable {
            announce(null, quickDoT?.allottedOperator, quickDoT?.registeredCircle, false)
        }
        fallbackAnnounceRunnable = fallback
        mainHandler.postDelayed(fallback, 2500L)

        lookupJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            val identity = try {
                IshaCallerLookupEngine.identifyCaller(app, normalized, manualLookup = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (generation != callGeneration || !isRinging) return@launch
            val resolved = identity ?: IshaCallerLookupEngine.CallerIdentityResult(
                number = normalized,
                source = if (quickDoT?.allottedOperator != null) "DoT Series" else "Directory",
                allottedOperator = quickDoT?.allottedOperator,
                telecomCircle = quickDoT?.registeredCircle,
                isTelemarketer = quickDoT?.isTelemarketer == true
            )
            if (resolved.name == null && currentCallerName != "Unknown Caller") return@launch
            resolved.name?.let { currentCallerName = it }
            showCallerInfo(app, resolved)
            if (resolved.name != null || resolved.spamReported == true) announce(
                resolved.name,
                resolved.currentOperator ?: resolved.allottedOperator ?: resolved.reportedCarrier,
                resolved.telecomCircle,
                resolved.spamReported == true
            )
        }
    }

    /**
     * Called asynchronously when Accessibility / Notification Listener captures a real name
     * from carrier CNAP, Google Dialer, or Truecaller popup while ringing is still active.
     */
    fun onLiveCallerBannerUpdated(
        context: Context,
        callerName: String,
        numberHint: String = "",
        source: String = "Live Screen"
    ) {
        val cleanName = callerName.trim()
        if (!isRinging || !IshaCallerVault.isValidCallerName(cleanName)) return
        val app = context.applicationContext
        val generation = callGeneration
        val effectiveNum = IshaCallerLookupEngine.normalize(numberHint) ?: numberHint.trim()
        mainHandler.post {
            if (generation != callGeneration || !isRinging) return@post
            val activeNum = currentCallerNumber
            if (activeNum.isNotBlank() && effectiveNum.isNotBlank() && effectiveNum != activeNum) return@post
            val resolvedNum = activeNum.ifBlank { effectiveNum }
            if (resolvedNum.isNotBlank()) {
                IshaCallerVault.recordPassiveClue(app, resolvedNum, cleanName, source)
            }
            val prefixInfo = IshaCallerLookupEngine.normalize(resolvedNum)?.let { IndiaTelecomDirectory.lookup(it) }
            currentCallerName = cleanName
            showCallerInfo(
                app,
                IshaCallerLookupEngine.CallerIdentityResult(
                    number = resolvedNum.ifBlank { cleanName },
                    source = source,
                    name = cleanName,
                    allottedOperator = prefixInfo?.allottedOperator,
                    telecomCircle = prefixInfo?.registeredCircle,
                    isTelemarketer = prefixInfo?.isTelemarketer == true,
                    status = "found"
                )
            )
            fallbackAnnounceRunnable?.let { mainHandler.removeCallbacks(it) }
            fallbackAnnounceRunnable = null
            currentAnnouncement?.speech(
                cleanName,
                prefixInfo?.allottedOperator,
                prefixInfo?.registeredCircle,
                false
            )?.let { announceCallerWithPrompt(app, it) }
        }
    }

    private fun showCallerInfo(context: Context, identity: IshaCallerLookupEngine.CallerIdentityResult) {
        val app = context.applicationContext
        if (!com.aura.assistant.ui.components.IshaSettingsManager.isFloatingCallerHudEnabled(app)) {
            dismissFloatingCallHud()
            app.getSystemService(NotificationManager::class.java)?.cancel(CALLER_NOTICE)
            return
        }
        val displayName = identity.name
            ?: when {
                identity.spamReported == true -> "Spam / Scam Alert"
                identity.isTelemarketer -> "Telemarketer / Service Call"
                identity.status == "searching" -> "Identifying Caller..."
                else -> "Unknown Caller"
            }

        val operatorLine = when {
            !identity.currentOperator.isNullOrBlank() -> "SIM: ${identity.currentOperator}"
            !identity.allottedOperator.isNullOrBlank() -> "Telecom: ${identity.allottedOperator} (MNP varies)"
            !identity.reportedCarrier.isNullOrBlank() -> "SIM: ${identity.reportedCarrier}"
            else -> null
        }
        val circleLine = identity.telecomCircle?.takeIf { it.isNotBlank() }?.let { "Circle: $it" }
        val telecomSummary = listOfNotNull(operatorLine, circleLine).joinToString("  •  ")

        if (Settings.canDrawOverlays(app)) {
            val generation = callGeneration
            mainHandler.post {
                if (generation != callGeneration || !isRinging) return@post
                val windows = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                floatingCallView?.let { old -> runCatching { windows.removeView(old) } }
                floatingCallView = null

                val dp = { v: Int -> (v * app.resources.displayMetrics.density).toInt() }
                val accentColor = when {
                    identity.spamReported == true || identity.isTelemarketer -> Color.parseColor("#EF4444")
                    identity.name != null -> Color.parseColor("#3B82F6")
                    else -> Color.parseColor("#F59E0B")
                }

                val card = LinearLayout(app).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FA0B1222"))
                        cornerRadius = dp(18).toFloat()
                        setStroke(dp(2), accentColor)
                    }
                    elevation = dp(10).toFloat()
                }

                // Header bar: "ISHA CALLER ID  |  Source  |  Close"
                val headerRow = LinearLayout(app).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                val badgeView = TextView(app).apply {
                    text = "ISHA CALLER ID  •  ${identity.source.uppercase()}"
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(accentColor)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val closeBtn = TextView(app).apply {
                    text = "✕"
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(dp(8), dp(2), dp(4), dp(2))
                    setOnClickListener { dismissFloatingCallHud() }
                }
                headerRow.addView(badgeView)
                headerRow.addView(closeBtn)
                card.addView(headerRow)

                // Owner Name / Status Title
                val titleView = TextView(app).apply {
                    text = displayName
                    textSize = 19f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(6), 0, dp(2))
                }
                card.addView(titleView)

                // Phone Number
                val numView = TextView(app).apply {
                    text = identity.number
                    textSize = 13.5f
                    setTextColor(Color.parseColor("#CBD5E1"))
                }
                card.addView(numView)

                // Operator & Circle Details
                if (telecomSummary.isNotBlank()) {
                    val netView = TextView(app).apply {
                        text = telecomSummary
                        textSize = 12f
                        setTextColor(Color.parseColor("#93C5FD"))
                        setPadding(0, dp(5), 0, 0)
                    }
                    card.addView(netView)
                }

                // Answer / Decline Controls
                val actionsRow = LinearLayout(app).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(10), 0, 0)
                }
                val answerBtn = Button(app).apply {
                    text = "Answer"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    isAllCaps = false
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#16A34A"))
                        cornerRadius = dp(10).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                        marginEnd = dp(8)
                    }
                    setOnClickListener {
                        dismissFloatingCallHud()
                        answerCall(app)
                    }
                }
                val declineBtn = Button(app).apply {
                    text = "Decline"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    isAllCaps = false
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#DC2626"))
                        cornerRadius = dp(10).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
                    setOnClickListener {
                        dismissFloatingCallHud()
                        declineCall(app)
                    }
                }
                actionsRow.addView(answerBtn)
                actionsRow.addView(declineBtn)
                card.addView(actionsRow)

                val cardWidth = (app.resources.displayMetrics.widthPixels * 0.92f).toInt()
                val params = WindowManager.LayoutParams(
                    cardWidth,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(42)
                }
                try {
                    windows.addView(card, params)
                    windowManager = windows
                    floatingCallView = card
                } catch (_: WindowManager.BadTokenException) {
                    postCallerNotification(app, displayName, identity.number, telecomSummary, identity.source)
                } catch (_: SecurityException) {
                    postCallerNotification(app, displayName, identity.number, telecomSummary, identity.source)
                }
            }
            return
        }
        postCallerNotification(app, displayName, identity.number, telecomSummary, identity.source)
    }

    private fun postCallerNotification(
        context: Context,
        displayName: String,
        number: String,
        telecomSummary: String,
        source: String
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val channel = "isha_caller_identity"
        manager.createNotificationChannel(NotificationChannel(channel, "Caller identity", NotificationManager.IMPORTANCE_LOW))
        val subLine = listOf(number, telecomSummary, source).filter { it.isNotBlank() }.joinToString(" · ")
        val notice = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(displayName)
            .setContentText(subLine)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
        manager.notify(CALLER_NOTICE, notice)
    }

    /**
     * Triggered when call is answered (OFFHOOK) or finished (IDLE).
     */
    fun onCallEnded(context: Context) {
        Log.i(TAG, "Call ended or answered — cleaning up announcer and sensors")
        val endingKey = currentCallerNumber.ifBlank {
            currentCallerName.takeIf { it.isNotBlank() && it != "Unknown Caller" }?.lowercase(Locale.ROOT).orEmpty()
        }
        if (endingKey.isNotBlank()) {
            lastEndedCallKey = endingKey
            lastEndedTimestamp = System.currentTimeMillis()
        }
        callGeneration++
        lookupJob?.cancel()
        lookupJob = null
        fallbackAnnounceRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackAnnounceRunnable = null
        currentAnnouncement = null
        context.getSystemService(NotificationManager::class.java)?.cancel(CALLER_NOTICE)
        isRinging = false
        currentCallerName = ""
        currentCallerNumber = ""
        voiceRetryCount = 0
        isSpeakingAnnouncement = false

        stopProximityHandSensor(context)
        stopVoiceResponseListener()
        dismissFloatingCallHud()
        try {
            nativeTts?.stop()
        } catch (_: Exception) {}
    }

    // ── 1. Caller Announcement with Voice Prompt (Truecaller Style) ────────────
    private fun announceCallerWithPrompt(context: Context, speechText: String) {
        val generation = callGeneration
        val announcementId = "$UTTERANCE_CALL_ANNOUNCE-$generation"
        val audio = context.getSystemService(AudioManager::class.java)
        val ringerMode = audio?.ringerMode
        Log.i(TAG, "announceCallerWithPrompt: ringerMode=$ringerMode text='$speechText'")
        if (ringerMode != AudioManager.RINGER_MODE_NORMAL) {
            startVoiceResponseListener(context)
            return
        }

        if (nativeTts == null) init(context)

        // Follow the call volume for caller announcements.
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_RING)
        }

        isSpeakingAnnouncement = true

        fun finishAnnouncementAndStartListening() {
            if (generation != callGeneration || !isSpeakingAnnouncement) return
            isSpeakingAnnouncement = false
            if (!isRinging || isActiveCallOrOutgoingAudio(context)) {
                if (isRinging) onCallEnded(context)
                return
            }
            Log.i(TAG, "TTS announcement finished. Restoring ringtone and activating voice mic...")

    
            // 2. Wait 250ms for audio echo/buffer to clear, then activate mic for voice commands
            mainHandler.postDelayed({
                if (generation == callGeneration && isRinging && !isListeningVoiceResponse && !isActiveCallOrOutgoingAudio(context)) {
                    startVoiceResponseListener(context)
                }
            }, 250L)
        }

        fun doSpeak() {
            if (generation != callGeneration || !isRinging || isActiveCallOrOutgoingAudio(context)) {
                if (isRinging && isActiveCallOrOutgoingAudio(context)) onCallEnded(context)
                return
            }
            try {
                nativeTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        Log.d(TAG, "TTS announcement started: '$speechText'")
                    }
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == announcementId && isRinging) {
                            mainHandler.post {
                                finishAnnouncementAndStartListening()
                            }
                        }
                    }
                    @Deprecated("Deprecated in Java", ReplaceWith("onError(utteranceId, errorCode)"))
                    @Suppress("DEPRECATION")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == announcementId && isRinging) {
                            mainHandler.post { finishAnnouncementAndStartListening() }
                        }
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == announcementId && isRinging) {
                            mainHandler.post { finishAnnouncementAndStartListening() }
                        }
                    }
                })

                val res = nativeTts?.speak(speechText, TextToSpeech.QUEUE_FLUSH, params, announcementId)
                if (res != TextToSpeech.SUCCESS) {
                    Log.w(TAG, "nativeTts.speak returned $res, completing announcement immediately")
                    mainHandler.postDelayed({ finishAnnouncementAndStartListening() }, 300L)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error speaking call announcement", e)
                finishAnnouncementAndStartListening()
            }
        }

        if (!isTtsReady) {
            init(context)
            mainHandler.postDelayed({
                if (generation == callGeneration && isRinging) {
                    if (isTtsReady) {
                        doSpeak()
                    } else {
                        Log.w(TAG, "TTS not ready after 400ms fallback, starting ring & mic")
                        finishAnnouncementAndStartListening()
                    }
                }
            }, 400L)
        } else {
            doSpeak()
        }

        // Safety watchdog: ONLY fires if TTS hangs for > 4.5 seconds (never at 1000ms!)
        // Mic will NEVER open prematurely while TTS is speaking.
        mainHandler.postDelayed({
            if (isRinging && isSpeakingAnnouncement) {
                Log.w(TAG, "Watchdog timer (12000ms) fired while waiting for TTS announcement")
                finishAnnouncementAndStartListening()
            }
        }, 12000L)
    }

    // ── 2. Hand Gesture Mechanism (Proximity Sensor) ──────────────────────────
    private fun startProximityHandSensor(context: Context) {
        try {
            sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)

            if (proximitySensor == null) {
                Log.w(TAG, "Device does not possess a hardware proximity sensor")
                return
            }

            proximityListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    event ?: return
                    val distance = event.values[0]
                    val maxRange = proximitySensor?.maximumRange ?: 5f
                    val isNear = distance < maxRange && distance < 4f

                    val now = System.currentTimeMillis()
                    if (isNear) {
                        handNearTimestamp = now
                        Log.d(TAG, "Hand near sensor: distance=$distance")
                    } else {
                        if (handNearTimestamp > 0 && isRinging) {
                            val duration = now - handNearTimestamp
                            // Wave duration: hand was near for between 70ms and 1800ms
                            if (duration in 70..1800) {
                                Log.i(TAG, "Wave gesture detected ($duration ms)! Answering call...")
                                onCallEnded(context)
                                answerCall(context)
                            } else if (duration > 2000) {
                                Log.i(TAG, "Long hover/cover detected ($duration ms)! Declining call...")
                                onCallEnded(context)
                                declineCall(context)
                            }
                        }
                        handNearTimestamp = 0
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }

            sensorManager?.registerListener(proximityListener, proximitySensor, SensorManager.SENSOR_DELAY_UI)
            Log.i(TAG, "Proximity hand gesture listener registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register proximity sensor", e)
        }
    }

    private fun stopProximityHandSensor(context: Context) {
        try {
            proximityListener?.let {
                sensorManager?.unregisterListener(it)
            }
            proximityListener = null
            handNearTimestamp = 0
        } catch (_: Exception) {}
    }

    // ── 3. Hands-Free Voice Response Recognition ──────────────────────────────
    private fun startVoiceResponseListener(context: Context) {
        if (!isRinging) return
        mainHandler.post {
            if (!isRinging || isListeningVoiceResponse) return@post
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "RECORD_AUDIO permission not granted for call voice response")
                return@post
            }

            try {
                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    Log.w(TAG, "SpeechRecognizer is not available on this device")
                    return@post
                }

                isListeningVoiceResponse = true
                try {
                    speechRecognizer?.stopListening()
                    speechRecognizer?.destroy()
                } catch (_: Exception) {}
                speechRecognizer = null

                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            Log.i(TAG, "🎙️ Call response mic is LIVE — say 'Accept' or 'Decline'")
                        }
                        override fun onBeginningOfSpeech() {
                            Log.d(TAG, "Voice detected...")
                        }
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            Log.d(TAG, "Voice ended...")
                        }
                        override fun onError(error: Int) {
                            Log.w(TAG, "SpeechRecognizer error: $error")
                            isListeningVoiceResponse = false
                            try {
                                speechRecognizer?.destroy()
                                speechRecognizer = null
                            } catch (_: Exception) {}
                            // Limit to 1 retry to avoid infinite mic flapping/flickering
                            if (isRinging && voiceRetryCount < 1) {
                                voiceRetryCount++
                                mainHandler.postDelayed({
                                    if (isRinging && !isListeningVoiceResponse) {
                                        startVoiceResponseListener(context)
                                    }
                                }, 1200L)
                            } else {
                                Log.i(TAG, "Call voice mic listener stopped (voiceRetryCount=$voiceRetryCount).")
                            }
                        }
                        override fun onResults(results: Bundle?) {
                            isListeningVoiceResponse = false
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
                            evaluateVoiceResponse(context, matches)
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
                            evaluateVoiceResponse(context, matches)
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra("android.speech.extra.DICTATION_MODE", true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 300L)
                }

                speechRecognizer?.startListening(intent)
                Log.i(TAG, "Started SpeechRecognizer for call voice command")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start speech recognizer for call response", e)
                isListeningVoiceResponse = false
            }
        }
    }

    private fun evaluateVoiceResponse(context: Context, matches: List<String>) {
        if (!isRinging) return
        val joined = matches.joinToString(" ").lowercase(Locale.ROOT)
        Log.i(TAG, "Voice response heard: '$joined'")

        val isAccept = joined.contains("accept") || joined.contains("answer") ||
                       joined.contains("pick") || joined.contains("haan") ||
                       joined.contains("ha") || joined.contains("uthao") ||
                       joined.contains("uthaye") || joined.contains("yes") ||
                       joined.contains("receive") || joined.contains("le lo")

        val isDecline = joined.contains("decline") || joined.contains("reject") ||
                        joined.contains("cut") || joined.contains("kaat") ||
                        joined.contains("kat") || joined.contains("nahi") ||
                        joined.contains("cancel") || joined.contains("ignore") ||
                        joined.contains("no") || joined.contains("busy") ||
                        joined.contains("hatao") || joined.contains("mat uthao")

        if (isAccept) {
            Log.i(TAG, "Voice command accepted call!")
            onCallEnded(context)
            answerCall(context)
        } else if (isDecline) {
            Log.i(TAG, "Voice command declined call!")
            onCallEnded(context)
            declineCall(context)
        }
    }

    private fun stopVoiceResponseListener() {
        if (!isListeningVoiceResponse && speechRecognizer == null) return
        try {
            isListeningVoiceResponse = false
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (_: Exception) {}
    }


    fun dismissFloatingCallHud() {
        val view = floatingCallView ?: return
        floatingCallView = null
        val windows = windowManager
        mainHandler.post { runCatching { windows?.removeView(view) } }
    }

    // ── 5. Bulletproof Call Action Implementations ────────────────────────────
    /**
     * Answers the currently ringing call via all available Android APIs.
     */
    fun answerCall(context: Context): Boolean {
        Log.i(TAG, "Executing answerCall...")
        var answered = false

        // 1. IshaNotificationListenerService VoIP / dialer action intent
        if (IshaNotificationListenerService.answerActiveCall(context)) {
            answered = true
            Log.i(TAG, "Call answered via IshaNotificationListenerService active intent")
        }

        // 2. TelecomManager acceptRingingCall (Android 8.0+)
        if (!answered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
                    telecom?.acceptRingingCall()
                    answered = true
                    Log.i(TAG, "Call answered via TelecomManager.acceptRingingCall()")
                }
            } catch (e: Exception) {
                Log.w(TAG, "TelecomManager acceptRingingCall failed: ${e.message}")
            }
        }

        // 3. Scan active notifications for Answer / Accept action
        if (!answered) {
            val notifService = IshaNotificationListenerService.instance
            val sbns = notifService?.activeNotifications
            if (sbns != null) {
                for (sbn in sbns) {
                    val actions = sbn.notification.actions ?: continue
                    for (action in actions) {
                        val title = (action.title?.toString() ?: "").lowercase(Locale.ROOT)
                        if (title.contains("answer") || title.contains("accept") || title.contains("उत्तर") || title.contains("उठाओ")) {
                            try {
                                action.actionIntent.send()
                                answered = true
                                Log.i(TAG, "Call answered via notification action from ${sbn.packageName}")
                                break
                            } catch (e: Exception) {
                                Log.w(TAG, "Notification action intent send failed: ${e.message}")
                            }
                        }
                    }
                    if (answered) break
                }
            }
        }

        // 4. Accessibility Service click & gesture
        if (!answered) {
            val a11y = IshaAccessibilityService.instance
            if (a11y != null) {
                answered = a11y.answerIncomingCall()
                if (answered) Log.i(TAG, "Call answered via IshaAccessibilityService")
            }
        }

        // 5. Headset hook media button broadcast fallback
        if (!answered) {
            try {
                val mediaIntentDown = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                    putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK))
                    flags = Intent.FLAG_RECEIVER_FOREGROUND
                }
                context.sendBroadcast(mediaIntentDown)
                val mediaIntentUp = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                    putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK))
                    flags = Intent.FLAG_RECEIVER_FOREGROUND
                }
                context.sendBroadcast(mediaIntentUp)
                answered = true
                Log.i(TAG, "Dispatched HEADSETHOOK key events as fallback")
            } catch (e: Exception) {
                Log.w(TAG, "Headset hook fallback error: ${e.message}")
            }
        }

        vibrateFeedback(context, isSuccess = true)
        speakFeedback("Call accepted")
        return answered
    }

    /**
     * Declines the currently ringing call via all available Android APIs.
     */
    fun declineCall(context: Context): Boolean {
        Log.i(TAG, "Executing declineCall...")
        var declined = false

        // 1. IshaNotificationListenerService VoIP / dialer action intent
        if (IshaNotificationListenerService.declineActiveCall(context)) {
            declined = true
            Log.i(TAG, "Call declined via IshaNotificationListenerService active intent")
        }

        // 2. TelecomManager endCall (Android 9.0+)
        if (!declined && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
                    @Suppress("DEPRECATION")
                    declined = telecom?.endCall() ?: false
                    Log.i(TAG, "Call declined via TelecomManager.endCall(): $declined")
                }
            } catch (e: Exception) {
                Log.w(TAG, "TelecomManager endCall failed: ${e.message}")
            }
        }

        // 3. Scan active notifications for Decline / Reject action
        if (!declined) {
            val notifService = IshaNotificationListenerService.instance
            val sbns = notifService?.activeNotifications
            if (sbns != null) {
                for (sbn in sbns) {
                    val actions = sbn.notification.actions ?: continue
                    for (action in actions) {
                        val title = (action.title?.toString() ?: "").lowercase(Locale.ROOT)
                        if (title.contains("decline") || title.contains("reject") || title.contains("dismiss") || title.contains("अस्वीकार")) {
                            try {
                                action.actionIntent.send()
                                declined = true
                                Log.i(TAG, "Call declined via notification action from ${sbn.packageName}")
                                break
                            } catch (e: Exception) {
                                Log.w(TAG, "Notification action intent send failed: ${e.message}")
                            }
                        }
                    }
                    if (declined) break
                }
            }
        }

        // 4. Accessibility Service click & gesture
        if (!declined) {
            val a11y = IshaAccessibilityService.instance
            if (a11y != null) {
                declined = a11y.declineIncomingCall()
                if (declined) Log.i(TAG, "Call declined via IshaAccessibilityService")
            }
        }

        vibrateFeedback(context, isSuccess = false)
        speakFeedback("Call declined")
        return declined
    }

    private fun vibrateFeedback(context: Context, isSuccess: Boolean) {
        try {
            val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val timings = if (isSuccess) longArrayOf(0, 80, 50, 80) else longArrayOf(0, 160)
                vib.vibrate(VibrationEffect.createWaveform(timings, -1))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(if (isSuccess) 120 else 200)
            }
        } catch (_: Exception) {}
    }

    private fun speakFeedback(text: String) {
        try {
            nativeTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "CALL_FEEDBACK")
        } catch (_: Exception) {}
    }
}
