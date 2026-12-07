package com.aura.assistant.brain

import com.aura.assistant.execution.LocalStep
import com.google.gson.JsonObject
import java.util.Locale

/** Predictable on-device grammar. Only fully recognized requests are dispatched locally. */
object LocalCommandPlanner {
    private val connector = Regex("""\s*(?:[,;]\s*(?:and\s+|aur\s+|और\s+)?|\s+(?:and then|aur phir|उसके बाद|and|then|aur|phir|fir|और|फिर)\s+)""")
    private val alarm = Regex("""(?:(?:set |lagao )?(?:an? )?(?:alarm|अलार्म)(?: for)?\s+)?(?:(kal|tomorrow|कल)\s+)?(?:(subah|morning|सुबह|shaam|शाम)\s+)?(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?(?:\s*(?:baje|बजे))?(?:\s+(?:ka |का )?(?:alarm|अलार्म))?(?:\s+(?:set karo|laga do|lagao|लगा दो|लगाओ))?""")
    private val volume = Regex("""(?:set |turn )?(?:media )?(?:volume|awaaz|awaj|sound|वॉल्यूम|आवाज|आवाज़)(?:\s+(?:to|ko|at))?\s+(\d{1,3}%?|down|up|kam|low|full|max|mute|silent|कम|तेज|तेज़)(?:\s+(?:kar do|kardo|karo|कर दो|करो))?""")
    private val brightness = Regex("""(?:set |turn )?(?:screen )?(?:brightness|roshni|ब्राइटनेस|रोशनी)(?:\s+(?:to|ko|at))?\s+(\d{1,3}%?|down|up|kam|low|dim|full|max|half|aadhi|min|badhao|badha|कम|तेज|तेज़|आधी)(?:\s+(?:percent|%|kar do|kardo|karo|कर दो|करो))?""")
    private val timer = Regex("""(?:set (?:a )?timer (?:for )?)?(\d{1,3})\s*(minutes?|mins?|seconds?|secs?|मिनट|सेकंड)(?:\s+(?:ka |का )?(?:timer|टाइमर)(?:\s+(?:lagao|laga do|set karo|लगाओ|लगा दो))?)?""")
    private val torch = Regex("""(?:turn (on|off) (?:the )?(?:torch|flashlight)|(?:torch|flashlight|टॉर्च)(?:\s+(?:light))?\s+(on|off|band|chalu|jalao|bujhao|चालू|बंद|जलाओ)(?:\s+(?:kar do|kardo|karo|करो|कर दो))?)""")
    private val wifi = Regex("""(?:turn\s+(on|off|enable|disable)\s+(?:the\s+)?(?:wi-?fi)|(?:wi-?fi|वाई-?फाई)\s+(on|off|band|chalu|enable|disable|चालू|बंद)(?:\s+(?:kar do|kardo|karo|करो|कर दो))?)""")
    private val bluetooth = Regex("""(?:turn\s+(on|off|enable|disable)\s+(?:the\s+)?bluetooth|(?:bluetooth|ब्लूटूथ)\s+(on|off|band|chalu|enable|disable|चालू|बंद)(?:\s+(?:kar do|kardo|karo|करो|कर दो))?)""")
    private val dnd = Regex("""(?:turn\s+(on|off|enable|disable)\s+(?:the\s+)?(?:dnd|do not disturb)|(?:dnd|do not disturb|डीएनडी)\s+(on|off|band|chalu|enable|disable|चालू|बंद)(?:\s+(?:kar do|kardo|karo|करो|कर दो))?)""")
    private val media = Regex("""(?:(pause|stop|play|resume|next|skip|previous|prev)\s+(?:the\s+)?(?:music|song|gaana|audio|media|track)|(?:music|song|gaana|audio|media|गाना|म्यूजिक)\s+(pause|stop|band|play|resume|chalao|next|skip|agla|previous|prev|pichhla|पॉज|प्ले|बंद|नेक्स्ट)(?:\s+(?:kar do|kardo|karo|कर दो|करो))?)""")
    private val openCamera = Regex("""(?:open|launch|kholo|start|खोलो)\s+(?:the\s+)?(?:camera|कैमरा)|(?:camera|कैमरा)\s+(?:kholo|khol do|open karo|खोलो|खोल दो)""")
    private val lockDevice = Regex("""lock\s+(?:my\s+|the\s+)?(?:phone|screen|device)|(?:phone|screen|device)\s+lock(?:\s+(?:kar do|kardo|karo|कर दो|करो))?""")
    private val batteryQuery = Regex("""(?:battery(?:\s+(?:status|level|percentage|kitni hai|kitna hai|check|batao))?|charge kitna hai|बैटरी\s*(?:कितनी है|चेक करो|बताओ)?)""")
    private val timeQuery = Regex("""(?:what(?:'s| is)\s+(?:the\s+)?time(?:\s+now)?|time\s+(?:kya hua|batao|check)|kitne\s+baje(?:\s+hain|hai)?|abhi\s+time|समय\s*(?:क्या हुआ है|बताओ))""")
    private val openApp = Regex("""(?:open|launch|kholo)\s+([\p{L}\p{N}. _-]{1,60})|([\p{L}\p{N}. _-]{1,60}?)(?:\s+ko)?\s+(?:kholo|khol do|open karo|खोलो|खोल दो)""")

