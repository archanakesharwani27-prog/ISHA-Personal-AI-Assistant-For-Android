package com.aura.assistant

import com.aura.assistant.execution.*
import com.google.gson.JsonObject
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DurableTaskRunnerTest {
    private class Store(var task: SavedLocalTask) : LocalTaskStore {
        var failWrite = false
        override fun read(owner: String, id: String): SavedLocalTask {
            check(owner == task.owner && id == task.id)
            return task
        }
        @Synchronized override fun update(owner: String, id: String, change: (SavedLocalTask) -> SavedLocalTask): SavedLocalTask {
            check(!failWrite)
            task = change(read(owner, id))
            return task
        }
    }
    private fun task(vararg names: String) = SavedLocalTask(owner = "guest", title = "test", createdAt = 100,
        steps = names.mapIndexed { index, name -> SavedTaskStep(LocalStep(name, JsonObject(), dependsOnPrevious = index == 0)) })
    private fun verified() = JsonObject().apply { addProperty("status", "success"); addProperty("verified", true) }
    private suspend fun DurableTaskRunner.go(store: Store, resume: Boolean = false, execute: suspend (LocalStep) -> JsonObject) =
        run(store.task.owner, store.task.id, { true }, resume, now = { 101 }, execute = execute)

    @Test fun recoveredActionIsNotReplayedButIndependentPendingActionCanResume() = runBlocking {
        val initial = task("create_alarm", "set_volume")
        val store = Store(initial.copy(steps = initial.steps.mapIndexed { index, step ->
            if (index == 0) step.copy(phase = LocalTaskPhase.RUNNING) else step
        }).recoverInterrupted())
        val calls = mutableListOf<String>()
        val result = DurableTaskRunner(store).go(store, resume = true) { calls += it.name; verified() }
        assertEquals(listOf("set_volume"), calls)
        assertEquals("unverified", result.steps.first().result!!.get("status").asString)
        assertEquals("Result confirm nahi hua", result.status(101))
    }

    @Test fun dependentStepsPauseWhileIndependentActionsRun() = runBlocking {
        val initial = task("create_alarm", "open_app", "set_volume")
        val store = Store(initial.copy(steps = initial.steps.mapIndexed { i, step ->
            if (i == 1) step.copy(command = step.command.copy(dependsOnPrevious = true)) else step
        }))
        val calls = mutableListOf<String>()
        val result = DurableTaskRunner(store).go(store) {
            calls += it.name
            if (it.name == "create_alarm") JsonObject().apply { addProperty("status", "unverified") } else verified()
        }
        assertEquals(listOf("create_alarm", "set_volume"), calls)
        assertEquals(LocalTaskPhase.PAUSED, result.steps[1].phase)
    }

    @Test fun cancellationRecordsInflightResultAndStopsFollowingSteps() = runBlocking {
        val store = Store(task("set_volume", "open_app"))
        var calls = 0
        val result = DurableTaskRunner(store).go(store) {
            calls++
            store.update("guest", store.task.id) { it.copy(cancelled = true) }
            verified()
        }
        assertEquals(1, calls)
        assertEquals("Cancelled", result.status(101))
        assertTrue(result.steps.first().result!!.get("verified").asBoolean)
        assertEquals(LocalTaskPhase.PENDING, result.steps.last().phase)
    }

    @Test fun duplicateConcurrentResumeDoesNotRepeatAnEffect() = runBlocking {
        val store = Store(task("set_volume"))
        val runner = DurableTaskRunner(store)
        var effects = 0
        (1..100).map { async { runner.go(store, resume = true) { effects++; delay(1); verified() } } }.awaitAll()
        assertEquals(1, effects)
    }

    @Test fun coroutineInterruptionPersistsUncertaintyBeforeResume() = runBlocking {
        val store = Store(task("create_alarm", "set_volume"))
        val runner = DurableTaskRunner(store)
        val started = CompletableDeferred<Unit>()
        val job = launch { runner.go(store) { started.complete(Unit); awaitCancellation() } }
        started.await()
        job.cancelAndJoin()
        assertEquals(LocalTaskPhase.FINISHED, store.task.steps.first().phase)
        var effects = 0
        runner.go(store, resume = true) { effects++; verified() }
        assertEquals(1, effects)
    }

    @Test fun persistenceFailurePreventsDeviceAction() = runBlocking {
        val store = Store(task("set_volume")).apply { failWrite = true }
        var effects = 0
        try {
            DurableTaskRunner(store).go(store) { effects++; verified() }
            fail("Write failure must not be ignored")
        } catch (_: IllegalStateException) { }
        assertEquals(0, effects)
    }

    @Test fun expiredAndInactiveAccountTasksDoNotExecute() = runBlocking {
        val store = Store(task("open_app"))
        val runner = DurableTaskRunner(store)
        var effects = 0
        runner.run("guest", store.task.id, { true }, now = { 400_000 }) { effects++; verified() }
        runner.run("guest", store.task.id, { false }, now = { 101 }) { effects++; verified() }
        assertEquals(0, effects)
        assertEquals("Expired · nayi request dein", store.task.status(400_000))
        try { runner.run("another-account", store.task.id, { true }) { effects++; verified() }; fail("Wrong owner") }
        catch (_: IllegalStateException) { }
    }

    @Test fun resumeRequiresFreshRequestForScreenAndCommunicationSteps() = runBlocking {
        val store = Store(task("click_screen", "send_message", "create_alarm", "set_volume"))
        val calls = mutableListOf<String>()
        DurableTaskRunner(store).go(store, resume = true) { calls += it.name; verified() }
        assertEquals(listOf("set_volume"), calls)
        assertEquals(3, store.task.steps.count { it.phase == LocalTaskPhase.PAUSED })
    }
}
