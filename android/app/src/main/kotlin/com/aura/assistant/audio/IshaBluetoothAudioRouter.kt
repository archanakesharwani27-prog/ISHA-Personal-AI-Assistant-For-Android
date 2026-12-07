package com.aura.assistant.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.role.RoleManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.assistant.ui.components.IshaSettingsManager
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Snapshot of currently connected Bluetooth/headset audio devices and Digital Assistant readiness.
 */
data class BluetoothAudioStatus(
    val connected: Boolean = false,
    val routeActive: Boolean = false,
    val speakerOverride: Boolean = false,
    val deviceName: String = "",
    val routeLabel: String = "Phone Speaker & Mic",
    val hasBluetoothMic: Boolean = false,
    val routeDeviceType: Int? = null,
    val isDefaultAssistant: Boolean = false,
    val bluetoothRoutingEnabled: Boolean = true
)

/**
 * Coordinates Bluetooth Earbuds / TWS / Neckband / Car Audio routing and Android Digital
 * Assistant (VoiceInteractionService) status without modifying ISHA's frozen voice parameters.
 *
 * When a Bluetooth headset or BLE headset is connected:
 * - Acquires MODE_IN_COMMUNICATION + setCommunicationDevice (API 31+) or SCO (API 26-30)
 * - Routes both Gemini Live 24kHz AudioTrack playback and 16kHz AudioRecord mic through the headset
 * - Automatically restores MODE_NORMAL & clears communication device when voice mode ends so
 *   stereo A2DP media apps (Spotify/YouTube) resume full-quality playback seamlessly.
 */
object IshaBluetoothAudioRouter {

    private const val TAG = "IshaBluetoothRouter"

    private val _status = MutableStateFlow(BluetoothAudioStatus())
    val status: StateFlow<BluetoothAudioStatus> = _status.asStateFlow()

    @Volatile private var initialized = false
    @Volatile private var routeActive = false
    @Volatile private var speakerOverride = false
    @Volatile private var preferredOutDevice: AudioDeviceInfo? = null
    @Volatile private var preferredInDevice: AudioDeviceInfo? = null
    @Volatile private var onRouteChangedCallback: ((Boolean) -> Unit)? = null
    private var voiceFocusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var btReceiverRegistered = false
    @Volatile private var scoAudioState = AudioManager.SCO_AUDIO_STATE_DISCONNECTED
    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun pickBestCommunicationType(availableTypes: Collection<Int>): Int? {
        val priority = listOf(
            26, // AudioDeviceInfo.TYPE_BLE_HEADSET
            7,  // AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            23, // AudioDeviceInfo.TYPE_HEARING_AID
            22, // AudioDeviceInfo.TYPE_USB_HEADSET
            3   // AudioDeviceInfo.TYPE_WIRED_HEADSET
        )
        return priority.firstOrNull { it in availableTypes }
    }

    internal fun pickPreferredAudioOutputType(availableTypes: Collection<Int>): Int? {
        return pickBestCommunicationType(availableTypes)
            ?: availableTypes.firstOrNull { it == 8 } // TYPE_BLUETOOTH_A2DP fallback
    }

    internal fun isBluetoothAudioType(type: Int?): Boolean {
        return type == 26 || type == 7 || type == 8 || type == 23
    }

    internal fun formatRouteLabel(
        connected: Boolean,
        deviceName: String,
        routeType: Int?,
        routeActive: Boolean,
        speakerOverride: Boolean
    ): String {
        if (!connected) return "Phone Speaker & Mic"
        if (speakerOverride) return "Phone Speaker (Override)"
        val cleanName = deviceName.trim().ifBlank { "Bluetooth Device" }
        val transport = when (routeType) {
            26 -> "LE Audio Mic & Audio"
            7 -> "Bluetooth HFP Mic & Audio"
            8 -> "Bluetooth A2DP Audio"
            23 -> "Hearing Aid Audio"
            3, 22 -> "Headset Mic & Audio"
            else -> "Bluetooth Audio"
        }
        return if (routeActive) "$cleanName • $transport (Active)" else "$cleanName • $transport (Ready)"
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext
        if (!initialized) {
            initialized = true
            registerAudioCallbacks(appCtx)
        }
        refreshStatus(appCtx)
    }

