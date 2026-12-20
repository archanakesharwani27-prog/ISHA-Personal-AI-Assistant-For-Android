package com.aura.assistant.ui.components

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Centralized Persistent Settings Manager for ISHA Assistant.
 * All settings are stored in SharedPreferences and exposed as reactive StateFlows.
 */
object IshaSettingsManager {

    private const val PREFS_NAME = "isha_app_settings"

    private const val KEY_WAKE_WORD = "wake_word_enabled"
    private const val KEY_SHAKE = "shake_enabled"
    private const val KEY_VOICE_NAME = "voice_name"
    private const val KEY_LANGUAGE = "selected_language"
    private const val KEY_TEXT_SIZE = "text_size"
    private const val KEY_SOUND_ENABLED = "sound_enabled"
    private const val KEY_MESSAGE_SPEAK = "message_speak_enabled"
    private const val KEY_CALL_ANNOUNCEMENT = "call_announcement_enabled"
    private const val KEY_FLOATING_CALLER_HUD = "floating_caller_hud_enabled"
    private const val KEY_AUTO_DECLINE_SPAM = "auto_decline_spam_enabled"
    private const val KEY_COMMUNITY_CALLER_ID = "community_caller_id_enabled"
    private const val KEY_BLUETOOTH_AUDIO_ROUTING = "bluetooth_audio_routing_enabled"
    private const val KEY_EFFORT_MODE = "response_effort_mode"

    private var prefs: SharedPreferences? = null

    val voiceList = listOf("Aoede", "Puck", "Charon", "Fenrir", "Kore")
    val languageList = listOf("Auto-detect", "English", "Hindi", "Hinglish")
    val textSizeList = listOf("Small", "Default", "Large")

    private val _settingsState = MutableStateFlow(IshaSettingsState())
    val settingsState: StateFlow<IshaSettingsState> = _settingsState.asStateFlow()

    fun init(context: Context) {
        if (prefs == null) {
            val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p

            val wake = p.getBoolean(KEY_WAKE_WORD, true)
            val shake = p.getBoolean(KEY_SHAKE, true)
            val voice = p.getString(KEY_VOICE_NAME, "Aoede") ?: "Aoede"
            val lang = p.getString(KEY_LANGUAGE, "Auto-detect") ?: "Auto-detect"
            val textSz = p.getString(KEY_TEXT_SIZE, "Default") ?: "Default"
            val sound = p.getBoolean(KEY_SOUND_ENABLED, true)
            val msgSpeak = false
            val callAnnounce = p.getBoolean(KEY_CALL_ANNOUNCEMENT, true)
            val btRouting = p.getBoolean(KEY_BLUETOOTH_AUDIO_ROUTING, true)
            val effortId = p.getString(KEY_EFFORT_MODE, com.aura.assistant.brain.EffortMode.BALANCED.id)

            _settingsState.value = IshaSettingsState(
                isWakeWordEnabled = wake,
                isShakeEnabled = shake,
                selectedVoice = voice,
                selectedLanguage = lang,
                textSize = textSz,
                isSoundEnabled = sound,
                isMessageSpeakEnabled = false,
                isCallAnnouncementEnabled = callAnnounce,
                isBluetoothAudioRoutingEnabled = btRouting,
                effortMode = com.aura.assistant.brain.EffortMode.fromId(effortId)
            )
        }
    }

    private fun getPrefs(context: Context): SharedPreferences {
        init(context)
        return prefs ?: context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun setWakeWord(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_WAKE_WORD, enabled).apply()
        _settingsState.value = _settingsState.value.copy(isWakeWordEnabled = enabled)
    }

    fun setShake(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SHAKE, enabled).apply()
        _settingsState.value = _settingsState.value.copy(isShakeEnabled = enabled)
    }

    fun setVoice(context: Context, voice: String) {
        if (voice in voiceList) {
            getPrefs(context).edit().putString(KEY_VOICE_NAME, voice).apply()
            _settingsState.value = _settingsState.value.copy(selectedVoice = voice)
        }
    }

    fun setLanguage(context: Context, language: String) {
        if (language in languageList) {
            getPrefs(context).edit().putString(KEY_LANGUAGE, language).apply()
            _settingsState.value = _settingsState.value.copy(selectedLanguage = language)
        }
    }

    fun setTextSize(context: Context, size: String) {
        if (size in textSizeList) {
            getPrefs(context).edit().putString(KEY_TEXT_SIZE, size).apply()
            _settingsState.value = _settingsState.value.copy(textSize = size)
        }
    }

    fun setSoundEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SOUND_ENABLED, enabled).apply()
        _settingsState.value = _settingsState.value.copy(isSoundEnabled = enabled)
    }

    fun setMessageSpeak(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_MESSAGE_SPEAK, enabled).apply()
        _settingsState.value = _settingsState.value.copy(isMessageSpeakEnabled = enabled)
    }

    fun setCallAnnouncement(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_CALL_ANNOUNCEMENT, enabled).apply()
        _settingsState.value = _settingsState.value.copy(isCallAnnouncementEnabled = enabled)
    }

    fun isCallAnnouncementEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_CALL_ANNOUNCEMENT, true)
    }

    fun isFloatingCallerHudEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_FLOATING_CALLER_HUD, false)
    }

    fun setFloatingCallerHudEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_FLOATING_CALLER_HUD, enabled).apply()
    }

    fun isAutoDeclineSpamEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_AUTO_DECLINE_SPAM, false)
    }

    fun setAutoDeclineSpamEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_DECLINE_SPAM, enabled).apply()
    }

    fun isCommunityCallerIdEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_COMMUNITY_CALLER_ID, true)
    }

    fun setCommunityCallerIdEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_COMMUNITY_CALLER_ID, enabled).apply()
    }

    fun isBluetoothAudioRoutingEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_BLUETOOTH_AUDIO_ROUTING, true)
    }

    fun setBluetoothAudioRoutingEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_BLUETOOTH_AUDIO_ROUTING, enabled).apply()
        _settingsState.value = _settingsState.value.copy(isBluetoothAudioRoutingEnabled = enabled)
    }

    fun getEffortMode(context: Context): com.aura.assistant.brain.EffortMode {
        val raw = getPrefs(context).getString(KEY_EFFORT_MODE, null)
        return com.aura.assistant.brain.EffortMode.fromId(raw)
    }

    fun setEffortMode(context: Context, mode: com.aura.assistant.brain.EffortMode) {
        getPrefs(context).edit().putString(KEY_EFFORT_MODE, mode.id).apply()
        _settingsState.value = _settingsState.value.copy(effortMode = mode)
    }

    fun cycleEffortMode(context: Context): com.aura.assistant.brain.EffortMode {
        val next = com.aura.assistant.brain.EffortMode.next(getEffortMode(context))
        setEffortMode(context, next)
        return next
    }

    fun getSavedVoice(context: Context): String {
        return getPrefs(context).getString(KEY_VOICE_NAME, "Aoede") ?: "Aoede"
    }

    fun getSavedLanguage(context: Context): String {
        return getPrefs(context).getString(KEY_LANGUAGE, "Auto-detect") ?: "Auto-detect"
    }

    fun getSavedTextSize(context: Context): String {
        return getPrefs(context).getString(KEY_TEXT_SIZE, "Default") ?: "Default"
    }

    fun getTruecallerToken(context: Context): String {
        return com.aura.assistant.config.ApiKeyManager.getTruecallerToken(context)
    }

    fun setTruecallerToken(context: Context, token: String) {
        com.aura.assistant.config.ApiKeyManager.saveTruecallerToken(context, token)
    }
}
