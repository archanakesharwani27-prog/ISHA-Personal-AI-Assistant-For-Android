package com.aura.assistant.autonomy

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.aura.assistant.memory.MemoryAccount
import com.google.gson.Gson
import java.util.Calendar
import java.util.UUID

data class LocalReminder(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val due: Long,
    val repeatDays: Int = 0
)

object LocalReminders {
    private const val CHANNEL = "local_reminders"
    private val gson = Gson()
    private fun prefs(context: Context) =
        context.getSharedPreferences("${MemoryAccount.current(context)}_$CHANNEL", Context.MODE_PRIVATE)
    private fun alarm(context: Context): AlarmManager? = context.getSystemService(AlarmManager::class.java)

    fun all(context: Context): List<LocalReminder> = prefs(context).all.values.mapNotNull { raw ->
        runCatching { gson.fromJson(raw as String, LocalReminder::class.java) }.getOrNull()
    }.sortedBy { it.due }

    private fun signal(context: Context, id: String, action: String): PendingIntent {
        val intent = Intent(context, LocalReminderReceiver::class.java)
        intent.action = action
        intent.data = android.net.Uri.fromParts("isha-reminder", id, null)
        return PendingIntent.getBroadcast(context, id.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun computeFutureDueMillis(hour24: Int, minute: Int, dayOffset: Int = 0): Long {
        val now = Calendar.getInstance()
        return Calendar.getInstance().apply {
            if (dayOffset > 0) add(Calendar.DATE, dayOffset)
            set(Calendar.HOUR_OF_DAY, hour24.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (dayOffset == 0 && timeInMillis <= now.timeInMillis) {
                add(Calendar.DATE, 1)
            }
        }.timeInMillis
    }

    fun exact(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || alarm(context)?.canScheduleExactAlarms() == true

    private fun schedule(context: Context, item: LocalReminder) {
        val mgr = alarm(context) ?: return
        val pending = signal(context, item.id, "deliver")
        val due = item.due.coerceAtLeast(System.currentTimeMillis())
        if (exact(context)) {
            try {
                mgr.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pending)
                return
            } catch (_: SecurityException) {
                // Exact alarm access can be revoked between the check and the call.
            }
        }
        mgr.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pending)
    }

    @Synchronized
    fun save(context: Context, item: LocalReminder) {
        require(item.title.isNotBlank() && item.repeatDays in setOf(0, 1, 7))
        check(prefs(context).edit().putString(item.id, gson.toJson(item)).commit())
        schedule(context, item)
    }

    @Synchronized
    fun changeTime(context: Context, expected: LocalReminder, due: Long): Boolean {
        if (all(context).none { it == expected }) return false
        save(context, expected.copy(due = due))
        return true
    }

    @Synchronized
    fun cancel(context: Context, id: String) {
        check(prefs(context).edit().remove(id).commit())
        val mgr = alarm(context) ?: return
        mgr.cancel(signal(context, id, "deliver"))
    }

    @Synchronized
    fun clearCurrentAccount(context: Context) {
        val existing = all(context)
        val mgr = alarm(context)
        if (mgr != null) {
            existing.forEach { mgr.cancel(signal(context, it.id, "deliver")) }
        }
        prefs(context).edit().clear().commit()
    }

    fun restore(context: Context) = all(context).forEach { schedule(context, it) }

    @Synchronized
    internal fun receive(context: Context, id: String, action: String?) {
        val raw = prefs(context).getString(id, null) ?: return
        val item = gson.fromJson(raw, LocalReminder::class.java)
        if (action != "deliver" || item.due > System.currentTimeMillis()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
        if (manager.areNotificationsEnabled()) {
            manager.notify(id, 1, android.app.Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(item.title)
                .setContentText("ISHA reminder")
                .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true).build())
        }
        if (item.repeatDays == 0) {
            cancel(context, id)
        } else {
            val next = Calendar.getInstance().apply {
                timeInMillis = item.due
                while (timeInMillis <= System.currentTimeMillis()) add(Calendar.DATE, item.repeatDays)
            }
            save(context, item.copy(due = next.timeInMillis))
        }
    }
}

class LocalReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.data?.schemeSpecificPart?.let { LocalReminders.receive(context, it, intent.action) }
    }
}
