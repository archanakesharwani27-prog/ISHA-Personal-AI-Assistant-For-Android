package com.aura.assistant

import android.content.ContextWrapper
import com.aura.assistant.ai.ChatStreamCallback
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.ai.IshaToolRouter
import com.aura.assistant.ai.OpenRouterClient
import com.aura.assistant.autonomy.ScheduledAction
import com.aura.assistant.autonomy.ScheduledActionStatus
import com.aura.assistant.autonomy.ScheduledActions
import com.aura.assistant.autonomy.ScheduledChannel
import com.aura.assistant.brain.IntentRouter
import com.aura.assistant.brain.LocalCommandPlanner
import com.aura.assistant.brain.OfflineReflexEngine
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.ChatSession
import com.aura.assistant.data.IshaChatRepository
import com.aura.assistant.data.MessageRole
import com.aura.assistant.data.SavedTitleChoice
import com.aura.assistant.execution.ExecutionVerifier
import com.aura.assistant.security.PolicyDecision
import com.aura.assistant.security.PolicyEngine
import com.aura.assistant.tools.RiskLevel
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.concurrent.atomic.AtomicInteger

class PersonalAssistantCapabilitiesTest {

    @Test
    fun executionVerifierConfirmsDiskFilesConnectivityAndExecutionContracts() {
        val dummyContext = ContextWrapper(null)
        val tmpFile = File.createTempFile("isha_verify_test_", ".html").apply {
            writeText("<html><body>Hello Boss</body></html>", Charsets.UTF_8)
            deleteOnExit()
        }

        val fileOk = ExecutionVerifier.verify(
            dummyContext,
            "write_local_file",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("file_path", tmpFile.absolutePath)
                addProperty("file_size_bytes", tmpFile.length())
            }
        )
        assertTrue("Existing file on disk with matching byte size must verify", fileOk.verified)
        assertEquals("local_file_disk_readback", fileOk.method)

