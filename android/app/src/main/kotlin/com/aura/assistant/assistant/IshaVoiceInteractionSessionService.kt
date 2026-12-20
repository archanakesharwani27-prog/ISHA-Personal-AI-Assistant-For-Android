package com.aura.assistant.assistant

import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.text.InputType
import android.util.Log
import com.aura.assistant.MainActivity
import com.aura.assistant.WakeWordService
import com.aura.assistant.ai.IshaVoiceContextBridge
import com.aura.assistant.audio.IshaBluetoothAudioRouter
import java.io.ByteArrayOutputStream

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
        private const val ASSIST_CAPTURE_WAIT_MS = 180L
        private const val MAX_ASSIST_NODES = 120
        private const val MAX_ASSIST_CHARS = 1500
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var launchDispatched = false
    private var assistTextArrived = false
    private var screenshotArrived = false
    private val launchTimeoutRunnable = Runnable { dispatchAssistantUi() }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        launchDispatched = false
        assistTextArrived = false
        screenshotArrived = false
        Log.i(TAG, "Digital Assistant session triggered (showFlags=$showFlags) — capturing Assist Screen Context + routing Bluetooth")

        runCatching { IshaBluetoothAudioRouter.acquireVoiceRoute(context.applicationContext) }
        runCatching { IshaBluetoothAudioRouter.playAssistantReadyCue(context.applicationContext) }

        val expectsAssist = (showFlags and SHOW_WITH_ASSIST) != 0 || (showFlags and SHOW_WITH_SCREENSHOT) != 0
        if (expectsAssist) {
            mainHandler.removeCallbacks(launchTimeoutRunnable)
            mainHandler.postDelayed(launchTimeoutRunnable, ASSIST_CAPTURE_WAIT_MS)
        } else {
            dispatchAssistantUi()
        }
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        try {
            val structure = state.assistStructure
            if (structure != null) {
                val pkg = structure.activityComponent?.packageName
                val extracted = extractAssistStructureText(structure)
                if (extracted.isNotBlank() || !pkg.isNullOrBlank()) {
                    IshaVoiceContextBridge.setPendingAssistContext(pkg, extracted)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "onHandleAssist extraction failed: ${e.message}")
        } finally {
            assistTextArrived = true
            maybeLaunchEarly()
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        try {
            if (screenshot != null && !screenshot.isRecycled && screenshot.width > 0 && screenshot.height > 0) {
                val jpeg = encodeCompactJpeg(screenshot)
                if (jpeg != null && jpeg.isNotEmpty()) {
                    IshaVoiceContextBridge.setPendingAssistScreenshot(jpeg)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "onHandleScreenshot encoding failed: ${e.message}")
        } finally {
            screenshotArrived = true
            maybeLaunchEarly()
        }
    }

    override fun onHide() {
        mainHandler.removeCallbacks(launchTimeoutRunnable)
        super.onHide()
    }

    private fun maybeLaunchEarly() {
        if (assistTextArrived && screenshotArrived) {
            mainHandler.removeCallbacks(launchTimeoutRunnable)
            dispatchAssistantUi()
        }
    }

    private fun dispatchAssistantUi() {
        if (launchDispatched) return
        launchDispatched = true
        mainHandler.removeCallbacks(launchTimeoutRunnable)

        val act = MainActivity.instance
        if (act != null) {
            act.startVoiceModeDirectly()
        }

        val hasAssistSnapshot = IshaVoiceContextBridge.peekPendingAssistSnapshot(consume = false) != null
        val launchIntent = Intent(context.applicationContext, MainActivity::class.java).apply {
            action = "com.aura.assistant.WAKE_ACTIVATE"
            putExtra("open_voice_mode", true)
            putExtra("has_assist_context", hasAssistSnapshot)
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

        runCatching { finish() }
    }

    private fun extractAssistStructureText(structure: AssistStructure): String {
        val sb = StringBuilder()
        var visited = 0

        fun isPasswordInputType(inputType: Int): Boolean {
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val cls = inputType and InputType.TYPE_MASK_CLASS
            return (cls == InputType.TYPE_CLASS_TEXT && (
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                )) || (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        }

        fun walk(node: AssistStructure.ViewNode?) {
            if (node == null || visited >= MAX_ASSIST_NODES || sb.length >= MAX_ASSIST_CHARS) return
            visited++
            if (isPasswordInputType(node.inputType)) return

            val textVal = node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }
                ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }
            if (!textVal.isNullOrBlank() && textVal.length <= 280) {
                if (sb.isNotEmpty()) sb.append(" | ")
                sb.append(textVal)
            }
            for (i in 0 until node.childCount) {
                if (visited >= MAX_ASSIST_NODES || sb.length >= MAX_ASSIST_CHARS) break
                walk(node.getChildAt(i))
            }
        }

        val pkg = structure.activityComponent?.packageName
        if (!pkg.isNullOrBlank()) {
            sb.append("App: ").append(pkg).append('\n')
        }
        for (w in 0 until structure.windowNodeCount) {
            val win = structure.getWindowNodeAt(w)
            val title = win.title?.toString()?.trim()
            if (!title.isNullOrBlank()) {
                sb.append("Window: ").append(title).append('\n')
            }
            walk(win.rootViewNode)
        }
        return sb.toString().take(MAX_ASSIST_CHARS).trim()
    }

    private fun encodeCompactJpeg(bitmap: Bitmap): ByteArray? {
        val maxDim = 640
        val w = bitmap.width
        val h = bitmap.height
        val scale = if (w > maxDim || h > maxDim) {
            maxDim.toFloat() / maxOf(w, h).toFloat()
        } else 1f
        val target = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, (w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), true)
        } else {
            bitmap
        }
        return try {
            ByteArrayOutputStream().use { out ->
                target.compress(Bitmap.CompressFormat.JPEG, 65, out)
                out.toByteArray()
            }
        } finally {
            if (target !== bitmap && !target.isRecycled) {
                target.recycle()
            }
        }
    }
}
