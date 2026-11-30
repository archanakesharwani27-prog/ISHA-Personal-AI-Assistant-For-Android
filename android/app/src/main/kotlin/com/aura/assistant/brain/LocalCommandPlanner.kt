package com.aura.assistant.brain

import com.aura.assistant.execution.LocalStep
import com.google.gson.JsonObject
import java.util.Locale

/** Predictable on-device grammar. Only fully recognized requests are dispatched locally. */
object LocalCommandPlanner {
    private val connector = Regex("""\s*(?:[,;]\s*(?:and\s+|aur\s+|और\s+)?|\s+(?:and then|aur phir|उसके बाद|and|then|aur|phir|fir|और|फिर)\s+)""")
    private val alarm = Regex("""(?:(?:set |lagao )?(?:an? )?(?:alarm|अलार्म)(?: for)?\s+)?(?:(kal|tomorrow|कल)\s+)?(?:(subah|morning|सुबह|shaam|शाम)\s+)?(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?(?:\s*(?:baje|बजे))?(?:\s+(?:ka |का )?(?:alarm|अलार्म))?(?:\s+(?:set karo|laga do|lagao|लगा दो|लगाओ))?""")
    private val volume = Regex("""(?:set |turn )?(?:media )?(?:volume|awaaz|वॉल्यूम|आवाज)(?:\s+(?:to|ko))?\s+(\d{1,3}%?|down|up|kam|low|full|mute|कम|तेज)(?:\s+(?:kar do|karo|कर दो|करो))?""")
    private val timer = Regex("""(?:set (?:a )?timer (?:for )?)?(\d{1,3})\s*(minutes?|mins?|seconds?|secs?|मिनट|सेकंड)(?:\s+(?:ka |का )?(?:timer|टाइमर)(?:\s+(?:lagao|laga do|लगाओ|लगा दो))?)?""")
    private val openApp = Regex("""(?:open|launch|kholo)\s+([\p{L}\p{N}. _-]{1,60})|([\p{L}\p{N}. _-]{1,60})\s+(?:kholo|khol do|open karo|खोलो|खोल दो)""")
    private val torch = Regex("""(?:turn (on|off) (?:the )?(?:torch|flashlight)|(?:torch|flashlight|टॉर्च)\s+(on|off|band|chalu|बंद|चालू)(?:\s+(?:kar do|karo|करो|कर दो))?)""")

    fun parse(input: String): List<LocalStep>? {
        val clean = input.trim().trimEnd('.', '!', '।').lowercase(Locale.ROOT)
            .map { if (it in '०'..'९') '0' + (it - '०') else it }.joinToString("")
        val parts = connector.split(clean)
        if (parts.size !in 1..8) return null
        val separators = connector.findAll(clean).map { it.value.trim() }.toList()
        return parts.mapIndexed { index, part ->
            val step = parseStep(part.trim()) ?: return null
            step.copy(dependsOnPrevious = index > 0 && separators[index - 1] in
                setOf("then", "and then", "aur phir", "phir", "fir", "उसके बाद", "फिर"))
        }
    }

    private fun parseStep(part: String): LocalStep? {
        if (part.contains("alarm") || part.contains("अलार्म")) alarm.matchEntire(part)?.let { m ->
            val marker = m.groupValues[5]
            var hour = m.groupValues[3].toInt()
            val minute = m.groupValues[4].toIntOrNull() ?: 0
            if (hour !in 0..23 || minute !in 0..59 || (marker.isNotEmpty() && hour !in 1..12)) return null
            if (marker == "pm" || m.groupValues[2] in listOf("shaam", "शाम")) hour = hour % 12 + 12
            if (marker == "am" && hour == 12) hour = 0
            return LocalStep("create_alarm", JsonObject().apply {
                addProperty("hour", hour)
                addProperty("minute", minute)
                addProperty("tomorrow", m.groupValues[1].isNotEmpty())
            })
        }
        volume.matchEntire(part)?.let { m ->
            val value = m.groupValues[1]
            val args = JsonObject()
            when (value) {
                "kam", "low", "down", "कम" -> args.addProperty("relative_direction", -1)
                "up", "तेज" -> args.addProperty("relative_direction", 1)
                "full" -> args.addProperty("level_percent", 100)
                "mute" -> args.addProperty("level_percent", 0)
                else -> {
                    val level = value.trimEnd('%').toIntOrNull()?.takeIf { it in 0..100 } ?: return null
                    args.addProperty("level_percent", level)
                }
            }
            return LocalStep("set_volume", args)
        }
        if (part.contains("timer") || part.contains("टाइमर")) timer.matchEntire(part)?.let { m ->
            val value = m.groupValues[1].toInt().takeIf { it > 0 } ?: return null
            val minutes = m.groupValues[2].startsWith("min") || m.groupValues[2] == "मिनट"
            return LocalStep("set_timer", JsonObject().apply { addProperty("seconds", if (minutes) value * 60 else value) })
        }
        torch.matchEntire(part)?.let { m ->
            val state = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return LocalStep("toggle_flashlight", JsonObject().apply { addProperty("enable", state in setOf("on", "chalu", "चालू")) })
        }
        openApp.matchEntire(part)?.let { m ->
            val app = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
            return LocalStep("open_app", JsonObject().apply { addProperty("app_name", app) })
        }
        return null
    }
}
