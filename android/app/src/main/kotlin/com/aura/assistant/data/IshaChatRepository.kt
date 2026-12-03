package com.aura.assistant.data

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.UUID

data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "New Chat",
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis()
)

enum class MessageRole {
    USER,
    ASSISTANT,
    TOOL
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val sessionId: String,
    val role: MessageRole,
    var text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolResult: String? = null,
    var isStreaming: Boolean = false,
    val imageUri: String? = null,
    var titleChoice: SavedTitleChoice? = null
)

/**
 * Local persistent storage repository for conversations.
 * Stores sessions and chat message history in internal JSON files.
 */
class IshaChatRepository(private val context: Context, initialUserId: String = "guest") {

    companion object {
        private const val TAG = "IshaChatRepo"
        private const val SESSIONS_FILE = "chat_sessions.json"
        private const val CHATS_DIR = "isha_chats"
        private val META_QUERY_TERMS = setOf(
            "chat", "pichhli", "pichli", "purani", "previous", "past", "conversation",
            "pehle", "wali", "doosri", "dusri", "earlier", "last", "humne", "baat",
            "batao", "bataiye", "remember", "decide", "hua", "time"
        )

        /**
         * Scored cross-session search reusing [ChatRecall.terms] token matching,
         * excluding metadata words and the currently active session.
         */
        fun searchAcrossSessions(
            query: String,
            sessionsWithMessages: List<Pair<ChatSession, List<ChatMessage>>>,
            excludeSessionId: String? = null,
            maxResults: Int = 4
        ): List<String> {
            val rawTerms = ChatRecall.terms(query)
            val terms = rawTerms.filterNot { it in META_QUERY_TERMS }.toSet().ifEmpty { rawTerms }
            if (terms.isEmpty()) return emptyList()
            val cleanLower = query.lowercase().trim()

            data class ScoredMatch(
                val sessionId: String,
                val score: Int,
                val timestamp: Long,
                val dedupKey: Pair<MessageRole, String>,
                val line: String
            )

            val hits = mutableListOf<ScoredMatch>()
            for ((session, msgs) in sessionsWithMessages) {
                if (excludeSessionId != null && session.id == excludeSessionId) continue
                val titleTerms = ChatRecall.terms(session.title)
                val latestChoice = msgs.lastOrNull { it.titleChoice != null }?.titleChoice
                val sessionContextTerms = msgs.asSequence()
                    .filter { it.role != MessageRole.TOOL && it.text.isNotBlank() }
                    .flatMap { ChatRecall.terms(it.text).asSequence() }
                    .toSet()

                for (msg in msgs) {
                    if (msg.role == MessageRole.TOOL || msg.text.isBlank()) continue
                    val msgTerms = ChatRecall.terms(msg.text) + titleTerms
                    val overlap = msgTerms.intersect(terms).size
                    val decisionChoice = msg.titleChoice
                    val decisionOverlap = decisionChoice?.let { tc ->
                        (ChatRecall.terms(tc.title) + sessionContextTerms).intersect(terms).size
                    } ?: 0
                    val lower = msg.text.lowercase()
                    val phraseBonus = if (cleanLower.length >= 6 && lower.contains(cleanLower)) 2 else 0
                    val decisionBonus = if (decisionChoice != null && decisionOverlap > 0) {
                        8 + if (decisionChoice.title == latestChoice?.title) 3 else 0
                    } else 0
                    val totalScore = (overlap * 3) + (decisionOverlap * 2) + decisionBonus + phraseBonus
                    if (totalScore > 0) {
                        val prefix = if (msg.role == MessageRole.USER) "Boss" else "Isha"
                        val summaryText = if (decisionChoice != null) {
                            "${msg.text.take(90)} -> Decided title: \"${decisionChoice.title}\""
                        } else {
                            msg.text.take(180)
                        }
                        hits += ScoredMatch(
                            sessionId = session.id,
                            score = totalScore,
                            timestamp = msg.timestamp,
                            dedupKey = msg.role to summaryText,
                            line = "[Session: ${session.title}] $prefix: \"$summaryText\""
                        )
                    }
                }
            }
            val sorted = hits.asSequence()
                .sortedWith(compareByDescending<ScoredMatch> { it.score }.thenByDescending { it.timestamp })
                .distinctBy { it.dedupKey }
                .toList()
            if (sorted.isEmpty()) return emptyList()

            // Pick top hit per distinct matching session first so no single chat crowds out confirmed decisions in other chats.
            val primaryPerSession = sorted.distinctBy { it.sessionId }.take(maxResults)
            val chosenKeys = primaryPerSession.map { it.dedupKey }.toHashSet()
            val remainder = sorted.filter { it.dedupKey !in chosenKeys }.take((maxResults - primaryPerSession.size).coerceAtLeast(0))
            return (primaryPerSession + remainder)
                .sortedWith(compareByDescending<ScoredMatch> { it.score }.thenByDescending { it.timestamp })
                .map { it.line }
        }

        fun sanitizeUserId(uid: String): String {
            val clean = uid.trim().lowercase()
            return if (clean.isBlank()) "guest" else clean.replace(Regex("[^a-zA-Z0-9_]"), "_")
        }
    }

