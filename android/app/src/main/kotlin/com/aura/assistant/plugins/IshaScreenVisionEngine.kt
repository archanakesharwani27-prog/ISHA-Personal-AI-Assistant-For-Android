package com.aura.assistant.plugins

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import android.util.Log
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.ai.GeminiChatService
import com.aura.assistant.config.IshaGatewayConfig
import com.aura.assistant.config.Secrets
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs

data class VisionScreenGuidance(
    val found: Boolean,
    val screenSummary: String,
    val targetLabel: String,
    val xNorm: Float?,
    val yNorm: Float?,
    val actionHint: String,
    val reason: String
)

/**
 * Layer-05 AI Vision & Screen Understanding engine.
 * Uses Android Accessibility screenshot capture (API 30+, no MediaProjection popup)
 * and Gemini multimodal vision with frozen CANDIDATE_MODELS fallback to inspect opaque
 * or custom UI screens (WebView, Flutter, canvas) and dispatch verified coordinate gestures.
 */
object IshaScreenVisionEngine {

    private const val TAG = "IshaScreenVision"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(11, TimeUnit.SECONDS)
        .build()

    /**
     * Pure parser for structured Gemini Vision JSON guidance.
     */
    fun parseVisionGuidance(rawText: String): VisionScreenGuidance? {
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) return null

        val unwrapped = trimmed
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = unwrapped.indexOf('{')
        val end = unwrapped.lastIndexOf('}')
        if (start < 0 || end <= start) return null

