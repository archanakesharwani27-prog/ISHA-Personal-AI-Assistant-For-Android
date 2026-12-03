package com.aura.assistant

/** The directory and the timeout compete for one announcement per call. */
internal class CallerAnnouncement(private val number: String) {
    private var announced = false
    private var announcedName = false

    fun speech(
        name: String?,
        operator: String? = null,
        circle: String? = null,
        spamReported: Boolean = false
    ): String? {
        val prefix = if (spamReported) "Spam alert. " else ""
        val cleanName = name?.trim()?.takeIf {
            it.isNotBlank() &&
                !it.equals("Unknown Caller", ignoreCase = true) &&
                !it.equals("Unknown", ignoreCase = true)
        }
        if (cleanName != null) {
            if (announcedName) return null
            announced = true
            announcedName = true
            return "${prefix}Incoming call from $cleanName. Identified by Isha."
        }
        if (announced) return null
        announced = true
        val digits = number.filter(Char::isDigit).toList().joinToString(" ")
        val spoken = if (number.startsWith("+")) "plus $digits" else digits
        return when {
            digits.isNotEmpty() -> "${prefix}Incoming call from $spoken. Caller name unknown."
            else -> "${prefix}Incoming call. Caller name unknown."
        }
    }
}
