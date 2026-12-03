package com.aura.assistant.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aura.assistant.autonomy.LocalTasks
import com.aura.assistant.execution.DurableTaskRunner
import com.aura.assistant.execution.LocalCommandPlan
import com.aura.assistant.execution.LocalTaskPhase
import com.aura.assistant.execution.SavedLocalTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun LocalTaskSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tasks by remember { mutableStateOf<List<SavedLocalTask>>(emptyList()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf("") }
    val dateFormat = remember { DateTimeFormatter.ofPattern("dd MMM HH:mm").withZone(ZoneId.systemDefault()) }
    LaunchedEffect(Unit) {
        while (true) {
            try { tasks = withContext(Dispatchers.IO) { LocalTasks.all(context) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { feedback = "Task history load nahi hui. Dobara kholein." }
            delay(1_000)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Voice aur text ke task results yahan save hote hain.")
        Text("Completed ya unconfirmed steps repeat nahi honge. Pending controls ko 5 minute ke andar resume kar sakte hain. Screen aur message steps ke liye nayi request dein.",
            style = MaterialTheme.typography.bodySmall)
        if (feedback.isNotBlank()) Text(feedback)
        if (tasks.isEmpty()) Text("Abhi koi saved task nahi hai. Chat mein phone command dein.")
        tasks.forEach { task ->
            HorizontalDivider()
            Text(task.title, style = MaterialTheme.typography.titleMedium)
            Text("${task.status()} · ${dateFormat.format(Instant.ofEpochMilli(task.createdAt))}")
            Text(LocalCommandPlan.report(task.outcomes()), style = MaterialTheme.typography.bodySmall)
            val pending = task.steps.any { it.phase == LocalTaskPhase.PENDING }
            val running = task.steps.any { it.phase == LocalTaskPhase.RUNNING }
            val canResume = !task.cancelled && !running && pending && System.currentTimeMillis() < task.expiresAt &&
                task.steps.any { it.phase == LocalTaskPhase.PENDING && it.command.name in DurableTaskRunner.resumableTools }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canResume) TextButton(enabled = busy == null, onClick = {
                    busy = task.id
                    scope.launch {
                        try { LocalTasks.resume(context, task.id); feedback = "Saved task ka status update hua." }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { feedback = "Resume interrupt hua. Status dobara check karein." }
                        finally { busy = null }
                    }
                }) { Text("Resume pending") }
                if (!task.cancelled && (pending || running)) TextButton(onClick = {
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { LocalTasks.cancel(context, task.id) } }
                            .onSuccess { feedback = "Pending steps cancel hue. Jo action shuru ho chuka hai uska result phir bhi record hoga." }
                            .onFailure { feedback = "Task cancel nahi hua. Dobara try karein." }
                    }
                }) { Text("Cancel pending") }
            }
        }
    }
}
