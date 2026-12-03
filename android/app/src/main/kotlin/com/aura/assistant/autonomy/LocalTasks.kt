package com.aura.assistant.autonomy

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.aura.assistant.execution.*
import com.aura.assistant.memory.MemoryAccount
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/** Local, account-scoped execution journal. No background replay of unfinished actions. */
object LocalTasks {
    private var database: TaskDatabase? = null
    private var runner: DurableTaskRunner? = null

    @Synchronized
    private fun db(context: Context): TaskDatabase = database ?: TaskDatabase(context.applicationContext).also {
        it.recover()
        database = it
        runner = DurableTaskRunner(it)
    }

    suspend fun run(context: Context, steps: List<LocalStep>, execute: suspend (LocalStep) -> JsonObject): List<Pair<LocalStep, JsonObject>> =
        withContext(Dispatchers.IO) {
            try {
                val store = db(context)
                val owner = MemoryAccount.current(context)
                val task = SavedLocalTask(owner = owner, title = steps.joinToString(" → ") { it.name.replace('_', ' ') },
                    steps = steps.map { SavedTaskStep(it.copy(arguments = it.arguments.deepCopy())) })
                store.insert(task) // Persist intent before touching the device.
                checkNotNull(runner).run(owner, task.id, { MemoryAccount.current(context) == owner }, execute = execute).outcomes()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Do not let a provider retry this entire plan after a journal failure.
                steps.map { it to taskResult("unverified", "Task progress save/read nahi hui. Kuch action ho sakta hai; plan repeat nahi kiya. Phone par result check karein.") }
            }
        }

    fun all(context: Context): List<SavedLocalTask> = db(context).all(MemoryAccount.current(context))

    fun cancel(context: Context, id: String) {
        db(context).update(MemoryAccount.current(context), id) { it.copy(cancelled = true) }
    }

    suspend fun resume(context: Context, id: String): SavedLocalTask = withContext(Dispatchers.IO) {
        db(context)
        val owner = MemoryAccount.current(context)
        checkNotNull(runner).run(owner, id, { MemoryAccount.current(context) == owner }, resume = true) {
            ExecutionEngine.executeTool(context, it.name, it.arguments)
        }
    }

    private class TaskDatabase(context: Context) : SQLiteOpenHelper(context, "local_tasks.db", null, 1), LocalTaskStore {
        private val gson = Gson()

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, owner TEXT NOT NULL, created INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE INDEX task_owner ON tasks(owner, created)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        @Synchronized fun insert(task: SavedLocalTask) {
            writableDatabase.insertOrThrow("tasks", null, values(task))
        }

        private fun values(task: SavedLocalTask) = ContentValues().apply {
            put("id", task.id); put("owner", task.owner); put("created", task.createdAt); put("payload", gson.toJson(task))
        }

        @Synchronized override fun read(owner: String, id: String): SavedLocalTask = readableDatabase.query(
            "tasks", arrayOf("payload"), "owner = ? AND id = ?", arrayOf(owner, id), null, null, null
        ).use { cursor ->
            check(cursor.moveToFirst()) { "Task unavailable for this account" }
            gson.fromJson(cursor.getString(0), SavedLocalTask::class.java)
        }

        @Synchronized override fun update(owner: String, id: String, change: (SavedLocalTask) -> SavedLocalTask): SavedLocalTask {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val next = change(read(owner, id))
                check(next.owner == owner && next.id == id)
                check(db.update("tasks", values(next), "owner = ? AND id = ?", arrayOf(owner, id)) == 1)
                db.setTransactionSuccessful()
                return next
            } finally { db.endTransaction() }
        }

        @Synchronized fun all(owner: String): List<SavedLocalTask> = readableDatabase.query(
            "tasks", arrayOf("payload"), "owner = ?", arrayOf(owner), null, null, "created DESC"
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(gson.fromJson(cursor.getString(0), SavedLocalTask::class.java)) } }

        @Synchronized fun recover() {
            val tasks = readableDatabase.query("tasks", arrayOf("payload"), null, null, null, null, null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(gson.fromJson(cursor.getString(0), SavedLocalTask::class.java)) }
            }
            tasks.forEach { old ->
                val next = old.recoverInterrupted()
                if (old != next) update(old.owner, old.id) { next }
            }
        }

    }
}
