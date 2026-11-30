package com.aura.assistant.memory

import android.content.Context
import com.aura.assistant.auth.IshaAuthManager
import java.util.Base64

/** Account IDs are case sensitive and may contain characters unsuitable for Android file names. */
internal object MemoryAccount {
    fun current(context: Context): String {
        IshaAuthManager.init(context)
        val profile = IshaAuthManager.sessionState.value
        return partition(profile.uid.takeIf { profile.isLoggedIn })
    }

    fun partition(uid: String?): String = if (uid.isNullOrBlank()) "guest" else
        "uid_" + Base64.getUrlEncoder().withoutPadding().encodeToString(uid.toByteArray(Charsets.UTF_8))
}
