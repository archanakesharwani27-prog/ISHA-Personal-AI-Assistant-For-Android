package com.aura.assistant

import android.content.ContextWrapper
import com.aura.assistant.ai.IshaToolRouter
import com.aura.assistant.autonomy.ScheduledAction
import com.aura.assistant.autonomy.ScheduledActionStatus
import com.aura.assistant.autonomy.ScheduledActions
import com.aura.assistant.autonomy.ScheduledChannel
import com.aura.assistant.brain.IntentRouter
import com.aura.assistant.data.ChatMessage
import com.aura.assistant.data.ChatSession
import com.aura.assistant.data.IshaChatRepository
import com.aura.assistant.data.MessageRole
import com.aura.assistant.data.SavedTitleChoice
import com.aura.assistant.execution.ExecutionVerifier
import com.aura.assistant.security.PolicyDecision
import com.aura.assistant.security.PolicyEngine
import com.aura.assistant.tools.RiskLevel
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Calendar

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
        val err = com.aura.assistant.ai.IshaToolRegistry.bindLocalRecipient(dummyContext, "schedule_message_task", args)
        assertNull("Explicit valid phone_number must succeed even when contact_name wasn't in Contacts", err)
        assertEquals("+919999900001", args.get("phone_number")?.asString)
        assertEquals("ZzzUnknownFriend", args.get("recipient_label")?.asString)
    }
}
