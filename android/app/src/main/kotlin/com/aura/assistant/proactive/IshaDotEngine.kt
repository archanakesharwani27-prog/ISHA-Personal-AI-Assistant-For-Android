package com.aura.assistant.proactive

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.aura.assistant.IshaBackgroundWorkService
import com.aura.assistant.IshaNotificationListenerService
import com.aura.assistant.MainActivity
import com.aura.assistant.R
import com.aura.assistant.ai.GeminiChatService
import com.aura.assistant.ai.IshaMemoryManager
import com.aura.assistant.autonomy.LocalReminders
import com.aura.assistant.autonomy.LocalTasks
import com.aura.assistant.autonomy.RoutineEngine
import com.aura.assistant.autonomy.ScheduledActionStatus
import com.aura.assistant.autonomy.ScheduledActions
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.MessageRole
import com.aura.assistant.execution.LocalTaskPhase
import com.aura.assistant.memory.MemoryAccount
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class DotSender {
    DOT,
    USER
}

enum class DotActivityStatus(val label: String) {
    IN_PROGRESS("In progress"),
    NEEDS_ATTENTION("Needs attention"),
    COMPLETED("Completed"),
    SCHEDULED("Scheduled")
}

enum class DotActivityFilter(val label: String) {
    ALL("All activity"),
    IN_PROGRESS("In progress"),
    NEEDS_ATTENTION("Needs attention"),
    COMPLETED("Completed")
}

enum class DotAvatarStyle(val id: String, val label: String) {
    CLOUD_ORB("cloud_orb", "Pulse Orb"),
    SPARK_STAR("spark_star", "Spark"),
    HALO_WAVE("halo_wave", "Wave"),
    CALM_HEART("calm_heart", "Companion");

    companion object {
        fun fromId(id: String?): DotAvatarStyle = entries.find { it.id == id } ?: CLOUD_ORB
    }
}

data class DotConfig(
    val displayName: String = "Dot",
    val avatarStyle: String = DotAvatarStyle.CLOUD_ORB.id,
    val isPaused: Boolean = false,
    val setAsStartScreen: Boolean = false,
    val pushEnabled: Boolean = true,
    val hideScheduled: Boolean = false,
    val lastPulseAtMillis: Long = 0L,
    val lastPulseBucket: String = ""
)

data class DotMessage(
    val id: String = UUID.randomUUID().toString(),
    val sender: DotSender = DotSender.DOT,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val category: String = "Check-in",
    val isSeen: Boolean = true,
    val reaction: String? = null,
    val quickReplies: List<String> = emptyList(),
    val unread: Boolean = false,
    val attachmentUri: String? = null
)

data class DotActivityItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val status: DotActivityStatus,
    val timestamp: Long,
    val source: String
)

data class DotSignalSnapshot(
    val timeBucket: String,
    val agendaSummary: String,
    val attentionItems: List<String>,
    val inProgressItems: List<String>,
    val recentAlerts: List<String>,
    val userFacts: Map<String, String>,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val isOnline: Boolean
)

/**
 * ISHA Dot — Proactive Asynchronous Companion Engine.
 *
 * Mirrors the ChatGPT Dot / Calpico companion experience strictly grounded in ISHA's real
 * on-device signals (reminders, durable tasks, scheduled messages, safe notifications, and
 * user memories) without fabricating external facts or exposing OTP/PIN/secret values.
 */
object IshaDotEngine {

    private const val TAG = "IshaDotEngine"
    private const val PREFS_SUFFIX = "isha_dot_store_v1"
    private const val CHANNEL_DOT = "isha_dot_messages"
    private const val DOT_NOTIF_ID = 4481
    private const val PULSE_REQUEST_CODE = 4482
    private const val PULSE_INTERVAL_MS = 4L * 60L * 60L * 1000L // 4 hours
    private const val NOTIF_PULSE_COOLDOWN_MS = 25L * 60L * 1000L // 25 min debounce

    const val ACTION_PERIODIC_PULSE = "com.aura.assistant.DOT_PERIODIC_PULSE"
    const val ACTION_MARK_SEEN = "com.aura.assistant.DOT_NOTIF_MARK_SEEN"
    const val ACTION_PAUSE_FROM_NOTIF = "com.aura.assistant.DOT_NOTIF_PAUSE"
    private const val STALE_TASK_AGE_MS = 6L * 60L * 60L * 1000L
    private const val ACTIVE_NOTIF_MAX_AGE_MS = 4L * 60L * 60L * 1000L

    private val SENSITIVE_ALERT_SUBJECT_REGEX = Regex(
        """(?i)\b(security\s*code|verification\s*code|password\s*reset|reset\s*(?:your\s*)?password|login\s*code|one[\s-]*time|2fa|two[\s-]*factor|otp|api[\s_-]?key|secret\s*key|mpin|upi\s*pin)\b"""
    )
    private val FEMININE_VERB_FIX = Regex(
        """(?i)\b(dilata|karta|bhejta|batata|dekhta|lagata|bolta|sunta|samjhaata)\s+(hoon|hun|hu)\b"""
    )

