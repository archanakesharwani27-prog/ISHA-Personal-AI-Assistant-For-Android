package com.aura.assistant.sync

import android.content.Context
import com.aura.assistant.auth.IshaAuthManager
import org.json.JSONArray
import java.util.Locale

object IshaPairedRoutines {
    private val remote = Regex("""^(.+?)\s+par\s+(.+?)\s+(?:chalao|chala do|run karo)$""", RegexOption.IGNORE_CASE)
    private val local = Regex("""^(?:run routine\s+(.+)|(.+?)\s+routine\s+(?:chalao|chala do))$""", RegexOption.IGNORE_CASE)
    private val unlock = Regex("""^(.+?)\s+(?:ko\s+)?unlock(?:\s+kar(?:o| do))?$""", RegexOption.IGNORE_CASE)
    private val followUp = Regex("""^unlock (?:kar do|karo)$""", RegexOption.IGNORE_CASE)
    private val nightMode = listOf("volume:20", "torch:off", "pause")

    private fun settings(context: Context) = context.getSharedPreferences("isha_named_routines", Context.MODE_PRIVATE)
    private fun key(name: String) = IshaAuthManager.sessionState.value.uid + ":routine:" + name.trim().lowercase(Locale.ROOT)

    fun save(context: Context, name: String, steps: List<String>) {
        require(name.isNotBlank() && name.trim().length <= 60) { "Enter a routine name of up to 60 characters." }
        require(IshaCrossDeviceBridge.validRoutine(steps)) { "Use one to eight supported steps." }
        check(settings(context).edit().putString(key(name), JSONArray(steps).toString()).commit())
    }

    private fun load(context: Context, name: String): List<String>? {
        val stored = settings(context).getString(key(name), null)
        if (stored == null) return nightMode.takeIf { name.equals("Night Mode", true) }
        return runCatching { JSONArray(stored).let { array -> List(array.length()) { array.getString(it) } } }.getOrNull()
    }

    suspend fun run(context: Context, name: String, target: String?): RemoteExecutionResult {
        val steps = load(context, name) ?: return RemoteExecutionResult(false, target.orEmpty(), "Routine '$name' is unavailable.")
        if (!target.isNullOrBlank()) return IshaCrossDeviceBridge.sendRoutine(context, target, steps)
        return IshaCrossDeviceBridge.runLocal(context, steps)
    }

    suspend fun interpret(context: Context, input: String): RemoteExecutionResult? {
        val command = input.trim().trimEnd('.', '!', '।').trim()
        if (followUp.matches(command)) {
            val target = IshaCrossDeviceBridge.lockedTarget()
                ?: return RemoteExecutionResult(false, "", "Say the paired phone name, for example 'US phone unlock kar do'.")
            return IshaCrossDeviceBridge.sendRoutine(context, target, listOf("unlock"))
        }
        local.matchEntire(command)?.let { match ->
            return run(context, match.groupValues[1].ifBlank { match.groupValues[2] }, null)
        }
        remote.matchEntire(command)?.let { match ->
            val name = match.groupValues[2]
            if (load(context, name) != null) return run(context, name, match.groupValues[1])
        }
        unlock.matchEntire(command)?.let { match ->
            val target = match.groupValues[1]
            if (IshaDeviceRegistry.getOtherDevices().any { it.deviceAlias.equals(target, true) || it.deviceName.equals(target, true) }) {
                return IshaCrossDeviceBridge.sendRoutine(context, target, listOf("unlock"))
            }
        }
        return null
    }
}
