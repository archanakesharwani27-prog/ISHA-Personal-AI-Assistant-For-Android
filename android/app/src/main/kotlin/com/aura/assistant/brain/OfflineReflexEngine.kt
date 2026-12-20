package com.aura.assistant.brain

import android.content.Context
import com.aura.assistant.ai.IshaCallerLookupEngine
import com.aura.assistant.ai.IshaContactMemoryManager
import com.aura.assistant.execution.ExecutionEngine
import com.aura.assistant.execution.LocalCommandPlan
import com.google.gson.JsonObject
import java.util.regex.Pattern

data class OfflineReflexResult(
    val toolName: String,
    val naturalResponse: String,
    val success: Boolean,
    val referenceId: String? = null
)

/**
 * High-speed, zero-latency on-device execution engine for common Android tasks.
 * Executes basic hardware, app, and system actions in <20ms completely offline
 * without invoking Gemini cloud endpoints.
 */
object OfflineReflexEngine {

    private val saveFact = Regex("""^(?:remember(?:\s+fact)?|yaad\s+rakho(?:\s+fact)?|याद\s+रखो)\s+([^=\n]{1,80})\s*=\s*(.{1,500})$""", RegexOption.IGNORE_CASE)
    private val readFact = Regex("""^(recall fact|forget fact|yaad batao|bhool jao|याद बताओ|भूल जाओ)\s+([\p{L}\p{M}\p{N}_ -]{1,80})[.!?।]?$""", RegexOption.IGNORE_CASE)