    private val gson = Gson()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _config = MutableStateFlow(DotConfig())
    val config: StateFlow<DotConfig> = _config.asStateFlow()

    private val _messages = MutableStateFlow<List<DotMessage>>(emptyList())
    val messages: StateFlow<List<DotMessage>> = _messages.asStateFlow()

    private val _activities = MutableStateFlow<List<DotActivityItem>>(emptyList())
    val activities: StateFlow<List<DotActivityItem>> = _activities.asStateFlow()

    private val _isThinking = MutableStateFlow(false)
    val isThinking: StateFlow<Boolean> = _isThinking.asStateFlow()

    private val _unreadCount = MutableStateFlow(0)
    val unreadCount: StateFlow<Int> = _unreadCount.asStateFlow()

    @Volatile
    private var loadedAccount: String? = null

    @Volatile
    private var lastNotificationPulseAtMs: Long = 0L

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        "${MemoryAccount.current(context)}_$PREFS_SUFFIX",
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun init(context: Context) {
        val appCtx = context.applicationContext
        val account = MemoryAccount.current(appCtx)
        if (loadedAccount == account) {
            refreshActivities(appCtx)
            return
        }
        loadForAccount(appCtx, account)
        schedulePeriodicPulse(appCtx)
    }

    @Synchronized
    fun reloadForCurrentAccount(context: Context) {
        val appCtx = context.applicationContext
        loadForAccount(appCtx, MemoryAccount.current(appCtx))
    }

    private fun loadForAccount(context: Context, account: String) {
        loadedAccount = account
        val p = context.getSharedPreferences("${account}_$PREFS_SUFFIX", Context.MODE_PRIVATE)
        val cfg = runCatching {
            p.getString("config_json", null)?.let { gson.fromJson(it, DotConfig::class.java) }
        }.getOrNull() ?: DotConfig()
        _config.value = cfg

        val type = object : TypeToken<List<DotMessage>>() {}.type
        val msgs = runCatching {
            p.getString("messages_json", null)?.let { gson.fromJson<List<DotMessage>>(it, type) }
        }.getOrNull()?.takeLast(120) ?: emptyList()

        val seeded = if (msgs.isEmpty()) listOf(buildWelcomeMessage(context, cfg)) else msgs
        if (msgs.isEmpty()) {
            p.edit().putString("messages_json", gson.toJson(seeded)).apply()
        }
        _messages.value = seeded
        _unreadCount.value = seeded.count { it.unread }
        refreshActivities(context)
    }

    private fun saveConfig(context: Context, updated: DotConfig) {
        _config.value = updated
        prefs(context).edit().putString("config_json", gson.toJson(updated)).apply()
    }

    private fun saveMessages(context: Context, updated: List<DotMessage>) {
        val capped = updated.takeLast(120)
        _messages.value = capped
        _unreadCount.value = capped.count { it.unread }
        prefs(context).edit().putString("messages_json", gson.toJson(capped)).apply()
    }

    fun setThinking(thinking: Boolean) {
        _isThinking.value = thinking
    }

    fun buildWelcomeMessage(context: Context, cfg: DotConfig = _config.value): DotMessage {
        val salutation = runCatching { IshaMemoryManager.getResolvedSalutation(context) }
            .getOrDefault("Boss")
        return DotMessage(
            sender = DotSender.DOT,
            text = "Hey $salutation! Main ${cfg.displayName} hoon — aapki proactive companion. " +
                "Main aapke reminders, pending tasks aur important alerts par nazar rakh kar samay par updates bhejti rahungi.",
            category = "Intro",
            quickReplies = listOf("Aaj ka agenda batao", "Check-in karo", "Abhi nahi"),
            unread = false
        )
    }

    fun markAllSeen(context: Context) {
        init(context)
        val cur = _messages.value
        if (cur.none { it.unread }) {
            _unreadCount.value = 0
            dismissNotification(context)
            return
        }
        val updated = cur.map { if (it.unread) it.copy(unread = false) else it }
        saveMessages(context, updated)
        dismissNotification(context)
    }

    fun appendUserMessage(
        context: Context,
        text: String,
        attachmentUri: String? = null
    ): DotMessage {
        init(context)
        val msg = DotMessage(
            sender = DotSender.USER,
            text = text,
            category = "Reply",
            isSeen = true,
            attachmentUri = attachmentUri,
            unread = false
        )
        val updated = _messages.value.map {
            if (it.sender == DotSender.DOT && it.quickReplies.isNotEmpty()) {
                it.copy(quickReplies = emptyList(), unread = false)
            } else {
                it.copy(unread = false)
            }
        } + msg
        saveMessages(context, updated)
        return msg
    }

