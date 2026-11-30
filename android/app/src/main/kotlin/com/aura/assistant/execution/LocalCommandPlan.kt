package com.aura.assistant.execution

import com.google.gson.JsonObject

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
                execute(step)
            }
            previousComplete = result.get("status")?.asString == "success" && result.get("verified")?.asBoolean == true
            step to result
        }
    }
}