        val fileMissing = ExecutionVerifier.verify(
            dummyContext,
            "write_local_file",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("file_path", tmpFile.absolutePath + ".missing")
            }
        )
        assertFalse("Missing disk path must not verify", fileMissing.verified)

        val wifiOk = ExecutionVerifier.verify(
            dummyContext,
            "get_wifi_networks",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("wifi_enabled", true)
                addProperty("connected_ssid", "HomeWiFi")
                addProperty("message", "WiFi ON hai")
            }
        )
        assertTrue(wifiOk.verified)
        assertEquals("wifi_manager_readback", wifiOk.method)

        val connOk = ExecutionVerifier.verify(
            dummyContext,
            "get_device_connectivity_and_usage",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("wifi_name", "HomeWiFi")
                addProperty("bluetooth_active", false)
            }
        )
        assertTrue(connOk.verified)
        assertEquals("connectivity_stats_readback", connOk.method)

        val codeOk = ExecutionVerifier.verify(
            dummyContext,
            "execute_code",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("result", 42)
            }
        )
        assertTrue(codeOk.verified)
        assertEquals("js_sandbox_eval_readback", codeOk.method)
    }

    @Test
    fun policyEngineEnforcesConfidenceRecipientsAndCreativeMismatchGuards() {
        val missingRecipient = PolicyEngine.assess(
            toolName = "send_whatsapp",
            riskLevel = RiskLevel.HIGH,
            arguments = JsonObject().apply { addProperty("message", "Hi") }
        )
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, missingRecipient.decision)
        assertEquals("recipient_missing", missingRecipient.reason)
        assertTrue(missingRecipient.confidencePercent < 50)

        val ambiguousRecipient = PolicyEngine.assess(
            toolName = "make_call",
            riskLevel = RiskLevel.HIGH,
            arguments = JsonObject().apply { addProperty("contact_name", "Rahul") },
            candidateMatchCount = 2
        )
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, ambiguousRecipient.decision)
        assertEquals("recipient_ambiguous", ambiguousRecipient.reason)

        val creativeMismatch = PolicyEngine.assess(
            toolName = "send_whatsapp",
            riskLevel = RiskLevel.HIGH,
            arguments = JsonObject().apply {
                addProperty("contact_name", "Mom")
                addProperty("message", "Title draft")
            },
            recentPrompt = "Jaipur evening vlog ke 3 title ideas suggest karo"
        )
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, creativeMismatch.decision)
        assertEquals("intent_mismatch_creative_prompt", creativeMismatch.reason)
        assertEquals(20, creativeMismatch.confidencePercent)

        val lowRiskAuto = PolicyEngine.assess(
            toolName = "get_battery_status",
            riskLevel = RiskLevel.LOW
        )
        assertEquals(PolicyDecision.ALLOW_AUTOMATIC, lowRiskAuto.decision)
        assertEquals(95, lowRiskAuto.confidencePercent)
    }

    @Test
    fun routerAvoidsCommsExplosionOnDiagnosticsAndFixesLiveWebTimeQueries() {
        val batteryWifiTools = IshaToolRouter.resolveToolNamesForPrompt(
            "Meri battery kitni hai aur connected Wi-Fi ka naam check karo."
        )
        assertTrue("get_battery_status" in batteryWifiTools)
        assertTrue("get_wifi_networks" in batteryWifiTools)
        assertFalse("send_whatsapp must NOT leak via bare 'check'", "send_whatsapp" in batteryWifiTools)
        assertFalse("make_call must NOT leak via bare 'check'", "make_call" in batteryWifiTools)

        val phoneStorageTools = IshaToolRouter.resolveToolNamesForPrompt(
            "Wi-Fi on mat karo, bas mobile data aur hotspot usage check karke batao aur phone storage kitna free hai?"
        )
        assertFalse("send_whatsapp must NOT leak via 'phone storage'", "send_whatsapp" in phoneStorageTools)
        assertTrue("get_device_connectivity_and_usage" in phoneStorageTools)

        val pastRecallRouted = IshaToolRouter.resolveToolNamesForPrompt(
            "Pichhli chat mein Jaipur vlog ke liye kya title decide hua tha?\n\n[Relevant Past Conversation Context]:\n[Session: Old] Boss: \"WhatsApp message call phone battery\""
        )
        assertTrue("Cross-chat snippet keywords must be stripped before routing: $pastRecallRouted", pastRecallRouted.isEmpty())

        val jokeTools = IshaToolRouter.resolveToolNamesForPrompt("Mujhe ek funny joke sunao")
        assertTrue("Casual joke should not pull comms tools: $jokeTools", jokeTools.isEmpty())

        val wishTools = IshaToolRouter.resolveToolNamesForPrompt(
            "Raat 12 baje Samar ko WhatsApp par birthday wish kar dena"
        )
        assertTrue("schedule_message_task" in wishTools)

        assertTrue(
            "Distance/light travel duration should route to live web search",
            IntentRouter.isLiveWebInfoQuery("Mars aur Earth ke beech minimum distance aur light ko aane mein kitna time lagta hai?")
        )
        assertFalse(
            "Clock query should stay local",
            IntentRouter.isLiveWebInfoQuery("Abhi time kya hai?")
        )
    }

    @Test
    fun scheduledActionsParseMidnightPreflightLockscreenSafetyAndFollowup() {
        val baseCal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 2, 22, 15, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val midnightMs = ScheduledActions.parseDueMillis("midnight", 0, baseCal.timeInMillis)
        assertNotNull(midnightMs)
        assertTrue("Upcoming midnight must be strictly after 22:15", midnightMs!! > baseCal.timeInMillis)

        val preflightNoA11y = ScheduledActions.evaluatePreflight(
            channel = ScheduledChannel.WHATSAPP,
            hasExactAlarm = true,
            networkConnected = true,
            accessibilityActive = false,
            channelInstalledOrPermitted = true
        )
        assertFalse(preflightNoA11y.ready)
        assertTrue(preflightNoA11y.lockscreenCaveat.contains("locked", ignoreCase = true))

        val lockedResult = ScheduledActions.checkTriggerReadiness(
            channel = ScheduledChannel.WHATSAPP,
            isKeyguardLocked = true,
            accessibilityActive = true,
            networkConnected = true,
            smsPermissionGranted = true
        )
        assertEquals(ScheduledActionStatus.BLOCKED_SCREEN_LOCKED, lockedResult.first)

        val smsLockedReady = ScheduledActions.checkTriggerReadiness(
            channel = ScheduledChannel.SMS,
            isKeyguardLocked = true,
            accessibilityActive = false,
            networkConnected = false,
            smsPermissionGranted = true
        )
        assertNull("SMS with SEND_SMS permission is ready even when locked", smsLockedReady.first)

        var scheduled = ScheduledAction(
            id = "sched-1",
            title = "Samar birthday wish",
            channel = ScheduledChannel.WHATSAPP,
            recipientQuery = "Samar",
            resolvedName = "Samar Sharma",
            phoneNumber = "+919876543210",
            messageText = "Happy Birthday Samar!",
            dueMillis = System.currentTimeMillis() + 172_800_000L
        )
        val updated = ScheduledActions.handleFollowupPure(
            session = "chat-1",
            history = listOf(
                ChatMessage(
                    sessionId = "chat-1",
                    role = MessageRole.TOOL,
                    text = "Saved",
                    toolName = "schedule_message_task",
                    toolArgs = scheduled.id
                )
            ),
            request = "Samar ki wish 11:55 par kar do",
            actions = { listOf(scheduled) }
        ) { item, due ->
            assertEquals("sched-1", item.id)
            scheduled = item.copy(dueMillis = due)
            true
        }
        assertNotNull(updated)
        assertEquals("sched-1", updated!!.id)
        val check = ScheduledActions.handleFollowupPure(
            session = "chat-1",
            history = listOf(
                ChatMessage(
                    sessionId = "chat-1",
                    role = MessageRole.TOOL,
                    text = "Updated",
                    toolName = "reminder_followup",
                    toolArgs = "sched-1"
                )
            ),
            request = "Ab kitne baje scheduled hai?",
            actions = { listOf(scheduled) }
        ) { _, _ -> error("Read query must not mutate schedule") }
        assertNotNull(check)
        assertTrue(check!!.text.contains("23:55") || check.text.contains("11:55"))

        val upcomingMidnight = ScheduledActions.parseDueMillis("00:00", 0)!!
        var midnightWish = ScheduledAction(
            id = "sched-mid",
            title = "Samar Birthday Wish",
            channel = ScheduledChannel.WHATSAPP,
            recipientQuery = "Samar",
            resolvedName = "Samar",
            phoneNumber = "+919876543210",
            messageText = "Happy Birthday",
            dueMillis = upcomingMidnight
        )
        val shifted = ScheduledActions.handleFollowupPure(
            session = "chat-m",
            history = listOf(
                ChatMessage(
                    sessionId = "chat-m",
                    role = MessageRole.TOOL,
                    text = "Saved",
                    toolName = "schedule_message_task",
                    toolArgs = """{"title":"Samar Birthday Wish","phone_number":"+919876543210"}"""
                )
            ),
            request = "Birthday wish 11:55 par kar do",
            actions = { listOf(midnightWish) }
        ) { item, due ->
            midnightWish = item.copy(dueMillis = due)
            true
        }
        assertNotNull(shifted)
        val calCheck = Calendar.getInstance().apply { timeInMillis = midnightWish.dueMillis }
        assertEquals("Midnight wish moved to 11:55 must land on 23:55", 23, calCheck.get(Calendar.HOUR_OF_DAY))
        assertEquals(55, calCheck.get(Calendar.MINUTE))
    }

    @Test
    fun crossSessionSearchRanksTopicMatchesAndSkipsActiveSession() {
        val current = ChatSession(id = "cur", title = "Current Chat")
        val oldOther = ChatSession(id = "s-old", title = "Evening Ideas")
        val heritageSession = ChatSession(id = "s-her", title = "Jaipur heritage")
        val vlogSession = ChatSession(id = "s-vlog", title = "Jaipur Street Food Vlog")

        val results = IshaChatRepository.searchAcrossSessions(
            query = "Pichhli chat mein Jaipur vlog ke liye kya title decide hua tha?",
            sessionsWithMessages = listOf(
                current to listOf(
                    ChatMessage(sessionId = "cur", role = MessageRole.USER, text = "Jaipur vlog ki pichhli chat dekho")
                ),
                oldOther to listOf(
                    ChatMessage(sessionId = "s-old", role = MessageRole.USER, text = "Kuch chat ideas soch rahe hain")
                ),
                heritageSession to listOf(
                    ChatMessage(sessionId = "s-her", role = MessageRole.ASSISTANT, text = "1. Jaipur Morning Heritage Walk vlog title ideas", timestamp = 300L),
                    ChatMessage(sessionId = "s-her", role = MessageRole.ASSISTANT, text = "2. Sunrise Jaipur Heritage Walk vlog title", timestamp = 301L),
                    ChatMessage(sessionId = "s-her", role = MessageRole.ASSISTANT, text = "3. Jaipur Morning Walk vlog caption", timestamp = 302L)
                ),
                vlogSession to listOf(
                    ChatMessage(sessionId = "s-vlog", role = MessageRole.USER, text = "Jaipur evening street food vlog ke 3 titles", timestamp = 100L),
                    ChatMessage(
                        sessionId = "s-vlog",
                        role = MessageRole.USER,
                        text = "pehla wala kar do",
                        timestamp = 110L,
                        titleChoice = SavedTitleChoice("opt-1", "Jaipur Ki Raat: Street Food Ki Masti!")
                    )
                )
            ),
            excludeSessionId = "cur"
        )

        assertTrue("Must find vlog match", results.isNotEmpty())
        assertTrue("Active session must be skipped", results.none { it.contains("Current Chat") })
        assertTrue("Confirmed titleChoice across sessions must rank high: $results", results.any { it.contains("Jaipur Ki Raat") })
    }

    @Test
    fun bindLocalRecipientHonorsExplicitPhoneNumberAlongsideName() {
        val dummyContext = ContextWrapper(null)
        val args = JsonObject().apply {
            addProperty("contact_name", "ZzzUnknownFriend")
            addProperty("phone_number", "+919999900001")
        }
        val err = IshaToolRegistry.bindLocalRecipient(dummyContext, "schedule_message_task", args)
        assertNull("Explicit valid phone_number must succeed even when contact_name wasn't in Contacts", err)
        assertEquals("+919999900001", args.get("phone_number")?.asString)
        assertEquals("ZzzUnknownFriend", args.get("recipient_label")?.asString)

        val directDigits = JsonObject().apply {
            addProperty("contact_name", "9721829880")
            addProperty("message", "ISHA test")
        }
        val waErr = IshaToolRegistry.bindLocalRecipient(dummyContext, "send_whatsapp", directDigits)
        assertNull("Explicit 10-digit number in contact_name must resolve directly for WhatsApp", waErr)
        assertEquals("9721829880", directDigits.get("phone_number")?.asString)
    }

    @Test
    fun executionVerifierValidatesWhatsappA11ySendUiChangeAndRespectsHeadlessSafety() {
        val dummyContext = ContextWrapper(null)

        val waSent = ExecutionVerifier.verify(
            dummyContext,
            "send_whatsapp",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("a11y_send_state", "sent")
                addProperty("message", "WhatsApp message sent")
            }
        )
        assertTrue(waSent.verified)
        assertEquals("whatsapp_a11y_send_verified", waSent.method)

        val waPending = ExecutionVerifier.verify(
            dummyContext,
            "send_whatsapp",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("a11y_send_state", "pending")
            }
        )
        assertFalse(waPending.verified)
        assertEquals("whatsapp_send_pending", waPending.method)

        val tapHeadless = ExecutionVerifier.verify(
            dummyContext,
            "find_and_tap",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("screen_changed", true)
            }
        )
        assertFalse("find_and_tap must remain unverified without AccessibilityService", tapHeadless.verified)

        val settingsHeadless = ExecutionVerifier.verify(
            dummyContext,
            "open_system_settings",
            JsonObject(),
            JsonObject().apply { addProperty("status", "success") }
        )
        assertFalse("open_system_settings must stay action_dispatch_contract without live foreground window", settingsHeadless.verified)
        assertEquals("action_dispatch_contract", settingsHeadless.method)
    }

    @Test
    fun reflexAndRouterPreventLavaMessageAndContactHijacksAndRouteVideosAndMaps() {
        val dummyContext = ContextWrapper(null)

        // 1. "on Lava" inside WhatsApp message body must NOT route to dispatch_remote_command
        val waLava = OfflineReflexEngine.tryExecuteSync(
            dummyContext,
            "9721829880 par WhatsApp message bhejo: ISHA live plugin demo test on Lava!",
            execute = false
        )
        assertNull("WhatsApp prompt mentioning 'on Lava' in body must not trigger cross-device reflex: $waLava", waLava)

        // Explicit local-number or Samsung header without paired devices should only fire on true device-target form
        val deviceTarget = OfflineReflexEngine.tryExecuteSync(
            dummyContext,
            "Lava par torch on karo",
            execute = false
        )
        assertEquals("dispatch_remote_command", deviceTarget?.toolName)

        // 2. Contact explanation inside WhatsApp command must NOT hijack into remember_contact
        val explainAndWa = OfflineReflexEngine.tryExecuteSync(
            dummyContext,
            "Number 9721829880 mere phone mein Ansh Ghar naam se saved hai. Ansh Ghar (9721829880) ko WhatsApp message bhejo: Hi",
            execute = false
        )
        assertNull("WhatsApp prompt with 'saved hai' must not hijack into remember_contact: $explainAndWa", explainAndWa)

        // Explicit save number command STILL works
        val explicitSave = OfflineReflexEngine.tryExecuteSync(
            dummyContext,
            "Rahul ka number 9876543210 save karo",
            execute = false
        )
        assertEquals("remember_contact", explicitSave?.toolName)

        // 3. Google Maps navigation prompt must NOT collapse to bare open_app("maps")
        val mapsNav = OfflineReflexEngine.tryExecuteSync(
            dummyContext,
            "Charbagh Railway Station Lucknow ke liye Google Maps navigation open karo",
            execute = false
        )
        assertNull("Maps navigation query must route through Gemini navigate_maps instead of open_app: $mapsNav", mapsNav)

        // 4. Instagram Reels prompt must NOT parse as bare LocalCommandPlanner app launch
        assertNull(LocalCommandPlanner.parse("Instagram par Reels open karo"))

        // 5. Device video listing routes VIDEO_STUDIO_TOOLS without breaking creative title exclusion
        val videoListTools = IshaToolRouter.resolveToolNamesForPrompt("Mere phone mein kaun kaun se videos hain list karke dikhao")
        assertTrue("list_device_videos must route: $videoListTools", "list_device_videos" in videoListTools)
        assertTrue("edit_video must route: $videoListTools", "edit_video" in videoListTools)

        val creativeTitleTools = IshaToolRouter.resolveToolNamesForPrompt("Jaipur vlog video ke liye 3 titles suggest karo")
        assertFalse("Creative title suggestion must NOT pull edit_video: $creativeTitleTools", "edit_video" in creativeTitleTools)
        assertFalse("Creative title suggestion must NOT pull list_device_videos: $creativeTitleTools", "list_device_videos" in creativeTitleTools)
    }

    @Test
    fun openRouterClientPreservesCompletedToolsAndBlocksHallucinatedContradictionsOn429Failover() = runBlocking {
        val dummyContext = ContextWrapper(null)
        val callback = object : ChatStreamCallback {
            override fun onToken(chunk: String) {}
            override fun onToolExecution(toolName: String, args: String, result: String) {}
            override fun onComplete(fullText: String) {}
            override fun onError(errorMessage: String) {}
        }

        // Scenario A: model-a runs identify_caller then hits 429; model-b retries identify_caller (cached!) + runs get_recent_calls
        val execCountsA = mutableMapOf<String, Int>()
        val seenSeededGrounding = AtomicInteger(0)
        val seenStructuredPayload = AtomicInteger(0)
        val interceptorA = Interceptor { chain ->
            val req = chain.request()
            val bodyStr = okio.Buffer().apply { req.body?.writeTo(this) }.readUtf8()
            val json = JsonParser.parseString(bodyStr).asJsonObject
            val model = json.get("model").asString
            val stream = json.get("stream")?.asBoolean == true
            val msgs = json.getAsJsonArray("messages").toString()

            if (model == "model-a") {
                val hasToolMsg = msgs.contains("\"role\":\"tool\"")
                val respJson = if (!hasToolMsg) {
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"c1","type":"function","function":{"name":"identify_caller","arguments":"{\"phone_number\":\"9721829880\"}"}}]}}]}"""
                } else {
                    return@Interceptor Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(429).message("Too Many Requests")
                        .body("""{"error":"rate_limit"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                return@Interceptor Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(respJson.toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                if (msgs.contains("Verified tool results ALREADY executed")) {
                    seenSeededGrounding.incrementAndGet()
                    if (msgs.contains("9721829880") && msgs.contains("identify_caller")) {
                        seenStructuredPayload.incrementAndGet()
                    }
                }
                if (stream) {
                    val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Ansh Ghar (Vi, UP East) aur 3 calls verified!\"}}]}\n\ndata: [DONE]\n\n"
                    return@Interceptor Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(sse.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                }
                val hasToolMsg = msgs.contains("\"role\":\"tool\"")
                val respJson = if (!hasToolMsg) {
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"c2","type":"function","function":{"name":"identify_caller","arguments":"{\"phone_number\":\"9721829880\"}"}},{"id":"c3","type":"function","function":{"name":"get_recent_calls","arguments":"{\"count\":3}"}}]}}]}"""
                } else {
                    """{"choices":[{"message":{"role":"assistant","content":"Ansh Ghar (Vi, UP East) aur 3 calls verified!"}}]}"""
                }
                return@Interceptor Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(respJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }

        val directRunner: suspend (List<com.aura.assistant.execution.LocalStep>, suspend (com.aura.assistant.execution.LocalStep) -> JsonObject) -> List<Pair<com.aura.assistant.execution.LocalStep, JsonObject>> =
            { steps, exec -> steps.map { it to exec(it) } }
        val clientA = OpenRouterClient(dummyContext, OkHttpClient.Builder().addInterceptor(interceptorA).build())
        val dummyTools = JsonArray().apply { add(JsonObject().apply { addProperty("type", "function") }) }
        val answerA = clientA.executeChatWithTools(
            url = "https://mock.local/v1/chat/completions",
            apiKey = "test-key",
            models = listOf("model-a", "model-b"),
            extraHeaders = emptyMap(),
            systemPrompt = "Test system",
            history = emptyList(),
            prompt = "9721829880 identify karo aur recent calls batao",
            tools = dummyTools,
            callback = callback,
            stepRunner = directRunner
        ) { name, _ ->
            execCountsA[name] = (execCountsA[name] ?: 0) + 1
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("message", if (name == "identify_caller") "Ansh Ghar, Vi" else "3 recent calls loaded")
            }
        }
        assertEquals("identify_caller must NOT be executed twice across 429 failover", 1, execCountsA["identify_caller"])
        assertEquals("get_recent_calls must run once on fallback model", 1, execCountsA["get_recent_calls"])
        assertTrue("Fallback model must receive seeded verified results", seenSeededGrounding.get() >= 1)
        assertTrue("Seeded grounding must carry structured JSON fields", seenStructuredPayload.get() >= 1)
        assertTrue(answerA.contains("Ansh Ghar"))

        // Scenario B: contradiction guard rejects fake "koi bhi video file nahi mili" when list_device_videos succeeded
        val interceptorB = Interceptor { chain ->
            val req = chain.request()
            val bodyStr = okio.Buffer().apply { req.body?.writeTo(this) }.readUtf8()
            val json = JsonParser.parseString(bodyStr).asJsonObject
            val model = json.get("model").asString
            val msgs = json.getAsJsonArray("messages").toString()
            if (model == "model-1") {
                val resp = if (!msgs.contains("\"role\":\"tool\"")) {
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"v1","type":"function","function":{"name":"list_device_videos","arguments":"{}"}}]}}]}"""
                } else {
                    return@Interceptor Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(429).message("Too Many Requests")
                        .body("""{"error":"rate_limit"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                return@Interceptor Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(resp.toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                val fakeDeny = """{"choices":[{"message":{"role":"assistant","content":"Koi bhi video file nahi mili Boss."}}]}"""
                return@Interceptor Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(fakeDeny.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
        val clientB = OpenRouterClient(dummyContext, OkHttpClient.Builder().addInterceptor(interceptorB).build())
        val answerB = clientB.executeChatWithTools(
            url = "https://mock2.local/v1/chat/completions",
            apiKey = "test-key",
            models = listOf("model-1", "model-2"),
            extraHeaders = emptyMap(),
            systemPrompt = "Test system",
            history = emptyList(),
            prompt = "Sabhi device videos list karke dikhao",
            tools = dummyTools,
            callback = callback,
            stepRunner = directRunner
        ) { _, _ ->
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("message", "15 videos mile: sample_video.mp4 (2.497s)")
            }
        }
        assertEquals("Contradiction guard must return real verified tool result", "15 videos mile: sample_video.mp4 (2.497s)", answerB)
    }

    @Test
    fun `instagram_navigate and instagram_like_post enforce explicit verification contracts`() {
        val dummyContext = ContextWrapper(null)
        val navVerified = ExecutionVerifier.verify(
            dummyContext,
            "instagram_navigate",
            JsonObject().apply { addProperty("destination", "reels") },
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("reels_confirmed", true)
                addProperty("message", "Instagram (com.instagram.android) par reels open ho gaya hai Boss!")
            }
        )
        assertTrue(navVerified.verified)
        assertEquals("a11y_instagram_nav_verified", navVerified.method)

        val navUninstalled = ExecutionVerifier.verify(
            dummyContext,
            "instagram_navigate",
            JsonObject().apply { addProperty("destination", "reels") },
            JsonObject().apply {
                addProperty("status", "error")
                addProperty("message", "Instagram app is phone mein installed nahi hai Boss.")
            }
        )
        assertFalse(navUninstalled.verified)
        assertEquals("execution_status_check", navUninstalled.method)

        val likeVerified = ExecutionVerifier.verify(
            dummyContext,
            "instagram_like_post",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("like_verified", true)
                addProperty("message", "Instagram reel like kar diya hai Boss!")
            }
        )
        assertTrue(likeVerified.verified)
        assertEquals("a11y_instagram_like_verified", likeVerified.method)

        val likeUnconfirmed = ExecutionVerifier.verify(
            dummyContext,
            "instagram_like_post",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("like_verified", false)
            }
        )
        assertFalse(likeUnconfirmed.verified)
        assertEquals("dispatch_only", likeUnconfirmed.method)
    }

    @Test
    fun openRouterClientChainsStep2WhenPromptHasAutTypoAndInstagramLikeFollowUp() = runBlocking {
        val dummyContext = ContextWrapper(null)
        val callback = object : ChatStreamCallback {
            override fun onToken(chunk: String) {}
            override fun onToolExecution(toolName: String, args: String, result: String) {}
            override fun onComplete(fullText: String) {}
            override fun onError(errorMessage: String) {}
        }
        val called = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val bodyStr = okio.Buffer().apply { req.body?.writeTo(this) }.readUtf8()
            val json = JsonParser.parseString(bodyStr).asJsonObject
            val msgs = json.getAsJsonArray("messages").toString()
            val stream = json.get("stream")?.asBoolean == true
            if (stream) {
                val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Instagram open karke pahli reel like kar di hai Boss!\"}}]}\n\ndata: [DONE]\n\n"
                return@Interceptor Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(sse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            val resp = when {
                !msgs.contains("\"role\":\"tool\"") ->
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"ig1","type":"function","function":{"name":"open_app","arguments":"{\"app_name\":\"Instagram\"}"}}]}}]}"""
                !msgs.contains("\"instagram_like_post\"") ->
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"ig2","type":"function","function":{"name":"instagram_like_post","arguments":"{\"section\":\"reels\"}"}}]}}]}"""
                else ->
                    """{"choices":[{"message":{"role":"assistant","content":"Instagram open karke pahli reel like kar di hai Boss!"}}]}"""
            }
            return@Interceptor Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(resp.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val runner: suspend (List<com.aura.assistant.execution.LocalStep>, suspend (com.aura.assistant.execution.LocalStep) -> JsonObject) -> List<Pair<com.aura.assistant.execution.LocalStep, JsonObject>> =
            { steps, exec -> steps.map { it to exec(it) } }
        val client = OpenRouterClient(dummyContext, OkHttpClient.Builder().addInterceptor(interceptor).build())
        val dummyTools = JsonArray().apply { add(JsonObject().apply { addProperty("type", "function") }) }
        val answer = client.executeChatWithTools(
            url = "https://mock3.local/v1/chat/completions",
            apiKey = "test-key",
            models = listOf("model-ig"),
            extraHeaders = emptyMap(),
            systemPrompt = "Test system",
            history = emptyList(),
            prompt = "Instagram open kro aut pahli reel ko like kro",
            tools = dummyTools,
            callback = callback,
            stepRunner = runner
        ) { name, _ ->
            called.add(name)
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("message", if (name == "open_app") "Launched Instagram" else "Instagram reel like kar diya hai Boss!")
            }
        }
        assertEquals(listOf("open_app", "instagram_like_post"), called)
        assertTrue(answer.contains("like kar di hai"))
        assertTrue(com.aura.assistant.execution.RetryPolicy.getToolTimeout("instagram_like_post") >= 15_000L)
        assertTrue(com.aura.assistant.execution.RetryPolicy.getToolTimeout("instagram_navigate") >= 15_000L)
    }

    @Test
    fun socialAgentHelpersRouterAndVerifierCoverFullInstagramYoutubeFacebookSnapchatWorkflows() {
        val dummyContext = ContextWrapper(null)

        // 1. Social helper invariants
        assertEquals("rahul_sharma", com.aura.assistant.plugins.IshaSocialAppAgent.cleanHandle("  @rahul_sharma  "))
        assertEquals(6, com.aura.assistant.plugins.IshaSocialAppAgent.parseBatchLimit(null))
        assertEquals(15, com.aura.assistant.plugins.IshaSocialAppAgent.parseBatchLimit(99))
        assertEquals(1, com.aura.assistant.plugins.IshaSocialAppAgent.parseBatchLimit(0))
        assertTrue(com.aura.assistant.plugins.IshaSocialAppAgent.isFollowTargetLabel("Follow"))
        assertTrue(com.aura.assistant.plugins.IshaSocialAppAgent.isFollowTargetLabel("Add friend"))
        assertFalse(com.aura.assistant.plugins.IshaSocialAppAgent.isFollowTargetLabel("Following"))
        assertTrue(com.aura.assistant.plugins.IshaSocialAppAgent.isFollowConfirmedLabel("Following"))
        assertTrue(com.aura.assistant.plugins.IshaSocialAppAgent.isFollowConfirmedLabel("Requested"))
        assertTrue(com.aura.assistant.plugins.IshaSocialAppAgent.isFollowConfirmedLabel("Subscribed"))

        // 2. Router covers Instagram follow + batch-like, Facebook, Snapchat, YouTube, and cross-app WhatsApp reel share
        val igBatchTools = IshaToolRouter.resolveToolNamesForPrompt("Instagram par @rahul search karke follow karo aur uski sari videos like karo")
        assertTrue("instagram_user_action" in igBatchTools)
        assertTrue("universal_app_control" in igBatchTools)

        val fbTools = IshaToolRouter.resolveToolNamesForPrompt("Facebook par Rohit ko search karke follow karo")
        assertTrue("facebook_control" in fbTools)
        assertTrue("universal_app_control" in fbTools)

        val snapTools = IshaToolRouter.resolveToolNamesForPrompt("Snapchat par Ansh ko message bhejo hello")
        assertTrue("snapchat_control" in snapTools)

        val shareTools = IshaToolRouter.resolveToolNamesForPrompt("Ye Instagram reel WhatsApp par Yash ko send karo")
        assertTrue("social_share_to_app" in shareTools)
        assertTrue("send_whatsapp" in shareTools)

        val ytTools = IshaToolRouter.resolveToolNamesForPrompt("YouTube par channel search karke subscribe karo")
        assertTrue("youtube_interact" in ytTools)

        // 3. Verifier contracts + RetryPolicy timeouts for all social/app tools
        val igFollowEvidence = ExecutionVerifier.verify(
            dummyContext,
            "instagram_user_action",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("follow_verified", true)
                addProperty("message", "Followed @rahul")
            }
        )
        assertTrue(igFollowEvidence.verified)
        assertEquals("a11y_instagram_user_action_verified", igFollowEvidence.method)

        val shareEvidence = ExecutionVerifier.verify(
            dummyContext,
            "social_share_to_app",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("shared_verified", true)
                addProperty("message", "Shared to WhatsApp")
            }
        )
        assertTrue(shareEvidence.verified)
        assertEquals("a11y_social_share_verified", shareEvidence.method)

        val fbVerified = ExecutionVerifier.verify(
            dummyContext,
            "facebook_control",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("verified", true)
            }
        )
        assertTrue(fbVerified.verified)

        val snapVerified = ExecutionVerifier.verify(
            dummyContext,
            "snapchat_control",
            JsonObject(),
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("verified", true)
            }
        )
        assertTrue(snapVerified.verified)

        assertTrue(com.aura.assistant.execution.RetryPolicy.getToolTimeout("instagram_user_action") >= 25_000L)
        assertTrue(com.aura.assistant.execution.RetryPolicy.getToolTimeout("facebook_control") >= 25_000L)
        assertTrue(com.aura.assistant.execution.RetryPolicy.getToolTimeout("snapchat_control") >= 25_000L)
        assertTrue(com.aura.assistant.execution.RetryPolicy.getToolTimeout("social_share_to_app") >= 25_000L)

        // 4. Composite workflow follow-up detection prevents spurious multi-step retries
        assertFalse(
            OpenRouterClient.hasIndependentFollowUpClause(
                "YouTube par lo-fi chill beats search karke video play karo",
                listOf(OpenRouterClient.TurnToolRecord("play_youtube", "success", "Playing", "{}"))
            )
        )
        assertFalse(
            OpenRouterClient.hasIndependentFollowUpClause(
                "Instagram reel WhatsApp par 8081795393 ko share karo",
                listOf(OpenRouterClient.TurnToolRecord("social_share_to_app", "success", "Shared", "{}"))
            )
        )
        assertTrue(
            OpenRouterClient.hasIndependentFollowUpClause(
                "YouTube par lofi chalao aur volume 80 karo",
                listOf(OpenRouterClient.TurnToolRecord("play_youtube", "success", "Playing", "{}"))
            )
        )
        assertTrue(
            OpenRouterClient.hasIndependentFollowUpClause(
                "Instagram par @rahul search karke follow karo aur uski sari videos like karo",
                listOf(OpenRouterClient.TurnToolRecord("instagram_user_action", "success", "Followed", "{}"))
            )
        )
        assertFalse(
            OpenRouterClient.hasIndependentFollowUpClause(
                "Instagram par @rahul search karke follow karo aur uski sari videos like karo",
                listOf(
                    OpenRouterClient.TurnToolRecord(
                        "instagram_user_action",
                        "success",
                        "Followed and liked",
                        """{"follow_verified":true,"liked_count":2}"""
                    )
                )
            )
        )
        assertFalse(
            OpenRouterClient.hasIndependentFollowUpClause(
                "Universal app controller se Settings open karke Display par tap karo",
                listOf(OpenRouterClient.TurnToolRecord("universal_app_control", "success", "Tapped Display", "{}"))
            )
        )
    }

    @Test
    fun bluetoothHeadsetRouterTriggerParserAndDigitalAssistantContractsAreVerified() {
        val dummyContext = ContextWrapper(null)

        // 1. Communication device priority prefers LE Audio / Bluetooth SCO / Wired over A2DP/Speaker
        assertEquals(
            26,
            com.aura.assistant.audio.IshaBluetoothAudioRouter.pickBestCommunicationType(listOf(2, 8, 7, 26))
        )
        assertEquals(
            7,
            com.aura.assistant.audio.IshaBluetoothAudioRouter.pickBestCommunicationType(listOf(2, 8, 7))
        )
        assertNull(
            com.aura.assistant.audio.IshaBluetoothAudioRouter.pickBestCommunicationType(listOf(2, 8))
        )
        assertEquals(
            8,
            com.aura.assistant.audio.IshaBluetoothAudioRouter.pickPreferredAudioOutputType(listOf(2, 8))
        )
        assertTrue(com.aura.assistant.audio.IshaBluetoothAudioRouter.isBluetoothAudioType(26))
        assertTrue(com.aura.assistant.audio.IshaBluetoothAudioRouter.isBluetoothAudioType(7))
        assertTrue(com.aura.assistant.audio.IshaBluetoothAudioRouter.isBluetoothAudioType(8))

        // 2. Route label formatting for Voice Screen & Settings
        val activeLabel = com.aura.assistant.audio.IshaBluetoothAudioRouter.formatRouteLabel(
            connected = true,
            deviceName = "Boat Airdopes",
            routeType = 7,
            routeActive = true,
            speakerOverride = false
        )
        assertTrue(activeLabel.contains("Boat Airdopes") && activeLabel.contains("Active"))

        // 3. Bluetooth HFP +BVRA voice button parsing
        assertEquals(
            true,
            com.aura.assistant.audio.IshaBluetoothTriggerReceiver.parseBvraActivation("+BVRA", arrayOf(1))
        )
        assertEquals(
            false,
            com.aura.assistant.audio.IshaBluetoothTriggerReceiver.parseBvraActivation("+BVRA", arrayOf(0))
        )
        assertNull(
            com.aura.assistant.audio.IshaBluetoothTriggerReceiver.parseBvraActivation("+XEVENT", arrayOf(1))
        )

        // 4. Router & Verifier cover Bluetooth headset / Default Digital Assistant commands
        val btTools = IshaToolRouter.resolveToolNamesForPrompt("ISHA ko bluetooth earbuds se default assistant set karo")
        assertTrue("manage_bluetooth_assistant" in btTools)
        assertTrue(IshaToolRouter.isToolSupportedInLiveVoice("manage_bluetooth_assistant"))

        val btVerified = ExecutionVerifier.verify(
            dummyContext,
            "manage_bluetooth_assistant",
            JsonObject().apply { addProperty("action", "set_default_assistant") },
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("is_default_assistant", true)
                addProperty("message", "ISHA active as Digital Assistant")
            }
        )
        assertTrue(btVerified.verified)
        assertEquals("role_manager_or_settings_readback", btVerified.method)
    }

    @Test
    fun speechCorrectorRepairsNoisyMultiScriptAndBrokenCommandsSafely() {
        // 1. Live Voice failure reproductions (Telugu script + split Devanagari + contextual phonetic repair)
        val teluguFixed = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript("కరో ప్లే కే")
        assertTrue("Expected Telugu ASR glitch to repair to karo play, got '$teluguFixed'", teluguFixed.contains("karo play", ignoreCase = true))

        val crazySplitFixed = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(
            "You Tube पे क्रे जी एक्स ेल जी का लेटेस्ट वीडियो प्ले करके"
        )
        assertTrue(crazySplitFixed.contains("YouTube"))
        assertTrue(crazySplitFixed.contains("Crazy XYZ"))

        val crazyContextFixed = com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(
            "क्वेश्चन एक्स वाई जेड का",
            recentTopics = listOf("Open YouTube.")
        )
        assertTrue(crazyContextFixed.contains("Crazy XYZ"))

        // 2. N-best offline speech candidate selection
        val best = com.aura.assistant.brain.IshaSpeechCorrector.selectBestRecognitionCandidate(
            listOf("కరో ప్లే కే", "watsap pe message bhejo")
        )
        assertTrue(best.contains("WhatsApp"))

        // 3. Tool router handles Devanagari & misspelled commands cleanly
        val devanagariYtTools = IshaToolRouter.resolveToolNamesForPrompt("लेटेस्ट वीडियो प्ले करके देखो")
        assertTrue("play_youtube" in devanagariYtTools)

        val devanagariRunTools = IshaToolRouter.resolveToolNamesForPrompt("यूट्यूब पे वीडियो चलाओ")
        assertTrue("play_youtube" in devanagariRunTools)

        val misspelledBtTools = IshaToolRouter.resolveToolNamesForPrompt("blutoth on kr")
        assertTrue("toggle_bluetooth" in misspelledBtTools)

        val followUpRetryTools = IshaToolRouter.resolveToolNamesForPrompt(
            prompt = "करो प्ले के",
            hasPendingToolTurn = true,
            recentTools = listOf("play_youtube"),
            recentUserPrompts = listOf("YouTube pe Crazy XYZ ka latest video play karo")
        )
        assertTrue("play_youtube" in followUpRetryTools)

        // 4. LocalCommandPlanner repairs misspelled/Devanagari commands while rejecting cut-off fragments like "Open your"
        assertNull(LocalCommandPlanner.parse("Open your"))
        val btPlan = LocalCommandPlanner.parse("blutoth on karo")
        assertNotNull(btPlan)
        assertEquals("toggle_bluetooth", btPlan!!.first().name)
        val torchDevanagariPlan = LocalCommandPlanner.parse("टॉर्च चालू करो")
        assertNotNull(torchDevanagariPlan)
        assertEquals("toggle_flashlight", torchDevanagariPlan!!.first().name)
        assertEquals(true, torchDevanagariPlan.first().arguments.get("enable")?.asBoolean)

        val misspelledCompoundPlan = LocalCommandPlanner.parse("volum ful aur brihtnes km krdo")
        assertNotNull(misspelledCompoundPlan)
        assertEquals(listOf("set_volume", "set_brightness"), misspelledCompoundPlan!!.map { it.name })
        assertEquals(100, misspelledCompoundPlan[0].arguments.get("level_percent")?.asInt)
        assertEquals(25, misspelledCompoundPlan[1].arguments.get("level_percent")?.asInt)

        val torchOffBroken = LocalCommandPlanner.parse("tarch bnd krdo")
        assertNotNull(torchOffBroken)
        assertEquals("toggle_flashlight", torchOffBroken!!.single().name)
        assertEquals(false, torchOffBroken.single().arguments.get("enable")?.asBoolean)

        val extractedCity = com.aura.assistant.ai.IshaWeatherEngine.extractRequestedPlace("aaj mumbai me mausm kesa rhega btao")
        assertEquals("mumbai", extractedCity.lowercase())
    }
}
