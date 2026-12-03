package com.aura.assistant

import com.aura.assistant.data.*
import com.aura.assistant.autonomy.LocalReminder
import com.aura.assistant.autonomy.ReminderFollowup
import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class ConversationContextTest {
    private fun user(text: String) = ChatMessage(sessionId = "A", role = MessageRole.USER, text = text)
    private fun assistant(text: String) = ChatMessage(sessionId = "A", role = MessageRole.ASSISTANT, text = text)
    private val list = listOf(user("Lucknow video ke liye teen titles do"),
        assistant("1. Subah ka Lucknow\n2. Gali ki chai\n3. Purani dehleez"))

    @Test fun keepsCorrectionAcrossReloadAndLongTopicChanges() {
        for (gap in listOf(5, 25, 100)) {
            val original = list + user("doosra title rakh lo") + assistant("Done") +
                user("pehla wala kar do") + List(gap * 2) { if (it % 2 == 0) user("Football ka kya hua?") else assistant("Match draw tha.") }
            val saved = Gson().toJson(original)
            val loaded = Gson().fromJson(saved, Array<ChatMessage>::class.java).toList()
            val current = ConversationContext.prepare("A", loaded, "Ab kaunsa title hai?")
            assertEquals("Abhi chuna hua title: Subah ka Lucknow", current.answer)
            assertTrue(ConversationContext.prepare("A", loaded, "Purana title kya tha?").answer!!.contains("Gali ki chai"))
            assertTrue(ConversationContext.prepare("A", loaded, "usi title se caption banao").notes.contains("current title: Subah ka Lucknow"))
            assertTrue(ConversationContext.prepare("A", loaded, "").voiceText().contains("current title: Subah ka Lucknow"))
            assertEquals("", ConversationContext.prepare("B", loaded, "").voiceText())
        }
    }

    @Test fun namesBothProjectsAndPreservesEvidence() {
        val selected = ConversationContext.prepare("A", list, "doosra title rakh lo")
        assertEquals(list[1].id, selected.selection?.optionsMessageId)
        val both = list + user("Mumbai video ke liye titles do") + assistant("1. Marine Drive\n2. Local train") +
            user("doosra title rakh lo")
        val result = ConversationContext.prepare("A", both, "us video ka caption banao")
        assertTrue(result.answer!!.contains("Lucknow") && result.answer.contains("Mumbai"))
        assertTrue(ConversationContext.prepare("A", both, "Mumbai video ka caption banao").notes.contains("Local train"))
    }

    @Test fun temporaryCaptionStyleBelongsToTheSelectedProject() {
        val rows = list + user("Is caption ko chhota karo") + user("Mumbai video ke liye titles do") +
            assistant("1. City lights\n2. Station lights") + user("Mumbai caption formal rakho")
        assertTrue(ConversationContext.prepare("A", rows, "Lucknow caption banao").notes.contains("chhota"))
        val mumbai = ConversationContext.prepare("A", rows, "Mumbai caption banao")
        assertTrue(mumbai.notes.contains("formal"))
        assertFalse(mumbai.notes.contains("chhota"))
        assertNull(ConversationContext.prepare("A", rows, "Ek nayi video ke liye titles banao").answer)
    }

    @Test fun changesOnlyMatchingReminderAndReadsItById() {
        var saved = LocalReminder(title = "Samar birthday wish", due = System.currentTimeMillis() + 172800000L)
        val unrelated = saved.copy(id = "other", title = "Samar meeting")
        val result = ReminderFollowup.handle("A", emptyList(), "Samar ki wish 11:55 par kar do",
            { listOf(saved, unrelated) }) { item, due ->
            assertEquals(saved.id, item.id)
            saved = item.copy(due = due)
            true
        }
        assertEquals(saved.id, result?.id)
        val rows = listOf(ChatMessage(sessionId = "A", role = MessageRole.TOOL, text = "Updated",
            toolName = "reminder_followup", toolArgs = result!!.id))
        val reply = ReminderFollowup.handle("A", rows, "Ab kitne baje scheduled hai?",
            { listOf(saved, unrelated) }) { _, _ -> error("Read triggered an update") }
        assertTrue(reply!!.text.contains("11:55"))
        assertNull(ReminderFollowup.handle("B", rows, "Ab kitne baje scheduled hai?",
            { error("Wrong chat") }) { _, _ -> false })

        val createdToolRows = listOf(ChatMessage(sessionId = "A", role = MessageRole.TOOL, text = "Created",
            toolName = "create_reminder", toolArgs = saved.id))
        val eveningUpdate = ReminderFollowup.handle("A", createdToolRows, "raat 11:58 par kar do",
            { listOf(saved, unrelated) }) { item, due ->
            assertEquals(saved.id, item.id)
            saved = item.copy(due = due)
            true
        }
        assertNotNull(eveningUpdate)
        val afterUpdate = ReminderFollowup.handle("A", createdToolRows, "Ab kitne baje scheduled hai?",
            { listOf(saved, unrelated) }) { _, _ -> error("Read triggered an update") }
        assertTrue(afterUpdate!!.text.contains("23:58"))
    }

    @Test fun comparesFastPathHistoryBytesOnSameCaptionRequest() {
        val prompt = "usi title se caption banao"
        val rows = list + user("doosra title rakh lo") + List(100) { assistant("Football match draw tha.") }
        val before = (rows.takeLast(6).joinToString("") { it.text.take(600) } + prompt).toByteArray().size
        val prepared = ConversationContext.prepare("A", rows, prompt)
        val after = (prepared.history.joinToString("") { it.text } + prompt + prepared.notes).toByteArray().size
        assertFalse(rows.takeLast(6).any { it.text.contains("Gali ki chai") })
        assertTrue(prepared.notes.contains("current title: Gali ki chai"))
        println("Fixture fast-path text bytes, excluding system/tools/JSON: before=$before after=$after")
    }

    @Test fun unicodeHistoryStaysBounded() {
        val long = List(100) { assistant("सुबह".repeat(400)) }
        val result = ConversationContext.prepare("A", long, "और बताओ")
        assertTrue(result.voiceText().toByteArray().size < 8000)
    }

    @Test fun parsesKeycapEmojiNumberedTitlesAndSwitchesWithPehlaWala() {
        val rows = listOf(
            user("Lucknow chai video ke liye 3 titles suggest karo"),
            assistant("1️⃣ “Lucknow Ki Chai: Ek Shahi Anubhav”\n2️⃣ “Chai Ki Duniya: Lucknow Edition”\n3️⃣ “Lucknow Ki Chai: Rang, Swad”"),
            user("doosra title rakh lo"),
            assistant("Done"),
            user("Chai ke saath snack?"),
            assistant("1. Samosa\n2. Bun maska")
        )
        val firstSelected = ConversationContext.prepare("A", rows, "Ab kaunsa title hai?")
        assertEquals("Abhi chuna hua title: Chai Ki Duniya: Lucknow Edition", firstSelected.answer)

        val switched = ConversationContext.prepare("A", rows, "pehla wala kar do")
        assertEquals("Lucknow Ki Chai: Ek Shahi Anubhav", switched.selection?.title)
    }

    @Test fun toolRouterIgnoresInjectedContextMetadataAndCreativeVideoPrompts() {
        val enrichedPrompt = "Ek aur video edit kar raha hoon — Udaipur lake sunset walk vlog ke liye 3 numbered titles suggest karo" +
            "\n\n[Decisions from this chat]\nProject: Jaipur evening street food vlog; current title: Jaipur Ki Raat"
        val routed = com.aura.assistant.ai.IshaToolRouter.resolveToolNamesForPrompt(
            prompt = enrichedPrompt,
            recentTools = listOf("conversation_context", "get_current_time"),
            recentUserPrompts = listOf("usi title se caption banao")
        )
        assertTrue("Creative title/caption prompts must not attach send_whatsapp or media tools, got: $routed", routed.isEmpty())

        val playback = com.aura.assistant.ai.IshaToolRouter.resolveToolNamesForPrompt("YouTube par Jaipur street food video chalao")
        assertTrue("play_youtube" in playback)
    }

    @Test fun ignoresBoldMarkdownIntroBeforeNumberedTitlesAndAllowsReminderCreation() {
        val rows = listOf(
            user("Udaipur lake sunset walk vlog ke liye 3 numbered titles suggest karo"),
            assistant("**Boss, yeh 3 numbered titles try karo:**\n\n1. **Udaipur Sunset Walk: Lake Ki Shanti**\n2. **Lake Udaipur Sunset: A Walk Through Dreams**\n3. **Sunset Stroll by Udaipur Lake: Colors of Evening**")
        )
        val pickedThird = ConversationContext.prepare("A", rows, "teesra title rakh lo")
        assertEquals("Sunset Stroll by Udaipur Lake: Colors of Evening", pickedThird.selection?.title)

        val createNotIntercepted = ReminderFollowup.handle("A", emptyList(),
            "Samar birthday wish aaj raat 11:50 par remind kar do", { emptyList() }) { _, _ -> false }
        assertNull("Reminder creation command must fall through to OfflineReflexEngine/create_reminder", createNotIntercepted)
    }
}
