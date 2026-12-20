package com.aura.assistant

import android.app.Application
import android.util.Log
import com.aura.assistant.auth.IshaAuthManager
import com.aura.assistant.compat.DeviceCompatibilityHelper
import com.aura.assistant.sync.IshaCrossDeviceBridge
import com.aura.assistant.sync.IshaDeviceRegistry

/**
 * Global Application class for ISHA.
 * Initializes shared services when Android starts this process.
 */
class IshaApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        Log.i("IshaApplication", "Initializing ISHA Core Systems...")
        try {
            // 1. Pre-warm Call Announcer & TTS engine (Truecaller style zero-latency announcement)
            IshaCallAnnouncerManager.init(this)

            // 2. Multi-device ecosystem sync & remote bridge
            IshaAuthManager.init(this)
            IshaDeviceRegistry.init(this)
            IshaCrossDeviceBridge.init(this)
            com.aura.assistant.proactive.IshaDotEngine.init(this)

            // Battery exemption is an explicit Settings action. Do not reopen Android's
            // permission prompt on every process start after the user declines it.
            Log.i("IshaApplication", "OEM compat initialized (${DeviceCompatibilityHelper.manufacturer}/${DeviceCompatibilityHelper.model})")
        } catch (e: Exception) {
            Log.e("IshaApplication", "Error during IshaApplication initialization", e)
        }
    }
}