    /**
     * Synchronous blocking execution helper for legacy non-coroutine contexts.
     */
    @JvmStatic
    fun tryExecuteSync(context: Context, prompt: String, execute: Boolean = true): OfflineReflexResult? =
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            tryExecute(context, prompt, execute)
        }

    /**
     * Checks if the user prompt can be executed offline.
     * Returns an OfflineReflexResult if handled, or null if cloud LLM reasoning is required.
     * If [execute] is false, simulates success without invoking hardware actions (useful for test suites & training batches).
     */
    suspend fun tryExecute(context: Context, prompt: String, execute: Boolean = true): OfflineReflexResult? {
        if (execute && prompt.isNotBlank()) {
            com.aura.assistant.ai.IshaVoiceContextBridge.lastUserPrompt = prompt
        }
        val repairedPrompt = IshaSpeechCorrector.repairSpeechTranscript(prompt)
        val clean = IshaSpeechCorrector.normalizeForRouting(repairedPrompt).lowercase().trim()
        val memoryPrompt = prompt.trim()
        saveFact.matchEntire(memoryPrompt)?.let { match ->
            val (key, value) = match.destructured
            if (key.isBlank() || value.isBlank()) return null
            if (!execute) return OfflineReflexResult("remember_fact", "Plan ready", true)
            val result = ExecutionEngine.executeTool(context, "remember_fact", JsonObject().apply {
                addProperty("key", key.trim())
                addProperty("value", value.trim())
            })
            return OfflineReflexResult("remember_fact", result.get("message")?.asString.orEmpty(),
                result.get("verified")?.asBoolean == true)
        }
        readFact.matchEntire(memoryPrompt)?.let { match ->
            val (verb, rawKey) = match.destructured
            val forget = verb.lowercase() in setOf("forget fact", "bhool jao", "भूल जाओ")
            val tool = if (forget) "forget_fact" else "recall_memory"
            if (!execute) return OfflineReflexResult(tool, "Plan ready", true)
            val key = rawKey.trim()
            val value = com.aura.assistant.ai.IshaMemoryManager.recallMemory(context, key)
            if (!forget) {
                return OfflineReflexResult(tool, value?.let { "$key = $it" } ?: "No saved fact named '$key'.", value != null)
            }
            val result = ExecutionEngine.executeTool(context, tool, JsonObject().apply { addProperty("key", key) })
            return OfflineReflexResult(tool, result.get("message")?.asString.orEmpty(),
                result.get("verified")?.asBoolean == true)
        }

        if (execute) {
            com.aura.assistant.sync.IshaPairedRoutines.interpret(context, prompt)?.let {
                return OfflineReflexResult("run_named_routine", it.message, it.success)
            }
        }

        // Deterministic Fast Intent Classification
        val routed = IntentRouter.route(prompt)
        if (routed.type == IntentType.ATTENTION_CHECK) {
            // Use ConversationalReactionEngine for varied, natural attention-check responses
            val reaction = ConversationalReactionEngine.selectAcknowledgement(ReactionSituation.ATTENTION_CHECK)
            return OfflineReflexResult(
                toolName = "attention_check",
                naturalResponse = reaction,
                success = true
            )
        }

        // Canonical Guard: Never trigger offline reflex on complaints, questions, or problem descriptions
        if (IntentRouter.isComplaintOrProblem(clean)) return null

        val cleanEffective = resolveCommandSelfCorrection(clean)
        val headerClean = cleanEffective.substringBefore(":").substringBefore("\"").substringBefore("'").trim()
        val otherPhoneMentioned = Regex("""\b(?:phone [ab12]|dusre phone|dusra phone|other phone|second phone)\b""")
            .containsMatchIn(headerClean) || com.aura.assistant.sync.IshaDeviceRegistry.getOtherDevices().any { device ->
                matchesNamedRemoteDevice(headerClean, device)
            }
        if (!otherPhoneMentioned) {
            LocalCommandPlanner.parse(cleanEffective)?.let { steps ->
                if (!execute) return OfflineReflexResult(steps.joinToString(" + ") { it.name }, "Plan ready", true)
                val outcomes = com.aura.assistant.autonomy.LocalTasks.run(context, steps) { step ->
                    ExecutionEngine.executeTool(context, step.name, step.arguments)
                }
                val report = if (steps.size == 1) {
                    outcomes.single().second.get("message")?.asString ?: "Result unavailable."
                } else {
                    LocalCommandPlan.report(outcomes)
                }
                return OfflineReflexResult(steps.joinToString(" + ") { it.name }, report,
                    outcomes.all { it.second.get("verified")?.asBoolean == true })
            }
        }
        // Guard: Never trigger single-action offline reflex on multi-task / compound / sequential workflows!
        // Multi-task commands require Gemini LLM reasoning and multi-step execution.
        if (isCompoundOrMultiActionCommand(cleanEffective)) {
            android.util.Log.i("OfflineReflexEngine", "Multi-task compound command detected: '$prompt'. Routing to Gemini reasoning engine.")
            return null
        }

        // 0. Cross-Device Command Interceptor (e.g. "Pixel par torch jalao", "OnePlus par WhatsApp open karo", "Phone B par volume 80 karo")
        val otherDevs = com.aura.assistant.sync.IshaDeviceRegistry.getOtherDevices()
        val matches = otherDevs.filter { dev -> matchesNamedRemoteDevice(headerClean, dev) }

        if (matches.size > 1) {
            return OfflineReflexResult("dispatch_remote_command", "Boss, kaunsa phone? Use its exact name from Paired Devices.", false)
        }
        val matchedDev = matches.singleOrNull()

        val explicitNamedDeviceTarget = Regex(
            """\b(?:lava|samsung)\s+(?:par|pr|pe|mein|me|phone|device)\b|\b(?:on|via)\s+(?:the\s+|my\s+)?(?:lava|samsung)\s+(?:phone|device)\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(headerClean)
        val hasLocalPhoneRecipient = extractPhoneNumber(headerClean) != null &&
            Regex("""\b(whatsapp|whatsap|sms|call|dial|message|msg|bhej|bhejo|send)\b""").containsMatchIn(headerClean)
        val isGenericCross = !hasLocalPhoneRecipient && (
            headerClean.contains("dusre phone") || headerClean.contains("dusra phone") ||
            headerClean.contains("other phone") || headerClean.contains("second phone") ||
            Regex("""\bphone\s+[ab12]\b""").containsMatchIn(headerClean) ||
            explicitNamedDeviceTarget
        )

        val isCrossDevice = matchedDev != null || isGenericCross
        if (isCrossDevice) {
            val targetQuery = matchedDev?.deviceAlias
                ?: com.aura.assistant.sync.IshaDeviceRegistry.resolveTargetDevice(clean)?.deviceAlias
                ?: when {
                    Regex("""\b(?:phone\s+[a1]|lava)\b""").containsMatchIn(clean) -> "Phone A"
                    Regex("""\b(?:phone\s+[b2]|samsung)\b""").containsMatchIn(clean) -> "Phone B"
                    else -> "other"
                }

            // Robust NLP action prompt extraction: strip target device references cleanly
            var s = clean
            matchedDev?.let { dev ->
                s = s.replace(dev.deviceAlias.lowercase(), " ")
                     .replace(dev.model.lowercase(), " ")
                     .replace(dev.manufacturer.lowercase(), " ")
            }
            s = s.replace(Regex("""\b(?:phone\s+[ab12]|lava|samsung|dusre phone|dusra phone|wale phone|wala phone|yaani)\b"""), " ")
                 .trim()

            // Remove leading prepositions (e.g. "par ", "pe ", "mein ", "me ", "on ", "pr ")
            val actionPrompt = s.replace(Regex("""^(par|pr|pe|on|mein|me)\s+""", RegexOption.IGNORE_CASE), "").trim()

            if (execute) {
                val (action, params) = when {
                    actionPrompt.contains("whatsapp") -> "open_app" to mapOf("app_name" to "WhatsApp", "package_name" to "com.whatsapp")
                    actionPrompt.contains("torch") || actionPrompt.contains("flashlight") -> {
                        val turnOn = !(actionPrompt.contains("off") || actionPrompt.contains("band"))
                        "toggle_flashlight" to mapOf("state" to if (turnOn) "on" else "off")
                    }
                    actionPrompt.contains("volume") -> {
                        val num = Regex("[0-9]+").find(actionPrompt)?.value?.toIntOrNull() ?: 50
                        "set_volume" to mapOf("level" to num)
                    }
                    actionPrompt.contains("youtube") || actionPrompt.contains("song") || actionPrompt.contains("play") || actionPrompt.contains("video") || actionPrompt.contains("gaana") -> {
                        val urlRegex = Regex("""https?://[^\s]+""")
                        val url = urlRegex.find(actionPrompt)?.value ?: ""
                        "play_youtube" to mapOf("query" to actionPrompt, "url" to url)
                    }
                    actionPrompt.contains("siren") -> {
                        val isOff = actionPrompt.contains("band") || actionPrompt.contains("off") || actionPrompt.contains("roko") || actionPrompt.contains("stop")
                        (if (isOff) "stop_siren" else "play_siren") to emptyMap<String, Any>()
                    }
                    actionPrompt.contains("hotspot") -> {
                        val isOff = actionPrompt.contains("band") || actionPrompt.contains("off")
                        "toggle_hotspot" to mapOf("enable" to !isOff)
                    }
                    actionPrompt.contains("unlock") -> "unlock_device" to emptyMap<String, Any>()
                    actionPrompt.contains("lock") || actionPrompt.contains("band karo") -> {
                        "lock_device" to emptyMap<String, Any>()
                    }
                    else -> "generic_command" to mapOf("prompt" to actionPrompt)
                }

                val res = com.aura.assistant.sync.IshaCrossDeviceBridge.dispatchRemoteCommand(
                    context = context,
                    targetDeviceQuery = targetQuery,
                    action = action,
                    params = params,
                    rawPrompt = actionPrompt
                )
                return OfflineReflexResult("dispatch_remote_command", res.message, res.success)
            } else {
                return OfflineReflexResult("dispatch_remote_command", "$targetQuery par task bhej diya gaya hai Boss!", true)
            }
        }

        // 1. Flashlight / Torch (Requires explicit action verb or direct noun)
        val isTorchMention = cleanEffective.contains("torch") || cleanEffective.contains("flashlight") || cleanEffective.contains("flash light")
        val isTorchAction = cleanEffective.contains("on") || cleanEffective.contains("chalu") || cleanEffective.contains("jala") ||
                            cleanEffective.contains("chala") || cleanEffective.contains("khol") || cleanEffective.contains("start") ||
                            cleanEffective.contains("band") || cleanEffective.contains("off") || cleanEffective.contains("bujha") ||
                            cleanEffective.contains("rok") || cleanEffective.contains("krdo") || cleanEffective.contains("kardo")
        val isTorchExact = cleanEffective == "torch" || cleanEffective == "flashlight" || cleanEffective == "flash light" || cleanEffective == "torch light"
        val isTorchCommand = isTorchMention && (isTorchAction || isTorchExact)
        if (isTorchCommand) {
            val isOff = cleanEffective.contains("band") || cleanEffective.contains("off") || cleanEffective.contains("bujha") || cleanEffective.contains("rok")
            val args = JsonObject().apply { addProperty("enable", !isOff) }
            val result = if (execute) ExecutionEngine.executeTool(context, "toggle_flashlight", args) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("toggle_flashlight", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            // ConversationalReactionEngine: natural personality variety on success/failure
            val resp = if (success) {
                val reaction = ConversationalReactionEngine.selectAcknowledgement(ReactionSituation.SUCCESS)
                val detail = if (!isOff) "Torch chala di Boss! 🔦" else "Torch band kar di Boss!"
                "$detail ${reaction}"
            } else {
                ConversationalReactionEngine.selectAcknowledgement(ReactionSituation.FAILURE)
            }
            return OfflineReflexResult("toggle_flashlight", resp, success)
        }

        // 1b. Screen Unlock / Wake / Lock Reflex
        val isUnlockCmd = clean.contains("unlock") || clean.contains("screen on") || clean.contains("screen jalao") ||
                          clean.contains("lock kholo") || clean.contains("lock open") || clean.contains("screen wake") ||
                          clean.contains("wake screen") || clean.contains("screen jagao")
        if (isUnlockCmd && !isCrossDevice) {
            val pinMatch = Regex("""\b\d{4,6}\b""").find(clean)?.value
            val patMatch = Regex("""pattern\s*([0-9,\s-]+)""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)?.trim()
            val args = JsonObject().apply {
                if (!pinMatch.isNullOrBlank()) addProperty("pin", pinMatch)
                if (!patMatch.isNullOrBlank()) addProperty("pattern", patMatch)
            }
            val result = if (execute) ExecutionEngine.executeTool(context, "unlock_device", args) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("unlock_device", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val msg = result.get("message")?.asString ?: if (success) "Phone screen wake aur unlock kar diya hai Boss! 🔓" else "Screen unlock karne me pareshani aayi."
            return OfflineReflexResult("unlock_device", msg, success)
        }

        val isLockCmd = (clean == "lock" || clean == "lock karo" || clean == "phone lock" || clean == "phone lock karo" || clean == "screen lock" || clean == "screen lock karo" || clean == "band kar do screen" || clean == "screen band karo") && !isCrossDevice
        if (isLockCmd) {
            val result = if (execute) ExecutionEngine.executeTool(context, "lock_device", JsonObject()) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("lock_device", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val msg = result.get("message")?.asString ?: if (success) "Phone screen lock kar di hai Boss! 🔒" else "Screen lock karne ke liye accessibility permission required hai."
            return OfflineReflexResult("lock_device", msg, success)
        }

        // 2. Battery Status
        if (clean.contains("battery") || clean.contains("charge kitna") || clean.contains("charging")) {
            val result = if (execute) ExecutionEngine.executeTool(context, "get_battery_status", JsonObject()) else JsonObject().apply { addProperty("battery_percent", 85); addProperty("is_charging", false); addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("get_battery_status", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val level = result.get("battery_percent")?.takeIf { it.isJsonPrimitive }?.asInt
                ?: result.get("level")?.takeIf { it.isJsonPrimitive }?.asInt
            if (level == null) {
                val fallbackMsg = result.get("message")?.asString ?: "Battery percentage read nahi ho paaya Boss."
                return OfflineReflexResult("get_battery_status", fallbackMsg, false)
            }
            val isCharging = result.get("is_charging")?.asBoolean ?: false
            val chargingText = if (isCharging) " (charger plugged in hai ⚡)" else ""
            val warning = if (level <= 20) " Kafi kam hai, please charger lagaiye!" else ""
            val resp = "Aapke phone ki battery $level% hai Boss$chargingText.$warning"
            return OfflineReflexResult("get_battery_status", resp, true)
        }

        // 3. Volume Control
        if (cleanEffective.contains("volume") || cleanEffective.contains("awaaz") || cleanEffective.contains("awaj") || cleanEffective.contains("sound")) {
            val percent = extractNumber(cleanEffective) ?: when {
                cleanEffective.contains("full") || cleanEffective.contains("max") || cleanEffective.contains("tez") -> 100
                cleanEffective.contains("mute") || cleanEffective.contains("silent") || cleanEffective.contains("band") || cleanEffective.contains("zero") -> 0
                cleanEffective.contains("aadhi") || cleanEffective.contains("half") || cleanEffective.contains("50") -> 50
                cleanEffective.contains("kam") || cleanEffective.contains("down") || cleanEffective.contains("ghata") -> 30
                cleanEffective.contains("badha") || cleanEffective.contains("up") -> 80
                else -> null
            }
            if (percent != null) {
                val args = JsonObject().apply { addProperty("percent", percent) }
                val result = if (execute) ExecutionEngine.executeTool(context, "set_volume", args) else JsonObject().apply { addProperty("status", "success") }
                if (execute && !isSuccess(result)) return OfflineReflexResult("set_volume", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
                val success = isSuccess(result)
                val resp = if (success) {
                    "Awaaz $percent% par set kar di hai Boss! 🔊"
                } else {
                    "Boss, volume change karne me pareshani aayi."
                }
                return OfflineReflexResult("set_volume", resp, success)
            }
        }

        // 4. Brightness Control
        if (cleanEffective.contains("brightness") || cleanEffective.contains("roshni") || cleanEffective.contains("screen light")) {
            val percent = extractNumber(cleanEffective) ?: when {
                cleanEffective.contains("full") || cleanEffective.contains("max") || cleanEffective.contains("tez") -> 100
                cleanEffective.contains("zero") || cleanEffective.contains("min") -> 10
                cleanEffective.contains("aadhi") || cleanEffective.contains("half") -> 50
                cleanEffective.contains("kam") || cleanEffective.contains("dim") || cleanEffective.contains("down") -> 25
                cleanEffective.contains("badha") || cleanEffective.contains("up") -> 85
                else -> null
            }
            if (percent != null) {
                val args = JsonObject().apply { addProperty("percent", percent) }
                val result = if (execute) ExecutionEngine.executeTool(context, "set_brightness", args) else JsonObject().apply { addProperty("status", "success") }
                if (execute && !isSuccess(result)) return OfflineReflexResult("set_brightness", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
                val success = isSuccess(result)
                val resp = if (success) {
                    "Screen brightness $percent% par set kar di hai Boss! ☀️"
                } else {
                    "Boss, brightness badalne ke liye system permission ki zaroorat hai."
                }
                return OfflineReflexResult("set_brightness", resp, success)
            }
        }

        // 5. WiFi Toggle — requires explicit action verbs.
        //    Queries like "wifi ka naam batao" or "wifi password kya hai" must fall through
        //    to Gemini which handles them via get_device_connectivity_and_usage.
        val isWifiQuery = cleanEffective.contains("naam") || cleanEffective.contains("name") ||
            cleanEffective.contains("password") || cleanEffective.contains("pasword") ||
            cleanEffective.contains("kya hai") || cleanEffective.contains("kaunsa") || cleanEffective.contains("kaun sa") ||
            cleanEffective.contains("kitna") || cleanEffective.contains("speed") || cleanEffective.contains("connected") ||
            (cleanEffective.contains("batao") && !cleanEffective.contains(" on") && !cleanEffective.contains("chalu"))
        val isWifiToggle = (cleanEffective.contains("wifi") || cleanEffective.contains("wi-fi")) &&
            !isWifiQuery &&
            (cleanEffective.contains(" on") || cleanEffective.startsWith("on ") || cleanEffective.contains("off") ||
             cleanEffective.contains("band") || cleanEffective.contains("chalu") || cleanEffective.contains("chalao") ||
             cleanEffective.contains("shuru") || cleanEffective.contains("toggle") ||
             cleanEffective.contains("connect") || cleanEffective.contains("disconnect") ||
             cleanEffective.contains("enable") || cleanEffective.contains("disable"))
        if (isWifiToggle) {
            val isOff = cleanEffective.contains("band") || cleanEffective.contains("off") || cleanEffective.contains("disconnect") || cleanEffective.contains("disable")
            val args = JsonObject().apply { addProperty("enable", !isOff) }
            val result = if (execute) ExecutionEngine.executeTool(context, "toggle_wifi", args) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("toggle_wifi", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val resp = if (success) {
                if (!isOff) "WiFi on kar diya hai Boss! 📶" else "WiFi band kar diya hai Boss!"
            } else {
                "Boss, WiFi setting change karne ke liye page khol rahi hoon."
            }
            return OfflineReflexResult("toggle_wifi", resp, success)
        }

        // 6. Bluetooth Toggle
        val isBtAssistantOrStatusQuery = Regex(
            """\b(assistant|gemini|earbud|earbuds|headset|headphone|headphones|tws|neckband|airpods|buds|earphone|earphones|status|connected|connect|check|batao|routing|route|audio|mic|speaker|settings?|kholo|default)\b"""
        ).containsMatchIn(cleanEffective)
        if (cleanEffective.contains("bluetooth") && !isBtAssistantOrStatusQuery) {
            val isOff = cleanEffective.contains("band") || cleanEffective.contains("off") || cleanEffective.contains("disconnect")
            val args = JsonObject().apply { addProperty("enable", !isOff) }
            val result = if (execute) ExecutionEngine.executeTool(context, "toggle_bluetooth", args) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("toggle_bluetooth", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val resp = if (success) {
                if (!isOff) "Bluetooth chalu kar diya hai Boss! ᛒ" else "Bluetooth band kar diya hai Boss!"
            } else {
                "Boss, Bluetooth toggle nahi ho saka."
            }
            return OfflineReflexResult("toggle_bluetooth", resp, success)
        }

        // 7. Hotspot Toggle
        if (clean.contains("hotspot")) {
            val isOff = clean.contains("band") || clean.contains("off")
            val args = JsonObject().apply { addProperty("enable", !isOff) }
            val result = if (execute) ExecutionEngine.executeTool(context, "toggle_hotspot", args) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("toggle_hotspot", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val resp = if (success) {
                if (!isOff) "Hotspot shuru kar diya hai Boss! 📶" else "Hotspot band kar diya hai Boss!"
            } else {
                "Boss, hotspot toggle nahi ho saka. Settings check karein."
            }
            return OfflineReflexResult("toggle_hotspot", resp, success)
        }

        // 7b. Siren Control
        if (clean.contains("siren")) {
            val isOff = clean.contains("band") || clean.contains("off") || clean.contains("roko") || clean.contains("stop")
            val toolName = if (isOff) "stop_siren" else "play_siren"
            val result = if (execute) ExecutionEngine.executeTool(context, toolName, JsonObject()) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult(toolName, result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val resp = if (!isOff) "Siren bajna shuru ho gaya hai Boss! 🚨" else "Siren band kar diya hai Boss! 🛑"
            return OfflineReflexResult(toolName, resp, success)
        }

        // 8. Screenshot
        if (clean.contains("screenshot") || clean.contains("screen shot")) {
            val result = if (execute) ExecutionEngine.executeTool(context, "take_screenshot", JsonObject()) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("take_screenshot", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val resp = if (success) {
                "Screenshot le liya hai Boss, gallery me save ho gaya! 📸"
            } else {
                "Boss, accessibility service activate honi chahiye screenshot ke liye."
            }
            return OfflineReflexResult("take_screenshot", resp, success)
        }

        // 9. Alarm Creation
        if ((cleanEffective.contains("alarm") || cleanEffective.contains("alaram")) &&
            !com.aura.assistant.autonomy.ScheduledActions.hasInvalidCalendarDate(cleanEffective)
        ) {
            val hour = extractHour(cleanEffective)
            val minute = extractMinute(cleanEffective) ?: 0
            if (hour != null) {
                val args = JsonObject().apply {
                    addProperty("hour", hour)
                    addProperty("minute", minute)
                    addProperty("message", "AURA Alarm")
                }
                val result = if (execute) ExecutionEngine.executeTool(context, "create_alarm", args) else JsonObject().apply { addProperty("status", "success") }
                if (execute && !isSuccess(result)) return OfflineReflexResult("create_alarm", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
                val success = isSuccess(result)
                val minStr = if (minute > 0) ":${minute.toString().padStart(2, '0')}" else ""
                val resp = if (success) {
                    "Kal subah $hour$minStr baje ka alarm set kar diya hai Boss! ⏰"
                } else {
                    "Boss, alarm set karne me dikkat aayi."
                }
                return OfflineReflexResult("create_alarm", resp, success)
            }
        }

        // 9b. Local Reminder Creation (deterministic save when prompt mentions remind/reminder + explicit time)
        if ((cleanEffective.contains("remind") || cleanEffective.contains("reminder") || cleanEffective.contains("yaad dila")) &&
            !cleanEffective.contains("whatsapp") && !cleanEffective.contains("delete") && !cleanEffective.contains("cancel") &&
            !com.aura.assistant.autonomy.ScheduledActions.hasInvalidCalendarDate(cleanEffective)
        ) {
            val hasExplicitInvalidClock = Regex("""\b(\d{1,2})(?::(\d{1,2}))?\s*(am|pm|baje)\b""", RegexOption.IGNORE_CASE)
                .findAll(cleanEffective)
                .any { m ->
                    val h = m.groupValues[1].toIntOrNull() ?: 99
                    val min = m.groupValues[2].toIntOrNull() ?: 0
                    val per = m.groupValues[3].lowercase()
                    h !in 0..23 || min !in 0..59 || ((per == "am" || per == "pm") && h !in 1..12)
                }
            if (hasExplicitInvalidClock) return null
            val clockMatch = Regex("""\b([01]?\d|2[0-3])(?::([0-5]\d)(?:\s*(am|pm))?|\s*(am|pm|baje))\b""", RegexOption.IGNORE_CASE).find(cleanEffective)
            if (clockMatch != null) {
                val rawHour = clockMatch.groupValues[1].toInt()
                val minute = clockMatch.groupValues[2].toIntOrNull() ?: extractMinute(clean) ?: 0
                val period = (clockMatch.groupValues[3].ifBlank { clockMatch.groupValues[4] }).lowercase()
                val wantsNight = Regex("""\b(raat|night|shaam|sham|evening)\b""").containsMatchIn(clean)
                val wantsMorning = Regex("""\b(subah|morning)\b""").containsMatchIn(clean)
                val hour24 = when (period) {
                    "am" -> rawHour % 12
                    "pm" -> (rawHour % 12) + 12
                    else -> when {
                        wantsNight && rawHour in 1..11 -> rawHour + 12
                        wantsNight && rawHour == 12 -> 0
                        wantsMorning -> rawHour % 12
                        else -> rawHour
                    }
                }
                val dueTimeStr = "${hour24.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
                val dayOffset = if (clean.contains("kal") || clean.contains("tomorrow")) 1 else 0
                val cleanTitle = prompt
                    .replace(Regex("""\b([01]?\d|2[0-3])(?::([0-5]\d))?\s*(am|pm|baje)?\b""", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("""\b(isha|aura|aaj|kal|today|tomorrow|raat|subah|shaam|sham|evening|night|par|pe|ko|ki|ka|ke|mein|me|remind|reminder|yaad dila|yaad dilana|kar|karo|do|dena|laga|lagao|set|create|add|schedule|scheduled|please|bhai)\b""", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .ifBlank { "Reminder" }
                if (!execute) return OfflineReflexResult("create_reminder", "Plan ready", true)
                val args = JsonObject().apply {
                    addProperty("title", cleanTitle)
                    addProperty("due_time", dueTimeStr)
                    addProperty("day_offset", dayOffset)
                }
                val result = ExecutionEngine.executeTool(context, "create_reminder", args)
                val ok = isSuccess(result) && result.get("verified")?.asBoolean == true
                val reminderId = result.get("reminder_id")?.asString
                val msg = result.get("message")?.asString ?: "Reminder save karne mein dikkat aayi."
                return OfflineReflexResult("create_reminder", msg, ok, reminderId)
            }
        }

        // 9c. Scheduled External WhatsApp/SMS Message or Birthday Wish
        val relTimeMatch = Regex(
            """\b(?:(?:in|after)\s+)?(\d{1,3})\s*(sec|secs|second|seconds|min|mins|minute|minutes|hr|hrs|hour|hours)\s*(?:baad|bad|mein|me)?\b""",
            RegexOption.IGNORE_CASE
        ).find(clean)
        val hasDirectScheduleCue = clean.contains("schedule") || clean.contains("shedule") || clean.contains("baad") ||
            relTimeMatch != null || (clean.contains("birthday") && clean.contains("wish"))
        val commandHeader = clean.substringBefore(":").substringBefore("\"").substringBefore("'")
        val isScheduledMsgIntent = (clean.contains("whatsapp") || clean.contains("whatsap") || clean.contains("sms") ||
            (hasDirectScheduleCue && extractPhoneNumber(prompt) != null) ||
            (clean.contains("birthday") && clean.contains("wish"))) &&
            !commandHeader.contains("remind") && !commandHeader.contains("reminder") && !commandHeader.contains("yaad dila") &&
            !commandHeader.contains("change") && !commandHeader.contains("update") && !commandHeader.contains("shift") &&
            !commandHeader.contains("reschedule") && !commandHeader.contains("kitne baje") && !commandHeader.contains("kab scheduled") &&
            !commandHeader.contains("cancel") && !commandHeader.contains("delete") && !commandHeader.contains("hatao")
        if (isScheduledMsgIntent) {
            val isMidnight = clean.contains("midnight") || clean.contains("aadhi raat") || clean.contains("12 baje") || clean.contains("12:00 am")
            val clockMatch = Regex("""\b([01]?\d|2[0-3])(?::([0-5]\d)(?:\s*(am|pm))?|\s*(am|pm|baje))\b""", RegexOption.IGNORE_CASE).find(clean)
            if (relTimeMatch != null || isMidnight || clockMatch != null) {
                val dueTimeStr = when {
                    relTimeMatch != null -> "${relTimeMatch.groupValues[1]} ${relTimeMatch.groupValues[2]}"
                    isMidnight -> "00:00"
                    else -> {
                        val rawHour = clockMatch!!.groupValues[1].toInt()
                        val minute = clockMatch.groupValues[2].toIntOrNull() ?: extractMinute(clean) ?: 0
                        val period = (clockMatch.groupValues[3].ifBlank { clockMatch.groupValues[4] }).lowercase()
                        val wantsNight = Regex("""\b(raat|night|shaam|sham|evening)\b""").containsMatchIn(clean)
                        val wantsMorning = Regex("""\b(subah|morning)\b""").containsMatchIn(clean)
                        val hour24 = when (period) {
                            "am" -> rawHour % 12
                            "pm" -> (rawHour % 12) + 12
                            else -> when {
                                wantsNight && rawHour in 1..11 -> rawHour + 12
                                wantsNight && rawHour == 12 -> 0
                                wantsMorning -> rawHour % 12
                                else -> rawHour
                            }
                        }
                        "${hour24.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
                    }
                }
                val dayOffset = if (clean.contains("kal") || clean.contains("tomorrow")) 1 else 0
                val wantsBgFallback = Regex("""\b(sms\s*fallback|fallback\s*to\s*sms|agar\s+lock\s+ho\s+to\s+sms)\b""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(clean)
                val channel = when {
                    clean.contains("whatsapp") || clean.contains("whatsap") -> "whatsapp"
                    clean.contains("sms") || clean.contains("background") || clean.contains("lock") || clean.contains("unlock") -> "sms"
                    else -> "whatsapp"
                }
                val phoneDirect = extractPhoneNumber(prompt)
                val strippedForRecipient = prompt
                    .replace(Regex("""\b(isha|aura|aaj|kal|today|tomorrow|raat|subah|shaam|sham|evening|night|midnight|aadhi raat|par|pe|whatsapp|whatsap|sms|message|msg|bhej|bhejo|bhej dena|bhejna|send|schedule|shedule|birthday|wish|happy birthday|kar|karo|dena|please|ki|mein|me|baad|after|in|sec|secs|second|seconds|min|mins|minute|minutes|hr|hrs|hour|hours|background|lock|unlock)\b""", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("""\b([01]?\d|2[0-3])(?::([0-5]\d))?\s*(am|pm|baje)?\b""", RegexOption.IGNORE_CASE), " ")
                val koMatch = Regex("""([A-Za-z][A-Za-z0-9 ]{1,25}?)\s+ko\b""", RegexOption.IGNORE_CASE).find(strippedForRecipient)
                val recipientQuery = phoneDirect ?: koMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
                val quotedMsg = Regex("""["']([^"']{2,200})["']""").find(prompt)?.groupValues?.getOrNull(1)?.trim()
                val colonMsg = Regex("""(?<!\d):\s*(?!\d{2}\b)(.{2,160})$""").find(prompt)?.groupValues?.getOrNull(1)?.trim()
                val kiMsg = Regex("""\b(?:ki|likho|likhna)\s+[:,\-]?\s*(.{3,160})$""", RegexOption.IGNORE_CASE).find(prompt)?.groupValues?.getOrNull(1)?.trim()
                val msgText = quotedMsg ?: colonMsg ?: kiMsg ?: if (clean.contains("birthday") || clean.contains("wish")) "Happy Birthday! 🎂🎉" else ""
                if (recipientQuery.isNotBlank() && msgText.isNotBlank()) {
                    if (!execute) return OfflineReflexResult("schedule_message_task", "Plan ready", true)
                    val args = JsonObject().apply {
                        if (phoneDirect != null) addProperty("phone_number", phoneDirect)
                        else addProperty("contact_name", recipientQuery)
                        addProperty("message", msgText)
                        addProperty("channel", channel)
                        addProperty("due_time", dueTimeStr)
                        addProperty("day_offset", dayOffset)
                        if (wantsBgFallback) addProperty("fallback_to_sms", true)
                        if (clean.contains("birthday")) addProperty("title", "$recipientQuery birthday wish")
                    }
                    val result = ExecutionEngine.executeTool(context, "schedule_message_task", args, recentPrompt = prompt)
                    val status = result.get("status")?.asString.orEmpty()
                    val ok = isSuccess(result) && result.get("verified")?.asBoolean == true
                    val taskId = result.get("task_id")?.asString
                    val msg = result.get("message")?.asString ?: if (status == "needs_clarification" || status == "needs_confirmation") {
                        "Confirm ya clarify karein Boss."
                    } else {
                        "Scheduled message save karne mein dikkat aayi."
                    }
                    return OfflineReflexResult("schedule_message_task", msg, ok, taskId)
                }
            }
        }

        // 10. Timer Setting
        if (clean.contains("timer")) {
            val seconds = extractTimerSeconds(clean)
            if (seconds != null && seconds > 0) {
                val args = JsonObject().apply {
                    addProperty("seconds", seconds)
                    addProperty("message", "AURA Timer")
                }
                val result = if (execute) ExecutionEngine.executeTool(context, "set_timer", args) else JsonObject().apply { addProperty("status", "success") }
                if (execute && !isSuccess(result)) return OfflineReflexResult("set_timer", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
                val success = isSuccess(result)
                val mins = seconds / 60
                val durStr = if (mins > 0) "$mins minute" else "$seconds second"
                val resp = if (success) {
                    "$durStr ka timer shuru kar diya hai Boss! ⏳"
                } else {
                    "Boss, timer set nahi ho saka."
                }
                return OfflineReflexResult("set_timer", resp, success)
            }
        }

        // 11. Open Quick Apps (Camera, Settings, YouTube, WhatsApp, Chrome, Gallery)
        val hasNavOrDeepIntent = Regex("""\b(navigate|navigation|route|rasta|direction|directions|search|reels|story|dm|ke liye)\b""")
            .containsMatchIn(clean)
        val isOpenAppCmd = !hasNavOrDeepIntent && (
            clean.startsWith("open ") || clean.startsWith("kholo ") ||
            clean.endsWith(" kholo") || clean.endsWith(" open karo") ||
            clean.endsWith(" open krdo") || clean.contains("open karo") ||
            clean.contains("open krdo") || clean.contains("khol do")
        )
        if (isOpenAppCmd) {
            val appMap = mapOf(
                "camera" to "camera",
                "settings" to "settings",
                "setting" to "settings",
                "youtube" to "youtube",
                "whatsapp" to "whatsapp",
                "chrome" to "chrome",
                "gallery" to "gallery",
                "photos" to "photos",
                "calculator" to "calculator",
                "clock" to "clock",
                "calendar" to "calendar",
                "maps" to "maps",
                "melodify" to "melodify",
                "spotify" to "spotify"
            )
            for ((key, name) in appMap) {
                if (clean.contains(key)) {
                    val args = JsonObject().apply { addProperty("app_name", name) }
                    val result = if (execute) ExecutionEngine.executeTool(context, "open_app", args) else JsonObject().apply { addProperty("status", "success") }
                    if (execute && !isSuccess(result)) return OfflineReflexResult("open_app", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
                    val success = isSuccess(result)
                    val resp = if (success) {
                        "${name.replaceFirstChar { it.uppercase() }} open kar diya hai Boss!"
                    } else {
                        "Boss, $name kholne me dikkat aayi."
                    }
                    return OfflineReflexResult("open_app", resp, success)
                }
            }
        }

        // 12. Toggle Incoming Message Announcements (Read messages on arrival)
        val isMsgSpeakCmd = (clean.contains("message") || clean.contains("msg")) &&
                (clean.contains("padh") || clean.contains("read") || clean.contains("bol") || clean.contains("sunao") || clean.contains("announce") || clean.contains("speak"))
        if (isMsgSpeakCmd) {
            val isOff = clean.contains("band") || clean.contains("off") || clean.contains("mat") || clean.contains("stop") || clean.contains("mute")
            val args = JsonObject().apply { addProperty("enable", !isOff) }
            val result = if (execute) ExecutionEngine.executeTool(context, "toggle_message_announcements", args) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("toggle_message_announcements", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val success = isSuccess(result)
            val resp = if (success) {
                if (isOff) "Incoming message announcements band kar diye hain Boss! Ab message aane par main shant rahungi. 🔕"
                else "Incoming message announcements chalu kar diye hain Boss! Ab message aane par main bol kar sunaungi. 📢"
            } else {
                "Boss, setting update karne me dikkat aayi."
            }
            return OfflineReflexResult("toggle_message_announcements", resp, success)
        }

        // 13. Current Live Device Time & Date Check
        val isTimeQuery = (
            clean == "time" ||
            clean.startsWith("time ") ||
            clean.endsWith(" time") ||
            clean.contains("what time") ||
            clean.contains("what is the time") ||
            ((clean.contains("time") || clean.contains("samay") || clean.contains("baje") || clean.contains("ghadi")) &&
             (clean.contains("kya") || clean.contains("bata") || clean.contains("kitne") || clean.contains("dekho") || clean.contains("hua") || clean.contains("bolo") || clean.contains("batao") || clean.contains("bataiye"))) ||
            ((clean.contains("date") || clean.contains("tarikh") || clean.contains("tareekh") || clean.contains("din")) && (clean.contains("kya") || clean.contains("aaj") || clean.contains("today") || clean.contains("bata")))
        ) && !clean.contains("alarm") && !clean.contains("timer")
        if (isTimeQuery) {
            val result = if (execute) ExecutionEngine.executeTool(context, "get_current_time", JsonObject()) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("get_current_time", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val msg = result.get("message")?.asString ?: "Abhi exact time check kar liya hai Boss!"
            return OfflineReflexResult("get_current_time", msg, true)
        }

        // 14. Media Playback (Melodify, Spotify, YouTube)
        val isMediaPlay = (clean.contains("chalao") || clean.contains("play") || clean.contains("baja do") || clean.contains("chala do") || clean.contains("laga do")) &&
                          (clean.contains("melodify") || clean.contains("spotify") || clean.contains("gaana") || clean.contains("youtube") || clean.contains("music") || clean.contains("song"))
        if (isMediaPlay) {
            val explicitGaanaApp = clean.contains("gaana app") ||
                Regex("""\b(?:on|in|pe|par|pr|me|mein)\s+gaana\b|\bgaana\s+(?:app|pe|par|pr|me|mein)\b""").containsMatchIn(clean)
            val app = when {
                clean.contains("youtube") -> "YouTube"
                clean.contains("melodify") -> "Melodify"
                clean.contains("spotify") -> "Spotify"
                clean.contains("jio") || clean.contains("saavn") -> "JioSaavn"
                clean.contains("wynk") -> "Wynk"
                explicitGaanaApp -> "Gaana"
                else -> "YouTube"
            }
            val songQuery = clean
                .replace(Regex("""\b(melodify|spotify|gaana|jiosaavn|wynk|youtube|music|app|pe|par|pr|me|mein|song|gaana|chalao|play|karo|karke|kardo|dekho|do|baja|laga|shuru|please|pls|plz|merko|mereko|mujhe|jldi|jaldi|bhai|yaar|boss)\b"""), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

            if (songQuery.isNotBlank()) {
                val args = JsonObject().apply {
                    addProperty("app_name", app)
                    addProperty("query", songQuery)
                }
                val result = if (execute) ExecutionEngine.executeTool(context, "play_media", args) else JsonObject().apply { addProperty("status", "success") }
                if (execute && !isSuccess(result)) return OfflineReflexResult("play_media", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
                val success = isSuccess(result)
                val resp = if (success) "$app par \"$songQuery\" play kar rahi hoon Boss! 🎵" else "Boss, $app par gaana chalane me pareshani aayi."
                return OfflineReflexResult("play_media", resp, success)
            }
        }

        // 15. Dismiss Screen Popups / Interrupting Ads (Reflex)
        if (clean.contains("popup") || clean.contains("ad hatao") || clean.contains("skip ad") || clean.contains("dialog dismiss") || (clean.contains("hatao") && clean.contains("screen"))) {
            val result = if (execute) ExecutionEngine.executeTool(context, "dismiss_screen_popups", JsonObject()) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("dismiss_screen_popups", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val msg = result.get("message")?.asString ?: "Screen se popup hata diya gaya hai Boss!"
            return OfflineReflexResult("dismiss_screen_popups", msg, true)
        }

        // 16. Daily Briefing (Reflex) - ONLY when user explicitly asks for briefing
        if (clean.contains("briefing") || clean == "morning update" || clean.contains("aaj ka briefing") || clean.contains("daily briefing")) {
            val result = if (execute) ExecutionEngine.executeTool(context, "get_daily_briefing", JsonObject()) else JsonObject().apply { addProperty("status", "success") }
            if (execute && !isSuccess(result)) return OfflineReflexResult("get_daily_briefing", result.get("message")?.asString ?: "Action confirm nahi hua.", false)
            val msg = result.get("message")?.asString ?: "Good morning Boss! Aaj ka briefing ready hai."
            return OfflineReflexResult("get_daily_briefing", msg, true)
        }

        // 17. Caller / Unknown Number Identification Reflex (Local + CNAP + DoT + Web/Google Grounding)
        val lookupNumber = Regex("""(?<![+0-9])\+?[0-9](?:[ ()-]*[0-9]){6,16}(?![0-9])""")
            .find(prompt)?.value?.let(IshaCallerLookupEngine::normalize)
        val isBarePhonePrompt = lookupNumber != null &&
            prompt.trim().matches(Regex("""\+?[0-9][0-9 ()-]{6,17}[?.!\s]*"""))
        val hasCommsScheduleVerb = Regex("""\b(sms|whatsapp|whatsap|bhej|bhejo|send|schedule|shedule|cancel)\b""").containsMatchIn(clean)
        val isCallerIdQuery = isBarePhonePrompt || (!hasCommsScheduleVerb && (
            clean.contains("kiska") || clean.contains("kiski") || clean.contains("identify") ||
            clean.contains("spam") || clean.contains("unknown") || clean.contains("check") ||
            clean.contains("caller") || clean.contains("kaun") || clean.contains("pehechan") ||
            clean.contains("pahchan") || clean.contains("kahan se") || clean.contains("kaha se") ||
            clean.contains("owner") || clean.contains("kis ka") || clean.contains("operator") ||
            clean.contains("registered") || clean.contains("circle") || clean.contains("company") ||
            clean.contains("sim") || clean.contains("detail") || clean.contains("info") ||
            clean.contains("jankari") || clean.contains("location") || clean.contains("state") ||
            clean.contains("telemarketer")
        ))
        val isContextualFollowUp = !Regex(
            """\b(settings?|wifi|bluetooth|battery|alarm|timer|weather|mausam|volume|brightness|torch|flashlight|camera|gallery|youtube|whatsapp|chrome|instagram|open|kholo|banao|bajao)\b"""
        ).containsMatchIn(clean) && (
            clean in setOf("details", "detail", "full detail", "full details", "more details", "more info") ||
                Regex("""\b(iska|uska|is|iss|that|same|ye|yeh|number|phir se|fir se|dobara|again)\b""").containsMatchIn(clean)
        )
        if (isCallerIdQuery) {
            val effectiveLookup = lookupNumber ?: IshaCallerLookupEngine.lastQueriedNumber?.takeIf {
                clean == "details" || clean == "detail" || clean == "full detail" || clean == "phir se check karo" || clean == "dobara check karo"
                isContextualFollowUp
            }
            if (effectiveLookup != null) {
                val response = if (execute) {
                    IshaCallerLookupEngine.identifyCaller(context, effectiveLookup, manualLookup = true).summary()
                } else "Looking up caller..."
                return OfflineReflexResult("identify_caller", response, true)
            } else {
                // Check if user entered an incomplete number (e.g. 5-9 digits like 80816358)
                val incompleteDigits = Regex("""\b(\d{5,9})\b""").find(prompt)?.value
                if (incompleteDigits != null) {
                    val missing = 10 - incompleteDigits.length
                    val resp = "Boss, '$incompleteDigits' sirf ${incompleteDigits.length} digits ka number hai. Indian mobile numbers 10 digits ke hote hain (iss number me $missing digits missing hain). Please pura 10-digit number bataiye, main caller directory check karungi!"
                    return OfflineReflexResult("identify_caller", resp, false)
                }
            }
        }

        // 17b. Live Zero-Key Weather Reflex (Open-Meteo + Device Location + wttr.in + Gemini Grounding)
        if (Regex("""\b(weather|mausam|mosam|temperature|barish|forecast)\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) &&
            !clean.contains("alarm") && !clean.contains("reminder") && !clean.contains("calendar")
        ) {
            val response = if (execute) {
                com.aura.assistant.ai.IshaWeatherEngine.getLiveWeather(context, repairedPrompt.ifBlank { prompt })
            } else "Checking live weather..."
            return OfflineReflexResult("get_weather", response, true)
        }

        // 18. Truecaller Installation Token Configuration Reflex (<10ms)
        if (clean.contains("truecaller") && (clean.contains("token") || clean.contains("key") || clean.contains("save") || clean.contains("set"))) {
            val tokenMatch = Regex("""\b(?:token|key|save|hai|set|to)\s*[:=]?\s*([^\s]{15,})""", RegexOption.IGNORE_CASE).find(prompt)
                ?: Regex("""\b(a1i[a-zA-Z0-9_\-\.]{15,})\b""").find(prompt)
                ?: Regex("""\b(eyJ[a-zA-Z0-9_\-\.]{15,})\b""").find(prompt)
            if (tokenMatch != null) {
                val rawToken = tokenMatch.groupValues[1].trim().trimEnd('.', ',', ';')
                if (execute) {
                    com.aura.assistant.config.ApiKeyManager.saveTruecallerToken(context, rawToken)
                }
                return OfflineReflexResult("set_truecaller_token", "Boss, aapka Truecaller token successfully save ho gaya hai! Ab main Truecaller mein listed naam dekh sakti hoon.", true)
            }
        }

        // 18b. RapidAPI Caller ID Key Configuration Reflex (<10ms)
        if (clean.contains("rapidapi") && (clean.contains("key") || clean.contains("token") || clean.contains("save") || clean.contains("set"))) {
            val keyMatch = Regex("""\b(?:key|token|save|hai|set|to)\s*[:=]?\s*([a-zA-Z0-9_\-]{20,})""", RegexOption.IGNORE_CASE).find(prompt)
                ?: Regex("""\b([a-zA-Z0-9_\-]{30,65})\b""").find(prompt)
            if (keyMatch != null) {
                val rawKey = keyMatch.groupValues[1].trim().trimEnd('.', ',', ';')
                if (execute) {
                    com.aura.assistant.config.ApiKeyManager.saveRapidApiKey(context, rawKey)
                }
                return OfflineReflexResult("set_rapidapi_key", "Boss, aapki RapidAPI Caller ID key successfully save ho gayi hai! Ab main caller directory mein listed naam check kar sakti hoon.", true)
            }
        }

        // 19. Contact Memory Reflex (Save & Update Phone Numbers with Versioning)
        val phoneNum = extractPhoneNumber(prompt)
        val isCommsMessagePrompt = Regex("""\b(whatsapp|whatsap|sms|message|msg|bhej|bhejo|send|schedule|shedule|call|dial|email|instagram)\b""")
            .containsMatchIn(clean)
        val isDescriptiveSavedStatement = clean.contains("saved hai") || clean.contains("save hai")
        val hasContactIntent = !isCallerIdQuery && !isCommsMessagePrompt && !isDescriptiveSavedStatement &&
            (clean.contains("number") || clean.contains("no") || clean.contains("phone") || clean.contains("mobile") || clean.contains("contact")) &&
            (clean.contains("save") || clean.contains("update") || clean.contains("yaad") || clean.contains("rakh") || clean.contains("store") || clean.contains("likh") || (clean.contains("ka hai") && !clean.contains("kiska")) || (clean.contains("ki hai") && !clean.contains("kiski")))
        if (phoneNum != null && hasContactIntent) {
            val contactName = extractContactName(prompt, phoneNum)
            if (contactName.isNotBlank() && contactName.length in 2..35 && contactName.split(" ").size <= 4) {
                val updateResult = if (execute) {
                    IshaContactMemoryManager.rememberOrUpdateContact(context, contactName, phoneNum)
                } else {
                    com.aura.assistant.ai.ContactUpdateResult(contactName, phoneNum, null, false, "$contactName ka number save ho gaya hai Boss!")
                }
                return OfflineReflexResult("remember_contact", updateResult.message, true)
            }
        }

        // 18. Contact Memory Query Reflex (Retrieve Active and Previous Phone Numbers)
        val isContactQuery = (clean.contains("number") || clean.contains("no") || clean.contains("contact")) &&
                (clean.contains("kya hai") || clean.contains("batao") || clean.contains("bataiye") || clean.contains("kya tha") || clean.startsWith("what is") || clean.contains("dikhao")) &&
                phoneNum == null
        if (isContactQuery) {
            val targetName = extractContactQueryName(prompt)
            if (targetName.isNotBlank()) {
                val memoryEntry = IshaContactMemoryManager.getContactByName(context, targetName)
                if (memoryEntry != null) {
                    val isAskingOld = clean.contains("purana") || clean.contains("old") || clean.contains("pehle")
                    val resp = if (isAskingOld) {
                        if (memoryEntry.previousNumbers.isNotEmpty()) {
                            "${memoryEntry.name} ka purana number ${memoryEntry.previousNumbers.joinToString(", ")} tha Boss! (Aur active number abhi ${memoryEntry.primaryNumber} hai)."
                        } else {
                            "${memoryEntry.name} ka koi purana number record mein nahi hai Boss. Inka active number ${memoryEntry.primaryNumber} hi hai."
                        }
                    } else {
                        val historyText = if (memoryEntry.previousNumbers.isNotEmpty()) {
                            ", aur inka purana number ${memoryEntry.previousNumbers.joinToString(", ")} tha"
                        } else ""
                        "${memoryEntry.name} ka number ${memoryEntry.primaryNumber} hai Boss$historyText! 📞"
                    }
                    return OfflineReflexResult("query_contact", resp, true)
                }
            }
        }

        return null // Needs Gemini reasoning
    }

    /**
     * Safely inspects the tool result for success status, handling
     * string ("success"), integer (0), and boolean (true) formats.
     */
    fun isSuccess(result: JsonObject?): Boolean {
        if (result == null) return false
        val statusElem = result.get("status") ?: return false
        if (statusElem.isJsonPrimitive) {
            val prim = statusElem.asJsonPrimitive
            if (prim.isNumber) return prim.asInt == 0
            if (prim.isBoolean) return prim.asBoolean
            val s = prim.asString.lowercase()
            // Accept all valid non-failure statuses including when a settings screen was opened
            // (e.g. hotspot/wifi toggle that opens the settings page returns "settings_opened")
            return s == "success" || s == "ok" || s == "0" || s == "true"
                || s == "settings_opened" || s == "dispatched" || s == "completed"
        }
        return false
    }

    private fun extractNumber(text: String): Int? {
        val p = Pattern.compile("(\\d{1,3})\\s*(%|percent)?")
        val m = p.matcher(text)
        if (m.find()) {
            return m.group(1)?.toIntOrNull()?.coerceIn(0, 100)
        }
        return null
    }

    internal fun matchesNamedRemoteDevice(headerClean: String, device: com.aura.assistant.sync.IshaDeviceInfo): Boolean {
        val genericWords = setOf("phone", "device", "mobile", "android", "smartphone", "tablet", "my", "the")
        val candidates = listOf(device.deviceAlias, device.model)
            .map { it.trim().lowercase() }
            .filter { it.length >= 3 && it !in genericWords }
        if (candidates.isEmpty()) return false
        return candidates.any { token ->
            Regex("""(?<![a-z0-9])${Regex.escape(token)}(?![a-z0-9])""").containsMatchIn(headerClean)
        }
    }

    internal fun resolveCommandSelfCorrection(text: String): String {
        val pivotRegex = Regex(
            """(?:\s*(?:—|--|\.\.\.)\s*(?:nahi|na|actually|sorry|wait|oops|i\s+mean|matlab)?\s*|[,;]\s*(?:nahi|actually|sorry|i\s+mean)\s+|\s+(?:actually|sorry|i\s+mean)\s+)""",
            RegexOption.IGNORE_CASE
        )
        val matches = pivotRegex.findAll(text).toList()
        if (matches.isEmpty()) return text
        val last = matches.last()
        val left = text.substring(0, last.range.first).trim()
        val right = text.substring(last.range.last + 1).trim()
        if (right.isBlank() || left.isBlank()) return text

        val domainNouns = listOf(
            "flashlight", "torch", "volume", "awaaz", "awaj", "sound",
            "brightness", "roshni", "wifi", "bluetooth", "hotspot",
            "alarm", "timer", "reminder"
        )
        val matchedNoun = domainNouns.firstOrNull { Regex("""\b$it\b""").containsMatchIn(left) }
        val rightHasValueOrAction = Regex("""\b(on|off|band|chalu|jalao|bujhao|full|max|mute|half|kam|low|up|dim|\d{1,3})\b""")
            .containsMatchIn(right)
        return if (matchedNoun != null && !right.contains(matchedNoun) && rightHasValueOrAction) {
            val dayPrefix = if (Regex("""\b(kal|tomorrow)\b""").containsMatchIn(left) && !right.contains("kal")) "kal " else ""
            "$dayPrefix$matchedNoun $right".trim()
        } else {
            right
        }
    }

    private fun extractHour(text: String): Int? {
        val hasPmMarker = text.contains("pm") || text.contains("shaam") || text.contains("raat")
        val hasExplicitAmPm = Regex("""\b\d{1,2}(?::\d{2})?\s*(am|pm)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        // Handle "saade X" (X:30), "paune X" (X-0:15 = prev hour + 45min)
        val saadePattern = Pattern.compile("(saade|saadhe|sade)\\s*(\\d{1,2})")
        val saadeMatcher = saadePattern.matcher(text)
        if (saadeMatcher.find()) {
            var h = saadeMatcher.group(2)?.toIntOrNull() ?: return null
            if (h !in 0..23 || (hasExplicitAmPm && h !in 1..12)) return null
            if (hasPmMarker && h in 1..11) h += 12
            return h
        }
        val paPattern = Pattern.compile("(paune|paon)\\s*(\\d{1,2})")
        val paMatcher = paPattern.matcher(text)
        if (paMatcher.find()) {
            val raw = paMatcher.group(2)?.toIntOrNull() ?: return null
            if (raw !in 1..23 || (hasExplicitAmPm && raw !in 1..12)) return null
            var h = (raw - 1)
            if (hasPmMarker && h in 1..11) h += 12
            return h
        }
        val p = Pattern.compile("\\b(\\d{1,2})\\s*(baje|am|pm|:)?")
        val m = p.matcher(text)
        if (m.find()) {
            var h = m.group(1)?.toIntOrNull() ?: return null
            val period = m.group(2)?.lowercase() ?: ""
            if (h !in 0..23) return null
            if ((period == "am" || period == "pm") && h !in 1..12) return null
            if ((period == "pm" || hasPmMarker) && h in 1..11) h += 12
            if (period == "am" && h == 12) h = 0
            return h
        }
        return null
    }

    private fun extractMinute(text: String): Int? {
        // 1. Standard HH:MM colon format — "6:30", "7:45"
        val colonPattern = Pattern.compile("\\d{1,2}:(\\d{2})")
        val colonMatcher = colonPattern.matcher(text)
        if (colonMatcher.find()) {
            return colonMatcher.group(1)?.toIntOrNull()
        }

        // 2. "bajke X minute" / "bajkar X min" — "6 bajke 30 minute alarm"
        val bajkePattern = Pattern.compile("baj[a-z]*\\s+(\\d{1,2})\\s*(minute|min|mins)?")
        val bajkeMatcher = bajkePattern.matcher(text)
        if (bajkeMatcher.find()) {
            val mins = bajkeMatcher.group(1)?.toIntOrNull() ?: return null
            if (mins in 0..59) return mins
        }

        // 3. Space-separated — "6 30 alarm": second distinct number after the hour number
        //    Pattern: <hour_digits> <space> <minute_digits_0-59>
        val spacePattern = Pattern.compile("(\\d{1,2})\\s+(\\d{1,2})(?:\\s|$)")
        val spaceMatcher = spacePattern.matcher(text)
        if (spaceMatcher.find()) {
            val mins = spaceMatcher.group(2)?.toIntOrNull() ?: return null
            if (mins in 1..59) return mins  // ignore 0 (handled by default)
        }

        // 4. Hindi time-fraction words
        if (text.contains("saade") || text.contains("saadhe") || text.contains("sade") ||
            text.contains("half") || text.contains("tees")) return 30
        if (text.contains("paune") || text.contains("paon")) return 45
        if (text.contains("sawaa") || text.contains("sawa") || text.contains("quarter")) return 15

        return null
    }

    private fun extractTimerSeconds(text: String): Int? {
        val pMin = Pattern.compile("(\\d{1,3})\\s*(minute|min|m)")
        val mMin = pMin.matcher(text)
        if (mMin.find()) {
            return (mMin.group(1)?.toIntOrNull() ?: 1) * 60
        }
        val pSec = Pattern.compile("(\\d{1,3})\\s*(second|sec|s)")
        val mSec = pSec.matcher(text)
        if (mSec.find()) {
            return mSec.group(1)?.toIntOrNull() ?: 30
        }
        return null
    }

    private fun extractPhoneNumber(text: String): String? {
        val p = Pattern.compile("(?:\\+?91)?[\\s-]?([6-9]\\d{9})|\\b(\\d{10})\\b")
        val m = p.matcher(text)
        if (m.find()) {
            return m.group(1) ?: m.group(2)
        }
        return null
    }

    private fun extractContactName(text: String, phoneNumber: String): String {
        var clean = text.replace(phoneNumber, " ")
        clean = clean.replace(Regex("\\b(\\+91|91)\\b"), " ")
        clean = clean.replace(Regex("\\b(isha|aura|mobile|number|phone|contact|ka|ki|ke|ko|se|hai|mere|mera|naam|save|saved|kar|lo|karo|apne|apni|memory|mein|me|ab|naya|new|purana|update|kijiye|rakhlo|rakho|yaad|bhai|bhaiya|person|wala|wali|as|to|is|the|please)\\b", RegexOption.IGNORE_CASE), " ")
        clean = clean.replace(Regex("[^a-zA-Z\\s]"), " ")
        return clean.trim().replace(Regex("\\s+"), " ")
    }

    private fun extractContactQueryName(text: String): String {
        var clean = text.replace(Regex("\\b(isha|aura|mobile|number|phone|contact|ka|ki|ke|ko|se|hai|tha|the|kya|batao|bataiye|dikhao|bata|what|is|the|tell|me|show|details|please|purana|old|naya|new)\\b", RegexOption.IGNORE_CASE), " ")
        clean = clean.replace(Regex("[^a-zA-Z\\s]"), " ")
        return clean.trim().replace(Regex("\\s+"), " ")
    }

    /**
     * Determines whether the given prompt contains multiple tasks, sequential actions,
     * or compound chained requests that require full Gemini LLM multi-step execution.
     */
    fun isCompoundOrMultiActionCommand(cleanPrompt: String): Boolean {
        val clean = cleanPrompt.lowercase().trim()

        // Allow single-subject caller attribute questions like "iska operator aur circle kya hai"
        if (Regex("""\b(operator|company|sim|circle|owner|state|registered)\b""").containsMatchIn(clean) &&
            Regex("""\b(operator aur circle|circle aur operator|company aur circle|sim aur circle|naam aur detail)\b""").containsMatchIn(clean)
        ) {
            return false
        }

        // 1. Explicit multi-action conjunctions and sequence connectors
        val compoundConnectors = listOf(
            " aur ", " and ", " & ", " then ", " phir ", " fir ",
            " karke ", " kar ke ", " krke ", " kr ke ",
            " ke baad ", " k baad ", " after ", " along with ",
            " saath me ", " sath me ", " sath hi ", " saath hi "
        )
        if (compoundConnectors.any { clean.contains(it) }) {
            return true
        }

        // 2. Chained follow-up markers (e.g. "ye bhi bta do", "ye bhi kar do", "battery kitna charge hai ye bhi bta do")
        if (clean.contains("bhi") && (clean.contains("bta") || clean.contains("bata") || clean.contains("kar") || clean.contains("kr") || clean.contains("check") || clean.contains("dekh") || clean.contains("play"))) {
            val beforeBhi = clean.substringBefore("bhi")
            if (beforeBhi.length > 8 && (beforeBhi.contains("play") || beforeBhi.contains("on") || beforeBhi.contains("off") || beforeBhi.contains("start") || beforeBhi.contains("khol") || beforeBhi.contains("do") || beforeBhi.contains("karo") || beforeBhi.contains("krdo"))) {
                return true
            }
        }

        // 3. Comma-separated or semicolon-separated clauses
        if (clean.contains(",") || clean.contains(";")) {
            val parts = clean.split(Regex("[,;]+")).map { it.trim() }.filter { it.isNotBlank() }
            if (parts.size >= 2) {
                return true
            }
        }

        // 4. Chained screenshot workflow (e.g. "take screenshot and send it to whatsapp to this person", "screenshot whatsapp par bhej do")
        if ((clean.contains("screenshot") || clean.contains("screen shot")) &&
            (clean.contains("send") || clean.contains("bhej") || clean.contains("share") ||
             clean.contains("whatsapp") || clean.contains("kisi ko") || clean.contains("person") ||
             clean.contains("to ") || clean.contains("ko "))) {
            return true
        }

        // 5. Multiple distinct action intent domains in one prompt
        var actionDomainCount = 0
        if (clean.contains("youtube") || clean.contains("song") || clean.contains("gaana") || clean.contains("music") || clean.contains("video")) actionDomainCount++
        if (clean.contains("battery") || clean.contains("charging") || clean.contains("charge kitna")) actionDomainCount++
        if (clean.contains("dnd") || clean.contains("do not disturb")) actionDomainCount++
        if (Regex("""\b(game|app)\b""").containsMatchIn(clean)) actionDomainCount++
        if (clean.contains("torch") || clean.contains("flashlight")) actionDomainCount++
        if (clean.contains("volume") || clean.contains("awaaz") || clean.contains("sound")) actionDomainCount++
        if (clean.contains("wifi") || clean.contains("wi-fi") || clean.contains("hotspot")) actionDomainCount++
        if (clean.contains("bluetooth")) actionDomainCount++
        if (clean.contains("call") || clean.contains("phone lagao") || clean.contains("dial")) actionDomainCount++
        if (clean.contains("whatsapp") || clean.contains("message") || clean.contains("sms")) actionDomainCount++

        return actionDomainCount >= 2
    }
}
