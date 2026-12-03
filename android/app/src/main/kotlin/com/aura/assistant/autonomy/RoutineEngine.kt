package com.aura.assistant.autonomy

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Autonomous Routine Engine for ISHA.
 * Evaluates daily patterns (morning briefings, evening summaries, battery saver warnings)
 * and summarizes active persisted reminders + scheduled messages.
 */
object RoutineEngine {
    private const val TAG = "RoutineEngine"
    private const val PREFS_NAME = "isha_routine_prefs"
    private const val KEY_AUTO_BRIEFINGS = "auto_briefings_enabled"

    enum class RoutineType {
        MORNING_BRIEFING,
        EVENING_SUMMARY,
        BATTERY_SAVER_SUGGESTION
    }

    fun isAutoBriefingEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_BRIEFINGS, false)

    fun setAutoBriefingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_BRIEFINGS, enabled).apply()
        Log.i(TAG, "Routine auto-briefing preference updated: $enabled")
    }

    fun evaluateRoutines(context: Context): List<RoutineType> {
        val routines = mutableListOf<RoutineType>()
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

        if (hour in 7..10) {
            routines.add(RoutineType.MORNING_BRIEFING)
        } else if (hour in 21..23) {
            routines.add(RoutineType.EVENING_SUMMARY)
        }

        return routines
    }

    fun buildDailyAgendaSummary(context: Context): String {
        val reminders = runCatching { LocalReminders.all(context) }.getOrDefault(emptyList())
        val scheduled = runCatching {
            ScheduledActions.all(context).filter { it.status == ScheduledActionStatus.SCHEDULED }
        }.getOrDefault(emptyList())
        if (reminders.isEmpty() && scheduled.isEmpty()) {
            return "Filhaal koi active reminder ya scheduled message pending nahi hai Boss."
        }
        val fmt = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())
        return buildString {
            if (reminders.isNotEmpty()) {
                append("Reminders (${reminders.size}): ")
                append(reminders.take(3).joinToString("; ") { "${it.title} (${fmt.format(Date(it.due))})" })
            }
            if (scheduled.isNotEmpty()) {
                if (isNotEmpty()) append(" | ")
                append("Scheduled Messages (${scheduled.size}): ")
                append(scheduled.take(3).joinToString("; ") { "${it.resolvedName} [${it.channel.name}] ${fmt.format(Date(it.dueMillis))}" })
            }
        }
    }

    fun buildMorningBriefingPrompt(userName: String): String {
        return "Good morning $userName! Aaj ke important reminders aur schedule ready hai. Kya aap sunna chahenge?"
    }

    fun buildEveningSummaryPrompt(userName: String): String {
        return "Good evening $userName! Aaj ka din kaisa raha? Kya aap aaj ka summary aur kal ke tasks dekhna chahte hain?"
    }

    fun buildBatterySaverPrompt(userName: String): String {
        return "Boss, battery low ho rahi hai. Kya main battery saver mode on kar doon?"
    }
}
