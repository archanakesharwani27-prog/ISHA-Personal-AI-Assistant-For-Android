package com.aura.assistant.execution

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

/** One ordered plan per model response or locally recognized utterance. */
data class LocalStep(
    val name: String,
    val arguments: JsonObject,
    val id: String = "",
    val dependsOnPrevious: Boolean = true
)

object LocalCommandPlan {
    suspend fun run(
        steps: List<LocalStep>,
        execute: suspend (LocalStep) -> JsonObject
    ): List<Pair<LocalStep, JsonObject>> {
        var previousComplete = true
        return steps.map { step ->
            val result = if (step.dependsOnPrevious && !previousComplete) {
                JsonObject().apply {
                    addProperty("status", "paused")
                    addProperty("verified", false)
                    addProperty("message", "Pichhla step confirm nahi hua. ${step.name} abhi pending hai.")
                }
            } else {
                try {
                    execute(step)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    JsonObject().apply {
                        addProperty("status", "in_progress")
                        addProperty("verified", false)
                        addProperty("message", "Action ka result check nahi ho saka.")
                    }
                }
            }
            previousComplete = result.get("status")?.asString == "success" && result.get("verified")?.asBoolean == true
            step to result
        }
    }

    fun report(outcomes: List<Pair<LocalStep, JsonObject>>): String =
        outcomes.joinToString("\n") { (step, result) ->
            val status = when (result.get("status")?.asString) {
                "success" -> if (result.get("verified")?.asBoolean == true) "Verified" else "Unconfirmed"
                "in_progress", "unverified" -> "Unconfirmed"
                "needs_confirmation" -> "Confirmation chahiye"
                "needs_clarification" -> "Clarification chahiye"
                "cancelled" -> "Cancelled"
                "paused" -> "Paused"
                else -> "Blocked"
            }
            "$status · ${step.name.replace('_', ' ')} · ${result.get("message")?.asString ?: "Result unavailable."}"
        }
}