    fun appendDotReply(
        context: Context,
        text: String,
        category: String = "Reply",
        quickReplies: List<String> = emptyList(),
        markUnreadAndNotify: Boolean = false
    ): DotMessage {
        init(context)
        val safeText = IshaBackgroundWorkService.redactForNotification(text).ifBlank { text }
        val previous = _messages.value.toMutableList()
        // Auto-react 👍 to immediately preceding short acknowledgment if appropriate
        val lastUserIdx = previous.indexOfLast { it.sender == DotSender.USER }
        if (lastUserIdx != -1 && lastUserIdx == previous.lastIndex && previous[lastUserIdx].reaction == null) {
            val lower = previous[lastUserIdx].text.lowercase(Locale.ROOT).trim()
            if (lower in setOf("thik hai", "theek hai", "ok", "okay", "haan", "hanji", "done", "nice", "good", "cool", "shukriya", "thanks")) {
                previous[lastUserIdx] = previous[lastUserIdx].copy(reaction = "👍")
            }
        }
        val msg = DotMessage(
            sender = DotSender.DOT,
            text = text,
            category = category,
            quickReplies = quickReplies,
            unread = markUnreadAndNotify
        )
        saveMessages(context, previous + msg)
        if (markUnreadAndNotify && _config.value.pushEnabled && !_config.value.isPaused) {
            postDotNotification(context, safeText)
        }
        return msg
    }

    fun toggleMessageReaction(context: Context, messageId: String, emoji: String = "👍") {
        init(context)
        val updated = _messages.value.map { msg ->
            if (msg.id == messageId) {
                val nextReaction = if (msg.reaction == emoji) null else emoji
                msg.copy(reaction = nextReaction)
            } else {
                msg
            }
        }
        saveMessages(context, updated)
    }

    fun updateIdentity(context: Context, newName: String, avatarStyle: DotAvatarStyle) {
        init(context)
        val clean = newName.trim().take(24).ifBlank { "Dot" }
        saveConfig(context, _config.value.copy(displayName = clean, avatarStyle = avatarStyle.id))
    }

    fun setPaused(context: Context, paused: Boolean) {
        init(context)
        saveConfig(context, _config.value.copy(isPaused = paused))
        if (paused) dismissNotification(context)
    }

    fun setAsStartScreen(context: Context, enabled: Boolean) {
        init(context)
        saveConfig(context, _config.value.copy(setAsStartScreen = enabled))
    }

    fun setPushEnabled(context: Context, enabled: Boolean) {
        init(context)
        saveConfig(context, _config.value.copy(pushEnabled = enabled))
        if (!enabled) dismissNotification(context)
    }

    fun setHideScheduled(context: Context, hide: Boolean) {
        init(context)
        saveConfig(context, _config.value.copy(hideScheduled = hide))
    }

    fun isSensitiveNotificationContent(title: String, text: String): Boolean {
        val combined = "$title $text"
        return IshaMemoryManager.containsSensitiveSecret(combined) ||
            SENSITIVE_ALERT_SUBJECT_REGEX.containsMatchIn(combined)
    }

    fun enforceFemaleSelfGrammar(raw: String): String {
        if (raw.isBlank()) return raw
        return raw.replace(FEMININE_VERB_FIX) { m ->
            val root = m.groupValues[1]
            val fem = if (root.endsWith("a", ignoreCase = true)) {
                root.dropLast(1) + if (root.last().isUpperCase()) "I" else "i"
            } else {
                root
            }
            "$fem ${m.groupValues[2]}"
        }
    }

    fun clearMessages(context: Context) {
        init(context)
        val welcome = buildWelcomeMessage(context, _config.value)
        saveMessages(context, listOf(welcome))
        dismissNotification(context)
    }

    fun dismissActivityItem(context: Context, item: DotActivityItem) {
        init(context)
        when {
            item.id.startsWith("task_") -> runCatching {
                LocalTasks.cancel(context, item.id.removePrefix("task_"))
            }
            item.id.startsWith("rem_") -> runCatching {
                LocalReminders.cancel(context, item.id.removePrefix("rem_"))
            }
            item.id.startsWith("sched_") -> runCatching {
                ScheduledActions.cancel(context, item.id.removePrefix("sched_"))
            }
            item.id.startsWith("notif_") -> {
                val dismissed = prefs(context).getStringSet("dismissed_notifs", emptySet())?.toMutableSet() ?: mutableSetOf()
                dismissed.add(item.title)
                prefs(context).edit().putStringSet("dismissed_notifs", dismissed.take(40).toSet()).apply()
            }
        }
        refreshActivities(context)
    }

