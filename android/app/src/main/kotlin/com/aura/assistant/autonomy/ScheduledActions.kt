package com.aura.assistant.autonomy

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.aura.assistant.AuraAccessibilityService
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.MainActivity
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.MessageRole
import com.aura.assistant.memory.MemoryAccount
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ScheduledChannel {
    WHATSAPP,
    SMS
}

enum class ScheduledActionStatus {
    SCHEDULED,
    BLOCKED_SCREEN_LOCKED,
    BLOCKED_PREFLIGHT,
    SENT,
    FAILED,
    CANCELLED
}

data class ScheduledAction(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val channel: ScheduledChannel = ScheduledChannel.WHATSAPP,
    val recipientQuery: String,
    val resolvedName: String,
    val phoneNumber: String,
    val messageText: String,
    val dueMillis: Long,
    val repeatDays: Int = 0,
    val status: ScheduledActionStatus = ScheduledActionStatus.SCHEDULED,
    val lastStatusReason: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val fallbackToSms: Boolean = false
)

data class PreflightCheck(
    val ready: Boolean,
    val exactAlarmGranted: Boolean,
    val networkConnected: Boolean,
    val accessibilityActive: Boolean,
    val channelInstalledOrPermitted: Boolean,
    val blockers: List<String>,
    val lockscreenCaveat: String
)

/**
 * Persistent scheduler & honest executor for future external messaging actions
 * (e.g. midnight birthday wishes on WhatsApp or SMS).
 *
 * Respects Android OS privacy/security boundaries:
 * - Never claims `"SENT"` unless execution succeeded without lockscreen/permission blocks.
 * - If device is locked or Accessibility is unavailable at trigger time for WhatsApp, marks
 *   `BLOCKED_SCREEN_LOCKED` / `BLOCKED_PREFLIGHT` and raises a high-priority one-tap notification.
 */
object ScheduledActions {
    private const val PREFS_SUFFIX = "scheduled_actions"
    private const val CHANNEL_ID = "isha_scheduled_actions"
    private val gson = Gson()

