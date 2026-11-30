package com.aura.assistant.ui.components

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aura.assistant.sync.IshaCrossDeviceBridge
import com.aura.assistant.sync.IshaDeviceRegistry
import com.aura.assistant.sync.IshaPairedRoutines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PairedDeviceControls() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val devices by IshaDeviceRegistry.knownDevices.collectAsState()
    val activity by IshaCrossDeviceBridge.activity.collectAsState()
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    var selected by remember { mutableStateOf<String?>(null) }
    var fingerprint by remember { mutableStateOf("") }
    var routine by remember { mutableStateOf("") }
    var steps by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val ownFingerprint = remember { runCatching { IshaCrossDeviceBridge.ownFingerprint() }.getOrDefault("Unavailable") }

    fun update(success: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                message = success
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                message = error.localizedMessage ?: "Could not update device settings."
            } finally {
                busy = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Paired Devices", style = MaterialTheme.typography.titleLarge)
        Text("Sign in to the same account. Enter the other phone’s fingerprint and approve on both phones.")
        Text("This phone’s fingerprint")
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(ownFingerprint, style = MaterialTheme.typography.bodySmall)
        }
        devices.filterNot { it.isCurrentDevice || it.deviceId == IshaDeviceRegistry.getDeviceId() }.forEach { device ->
            HorizontalDivider()
            Text(device.deviceAlias, style = MaterialTheme.typography.titleMedium)
            val lastSeen = if (device.lastSeenAt > 0) DateFormat.getDateTimeInstance().format(Date(device.lastSeenAt)) else "Unknown"
            Text("Last seen · $lastSeen")
            val approved = IshaCrossDeviceBridge.isApprovedLocally(context, device.deviceId)
            if (approved) {
                Text("Approved here · Volume, flashlight, media pause and unlock requests")
                var appLaunch by remember(device.deviceId) {
                    mutableStateOf(IshaCrossDeviceBridge.allowsAppLaunch(context, device.deviceId))
                }
                androidx.compose.material3.FilterChip(
                    selected = appLaunch,
                    onClick = {
                        appLaunch = !appLaunch
                        IshaCrossDeviceBridge.setAllowsAppLaunch(context, device.deviceId, appLaunch)
                    },
                    label = { Text("Allow this phone to open apps") }
                )
                TextButton(enabled = !busy, onClick = {
                    update("Local pairing revoked.") { IshaCrossDeviceBridge.unpair(context, device.deviceId) }
                }) { Text("Unpair") }
            } else {
                TextButton(enabled = !busy, onClick = {
                    selected = if (selected == device.deviceId) null else device.deviceId
                    fingerprint = ""
                }) { Text("Approve pairing") }
                if (selected == device.deviceId) {
                    OutlinedTextField(fingerprint, { fingerprint = it.take(128) }, label = { Text("Other phone’s fingerprint") })
                    Button(enabled = !busy && fingerprint.isNotBlank(), onClick = {
                        update("Approved here. Complete approval on the other phone.") {
                            IshaCrossDeviceBridge.approve(context, device.deviceId, fingerprint)
                            selected = null
                        }
                    }) { Text("Confirm pairing") }
                }
            }
        }

        HorizontalDivider()
        Text("Feature access", style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
            Text("Accessibility for opening apps")
        }
        TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
            Text("Notification access for media pause")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            TextButton(onClick = { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                Text("Notifications for unlock requests")
            }
        }

        HorizontalDivider()
        Text("Named routines", style = MaterialTheme.typography.titleMedium)
        Text("Night Mode is built in. Save your own routine with one action per line.")
        OutlinedTextField(routine, { routine = it.take(60) }, label = { Text("Routine name") }, singleLine = true)
        OutlinedTextField(steps, { steps = it.take(1400) }, label = { Text("Routine steps") },
            placeholder = { Text("volume:20\ntorch:off\npause\nopen:com.android.settings") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && routine.isNotBlank(), onClick = {
                update("Routine saved on this phone.") {
                    IshaPairedRoutines.save(context, routine, steps.lines().map(String::trim).filter(String::isNotBlank))
                }
            }) { Text("Save routine") }
        }
        Text("Say “US phone par Night Mode chalao” or “run routine Night Mode”.")
        if (message.isNotBlank()) Text(message)
        if (activity.isNotEmpty()) {
            HorizontalDivider()
            Text("Remote activity", style = MaterialTheme.typography.titleMedium)
            activity.forEach { Text(it, modifier = Modifier.fillMaxWidth(), maxLines = 10, overflow = TextOverflow.Ellipsis) }
        }
        Text("If a phone has been force-stopped, open ISHA on that phone to reconnect.")
    }
}
