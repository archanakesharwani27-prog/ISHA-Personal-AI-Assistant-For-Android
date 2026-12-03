package com.aura.assistant.data

data class SavedTitleChoice(val optionsMessageId: String, val title: String)

/** Rebuild decisions from the session journal, including chats saved before this feature. */
internal object ConversationContext {
    data class Choice(val value: String, val messageId: String)
    data class Options(val topic: String, val sourceId: String, val titles: List<String>,
                       val choices: MutableList<Choice> = mutableListOf(), var captionInstruction: Choice? = null)
    data class Prepared(val notes: String, val answer: String?, val history: List<ChatMessage>, val selection: SavedTitleChoice?) {
        fun voiceText() = (listOf(notes) + history.map { "${it.role}: ${it.text}" })
            .filter(String::isNotBlank).joinToString("\n")
    }

    private val item = Regex("""^\s*(?:\*\*)?(?:\d{1,2}[.):]\s*|\d\uFE0F?\u20E3\s*|[-*•]\s+)(.+)$""")
    private val ordinals = listOf("pehla|pehle|pahla|first|1st|पहला",
        "doosra|doosre|dusra|dusre|second|2nd|दूसरा", "teesra|tisra|third|3rd|तीसरा")
    private val order = ordinals.map { Regex("""(?:^|\s)(?:$it)(?:\s|$)""", RegexOption.IGNORE_CASE) }
    private val choose = Regex("""\b(rakh|rakho|lo|choose|select|chuno|final|use|kar do|kardo|pick|lete)\b""", RegexOption.IGNORE_CASE)
    private val generic = setOf("video","videos","title","titles","liye","mere","iske","uske","teen","options","suggest","batao","banao","chahiye","do","the","for","give","ideas","mujhe","ka","ki","ke","mein")

    private fun targets(groups: List<Options>, text: String): List<Options> {
        val terms = ChatRecall.terms(text) - generic
        val scores = groups.map { group -> group to (ChatRecall.terms(group.topic) - generic).intersect(terms).size }
        val best = scores.maxOfOrNull { it.second } ?: return emptyList()
        return if (best == 0) groups else scores.filter { it.second == best }.map { it.first }
    }

