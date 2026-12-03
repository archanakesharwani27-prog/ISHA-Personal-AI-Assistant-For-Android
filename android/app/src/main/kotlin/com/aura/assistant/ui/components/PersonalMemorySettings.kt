package com.aura.assistant.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aura.assistant.ai.IshaMemoryManager
import com.aura.assistant.auth.IshaAuthManager

@Composable
internal fun PersonalMemorySettings() {
    val context = LocalContext.current
    val profile by IshaAuthManager.sessionState.collectAsState()
    var facts by remember(profile.uid, profile.provider) {
        mutableStateOf(IshaMemoryManager.getAllFacts(context).toSortedMap())
    }
    var selected by remember(profile.uid, profile.provider) { mutableStateOf<String?>(null) }
    var value by remember(profile.uid, profile.provider) { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (facts.isEmpty()) Text("No saved facts yet. Tell ISHA what to remember.")
        facts.forEach { (key, fact) ->
            Text(key, style = MaterialTheme.typography.titleMedium)
            Text(fact)
            TextButton(onClick = { selected = key; value = fact }) { Text("Edit") }
            HorizontalDivider()
        }
    }
    selected?.let { key ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(key) },
            text = { OutlinedTextField(value, { value = it }, label = { Text("Saved value") }) },
            confirmButton = {
                TextButton(enabled = value.isNotBlank(), onClick = {
                    IshaMemoryManager.rememberFact(context, key, value)
                    facts = IshaMemoryManager.getAllFacts(context).toSortedMap()
                    selected = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = {
                    IshaMemoryManager.forgetFact(context, key)
                    facts = IshaMemoryManager.getAllFacts(context).toSortedMap()
                    selected = null
                }) { Text("Forget fact") }
            }
        )
    }
}
