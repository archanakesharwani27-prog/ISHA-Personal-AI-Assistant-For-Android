package com.aura.assistant.security

import com.aura.assistant.tools.RiskLevel
import com.google.gson.JsonObject
import java.util.Locale

enum class PolicyDecision {
    ALLOW_AUTOMATIC,
    REQUIRE_CONFIRMATION,
    DENY_UNSAFE
}

data class PolicyAssessment(
    val decision: PolicyDecision,
    val riskLevel: RiskLevel,
    val confidencePercent: Int,
    val reason: String? = null,
    val clarificationPrompt: String? = null
)

/**
 * Policy, Confidence, and Risk Governance Engine for ISHA.
 * - LOW / MEDIUM risk tools execute automatically when target/intent confidence is high.
 * - Ambiguous recipients, missing bodies, creative-prompt mismatches, or irreversible/external actions
 *   escalate to REQUIRE_CONFIRMATION with an explicit clarification prompt.
 * - CRITICAL risk actions are denied outright.
 */
object PolicyEngine {

    private val RECIPIENT_TOOLS = setOf(
        "make_call", "send_sms", "send_whatsapp", "send_whatsapp_media", "schedule_message_task"
    )
    private val MESSAGE_BODY_REQUIRED_TOOLS = setOf(
        "send_sms", "schedule_message_task", "send_whatsapp", "instagram_send_dm"
    )
    private val HIGH_CONFIRM_EXTRA_TOOLS = setOf(
        "make_call", "accept_call", "decline_call", "chat_on_whatsapp",
        "start_continuous_chat", "instagram_send_dm", "instagram_comment_post", "instagram_post_story",
        "whatsapp_post_status", "whatsapp_trigger_backup", "whatsapp_open_settings",
        "empty_recycle_bin", "manage_app_storage", "send_sos", "emergency_sos",
        "upi_payment_control", "shopping_control", "food_delivery_control", "ride_booking_control",
        "twitter_control", "telegram_action",
        "clear_chrome_history", "clear_youtube_history", "clear_whatsapp_chat", "clear_notifications"
    )
    private val SHORT_EMERGENCY_CODES = setOf("100", "101", "102", "108", "112", "911")
    private val PHONE_CHARS_ONLY_REGEX = Regex("""^[+\d\s().\-*#]+$""")
    private val CREATIVE_PROMPT_REGEX = Regex(
        """\b(title|titles|caption|captions|script|ideas|suggest|draft|soch)\b""",
        RegexOption.IGNORE_CASE
    )
    private val EXPLICIT_COMMS_VERB_REGEX = Regex(
        """\b(bhej|bhejo|send|whatsapp|sms|call|dial|msg|message|schedule|wish|reply|chat)\b""",
        RegexOption.IGNORE_CASE
    )

    fun evaluate(toolName: String, riskLevel: RiskLevel): PolicyDecision {
        if (riskLevel == RiskLevel.CRITICAL) return PolicyDecision.DENY_UNSAFE
        if (toolName.startsWith("delete_") || toolName.startsWith("send_") ||
            toolName.startsWith("clear_") || toolName in HIGH_CONFIRM_EXTRA_TOOLS) {
            return PolicyDecision.REQUIRE_CONFIRMATION
        }
        return when (riskLevel) {
            RiskLevel.LOW -> PolicyDecision.ALLOW_AUTOMATIC
            RiskLevel.MEDIUM -> PolicyDecision.ALLOW_AUTOMATIC
            RiskLevel.HIGH -> PolicyDecision.REQUIRE_CONFIRMATION
            RiskLevel.CRITICAL -> PolicyDecision.DENY_UNSAFE
        }
    }

