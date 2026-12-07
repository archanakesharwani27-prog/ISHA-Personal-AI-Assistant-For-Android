package com.aura.assistant.brain

enum class IntentType {
    DEVICE_CONTROL,
    COMMUNICATION,
    MEDIA_PLAYBACK,
    INFORMATION,
    ATTENTION_CHECK,
    CONVERSATIONAL
}

data class RoutedIntent(
    val type: IntentType,
    val recommendedTool: String? = null,
    val extractedEntities: Map<String, String> = emptyMap(),
    val confidence: Float = 1.0f
)

/**
 * Fast deterministic intent & guard router for ISHA 2.0.
 * Single canonical classifier shared across OfflineReflexEngine and IshaToolRouter
 * so complaint filtering, entity extraction, and intent categories never diverge.
 */
object IntentRouter {

    private val COMPLAINT_OR_ISSUE_REGEX = Regex(
        "\\b(kharab|kharaab|problem|dikkat|issue|toot|toota|broken|not working|kaam nahi|nahi chal|kya hua|kyu)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LIVE_WEB_INFO_REGEX = Regex(
        "\\b(search|google|dhoondo|pata karo|latest news|news|khabar|samachar|weather|mausam|mosam|forecast|barish|rain|temperature|gold|silver|sona|chandi|petrol|diesel|cng|rate|price|bhav|mandi|stock|nifty|sensex|crypto|bitcoin|dollar|rupee|exchange rate|cricket|score|match|ipl|train|flight|pnr|meaning|matlab|who is|what is|which is|when is|where is|how to)\\b",
        RegexOption.IGNORE_CASE
    )

    private val LOCAL_STATUS_EXCLUSION_REGEX = Regex(
        "\\b(battery|storage|space|ram|samay|date|tarikh|baje|wifi|wi-fi|bluetooth|hotspot|flashlight|torch|volume|brightness|dnd|notification|sms|call|timer|abhi time|current time|time kya|time kitna)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isComplaintOrProblem(text: String): Boolean {
        val clean = text.lowercase().trim()
        if (clean.isEmpty()) return false
        // "time kya hua hai" / "tarikh kya hai" is a clock/date query, never a device complaint
        if (Regex("""\b(time|samay|date|tarikh|tareekh|baje)\b""").containsMatchIn(clean) &&
            !Regex("""\b(kharab|kharaab|problem|dikkat|issue|broken|not working)\b""").containsMatchIn(clean)
        ) {
            return false
        }
        return COMPLAINT_OR_ISSUE_REGEX.containsMatchIn(clean)
    }

    fun isLiveWebInfoQuery(text: String): Boolean {
        val clean = text.lowercase().trim()
        if (clean.isEmpty()) return false
        if (LIVE_WEB_INFO_REGEX.containsMatchIn(clean)) return true
        // Open-ended factual "kya hai / kitna hai / kitna time / kitni der / kaun hai" not about local device sensors
        val factualWh = Regex(
            "\\b(kya hai|kitna hai|kitne hai|kitna time|kitni der|kitni door|kitna door|how long|how far|distance|kaun hai|kab hai)\\b",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(clean)
        return factualWh && !LOCAL_STATUS_EXCLUSION_REGEX.containsMatchIn(clean)
    }

    fun route(text: String): RoutedIntent {
        val clean = text.lowercase().trim()

        // 1. Attention Check
        if (clean.contains("sun rahi ho") || clean.contains("meri baat sun") || clean.contains("are you listening")) {
            return RoutedIntent(type = IntentType.ATTENTION_CHECK)
        }

        // 2. Complaint / Troubleshooting guard (never hijack with device toggle actions)
        val isNegative = isComplaintOrProblem(clean)

        // 3. Communication
        if (!isNegative && (clean.contains("call") || clean.contains("phone lagao") || clean.contains("dial"))) {
            return RoutedIntent(
                type = IntentType.COMMUNICATION,
                recommendedTool = "make_call"
            )
        }
        if (!isNegative && (clean.contains("whatsapp") || clean.contains("message bhej") || clean.contains("msg bhej"))) {
            return RoutedIntent(
                type = IntentType.COMMUNICATION,
                recommendedTool = "send_whatsapp"
            )
        }

        // 4. Media
        if (!isNegative && (clean.contains("gana bajao") || clean.contains("play song") || clean.contains("play music") || clean.contains("chalao"))) {
            return RoutedIntent(
                type = IntentType.MEDIA_PLAYBACK,
                recommendedTool = "play_media"
            )
        }

        // 5. Device Controls
        val isTorchAction = !isNegative && (clean.contains("flashlight") || clean.contains("torch")) &&
                (clean.contains("on") || clean.contains("chalu") || clean.contains("jala") || clean.contains("chala") ||
                 clean.contains("band") || clean.contains("off") || clean.contains("bujha") || clean.contains("rok"))
        if (isTorchAction) {
            val isOff = clean.contains("off") || clean.contains("band") || clean.contains("bujha") || clean.contains("rok")
            return RoutedIntent(
                type = IntentType.DEVICE_CONTROL,
                recommendedTool = "toggle_flashlight",
                extractedEntities = mapOf("enable" to (!isOff).toString())
            )
        }
        if (!isNegative && (clean.contains("volume") || clean.contains("awaaz"))) {
            return RoutedIntent(
                type = IntentType.DEVICE_CONTROL,
                recommendedTool = "set_volume"
            )
        }
        if (!isNegative && clean.contains("bluetooth")) {
            return RoutedIntent(
                type = IntentType.DEVICE_CONTROL,
                recommendedTool = "toggle_bluetooth"
            )
        }

        // 6. Web / Information
        if (isLiveWebInfoQuery(clean)) {
            return RoutedIntent(
                type = IntentType.INFORMATION,
                recommendedTool = "search_internet"
            )
        }

        return RoutedIntent(type = IntentType.CONVERSATIONAL)
    }
}
