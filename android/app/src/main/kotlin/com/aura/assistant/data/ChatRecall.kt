package com.aura.assistant.data

import java.util.Locale

internal object ChatRecall {
    private val words = Regex("[\\p{L}\\p{M}\\p{N}]+")
    private val common = setOf("the", "was", "that", "have", "were", "with", "what", "about",
        "mera", "meri", "mere", "maine", "kya", "tha", "thi", "hai", "mujhe", "yaad",
        "बताओ", "मेरा", "मेरी", "क्या", "याद", "है", "था")

    fun terms(text: String): Set<String> = words.findAll(text.lowercase(Locale.ROOT))
        .map { it.value }.filter { it.length > 1 && it !in common }.toSet()

    fun bestMatches(messages: List<ChatMessage>, query: Set<String>): List<ChatMessage> =
        messages.asSequence()
            .filter { it.role != MessageRole.TOOL && !it.isStreaming && it.text.isNotBlank() }
            .map { it to terms(it.text).intersect(query).size }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<ChatMessage, Int>> { it.second }.thenByDescending { it.first.timestamp })
            .distinctBy { it.first.role to it.first.text }
            .take(5)
            .map { it.first }.toList()
}
