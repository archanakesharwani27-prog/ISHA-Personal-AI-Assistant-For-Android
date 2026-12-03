package com.aura.assistant.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.aura.assistant.config.Secrets
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aura.assistant.config.ApiKeyManager
import com.aura.assistant.ui.theme.*
import kotlinx.coroutines.launch

/**
 * Dedicated API Key Entry & Management Screen for AURA.
 * Allows entering, verifying, pasting, and saving Google Gemini API keys.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IshaApiKeyScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    var currentSavedKey by remember { mutableStateOf(ApiKeyManager.getApiKey(context)) }
    var inputKey by remember { mutableStateOf(currentSavedKey) }
    var isPasswordVisible by remember { mutableStateOf(false) }

    var isValidating by remember { mutableStateOf(false) }
    var validationSuccess by remember { mutableStateOf<String?>(null) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val hasCustomKey = currentSavedKey.isNotBlank()

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = ChatGptBackground,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "ISHA API Key",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp
                        )
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = ChatGptTextPrimary
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ChatGptBackground
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(8.dp))

            // ── Glowing Header Icon ───────────────────────────────────────────
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                ChatGptAccentGreen.copy(alpha = 0.35f),
                                Color.Transparent
                            )
                        )
                    )
                    .border(1.5.dp, ChatGptAccentGreen.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Key,
                    contentDescription = null,
                    tint = ChatGptAccentGreen,
                    modifier = Modifier.size(40.dp)
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Text(
                text = "ISHA Brain Activation",
                style = AuraTypography.titleLarge.copy(
                    color = ChatGptTextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 22.sp
                )
            )

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = "Enter your API key to power ISHA's intelligence, voice duplex mode, and device automation.",
                style = AuraTypography.bodyMedium.copy(
                    color = ChatGptTextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                ),
                modifier = Modifier.padding(horizontal = 8.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            // ── Current Key Status Card ───────────────────────────────────────
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(
                                if (hasCustomKey) ChatGptAccentGreen.copy(alpha = 0.15f)
                                else AuraAmberGold.copy(alpha = 0.15f)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (hasCustomKey) Icons.Default.CheckCircle else Icons.Default.Info,
                            contentDescription = null,
                            tint = if (hasCustomKey) ChatGptAccentGreen else AuraAmberGold,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (hasCustomKey) "Custom API Key Active" else "Default System Key In Use",
                            style = AuraTypography.bodyMedium.copy(
                                color = ChatGptTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        )
                        Text(
                            text = if (hasCustomKey) ApiKeyManager.maskKey(currentSavedKey) else "Using built-in verified key",
                            style = AuraTypography.bodySmall.copy(
                                color = ChatGptTextMuted,
                                fontSize = 12.sp
                            )
                        )
                    }

                    if (hasCustomKey) {
                        TextButton(
                            onClick = {
                                ApiKeyManager.clearApiKey(context)
                                currentSavedKey = ""
                                inputKey = ""
                                validationSuccess = null
                                validationError = null
                                Toast.makeText(context, "Reverted to default key", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text(
                                text = "Reset",
                                color = AuraAlertRed,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── API Key Input Field ───────────────────────────────────────────
            OutlinedTextField(
                value = inputKey,
                onValueChange = {
                    inputKey = it
                    validationSuccess = null
                    validationError = null
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("ISHA API Key", color = ChatGptTextMuted) },
                placeholder = { Text("Paste your API key here...", color = ChatGptTextMuted) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.VpnKey,
                        contentDescription = null,
                        tint = ChatGptAccentGreen
                    )
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Paste from clipboard button
                        IconButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = clipboard?.primaryClip
                                if (clip != null && clip.itemCount > 0) {
                                    val text = clip.getItemAt(0)?.text?.toString()?.trim()
                                    if (!text.isNullOrBlank()) {
                                        inputKey = text
                                        validationSuccess = null
                                        validationError = null
                                        Toast.makeText(context, "Pasted from clipboard", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentPaste,
                                contentDescription = "Paste",
                                tint = ChatGptTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        // Toggle visibility
                        IconButton(onClick = { isPasswordVisible = !isPasswordVisible }) {
                            Icon(
                                imageVector = if (isPasswordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (isPasswordVisible) "Hide Key" else "Show Key",
                                tint = ChatGptTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        // Clear input
                        if (inputKey.isNotEmpty()) {
                            IconButton(onClick = { inputKey = "" }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear",
                                    tint = ChatGptTextMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                },
                visualTransformation = if (isPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ChatGptInputBubble,
                    unfocusedContainerColor = ChatGptInputBubble,
                    focusedBorderColor = ChatGptAccentGreen,
                    unfocusedBorderColor = ChatGptBorder,
                    focusedTextColor = ChatGptTextPrimary,
                    unfocusedTextColor = ChatGptTextPrimary,
                    cursorColor = ChatGptAccentGreen
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() })
            )

            // ── Validation Feedback Banners ───────────────────────────────────
            AnimatedVisibility(visible = validationSuccess != null) {
                Surface(
                    color = ChatGptAccentGreen.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptAccentGreen.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = ChatGptAccentGreen,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = validationSuccess ?: "",
                            style = AuraTypography.bodySmall.copy(
                                color = ChatGptAccentGreen,
                                fontWeight = FontWeight.Medium
                            )
                        )
                    }
                }
            }

            AnimatedVisibility(visible = validationError != null) {
                Surface(
                    color = AuraAlertRed.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, AuraAlertRed.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = AuraAlertRed,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = validationError ?: "",
                            style = AuraTypography.bodySmall.copy(
                                color = AuraAlertRed,
                                fontWeight = FontWeight.Medium
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // ── Save & Verify Button ──────────────────────────────────────────
            Button(
                onClick = {
                    keyboardController?.hide()
                    val keyToSave = inputKey.trim()
                    if (keyToSave.isBlank()) {
                        validationError = "Please enter an API key"
                        return@Button
                    }

                    isValidating = true
                    validationError = null
                    validationSuccess = null

                    coroutineScope.launch {
                        val result = ApiKeyManager.validateKeyOnline(keyToSave)
                        isValidating = false
                        result.onSuccess {
                            ApiKeyManager.saveApiKey(context, keyToSave)
                            currentSavedKey = keyToSave
                            validationSuccess = "✅ API Key verified with Google & saved successfully!"
                            Toast.makeText(context, "API Key updated successfully!", Toast.LENGTH_SHORT).show()
                        }.onFailure { e ->
                            validationError = e.message ?: "Verification failed"
                        }
                    }
                },
                enabled = !isValidating && inputKey.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ChatGptAccentGreen,
                    contentColor = Color.White,
                    disabledContainerColor = ChatGptCard,
                    disabledContentColor = ChatGptTextMuted
                )
            ) {
                if (isValidating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Verifying with Google...",
                        style = AuraTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Verified,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Verify & Save Key",
                        style = AuraTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            // ── Get Free API Key Card (Google AI Studio Link) ──────────────────
            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        try {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://aistudio.google.com/app/apikey")
                            )
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            Toast.makeText(context, "Could not open browser", Toast.LENGTH_SHORT).show()
                        }
                    }
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF4285F4).copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = Color(0xFF4285F4),
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Get Free API Key",
                            style = AuraTypography.bodyLarge.copy(
                                color = ChatGptTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        )
                        Text(
                            text = "Google AI Studio • 100% Free Tier",
                            style = AuraTypography.bodySmall.copy(
                                color = ChatGptTextSecondary,
                                fontSize = 12.sp
                            )
                        )
                    }

                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = "Open",
                        tint = ChatGptTextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── Groq LPU Ultra-Fast Brain (Optional / Priority #1 Fast LLM) ───
            var currentGroqKey by remember { mutableStateOf(ApiKeyManager.getGroqKey(context)) }
            var inputGroqKey by remember { mutableStateOf(currentGroqKey) }
            val hasGroq = currentGroqKey.isNotBlank() || Secrets.getActiveGroqKey(context).isNotBlank()

            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(ChatGptAccentGreen.copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Speed,
                                contentDescription = null,
                                tint = ChatGptAccentGreen,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Groq LPU Fast Brain",
                                style = AuraTypography.titleMedium.copy(
                                    color = ChatGptTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            )
                            Text(
                                text = if (hasGroq) "⚡ Active (~80ms Llama 3.3)" else "Optional (Fastest primary text brain)",
                                style = AuraTypography.bodySmall.copy(
                                    color = if (hasGroq) ChatGptAccentGreen else ChatGptTextSecondary,
                                    fontSize = 11.sp
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = inputGroqKey,
                        onValueChange = { inputGroqKey = it },
                        placeholder = { Text("gsk_...", color = ChatGptTextMuted, fontSize = 13.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ChatGptAccentGreen,
                            unfocusedBorderColor = ChatGptBorder,
                            focusedTextColor = ChatGptTextPrimary,
                            unfocusedTextColor = ChatGptTextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        if (hasGroq && currentGroqKey.isNotBlank()) {
                            TextButton(onClick = {
                                ApiKeyManager.clearGroqKey(context)
                                currentGroqKey = ""
                                inputGroqKey = ""
                                Toast.makeText(context, "Groq key cleared", Toast.LENGTH_SHORT).show()
                            }) {
                                Text("Clear", color = ChatGptTextMuted, fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (inputGroqKey.isNotBlank()) {
                                    ApiKeyManager.saveGroqKey(context, inputGroqKey.trim())
                                    currentGroqKey = inputGroqKey.trim()
                                    Toast.makeText(context, "Groq key saved! ⚡", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ChatGptAccentGreen),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Save Groq Key", fontSize = 12.sp, color = Color.Black)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // ── OpenRouter Fast Brain (Optional / Pre-Configured) ──────────────
            var currentOpenRouterKey by remember { mutableStateOf(ApiKeyManager.getOpenRouterKey(context)) }
            var inputOpenRouterKey by remember { mutableStateOf(currentOpenRouterKey) }
            val hasOpenRouter = currentOpenRouterKey.isNotBlank() || Secrets.getActiveOpenRouterKey(context).isNotBlank()

            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF6366F1).copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Bolt,
                                contentDescription = null,
                                tint = Color(0xFF818CF8),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "OpenRouter Fast Brain",
                                style = AuraTypography.titleMedium.copy(
                                    color = ChatGptTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            )
                            Text(
                                text = if (hasOpenRouter) "⚡ Active (280ms Llama 3.1)" else "Optional (Sub-second speed)",
                                style = AuraTypography.bodySmall.copy(
                                    color = if (hasOpenRouter) ChatGptAccentGreen else ChatGptTextSecondary,
                                    fontSize = 11.sp
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = inputOpenRouterKey,
                        onValueChange = { inputOpenRouterKey = it },
                        placeholder = { Text("sk-or-v1-...", color = ChatGptTextMuted, fontSize = 13.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF818CF8),
                            unfocusedBorderColor = ChatGptBorder,
                            focusedTextColor = ChatGptTextPrimary,
                            unfocusedTextColor = ChatGptTextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        if (hasOpenRouter) {
                            TextButton(onClick = {
                                ApiKeyManager.clearOpenRouterKey(context)
                                currentOpenRouterKey = ""
                                inputOpenRouterKey = ""
                                Toast.makeText(context, "OpenRouter key cleared", Toast.LENGTH_SHORT).show()
                            }) {
                                Text("Clear", color = ChatGptTextMuted, fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (inputOpenRouterKey.isNotBlank()) {
                                    ApiKeyManager.saveOpenRouterKey(context, inputOpenRouterKey.trim())
                                    currentOpenRouterKey = inputOpenRouterKey.trim()
                                    Toast.makeText(context, "OpenRouter key saved! ⚡", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6366F1)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Save Fast Key", fontSize = 12.sp, color = Color.White)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // ── NVIDIA NIM API Key (Optional) ──────────────────────────────────
            var currentNvidiaKey by remember { mutableStateOf(ApiKeyManager.getNvidiaKey(context)) }
            var inputNvidiaKey by remember { mutableStateOf(currentNvidiaKey) }
            val hasNvidia = currentNvidiaKey.isNotBlank()

            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF76B900).copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Memory,
                                contentDescription = null,
                                tint = Color(0xFF76B900),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "NVIDIA NIM API Key",
                                style = AuraTypography.titleMedium.copy(
                                    color = ChatGptTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            )
                            Text(
                                text = if (hasNvidia) "Active (Llama 3.3 / Snippet Extractor)" else "Optional fallback & extraction engine",
                                style = AuraTypography.bodySmall.copy(
                                    color = if (hasNvidia) ChatGptAccentGreen else ChatGptTextSecondary,
                                    fontSize = 11.sp
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = inputNvidiaKey,
                        onValueChange = { inputNvidiaKey = it },
                        placeholder = { Text("nvapi-...", color = ChatGptTextMuted, fontSize = 13.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF76B900),
                            unfocusedBorderColor = ChatGptBorder,
                            focusedTextColor = ChatGptTextPrimary,
                            unfocusedTextColor = ChatGptTextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        if (hasNvidia) {
                            TextButton(onClick = {
                                ApiKeyManager.clearNvidiaKey(context)
                                currentNvidiaKey = ""
                                inputNvidiaKey = ""
                                Toast.makeText(context, "NVIDIA key cleared", Toast.LENGTH_SHORT).show()
                            }) {
                                Text("Clear", color = ChatGptTextMuted, fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (inputNvidiaKey.isNotBlank()) {
                                    ApiKeyManager.saveNvidiaKey(context, inputNvidiaKey.trim())
                                    currentNvidiaKey = inputNvidiaKey.trim()
                                    Toast.makeText(context, "NVIDIA key saved!", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF76B900)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Save NVIDIA Key", fontSize = 12.sp, color = Color.Black)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // ── Optional Caller Directory Keys (Truecaller / RapidAPI Eyecon) ──
            var currentTcToken by remember { mutableStateOf(ApiKeyManager.getTruecallerToken(context)) }
            var inputTcToken by remember { mutableStateOf(currentTcToken) }
            var currentRapidKey by remember { mutableStateOf(ApiKeyManager.getRapidApiKey(context)) }
            var inputRapidKey by remember { mutableStateOf(currentRapidKey) }

            Surface(
                color = ChatGptCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChatGptBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF3B82F6).copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.PhoneInTalk,
                                contentDescription = null,
                                tint = Color(0xFF60A5FA),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Caller ID Directory Keys (Optional)",
                                style = AuraTypography.titleMedium.copy(
                                    color = ChatGptTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            )
                            Text(
                                text = "CNAP, DoT Circle, Screen Bridge & Web Grounding work free. Add keys only for private directory lookups.",
                                style = AuraTypography.bodySmall.copy(
                                    color = ChatGptTextSecondary,
                                    fontSize = 11.sp
                                )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = inputTcToken,
                        onValueChange = { inputTcToken = it },
                        label = { Text("Truecaller Token (Optional)", color = ChatGptTextMuted, fontSize = 12.sp) },
                        placeholder = { Text("Paste installation Bearer token...", color = ChatGptTextMuted, fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF60A5FA),
                            unfocusedBorderColor = ChatGptBorder,
                            focusedTextColor = ChatGptTextPrimary,
                            unfocusedTextColor = ChatGptTextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = inputRapidKey,
                        onValueChange = { inputRapidKey = it },
                        label = { Text("RapidAPI Eyecon Key (Optional)", color = ChatGptTextMuted, fontSize = 12.sp) },
                        placeholder = { Text("Paste X-RapidAPI-Key...", color = ChatGptTextMuted, fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF60A5FA),
                            unfocusedBorderColor = ChatGptBorder,
                            focusedTextColor = ChatGptTextPrimary,
                            unfocusedTextColor = ChatGptTextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        if (currentTcToken.isNotBlank() || currentRapidKey.isNotBlank()) {
                            TextButton(onClick = {
                                ApiKeyManager.clearTruecallerToken(context)
                                ApiKeyManager.clearRapidApiKey(context)
                                currentTcToken = ""
                                inputTcToken = ""
                                currentRapidKey = ""
                                inputRapidKey = ""
                                Toast.makeText(context, "Caller directory keys cleared", Toast.LENGTH_SHORT).show()
                            }) {
                                Text("Clear", color = ChatGptTextMuted, fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (inputTcToken.isNotBlank()) {
                                    ApiKeyManager.saveTruecallerToken(context, inputTcToken)
                                    currentTcToken = ApiKeyManager.getTruecallerToken(context)
                                }
                                if (inputRapidKey.isNotBlank()) {
                                    ApiKeyManager.saveRapidApiKey(context, inputRapidKey)
                                    currentRapidKey = ApiKeyManager.getRapidApiKey(context)
                                }
                                Toast.makeText(context, "Directory settings saved", Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3B82F6)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Save Directory Keys", fontSize = 12.sp, color = Color.White)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // ── Step-by-Step Instructions ─────────────────────────────────────
            Surface(
                color = ChatGptSidebar,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Quick Setup Guide:",
                        style = AuraTypography.titleMedium.copy(
                            color = ChatGptTextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "1. Tap above to open Google AI Studio\n2. Sign in with any Google account\n3. Click 'Create API key'\n4. Copy and paste it here & tap 'Verify & Save'",
                        style = AuraTypography.bodySmall.copy(
                            color = ChatGptTextMuted,
                            fontSize = 12.sp,
                            lineHeight = 18.sp
                        )
                    )
                }
            }
        }
    }
}

@Composable
fun AuraApiKeyScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) = IshaApiKeyScreen(
    onBack = onBack,
    modifier = modifier
)