    private val numberWordsBeforeUnit = listOf(
        "gyarah" to "11", "ग्यारह" to "11", "barah" to "12", "बारह" to "12",
        "pandrah" to "15", "पंद्रह" to "15", "bees" to "20", "बीस" to "20",
        "tees" to "30", "तीस" to "30", "chalis" to "40", "चालीस" to "40",
        "pachas" to "50", "पचास" to "50", "ek" to "1", "एक" to "1",
        "दो" to "2", "teen" to "3", "तीन" to "3", "chaar" to "4", "char" to "4", "चार" to "4",
        "paanch" to "5", "panch" to "5", "पांच" to "5", "पाँच" to "5",
        "chheh" to "6", "chhe" to "6", "छह" to "6", "saat" to "7", "सात" to "7",
        "aath" to "8", "आठ" to "8", "nau" to "9", "नौ" to "9", "das" to "10", "दस" to "10"
    )
    private val numberWordUnitPattern = Regex(
        """(?<![\p{L}\p{N}])(${numberWordsBeforeUnit.joinToString("|") { Regex.escape(it.first) }})(?=\s+(?:baje|बजे|min|mins|minute|minutes|sec|secs|second|seconds|मिनट|सेकंड|%|percent))"""
    )

    private fun normalizeNumbers(text: String): String {
        val asciiDigits = text.map { if (it in '०'..'९') '0' + (it - '०') else it }.joinToString("")
        val wordMap = numberWordsBeforeUnit.toMap()
        return numberWordUnitPattern.replace(asciiDigits) { match ->
            wordMap[match.value] ?: match.value
        }
    }

    private val NON_APP_NAMES = setOf(
        "your", "you", "my", "me", "the", "this", "that", "it", "something", "anything",
        "mera", "meri", "mere", "tumhara", "apna", "apni", "kuch", "wo", "ye", "koi", "ek"
    )

    fun parse(input: String): List<LocalStep>? {
        val rawClean = normalizeNumbers(
            input.trim().trimEnd('.', '!', '?', '।').lowercase(Locale.ROOT)
        )
        parseCleaned(rawClean)?.let { return it }

        val repaired = IshaSpeechCorrector.normalizeForRouting(input)
        if (repaired.isBlank()) return null
        val repairedClean = normalizeNumbers(
            repaired.trim().trimEnd('.', '!', '?', '।').lowercase(Locale.ROOT)
        )
        return if (repairedClean != rawClean) parseCleaned(repairedClean) else null
    }