        return try {
            val obj = JsonParser.parseString(unwrapped.substring(start, end + 1)).asJsonObject
            val found = obj.get("found")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val summary = obj.get("screen_summary")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val target = obj.get("target_label")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val actionHint = obj.get("action_hint")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase().orEmpty()
            val reason = obj.get("reason")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val xRaw = (obj.get("x_norm") ?: obj.get("x"))?.takeIf { it.isJsonPrimitive }?.asFloat
            val yRaw = (obj.get("y_norm") ?: obj.get("y"))?.takeIf { it.isJsonPrimitive }?.asFloat

            val xNorm = normalizeAxis(xRaw)
            val yNorm = normalizeAxis(yRaw)

            VisionScreenGuidance(
                found = found && xNorm != null && yNorm != null,
                screenSummary = summary,
                targetLabel = target,
                xNorm = xNorm,
                yNorm = yNorm,
                actionHint = actionHint.ifBlank { if (found) "tap" else "read_only" },
                reason = reason
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeAxis(value: Float?): Float? {
        if (value == null || value.isNaN() || value.isInfinite()) return null
        val normalized = when {
            value in 0.0f..1.0f -> value
            value > 1.0f && value <= 100.0f -> value / 100.0f
            value > 100.0f && value <= 1000.0f -> value / 1000.0f
            else -> return null
        }
        return normalized.coerceIn(0.02f, 0.98f)
    }

    /**
     * Pure grid luminance comparison for verifying screen visual transitions even when
     * Accessibility hierarchy nodes do not expose text changes (canvas/WebView).
     */
    fun hasLuminanceGridChanged(beforeGrid: IntArray?, afterGrid: IntArray?): Boolean {
        if (beforeGrid == null || afterGrid == null || beforeGrid.isEmpty() || beforeGrid.size != afterGrid.size) {
            return false
        }
        var changedCells = 0
        var totalDelta = 0
        for (i in beforeGrid.indices) {
            val diff = abs(beforeGrid[i] - afterGrid[i])
            totalDelta += diff
            if (diff >= 12) changedCells++
        }
        val avgDelta = totalDelta.toFloat() / beforeGrid.size
        val changedRatio = changedCells.toFloat() / beforeGrid.size
        return avgDelta >= 4.5f || changedRatio >= 0.08f
    }

    private fun extractLuminanceGrid(jpegBytes: ByteArray?, gridSize: Int = 12): IntArray? {
        if (jpegBytes == null || jpegBytes.isEmpty()) return null
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null
            val scaled = Bitmap.createScaledBitmap(bmp, gridSize, gridSize, true)
            if (scaled != bmp) bmp.recycle()
            val out = IntArray(gridSize * gridSize)
            var idx = 0
            for (y in 0 until gridSize) {
                for (x in 0 until gridSize) {
                    val px = scaled.getPixel(x, y)
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    out[idx++] = (r * 30 + g * 59 + b * 11) / 100
                }
            }
            scaled.recycle()
            out
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun captureScreenJpeg(
        a11y: IshaAccessibilityService? = IshaAccessibilityService.instance,
        maxDim: Int = 640,
        quality: Int = 60
    ): ByteArray? {
        if (a11y == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine { cont ->
                a11y.takeOptimizedScreenCapture(maxDim = maxDim, quality = quality) { bytes ->
                    if (cont.isActive) cont.resume(bytes)
                }
            }
        }
    }

    suspend fun analyzeAndActWithVision(
        context: Context,
        goal: String,
        targetLabel: String = "",
        tapIfFound: Boolean = false,
        inputText: String = "",
        a11y: IshaAccessibilityService? = IshaAccessibilityService.instance
    ): JsonObject {
        val out = JsonObject()
        if (a11y == null) {
            out.addProperty("status", "permission_needed")
            out.addProperty("verified", false)
            out.addProperty("layer_used", ControlLayer.AI_VISION_SCREEN.shortLabel)
            out.addProperty("message", "AI Vision screen understanding ke liye ISHA Accessibility Service ON hona zaroori hai Boss.")
            return out
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            out.addProperty("status", "unsupported")
            out.addProperty("verified", false)
            out.addProperty("layer_used", ControlLayer.AI_VISION_SCREEN.shortLabel)
            out.addProperty("message", "Android 11+ (API 30) Accessibility screen capture is device par supported nahi hai.")
            return out
        }

        val beforeInspect = a11y.inspectScreenControls(expectedPackage = null)
        val beforePkg = beforeInspect?.first.orEmpty()
        val beforeCount = beforeInspect?.second?.size ?: 0
        val beforeSig = beforeInspect?.second?.take(20)
            ?.joinToString("|") { "${it.text}:${it.description}:${it.editable}:${it.enabled}" }
            .orEmpty()

        val jpegBytes = captureScreenJpeg(a11y)
        if (jpegBytes == null || jpegBytes.isEmpty()) {
            out.addProperty("status", "blocked")
            out.addProperty("verified", false)
            out.addProperty("layer_used", ControlLayer.AI_VISION_SCREEN.shortLabel)
            out.addProperty("message", "Screen capture blocked ya timeout ho gaya (protected window ya lockscreen ho sakti hai) Boss.")
            return out
        }

        val guidance = queryGeminiVisionForScreen(
            context = context,
            jpegBytes = jpegBytes,
            goal = goal,
            targetLabel = targetLabel,
            tapMode = tapIfFound || inputText.isNotBlank()
        )
        if (guidance == null) {
            out.addProperty("status", "error")
            out.addProperty("verified", false)
            out.addProperty("layer_used", ControlLayer.AI_VISION_SCREEN.shortLabel)
            out.addProperty("message", "AI Vision model se structured screen analysis response nahi mil paya Boss.")
            return out
        }

        out.addProperty("layer_used", ControlLayer.AI_VISION_SCREEN.shortLabel)
        out.addProperty("package_name", beforePkg)
        out.addProperty("controls_count", beforeCount)
        out.addProperty("vision_summary", guidance.screenSummary)
        out.addProperty("target_found", guidance.found)
        out.addProperty("target_label", guidance.targetLabel)
        guidance.xNorm?.let { out.addProperty("x_norm", it) }
        guidance.yNorm?.let { out.addProperty("y_norm", it) }

        val shouldAct = (tapIfFound || inputText.isNotBlank()) &&
            guidance.found && guidance.xNorm != null && guidance.yNorm != null

        if (!tapIfFound && inputText.isBlank()) {
            out.addProperty("status", "success")
            out.addProperty("verified", guidance.screenSummary.isNotBlank())
            out.addProperty(
                "message",
                guidance.screenSummary.ifBlank { "Screen vision scan complete ho gaya Boss." }
            )
            return out
        }

        if (!shouldAct) {
            out.addProperty("status", "not_found")
            out.addProperty("verified", false)
            val fallbackHint = guidance.reason.ifBlank { guidance.screenSummary }.ifBlank { "screen par match nahi mila" }
            out.addProperty(
                "message",
                "AI Vision scan ke baad bhi '${targetLabel.ifBlank { goal }}' clickable target nahi mila ($fallbackHint)."
            )
            return out
        }

        val tapped = a11y.performClickCoordinate(guidance.xNorm!!, guidance.yNorm!!)
        delay(560L)

        var typedOk = true
        if (tapped && inputText.isNotBlank()) {
            typedOk = a11y.performTypeText(inputText, expectedPackage = null)
            delay(250L)
        }

        val afterInspect = a11y.inspectScreenControls(expectedPackage = null)
        val afterPkg = afterInspect?.first.orEmpty()
        val afterSig = afterInspect?.second?.take(20)
            ?.joinToString("|") { "${it.text}:${it.description}:${it.editable}:${it.enabled}" }
            .orEmpty()
        val a11yChanged = (afterPkg.isNotBlank() && afterPkg != beforePkg) ||
            (afterSig.isNotBlank() && afterSig != beforeSig)

        val visualChanged = if (!a11yChanged && tapped) {
            val afterJpeg = captureScreenJpeg(a11y, maxDim = 640, quality = 60)
            hasLuminanceGridChanged(extractLuminanceGrid(jpegBytes), extractLuminanceGrid(afterJpeg))
        } else {
            false
        }

        val verified = tapped && typedOk && (a11yChanged || visualChanged || (inputText.isNotBlank() && a11y.hasExactEditableText(inputText)))
        out.addProperty("status", if (tapped && typedOk) "success" else "error")
        out.addProperty("verified", verified)
        out.addProperty("a11y_changed", a11yChanged)
        out.addProperty("visual_changed", visualChanged)
        out.addProperty("after_package", afterPkg)

        val chosenLabel = guidance.targetLabel.ifBlank { targetLabel.ifBlank { goal } }
        if (tapped && verified) {
            IshaPluginManager.saveAppWorkflow(
                context = context,
                packageName = beforePkg.ifBlank { "vision_screen" },
                appName = beforePkg.ifBlank { "AI Screen" },
                goalPattern = goal.ifBlank { chosenLabel },
                targetLabel = chosenLabel,
                actionType = if (inputText.isNotBlank()) "vision_type" else "vision_tap",
                stepsSummary = "AI Vision acted on '$chosenLabel' (${(guidance.xNorm * 100).toInt()}%, ${(guidance.yNorm * 100).toInt()}%)"
            )
        }

        out.addProperty(
            "message",
            when {
                tapped && verified && inputText.isNotBlank() ->
                    "AI Vision se '$chosenLabel' par type kar diya Boss. Screen update verify ho gayi."
                tapped && verified ->
                    "AI Vision se '$chosenLabel' par tap execute aur screen change verify ho gaya Boss."
                tapped ->
                    "AI Vision se '$chosenLabel' coordinate par tap bheja, lekin screen state change confirm nahi hui."
                else ->
                    "AI Vision target '$chosenLabel' mila, par touch gesture dispatch nahi ho paya."
            }
        )
        return out
    }

    private suspend fun queryGeminiVisionForScreen(
        context: Context,
        jpegBytes: ByteArray,
        goal: String,
        targetLabel: String,
        tapMode: Boolean
    ): VisionScreenGuidance? = withContext(Dispatchers.IO) {
        val prompt = buildString {
            appendLine("You are ISHA's Android Screen Vision Locator (Layer 05).")
            appendLine("Analyze this phone screenshot accurately.")
            appendLine("User goal: ${goal.trim()}")
            if (targetLabel.isNotBlank()) appendLine("Requested target element: ${targetLabel.trim()}")
            appendLine("Mode: ${if (tapMode) "LOCATE_AND_RETURN_EXACT_CENTER_COORDINATES" else "INSPECT_AND_SUMMARIZE"}")
            appendLine("Return STRICT JSON ONLY (no extra prose):")
            appendLine("""{""")
            appendLine("""  "found": true/false,""")
            appendLine("""  "screen_summary": "concise 1-line summary of visible app screen & key options",""")
            appendLine("""  "target_label": "exact visible label/icon name matching the goal, or empty",""")
            appendLine("""  "x_norm": 0.0 to 1.0 horizontal center fraction from left edge (e.g. 0.50),""")
            appendLine("""  "y_norm": 0.0 to 1.0 vertical center fraction from top edge (e.g. 0.62),""")
            appendLine("""  "action_hint": "tap | type | scroll_down | scroll_up | read_only",""")
            appendLine("""  "reason": "short explanation if not found or ambiguous"""")
            append("""}""")
        }

        val inlineData = JsonObject().apply {
            addProperty("mime_type", "image/jpeg")
            addProperty("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
        }
        val parts = JsonArray().apply {
            add(JsonObject().apply { add("inline_data", inlineData) })
            add(JsonObject().apply { addProperty("text", prompt) })
        }
        val contents = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "user")
                add("parts", parts)
            })
        }
        val genConfig = JsonObject().apply {
            addProperty("temperature", 0.1)
            addProperty("maxOutputTokens", 384)
            addProperty("responseMimeType", "application/json")
        }
        val payload = JsonObject().apply {
            add("contents", contents)
            add("generationConfig", genConfig)
        }.toString()

        val apiKey = Secrets.getActiveGeminiKey(context)
        for (model in GeminiChatService.CANDIDATE_MODELS) {
            try {
                val (url, extraHeaders) = IshaGatewayConfig.getGenerateContentUrl(context, model, apiKey)
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("User-Agent", "Isha/2.1")
                for ((k, v) in extraHeaders) reqBuilder.header(k, v)

                val resp = httpClient.newCall(reqBuilder.build()).execute()
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Vision model $model HTTP ${resp.code}: ${body.take(180)}")
                    continue
                }
                val root = JsonParser.parseString(body).asJsonObject
                val text = root.getAsJsonArray("candidates")
                    ?.firstOrNull()?.asJsonObject
                    ?.getAsJsonObject("content")
                    ?.getAsJsonArray("parts")
                    ?.mapNotNull { it.asJsonObject.get("text")?.takeIf { t -> t.isJsonPrimitive }?.asString }
                    ?.joinToString("\n")
                    .orEmpty()
                val parsed = parseVisionGuidance(text)
                if (parsed != null) {
                    Log.i(TAG, "Vision $model parsed: found=${parsed.found} target=${parsed.targetLabel}")
                    return@withContext parsed
                }
            } catch (e: Exception) {
                Log.w(TAG, "Vision request failed on $model: ${e.message}")
            }
        }
        null
    }
}
