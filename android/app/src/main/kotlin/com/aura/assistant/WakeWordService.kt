package com.aura.assistant

import android.annotation.SuppressLint
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import android.provider.Settings
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.aura.assistant.audio.IshaDiagnostics
import com.aura.assistant.audio.AuraDiagnostics
import com.aura.assistant.IshaDynamicIsland
import com.aura.assistant.audio.MicOwnershipManager
import com.aura.assistant.audio.MicOwner
import com.aura.assistant.wakeword.HeyIshaDetector
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.aura.assistant.wakeword.WakeWordConfirmation
import android.annotation.SuppressLint as SL

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import java.net.URLEncoder

/**
 * Persistent background wake-word and shake service.
 *
 * Listens silently using openWakeWord ONNX acoustic keyword spotting (16 kHz mono PCM)
 * to detect the "Hey Aura" trigger phrase in the background with high precision and low battery usage.
 *
 * Also supports device shake detection via accelerometer (at SENSOR_DELAY_UI for low battery usage).
 *
 * On trigger:
 *   - Broadcasts ACTION_WAKE (with reason "wake" or "shake") to MainActivity so Flutter knows.
 *   - Shows AuraDynamicIsland at the top.
 */
class WakeWordService : Service(), SensorEventListener {

    companion object {
        const val ACTION_WAKE = "com.aura.WAKE_WORD"
        const val ACTION_START = "com.aura.wake.START"
        const val ACTION_STOP  = "com.aura.wake.STOP"
        const val ACTION_CONFIG = "com.aura.wake.CONFIG"
        const val ACTION_PAUSE  = "com.aura.wake.PAUSE"
        const val ACTION_RESUME = "com.aura.wake.RESUME"

        const val EXTRA_REASON = "reason"
        const val EXTRA_SCORE  = "score"
        const val EXTRA_MODEL  = "model"
        const val EXTRA_WAKE_ENABLED = "wake_enabled"
        const val EXTRA_SHAKE_ENABLED = "shake_enabled"

        private const val CHANNEL_ID   = "aura_wake_silent"
        private const val CHANNEL_NAME = "AURA Background Listening"
        private const val NOTIF_ID     = 9001

        private const val TAG = "AuraWakeWord"

        private const val COOLDOWN_MS = 5_000L
        private const val ECHO_SETTLE_MS = 1_500L
        // Also serialize service recreation while the old worker is releasing AudioRecord.
        private val wakeCapture = Mutex()

        // AURA Calibrated Double Quick-Shake Config
        private const val SHAKE_THRESHOLD       = 3.25f // Calibrated shake peak (3.25g)
        private const val BASELINE_RESET_G      = 1.50f // Drops below ~1.5g after first peak
        private const val SHAKE_MIN_INTERVAL_MS = 120L  // Minimum reversal time between shakes
        private const val SHAKE_MAX_INTERVAL_MS = 600L  // Max window for 2 consecutive shakes
        private const val SHAKE_COOLDOWN_MS     = 2500L // Cooldown after activation

        @Volatile var isRunning = false
        @Volatile var wakeEnabled = false
        @Volatile var shakeEnabled = false
        @Volatile var isPaused = false
        @Volatile var isTtsSpeaking = false  // True while Aura is speaking — prevents self-echo

        const val ACTION_TTS_START = "com.aura.wake.TTS_START"  // Flutter → Kotlin: TTS started
        const val ACTION_TTS_END   = "com.aura.wake.TTS_END"    // Flutter → Kotlin: TTS finished

        fun scheduleMorningUnlockReminder(
            ctx: Context,
            title: String,
            message: String,
            contact: String = ""
        ) {
            ctx.getSharedPreferences("aura_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("isha_morning_reminder_active", true)
                .putString("isha_morning_reminder_title", title)
                .putString("isha_morning_reminder_message", message)
                .putString("isha_morning_reminder_contact", contact)
                .apply()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var nextWakeAt = 0L
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Wake worker failed", e) })
    private var detectionJob: Job? = null
    private var captureGeneration = 0
    private var retryDelay = 1_500L
    private val retryWake = Runnable { startWakeEngine() }

    // AURA Quick Shake state
    private var shakePeakCount = 0
    private var sawBaselineBetweenPeaks = false
    private var firstPeakTimestamp = 0L
    private var lastPeakTimestamp = 0L
    private var lastShakeTriggerTimestamp = 0L

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null

    // Screen + TTS state receiver
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.i(TAG, "Screen turned OFF — wake word continues listening in background")
                    // Do NOT pause wake engine here; hands-free wake word must listen while phone is locked/resting!
                }
                Intent.ACTION_SCREEN_ON -> {
                    Log.i(TAG, "Screen turned ON")
                    if (isRunning && wakeEnabled && !isPaused && detectionJob == null) {
                        startWakeEngine()
                    }
                }
                ACTION_TTS_START -> {
                    Log.i(TAG, "TTS speaking — muting wake mic to prevent self-echo")
                    isTtsSpeaking = true
                    pauseWakeEngine()  // Stop mic entirely while Aura speaks
                }
                ACTION_TTS_END -> {
                    Log.i(TAG, "TTS finished — resuming wake mic after 1800ms delay (echo settling)")
                    isTtsSpeaking = false
                    nextWakeAt = maxOf(nextWakeAt, SystemClock.elapsedRealtime() + ECHO_SETTLE_MS)
                    // Resume with 1800ms delay to let speaker audio fully decay from mic input.
                    handler.postDelayed({
                        if (isRunning && wakeEnabled && !isPaused && !isTtsSpeaking) {
                            startWakeEngine()
                        }
                    }, 1800L)
                }
                Intent.ACTION_USER_PRESENT -> {
                    Log.i(TAG, "Device unlocked (ACTION_USER_PRESENT) — checking morning priority reminders")
                    checkAndTriggerMorningReminder(context ?: applicationContext)
                }
                "com.aura.assistant.SHAKE_TOGGLE" -> {
                    val enabled = intent.getBooleanExtra("enabled", false)
                    shakeEnabled = enabled
                    if (enabled) startShakeSensor() else stopShakeSensor()
                    Log.i(TAG, "Shake detection runtime toggle received in WakeWordService: enabled=$enabled")
                }
            }
        }
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────────

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("aura_settings", Context.MODE_PRIVATE)
        shakeEnabled = prefs.getBoolean("shake_enabled", false)
        createSilentNotificationChannel()
        initShakeSensor()
        registerScreenReceiver()
        runCatching { com.aura.assistant.audio.IshaBluetoothAudioRouter.init(applicationContext) }
        try {
            com.aura.assistant.auth.IshaAuthManager.init(this)
            com.aura.assistant.sync.IshaDeviceRegistry.init(this)
            com.aura.assistant.sync.IshaCrossDeviceBridge.init(this)
        } catch (e: Exception) {
            android.util.Log.w("WakeWordService", "CrossDeviceBridge init error: ${e.message}")
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerScreenReceiver() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(ACTION_TTS_START)   // Flutter broadcasts when TTS starts speaking
                addAction(ACTION_TTS_END)     // Flutter broadcasts when TTS finishes
                addAction("com.aura.assistant.SHAKE_TOGGLE")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, filter)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register screenReceiver", e)
        }
    }

    private fun updateForegroundNotification() {
        try {
            val notif = buildSilentNotification()
            val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val fgsType = if (hasMicPerm) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIF_ID, notif, fgsType)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgsType = if (hasMicPerm) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                startForeground(NOTIF_ID, notif, fgsType)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            Log.e(TAG, "updateForegroundNotification error (${e.message})", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("aura_settings", Context.MODE_PRIVATE)
        when (intent?.action) {
            ACTION_STOP -> { stopListening(); stopShakeSensor(); stopSelf(); return START_NOT_STICKY }
            ACTION_PAUSE -> { isPaused = true; pauseWakeEngine(); return START_STICKY }
            ACTION_RESUME -> {
                isPaused = false
                isRunning = true
                nextWakeAt = maxOf(nextWakeAt, SystemClock.elapsedRealtime() + ECHO_SETTLE_MS)
                startWakeEngine()
                return START_STICKY
            }
            ACTION_CONFIG -> {
                wakeEnabled = intent.getBooleanExtra(EXTRA_WAKE_ENABLED, prefs.getBoolean("wake_word_enabled", true))
                shakeEnabled = intent.getBooleanExtra(EXTRA_SHAKE_ENABLED, prefs.getBoolean("shake_enabled", true))
                isRunning = true
                updateForegroundNotification()
                if (!wakeEnabled || isPaused) {
                    pauseWakeEngine()
                } else {
                    startWakeEngine()
                }
                if (!shakeEnabled) {
                    stopShakeSensor()
                } else {
                    startShakeSensor()
                }
                return START_STICKY
            }
            ACTION_START -> {
                wakeEnabled = intent.getBooleanExtra(EXTRA_WAKE_ENABLED, prefs.getBoolean("wake_word_enabled", true))
                shakeEnabled = intent.getBooleanExtra(EXTRA_SHAKE_ENABLED, prefs.getBoolean("shake_enabled", true))
                updateForegroundNotification()
                startListening()
                return START_STICKY
            }
            else -> {
                wakeEnabled = intent?.getBooleanExtra(EXTRA_WAKE_ENABLED, prefs.getBoolean("wake_word_enabled", true))
                    ?: prefs.getBoolean("wake_word_enabled", true)
                shakeEnabled = intent?.getBooleanExtra(EXTRA_SHAKE_ENABLED, prefs.getBoolean("shake_enabled", true))
                    ?: prefs.getBoolean("shake_enabled", true)

                updateForegroundNotification()
                startListening()
            }
        }
        return START_STICKY   // Restart if killed
    }

    override fun onDestroy() {
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        stopListening()
        super.onDestroy()
    }

    // ── Notification (silent, minimal — like Gemini) ───────────────────────────

    private fun createSilentNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_MIN   // No sound, no vibration, no heads-up
        ).apply {
            description = "AURA wake word detection"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildSilentNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val openIntent = if (launchIntent != null) {
            PendingIntent.getActivity(
                this, 0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        // Safe status bar icon: use dedicated vector icon or standard Android system icon
        val smallIconRes = try {
            val resId = resources.getIdentifier("ic_isha_notification", "drawable", packageName)
            if (resId != 0) resId else {
                val auraId = resources.getIdentifier("ic_aura_notification", "drawable", packageName)
                if (auraId != 0) auraId else android.R.drawable.ic_popup_reminder
            }
        } catch (_: Exception) {
            android.R.drawable.ic_popup_reminder
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ISHA")
            .setContentText("ISHA Assistant active — say \"Hey Isha\" or shake")
            .setSmallIcon(smallIconRes)
            .apply { if (openIntent != null) setContentIntent(openIntent) }
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)  // Hidden from shade by default
            .setVisibility(NotificationCompat.VISIBILITY_SECRET) // Hidden on lock screen
            .build()
    }

    // ── AURA Quick Shake Sensor ───────────────────────────────────────────────

    private fun initShakeSensor() {
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        startShakeSensor()
    }

    private fun startShakeSensor() {
        if (shakeEnabled && accelerometer != null) {
            sensorManager?.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun stopShakeSensor() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!shakeEnabled || event == null) {
            stopShakeSensor()
            return
        }
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val gX = x / SensorManager.GRAVITY_EARTH
        val gY = y / SensorManager.GRAVITY_EARTH
        val gZ = z / SensorManager.GRAVITY_EARTH
        val gForce = sqrt((gX * gX + gY * gY + gZ * gZ).toDouble()).toFloat()

        val now = System.currentTimeMillis()
        if (now - lastShakeTriggerTimestamp < SHAKE_COOLDOWN_MS) return

        // Baseline-return requirement: phone must drop below ~1.5g after peak 1 before peak 2 can be accepted
        if (shakePeakCount == 1 && gForce <= BASELINE_RESET_G) {
            sawBaselineBetweenPeaks = true
        }

        // Standard double natural shake cadence (reversal within 1.0s)
        if (gForce >= SHAKE_THRESHOLD) {
            if (shakePeakCount == 0) {
                shakePeakCount = 1
                sawBaselineBetweenPeaks = false
                firstPeakTimestamp = now
                lastPeakTimestamp = now
            } else if (shakePeakCount == 1) {
                val elapsedSinceFirst = now - firstPeakTimestamp
                val elapsedSinceLast = now - lastPeakTimestamp

                if (sawBaselineBetweenPeaks && elapsedSinceLast >= SHAKE_MIN_INTERVAL_MS && elapsedSinceFirst <= SHAKE_MAX_INTERVAL_MS) {
                    shakePeakCount = 0
                    sawBaselineBetweenPeaks = false
                    lastShakeTriggerTimestamp = now
                    vibrateQuickShake()
                    // Release mic first; delay broadcast by 200ms so the mic pipeline
                    // fully settles before Flutter's STT tries to open AudioRecord.
                    pauseWakeEngine()
                    handler.postDelayed({
                        onTriggerDetected("shake", 1.0f, "Shake Sensor")
                    }, 200L)
                } else if (elapsedSinceFirst > SHAKE_MAX_INTERVAL_MS) {
                    shakePeakCount = 1
                    sawBaselineBetweenPeaks = false
                    firstPeakTimestamp = now
                    lastPeakTimestamp = now
                }
            }
        } else {
            if (shakePeakCount == 1 && gForce <= BASELINE_RESET_G) {
                sawBaselineBetweenPeaks = true
            }
            if (shakePeakCount > 0 && (now - firstPeakTimestamp > SHAKE_MAX_INTERVAL_MS)) {
                shakePeakCount = 0
                sawBaselineBetweenPeaks = false
            }
        }
    }

    private fun vibrateQuickShake() {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 75, 60, 75), -1))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(longArrayOf(0, 75, 60, 75), -1)
            }
        } catch (_: Exception) {}
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ── Audio Recording Loop with Duty-Cycling and Cadence Filtering ─────────

    private fun startListening() {
        isRunning = true
        startShakeSensor()
        if (wakeEnabled && !isPaused && !isTtsSpeaking) startWakeEngine() else pauseWakeEngine()
    }

    /** Called on the main thread. A worker owns its recorder, detector and native sessions. */
    private fun startWakeEngine() {
        handler.removeCallbacks(retryWake)
        if (!isRunning || !wakeEnabled || isPaused || isTtsSpeaking || detectionJob != null) return
        val granted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        IshaDiagnostics.updateWake { it.copy(permissionGranted = granted, serviceRunning = true) }
        if (!granted) return
        val waitMs = nextWakeAt - SystemClock.elapsedRealtime()
        if (waitMs > 0) {
            handler.postDelayed(retryWake, waitMs)
            return
        }

        val generation = captureGeneration
        var result: Float? = null
        val job = serviceScope.launch {
            wakeCapture.withLock {
                if (!MicOwnershipManager.requestOwnership(MicOwner.WAKE_WORD)) return@withLock
                try {
                    result = listenForWake()
                } finally {
                    MicOwnershipManager.releaseOwnership(MicOwner.WAKE_WORD)
                    IshaDiagnostics.updateWake { it.copy(micOwned = false, modelLoaded = false, inferenceRunning = false) }
                }
            }
        }
        detectionJob = job
        job.invokeOnCompletion { failure ->
            handler.post {
                if (detectionJob !== job) return@post
                detectionJob = null
                if (!isRunning || !wakeEnabled || isPaused || isTtsSpeaking) return@post
                val score = result
                if (generation == captureGeneration && score != null) {
                    retryDelay = 1_500L
                    nextWakeAt = SystemClock.elapsedRealtime() + COOLDOWN_MS
                    onTriggerDetected("wake", score, "Hey Isha")
                    // If Android prevents the voice activity from opening, re-arm after cooldown.
                    handler.postDelayed(retryWake, COOLDOWN_MS)
                } else {
                    if (failure != null && failure !is kotlinx.coroutines.CancellationException) {
                        Log.w(TAG, "Wake capture failed", failure)
                    }
                    val wait = if (generation != captureGeneration) 0L else retryDelay
                    if (wait > 0) retryDelay = (retryDelay * 2).coerceAtMost(15_000L)
                    handler.postDelayed(retryWake, wait)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun listenForWake(): Float? {
        val minBytes = AudioRecord.getMinBufferSize(HeyIshaDetector.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBytes > 0) { "16 kHz microphone unavailable ($minBytes)" }
        HeyIshaDetector(assets).use { detector ->
            val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, HeyIshaDetector.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBytes, HeyIshaDetector.FRAME_SIZE * 4))
            try {
                check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone initialization failed" }
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone did not start" }
                IshaDiagnostics.updateWake { it.copy(micOwned = true, modelLoaded = true, inferenceRunning = true) }
                val frame = ShortArray(HeyIshaDetector.FRAME_SIZE)
                var filled = 0
                var voicedFramesLeft = 0
                val confirmation = WakeWordConfirmation()
                while (kotlinx.coroutines.currentCoroutineContext().isActive &&
                    MicOwnershipManager.currentOwner.value == MicOwner.WAKE_WORD) {
                    val count = recorder.read(frame, filled, frame.size - filled, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0) { "Microphone read failed ($count)" }
                    filled += count
                    if (filled < frame.size) {
                        delay(12)
                        continue
                    }
                    filled = 0
                    val score = detector.process(frame)
                    val energy = frame.sumOf { it.toDouble() * it }
                    val rms = sqrt(energy / frame.size) / 32768.0
                    // ── RMS gate (tuned for LAVA LEX402 physical hardware) ──────────────────────
                    // 0.030 ≈ quiet spoken voice at arm's length. Room noise / TV / music typically
                    // stays below 0.015–0.020. Raising the gate from 0.015→0.030 blocks most
                    // ambient-noise false triggers while keeping natural-voice detection intact.
                    // voicedFramesLeft hangover reduced 8→5 frames (~60ms) to shrink the window
                    // during which a trailing silent/noise frame can still count as "voiced".
                    voicedFramesLeft = if (rms >= 0.030) 5 else (voicedFramesLeft - 1).coerceAtLeast(0)
                    // Extra guard: even if hangover says voiced, instantaneous RMS must be ≥ 0.012
                    // (very low bar, just blocks dead-silent frames from scoring as speech).
                    val activelyVoiced = voicedFramesLeft > 0 && rms >= 0.012
                    if (confirmation.accepts(score, activelyVoiced)) return score
                }
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }
        return null
    }

    private fun pauseWakeEngine() {
        captureGeneration++
        handler.removeCallbacks(retryWake)
        detectionJob?.cancel()
    }

    private fun stopListening() {
        isRunning = false
        pauseWakeEngine()
        stopShakeSensor()
        IshaDiagnostics.updateWake { it.copy(serviceRunning = false) }
    }

    // ── Gemini-Style Assistant Wake Trigger ────────────────────────────────────

    private fun onTriggerDetected(reason: String, score: Float = 0.0f, modelName: String = "") {
        Log.i(TAG, "Trigger detected: $reason (score=$score, model=$modelName) — starting Gemini Live Voice Chat directly")

        // Immediately pause wake engine and release mic ownership so Gemini Live can acquire it without contention
        pauseWakeEngine()
        MicOwnershipManager.releaseOwnership(MicOwner.WAKE_WORD)

        // Route audio to connected Bluetooth headset/earbuds if present so chime & voice play in-ear
        runCatching {
            val btStatus = com.aura.assistant.audio.IshaBluetoothAudioRouter.refreshStatus(applicationContext)
            if (btStatus.connected) {
                com.aura.assistant.audio.IshaBluetoothAudioRouter.acquireVoiceRoute(applicationContext)
            }
        }

        // 0. Immediate Haptic & Audio Chime Feedback so Boss knows ISHA is actively listening
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(75L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(75L)
            }
        } catch (_: Exception) {}

        com.aura.assistant.audio.IshaBluetoothAudioRouter.playAssistantReadyCue(applicationContext)

        IshaDiagnostics.updateWake {
            it.copy(
                micOwned = false,
                detectionCount = it.detectionCount + 1,
                lastDetectionTime = System.currentTimeMillis(),
                lastModelName = modelName,
                lastScore = score
            )
        }

        // Acquire wake lock to immediately power on display and keep it bright for voice interaction
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val isScreenOff = powerManager?.isInteractive == false
            val isLocked = keyguardManager?.isKeyguardLocked == true
            val wakeLockDuration = if (isScreenOff || isLocked) 10000L else 3000L
            val wakeLock = powerManager?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                "isha:VoiceWakeLock"
            )
            wakeLock?.acquire(wakeLockDuration)
            Log.i(TAG, "Screen wake lock acquired ($wakeLockDuration ms, isScreenOff=$isScreenOff, isLocked=$isLocked)")
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquisition failed: ${e.message}")
        }

        // 1. Show Dynamic Island overlay bubble on top (preserves user's foreground apps e.g. games, YouTube, WhatsApp)
        IshaDynamicIsland.show(applicationContext, "voice_mode")

        // 2. Engage Gemini Live voice duplex directly
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isScreenOff = powerManager?.isInteractive == false
        val isLocked = keyguardManager?.isKeyguardLocked == true
        val act = MainActivity.instance
        if (act != null) {
            act.startVoiceModeDirectly()
            // If screen was off or device is locked, also launch intent to ensure activity is frontmost and turns screen on over keyguard
            if (isScreenOff || isLocked) {
                try {
                    val voiceIntent = Intent(applicationContext, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra("open_voice_mode", true)
                        putExtra(EXTRA_REASON, reason)
                        putExtra(EXTRA_SCORE, score)
                        putExtra(EXTRA_MODEL, modelName)
                    }
                    startActivity(voiceIntent)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to bring MainActivity to front on dark/locked screen: ${e.message}")
                }
            }
        } else {
            // If MainActivity not yet in memory, launch it
            try {
                val voiceIntent = Intent(applicationContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("open_voice_mode", true)
                    putExtra(EXTRA_REASON, reason)
                    putExtra(EXTRA_SCORE, score)
                    putExtra(EXTRA_MODEL, modelName)
                }
                startActivity(voiceIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch MainActivity for voice mode", e)
            }
        }

        // 3. Broadcast to MainActivity in case it is already active
        sendBroadcast(Intent(ACTION_WAKE).apply {
            `package` = packageName
            putExtra(EXTRA_REASON, reason)
            putExtra(EXTRA_SCORE, score)
            putExtra(EXTRA_MODEL, modelName)
        })
    }

    // ── Morning First-Unlock Event Reminder Trigger ───────────────────────────

    private fun checkAndTriggerMorningReminder(ctx: Context) {
        try {
            val nativePrefs = ctx.getSharedPreferences("aura_settings", Context.MODE_PRIVATE)
            val legacyPrefs = ctx.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val hasNative = nativePrefs.getBoolean("isha_morning_reminder_active", false)
            val hasLegacy = legacyPrefs.getBoolean("flutter.aura_morning_reminder_active", false)

            if (hasNative || hasLegacy) {
                val title = if (hasNative) {
                    nativePrefs.getString("isha_morning_reminder_title", "Boss, Important Reminder! ☀️")
                        ?: "Boss, Important Reminder! ☀️"
                } else {
                    legacyPrefs.getString("flutter.aura_morning_reminder_title", "Boss, Important Reminder! ☀️")
                        ?: "Boss, Important Reminder! ☀️"
                }
                val message = if (hasNative) {
                    nativePrefs.getString("isha_morning_reminder_message", "Aapka scheduled reminder ready hai.")
                        ?: "Aapka scheduled reminder ready hai."
                } else {
                    legacyPrefs.getString("flutter.aura_morning_reminder_message", "Aapka scheduled reminder ready hai.")
                        ?: "Aapka scheduled reminder ready hai."
                }
                val contact = if (hasNative) {
                    nativePrefs.getString("isha_morning_reminder_contact", "") ?: ""
                } else {
                    legacyPrefs.getString("flutter.aura_morning_reminder_contact", "") ?: ""
                }

                if (hasNative) {
                    nativePrefs.edit().putBoolean("isha_morning_reminder_active", false).apply()
                }
                if (hasLegacy) {
                    legacyPrefs.edit().putBoolean("flutter.aura_morning_reminder_active", false).apply()
                }

                Log.i(TAG, "Triggering morning unlock reminder: $title")
                showMorningReminderNotification(ctx, title, message, contact)
                if (Settings.canDrawOverlays(ctx)) {
                    IshaDynamicIsland.show(ctx, "morning_reminder")
                }
                return
            }

            // Also surface today's calendar schedule once per morning unlock (6 AM - 10 AM)
            val cal = java.util.Calendar.getInstance()
            val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
            val todayKey = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cal.time)
            if (nativePrefs.getBoolean("morning_calendar_enabled", false) && hour in 6..10 &&
                nativePrefs.getString("last_morning_calendar_date", "") != todayKey) {
                val hasCalPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.READ_CALENDAR
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (hasCalPerm) {
                    val events = queryTodayCalendarTitles(ctx)
                    if (events.isNotEmpty()) {
                        nativePrefs.edit().putString("last_morning_calendar_date", todayKey).apply()
                        val summary = events.joinToString("\n• ", prefix = "• ")
                        showMorningReminderNotification(ctx, "Good morning Boss! Aaj ka schedule ☀️", summary, "")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking morning reminder", e)
        }
    }

    private fun queryTodayCalendarTitles(ctx: Context): List<String> {
        val titles = mutableListOf<String>()
        return try {
            val startOfDay = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
            }.timeInMillis
            val endOfDay = startOfDay + 24L * 60L * 60L * 1000L
            val builder = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon()
            android.content.ContentUris.appendId(builder, startOfDay)
            android.content.ContentUris.appendId(builder, endOfDay)
            ctx.contentResolver.query(
                builder.build(),
                arrayOf(
                    android.provider.CalendarContract.Instances.TITLE,
                    android.provider.CalendarContract.Instances.BEGIN
                ),
                null,
                null,
                "${android.provider.CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val timeFmt = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.getDefault())
                while (cursor.moveToNext() && titles.size < 4) {
                    val title = cursor.getString(0)?.trim().orEmpty()
                    val begin = cursor.getLong(1)
                    if (title.isNotBlank()) {
                        titles.add("$title (${timeFmt.format(java.util.Date(begin))})")
                    }
                }
            }
            titles
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun showMorningReminderNotification(ctx: Context, title: String, message: String, contact: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "aura_reminders_priority"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "AURA Priority Reminders",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "High priority reminders for events, birthdays and occasions"
                    enableVibration(true)
                    setShowBadge(true)
                }
                nm.createNotificationChannel(channel)
            }

            val launchIntent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("from_morning_reminder", true)
                putExtra("reminder_title", title)
                putExtra("reminder_message", message)
            }
            val contentPI = PendingIntent.getActivity(
                ctx, 1001, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(ctx, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(contentPI)

            if (contact.isNotBlank()) {
                val cleanNum = contact.replace(Regex("[^0-9+]"), "")
                val uriStr = if (cleanNum.length >= 7) {
                    "https://api.whatsapp.com/send?phone=$cleanNum&text=${URLEncoder.encode(message, "UTF-8")}"
                } else {
                    "https://api.whatsapp.com/send?text=${URLEncoder.encode(message, "UTF-8")}"
                }
                val waIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                val waPI = PendingIntent.getActivity(
                    ctx, 1002, waIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(android.R.drawable.ic_menu_send, "WhatsApp Pe Wish Karein 💬", waPI)
            }

            nm.notify(9002, builder.build())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show morning reminder notification", e)
        }
    }
}

