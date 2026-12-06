package com.aura.assistant.audio

import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.aura.assistant.IshaDynamicIsland
import com.aura.assistant.MainActivity
import com.aura.assistant.WakeWordService

/**
 * Handles hardware Bluetooth headset activation triggers:
 * 1. Bluetooth HFP AT+BVRA (Voice Recognition Activation) button presses from earbuds/neckbands/car stereos.
 * 2. MediaSession hook ONLY while ISHA Voice Mode is actively open, so a single tap on earbuds cleanly
 *    ends or interrupts ISHA without ever stealing Play/Pause from Spotify or YouTube during normal playback.
 */
class IshaBluetoothTriggerReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "IshaBluetoothTrigger"
        private const val DEBOUNCE_MS = 1_500L
        @Volatile private var lastTriggerAtMs = 0L

        internal fun parseBvraActivation(cmd: String?, args: Array<*>?): Boolean? {
            if (cmd == null) return null
            val norm = cmd.trim().uppercase()
            if (!norm.contains("BVRA")) return null
            val firstArg = args?.firstOrNull()
            return when (firstArg) {
                is Number -> firstArg.toInt() != 0
                is String -> firstArg.trim() == "1" || firstArg.equals("true", ignoreCase = true)
                else -> true
            }
        }

        fun launchIshaVoiceFromBluetooth(context: Context, reason: String = "bluetooth_headset") {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTriggerAtMs < DEBOUNCE_MS) return
            lastTriggerAtMs = now

            val appCtx = context.applicationContext
            Log.i(TAG, "Launching ISHA Voice Mode from Bluetooth trigger ($reason)")
            runCatching { IshaBluetoothAudioRouter.acquireVoiceRoute(appCtx) }
            runCatching { IshaBluetoothAudioRouter.playAssistantReadyCue(appCtx) }
            runCatching { IshaDynamicIsland.show(appCtx, "voice_mode") }

            val act = MainActivity.instance
            if (act != null) {
                act.startVoiceModeDirectly()
            }
            val voiceIntent = Intent(appCtx, MainActivity::class.java).apply {
                action = "com.aura.assistant.WAKE_ACTIVATE"
                putExtra("open_voice_mode", true)
                putExtra(WakeWordService.EXTRA_REASON, reason)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            runCatching { appCtx.startActivity(voiceIntent) }
        }
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return

        when (action) {
            BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT -> {
                val cmd = intent.getStringExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD)
                @Suppress("DEPRECATION")
                val args = intent.extras?.get(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS) as? Array<*>
                val activate = parseBvraActivation(cmd, args)
                Log.i(TAG, "Bluetooth HFP vendor event: cmd=$cmd activate=$activate")
                if (activate == true) {
                    launchIshaVoiceFromBluetooth(ctx, "bluetooth_bvra")
                } else if (activate == false) {
                    Handler(Looper.getMainLooper()).post {
                        MainActivity.instance?.viewModel?.stopVoiceMode()
                    }
                }
            }
            Intent.ACTION_VOICE_COMMAND -> {
                launchIshaVoiceFromBluetooth(ctx, "bluetooth_voice_command")
            }
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
            AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                IshaBluetoothAudioRouter.refreshStatus(ctx)
            }
        }
    }
}

/**
 * Active-only MediaSession hook attached exclusively while ISHA Live Voice Mode is running.
 * Allows pressing the physical Bluetooth earbud call/play/voice button to stop voice mode hands-free.
 */
object IshaBluetoothMediaSession {
    private const val TAG = "IshaBtMediaSession"
    private var session: MediaSession? = null
    private var stopCallback: (() -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun setVoiceSessionActive(context: Context, active: Boolean, onEndVoiceRequested: (() -> Unit)? = null) {
        if (!active) {
            stopCallback = null
            runCatching {
                session?.isActive = false
                session?.release()
            }
            session = null
            return
        }

        stopCallback = onEndVoiceRequested
        if (session == null) {
            val appCtx = context.applicationContext
            session = runCatching {
                MediaSession(appCtx, "ISHA_Voice_Session").apply {
                    @Suppress("DEPRECATION")
                    setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(
                                PlaybackState.ACTION_PLAY_PAUSE or
                                    PlaybackState.ACTION_STOP or
                                    PlaybackState.ACTION_PAUSE
                            )
                            .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                            .build()
                    )
                    setCallback(object : MediaSession.Callback() {
                        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                            @Suppress("DEPRECATION")
                            val ke = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                            if (ke?.action == KeyEvent.ACTION_DOWN) {
                                val code = ke.keyCode
                                Log.i(TAG, "Bluetooth headset button key during Voice Mode: $code")
                                if (code == KeyEvent.KEYCODE_HEADSETHOOK ||
                                    code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                                    code == KeyEvent.KEYCODE_MEDIA_STOP ||
                                    code == KeyEvent.KEYCODE_MEDIA_PAUSE
                                ) {
                                    mainHandler.post { stopCallback?.invoke() }
                                    return true
                                }
                            }
                            return super.onMediaButtonEvent(mediaButtonIntent)
                        }

                        override fun onStop() {
                            mainHandler.post { stopCallback?.invoke() }
                        }

                        override fun onPause() {
                            mainHandler.post { stopCallback?.invoke() }
                        }
                    }, mainHandler)
                    isActive = true
                }
            }.getOrNull()
        } else {
            runCatching { session?.isActive = true }
        }
    }
}
