package com.aura.assistant

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.aura.assistant.auth.IshaAuthManager
import com.aura.assistant.auth.UserProfile
import com.aura.assistant.proactive.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class IshaDotEngineTest {

    @Test
    fun dotIdentityReactionsAndFiltersBehaveAccurately() {
        val ctx = TestCtx(Files.createTempDirectory("isha_dot_unit").toFile())
        setActiveAccount(ctx, "user_alpha")
        IshaDotEngine.reloadForCurrentAccount(ctx)

        IshaDotEngine.updateIdentity(ctx, "Isha Buddy", DotAvatarStyle.SPARK_STAR)
        assertEquals("Isha Buddy", IshaDotEngine.config.value.displayName)
        assertEquals(DotAvatarStyle.SPARK_STAR.id, IshaDotEngine.config.value.avatarStyle)

        val userMsg = IshaDotEngine.appendUserMessage(ctx, "Thik hai")
        IshaDotEngine.appendDotReply(ctx, "Great Boss!", category = "Check-in")
        val updatedUser = IshaDotEngine.messages.value.first { it.id == userMsg.id }
        assertEquals("👍", updatedUser.reaction)

        IshaDotEngine.toggleMessageReaction(ctx, userMsg.id)
        val toggledOff = IshaDotEngine.messages.value.first { it.id == userMsg.id }
        assertNull(toggledOff.reaction)

        val sampleActivities = listOf(
            DotActivityItem("1", "Build APK", "Running", DotActivityStatus.IN_PROGRESS, 4L, "Task"),
            DotActivityItem("2", "Send wish", "Locked screen", DotActivityStatus.NEEDS_ATTENTION, 3L, "Schedule"),
            DotActivityItem("3", "Alarm 7 AM", "Tomorrow", DotActivityStatus.SCHEDULED, 2L, "Reminder"),
            DotActivityItem("4", "Torch on", "Done", DotActivityStatus.COMPLETED, 1L, "Task")
        )
        assertEquals(4, IshaDotEngine.filterActivities(sampleActivities, DotActivityFilter.ALL, hideScheduled = false).size)
        assertEquals(3, IshaDotEngine.filterActivities(sampleActivities, DotActivityFilter.ALL, hideScheduled = true).size)
        assertEquals(1, IshaDotEngine.filterActivities(sampleActivities, DotActivityFilter.NEEDS_ATTENTION, hideScheduled = true).size)
        assertEquals(0, IshaDotEngine.filterActivities(sampleActivities, DotActivityFilter.COMPLETED, hideScheduled = false).count { it.status == DotActivityStatus.SCHEDULED })
    }

    @Test
    fun dotPausedModeBlocksBackgroundPulsesAndNotificationRedactsSecrets() {
        val ctx = TestCtx(Files.createTempDirectory("isha_dot_pause").toFile())
        setActiveAccount(ctx, "user_pause")
        IshaDotEngine.reloadForCurrentAccount(ctx)

        IshaDotEngine.setPaused(ctx, true)
        val pausedResult = runBlocking {
            IshaDotEngine.runProactiveCheckIn(ctx, force = false, notifyIfBackgrounded = true)
        }
        assertNull("Paused Dot must not emit background pulse when not forced", pausedResult)

        IshaDotEngine.setPaused(ctx, false)
        val forced = runBlocking {
            IshaDotEngine.runProactiveCheckIn(ctx, force = true, notifyIfBackgrounded = false)
        }
        assertNotNull(forced)
        assertFalse(forced!!.text.isBlank())

        IshaDotEngine.onExternalNotificationPosted(
            context = ctx,
            pkg = "com.whatsapp",
            appName = "WhatsApp",
            title = "Bank OTP Alert",
            text = "Your OTP is 948271 for payment",
            priority = IshaNotificationListenerService.PRIORITY_OTP
        )
        assertFalse(
            "OTP notification must never be posted into Dot messages",
            IshaDotEngine.messages.value.any { it.text.contains("948271") }
        )

        val redacted = IshaBackgroundWorkService.redactForNotification("Your otp 948271 verification ready")
        assertFalse(redacted.contains("948271"))
        assertTrue(redacted.contains("[REDACTED]"))

        assertTrue(IshaDotEngine.isSensitiveNotificationContent("Gmail: 2 new messages", "Epic Games Password Reset Security Code"))
        assertFalse(IshaDotEngine.isSensitiveNotificationContent("Google Earth Studio", "Your desktop Chrome invite is ready"))

        val corrected = IshaDotEngine.enforceFemaleSelfGrammar("Boss, main yaad dilata hoon aur jaldi check karta hun")
        assertTrue("Expected feminine dilati/karti in: $corrected", corrected.contains("dilati hoon") && corrected.contains("karti hun"))
    }

    @Test
    fun dotIsolatesAccountsStrictlyWithZeroLeakage() {
        val ctx = TestCtx(Files.createTempDirectory("isha_dot_isolation").toFile())

        setActiveAccount(ctx, "acct_a")
        IshaDotEngine.reloadForCurrentAccount(ctx)
        IshaDotEngine.appendUserMessage(ctx, "Secret secret_alpha_note")
        IshaDotEngine.setAsStartScreen(ctx, true)
        assertTrue(IshaDotEngine.messages.value.any { it.text.contains("secret_alpha_note") })

        setActiveAccount(ctx, "acct_b")
        IshaDotEngine.reloadForCurrentAccount(ctx)
        assertFalse("Account B must never see Account A Dot messages", IshaDotEngine.messages.value.any { it.text.contains("secret_alpha_note") })
        assertFalse("Account B must inherit default start screen setting", IshaDotEngine.config.value.setAsStartScreen)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setActiveAccount(context: Context, uid: String?) {
        IshaAuthManager.init(context)
        val field = IshaAuthManager::class.java.getDeclaredField("_sessionState").apply { isAccessible = true }
        val flow = field.get(IshaAuthManager) as MutableStateFlow<UserProfile>
        flow.value = if (uid.isNullOrBlank()) {
            UserProfile(isLoggedIn = false, uid = "")
        } else {
            UserProfile(isLoggedIn = true, uid = uid, name = uid, provider = "TEST")
        }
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
