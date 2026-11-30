package com.aura.assistant.ai

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.MainActivity
import com.google.gson.JsonObject
import kotlinx.coroutines.delay

/**
 * Modular, 100% non-blocking (coroutine suspend) helper routines for device wake/unlock,
 * foreground restoration, browser screen extraction, and WhatsApp Meta AI polling.
 * Keeps [IshaToolRegistry] cleanly scoped under JVM method-size limits without Thread.sleep blocking.
 */
internal object IshaDeviceAutomationHelper {

    private const val TAG = "IshaDeviceAutomation"

    suspend fun wakeAndUnlockIfNeeded(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val isScreenOn = pm?.isInteractive ?: true
            val isLocked = km?.isKeyguardLocked ?: false

            if (!isScreenOn || isLocked) {
                @Suppress("DEPRECATION")
                val wl = pm?.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "isha:auto_wake_unlock"
                )
                try {
                    wl?.acquire(10_000L)
                } catch (_: Exception) {}

                if (isLocked && km?.isDeviceSecure == false) {
                    val a11y = IshaAccessibilityService.instance
                    a11y?.performUnlockSwipe()
                    delay(400L)
                    }
            }
        } catch (e: Exception) {
            Log.w(TAG, "wakeAndUnlockIfNeeded error: ${e.message}")
        }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun executeLocalUnlock(context: Context, pinArg: String?, patternArg: String?, result: JsonObject) {
        wakeAndUnlockIfNeeded(context)
        result.addProperty("status", "pending")
        result.addProperty("message", "Use Android’s unlock screen on this phone.")
    }

    suspend fun readBrowserScreenAndReturn(context: Context, delayMs: Long = 3000L): String {
        return try {
            val a11y = IshaAccessibilityService.instance
            var meaningful = ""
            val startTime = System.currentTimeMillis()

            while (System.currentTimeMillis() - startTime < delayMs) {
                delay(700L)
                val rawScreen = a11y?.getScreenTextHierarchy() ?: ""
                val lines = rawScreen
                    .lines()
                    .map { it.replace(Regex("^[🔘📄]\\s*"), "").trim() }
                    .filter { line ->
                        line.length > 15 &&
                            !line.contains("DuckDuckGo", ignoreCase = true) &&
                            !line.equals("Search or type URL", ignoreCase = true) &&
                            !line.equals("Search or type web address", ignoreCase = true) &&
                            !line.contains("Tab switcher", ignoreCase = true) &&
                            !line.contains("New tab", ignoreCase = true) &&
                            !line.contains("More options", ignoreCase = true) &&
                            !line.contains("Screen is empty", ignoreCase = true)
                    }
                if (lines.isNotEmpty()) {
                    meaningful = lines.take(8).joinToString(" | ").take(650).trim()
                    break
                }
            }

            returnToIshaForeground(context)
            meaningful
        } catch (e: Exception) {
            Log.w(TAG, "readBrowserScreenAndReturn error: ${e.message}")
            ""
        }
    }

    fun returnToIshaForeground(context: Context) {
        try {
            val act = MainActivity.instance
            val targetCtx = act ?: context
            val returnIntent = targetCtx.packageManager
                .getLaunchIntentForPackage(targetCtx.packageName)
                ?.apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            if (returnIntent != null) {
                targetCtx.startActivity(returnIntent)
                Log.i(TAG, "returnToIshaForeground: brought MainActivity to front via launchIntent")
            }
        } catch (e: Exception) {
            Log.w(TAG, "returnToIshaForeground error: ${e.message}")
        }
    }

    suspend fun readWhatsappMetaAiAndReturn(context: Context, query: String): String? {
        return try {
            val a11y = IshaAccessibilityService.instance ?: return null
            var reply: String? = null
            val startTime = System.currentTimeMillis()

            // Initial wait for WhatsApp input typing and send click
            delay(1500L)

            // Suspend poll for Meta AI's reply up to 6.0s
            while (System.currentTimeMillis() - startTime < 6000L) {
                delay(600L)
                val candidate = a11y.extractLatestWhatsappIncomingMessage(query)
                if (!candidate.isNullOrBlank()) {
                    reply = candidate
                    break
                }
            }

            returnToIshaForeground(context)
            reply
        } catch (e: Exception) {
            Log.w(TAG, "readWhatsappMetaAiAndReturn error: ${e.message}")
            returnToIshaForeground(context)
            null
        }
    }
}