    private fun parseCleaned(clean: String): List<LocalStep>? {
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
            val value = m.groupValues[1].removeSuffix("percent").trim()
            val args = JsonObject()
            when (value) {
                "kam", "low", "down", "कम" -> args.addProperty("relative_direction", -1)
                "up", "तेज", "तेज़" -> args.addProperty("relative_direction", 1)
                "full", "max" -> args.addProperty("level_percent", 100)
                "mute", "silent" -> args.addProperty("level_percent", 0)
                else -> {
                    val level = value.trimEnd('%').toIntOrNull()?.takeIf { it in 0..100 } ?: return null
                    args.addProperty("level_percent", level)
                }
            }
            return LocalStep("set_volume", args)
        }
        brightness.matchEntire(part)?.let { m ->
            val value = m.groupValues[1]
            val level = when (value) {
                "full", "max", "tez", "तेज", "तेज़" -> 100
                "high", "up", "badhao", "badha" -> 85
                "half", "aadhi", "आधी" -> 50
                "kam", "low", "down", "dim", "कम" -> 25
                "min" -> 10
                else -> value.trimEnd('%').toIntOrNull()?.takeIf { it in 1..100 } ?: return null
            }
            return LocalStep("set_brightness", JsonObject().apply { addProperty("level_percent", level) })
        }
        if (part.contains("timer") || part.contains("टाइमर")) timer.matchEntire(part)?.let { m ->
            val value = m.groupValues[1].toInt().takeIf { it > 0 } ?: return null
            val minutes = m.groupValues[2].startsWith("min") || m.groupValues[2] == "मिनट"
            return LocalStep("set_timer", JsonObject().apply { addProperty("seconds", if (minutes) value * 60 else value) })
        }
        torch.matchEntire(part)?.let { m ->
            val state = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return LocalStep("toggle_flashlight", JsonObject().apply {
                addProperty("enable", state in setOf("on", "chalu", "jalao", "चालू", "जलाओ"))
            })
        }
        wifi.matchEntire(part)?.let { m ->
            val state = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return LocalStep("toggle_wifi", JsonObject().apply {
                addProperty("enable", state in setOf("on", "chalu", "enable", "चालू"))
            })
        }
        bluetooth.matchEntire(part)?.let { m ->
            val state = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return LocalStep("toggle_bluetooth", JsonObject().apply {
                addProperty("enable", state in setOf("on", "chalu", "enable", "चालू"))
            })
        }
        dnd.matchEntire(part)?.let { m ->
            val state = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return LocalStep("set_dnd", JsonObject().apply {
                addProperty("enable", state in setOf("on", "chalu", "enable", "चालू"))
            })
        }
        media.matchEntire(part)?.let { m ->
            val rawAction = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val action = when (rawAction) {
                "pause", "stop", "band", "पॉज", "बंद" -> "pause"
                "play", "resume", "chalao", "प्ले" -> "play"
                "next", "skip", "agla", "नेक्स्ट" -> "next"
                "previous", "prev", "pichhla" -> "previous"
                else -> "play_pause"
            }
            return LocalStep("media_control", JsonObject().apply { addProperty("action", action) })
        }
        if (openCamera.matches(part)) {
            return LocalStep("open_camera", JsonObject())
        }
        if (lockDevice.matches(part)) {
            return LocalStep("lock_device", JsonObject())
        }
        if (batteryQuery.matches(part)) {
            return LocalStep("get_battery_status", JsonObject())
        }
        if (timeQuery.matches(part)) {
            return LocalStep("get_current_time", JsonObject())
        }
        openApp.matchEntire(part)?.let { m ->
            val app = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
            val hasDeepClause = Regex(
                """\b(par|pe|mein|on|for|ke liye|navigation|navigate|route|rasta|direction|reels|story|stories|dm|search|chats|spotlight|snap|map|shorts|videos|profile|follow|subscribe|like|comment|share|send|feed|explore|trending|controller|universal|inspect|display)\b"""
            ).containsMatchIn(part)
            if (hasDeepClause || app.split(Regex("\\s+")).size > 3 || app in NON_APP_NAMES) return null
            return LocalStep("open_app", JsonObject().apply { addProperty("app_name", app) })
        }
        return null
    }
}
