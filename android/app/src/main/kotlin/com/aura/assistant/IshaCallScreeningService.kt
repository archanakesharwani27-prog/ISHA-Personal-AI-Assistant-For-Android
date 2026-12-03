package com.aura.assistant

import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import androidx.annotation.RequiresApi
import com.aura.assistant.ai.IshaCallerLookupEngine
import com.aura.assistant.ai.IshaCallerVault
import com.aura.assistant.ui.components.IshaSettingsManager

/**
 * High-priority Pre-Ringing Call Screening Service (Android 10+).
 *
 * Intercepts incoming cellular calls at the telecom layer BEFORE the default dialer
 * plays the ringtone or displays the full incoming call UI:
 * - Reads carrier CNAP (`callerDisplayName`) when provided by Jio/Airtel/Vi networks.
 * - Starts pre-ringing Caller Identification & Truecaller-style Floating HUD immediately.
 * - Enforces opt-in Spam Auto-Decline only when explicitly enabled in Settings.
 */
@RequiresApi(Build.VERSION_CODES.Q)
open class IshaCallScreeningService : CallScreeningService() {

    companion object {
        const val ACTION_PRE_CALL_SCREENED = "com.aura.PRE_CALL_SCREENED"
        const val EXTRA_NUMBER = "number"
        const val EXTRA_CALLER_NAME = "callerName"
    }

    override fun onScreenCall(callDetails: Call.Details) {
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) return
        val number = callDetails.handle?.schemeSpecificPart.orEmpty()
        val normalized = IshaCallerLookupEngine.normalize(number)
        val cnapName = callDetails.callerDisplayName
            ?.toString()
            ?.trim()
            ?.takeIf(IshaCallerVault::isValidCallerName)
            .orEmpty()

        if (cnapName.isNotEmpty() && !normalized.isNullOrBlank()) {
            IshaCallerVault.recordPassiveClue(applicationContext, normalized, cnapName, "Telecom CNAP")
        }

        val cachedSpam = normalized?.let { IshaCallerVault.get(applicationContext, it)?.spamReported == true } == true
        val shouldAutoBlock = cachedSpam && IshaSettingsManager.isAutoDeclineSpamEnabled(applicationContext)

        val response = CallResponse.Builder()
            .setDisallowCall(shouldAutoBlock)
            .setRejectCall(shouldAutoBlock)
            .setSilenceCall(false)
            .build()
        respondToCall(callDetails, response)

        if (!shouldAutoBlock) {
            IshaCallAnnouncerManager.onCallRinging(applicationContext, cnapName, number)
        }
    }
}

/** Backward compatibility subclass for AuraCallScreeningService */
@RequiresApi(Build.VERSION_CODES.Q)
class AuraCallScreeningService : IshaCallScreeningService()