    fun clearStaleTasksAndReminders(context: Context, query: String): String? {
        val lower = query.lowercase(Locale.ROOT)
        val wantsDelete = Regex("""\b(delete|hata|hatao|clear|remove|cancel|band)\b""").containsMatchIn(lower)
        val targetsTaskOrRem = Regex("""\b(reminder|reminders|task|tasks|call|schedule|pending)\b""").containsMatchIn(lower)
        if (!wantsDelete || !targetsTaskOrRem) return null

        val now = System.currentTimeMillis()
        var clearedCount = 0
        val clearedNames = mutableListOf<String>()

        runCatching {
            LocalTasks.all(context).forEach { task ->
                val isVerifiedDone = task.steps.all {
                    it.result?.get("status")?.asString == "success" &&
                        it.result?.get("verified")?.asBoolean == true
                }
                val expired = (now - task.createdAt) >= STALE_TASK_AGE_MS || now >= task.expiresAt
                val matchesQuery = lower.contains("all") || lower.contains("sab") || lower.contains("old") ||
                    (lower.contains("call") && task.title.contains("call", ignoreCase = true)) ||
                    lower.contains("task") || lower.contains("reminder")
                if (!task.cancelled && !isVerifiedDone && (expired || matchesQuery)) {
                    LocalTasks.cancel(context, task.id)
                    clearedCount++
                    clearedNames += task.title
                }
            }
        }
        if (lower.contains("reminder")) {
            runCatching {
                LocalReminders.all(context).forEach { rem ->
                    val matches = lower.contains("all") || lower.contains("sab") ||
                        (lower.contains("call") && rem.title.contains("call", ignoreCase = true)) ||
                        rem.due < now
                    if (matches) {
                        LocalReminders.cancel(context, rem.id)
                        clearedCount++
                        clearedNames += rem.title
                    }
                }
            }
        }
        refreshActivities(context)
        return if (clearedCount > 0) {
            val preview = clearedNames.distinct().take(3).joinToString(", ")
            "Done Boss! Maine $clearedCount pending/expired item clear kar diya hai ($preview)."
        } else {
            "Abhi koi matching pending reminder ya expired task nahi mila."
        }
    }

    fun refreshActivities(context: Context): List<DotActivityItem> {
        val list = buildActivityItems(context)
        _activities.value = list
        return list
    }

    fun filterActivities(
        items: List<DotActivityItem>,
        filter: DotActivityFilter,
        hideScheduled: Boolean
    ): List<DotActivityItem> {
        val withoutScheduled = if (hideScheduled) {
            items.filterNot { it.status == DotActivityStatus.SCHEDULED }
        } else {
            items
        }
        return when (filter) {
            DotActivityFilter.ALL -> withoutScheduled
            DotActivityFilter.IN_PROGRESS -> withoutScheduled.filter { it.status == DotActivityStatus.IN_PROGRESS }
            DotActivityFilter.NEEDS_ATTENTION -> withoutScheduled.filter { it.status == DotActivityStatus.NEEDS_ATTENTION }
            DotActivityFilter.COMPLETED -> withoutScheduled.filter { it.status == DotActivityStatus.COMPLETED }
        }
    }

