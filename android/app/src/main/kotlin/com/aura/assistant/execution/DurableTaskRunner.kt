package com.aura.assistant.execution

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

enum class LocalTaskPhase { PENDING, RUNNING, FINISHED, PAUSED }

data class SavedTaskStep(
    val command: LocalStep,
    val phase: LocalTaskPhase = LocalTaskPhase.PENDING,
    val result: JsonObject? = null
)

data class SavedLocalTask(
    val id: String = UUID.randomUUID().toString(),
    val owner: String,
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val expiresAt: Long = createdAt + 300_000L,
    val cancelled: Boolean = false,
    val steps: List<SavedTaskStep>
) {
    fun recoverInterrupted(): SavedLocalTask = copy(steps = steps.map {
        if (it.phase != LocalTaskPhase.RUNNING) it else it.copy(
            phase = LocalTaskPhase.FINISHED,
            result = taskResult("unverified", "ISHA band ho gayi thi. Is step ka result confirm nahi hua; dobara nahi chalaya.")
        )
    })

    fun outcomes(): List<Pair<LocalStep, JsonObject>> = steps.map {
        it.command to (it.result ?: when {
            it.phase == LocalTaskPhase.RUNNING -> taskResult("in_progress", "Yeh step chal raha hai.")
            cancelled -> taskResult("cancelled", "Task cancel hai. Yeh pending step nahi chala.")
            else -> taskResult("paused", "Yeh step abhi pending hai.")
        })
    }

    fun status(now: Long = System.currentTimeMillis()): String = when {
        cancelled -> "Cancelled"
        steps.any { it.phase == LocalTaskPhase.RUNNING } -> "Kaam chal raha hai"
        steps.any { it.phase == LocalTaskPhase.PENDING } && now >= expiresAt -> "Expired · nayi request dein"
        steps.any { it.phase == LocalTaskPhase.PENDING } -> "Pending"
        steps.all { it.result?.verified() == true } -> "Verified"
        steps.any { it.result?.get("status")?.asString in setOf("unverified", "in_progress") } -> "Result confirm nahi hua"
        else -> "Blocked / paused"
    }
}

internal fun taskResult(status: String, message: String) = JsonObject().apply {
    addProperty("status", status)
    addProperty("verified", false)
    addProperty("message", message)
}

private fun JsonObject.verified() = get("status")?.asString == "success" && get("verified")?.asBoolean == true

/** Updates must be atomic and durable before they return. A failed write prevents execution. */
interface LocalTaskStore {
    fun read(owner: String, id: String): SavedLocalTask
    fun update(owner: String, id: String, change: (SavedLocalTask) -> SavedLocalTask): SavedLocalTask
}

class DurableTaskRunner(private val store: LocalTaskStore) {
    private val mutex = Mutex()

    suspend fun run(
        owner: String,
        id: String,
        isOwnerActive: () -> Boolean,
        resume: Boolean = false,
        now: () -> Long = System::currentTimeMillis,
        execute: suspend (LocalStep) -> JsonObject
    ): SavedLocalTask = mutex.withLock {
        val task = store.read(owner, id)
        for (index in task.steps.indices) {
            val current = store.read(owner, id)
            val step = current.steps[index]
            if (current.cancelled || !isOwnerActive() || now() >= current.expiresAt) break
            // Never replay a completed, uncertain or interrupted action.
            if (step.phase != LocalTaskPhase.PENDING) continue
            val previousVerified = index == 0 || current.steps[index - 1].result?.verified() == true
            if (step.command.dependsOnPrevious && !previousVerified) {
                store.update(owner, id) { it.withStep(index, step.copy(phase = LocalTaskPhase.PAUSED,
                    result = taskResult("paused", "Pichhla step verify nahi hua. Yeh dependent step nahi chala."))) }
                continue
            }
            // Screen coordinates, communication drafts and relative dates become stale after interruption.
            if (resume && step.command.name !in resumableTools) {
                store.update(owner, id) { it.withStep(index, step.copy(phase = LocalTaskPhase.PAUSED,
                    result = taskResult("paused", "Is step ke liye nayi request dein, taaki target aur screen dobara check hon."))) }
                continue
            }
            val claimed = store.update(owner, id) {
                if (it.cancelled) it else it.withStep(index, step.copy(phase = LocalTaskPhase.RUNNING))
            }
            if (claimed.cancelled) break
            try {
                val result = try { execute(step.command) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { taskResult("unverified", "Action ka result check nahi ho saka. Dobara nahi chalaya.") }
                store.update(owner, id) { it.withStep(index, step.copy(phase = LocalTaskPhase.FINISHED, result = result)) }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    store.update(owner, id) { it.withStep(index, step.copy(phase = LocalTaskPhase.FINISHED,
                        result = taskResult("unverified", "Execution interrupt hui. Result confirm nahi hua; step repeat nahi hoga."))) }
                }
                throw cancelled
            }
        }
        store.read(owner, id)
    }

    companion object {
        val resumableTools = setOf("set_volume", "toggle_flashlight", "open_app", "get_battery_status", "get_current_time")
    }
}

private fun SavedLocalTask.withStep(index: Int, step: SavedTaskStep) =
    copy(steps = steps.mapIndexed { position, old -> if (position == index) step else old })
