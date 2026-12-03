package com.aura.assistant.autonomy

import android.content.Context
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.MessageRole
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

internal object ReminderFollowup {
    data class Reply(val text: String, val id: String? = null)
    private val clock = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\s*(am|pm)?\b""", RegexOption.IGNORE_CASE)
    private val query = Regex("""\b(kitne baje|what time|kab scheduled)\b""")
    private val change = Regex("""\b(kar do|kardo|change|update|shift|reschedule)\b""")
    private val creating = Regex("""\b(remind|yaad dila|yaad dilana|set|create|add|laga|lagao)\b""")
    private val topic = Regex("""\b(wish|birthday|reminder)\b""")
    private val ignored = setOf("ki","ka","ko","ke","meri","mera","par","pe","hai","baje","karo",
        "ab","kab","kitne","scheduled","kar","do","kardo","birthday","wish","reminder","am","pm",
        "what","time","is","the","for","change","update","shift","reschedule","please","wala","wali",
        "raat","night","shaam","sham","evening","subah","morning","aaj","kal","today","tomorrow")

    fun answer(context: Context, session: String, history: List<ChatMessage>, request: String): Reply? {
        val lastSchedule = history.lastOrNull {
            it.sessionId == session && it.role == MessageRole.TOOL &&
                (it.toolName == "schedule_message_task" || it.toolName == "reminder_followup")
        }
        val preferSchedule = lastSchedule?.toolName == "schedule_message_task" ||
            request.contains("whatsapp", ignoreCase = true) ||
            request.contains("sms", ignoreCase = true)
        if (preferSchedule) {
            ScheduledActions.handleFollowup(context, session, history, request)?.let { return it }
        }
        val reminderReply = handle(session, history, request, { LocalReminders.all(context) }) { item, due ->
            LocalReminders.changeTime(context, item, due)
        }
        if (reminderReply != null && !reminderReply.text.contains("saved reminder nahi mila", ignoreCase = true)) {
            return reminderReply
        }
        ScheduledActions.handleFollowup(context, session, history, request)?.let { return it }
        return reminderReply
    }

    internal fun handle(session: String, history: List<ChatMessage>, request: String,
                        reminders: () -> List<LocalReminder>, changeDue: (LocalReminder, Long) -> Boolean): Reply? {
        val text = request.trim().lowercase(Locale.ROOT)
        val clockMatch = clock.find(text)
        val isCreatePhrase = creating.containsMatchIn(text) && !Regex("""\b(change|update|shift|reschedule)\b""").containsMatchIn(text)
        val asking = query.containsMatchIn(text)
        if (isCreatePhrase && !asking) return null
        val editing = clockMatch != null && change.containsMatchIn(text)
        if (!editing && !asking) return null
        val prevTool = history.lastOrNull {
            it.sessionId == session && it.role == MessageRole.TOOL &&
                (it.toolName == "reminder_followup" || it.toolName == "create_reminder")
        }
        val previous = prevTool?.toolArgs?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("{") }
        val previousTitleHint = prevTool?.toolArgs?.takeIf { it.trim().startsWith("{") }?.let { raw ->
            Regex(""""title"\s*:\s*"([^"]+)"""").find(raw)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
        }
        if (!topic.containsMatchIn(text) && (previous == null && previousTitleHint == null || "scheduled" !in text && !editing)) return null
        val words = Regex("""[\p{L}]+""").findAll(text).map { it.value }.filter { it !in ignored }.toSet()
        val items = reminders()
        val needsWish = text.contains("wish") || text.contains("birthday")
        val matches = when {
            words.isEmpty() && previous != null -> items.filter { it.id == previous }
            words.isEmpty() && previousTitleHint != null -> items.filter { it.title.equals(previousTitleHint, ignoreCase = true) }
            else -> items.filter { item ->
                val title = Regex("""[\p{L}]+""").findAll(item.title.lowercase(Locale.ROOT)).map { it.value }.toSet()
                (!needsWish || "wish" in title || "birthday" in title) && words.all(title::contains) && (words.isNotEmpty() || topic.findAll(text).any { it.value in title })
            }
        }
        if (matches.size != 1) return Reply(if (matches.isEmpty()) "Iske liye saved reminder nahi mila."
            else "Kaunsa reminder? " + matches.take(4).joinToString(" / ") { it.title })
        val item = matches.single()
        val format = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())
        if (!editing) return Reply("${item.title}: ${format.format(java.util.Date(item.due))}", item.id)
        val (hour, minute, period) = clockMatch!!.destructured
        if (period.isNotEmpty() && hour.toInt() !in 1..12) return Reply("Time dobara batao.", item.id)
        val baseHour = hour.toInt()
        val wantsEvening = Regex("""\b(raat|night|shaam|sham|evening)\b""").containsMatchIn(text)
        val wantsMorning = Regex("""\b(subah|morning)\b""").containsMatchIn(text)
        val h = when (period.lowercase()) {
            "am" -> baseHour % 12
            "pm" -> baseHour % 12 + 12
            else -> when {
                wantsEvening && baseHour in 1..11 -> baseHour + 12
                wantsEvening && baseHour == 12 -> 0
                wantsMorning -> baseHour % 12
                else -> baseHour
            }
        }
        fun millisForHour(hourOfDay: Int): Long = Calendar.getInstance().apply {
            timeInMillis = item.due
            set(Calendar.HOUR_OF_DAY, hourOfDay)
            set(Calendar.MINUTE, minute.toInt())
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        var due = millisForHour(h)
        if (due <= System.currentTimeMillis() && period.isEmpty() && !wantsMorning && baseHour in 1..11) {
            val pmDue = millisForHour(baseHour + 12)
            if (pmDue > System.currentTimeMillis()) due = pmDue
        }
        if (due <= System.currentTimeMillis()) return Reply("Us tareekh par ye waqt beet chuka hai. Nayi tareekh batao.", item.id)
        return if (changeDue(item, due))
            Reply("Reminder update hua: ${item.title}, ${format.format(java.util.Date(due))}.", item.id)
        else Reply("Reminder badal chuka hai. Uska waqt dobara check karo.")
    }
}