    internal fun buildActivityItems(context: Context): List<DotActivityItem> {
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        val items = mutableListOf<DotActivityItem>()

        // 1. Durable tasks
        val now = System.currentTimeMillis()
        runCatching {
            LocalTasks.all(context).take(12).forEach { task ->
                val isVerifiedDone = task.steps.all {
                    it.result?.get("status")?.asString == "success" &&
                        it.result?.get("verified")?.asBoolean == true
                }
                val isExpiredOld = !task.cancelled && !isVerifiedDone && (now - task.createdAt) > STALE_TASK_AGE_MS
                val status = when {
                    task.cancelled -> DotActivityStatus.COMPLETED
                    task.steps.any { it.phase == LocalTaskPhase.RUNNING || it.phase == LocalTaskPhase.PENDING } ->
                        if (isExpiredOld) DotActivityStatus.COMPLETED else DotActivityStatus.IN_PROGRESS
                    isVerifiedDone -> DotActivityStatus.COMPLETED
                    isExpiredOld -> DotActivityStatus.COMPLETED
                    else -> DotActivityStatus.NEEDS_ATTENTION
                }
                val doneCount = task.steps.count { it.result?.get("status")?.asString == "success" }
                val labelPrefix = if (isExpiredOld) "Expired ($doneCount/${task.steps.size})" else "$doneCount/${task.steps.size} steps"
                items += DotActivityItem(
                    id = "task_${task.id}",
                    title = task.title.ifBlank { "ISHA Task" },
                    subtitle = "$labelPrefix • ${fmt.format(Date(task.createdAt))}",
                    status = status,
                    timestamp = task.createdAt,
                    source = "Task"
                )
            }
        }

        // 2. Scheduled WhatsApp / SMS messages
        runCatching {
            ScheduledActions.all(context).take(12).forEach { act ->
                val status = when (act.status) {
                    ScheduledActionStatus.SCHEDULED -> DotActivityStatus.SCHEDULED
                    ScheduledActionStatus.BLOCKED_SCREEN_LOCKED,
                    ScheduledActionStatus.BLOCKED_PREFLIGHT,
                    ScheduledActionStatus.FAILED -> DotActivityStatus.NEEDS_ATTENTION
                    ScheduledActionStatus.SENT,
                    ScheduledActionStatus.CANCELLED -> DotActivityStatus.COMPLETED
                }
                val sub = when (act.status) {
                    ScheduledActionStatus.SCHEDULED -> "${act.channel.name} to ${act.resolvedName} • ${fmt.format(Date(act.dueMillis))}"
                    ScheduledActionStatus.SENT -> "Sent to ${act.resolvedName} (${act.channel.name})"
                    ScheduledActionStatus.CANCELLED -> "Cancelled (${act.resolvedName})"
                    else -> act.lastStatusReason.ifBlank { "${act.status.name}: ${act.resolvedName}" }
                }
                items += DotActivityItem(
                    id = "sched_${act.id}",
                    title = act.title.ifBlank { "Scheduled ${act.channel.name}" },
                    subtitle = sub,
                    status = status,
                    timestamp = act.dueMillis,
                    source = "Schedule"
                )
            }
        }

        // 3. Local reminders
        runCatching {
            LocalReminders.all(context).take(12).forEach { rem ->
                items += DotActivityItem(
                    id = "rem_${rem.id}",
                    title = rem.title,
                    subtitle = "Reminder • ${fmt.format(Date(rem.due))}",
                    status = DotActivityStatus.SCHEDULED,
                    timestamp = rem.due,
                    source = "Reminder"
                )
            }
        }

        // 4. Safe, deduplicated active notifications (last 4h, OTP/PIN/2FA redacted & filtered)
        runCatching {
            val dismissedTitles = prefs(context).getStringSet("dismissed_notifs", emptySet()).orEmpty()
            val active = IshaNotificationListenerService.getActiveNotificationsList()
                .sortedByDescending { (it["timestamp"] as? Number)?.toLong() ?: 0L }
                .filter { item ->
                    val pkg = item["package"]?.toString().orEmpty()
                    val title = item["title"]?.toString().orEmpty()
                    val text = item["text"]?.toString().orEmpty()
                    val ts = (item["timestamp"] as? Number)?.toLong() ?: now
                    val app = item["appName"]?.toString().orEmpty().ifBlank { "Notification" }
                    val safeTitle = IshaBackgroundWorkService.redactForNotification(title)
                    val cardTitle = "$app: ${safeTitle.ifBlank { "Update" }}"
                    (now - ts) <= ACTIVE_NOTIF_MAX_AGE_MS &&
                        !isSensitiveNotificationContent(title, text) &&
                        !pkg.contains("isha", ignoreCase = true) &&
                        !pkg.contains("aura", ignoreCase = true) &&
                        cardTitle !in dismissedTitles
                }
                .distinctBy { item ->
                    "${item["package"]?.toString().orEmpty()}|${item["title"]?.toString().orEmpty()}"
                }
                .take(4)
            active.forEachIndexed { idx, item ->
                val app = item["appName"]?.toString().orEmpty().ifBlank { "Notification" }
                val title = IshaBackgroundWorkService.redactForNotification(item["title"]?.toString().orEmpty())
                val body = IshaBackgroundWorkService.redactForNotification(item["text"]?.toString().orEmpty())
                if (title.isNotBlank() || body.isNotBlank()) {
                    val ts = (item["timestamp"] as? Number)?.toLong() ?: now
                    items += DotActivityItem(
                        id = "notif_${ts}_$idx",
                        title = "$app: ${title.ifBlank { "Update" }}",
                        subtitle = body.ifBlank { "Tap to review in Dot" },
                        status = DotActivityStatus.NEEDS_ATTENTION,
                        timestamp = ts,
                        source = "Alert"
                    )
                }
            }
        }

        return items.sortedByDescending { it.timestamp }
    }