    fun assess(
        toolName: String,
        riskLevel: RiskLevel,
        arguments: JsonObject = JsonObject(),
        candidateMatchCount: Int? = null,
        recentPrompt: String? = null
    ): PolicyAssessment {
        if (riskLevel == RiskLevel.CRITICAL) {
            return PolicyAssessment(PolicyDecision.DENY_UNSAFE, riskLevel, 100, "critical_risk_denied")
        }

        fun extractArg(vararg keys: String): String =
            keys.asSequence()
                .mapNotNull { arguments.get(it)?.takeIf { v -> v.isJsonPrimitive && !v.isJsonNull }?.asString?.trim() }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()

        if (!recentPrompt.isNullOrBlank()) {
            val cleanPrompt = recentPrompt.lowercase(Locale.ROOT)
            if (CREATIVE_PROMPT_REGEX.containsMatchIn(cleanPrompt) &&
                !EXPLICIT_COMMS_VERB_REGEX.containsMatchIn(cleanPrompt) &&
                toolName in RECIPIENT_TOOLS
            ) {
                return PolicyAssessment(
                    decision = PolicyDecision.REQUIRE_CONFIRMATION,
                    riskLevel = RiskLevel.HIGH,
                    confidencePercent = 20,
                    reason = "intent_mismatch_creative_prompt",
                    clarificationPrompt = "Confirm karein Boss: kya aap sach mein '$toolName' bhejna chahte hain?"
                )
            }
        }

        if (toolName in RECIPIENT_TOOLS) {
            val recipient = extractArg("phone_number", "recipient_label", "contact_name", "contact", "name")
            if (recipient.isBlank()) {
                return PolicyAssessment(
                    decision = PolicyDecision.REQUIRE_CONFIRMATION,
                    riskLevel = RiskLevel.HIGH,
                    confidencePercent = 35,
                    reason = "recipient_missing",
                    clarificationPrompt = "Kisko bhejna ya call karna hai Boss? Poora naam ya number batayein."
                )
            }
            if (recipient.split(',', ';').count { it.isNotBlank() } > 2) {
                return PolicyAssessment(
                    decision = PolicyDecision.DENY_UNSAFE,
                    riskLevel = RiskLevel.CRITICAL,
                    confidencePercent = 95,
                    reason = "bulk_spam_denied",
                    clarificationPrompt = "Bulk ya mass messaging safety policy ke khilaf hai Boss."
                )
            }
            if (PHONE_CHARS_ONLY_REGEX.matches(recipient) || recipient.startsWith("+")) {
                val digits = recipient.filter { it.isDigit() }
                val isKnownShortEmergency = digits in SHORT_EMERGENCY_CODES && toolName == "make_call"
                if (!isKnownShortEmergency && (digits.length < 7 || digits.length > 15 || digits.all { it == '0' })) {
                    return PolicyAssessment(
                        decision = PolicyDecision.DENY_UNSAFE,
                        riskLevel = RiskLevel.HIGH,
                        confidencePercent = 90,
                        reason = "malformed_phone_number",
                        clarificationPrompt = "Phone number '$recipient' valid nahi lag raha Boss. Sahi 7–15 digit number batayein."
                    )
                }
            }
            if (candidateMatchCount != null && candidateMatchCount > 1) {
                return PolicyAssessment(
                    decision = PolicyDecision.REQUIRE_CONFIRMATION,
                    riskLevel = RiskLevel.HIGH,
                    confidencePercent = 40,
                    reason = "recipient_ambiguous",
                    clarificationPrompt = "Is naam se $candidateMatchCount contacts mile — poora naam ya last 4 digits batayein Boss."
                )
            }
            if (candidateMatchCount == 0) {
                return PolicyAssessment(
                    decision = PolicyDecision.REQUIRE_CONFIRMATION,
                    riskLevel = RiskLevel.HIGH,
                    confidencePercent = 35,
                    reason = "recipient_unresolved",
                    clarificationPrompt = "Contact list mein ye naam confirm nahi hua — poora naam ya number batayein Boss."
                )
            }
        }

        if (toolName in MESSAGE_BODY_REQUIRED_TOOLS) {
            val body = extractArg("message", "text", "body")
            if (body.isBlank()) {
                return PolicyAssessment(
                    decision = PolicyDecision.REQUIRE_CONFIRMATION,
                    riskLevel = RiskLevel.HIGH,
                    confidencePercent = 45,
                    reason = "message_body_missing",
                    clarificationPrompt = "Message mein kya likhna hai Boss?"
                )
            }
        }

        if (toolName == "schedule_message_task") {
            val whenStr = extractArg("due_time", "scheduled_at", "time")
            if (whenStr.isBlank()) {
                return PolicyAssessment(
                    decision = PolicyDecision.REQUIRE_CONFIRMATION,
                    riskLevel = RiskLevel.HIGH,
                    confidencePercent = 40,
                    reason = "schedule_time_missing",
                    clarificationPrompt = "Ye message kis waqt schedule karna hai Boss?"
                )
            }
        }

        val baseDecision = evaluate(toolName, riskLevel)
        val confidence = when {
            baseDecision == PolicyDecision.REQUIRE_CONFIRMATION -> 85
            riskLevel == RiskLevel.LOW -> 95
            riskLevel == RiskLevel.MEDIUM -> 90
            else -> 75
        }
        return PolicyAssessment(baseDecision, riskLevel, confidence)
    }
}
