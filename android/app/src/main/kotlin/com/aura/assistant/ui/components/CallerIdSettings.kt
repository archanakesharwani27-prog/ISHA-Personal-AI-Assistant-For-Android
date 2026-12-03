package com.aura.assistant.ui.components

import android.Manifest
import android.app.role.RoleManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aura.assistant.ai.IshaCallerLookupEngine
import com.aura.assistant.ai.IshaCallerVault
import com.aura.assistant.ai.IshaSharedCallerDirectory
import com.aura.assistant.ui.theme.*
import kotlinx.coroutines.launch

/**
 * Interactive Truecaller-style Caller ID, Spam Shield & Live Number Lookup panel inside Settings.
 */
@Composable
fun CallerIdSettings(
    themePrimary: Color,
    isCallAnnouncementEnabled: Boolean,
    onCallAnnouncementToggle: (Boolean) -> Unit,
    onOpenApiKey: () -> Unit,
    onNavigatePermissions: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var queryNumber by remember { mutableStateOf("") }
    var isLookingUp by remember { mutableStateOf(false) }
    var lookupResult by remember { mutableStateOf<IshaCallerLookupEngine.CallerIdentityResult?>(null) }

    var isCommunityEnabled by remember { mutableStateOf(IshaSettingsManager.isCommunityCallerIdEnabled(context)) }
    var isFloatingHudEnabled by remember { mutableStateOf(IshaSettingsManager.isFloatingCallerHudEnabled(context)) }
    var isAutoDeclineSpam by remember { mutableStateOf(IshaSettingsManager.isAutoDeclineSpamEnabled(context)) }
    var showSaveNameDialog by remember { mutableStateOf(false) }
    var saveNameInput by remember { mutableStateOf("") }
    var shareWithCommunity by remember { mutableStateOf(false) }

    fun triggerLookup() {
        val raw = queryNumber.trim()
        if (raw.isBlank() || isLookingUp) return
        isLookingUp = true
        scope.launch {
            lookupResult = IshaCallerLookupEngine.identifyCaller(context, raw, manualLookup = true)
            isLookingUp = false
        }
    }

    val hasCallScreeningRole = remember(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(RoleManager::class.java)
            rm?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        } else true
    }
    val hasOverlay = remember(context) { Settings.canDrawOverlays(context) }
    val hasContacts = remember(context) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }
    val hasCallLog = remember(context) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
    }
    val hasSms = remember(context) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
    }
    val hasAccessibility = com.aura.assistant.IshaAccessibilityService.instance != null
    val hasNotifAccess = com.aura.assistant.IshaNotificationListenerService.instance != null
    val hasTruecallerInstalled = remember(context) {
        runCatching { context.packageManager.getPackageInfo("com.truecaller", 0); true }.getOrDefault(false)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // ── 1. Live Number Identification Card ───────────────────────────────────
        Surface(
            color = ChatGptCard,
            shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, themePrimary.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Search, contentDescription = null, tint = themePrimary, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Check Any Phone Number",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Listed caller name, operator and telecom circle",
                    style = AuraTypography.bodySmall.copy(color = ChatGptTextSecondary, fontSize = 11.sp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = queryNumber,
                    onValueChange = { queryNumber = it },
                    placeholder = { Text("+91 98765 43210 or 1800...", color = ChatGptTextMuted, fontSize = 13.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { triggerLookup() }),
                    trailingIcon = {
                        IconButton(onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = cb?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                            if (clip.isNotBlank()) {
                                queryNumber = clip
                                Toast.makeText(context, "Number pasted", Toast.LENGTH_SHORT).show()
                            }
                        }) {
                            Icon(Icons.Default.ContentPaste, contentDescription = "Paste", tint = ChatGptTextMuted)
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = themePrimary,
                        unfocusedBorderColor = ChatGptBorder,
                        focusedTextColor = ChatGptTextPrimary,
                        unfocusedTextColor = ChatGptTextPrimary
                    )
                )

                Spacer(modifier = Modifier.height(10.dp))

                Button(
                    onClick = { triggerLookup() },
                    enabled = queryNumber.isNotBlank() && !isLookingUp,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = themePrimary)
                ) {
                    if (isLookingUp) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Identifying across live sources...", color = Color.White, fontSize = 13.sp)
                    } else {
                        Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Identify Number", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                }

                lookupResult?.let { res ->
                    Spacer(modifier = Modifier.height(14.dp))
                    val hasWebMatch = !res.webClueSummary.isNullOrBlank() || !res.businessCategory.isNullOrBlank()
                    val accent = when {
                        res.spamReported == true || res.isTelemarketer -> AuraAlertRed
                        res.name != null || hasWebMatch -> Color(0xFF3B82F6)
                        else -> Color(0xFFF59E0B)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(ChatGptSidebar)
                            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                            .padding(14.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            val headerTitle = when {
                                res.name != null -> res.name
                                res.status == "invalid" -> "Invalid Number"
                                !res.businessCategory.isNullOrBlank() -> "Public ${res.businessCategory} Match"
                                !res.webClueSummary.isNullOrBlank() -> "Public Web Match"
                                res.status == "unconfigured" -> "Caller directory not configured"
                                res.status == "unauthorized" -> "Caller directory access denied"
                                res.status == "rate_limited" -> "Caller directory limit reached"
                                res.status == "unavailable" -> "Caller directory unavailable"
                                else -> "No listed name found"
                            }
                            Text(
                                text = headerTitle,
                                style = AuraTypography.titleMedium.copy(
                                    color = ChatGptTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            Surface(
                                color = accent.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = res.source.ifBlank { "Lookup" },
                                    color = accent,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }

                        if (res.status != "invalid") {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text("Number: ${res.number}", color = ChatGptTextSecondary, fontSize = 12.sp)
                            val opLabel = res.currentOperator
                                ?: res.allottedOperator?.let {
                                    if (res.isMnpCaveated) "$it (DoT Allotted · MNP port varies)" else it
                                }
                                ?: res.reportedCarrier
                                ?: "Unknown"
                            Text("Telecom Company: $opLabel", color = ChatGptTextPrimary, fontSize = 12.sp)
                            Text("Telecom circle (series or directory): ${res.telecomCircle ?: "Unknown"}", color = ChatGptTextPrimary, fontSize = 12.sp)
                            res.businessCategory?.takeIf { it.isNotBlank() }?.let {
                                Text("Category: $it", color = Color(0xFF93C5FD), fontSize = 12.sp)
                            }
                            res.webClueSummary?.takeIf { it.isNotBlank() }?.let {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(it, color = ChatGptTextSecondary, fontSize = 11.5.sp)
                            }
                            if (res.spamReported == true || res.isTelemarketer) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = if (res.isTelemarketer) "TRAI DLT Commercial / Telemarketer Series" else "Warning: Spam reported on this number",
                                    color = AuraAlertRed,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 11.5.sp
                                )
                            }

                            if (res.name == null && res.webClueSummary.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = if (hasTruecallerInstalled)
                                        "Private unlisted numbers need Notification/Accessibility access during calls (or a Truecaller/RapidAPI token in API & Keys)."
                                    else
                                        "Private unlisted number: add a Truecaller/RapidAPI key in API & Keys for direct directory lookup.",
                                    color = ChatGptTextMuted,
                                    fontSize = 11.sp
                                )
                                if (hasTruecallerInstalled) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    OutlinedButton(
                                        onClick = {
                                            val search = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                                                type = "text/plain"
                                                setPackage("com.truecaller")
                                                putExtra(Intent.EXTRA_PROCESS_TEXT, res.number)
                                                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                                            }
                                            try {
                                                context.startActivity(search)
                                            } catch (_: android.content.ActivityNotFoundException) {
                                                Toast.makeText(context, "Truecaller search unavailable", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Check in Installed Truecaller App", fontSize = 11.5.sp, color = themePrimary)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        saveNameInput = res.name.orEmpty()
                                        showSaveNameDialog = true
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Save / Tag Name", fontSize = 11.sp, color = ChatGptTextPrimary)
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            IshaCallerVault.saveResolvedIdentity(
                                                context = context,
                                                normalizedNumber = res.number,
                                                name = res.name,
                                                source = "User Spam Report",
                                                allottedOperator = res.allottedOperator,
                                                registeredCircle = res.telecomCircle,
                                                spamReported = true,
                                                userVerified = true
                                            )
                                            IshaSharedCallerDirectory.contributeLabel(
                                                context = context,
                                                normalizedNumber = res.number,
                                                label = res.name,
                                                category = "Spam",
                                                reportSpam = true
                                            )
                                            lookupResult = res.copy(spamReported = true)
                                            Toast.makeText(context, "Marked as spam", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Report Spam", fontSize = 11.sp, color = AuraAlertRed)
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ── 2. Call Announcer & Spam Protection Toggles ──────────────────────────
        Surface(
            color = ChatGptCard,
            shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CallerToggleRow(
                    title = "Spoken Caller Name Announcer",
                    subtitle = "Speak the caller name (and number if unknown) on incoming calls",
                    checked = isCallAnnouncementEnabled,
                    tint = themePrimary,
                    onCheckedChange = onCallAnnouncementToggle
                )
                HorizontalDivider(color = ChatGptBorder)
                CallerToggleRow(
                    title = "Floating Caller ID Popup UI",
                    subtitle = "Overlay card over dialer (paused by default; voice announcement stays active)",
                    checked = isFloatingHudEnabled,
                    tint = themePrimary,
                    onCheckedChange = {
                        isFloatingHudEnabled = it
                        IshaSettingsManager.setFloatingCallerHudEnabled(context, it)
                    }
                )
                HorizontalDivider(color = ChatGptBorder)
                CallerToggleRow(
                    title = "ISHA Community Caller Directory",
                    subtitle = "Check verified public business & spam tags via Firestore",
                    checked = isCommunityEnabled,
                    tint = themePrimary,
                    onCheckedChange = {
                        isCommunityEnabled = it
                        IshaSettingsManager.setCommunityCallerIdEnabled(context, it)
                    }
                )
                HorizontalDivider(color = ChatGptBorder)
                CallerToggleRow(
                    title = "Auto-Decline Known Spam Calls",
                    subtitle = "Block calls already marked spam in Vault (off by default)",
                    checked = isAutoDeclineSpam,
                    tint = AuraAlertRed,
                    onCheckedChange = {
                        isAutoDeclineSpam = it
                        IshaSettingsManager.setAutoDeclineSpamEnabled(context, it)
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ── 3. Caller ID Permissions & Directory Keys ────────────────────────────
        Surface(
            color = ChatGptCard,
            shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Active Detection Sources",
                    style = AuraTypography.titleMedium.copy(color = ChatGptTextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                PermissionChipLine("Telecom Call Screening (CNAP)", hasCallScreeningRole)
                PermissionChipLine("Floating Caller HUD (Overlay)", hasOverlay)
                PermissionChipLine("Contacts & ISHA Memory", hasContacts)
                PermissionChipLine("Call Log Cached Names", hasCallLog)
                PermissionChipLine("SMS Merchant/UPI Clues", hasSms)
                PermissionChipLine("Notification Bridge (Truecaller/Dialer)", hasNotifAccess)
                PermissionChipLine("Accessibility Bridge (Live Popup ID)", hasAccessibility)

                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onNavigatePermissions, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text("Permissions", fontSize = 12.sp, color = ChatGptTextPrimary)
                    }
                    OutlinedButton(onClick = onOpenApiKey, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text("API & Keys", fontSize = 12.sp, color = themePrimary)
                    }
                }
                if (!hasNotifAccess) {
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }) {
                        Text("Enable Notification Access for Live Caller Banners ->", fontSize = 11.5.sp, color = themePrimary)
                    }
                }
                if (!hasAccessibility) {
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }) {
                        Text("Enable Accessibility for Truecaller Popup Capture ->", fontSize = 11.5.sp, color = themePrimary)
                    }
                }
                if (!hasOverlay) {
                    Spacer(modifier = Modifier.height(6.dp))
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }) {
                        Text("Enable Display Over Other Apps for Floating Card ->", fontSize = 11.5.sp, color = themePrimary)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }

    if (showSaveNameDialog && lookupResult != null) {
        val targetRes = lookupResult!!
        AlertDialog(
            onDismissRequest = { showSaveNameDialog = false },
            containerColor = ChatGptCard,
            title = { Text("Save Caller Identity", color = ChatGptTextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("Number: ${targetRes.number}", color = ChatGptTextSecondary, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = saveNameInput,
                        onValueChange = { saveNameInput = it },
                        placeholder = { Text("Owner or business name", color = ChatGptTextMuted) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shareWithCommunity, onCheckedChange = { shareWithCommunity = it })
                        Text("Also share as public business tag in ISHA Community", color = ChatGptTextSecondary, fontSize = 11.5.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val label = saveNameInput.trim()
                    if (IshaCallerVault.isValidCallerName(label)) {
                        scope.launch {
                            IshaCallerVault.saveResolvedIdentity(
                                context = context,
                                normalizedNumber = targetRes.number,
                                name = label,
                                source = "Saved by Boss",
                                allottedOperator = targetRes.allottedOperator,
                                registeredCircle = targetRes.telecomCircle,
                                userVerified = true
                            )
                            if (shareWithCommunity) {
                                IshaSharedCallerDirectory.contributeLabel(
                                    context = context,
                                    normalizedNumber = targetRes.number,
                                    label = label,
                                    category = "Business",
                                    reportSpam = false
                                )
                            }
                            lookupResult = targetRes.copy(name = label, source = "Saved by Boss")
                        }
                        Toast.makeText(context, "Saved to ISHA Caller Vault", Toast.LENGTH_SHORT).show()
                        showSaveNameDialog = false
                    } else {
                        Toast.makeText(context, "Enter a valid name", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Save", color = themePrimary, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showSaveNameDialog = false }) { Text("Cancel", color = ChatGptTextMuted) }
            }
        )
    }
}

@Composable
private fun CallerToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    tint: Color,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = ChatGptTextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            Text(subtitle, color = ChatGptTextSecondary, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = tint)
        )
    }
}

@Composable
private fun PermissionChipLine(label: String, granted: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
    ) {
        Icon(
            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.WarningAmber,
            contentDescription = null,
            tint = if (granted) ChatGptAccentGreen else Color(0xFFF59E0B),
            modifier = Modifier.size(15.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(label, color = ChatGptTextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Text(
            text = if (granted) "Ready" else "Needed",
            color = if (granted) ChatGptAccentGreen else Color(0xFFF59E0B),
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp
        )
    }
}