    fun collectSignals(context: Context): DotSignalSnapshot {
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val bucket = when (hour) {
            in 5..11 -> "morning"
            in 12..16 -> "afternoon"
            in 17..20 -> "evening"
            else -> "night"
        }

        val agenda = runCatching { RoutineEngine.buildDailyAgendaSummary(context) }
            .getOrDefault("No pending reminders.")

        val acts = refreshActivities(context)
        val attention = acts.filter { it.status == DotActivityStatus.NEEDS_ATTENTION }
            .take(3).map { "${it.title} (${it.subtitle})" }
        val inProg = acts.filter { it.status == DotActivityStatus.IN_PROGRESS }
            .take(3).map { "${it.title}: ${it.subtitle}" }

        val now = System.currentTimeMillis()
        val safeNotifs = runCatching {
            IshaNotificationListenerService.getActiveNotificationsList()
                .sortedByDescending { (it["timestamp"] as? Number)?.toLong() ?: 0L }
                .distinctBy { "${it["package"]?.toString().orEmpty()}|${it["title"]?.toString().orEmpty()}" }
                .mapNotNull { item ->
                    val pkg = item["package"]?.toString().orEmpty()
                    val app = item["appName"]?.toString().orEmpty()
                    val title = item["title"]?.toString().orEmpty()
                    val text = item["text"]?.toString().orEmpty()
                    val ts = (item["timestamp"] as? Number)?.toLong() ?: now
                    val ageMin = ((now - ts) / 60_000L).coerceAtLeast(0L)
                    if (now - ts > ACTIVE_NOTIF_MAX_AGE_MS) return@mapNotNull null
                    if (isSensitiveNotificationContent(title, text)) return@mapNotNull null
                    if (pkg.contains("isha", ignoreCase = true) || pkg.contains("aura", ignoreCase = true)) return@mapNotNull null
                    val safeTitle = IshaBackgroundWorkService.redactForNotification(title)
                    val safeBody = IshaBackgroundWorkService.redactForNotification(text)
                    val ageLabel = if (ageMin < 60L) "${ageMin}m ago" else "${ageMin / 60L}h ago"
                    if (safeTitle.isBlank() && safeBody.isBlank()) null
                    else "$app ($ageLabel) | $safeTitle: $safeBody"
                }
                .take(3)
        }.getOrDefault(emptyList())

        val facts = runCatching { IshaMemoryManager.getAllFacts(context) }
            .getOrDefault(emptyMap())

        var battery = -1
        var charging = false
        runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val bStatus = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = bStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        }