    fun prepare(session: String, all: List<ChatMessage>, prompt: String): Prepared {
        val rows = all.filter { it.sessionId == session && !it.isStreaming && it.text.isNotBlank() }
        val groups = mutableListOf<Options>()
        var lastUser = ""
        var offered: Options? = null
        fun selection(text: String): Pair<Options, String>? {
            if (!choose.containsMatchIn(text) || '?' in text) return null
            val index = order.indexOfFirst { it.containsMatchIn(text.trim()) }
            if (index < 0) return null
            if (offered == null && !Regex("""\b(title|wala|wali|one)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
            val candidates = targets(groups, text)
            val group = candidates.singleOrNull() ?: offered?.takeIf { it in candidates } ?: return null
            return group.titles.getOrNull(index)?.let { group to it }
        }
        for (row in rows) {
            if (row.role == MessageRole.USER) {
                val saved = row.titleChoice
                val linked = saved?.let { choice -> groups.findLast { it.sourceId == choice.optionsMessageId }
                    ?.takeIf { choice.title in it.titles }?.let { it to choice.title } }
                (linked ?: selection(row.text))?.let { (group, value) -> group.choices.add(Choice(value, row.id)) }
                val instruction = row.text.lowercase()
                if ("caption" in instruction && "hamesha" !in instruction && "always" !in instruction &&
                    Regex("""\b(chhota|short|formal|casual|funny|lamba|long|chota)\b""").containsMatchIn(instruction) &&
                    Regex("""\b(rakho|rakhna|karo|kar do|make|keep|likho|banao)\b""").containsMatchIn(instruction) &&
                    '?' !in instruction) {
                    targets(groups, row.text).singleOrNull()?.captionInstruction = Choice(row.text.take(240), row.id)
                }
                lastUser = row.text
                offered = null
            } else if (row.role == MessageRole.ASSISTANT && (lastUser.contains("title", true) || row.text.contains("title", true))) {
                val titles = row.text.lineSequence().mapNotNull { item.matchEntire(it)?.groupValues?.get(1) }
                    .map { it.trim('*',' ','"','“','”').take(240) }.take(10).toList()
                if (titles.size >= 2) {
                    offered = Options(lastUser.take(180), row.id, titles)
                    groups.add(offered!!)
                }
            }
        }
        val relevant = targets(groups, prompt)
        val selected = selection(prompt)
        val titleQuery = Regex("""\b(title|caption|video|wala|wali|doosra|pehla)\b""", RegexOption.IGNORE_CASE).containsMatchIn(prompt)
        val compound = Regex("""\b(aur|and|phir|then)\b""", RegexOption.IGNORE_CASE).containsMatchIn(prompt)
        val refersBack = Regex("""\b(us|is|usi|iss|uss|uska|wo|woh|wahi|wala|wali|that|chosen|selected|chuna)\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(prompt) || order.any { it.containsMatchIn(prompt) }
        val answer = when {
            selected != null && !compound -> "Theek hai, title “${selected.second}” rakhte hain."
            titleQuery && refersBack && relevant.size > 1 && selected == null -> "Kaunsa project? " +
                relevant.takeLast(4).joinToString(" / ") { it.topic }
            else -> null
        }
        val recall = relevant.singleOrNull()?.choices.orEmpty()
        val asksWhich = Regex("""\b(kaunsa|kaun sa|konsa|which|kya tha|kya hai)\b""", RegexOption.IGNORE_CASE).containsMatchIn(prompt)
        val direct = if (asksWhich && "title" in prompt.lowercase() && recall.isNotEmpty()) {
            if (Regex("""\b(purana|pehle|previous|old)\b""", RegexOption.IGNORE_CASE).containsMatchIn(prompt))
                recall.dropLast(1).lastOrNull()?.let { "Pichhla title: " + it.value }
            else "Abhi chuna hua title: " + recall.last().value
        } else null
        val relevantNotes = if (prompt.isBlank() || titleQuery || refersBack) relevant else emptyList()
        val previousNotes = relevantNotes.takeLast(5).joinToString("\n") { group ->
            val now = group.choices.lastOrNull()?.value ?: "undecided"
            val earlier = group.choices.dropLast(1).takeLast(3).joinToString { it.value }
            "Project: ${group.topic}; current title: $now; previous choices: $earlier; caption instruction: ${group.captionInstruction?.value.orEmpty()}; options: ${group.titles.joinToString(" / ")}"
        }
        val notes = if (selected != null) "Selected now: " + selected.second + "\n" + previousNotes else previousNotes
        val allowance = (8000 - prompt.toByteArray().size - 100).coerceAtLeast(0)
        val boundedNotes = fitBytes(notes, minOf(3200, allowance))
        var remaining = allowance - boundedNotes.toByteArray().size
        val recent = mutableListOf<ChatMessage>()
        for (row in rows.asReversed().take(16)) {
            val text = row.text.take(600)
            val cost = text.toByteArray().size + 40
            if (cost > remaining) break
            recent.add(row.copy(text = text))
            remaining -= cost
        }
        val older = if (prompt.isBlank()) emptyList() else ChatRecall.bestMatches(rows.dropLast(recent.size), ChatRecall.terms(prompt))
        for (row in older) {
            val text = row.text.take(400)
            val cost = text.toByteArray().size + 40
            if (cost <= remaining) {
                recent.add(row.copy(text = text))
                remaining -= cost
            }
        }
        return Prepared(boundedNotes, answer ?: direct, recent.sortedBy { it.timestamp },
            selected?.let { SavedTitleChoice(it.first.sourceId, it.second) })
    }

    private fun fitBytes(text: String, limit: Int): String {
        var count = 0
        var end = 0
        while (end < text.length) {
            val point = text.codePointAt(end)
            val bytes = when { point < 128 -> 1; point < 2048 -> 2; point < 65536 -> 3; else -> 4 }
            if (count + bytes > limit) break
            count += bytes
            end += Character.charCount(point)
        }
        return text.substring(0, end)
    }
}
