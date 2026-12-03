package com.aura.assistant

import com.aura.assistant.execution.ScreenControl
import com.aura.assistant.execution.ScreenControlPolicy
import org.junit.Assert.*
import org.junit.Test

class ScreenControlPolicyTest {
    @Test fun repeatedLabelsOnOneButtonAreDeduplicatedButTwoButtonsNeedClarification() {
        val button = ScreenControl("button-1", text = "Send")
        assertEquals("button-1", ScreenControlPolicy.clickTarget("send", listOf(button, button.copy(description = "Send"))))
        assertNull(ScreenControlPolicy.clickTarget("Send", listOf(button, button.copy(key = "button-2"))))
    }
    @Test fun partialLabelsAndSymbolsCannotSelectOtherActions() {
        val controls = listOf(ScreenControl("payment", text = "Send money"), ScreenControl("delete", text = "Delete"), ScreenControl("close", text = "Close"))
        assertNull(ScreenControlPolicy.clickTarget("Send", controls))
        assertNull(ScreenControlPolicy.clickTarget("-", controls))
        assertNull(ScreenControlPolicy.clickTarget("x", controls))
    }
    @Test fun ambiguousAliasCannotBeIgnoredInFavourOfAnotherControl() {
        val controls = listOf(ScreenControl("send-1", text = "Send"), ScreenControl("send-2", text = "Send"), ScreenControl("save", text = "Save"))
        assertNull(ScreenControlPolicy.clickTargets(listOf("Send", "Save"), controls))
        assertEquals("save", ScreenControlPolicy.clickTargets(listOf("Missing alias", "Save"), controls))
    }
    @Test fun hiddenAndDisabledMatchesAreNotActionableAndResourceIdsAreExact() {
        val controls = listOf(ScreenControl("hidden", text = "Send", visible = false), ScreenControl("disabled", text = "Send", enabled = false),
            ScreenControl("real", resourceId = "com.example:id/send_button"))
        assertNull(ScreenControlPolicy.clickTarget("Send", controls))
        assertEquals("real", ScreenControlPolicy.clickTarget("send_button", controls))
        assertNull(ScreenControlPolicy.clickTarget("send_but", controls))
    }
    @Test fun hindiAndHinglishLabelsMatchWithoutPartialGuessing() {
        assertEquals("one", ScreenControlPolicy.clickTarget("  भेजें  ", listOf(ScreenControl("one", text = "भेजें"))))
        assertEquals("two", ScreenControlPolicy.clickTarget("ISHA   kholo", listOf(ScreenControl("two", description = "isha kholo"))))
    }
    @Test fun focusedPasswordIsRejectedInsteadOfTypingInAnotherField() {
        val controls = listOf(ScreenControl("password", editable = true, focused = true, password = true), ScreenControl("search", editable = true))
        assertNull(ScreenControlPolicy.inputTarget(controls))
    }
    @Test fun multipleUnfocusedInputsRequireASelection() {
        val first = ScreenControl("first", editable = true)
        val second = ScreenControl("second", editable = true)
        assertNull(ScreenControlPolicy.inputTarget(listOf(first, second)))
        assertEquals("second", ScreenControlPolicy.inputTarget(listOf(first, second.copy(focused = true))))
    }
    @Test fun exactTypingEvidenceCannotComeFromPrefixOrNoneditableText() {
        val field = ScreenControl("field", text = "ISHA probe text 123", editable = true, focused = true)
        val echo = ScreenControl("echo", text = "ISHA probe text 999")
        assertFalse(ScreenControlPolicy.exactInputText("ISHA probe text 999", listOf(field, echo)))
        assertTrue(ScreenControlPolicy.exactInputText("ISHA probe text 123", listOf(field, echo)))
        assertFalse(ScreenControlPolicy.exactInputText("ISHA probe text 123 ", listOf(field)))
    }
}
