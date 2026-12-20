package com.aura.assistant

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.aura.assistant.ai.IshaMemoryManager
import com.aura.assistant.ai.IshaToolRouter
import com.aura.assistant.ai.IshaVoiceContextBridge
import com.aura.assistant.ai.IshaWeatherEngine
import com.aura.assistant.auth.IshaAuthManager
import com.aura.assistant.brain.EffortMode
import com.aura.assistant.brain.IshaSpeechCorrector
import com.aura.assistant.brain.IshaUnifiedCommandHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class MergedFeaturesRegressionTest {

    @Test
    fun unifiedAtPickerDetectsMentionsAndSlashMigrationCleanly() {
        assertEquals("", IshaUnifiedCommandHub.detectActiveMentionQuery("@"))
        assertEquals("wha", IshaUnifiedCommandHub.detectActiveMentionQuery("send msg @wha"))
        assertNull("Emails must not trigger @ picker", IshaUnifiedCommandHub.detectActiveMentionQuery("mail ansh@gmail.com"))

        assertTrue(IshaUnifiedCommandHub.isSlashMigrationHintVisible("/"))
        assertTrue(IshaUnifiedCommandHub.isSlashMigrationHintVisible("/search"))
        assertFalse(IshaUnifiedCommandHub.isSlashMigrationHintVisible("check /folder/path info"))
        assertEquals("@search", IshaUnifiedCommandHub.replaceLeadingSlashWithAt("/search"))

        val waMatches = IshaUnifiedCommandHub.filterSuggestions("wha")
        assertTrue(waMatches.any { it.trigger == "WhatsApp" })

        val applied = IshaUnifiedCommandHub.applyMentionSelection("open @wh", waMatches.first { it.trigger == "WhatsApp" })
        assertEquals("open @WhatsApp ", applied)
    }

    @Test
    fun parsePromptMentionsForcesRequestedToolsAndPreservesEmails() {
        val parsedSkill = IshaUnifiedCommandHub.parsePromptMentions(null, "@DeepResearch Android 16 background changes")
        assertTrue("Expected search_internet forced tool", "search_internet" in parsedSkill.forcedTools)
        assertTrue("Expected get_latest_news forced tool", "get_latest_news" in parsedSkill.forcedTools)
        assertEquals("Android 16 background changes", parsedSkill.cleanedPrompt)
        assertTrue(parsedSkill.skillDirectives.isNotEmpty())

        val parsedEmail = IshaUnifiedCommandHub.parsePromptMentions(null, "@Gmail send email to test@example.com")
        assertTrue("Expected send_email forced tool", "send_email" in parsedEmail.forcedTools)
        assertEquals("send email to test@example.com", parsedEmail.cleanedPrompt)
    }

    @Test
    fun effortModesCycleAndProvideDistinctBudgets() {
        assertEquals(EffortMode.BALANCED, EffortMode.fromId("unknown"))
        assertEquals(EffortMode.FAST, EffortMode.fromId("FAST"))
        assertEquals(EffortMode.BALANCED, EffortMode.next(EffortMode.FAST))
        assertEquals(EffortMode.DEEP, EffortMode.next(EffortMode.BALANCED))
        assertEquals(EffortMode.FAST, EffortMode.next(EffortMode.DEEP))
        assertTrue(EffortMode.DEEP.maxTokens > EffortMode.FAST.maxTokens)
        assertEquals(0, EffortMode.FAST.thinkingBudget)
        assertEquals(0, EffortMode.BALANCED.thinkingBudget)
        assertTrue(EffortMode.DEEP.thinkingBudget > 0)
    }

    @Test
    fun brokenHinglishTyposNormalizeAndRouteToCorrectTools() {
        val repaired = IshaSpeechCorrector.repairSpeechTranscript("aj k weathr lucknw m ksa h")
        assertTrue("Expected 'weather' repair in: $repaired", repaired.contains("weather", ignoreCase = true))
        assertTrue("Expected 'Lucknow' repair in: $repaired", repaired.contains("Lucknow", ignoreCase = true))

        val weatherTools = IshaToolRouter.resolveToolNamesForPrompt("aj k weathr lucknw m ksa h")
        assertTrue("Expected get_weather in routed tools: $weatherTools", "get_weather" in weatherTools)
        assertEquals("Lucknow", IshaWeatherEngine.extractRequestedPlace("aj k weathr lucknw m ksa h"))
        assertEquals("Delhi", IshaWeatherEngine.extractRequestedPlace("kal delh me barish hogi kya"))

        val deepTools = IshaToolRouter.resolveToolNamesForPrompt("@DeepResearch taza nws btao")
        assertTrue("Expected search_internet in routed tools: $deepTools", "search_internet" in deepTools)
        assertTrue("Expected get_latest_news in routed tools: $deepTools", "get_latest_news" in deepTools)
    }

    @Test
    fun backgroundNotificationRedactionHidesOtpAndSecrets() {
        val redacted = IshaBackgroundWorkService.redactForNotification("Boss, bank OTP: 827361 aur pin 1234 share mat karna")
        assertFalse("OTP digits must be redacted", redacted.contains("827361"))
        assertFalse("PIN digits must be redacted", redacted.contains("1234"))
        assertTrue(redacted.contains("[REDACTED]"))

        IshaBackgroundWorkService.markBackgroundCompletionCleared()
        assertFalse(IshaBackgroundWorkService.hasUnseenBackgroundCompletion)
    }

    @Test
    fun assistScreenContextSnapshotIsStoredAndConsumedOnce() {
        IshaVoiceContextBridge.clear()
        IshaVoiceContextBridge.setPendingAssistContext("com.whatsapp", "Hello Boss, meeting at 5 PM")
        IshaVoiceContextBridge.setPendingAssistScreenshot(byteArrayOf(1, 2, 3, 4))

        val firstRead = IshaVoiceContextBridge.peekPendingAssistSnapshot(consume = false)
        assertNotNull(firstRead)
        assertEquals("com.whatsapp", firstRead?.packageName)
        assertTrue(firstRead?.screenText?.contains("meeting at 5 PM") == true)
        assertEquals(4, firstRead?.screenshotJpeg?.size)

        val consumed = IshaVoiceContextBridge.peekPendingAssistSnapshot(consume = true)
        assertNotNull(consumed)
        assertNull("Snapshot should be consumed after first consume=true read", IshaVoiceContextBridge.peekPendingAssistSnapshot(consume = false))
    }

    @Test
    fun accessibilitySettingsComponentMatcherRecognizesFullAndShortNames() {
        val pkg = "com.isha.assistant"
        val svc = "com.aura.assistant.IshaAccessibilityService"
        assertTrue(IshaAccessibilityService.matchesComponentName("$pkg/$svc", pkg, svc))
        assertTrue(IshaAccessibilityService.matchesComponentName("com.other/a:$pkg/$svc", pkg, svc))
        assertFalse(IshaAccessibilityService.matchesComponentName(null, pkg, svc))
        assertFalse(IshaAccessibilityService.matchesComponentName("com.other/com.other.Svc", pkg, svc))
    }

    @Test
    fun implicitMemoryIgnoresDoNotSaveAndEphemeralConstraints() {
        val ctx = TestCtx(Files.createTempDirectory("isha_mem_guard").toFile())
        IshaAuthManager.init(ctx)
        IshaMemoryManager.extractAndSaveImplicitFacts(ctx, "Mera favourite color blue hai lekin save mat karna")
        IshaMemoryManager.extractAndSaveImplicitFacts(ctx, "Sirf is chat ke liye mera naam Ansh hai yaad mat rakhna")
        assertNull(IshaMemoryManager.recallMemory(ctx, "favorite_color"))
    }

    private class TestCtx(private val rootDir: File) : ContextWrapper(null) {
        private val prefs = ConcurrentHashMap<String, InMemPrefs>()
        private val files = File(rootDir, "files").apply { mkdirs() }
        private val cache = File(rootDir, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.isha.assistant.test"
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.computeIfAbsent(name) { InMemPrefs() }
    }

    private class InMemPrefs : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?) = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int) = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long) = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float) = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?) = key != null && data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
