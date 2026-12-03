package com.aura.assistant

import android.content.ContextWrapper
import com.aura.assistant.ai.IshaToolRouter
import com.aura.assistant.execution.ExecutionEngine
import com.aura.assistant.execution.ExecutionVerifier
import com.aura.assistant.execution.RetryPolicy
import com.aura.assistant.security.ConfirmationEngine
import com.aura.assistant.tools.IshaTool
import com.aura.assistant.tools.ToolCategory
import com.aura.assistant.tools.ToolContext
import com.aura.assistant.tools.ToolResult
import com.aura.assistant.tools.ToolStatus
import com.aura.assistant.tools.VerificationResult
import com.aura.assistant.tools.VerificationStatus
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ExecutionEngineAndWorkingPipelineTest {

    @Test
    fun testExecutionEngineRetriesWhenVerificationFailsEvenAfterOptimisticSuccess() = runBlocking {
        val dummyContext = ContextWrapper(null)
        val execCount = AtomicInteger(0)
        val verifyCount = AtomicInteger(0)

        val flakyVerifyTool = object : IshaTool {
            override val id = "test_flaky_verify"
            override val name = "set_volume"
            override val description = "Synthetic verification test tool"
            override val category = ToolCategory.SYSTEM

            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                // Ensure RetryPolicy.getToolTimeout is wired into ToolContext.timeoutMs
                assertEquals(1_500L, context.timeoutMs)
                execCount.incrementAndGet()
                return ToolResult.success(id, "Dispatched attempt ${execCount.get()}")
            }

            override suspend fun verify(
                arguments: JsonObject,
                result: ToolResult,
                context: ToolContext
            ): VerificationResult {
                val count = verifyCount.incrementAndGet()
                return if (count == 1) {
                    VerificationResult(
                        status = VerificationStatus.FAILED_VERIFICATION,
                        observedState = "Target window did not update on attempt 1"
                    )
                } else {
                    VerificationResult(
                        status = VerificationStatus.VERIFIED_SUCCESS,
                        observedState = "Verified active on retry #$count"
                    )
                }
            }
        }

        val result = ExecutionEngine.execute(
            tool = flakyVerifyTool,
            arguments = JsonObject(),
            context = dummyContext,
            scope = CoroutineScope(Dispatchers.IO),
            retryPolicy = RetryPolicy(maxRetries = 2, initialBackoffMs = 10L)
        )

        assertEquals(2, execCount.get())
        assertEquals(2, verifyCount.get())
        assertEquals(ToolStatus.SUCCESS, result.status)
        assertTrue(result.evidence?.verified == true)
        assertEquals("Verified active on retry #2", result.evidence?.observedState)
    }

    @Test
    fun testConfirmationEngineInvokesConfirmAndCancelCallbacks() {
        var confirmed = false
        var cancelled = false

        ConfirmationEngine.request(
            toolName = "empty_recycle_bin",
            promptText = "Confirm cleanup?",
            onConfirm = { confirmed = true },
            onCancel = { cancelled = true }
        )
        assertNotNull(ConfirmationEngine.pending.value)
        ConfirmationEngine.confirm()
        assertTrue(confirmed)
        assertFalse(cancelled)
        assertNull(ConfirmationEngine.pending.value)

        confirmed = false
        ConfirmationEngine.request(
            toolName = "empty_recycle_bin",
            promptText = "Confirm cleanup again?",
            onConfirm = { confirmed = true },
            onCancel = { cancelled = true }
        )
        ConfirmationEngine.cancel()
        assertFalse(confirmed)
        assertTrue(cancelled)
        assertNull(ConfirmationEngine.pending.value)
    }

    @Test
    fun testExecutionVerifierRejectsErrorAndHonorsBriefingContract() {
        val dummyContext = ContextWrapper(null)

        val errPayload = JsonObject().apply {
            addProperty("status", "error")
            addProperty("message", "Network unreachable")
        }
        val errEvidence = ExecutionVerifier.verify(dummyContext, "jarvis_status_briefing", JsonObject(), errPayload)
        assertFalse(errEvidence.verified)
        assertTrue(errEvidence.observedState?.contains("Network unreachable") == true)

        val okPayload = JsonObject().apply {
            addProperty("status", "success")
            addProperty("summary", "All systems nominal, Boss.")
        }
        val okEvidence = ExecutionVerifier.verify(dummyContext, "jarvis_status_briefing", JsonObject(), okPayload)
        assertTrue(okEvidence.verified)

        // YouTube with no AudioManager/AccessibilityService must remain unverified instead of false Done!
        val ytEvidence = ExecutionVerifier.verify(dummyContext, "play_youtube", JsonObject(), JsonObject().apply {
            addProperty("status", "success")
        })
        assertFalse("play_youtube must NOT prematurely verify on empty dispatch", ytEvidence.verified)
    }

    @Test
    fun testLiveVoiceToolRouterCoversJarvisCoreActions() {
        val required = listOf(
            "jarvis_status_briefing",
            "play_youtube",
            "take_screenshot",
            "get_screen_context",
            "find_and_tap",
            "screen_scroll",
            "press_system_key",
            "media_control",
            "unlock_device",
            "lock_device"
        )
        for (name in required) {
            assertTrue("Tool '$name' must be supported in Live Voice mode", IshaToolRouter.isToolSupportedInLiveVoice(name))
        }
    }

    @Test
    fun testHandsFreeVoiceConfirmationFlowPreventsFalseExecutionAndUnlocksOnYes() = runBlocking {
        ConfirmationEngine.disarmVoiceConfirmation()
        val dummyContext = ContextWrapper(null)
        val execCount = AtomicInteger(0)

        val sensitiveTool = object : IshaTool {
            override val id = "test_sensitive_sms"
            override val name = "send_sms"
            override val description = "Synthetic high-impact SMS tool"
            override val category = ToolCategory.COMMUNICATION
            override val riskLevel = com.aura.assistant.tools.RiskLevel.HIGH

            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                execCount.incrementAndGet()
                return ToolResult.success(id, "SMS dispatched to ${arguments.get("phone_number")?.asString}")
            }
        }

        val args = JsonObject().apply {
            addProperty("phone_number", "+919876543210")
            addProperty("message", "Main aa raha hoon")
        }

        // 1. First voice attempt must pause for verbal confirmation without executing.
        val first = ExecutionEngine.execute(
            tool = sensitiveTool,
            arguments = args,
            context = dummyContext,
            scope = CoroutineScope(Dispatchers.IO),
            allowVoiceModelConfirmation = true
        )
        assertEquals(ToolStatus.NEEDS_CONFIRMATION, first.status)
        assertEquals(0, execCount.get())
        assertTrue(ConfirmationEngine.hasActiveConfirmation())

        // 2. Unrelated words containing "no" inside a longer word must NOT disarm, negative words MUST disarm.
        assertFalse(ConfirmationEngine.recordVoiceTranscription("notification message"))
        assertTrue(ConfirmationEngine.hasActiveConfirmation())
        assertFalse(ConfirmationEngine.recordVoiceTranscription("nahi cancel kar do"))
        assertFalse(ConfirmationEngine.hasActiveConfirmation())

        // 3. Re-arm, then approve via Hindi/Hinglish speech; consume once only.
        val second = ExecutionEngine.execute(
            tool = sensitiveTool,
            arguments = args,
            context = dummyContext,
            scope = CoroutineScope(Dispatchers.IO),
            allowVoiceModelConfirmation = true
        )
        assertEquals(ToolStatus.NEEDS_CONFIRMATION, second.status)
        assertTrue(ConfirmationEngine.recordVoiceTranscription("haan bhej do"))

        val approvedRun = ExecutionEngine.execute(
            tool = sensitiveTool,
            arguments = args,
            context = dummyContext,
            scope = CoroutineScope(Dispatchers.IO),
            allowVoiceModelConfirmation = true
        )
        assertEquals(ToolStatus.SUCCESS, approvedRun.status)
        assertEquals(1, execCount.get())

        // 4. Subsequent replay without fresh confirmation must require confirmation again.
        val replay = ExecutionEngine.execute(
            tool = sensitiveTool,
            arguments = args,
            context = dummyContext,
            scope = CoroutineScope(Dispatchers.IO),
            allowVoiceModelConfirmation = true
        )
        assertEquals(ToolStatus.NEEDS_CONFIRMATION, replay.status)
        assertEquals(1, execCount.get())
        ConfirmationEngine.disarmVoiceConfirmation()
    }

    @Test
    fun testLocalCommandPlannerCoversHindiHinglishAndMultiStepOfflineControls() {
        val alarmHindi = com.aura.assistant.brain.LocalCommandPlanner.parse("Kal subah saat baje ka alarm laga do")
        assertNotNull(alarmHindi)
        assertEquals("create_alarm", alarmHindi!!.single().name)
        assertEquals(7, alarmHindi.single().arguments.get("hour").asInt)
        assertTrue(alarmHindi.single().arguments.get("tomorrow").asBoolean)

        val timerHindi = com.aura.assistant.brain.LocalCommandPlanner.parse("तीन मिनट का टाइमर लगाओ")
        assertNotNull(timerHindi)
        assertEquals("set_timer", timerHindi!!.single().name)
        assertEquals(180, timerHindi.single().arguments.get("seconds").asInt)

        val compound = com.aura.assistant.brain.LocalCommandPlanner.parse(
            "Brightness 30% kar do, DND on karo aur phir camera kholo"
        )
        assertNotNull(compound)
        assertEquals(3, compound!!.size)
        assertEquals("set_brightness", compound[0].name)
        assertEquals(30, compound[0].arguments.get("level_percent").asInt)
        assertFalse(compound[0].dependsOnPrevious)
        assertEquals("set_dnd", compound[1].name)
        assertTrue(compound[1].arguments.get("enable").asBoolean)
        assertFalse(compound[1].dependsOnPrevious)
        assertEquals("open_camera", compound[2].name)
        assertTrue(compound[2].dependsOnPrevious)

        // Question about WiFi must NOT hijack into toggle_wifi
        assertNull(com.aura.assistant.brain.LocalCommandPlanner.parse("wifi ka password kya hai"))

        val mediaPause = com.aura.assistant.brain.LocalCommandPlanner.parse("Music pause karo")
        assertNotNull(mediaPause)
        assertEquals("media_control", mediaPause!!.single().name)
        assertEquals("pause", mediaPause.single().arguments.get("action").asString)
    }
}