    fun setOnRouteChangedListener(listener: ((Boolean) -> Unit)?) {
        onRouteChangedCallback = listener
    }

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun isDefaultDigitalAssistant(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleHeld = runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                rm != null && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            }.getOrDefault(false)
            if (roleHeld) return true
        }
        val assistantSetting = runCatching {
            Settings.Secure.getString(context.contentResolver, "assistant")
        }.getOrNull().orEmpty()
        val voiceServiceSetting = runCatching {
            Settings.Secure.getString(context.contentResolver, "voice_interaction_service")
        }.getOrNull().orEmpty()
        val pkg = context.packageName
        return assistantSetting.contains(pkg, ignoreCase = true) ||
            voiceServiceSetting.contains(pkg, ignoreCase = true)
    }

    fun buildDefaultAssistantSettingsIntent(context: Context): Intent {
        val voiceInputIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        if (voiceInputIntent.resolveActivity(context.packageManager) != null) {
            return voiceInputIntent
        }
        val defaultAppsIntent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        if (defaultAppsIntent.resolveActivity(context.packageManager) != null) {
            return defaultAppsIntent
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleIntent = runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                    rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                } else null
            }.getOrNull()
            if (roleIntent != null) return roleIntent
        }
        return Intent(Settings.ACTION_SETTINGS)
    }

    fun launchDefaultAssistantSettings(context: Context): Boolean {
        return try {
            val intent = buildDefaultAssistantSettingsIntent(context).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Primary assistant settings intent failed (${e.message}), trying fallback")
            runCatching {
                context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                true
            }.getOrElse {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
                        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    true
                }.getOrDefault(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun findConnectedBluetoothName(context: Context, outDevices: Array<AudioDeviceInfo>): String {
        val btOut = outDevices.firstOrNull { isBluetoothAudioType(it.type) }
        val productName = btOut?.productName?.toString()?.trim().orEmpty()
        if (productName.isNotBlank()) return productName

        if (!hasBluetoothConnectPermission(context)) return ""
        return runCatching {
            val bm = context.getSystemService(BluetoothManager::class.java)
            val adapter: BluetoothAdapter? = bm?.adapter
            if (adapter == null || !adapter.isEnabled) return@runCatching ""
            val hfpConnected = adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
            val a2dpConnected = adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
            if (!hfpConnected && !a2dpConnected) return@runCatching ""

            val bonded = adapter.bondedDevices.orEmpty()
            // Inspect reflection-free connected state when available (API 14+ BluetoothDevice.isConnected via reflection or first audio bonded)
            val active = bonded.firstOrNull { dev ->
                runCatching {
                    val m = BluetoothDevice::class.java.getMethod("isConnected")
                    (m.invoke(dev) as? Boolean) == true
                }.getOrDefault(false)
            } ?: bonded.firstOrNull()
            active?.name?.trim().orEmpty()
        }.getOrDefault("")
    }

    fun refreshStatus(context: Context): BluetoothAudioStatus {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val outDevices = runCatching { am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: emptyArray()
        val inDevices = runCatching { am?.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull() ?: emptyArray()

        val outTypes = outDevices.map { it.type }
        val inTypes = inDevices.map { it.type }
        val bestType = pickPreferredAudioOutputType(outTypes)
        val hasBtMic = inTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it == 26 || it == AudioDeviceInfo.TYPE_WIRED_HEADSET || it == 22 } ||
            outTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it == 26 }
        val connected = isBluetoothAudioType(bestType) || bestType == AudioDeviceInfo.TYPE_WIRED_HEADSET || bestType == 22
        val btName = if (connected) findConnectedBluetoothName(appCtx, outDevices) else ""
        val routingEnabled = runCatching { IshaSettingsManager.isBluetoothAudioRoutingEnabled(appCtx) }.getOrDefault(true)
        val defaultAssistant = isDefaultDigitalAssistant(appCtx)

        if (connected && !speakerOverride && routingEnabled) {
            preferredOutDevice = pickPreferredDeviceFromArray(outDevices, commOnly = false)
            preferredInDevice = pickPreferredDeviceFromArray(inDevices, commOnly = true)
        } else {
            preferredOutDevice = null
            preferredInDevice = null
        }

        val snapshot = BluetoothAudioStatus(
            connected = connected,
            routeActive = routeActive && connected && !speakerOverride,
            speakerOverride = speakerOverride,
            deviceName = btName,
            routeLabel = formatRouteLabel(connected, btName, bestType, routeActive, speakerOverride),
            hasBluetoothMic = hasBtMic,
            routeDeviceType = bestType,
            isDefaultAssistant = defaultAssistant,
            bluetoothRoutingEnabled = routingEnabled
        )
        _status.value = snapshot
        return snapshot
    }

    private fun pickPreferredDeviceFromArray(devices: Array<AudioDeviceInfo>, commOnly: Boolean): AudioDeviceInfo? {
        val priority = if (commOnly) {
            listOf(26, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 23, 22, AudioDeviceInfo.TYPE_WIRED_HEADSET)
        } else {
            listOf(26, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 23, 22, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        }
        for (targetType in priority) {
            val match = devices.firstOrNull { it.type == targetType }
            if (match != null) return match
        }
        return null
    }

    /**
     * Engages Bluetooth communication routing (BLE Headset / HFP SCO / Wired Headset) when connected.
     * Leaves the phone's default speaker/mic configuration untouched if no headset is connected.
     */
    fun acquireVoiceRoute(context: Context): Boolean {
        val appCtx = context.applicationContext
        init(appCtx)
        val snapshot = refreshStatus(appCtx)
        if (!snapshot.bluetoothRoutingEnabled || !snapshot.connected || speakerOverride) {
            return false
        }

        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val outDevices = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: emptyArray()
        val inDevices = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull() ?: emptyArray()

        val hasDuplexHeadset = outDevices.any {
            it.type == 26 || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == 22 || it.type == 23
        }
        if (!hasDuplexHeadset) {
            // A2DP speaker / output-only BT: route preferred output cleanly without forcing SCO mic teardown
            preferredOutDevice = outDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            preferredInDevice = null
            routeActive = false
            refreshStatus(appCtx)
            return false
        }

        return try {
            requestVoiceAudioFocus(am)
            am.mode = AudioManager.MODE_IN_COMMUNICATION

            var routed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val availableComm = runCatching { am.availableCommunicationDevices }.getOrNull().orEmpty()
                val chosenComm = pickPreferredDeviceFromArray(availableComm.toTypedArray(), commOnly = true)
                if (chosenComm != null) {
                    routed = runCatching { am.setCommunicationDevice(chosenComm) }.getOrDefault(false)
                    Log.i(TAG, "API31+ setCommunicationDevice(${chosenComm.productName}, type=${chosenComm.type}) -> $routed")
                }
            }

            if (!routed) {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall || outDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }) {
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    routed = true
                    Log.i(TAG, "Legacy startBluetoothSco() started for Bluetooth headset")
                }
            }

            preferredOutDevice = pickPreferredDeviceFromArray(outDevices, commOnly = true) ?: preferredOutDevice
            preferredInDevice = pickPreferredDeviceFromArray(inDevices, commOnly = true) ?: preferredInDevice
            routeActive = routed
            refreshStatus(appCtx)
            routed
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire Bluetooth voice route: ${e.message}")
            routeActive = false
            refreshStatus(appCtx)
            false
        }
    }

    /**
     * Waits briefly for Bluetooth HFP SCO / LE Audio communication routing to settle before
     * opening AudioRecord so opening syllables are never clipped or captured via the wrong mic.
     */
    suspend fun awaitVoiceRouteReady(context: Context, maxWaitMs: Long = 550L): Boolean {
        val appCtx = context.applicationContext
        if (!shouldUseCommunicationPlayback()) return false
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val inReady = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commType = runCatching { am.communicationDevice?.type }.getOrNull()
                commType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    commType == 26 ||
                    commType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    commType == 22 ||
                    scoAudioState == AudioManager.SCO_AUDIO_STATE_CONNECTED
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn || scoAudioState == AudioManager.SCO_AUDIO_STATE_CONNECTED
            }
            refreshStatus(appCtx)
            if (inReady && preferredInDevice != null) {
                return true
            }
            kotlinx.coroutines.delay(50L)
        }
        refreshStatus(appCtx)
        return preferredInDevice != null
    }

    /**
     * Releases communication routing & Bluetooth SCO so stereo media apps regain crisp A2DP playback.
     */
    fun releaseVoiceRoute(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        speakerOverride = false
        val wasActive = routeActive
        routeActive = false
        preferredOutDevice = null
        preferredInDevice = null

        if (am != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            }
            @Suppress("DEPRECATION")
            runCatching {
                if (am.isBluetoothScoOn) am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
            runCatching { am.isSpeakerphoneOn = false }
            if (wasActive || am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                runCatching { am.mode = AudioManager.MODE_NORMAL }
            }
            abandonVoiceAudioFocus(am)
        }
        refreshStatus(appCtx)
        Log.i(TAG, "Bluetooth voice route released (wasActive=$wasActive)")
    }

    fun shouldUseCommunicationPlayback(): Boolean {
        val snap = _status.value
        return routeActive && !speakerOverride && snap.connected && snap.routeDeviceType != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
    }

    fun applyPreferredOutput(track: AudioTrack?) {
        if (track == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val dev = if (speakerOverride) null else preferredOutDevice
        runCatching { track.setPreferredDevice(dev) }
    }

    fun applyPreferredInput(record: AudioRecord?) {
        if (record == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val dev = if (speakerOverride) null else preferredInDevice
        runCatching { record.setPreferredDevice(dev) }
    }

    fun toggleSpeakerOverride(context: Context): BluetoothAudioStatus {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        speakerOverride = !speakerOverride
        if (speakerOverride) {
            if (am != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = runCatching { am.availableCommunicationDevices }.getOrNull()
                        ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        runCatching { am.setCommunicationDevice(speaker) }
                    } else {
                        runCatching { am.clearCommunicationDevice() }
                    }
                }
                @Suppress("DEPRECATION")
                runCatching {
                    am.isBluetoothScoOn = false
                    am.stopBluetoothSco()
                    am.isSpeakerphoneOn = true
                }
            }
            routeActive = false
            onRouteChangedCallback?.invoke(false)
        } else {
            @Suppress("DEPRECATION")
            runCatching { am?.isSpeakerphoneOn = false }
            val reAcquired = acquireVoiceRoute(appCtx)
            onRouteChangedCallback?.invoke(reAcquired)
        }
        return refreshStatus(appCtx)
    }

    fun playAssistantReadyCue(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am?.ringerMode == AudioManager.RINGER_MODE_SILENT && !status.value.connected) return
            val stream = if (routeActive && !speakerOverride) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_NOTIFICATION
            val toneGen = ToneGenerator(stream, 85)
            toneGen.startTone(ToneGenerator.TONE_PROP_PROMPT, 150)
            mainHandler.postDelayed({ runCatching { toneGen.release() } }, 320L)
        } catch (_: Exception) {}
    }

    private fun requestVoiceAudioFocus(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (voiceFocusRequest == null) {
                voiceFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { }
                    .build()
            }
            voiceFocusRequest?.let { req -> runCatching { am.requestAudioFocus(req) } }
        }
    }

    private fun abandonVoiceAudioFocus(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            voiceFocusRequest?.let { req -> runCatching { am.abandonAudioFocusRequest(req) } }
        }
    }

    private fun registerAudioCallbacks(appCtx: Context) {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (deviceCallback == null) {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    val prevConnected = _status.value.connected
                    val updated = refreshStatus(appCtx)
                    if (!prevConnected && updated.connected && onRouteChangedCallback != null && !speakerOverride) {
                        val acquired = acquireVoiceRoute(appCtx)
                        onRouteChangedCallback?.invoke(acquired)
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    val prevRoute = routeActive
                    val updated = refreshStatus(appCtx)
                    if (prevRoute && !updated.connected) {
                        releaseVoiceRoute(appCtx)
                        onRouteChangedCallback?.invoke(false)
                    }
                }
            }
            deviceCallback = cb
            runCatching { am.registerAudioDeviceCallback(cb, mainHandler) }
        }

        if (!btReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
                addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) {
                        val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                        scoAudioState = state
                        refreshStatus(appCtx)
                        if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED && routeActive && !speakerOverride) {
                            onRouteChangedCallback?.invoke(true)
                        }
                    } else {
                        refreshStatus(appCtx)
                    }
                }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appCtx.registerReceiver(receiver, filter)
                }
                btReceiverRegistered = true
            }
        }
    }

    /**
     * Tool dispatcher for `manage_bluetooth_assistant` to keep IshaToolRegistry compact.
     */
    fun executeAssistantTool(context: Context, args: JsonObject, result: JsonObject) {
        val action = (args.get("action")?.asString ?: "status").trim().lowercase()
        val appCtx = context.applicationContext
        init(appCtx)
        when (action) {
            "set_default_assistant", "enable_assistant", "default_assistant" -> {
                val alreadyDefault = isDefaultDigitalAssistant(appCtx)
                if (alreadyDefault) {
                    result.addProperty("status", "success")
                    result.addProperty("is_default_assistant", true)
                    result.addProperty("message", "ISHA pehle se phone ki Default Digital Assistant set hai Boss — Bluetooth earbuds button se direct activate hogi! 🎧")
                } else {
                    val opened = launchDefaultAssistantSettings(context)
                    result.addProperty("status", if (opened) "success" else "error")
                    result.addProperty("is_default_assistant", false)
                    result.addProperty("settings_opened", opened)
                    result.addProperty(
                        "message",
                        if (opened) "Default Digital Assistant chooser open kar diya hai Boss — 'ISHA' select kar dein taaki Bluetooth headset button se direct ISHA khule! 🎧"
                        else "Default Digital Assistant setting open nahi ho paayi Boss."
                    )
                }
            }
            "route_audio", "connect_audio", "enable_routing" -> {
                IshaSettingsManager.setBluetoothAudioRoutingEnabled(appCtx, true)
                val snap = refreshStatus(appCtx)
                val routed = if (snap.connected) acquireVoiceRoute(appCtx) else false
                result.addProperty("status", "success")
                result.addProperty("bluetooth_connected", snap.connected)
                result.addProperty("route_active", routed)
                result.addProperty("device_name", snap.deviceName)
                result.addProperty(
                    "message",
                    when {
                        routed -> "Bluetooth device '${snap.deviceName}' par ISHA voice & mic route active kar diya hai Boss! 🎧"
                        snap.connected -> "Bluetooth device '${snap.deviceName}' connected hai — Voice Mode start hote hi audio route ho jayega Boss! 🎧"
                        else -> "Bluetooth audio auto-routing ON hai Boss, par abhi koi Bluetooth headset connected nahi hai."
                    }
                )
            }
            "release_audio", "speaker" -> {
                releaseVoiceRoute(appCtx)
                result.addProperty("status", "success")
                result.addProperty("route_active", false)
                result.addProperty("message", "Audio phone speaker/mic par shift kar diya hai Boss.")
            }
            "open_bluetooth_settings", "bluetooth_settings" -> {
                val opened = runCatching {
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    true
                }.getOrDefault(false)
                result.addProperty("status", if (opened) "success" else "error")
                result.addProperty("settings_opened", opened)
                result.addProperty("message", if (opened) "Bluetooth Settings open kar di hain Boss." else "Bluetooth Settings open nahi ho paayi Boss.")
            }
            else -> {
                val snap = refreshStatus(appCtx)
                result.addProperty("status", "success")
                result.addProperty("bluetooth_connected", snap.connected)
                result.addProperty("route_active", snap.routeActive)
                result.addProperty("device_name", snap.deviceName)
                result.addProperty("route_label", snap.routeLabel)
                result.addProperty("is_default_assistant", snap.isDefaultAssistant)
                result.addProperty("bluetooth_routing_enabled", snap.bluetoothRoutingEnabled)
                val btPart = if (snap.connected) "Bluetooth headset '${snap.deviceName}' connected hai (${snap.routeLabel})." else "Abhi koi Bluetooth headset connected nahi hai."
                val assistPart = if (snap.isDefaultAssistant) "ISHA Default Digital Assistant set hai." else "ISHA abhi Default Digital Assistant set nahi hai — Set Default Assistant bol kar enable kar sakte hain."
                result.addProperty("message", "$btPart $assistPart Boss! 🎧")
            }
        }
    }
}
