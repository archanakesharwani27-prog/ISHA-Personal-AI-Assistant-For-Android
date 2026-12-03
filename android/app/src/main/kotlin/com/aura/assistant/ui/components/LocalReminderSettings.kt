package com.aura.assistant.ui.components

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aura.assistant.autonomy.LocalReminder
import com.aura.assistant.autonomy.LocalReminders
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

@Composable
internal fun LocalReminderSettings() {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("aura_settings", android.content.Context.MODE_PRIVATE)
    val dateFormat = remember { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT) }
    val zone = ZoneId.systemDefault()
    val notifications = context.getSystemService(android.app.NotificationManager::class.java)
    var notificationAccess by remember { mutableStateOf(notifications.areNotificationsEnabled()) }
    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationAccess = notifications.areNotificationsEnabled()
    }
    val calendarPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    var morning by remember { mutableStateOf(prefs.getBoolean("morning_calendar_enabled", false)) }
    var items by remember { mutableStateOf(LocalReminders.all(context)) }
    var selected by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(LocalDateTime.now().plusMinutes(5).format(dateFormat)) }
    var repeat by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!LocalReminders.exact(context)) Text("Android may deliver reminders after the requested time.")
        if (!notificationAccess) {
            Text("Allow notifications to receive reminders.")
            if (Build.VERSION.SDK_INT >= 33) TextButton(onClick = {
                notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }) { Text("Allow notifications") }
        }
        OutlinedTextField(title, { title = it }, label = { Text("Reminder") })
        OutlinedTextField(date, { date = it }, label = { Text("Date and time · YYYY-MM-DD HH:MM") })
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            mapOf(0 to "Once", 1 to "Daily", 7 to "Weekly").forEach { (days, label) ->
                FilterChip(selected = days == repeat, onClick = { repeat = days }, label = { Text(label) })
            }
        }
        Button(onClick = {
            val due = runCatching { LocalDateTime.parse(date, dateFormat).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            if (title.isBlank() || due == null || due <= System.currentTimeMillis()) {
                feedback = "Enter a title and a future date and time."
            } else {
                val item = LocalReminder(title = title.trim(), due = due, repeatDays = repeat)
                LocalReminders.save(context, selected?.let { item.copy(id = it) } ?: item)
                items = LocalReminders.all(context)
                selected = null
                title = ""
                feedback = "Reminder scheduled."
            }
        }) { Text(if (selected == null) "Add reminder" else "Save changes") }
        if (feedback.isNotBlank()) Text(feedback)
        items.forEach { item ->
            HorizontalDivider()
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            Text(java.time.Instant.ofEpochMilli(item.due).atZone(zone).format(dateFormat))
            Row {
                TextButton(onClick = {
                    selected = item.id
                    title = item.title
                    date = java.time.Instant.ofEpochMilli(item.due).atZone(zone).format(dateFormat)
                    repeat = item.repeatDays
                }) { Text("Edit") }
                TextButton(onClick = {
                    LocalReminders.save(context, item.copy(due = maxOf(item.due, System.currentTimeMillis()) + 600_000))
                    items = LocalReminders.all(context)
                }) { Text("Delay 10 min") }
                TextButton(onClick = {
                    LocalReminders.cancel(context, item.id)
                    if (selected == item.id) { selected = null; title = "" }
                    items = LocalReminders.all(context)
                }) { Text("Cancel") }
            }
        }
        HorizontalDivider()
        Row {
            Text("Morning calendar briefing", modifier = Modifier.weight(1f))
            Switch(checked = morning, onCheckedChange = {
                morning = it
                prefs.edit().putBoolean("morning_calendar_enabled", it).apply()
                if (it && context.checkSelfPermission(Manifest.permission.READ_CALENDAR) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) calendarPermission.launch(Manifest.permission.READ_CALENDAR)
            })
        }
    }
}