    private val gson = Gson()
    @Volatile private var currentUserId: String = sanitizeUserId(initialUserId)
    private var cachedSessions: MutableList<ChatSession>? = null

    private fun getUserDir(): File {
        val dir = File(context.filesDir, "$CHATS_DIR/user_$currentUserId")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private val activeChats = context.getSharedPreferences("active_chats", Context.MODE_PRIVATE)
    @Synchronized fun activeChat(): String = activeChats.getString(currentUserId, "").orEmpty()
    @Synchronized fun setActiveChat(id: String) {
        activeChats.edit().putString(currentUserId, id).apply()
    }

    private fun getSessionsFile(): File = File(getUserDir(), SESSIONS_FILE)

    @Synchronized
    fun switchUser(userId: String) {
        val clean = sanitizeUserId(userId)
        if (clean != currentUserId) {
            Log.i(TAG, "Switching chat partition strictly: $currentUserId -> $clean")
            currentUserId = clean
            cachedSessions = null
            val dir = getUserDir()
            if (!dir.exists()) {
                dir.mkdirs()
            }
        }
    }

    @Synchronized
    fun upsertSessionAndMessages(session: ChatSession, messages: List<ChatMessage>) {
        val sessions = getAllSessions()
        val idx = sessions.indexOfFirst { it.id == session.id }
        if (idx >= 0) {
            sessions[idx] = session
        } else {
            sessions.add(0, session)
        }
        sessions.sortByDescending { it.updatedAt }
        saveSessions(sessions)

        if (messages.isNotEmpty()) {
            val file = File(getUserDir(), "session_${session.id}.json")
            file.writeText(gson.toJson(messages))
        }
    }

    @Synchronized
    fun getCurrentUserId(): String = currentUserId

    @Synchronized
    fun getAllSessions(): MutableList<ChatSession> {
        val cached = cachedSessions
        if (cached != null) {
            return cached.toMutableList()
        }
        val sessionsFile = getSessionsFile()
        return try {
            if (!sessionsFile.exists()) {
                val defaultSession = ChatSession(title = "New Chat")
                val list = mutableListOf(defaultSession)
                saveSessions(list)
                list
            } else {
                val json = sessionsFile.readText()
                val type = object : TypeToken<MutableList<ChatSession>>() {}.type
                val list: MutableList<ChatSession>? = gson.fromJson(json, type)
                if (list.isNullOrEmpty()) {
                    val defaultSession = ChatSession(title = "New Chat")
                    val newList = mutableListOf(defaultSession)
                    saveSessions(newList)
                    newList
                } else {
                    list.sortByDescending { it.updatedAt }
                    cachedSessions = list.toMutableList()
                    list
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading sessions", e)
            mutableListOf(ChatSession(title = "New Chat"))
        }
    }

    /** Search only when recall is requested, keeping conversations in their original deletable files. */
    @Synchronized
    fun searchSavedMessages(query: String): List<ChatMessage> {
        val queryTerms = ChatRecall.terms(query)
        if (queryTerms.isEmpty()) return emptyList()
        val matches = ArrayList<ChatMessage>()
        for (session in getAllSessions()) {
            val messages = getMessages(session.id)
            matches += ChatRecall.bestMatches(messages, queryTerms)
        }
        return ChatRecall.bestMatches(matches, queryTerms)
    }

    @Synchronized
    fun createSession(title: String = "New Chat"): ChatSession {
        val sessions = getAllSessions()
        val newSession = ChatSession(title = title)
        sessions.add(0, newSession)
        saveSessions(sessions)
        return newSession
    }

    @Synchronized
    fun renameSession(sessionId: String, newTitle: String) {
        val sessions = getAllSessions()
        val session = sessions.find { it.id == sessionId }
        if (session != null) {
            session.title = newTitle.trim()
            session.updatedAt = System.currentTimeMillis()
            saveSessions(sessions)
        }
    }

    @Synchronized
    fun deleteSession(sessionId: String) {
        val sessions = getAllSessions()
        sessions.removeAll { it.id == sessionId }
        if (sessions.isEmpty()) {
            sessions.add(ChatSession(title = "New Chat"))
        }
        saveSessions(sessions)

        val sessionMsgFile = File(getUserDir(), "session_$sessionId.json")
        if (sessionMsgFile.exists()) {
            sessionMsgFile.delete()
        }
    }

    @Synchronized
    fun clearAllSessions(): ChatSession {
        val defaultSession = ChatSession(title = "New Chat")
        saveSessions(mutableListOf(defaultSession))
        getUserDir().listFiles()?.forEach { file ->
            if (file.name.startsWith("session_")) {
                file.delete()
            }
        }
        return defaultSession
    }

    @Synchronized
    fun saveSessions(sessions: List<ChatSession>) {
        try {
            cachedSessions = sessions.toMutableList()
            getSessionsFile().writeText(gson.toJson(sessions))
        } catch (e: Exception) {
            Log.e(TAG, "Error saving sessions", e)
        }
    }

    @Synchronized
    fun getMessages(sessionId: String): MutableList<ChatMessage> {
        val file = File(getUserDir(), "session_$sessionId.json")
        return try {
            if (!file.exists()) {
                mutableListOf()
            } else {
                val json = file.readText()
                val type = object : TypeToken<MutableList<ChatMessage>>() {}.type
                gson.fromJson(json, type) ?: mutableListOf()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading messages for session $sessionId", e)
            mutableListOf()
        }
    }

    @Synchronized
    fun saveMessages(sessionId: String, messages: List<ChatMessage>) {
        try {
            val file = File(getUserDir(), "session_$sessionId.json")
            file.writeText(gson.toJson(messages))

            // Update session timestamp
            val sessions = getAllSessions()
            sessions.find { it.id == sessionId }?.let { session ->
                session.updatedAt = System.currentTimeMillis()
                // Auto-title if it's currently "New Chat" and user sent first message
                if (session.title == "New Chat") {
                    val firstUserMsg = messages.firstOrNull { it.role == MessageRole.USER }
                    if (firstUserMsg != null) {
                        val preview = firstUserMsg.text.take(30).trim()
                        session.title = if (firstUserMsg.text.length > 30) "$preview..." else preview
                    }
                }
                saveSessions(sessions)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving messages for session $sessionId", e)
        }
    }

    /**
     * Cross-Session Context Recall: Searches prior conversations using scored topic tokens & recency.
     */
    @Synchronized
    @JvmOverloads
    fun searchPastConversations(
        query: String,
        maxResults: Int = 4,
        excludeSessionId: String? = null
    ): List<String> {
        val sessionsWithMsgs = getAllSessions().map { it to getMessages(it.id) }
        return searchAcrossSessions(query, sessionsWithMsgs, excludeSessionId, maxResults)
    }
}

/** Backward compatibility alias for AuraChatRepository */
typealias AuraChatRepository = IshaChatRepository

