package com.aura.assistant.ai

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent on-device cache of previously identified callers & real-time passive clues
 * captured from Carrier CNAP, Dialer/Truecaller notification banners, UPI alerts, or web/AI lookups.
 *
 * Ensures subsequent calls or lookups for the same number resolve in <5ms completely offline.
 */
object IshaCallerVault {

    private const val PREFS_NAME = "isha_caller_vault_v1"
    private const val KEY_ENTRIES_JSON = "vault_entries"
    private const val MAX_ENTRIES = 500
    private const val PASSIVE_TTL_MS = 45L * 24L * 60L * 60L * 1000L

    data class VaultEntry(
        val number: String,
        val name: String? = null,
        val currentOperator: String? = null,
        val allottedOperator: String? = null,
        val registeredCircle: String? = null,
        val businessCategory: String? = null,
        val spamReported: Boolean = false,
        val source: String = "ISHA Vault",
        val isUserVerified: Boolean = false,
        val updatedAt: Long = System.currentTimeMillis()
    )

    private val gson = Gson()
    private val memoryCache = ConcurrentHashMap<String, VaultEntry>()
    @Volatile private var loaded = false

    private val rejectedLabels = setOf(
        "unknown", "unknown caller", "private", "private number", "withheld", "anonymous",
        "incoming", "incoming call", "ringing", "dialing", "calling", "missed call",
        "voice call", "video call", "whatsapp", "whatsapp voice call", "whatsapp video call",
        "answer", "decline", "reject", "dismiss", "mute", "speaker", "keypad", "hold",
        "hd", "volte", "vowifi", "sim 1", "sim 2", "jio", "jio 4g", "jio 5g",
        "airtel", "vi", "vodafone", "idea", "bsnl", "mtnl", "spam", "telemarketer",
        "identifying caller", "truecaller", "phone", "dialer", "null", "none"
    )

    fun isValidCallerName(raw: String?): Boolean {
        val candidate = raw?.trim() ?: return false
        if (candidate.length !in 2..90) return false
        val letterCount = candidate.count(Char::isLetter)
        if (letterCount < 2) return false
        val lower = candidate.lowercase()
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (lower in rejectedLabels) return false
        if (lower.startsWith("incoming ") || lower.startsWith("missed call")) return false
        if (lower.matches(Regex("""^sim\s*[12].*"""))) return false
        // Reject raw masked / phone digit tokens that only have 1-2 prefix letters (e.g. "ID 98765")
        if (candidate.count(Char::isDigit) > letterCount + 2) return false
        return true
    }

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_ENTRIES_JSON, null) ?: return
            val type = object : TypeToken<List<VaultEntry>>() {}.type
            val list: List<VaultEntry> = gson.fromJson(raw, type) ?: return
            for (item in list) {
                if (item.number.isNotBlank()) memoryCache[item.number] = item
            }
        }
    }

    @Synchronized
    private fun persist(context: Context) {
        runCatching {
            val trimmed = memoryCache.values
                .sortedByDescending { it.updatedAt }
                .take(MAX_ENTRIES)
            val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_ENTRIES_JSON, gson.toJson(trimmed)).apply()
        }
    }

    fun get(context: Context, normalizedNumber: String): VaultEntry? {
        ensureLoaded(context)
        val entry = memoryCache[normalizedNumber] ?: return null
        if (!entry.isUserVerified && System.currentTimeMillis() - entry.updatedAt > PASSIVE_TTL_MS) {
            memoryCache.remove(normalizedNumber)
            persist(context)
            return null
        }
        return entry
    }

    fun saveResolvedIdentity(
        context: Context,
        normalizedNumber: String,
        name: String?,
        source: String,
        currentOperator: String? = null,
        allottedOperator: String? = null,
        registeredCircle: String? = null,
        businessCategory: String? = null,
        spamReported: Boolean = false,
        userVerified: Boolean = false
    ) {
        val validName = name?.trim()?.takeIf(::isValidCallerName)
        if (validName == null && currentOperator.isNullOrBlank() && !spamReported) return
        ensureLoaded(context)
        val existing = memoryCache[normalizedNumber]
        val finalName = when {
            userVerified && validName != null -> validName
            existing?.isUserVerified == true && !existing.name.isNullOrBlank() -> existing.name
            validName != null -> validName
            else -> existing?.name
        }
        val merged = VaultEntry(
            number = normalizedNumber,
            name = finalName,
            currentOperator = currentOperator ?: existing?.currentOperator,
            allottedOperator = allottedOperator ?: existing?.allottedOperator,
            registeredCircle = registeredCircle ?: existing?.registeredCircle,
            businessCategory = businessCategory ?: existing?.businessCategory,
            spamReported = spamReported || (existing?.spamReported == true),
            source = if (userVerified || existing?.isUserVerified != true) source else existing.source,
            isUserVerified = userVerified || (existing?.isUserVerified == true),
            updatedAt = System.currentTimeMillis()
        )
        memoryCache[normalizedNumber] = merged
        persist(context)
    }

    /**
     * Records passive on-device sightings from CNAP, Dialer/Truecaller banners, or UPI notifications.
     */
    fun recordPassiveClue(context: Context, rawNumber: String, candidateName: String?, source: String) {
        val normalized = IshaCallerLookupEngine.normalize(rawNumber) ?: return
        val cleanName = candidateName?.trim()?.takeIf(::isValidCallerName) ?: return
        saveResolvedIdentity(
            context = context,
            normalizedNumber = normalized,
            name = cleanName,
            source = source,
            userVerified = false
        )
    }
}
