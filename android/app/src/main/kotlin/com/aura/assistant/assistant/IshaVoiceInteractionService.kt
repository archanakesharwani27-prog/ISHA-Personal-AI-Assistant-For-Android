package com.aura.assistant.assistant

import android.content.Intent
import android.service.voice.VoiceInteractionService
import android.util.Log
import com.aura.assistant.IshaCallAnnouncerManager
import com.aura.assistant.audio.IshaBluetoothAudioRouter

/**
 * Android system Digital Assistant service (equivalent to Google/Gemini Assistant registration).
 *
 * Exporting this service with BIND_VOICE_INTERACTION allows Android Settings
 * (Default apps -> Digital assistant app) and Bluetooth headsets/car kits to
 * invoke ISHA directly via long-press, voice assist button, or lockscreen assist.
 */
class IshaVoiceInteractionService : VoiceInteractionService() {

    companion object {
        private const val TAG = "IshaVoiceInteract"
    }

    override fun onReady() {
        super.onReady()
        Log.i(TAG, "IshaVoiceInteractionService ready as Digital Assistant")
        runCatching { IshaBluetoothAudioRouter.init(applicationContext) }
        runCatching { IshaCallAnnouncerManager.init(applicationContext) }
    }

    override fun onGetSupportedVoiceActions(voiceActions: MutableSet<String>): MutableSet<String> {
        val supported = mutableSetOf<String>()
        if (Intent.ACTION_ASSIST in voiceActions) supported.add(Intent.ACTION_ASSIST)
        if (Intent.ACTION_VOICE_COMMAND in voiceActions) supported.add(Intent.ACTION_VOICE_COMMAND)
        return supported
    }
}
