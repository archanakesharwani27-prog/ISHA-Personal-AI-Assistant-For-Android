package com.aura.assistant

import com.aura.assistant.brain.LocalCommandPlanner
import com.aura.assistant.execution.LocalCommandPlan
import com.google.gson.JsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CompoundCommandStressTest {
    @Test
    fun actionExceptionLeavesOutcomeUnconfirmedAndIndependentStepsContinue() = runBlocking {
        val plan = checkNotNull(LocalCommandPlanner.parse("Open Spotify then open Clock, media volume kam karo"))
        val calls = mutableListOf<String>()
        val results = LocalCommandPlan.run(plan) { step ->
            calls += step.name
            if (step.name == "open_app") error("Android launch interrupted")
            JsonObject().apply {
                addProperty("status", "success")
                addProperty("verified", true)
            }
        }
        assertEquals(listOf("open_app", "set_volume"), calls)
        assertEquals(listOf("in_progress", "paused", "success"), results.map { it.second.get("status").asString })
        assertTrue(LocalCommandPlan.report(results).startsWith("Unconfirmed"))
    }
    @Test
    fun independentStepsRunAfterUnconfirmedAlarmAcrossConcurrentPlans() = runBlocking {
        val prompts = listOf(
            "Kal subah 7 baje alarm laga do, media volume kam karo aur Spotify kholo",
            "कल सुबह ७ बजे अलार्म लगा दो, वॉल्यूम कम करो और Spotify खोलो",
            "Set an alarm for tomorrow morning at 7 and turn media volume down and open Spotify"
        )
        (0 until 600).map { index ->
            async(kotlinx.coroutines.Dispatchers.Default) {
                val plan = checkNotNull(LocalCommandPlanner.parse(prompts[index % prompts.size]))
                assertEquals(listOf("create_alarm", "set_volume", "open_app"), plan.map { it.name })
                assertTrue(plan[0].arguments.get("tomorrow").asBoolean)
                assertEquals(7, plan[0].arguments.get("hour").asInt)
                assertEquals(-1, plan[1].arguments.get("relative_direction").asInt)
                val calls = mutableListOf<String>()
                val results = LocalCommandPlan.run(plan) { step ->
                    calls += step.name
                    JsonObject().apply {
                        val verified = step.name != "create_alarm"
                        addProperty("status", if (verified) "success" else "in_progress")
                        addProperty("verified", verified)
                    }
                }
                assertEquals(plan.map { it.name }, calls)
                assertFalse(results.first().second.get("verified").asBoolean)
            }
        }.awaitAll()
        Unit
    }

    @Test
    fun dependentStepDoesNotRunAfterUnconfirmedAlarm() = runBlocking {
        val plan = checkNotNull(LocalCommandPlanner.parse("set alarm for tomorrow at 7 am then open Spotify"))
        val calls = mutableListOf<String>()
        val results = LocalCommandPlan.run(plan) {
            calls += it.name
            JsonObject().apply { addProperty("status", "in_progress") }
        }
        assertEquals(listOf("create_alarm"), calls)
        assertEquals("paused", results.last().second.get("status").asString)
    }
}
