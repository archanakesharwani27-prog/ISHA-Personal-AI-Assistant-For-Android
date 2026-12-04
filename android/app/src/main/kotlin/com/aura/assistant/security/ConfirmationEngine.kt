package com.aura.assistant.security

import com.google.gson.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

data class PendingConfirmation(
    val id: String = UUID.randomUUID().toString(),
    val toolName: String,
    val promptText: String,
    val onConfirm: () -> Unit,
    val onCancel: () -> Unit = {},
    val timestamp: Long = System.currentTimeMillis()
)

data class ArmedVoiceConfirmation(
    val toolName: String,
    val fingerprint: String,
    val promptText: String,
    val armedAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long = System.currentTimeMillis() + 45_000L,
    val approvedAtMs: Long? = null
)

/**
 * Confirmation Engine for handling UI and hands-free voice confirmation flows
 * before executing high-impact actions.
 */
object ConfirmationEngine {
    private val _pending = MutableStateFlow<PendingConfirmation?>(null)
    val pending: StateFlow<PendingConfirmation?> = _pending.asStateFlow()

    @Volatile
    private var armedVoice: ArmedVoiceConfirmation? = null

    private val affirmativeRegex = Regex(
        """\b(?:haan+|han+|ha|haanji|hanji|ji|yes|yeah|yep|yup|ok|okay|confirm|confirmed|sure|bilkul|theek hai|thik hai|kar do|kardo|bhej do|bhejdo|laga do|lagao|call karo|delete karo|delete krdo|go ahead|do it)\b|(?:हाँ|हां|जी|ठीक है|कर दो|भेज दो|लगा दो|कॉल करो)""",
        RegexOption.IGNORE_CASE
    )

    private val negativeRegex = Regex(
        """\b(?:no|nope|nahi|nahin|cancel|cancel\s*it|cancelled|never\s*mind|leave\s*it|drop\s*it|mat|mat karo|mat bhejo|ruko|stop|abort|rehne do|rehndo|chhodo|chhodo\s*na|band karo|dont|don't)\b|(?:नहीं|मत|रुक|रुको|रहने दो|कैंसल)""",
        RegexOption.IGNORE_CASE
    )

    fun request(
        toolName: String,
        promptText: String,
        onConfirm: () -> Unit,
        onCancel: () -> Unit = {}
    ) {
        _pending.value = PendingConfirmation(
            toolName = toolName,
            promptText = promptText,
            onConfirm = onConfirm,
            onCancel = onCancel
        )
    }

    fun confirm() {
        val current = _pending.value
        _pending.value = null
        current?.onConfirm?.invoke()
    }

    fun cancel() {
        val current = _pending.value
        _pending.value = null
        current?.onCancel?.invoke()
    }

    /** Canonical key representing the tool + core target/payload so LLM argument wording shifts still match safely. */
    fun fingerprint(toolName: String, arguments: JsonObject): String {
        val importantKeys = listOf(
            "phone_number", "recipient_label", "contact_name", "contact", "name",
            "message", "text", "path", "file_path", "target", "app_name", "package_name"
        )
        val parts = importantKeys.mapNotNull { key ->
            val raw = arguments.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                ?.lowercase(Locale.ROOT)
            if (raw.isNullOrBlank()) null
            else if (key == "phone_number") {
                val digits = raw.filter(Char::isDigit)
                if (digits.length >= 10) "$key=${digits.takeLast(10)}" else "$key=$raw"
            } else {
                "$key=$raw"
            }
        }
        return if (parts.isEmpty()) toolName else "$toolName:${parts.joinToString("|")}"
    }

    @Synchronized
    fun armVoiceConfirmation(
        toolName: String,
        arguments: JsonObject,
        promptText: String,
        ttlMs: Long = 45_000L,
        nowMs: Long = System.currentTimeMillis()
    ) {
        armedVoice = ArmedVoiceConfirmation(
            toolName = toolName,
            fingerprint = fingerprint(toolName, arguments),
            promptText = promptText,
            armedAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
            approvedAtMs = null
        )
    }

    @Synchronized
    fun recordVoiceTranscription(transcript: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val clean = transcript.trim()
        if (clean.isBlank()) return false

        val isNegative = negativeRegex.containsMatchIn(clean)
        val isPositive = !isNegative && affirmativeRegex.containsMatchIn(clean)

        if (_pending.value != null) {
            if (isNegative) {
                cancel()
                return false
            }
            if (isPositive) {
                confirm()
                return true
            }
        }

        val armed = armedVoice ?: return false
        if (nowMs > armed.expiresAtMs) {
            armedVoice = null
            return false
        }
        if (isNegative) {
            armedVoice = null
            return false
        }
        if (isPositive) {
            armedVoice = armed.copy(approvedAtMs = nowMs)
            return true
        }
        return false
    }

    @Synchronized
    fun consumeVoiceApproval(
        toolName: String,
        arguments: JsonObject,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val armed = armedVoice ?: return false
        if (nowMs > armed.expiresAtMs) {
            armedVoice = null
            return false
        }
        if (armed.approvedAtMs == null) return false
        val expected = fingerprint(toolName, arguments)
        if (armed.toolName == toolName && armed.fingerprint == expected) {
            armedVoice = null
            return true
        }
        return false
    }

    @Synchronized
    fun hasActiveConfirmation(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (_pending.value != null) return true
        val armed = armedVoice ?: return false
        if (nowMs > armed.expiresAtMs) {
            armedVoice = null
            return false
        }
        return true
    }

    @Synchronized
    fun disarmVoiceConfirmation() {
        armedVoice = null
    }
}
