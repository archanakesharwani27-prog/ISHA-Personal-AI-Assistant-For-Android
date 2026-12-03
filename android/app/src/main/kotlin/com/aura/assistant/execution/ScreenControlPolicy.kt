package com.aura.assistant.execution

import java.util.Locale

/** One actionable control; child labels share the clickable parent's key. */
data class ScreenControl(
    val key: String,
    val text: String = "",
    val description: String = "",
    val resourceId: String = "",
    val visible: Boolean = true,
    val enabled: Boolean = true,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val password: Boolean = false
)

object ScreenControlPolicy {
    private fun normalize(value: String) = value.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    /** Never turn a missing or ambiguous label into a different tap. */
    fun clickTarget(query: String, controls: List<ScreenControl>): String? = clickTargets(listOf(query), controls)

    fun clickTargets(queries: List<String>, controls: List<ScreenControl>): String? {
        val wanted = queries.map(::normalize).filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return null
        return controls.filter { control ->
            control.visible && control.enabled && listOf(control.text, control.description,
                control.resourceId, control.resourceId.substringAfter(":id/", "")).any {
                it.isNotBlank() && normalize(it) in wanted
            }
        }.map { it.key }.distinct().singleOrNull()
    }

    fun inputTarget(controls: List<ScreenControl>): String? {
        val editable = controls.filter { it.visible && it.enabled && it.editable }
        val focused = editable.filter { it.focused }
        val candidate = if (focused.isNotEmpty()) focused.singleOrNull() else editable.singleOrNull()
        return candidate?.takeUnless { it.password }?.key
    }

    fun exactInputText(expected: String, controls: List<ScreenControl>): Boolean {
        val target = inputTarget(controls) ?: return false
        return controls.singleOrNull { it.key == target }?.text == expected
    }
}
