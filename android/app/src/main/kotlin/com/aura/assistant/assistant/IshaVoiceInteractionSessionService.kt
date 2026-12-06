package com.aura.assistant.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import com.aura.assistant.MainActivity
import com.aura.assistant.WakeWordService
import com.aura.assistant.audio.IshaBluetoothAudioRouter

/**
 * Hosts Android Digital Assistant sessions triggered from Bluetooth earbuds,
 * headphones, car steering wheels, power-button assist, or navigation bar swipe.
 */
class IshaVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return IshaVoiceInteractionSession(this)
    }
}

class IshaVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        private const val TAG = "IshaAssistSession"
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        Log.i(TAG, "Digital Assistant session triggered (showFlags=$showFlags) — routing Bluetooth audio & launching ISHA Live")

        // Immediately grab Bluetooth SCO/BLE headset mic & audio path if earbuds/headset are connected
        runCatching { IshaBluetoothAudioRouter.acquireVoiceRoute(context.applicationContext) }
        runCatching { IshaBluetoothAudioRouter.playAssistantReadyCue(context.applicationContext) }

        val act = MainActivity.instance
        if (act != null) {
            act.startVoiceModeDirectly()
        }

        val launchIntent = Intent(context.applicationContext, MainActivity::class.java).apply {
            action = "com.aura.assistant.WAKE_ACTIVATE"
            putExtra("open_voice_mode", true)
            putExtra(WakeWordService.EXTRA_REASON, "bluetooth_assist")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        try {
            startAssistantActivity(launchIntent)
        } catch (e: Exception) {
            Log.w(TAG, "startAssistantActivity failed (${e.message}), falling back to startActivity")
            runCatching { context.startActivity(launchIntent) }
        }

        // Dismiss the empty session overlay cleanly so ISHA Voice UI / Dynamic Island owns input cleanly
        runCatching { finish() }
    }
}