        return DotSignalSnapshot(
            timeBucket = bucket,
            agendaSummary = agenda,
            attentionItems = attention,
            inProgressItems = inProg,
            recentAlerts = safeNotifs,
            userFacts = facts,
            batteryPercent = battery,
            isCharging = charging,
            isOnline = hasNetworkConnection(context)
        )
    }

    /**
     * Generates and posts a genuine proactive check-in based ONLY on real local device state
     * and memories. Works cleanly offline without inventing external info.
     */
    suspend fun runProactiveCheckIn(
        context: Context,
        force: Boolean = false,
        notifyIfBackgrounded: Boolean = false
    ): DotMessage? {
        val appCtx = context.applicationContext
        init(appCtx)
        val cfg = _config.value
        if (cfg.isPaused && !force) return null

        val now = System.currentTimeMillis()
        val signals = collectSignals(appCtx)

        if (!force) {
            val elapsed = now - cfg.lastPulseAtMillis
            if (cfg.lastPulseBucket == signals.timeBucket && elapsed < 3L * 60L * 60L * 1000L) {
                return null
            }
            val hasAnythingNewsworthy = signals.attentionItems.isNotEmpty() ||
                signals.recentAlerts.isNotEmpty() ||
                !signals.agendaSummary.contains("nahi hai", ignoreCase = true) ||
                (signals.batteryPercent in 1..18 && !signals.isCharging)
            if (!hasAnythingNewsworthy && elapsed < 8L * 60L * 60L * 1000L) {
                return null
            }
        }

        _isThinking.value = true
        return try {
            val salutation = runCatching { IshaMemoryManager.getResolvedSalutation(appCtx) }.getOrDefault("Boss")
            val text = if (signals.isOnline) {
                generateAiPulse(appCtx, salutation, signals) ?: buildOfflinePulse(salutation, signals)
            } else {
                buildOfflinePulse(salutation, signals)
            }

            val safeText = IshaBackgroundWorkService.redactForNotification(text).ifBlank { text }
            val pills = buildContextualQuickReplies(signals)
            val category = when (signals.timeBucket) {
                "morning" -> "Morning Briefing"
                "evening" -> "Evening Recap"
                else -> if (signals.attentionItems.isNotEmpty()) "Needs Attention" else "Check-in"
            }

            val posted = DotMessage(
                sender = DotSender.DOT,
                text = text,
                timestamp = now,
                category = category,
                quickReplies = pills,
                unread = notifyIfBackgrounded
            )

            saveMessages(appCtx, _messages.value.map { it.copy(quickReplies = emptyList()) } + posted)
            saveConfig(appCtx, _config.value.copy(lastPulseAtMillis = now, lastPulseBucket = signals.timeBucket))
            refreshActivities(appCtx)

            if (notifyIfBackgrounded && _config.value.pushEnabled && !_config.value.isPaused) {
                postDotNotification(appCtx, safeText)
            }
            posted
        } finally {
            _isThinking.value = false
        }
    }

    private suspend fun generateAiPulse(
        context: Context,
        salutation: String,
        signals: DotSignalSnapshot
    ): String? {
        return try {
            val chatService = GeminiChatService(context)
            val recentDotHistory = _messages.value.takeLast(6).map { m ->
                ChatMessage(
                    sessionId = "dot",
                    role = if (m.sender == DotSender.USER) MessageRole.USER else MessageRole.ASSISTANT,
                    text = m.text,
                    timestamp = m.timestamp
                )
            }
            val factsStr = if (signals.userFacts.isEmpty()) "None"
            else signals.userFacts.entries.take(6).joinToString("; ") { "${it.key}=${it.value}" }

            val contextPrompt = buildString {
                appendLine("Write ONE brief proactive check-in message (2-3 short conversational Roman Hinglish sentences) from ${_config.value.displayName} (female companion AI) to $salutation.")
                appendLine("Strictly use ONLY the verified device signals below. Never invent emails, weather, meetings, or facts not listed here.")
                appendLine("- Time of day: ${signals.timeBucket}")
                appendLine("- Agenda/Reminders/Scheduled: ${signals.agendaSummary}")
                if (signals.attentionItems.isNotEmpty()) {
                    appendLine("- Needs Attention: ${signals.attentionItems.joinToString("; ")}")
                }
                if (signals.inProgressItems.isNotEmpty()) {
                    appendLine("- Recent Activity: ${signals.inProgressItems.joinToString("; ")}")
                }
                if (signals.recentAlerts.isNotEmpty()) {
                    appendLine("- Active Notifications (safe preview): ${signals.recentAlerts.joinToString("; ")}")
                }
                if (signals.batteryPercent > 0) {
                    appendLine("- Battery: ${signals.batteryPercent}% (charging=${signals.isCharging})")
                }
                appendLine("- Saved preferences/facts: $factsStr")
                appendLine("GRAMMAR RULE: Tum ek female AI companion ho. Hamesha feminine verbs use karo (e.g. 'main yaad dilati hoon', 'bhejti hoon', 'bata rahi hoon'). Kabhi 'dilata/karta/batata' mat bolna.")
                appendLine("AGE ACCURACY: If a notification says '(2h ago)' or '(45m ago)', do NOT say 'abhi chal raha hai' — mention it calmly as a past/recent alert.")
                appendLine("Keep it warm, helpful, practical like a real buddy messaging, no markdown asterisks or robotic tone.")
            }

            val sysPrompt = "You are ISHA Dot, Ansh Kesharwani's sweet, helpful female AI companion. " +
                "Write concise natural Hinglish proactive check-ins addressing user as '$salutation'. " +
                "STRICTLY use feminine Hindi/Hinglish self-grammar ('karti hoon', 'dilati hoon', 'bhejti hoon' — NEVER masculine 'karta'/'dilata'). Never fabricate data."

            chatService.generateFastReply(
                prompt = contextPrompt,
                history = recentDotHistory,
                systemInstructionText = sysPrompt
            )?.takeIf { it.isNotBlank() }?.let(::enforceFemaleSelfGrammar)
        } catch (e: Exception) {
            Log.w(TAG, "AI pulse fallback to local builder: ${e.message}")
            null
        }
    }

    internal fun buildOfflinePulse(salutation: String, signals: DotSignalSnapshot): String {
        val greeting = when (signals.timeBucket) {
            "morning" -> "Good morning $salutation!"
            "afternoon" -> "Hey $salutation, afternoon check-in!"
            "evening" -> "Good evening $salutation!"
            else -> "Hey $salutation!"
        }
        val parts = mutableListOf(greeting)
        if (signals.attentionItems.isNotEmpty()) {
            parts += "Attention required: ${signals.attentionItems.first()}."
        }
        if (!signals.agendaSummary.contains("nahi hai", ignoreCase = true)) {
            parts += signals.agendaSummary
        }
        if (signals.recentAlerts.isNotEmpty()) {
            parts += "Recent alert: ${signals.recentAlerts.first()}."
        }
        if (signals.batteryPercent in 1..20 && !signals.isCharging) {
            parts += "Phone ki battery ${signals.batteryPercent}% par hai — charge lagane ka dhyan rakhna."
        }
        if (parts.size == 1) {
            parts += "Sab track par hai aur abhi koi pending reminder ya failed task nahi hai. Koi kaam ho to batao!"
        }
        if (!signals.isOnline) {
            parts += "(Abhi offline hoon, sirf local device status dikhaya hai.)"
        }
        return parts.joinToString(" ")
    }

    private fun buildContextualQuickReplies(signals: DotSignalSnapshot): List<String> {
        val pills = mutableListOf<String>()
        if (signals.attentionItems.isNotEmpty()) {
            pills += "Pending tasks dikhao"
        }
        if (!signals.agendaSummary.contains("nahi hai", ignoreCase = true)) {
            pills += "Schedule details"
        }
        if (signals.recentAlerts.isNotEmpty()) {
            pills += "Notifications summarize karo"
        }
        if (pills.size < 2) {
            pills += "Thik hai"
            pills += "Naya reminder lagao"
        }
        return pills.distinct().take(3)
    }

    /**
     * Debounced trigger when important personal/delivery notifications arrive while Notification
     * Listener is active. Strictly ignores OTP/secret notifications and paused state.
     */
    fun onExternalNotificationPosted(
        context: Context,
        pkg: String,
        appName: String,
        title: String,
        text: String,
        priority: String
    ) {
        val appCtx = context.applicationContext
        init(appCtx)
        val cfg = _config.value
        if (cfg.isPaused || !cfg.pushEnabled) return
        if (priority == IshaNotificationListenerService.PRIORITY_PROMO ||
            priority == IshaNotificationListenerService.PRIORITY_OTP ||
            priority == IshaNotificationListenerService.PRIORITY_PAYMENT
        ) {
            return
        }
        val combined = "$title $text"
        if (isSensitiveNotificationContent(title, text)) return

        val importantApp = priority == IshaNotificationListenerService.PRIORITY_PERSONAL ||
            priority == IshaNotificationListenerService.PRIORITY_DELIVERY ||
            pkg.contains("gm", ignoreCase = true) ||
            pkg.contains("mail", ignoreCase = true) ||
            pkg.contains("calendar", ignoreCase = true)
        if (!importantApp) return

        val now = System.currentTimeMillis()
        if (now - lastNotificationPulseAtMs < NOTIF_PULSE_COOLDOWN_MS) return
        lastNotificationPulseAtMs = now

        val safeTitle = IshaBackgroundWorkService.redactForNotification(title)
        val safeText = IshaBackgroundWorkService.redactForNotification(text)
        if (safeTitle.isBlank() && safeText.isBlank()) return

        refreshActivities(appCtx)
        engineScope.launch {
            runProactiveCheckIn(appCtx, force = false, notifyIfBackgrounded = !com.aura.assistant.AuraDynamicIsland.isAppInForeground)
        }
    }

    fun buildDotVoiceContext(): String {
        val recent = _messages.value.takeLast(8)
        if (recent.isEmpty()) return ""
        return recent.joinToString("\n") { msg ->
            val who = if (msg.sender == DotSender.USER) "User" else _config.value.displayName
            "$who: ${msg.text}"
        }
    }

    fun schedulePeriodicPulse(context: Context) {
        try {
            val mgr = context.getSystemService(AlarmManager::class.java) ?: return
            val intent = Intent(context.applicationContext, IshaDotPulseReceiver::class.java).apply {
                action = ACTION_PERIODIC_PULSE
            }
            val pi = PendingIntent.getBroadcast(
                context.applicationContext,
                PULSE_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val firstTrigger = System.currentTimeMillis() + PULSE_INTERVAL_MS
            mgr.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                firstTrigger,
                PULSE_INTERVAL_MS,
                pi
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to schedule periodic Dot pulse: ${e.message}")
        }
    }

    internal fun postDotNotification(context: Context, rawPreview: String) {
        if (!IshaBackgroundWorkService.hasNotificationPermission(context)) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureDotChannel(nm)

        val safePreview = IshaBackgroundWorkService.redactForNotification(rawPreview)
        if (safePreview.isBlank()) return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_dot_tab", true)
            putExtra("keep_current_session", true)
        }
        val pendingOpen = PendingIntent.getActivity(
            context,
            DOT_NOTIF_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val seenIntent = Intent(context, IshaDotActionReceiver::class.java).apply {
            action = ACTION_MARK_SEEN
        }
        val pendingSeen = PendingIntent.getBroadcast(
            context,
            DOT_NOTIF_ID + 1,
            seenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(context, IshaDotActionReceiver::class.java).apply {
            action = ACTION_PAUSE_FROM_NOTIF
        }
        val pendingPause = PendingIntent.getBroadcast(
            context,
            DOT_NOTIF_ID + 2,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = androidx.core.app.NotificationCompat.Builder(context, CHANNEL_DOT)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle("${_config.value.displayName} • ISHA")
            .setContentText(safePreview)
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(safePreview))
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pendingOpen)
            .addAction(0, "Mark seen", pendingSeen)
            .addAction(0, "Pause Dot", pendingPause)
            .build()
        nm.notify(DOT_NOTIF_ID, notif)
    }

    fun dismissNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(DOT_NOTIF_ID)
        }
    }

    private fun ensureDotChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val existing = nm.getNotificationChannel(CHANNEL_DOT)
            if (existing == null) {
                val ch = NotificationChannel(
                    CHANNEL_DOT,
                    "ISHA Dot Check-ins",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Proactive personal updates, briefings, and attention alerts from ISHA Dot."
                    setShowBadge(true)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun hasNetworkConnection(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }
}

class IshaDotPulseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != IshaDotEngine.ACTION_PERIODIC_PULSE) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                IshaDotEngine.runProactiveCheckIn(
                    context = context.applicationContext,
                    force = false,
                    notifyIfBackgrounded = true
                )
            } finally {
                pending.finish()
            }
        }
    }
}

class IshaDotActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            IshaDotEngine.ACTION_MARK_SEEN -> IshaDotEngine.markAllSeen(context)
            IshaDotEngine.ACTION_PAUSE_FROM_NOTIF -> IshaDotEngine.setPaused(context, true)
        }
    }
}