    private fun prefs(context: Context) = context.getSharedPreferences(
        "${MemoryAccount.current(context)}_$PREFS_SUFFIX",
        Context.MODE_PRIVATE
    )

    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun signal(context: Context, id: String, action: String): PendingIntent? {
        val intent = Intent(context, ScheduledActionReceiver::class.java)
            .setAction(action)
            .setData(Uri.fromParts("isha-scheduled-action", id, null))
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun evaluatePreflight(
        channel: ScheduledChannel,
        hasExactAlarm: Boolean,
        networkConnected: Boolean,
        accessibilityActive: Boolean,
        channelInstalledOrPermitted: Boolean
    ): PreflightCheck {
        val blockers = mutableListOf<String>()
        if (!channelInstalledOrPermitted) {
            blockers += if (channel == ScheduledChannel.WHATSAPP) {
                "WhatsApp installed nahi hai"
            } else {
                "SEND_SMS permission granted nahi hai"
            }
        }
        if (channel == ScheduledChannel.WHATSAPP && !accessibilityActive) {
            blockers += "Accessibility Service OFF hai (automatic WhatsApp send ke liye ON hona zaroori hai)"
        }
        if (!hasExactAlarm) {
            blockers += "Exact Alarm permission (SCHEDULE_EXACT_ALARM) missing hai — trigger thoda delay ho sakta hai"
        }
        val lockscreenCaveat = if (channel == ScheduledChannel.WHATSAPP) {
            "Note: Agar trigger waqt screen locked rahi toh Android OS background WhatsApp auto-send block karta hai; main turant one-tap notification bhej doongi."
        } else {
            "SMS permission active hone par scheduled SMS lockscreen par bhi send ho sakta hai."
        }
        val hardBlockerCount = blockers.count { !it.startsWith("Exact Alarm") }
        return PreflightCheck(
            ready = hardBlockerCount == 0,
            exactAlarmGranted = hasExactAlarm,
            networkConnected = networkConnected,
            accessibilityActive = accessibilityActive,
            channelInstalledOrPermitted = channelInstalledOrPermitted,
            blockers = blockers,
            lockscreenCaveat = lockscreenCaveat
        )
    }

    fun inspectPreflight(context: Context, channel: ScheduledChannel): PreflightCheck {
        val hasExactAlarm = try {
            Build.VERSION.SDK_INT < 31 || alarmManager(context)?.canScheduleExactAlarms() == true
        } catch (_: Exception) {
            false
        }
        val networkConnected = isNetworkOnline(context)
        val accessibilityActive = try {
            IshaAccessibilityService.instance != null || AuraAccessibilityService.instance != null
        } catch (_: Exception) {
            false
        }
        val channelOk = when (channel) {
            ScheduledChannel.WHATSAPP -> isWhatsAppInstalled(context)
            ScheduledChannel.SMS -> ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        }
        return evaluatePreflight(channel, hasExactAlarm, networkConnected, accessibilityActive, channelOk)
    }

    fun checkTriggerReadiness(
        channel: ScheduledChannel,
        isKeyguardLocked: Boolean,
        accessibilityActive: Boolean,
        networkConnected: Boolean,
        smsPermissionGranted: Boolean
    ): Pair<ScheduledActionStatus?, String> {
        return when (channel) {
            ScheduledChannel.WHATSAPP -> when {
                isKeyguardLocked -> ScheduledActionStatus.BLOCKED_SCREEN_LOCKED to
                    "Trigger time par phone locked tha; Android OS restriction ki wajah se WhatsApp message auto-send pause kiya gaya."
                !accessibilityActive -> ScheduledActionStatus.BLOCKED_PREFLIGHT to
                    "Accessibility service OFF hone ki wajah se WhatsApp message auto-send nahi ho saka."
                !networkConnected -> ScheduledActionStatus.BLOCKED_PREFLIGHT to
                    "Trigger time par internet connection uplabdh nahi tha."
                else -> null to "Ready"
            }
            ScheduledChannel.SMS -> if (!smsPermissionGranted) {
                ScheduledActionStatus.BLOCKED_PREFLIGHT to "SEND_SMS permission missing hone se SMS send nahi ho saka."
            } else {
                null to "Ready"
            }
        }
    }

    private val INVALID_DATE_MONTH_DAY_REGEX = Regex(
        """\b(\d{1,2})\s*(jan|january|feb|february|mar|march|apr|april|may|jun|june|jul|july|aug|august|sep|sept|september|oct|october|nov|november|dec|december)\b(?:\s*,?\s*(\d{4}))?""",
        RegexOption.IGNORE_CASE
    )
    private val INVALID_DATE_NAME_FIRST_REGEX = Regex(
        """\b(jan|january|feb|february|mar|march|apr|april|may|jun|june|jul|july|aug|august|sep|sept|september|oct|october|nov|november|dec|december)\s+(\d{1,2})\b(?:\s*,?\s*(\d{4}))?""",
        RegexOption.IGNORE_CASE
    )

    fun hasInvalidCalendarDate(text: String): Boolean {
        fun maxDaysForMonth(monthToken: String, year: Int?): Int = when {
            monthToken.startsWith("feb") -> {
                if (year != null && (year % 4 != 0 || (year % 100 == 0 && year % 400 != 0))) 28 else 29
            }
            monthToken.startsWith("apr") || monthToken.startsWith("jun") ||
                monthToken.startsWith("sep") || monthToken.startsWith("nov") -> 30
            else -> 31
        }
        for (m in INVALID_DATE_MONTH_DAY_REGEX.findAll(text)) {
            val day = m.groupValues[1].toIntOrNull() ?: continue
            val month = m.groupValues[2].lowercase(Locale.ROOT)
            val year = m.groupValues[3].toIntOrNull()
            if (day !in 1..maxDaysForMonth(month, year)) return true
        }
        for (m in INVALID_DATE_NAME_FIRST_REGEX.findAll(text)) {
            val month = m.groupValues[1].lowercase(Locale.ROOT)
            val day = m.groupValues[2].toIntOrNull() ?: continue
            val year = m.groupValues[3].toIntOrNull()
            if (day !in 1..maxDaysForMonth(month, year)) return true
        }
        return false
    }

    fun parseDueMillis(dueTimeRaw: String, dayOffset: Int = 0, nowMillis: Long = System.currentTimeMillis()): Long? {
        val raw = dueTimeRaw.trim().lowercase(Locale.ROOT)
        if (raw.isBlank() || hasInvalidCalendarDate(raw)) return null

        Regex("""\b(\d{1,2}):(\d{1,2})\s*(am|pm)?\b""", RegexOption.IGNORE_CASE).find(raw)?.let { badClock ->
            val h = badClock.groupValues[1].toIntOrNull() ?: return null
            val min = badClock.groupValues[2].toIntOrNull() ?: return null
            val period = badClock.groupValues[3]
            if (h !in 0..23 || min !in 0..59) return null
            if (period.isNotBlank() && h !in 1..12) return null
        }
        Regex("""(?:^|[^:\d])(\d{1,2})\s*(am|pm|baje)\b""", RegexOption.IGNORE_CASE).find(raw)?.let { badHour ->
            val h = badHour.groupValues[1].toIntOrNull() ?: return null
            val period = badHour.groupValues[2].lowercase(Locale.ROOT)
            if (h !in 0..23) return null
            if ((period == "am" || period == "pm") && h !in 1..12) return null
        }

        // Relative durations first (e.g. "+1 min", "1 minute baad", "in 2 minutes", "30 sec")
        val relRegex = Regex(
            """^(?:(?:in|after)\s+)?\+?(\d{1,4})\s*(sec|secs|second|seconds|s|min|mins|minute|minutes|m|hr|hrs|hour|hours|h|ghanta|ghante)\s*(?:baad|bad|mein|me|ke\s+baad)?$""",
            RegexOption.IGNORE_CASE
        )
        relRegex.find(raw)?.let { rm ->
            val qty = rm.groupValues[1].toLongOrNull() ?: return null
            if (qty <= 0L) return null
            val unit = rm.groupValues[2].lowercase(Locale.ROOT)
            val stepMs = when {
                unit.startsWith("s") -> 1_000L
                unit.startsWith("h") || unit.startsWith("ghant") -> 3_600_000L
                else -> 60_000L
            }
            return nowMillis + qty * stepMs + (dayOffset.toLong().coerceAtLeast(0L) * 86_400_000L)
        }

        val normalized = when {
            raw.contains("midnight") || raw.contains("aadhi raat") || raw.contains("mid night") -> "00:00"
            else -> raw
        }
        val m = Regex("""\b([01]?\d|2[0-3])(?::([0-5]\d))?\s*(am|pm)?\b""", RegexOption.IGNORE_CASE)
            .find(normalized) ?: return null
        val rawHour = m.groupValues[1].toInt()
        val minute = m.groupValues[2].toIntOrNull() ?: 0
        val period = m.groupValues[3].lowercase(Locale.ROOT)
        val hour24 = when (period) {
            "am" -> rawHour % 12
            "pm" -> (rawHour % 12) + 12
            else -> rawHour
        }
        return Calendar.getInstance().apply {
            timeInMillis = nowMillis
            if (dayOffset > 0) add(Calendar.DATE, dayOffset)
            set(Calendar.HOUR_OF_DAY, hour24.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMillis) {
                add(Calendar.DATE, 1)
            }
        }.timeInMillis
    }

    fun all(context: Context): List<ScheduledAction> = prefs(context).all.values.mapNotNull { raw ->
        runCatching { gson.fromJson(raw as String, ScheduledAction::class.java) }.getOrNull()
    }.sortedBy { it.dueMillis }

    fun find(context: Context, id: String): ScheduledAction? =
        prefs(context).getString(id, null)?.let { raw ->
            runCatching { gson.fromJson(raw, ScheduledAction::class.java) }.getOrNull()
        }

    @Synchronized
    fun save(context: Context, action: ScheduledAction): ScheduledAction {
        require(action.title.isNotBlank() && action.phoneNumber.isNotBlank() && action.messageText.isNotBlank())
        check(prefs(context).edit().putString(action.id, gson.toJson(action)).commit())
        if (action.status == ScheduledActionStatus.SCHEDULED) {
            scheduleAlarm(context, action)
        }
        return action
    }

    @Synchronized
    fun changeTime(context: Context, expected: ScheduledAction, newDueMillis: Long): Boolean {
        val current = find(context, expected.id) ?: return false
        if (current != expected) return false
        save(
            context,
            current.copy(
                dueMillis = newDueMillis,
                status = ScheduledActionStatus.SCHEDULED,
                lastStatusReason = "Time updated by user"
            )
        )
        return true
    }

    @Synchronized
    fun cancel(context: Context, id: String): Boolean {
        val current = find(context, id) ?: return false
        val updated = current.copy(status = ScheduledActionStatus.CANCELLED, lastStatusReason = "Cancelled by user")
        check(prefs(context).edit().putString(id, gson.toJson(updated)).commit())
        val mgr = alarmManager(context) ?: return true
        val pending = signal(context, id, "deliver")
        if (pending != null) {
            mgr.cancel(pending)
        }
        return true
    }

    fun restore(context: Context) {
        all(context)
            .filter { it.status == ScheduledActionStatus.SCHEDULED }
            .forEach { scheduleAlarm(context, it) }
    }

    private fun scheduleAlarm(context: Context, item: ScheduledAction) {
        val mgr = alarmManager(context) ?: return
        val pending = signal(context, item.id, "deliver") ?: return
        val due = item.dueMillis.coerceAtLeast(System.currentTimeMillis() + 1_000L)
        val canExact = Build.VERSION.SDK_INT < 31 || try {
            mgr.canScheduleExactAlarms()
        } catch (_: Exception) {
            false
        }
        if (canExact) {
            try {
                mgr.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pending)
                return
            } catch (_: SecurityException) {
            }
        }
        mgr.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, due, pending)
    }

    internal suspend fun executeDueAction(context: Context, id: String) {
        val item = find(context, id) ?: return
        if (item.status != ScheduledActionStatus.SCHEDULED) return

        val km = context.getSystemService(KeyguardManager::class.java)
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        // Wake screen and dismiss swipe-only lock automatically so screen-off doesn't block scheduled tasks.
        if (item.channel == ScheduledChannel.WHATSAPP && (pm?.isInteractive == false || (km?.isKeyguardLocked == true && km.isDeviceSecure == false))) {
            com.aura.assistant.ai.IshaDeviceAutomationHelper.wakeAndUnlockIfNeeded(context)
            kotlinx.coroutines.delay(400L)
        }
        val locked = km?.isKeyguardLocked == true
        val a11yActive = IshaAccessibilityService.instance != null || AuraAccessibilityService.instance != null
        val online = isNetworkOnline(context)
        val smsPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

        // Background SMS fallback if WhatsApp was explicitly opted-in to fallback while PIN-locked.
        val effectiveSmsFallback = item.channel == ScheduledChannel.WHATSAPP && item.fallbackToSms &&
            smsPerm && (locked || !a11yActive || !online)
        val dispatchChannel = if (effectiveSmsFallback) ScheduledChannel.SMS else item.channel

        val (blockedStatus, reason) = checkTriggerReadiness(dispatchChannel, locked, a11yActive, online, smsPerm)
        if (blockedStatus != null) {
            save(context, item.copy(status = blockedStatus, lastStatusReason = reason))
            postActionableNotification(context, item, reason)
            return
        }

        if (dispatchChannel == ScheduledChannel.SMS) {
            val cleanNumber = item.phoneNumber.filter { it.isDigit() || it == '+' }
            val smsSent = try {
                val smsMgr = if (Build.VERSION.SDK_INT >= 31) {
                    context.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION") SmsManager.getDefault()
                }
                smsMgr?.sendTextMessage(cleanNumber, null, item.messageText, null, null)
                true
            } catch (e: Exception) {
                save(context, item.copy(status = ScheduledActionStatus.FAILED, lastStatusReason = e.message ?: "SMS send error"))
                postActionableNotification(context, item, "SMS send failed: ${e.message ?: "Error"}")
                false
            }
            if (smsSent) {
                val okReason = if (effectiveSmsFallback) {
                    "Phone locked/offline tha; background SMS fallback se $cleanNumber par bhej diya"
                } else {
                    "SMS dispatched via SmsManager to $cleanNumber"
                }
                save(context, item.copy(status = ScheduledActionStatus.SENT, lastStatusReason = okReason))
                postActionableNotification(context, item, okReason)
                rescheduleIfRepeating(context, item)
            }
            return
        }

        // WHATSAPP: device is unlocked, Accessibility active, internet online.
        val args = JsonObject().apply {
            addProperty("contact_name", item.phoneNumber)
            addProperty("contact", item.phoneNumber)
            addProperty("phone_number", item.phoneNumber)
            addProperty("recipient_label", item.resolvedName)
            addProperty("message", item.messageText)
        }
        val toolRes = try {
            IshaToolRegistry.executeTool(context, "send_whatsapp", args)
        } catch (e: Exception) {
            JsonObject().apply {
                addProperty("status", "error")
                addProperty("message", e.message ?: "WhatsApp dispatch exception")
            }
        }
        val statusStr = toolRes.get("status")?.asString.orEmpty()
        val msgStr = toolRes.get("message")?.asString.orEmpty()
        if (statusStr == "success") {
            val a11y = IshaAccessibilityService.instance
            if (a11y != null) {
                val deadline = System.currentTimeMillis() + 8_200L
                while (System.currentTimeMillis() < deadline &&
                    a11y.lastWhatsappPreFilledSendState == "pending"
                ) {
                    delay(300L)
                }
                val a11yState = a11y.lastWhatsappPreFilledSendState
                if (a11yState == "sent") {
                    save(
                        context,
                        item.copy(
                            status = ScheduledActionStatus.SENT,
                            lastStatusReason = "WhatsApp chat khulkar Send verify hua."
                        )
                    )
                    rescheduleIfRepeating(context, item)
                } else {
                    val failReason = when (a11yState) {
                        "not_in_chat_screen" ->
                            "WhatsApp direct chat nahi khuli (ContactPicker/setup screen par ruka) — koi fake send nahi hua. Tap karke bhejein."
                        "whatsapp_not_focused" ->
                            "WhatsApp foreground mein open nahi ho paya ($a11yState). Tap karke bhejein."
                        "timeout_no_send_button" ->
                            "WhatsApp chat mein Send button detect nahi hua. Tap karke bhejein."
                        else ->
                            "WhatsApp auto-send verify nahi ho paya (state=$a11yState). Tap karke bhejein."
                    }
                    save(context, item.copy(status = ScheduledActionStatus.FAILED, lastStatusReason = failReason))
                    postActionableNotification(context, item, failReason)
                }
            } else {
                val failReason = "Accessibility service active na hone se WhatsApp Send verify nahi ho paya."
                save(context, item.copy(status = ScheduledActionStatus.FAILED, lastStatusReason = failReason))
                postActionableNotification(context, item, failReason)
            }
        } else {
            val failReason = msgStr.ifBlank { "WhatsApp send complete nahi ho paya." }
            save(context, item.copy(status = ScheduledActionStatus.FAILED, lastStatusReason = failReason))
            postActionableNotification(context, item, failReason)
        }
    }

    private fun rescheduleIfRepeating(context: Context, item: ScheduledAction) {
        if (item.repeatDays <= 0) return
        val cal = Calendar.getInstance().apply {
            timeInMillis = item.dueMillis
            while (timeInMillis <= System.currentTimeMillis()) {
                if (item.repeatDays >= 365) add(Calendar.YEAR, 1)
                else add(Calendar.DATE, item.repeatDays)
            }
        }
        save(
            context,
            ScheduledAction(
                title = item.title,
                channel = item.channel,
                recipientQuery = item.recipientQuery,
                resolvedName = item.resolvedName,
                phoneNumber = item.phoneNumber,
                messageText = item.messageText,
                dueMillis = cal.timeInMillis,
                repeatDays = item.repeatDays,
                status = ScheduledActionStatus.SCHEDULED
            )
        )
    }

    private fun postActionableNotification(context: Context, item: ScheduledAction, detail: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ISHA Scheduled Messages", NotificationManager.IMPORTANCE_HIGH)
        )
        if (!manager.areNotificationsEnabled()) return

        val digits = item.phoneNumber.filter(Char::isDigit).let {
            if (it.length == 10) "91$it" else it
        }
        val launchIntent = if (item.channel == ScheduledChannel.WHATSAPP && digits.length >= 10) {
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://wa.me/$digits?text=${URLEncoder.encode(item.messageText, "UTF-8")}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val pi = PendingIntent.getActivity(
            context,
            item.id.hashCode(),
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = android.app.Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("ISHA Scheduled: ${item.resolvedName}")
            .setContentText("$detail Tap to send: \"${item.messageText.take(60)}\"")
            .setStyle(android.app.Notification.BigTextStyle().bigText("$detail\nMessage: \"${item.messageText}\"\nTap karke turant bhejein."))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        manager.notify(item.id.hashCode(), notif)
    }

    private fun isNetworkOnline(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) {
        false
    }

    private fun isWhatsAppInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo("com.whatsapp", 0)
        true
    } catch (_: Exception) {
        try {
            context.packageManager.getPackageInfo("com.whatsapp.w4b", 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ── Deterministic Follow-Up Handler ──────────────────────────────────────

    private val followupClock = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\s*(am|pm)?\b""", RegexOption.IGNORE_CASE)
    private val followupQuery = Regex("""\b(kitne baje|what time|kab scheduled|status kya)\b""", RegexOption.IGNORE_CASE)
    private val followupChange = Regex("""\b(kar do|kardo|change|update|shift|reschedule)\b""", RegexOption.IGNORE_CASE)
    private val followupCancel = Regex("""\b(cancel|hatao|delete|band karo|mat bhejo|rok do)\b""", RegexOption.IGNORE_CASE)
    private val followupTopic = Regex("""\b(wish|birthday|message|msg|whatsapp|sms|scheduled)\b""", RegexOption.IGNORE_CASE)
    private val followupIgnore = setOf(
        "ki", "ka", "ko", "ke", "meri", "mera", "par", "pe", "hai", "baje", "karo",
        "ab", "kab", "kitne", "scheduled", "kar", "do", "kardo", "birthday", "wish",
        "message", "msg", "whatsapp", "sms", "am", "pm", "what", "time", "is", "the",
        "for", "change", "update", "shift", "reschedule", "please", "wala", "wali",
        "raat", "night", "shaam", "sham", "evening", "subah", "morning", "aaj", "kal",
        "today", "tomorrow", "status", "kya", "cancel", "hatao", "delete", "band", "mat", "bhejo", "rok"
    )

    internal fun handleFollowup(context: Context, session: String, history: List<ChatMessage>, request: String): ReminderFollowup.Reply? =
        handleFollowupPure(
            session = session,
            history = history,
            request = request,
            actions = { all(context) },
            changeDue = { item, due -> changeTime(context, item, due) },
            cancelAction = { item -> cancel(context, item.id) }
        )

    internal fun handleFollowupPure(
        session: String,
        history: List<ChatMessage>,
        request: String,
        actions: () -> List<ScheduledAction>,
        changeDue: (ScheduledAction, Long) -> Boolean
    ): ReminderFollowup.Reply? = handleFollowupPure(session, history, request, actions, null, changeDue)

    internal fun handleFollowupPure(
        session: String,
        history: List<ChatMessage>,
        request: String,
        actions: () -> List<ScheduledAction>,
        cancelAction: ((ScheduledAction) -> Boolean)?,
        changeDue: (ScheduledAction, Long) -> Boolean
    ): ReminderFollowup.Reply? {
        val text = request.trim().lowercase(Locale.ROOT)
        val clockMatch = followupClock.find(text)
        val cancelling = followupCancel.containsMatchIn(text) && clockMatch == null
        val asking = !cancelling && followupQuery.containsMatchIn(text)
        val editing = !cancelling && clockMatch != null && followupChange.containsMatchIn(text)
        if (!asking && !editing && !cancelling) return null

        val prevTool = history.lastOrNull {
            it.sessionId == session && it.role == MessageRole.TOOL &&
                (it.toolName == "schedule_message_task" || it.toolName == "reminder_followup")
        }
        val rawToolArgs = prevTool?.toolArgs?.trim().orEmpty()
        val prevId = rawToolArgs.takeIf { it.isNotEmpty() && !it.startsWith("{") }
        val prevHintTerms = if (rawToolArgs.startsWith("{")) {
            listOf("title", "contact_name", "phone_number")
                .mapNotNull { key -> Regex(""""$key"\s*:\s*"([^"]+)"""").find(rawToolArgs)?.groupValues?.getOrNull(1) }
                .flatMap { Regex("""[\p{L}\p{N}]+""").findAll(it.lowercase(Locale.ROOT)).map { m -> m.value }.toList() }
                .filter { it.length >= 2 }
                .toSet()
        } else emptySet()
        if (!followupTopic.containsMatchIn(text) && prevId == null && prevHintTerms.isEmpty()) return null

        val textForWords = clockMatch?.let { text.replace(it.value, " ") } ?: text
        val words = Regex("""[\p{L}\p{N}]+""").findAll(textForWords).map { it.value }.filter { it !in followupIgnore }.toSet()
        val list = actions().filter { it.status == ScheduledActionStatus.SCHEDULED }
        val topicWords = setOf("birthday", "wish").filter { it in text }.toSet()
        val matches = when {
            words.isEmpty() && prevId != null -> list.filter { it.id == prevId }
            words.isEmpty() && prevHintTerms.isNotEmpty() -> list.filter { action ->
                val searchable = Regex("""[\p{L}\p{N}]+""")
                    .findAll("${action.title} ${action.resolvedName} ${action.phoneNumber}".lowercase(Locale.ROOT))
                    .map { it.value }.toSet()
                prevHintTerms.any(searchable::contains)
            }
            words.isEmpty() && topicWords.isNotEmpty() -> list.filter { action ->
                val lowerTitle = action.title.lowercase(Locale.ROOT)
                topicWords.any { it in lowerTitle }
            }
            words.isEmpty() && prevTool != null && list.size == 1 -> list
            else -> list.filter { action ->
                val searchable = Regex("""[\p{L}\p{N}]+""")
                    .findAll("${action.title} ${action.resolvedName} ${action.recipientQuery} ${action.phoneNumber}".lowercase(Locale.ROOT))
                    .map { it.value }.toSet()
                words.isNotEmpty() && words.all(searchable::contains)
            }
        }
        if (matches.isEmpty()) return null
        if (matches.size > 1) {
            return ReminderFollowup.Reply(
                "Kaunsa scheduled message? " + matches.take(4).joinToString(" / ") { "${it.resolvedName} (${it.title})" }
            )
        }
        val item = matches.single()
        val fmt = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())
        if (cancelling && cancelAction != null) {
            return if (cancelAction(item)) {
                ReminderFollowup.Reply("Scheduled action cancelled: ${item.title} (${item.resolvedName}).", item.id)
            } else {
                ReminderFollowup.Reply("Scheduled action cancel nahi ho paya Boss.", item.id)
            }
        }
        if (!editing) {
            return ReminderFollowup.Reply(
                "${item.title} (${item.resolvedName}, ${item.channel.name}): ${fmt.format(Date(item.dueMillis))} [${item.status.name}]",
                item.id
            )
        }
        val (hour, minute, period) = clockMatch!!.destructured
        val baseHour = hour.toInt()
        if (period.isNotEmpty() && baseHour !in 1..12) return ReminderFollowup.Reply("Time dobara batayein Boss.", item.id)
        val wantsEvening = Regex("""\b(raat|night|shaam|sham|evening)\b""").containsMatchIn(text)
        val wantsMorning = Regex("""\b(subah|morning)\b""").containsMatchIn(text)
        val h = when (period.lowercase(Locale.ROOT)) {
            "am" -> baseHour % 12
            "pm" -> (baseHour % 12) + 12
            else -> when {
                wantsEvening && baseHour in 1..11 -> baseHour + 12
                wantsEvening && baseHour == 12 -> 0
                wantsMorning -> baseHour % 12
                else -> baseHour
            }
        }
        val origCal = Calendar.getInstance().apply { timeInMillis = item.dueMillis }
        val wasNearMidnight = origCal.get(Calendar.HOUR_OF_DAY) == 0 && origCal.get(Calendar.MINUTE) <= 30
        val cal = Calendar.getInstance().apply {
            timeInMillis = item.dueMillis
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, minute.toInt())
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var due = cal.timeInMillis
        val nowMs = System.currentTimeMillis()
        if (wasNearMidnight && period.isEmpty() && !wantsMorning && baseHour == 11) {
            val nightBeforeMidnight = Calendar.getInstance().apply {
                timeInMillis = item.dueMillis
                add(Calendar.DATE, -1)
                set(Calendar.HOUR_OF_DAY, 23)
                set(Calendar.MINUTE, minute.toInt())
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            if (nightBeforeMidnight > nowMs) due = nightBeforeMidnight
        } else if (due <= nowMs && period.isEmpty() && !wantsMorning && baseHour in 1..11) {
            val pmDue = Calendar.getInstance().apply {
                timeInMillis = due
                set(Calendar.HOUR_OF_DAY, baseHour + 12)
            }.timeInMillis
            if (pmDue > nowMs) due = pmDue
        }
        if (due <= nowMs) {
            return ReminderFollowup.Reply("Us tareekh par ye waqt beet chuka hai. Naya time ya date batayein Boss.", item.id)
        }
        return if (changeDue(item, due)) {
            ReminderFollowup.Reply("Scheduled action update hua: ${item.title} (${item.resolvedName}) -> ${fmt.format(Date(due))}.", item.id)
        } else {
            ReminderFollowup.Reply("Scheduled action update nahi ho paya Boss.", item.id)
        }
    }
}

class ScheduledActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.schemeSpecificPart ?: return
        if (intent.action != "deliver") return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ScheduledActions.executeDueAction(context.applicationContext, id)
            } finally {
                pending.finish()
            }
        }
    }
}
