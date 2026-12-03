package com.aura.assistant.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.aura.assistant.config.ApiKeyManager
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object IshaCallerLookupEngine {
    private val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private val cache = ConcurrentHashMap<String, CallerIdentityResult>()
    @Volatile var lastQueriedNumber: String? = null
        private set

    data class CallerIdentityResult(
        val number: String,
        val source: String,
        val name: String? = null,
        val reportedCarrier: String? = null,
        val currentOperator: String? = null,
        val telecomCircle: String? = null,
        val spamReported: Boolean? = null,
        val status: String = "found",
        val allottedOperator: String? = null,
        val isTelemarketer: Boolean = false,
        val webClueSummary: String? = null,
        val businessCategory: String? = null,
        val isMnpCaveated: Boolean = false
    ) {
        fun summary(): String {
            if (status == "invalid") return "Valid number do. International number ke saath country code bhi bolo."
            val listing = when {
                name != null -> {
                    val catPart = businessCategory?.takeIf { it.isNotBlank() && !it.equals("Person", true) }
                        ?.let { " ($it)" } ?: ""
                    "$source se $number ki identity: $name$catPart."
                }
                !webClueSummary.isNullOrBlank() ->
                    "$number ke liye Web/Directory se yeh detail mili: $webClueSummary"
                status == "unconfigured" -> "$number ke liye Contacts, Call Log, ya public Web records mein verified owner name nahi mila."
                status == "unauthorized" -> "Caller directory ne credentials accept nahi kiye."
                status == "rate_limited" -> "Caller directory ki lookup limit aa gayi hai."
                status == "unavailable" -> "$number ki live directory check karte waqt network error aaya, isliye owner name abhi verify nahi hua."
                else -> "$number ke liye Contacts, Call Log, ya public Web listings mein listed naam nahi mila."
            }
            return buildString {
                append(listing)
                if (name != null && !webClueSummary.isNullOrBlank()) append(" Details: $webClueSummary")
                reportedCarrier?.let { append(" Directory operator: $it.") }
                when {
                    currentOperator != null -> append(" Current operator: $currentOperator.")
                    allottedOperator != null -> {
                        val mnpHint = if (isMnpCaveated) " (MNP port hone par current SIM alag ho sakti hai)" else ""
                        append(" Telecom company (DoT allotted): $allottedOperator$mnpHint.")
                    }
                    else -> append(" Current operator: unknown.")
                }
                val resolvedCircle = telecomCircle
                if (!resolvedCircle.isNullOrBlank()) {
                    append(" Telecom circle (series ya directory): $resolvedCircle. SIM registration ki jagah confirm nahi hai.")
                } else {
                    append(" Telecom circle: unknown. SIM registration ki jagah confirm nahi hai.")
                }
                if (isTelemarketer) append(" DLT Telemarketer / Commercial header series hai.")
                if (spamReported == true) append(" Warning: Spam report mila hai.")
            }
        }
    }

    fun normalize(raw: String): String? {
        val digits = raw.trim().filterNot { it.isWhitespace() || it in "()-" }
        return when {
            digits.matches(Regex("""\+[1-9][0-9]{6,14}""")) -> digits
            digits.matches(Regex("""00[1-9][0-9]{6,14}""")) -> "+" + digits.drop(2)
            digits.matches(Regex("""91[6-9][0-9]{9}""")) -> "+$digits"
            digits.matches(Regex("""0?[6-9][0-9]{9}""")) -> "+91" + digits.takeLast(10)
            // Indian Toll-Free (1800/1860) & TRAI DLT Telemarketer (140/160)
            digits.matches(Regex("""(?:91)?(1800|1860)[0-9]{6,8}""")) ->
                "+91" + digits.removePrefix("91")
            digits.matches(Regex("""(?:91)?(140|160)[0-9]{6,8}""")) ->
                "+91" + digits.removePrefix("91")
            // Indian Landline STD (0 + STD + subscriber, total 10-11 digits with leading 0)
            digits.matches(Regex("""0[1-5][0-9]{8,9}""")) -> "+91" + digits.drop(1)
            else -> null
        }
    }

    suspend fun identifyCaller(
        context: Context,
        raw: String,
        manualLookup: Boolean = false
    ): CallerIdentityResult = withContext(Dispatchers.IO) {
        val number = normalize(raw) ?: return@withContext CallerIdentityResult(raw, "", status = "invalid")
        if (manualLookup) lastQueriedNumber = number
        val prefixInfo = IndiaTelecomDirectory.lookup(number)

        val local = localIdentity(context, number)
        val cached = cache[number]

        var resolvedName = local?.name ?: cached?.name
        var resolvedSource = local?.source ?: cached?.source.orEmpty()
        var reportedCarrier = cached?.reportedCarrier
        var currentOperator = local?.currentOperator ?: cached?.currentOperator
        var telecomCircle = local?.telecomCircle ?: cached?.telecomCircle ?: prefixInfo.registeredCircle
        val allottedOperator = prefixInfo.allottedOperator
        var spamReported = cached?.spamReported
        var webClueSummary = cached?.webClueSummary
        var businessCategory = cached?.businessCategory
        var lookupStatus = local?.status ?: cached?.status ?: "unlisted"

        // If owner name isn't resolved yet from local device graph, try Firestore Community + BYOK Directories
        if (resolvedName == null && com.aura.assistant.ui.components.IshaSettingsManager.isCommunityCallerIdEnabled(context)) {
            val community = IshaSharedCallerDirectory.lookup(context, number)
            if (community != null) {
                if (community.label != null) {
                    resolvedName = community.label
                    resolvedSource = "ISHA Community"
                    businessCategory = community.category
                    lookupStatus = "found"
                }
                if (community.spamVotes >= 2L) spamReported = true
            }
        }

        if (resolvedName == null) {
            val dir = directoryLookup(context, number)
            if (dir.name != null) {
                resolvedName = dir.name
                resolvedSource = dir.source
                lookupStatus = "found"
            } else {
                lookupStatus = dir.status.takeUnless { it == "found" } ?: "unlisted"
            }
            reportedCarrier = reportedCarrier ?: dir.reportedCarrier
            currentOperator = currentOperator ?: dir.currentOperator
            telecomCircle = dir.telecomCircle ?: telecomCircle
            if (dir.spamReported == true) spamReported = true
        }

        // Web + AI Search Grounding fallback for public businesses, helplines, and spam/scam listings
        if (resolvedName == null && webClueSummary.isNullOrBlank()) {
            val webResult = try {
                if (manualLookup) {
                    IshaSearchGroundingClient.lookupCallerViaGoogleSearch(context, number, prefixInfo)
                } else {
                    withTimeoutOrNull(1800L) {
                        IshaSearchGroundingClient.lookupCallerViaGoogleSearch(context, number, prefixInfo)
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (webResult != null) {
                if (!webResult.ownerName.isNullOrBlank()) {
                    resolvedName = webResult.ownerName
                    resolvedSource = webResult.sourceLabel
                    lookupStatus = "found"
                } else if (!webResult.evidenceSummary.isNullOrBlank()) {
                    resolvedSource = resolvedSource.ifBlank { webResult.sourceLabel }
                    lookupStatus = "found"
                }
                webClueSummary = webResult.evidenceSummary ?: webClueSummary
                businessCategory = webResult.category ?: businessCategory
                currentOperator = currentOperator ?: webResult.currentOperator
                if (webResult.spamReported) spamReported = true
            } else if (lookupStatus == "unconfigured") {
                lookupStatus = "unlisted"
            }
        }

        val finalStatus = if (resolvedName != null || !webClueSummary.isNullOrBlank()) "found" else lookupStatus

        val finalSource = resolvedSource.ifBlank {
            when {
                allottedOperator != null || telecomCircle != null -> "DoT Series"
                else -> "Directory"
            }
        }

        val finalResult = CallerIdentityResult(
            number = number,
            source = finalSource,
            name = resolvedName,
            reportedCarrier = reportedCarrier,
            currentOperator = currentOperator,
            telecomCircle = telecomCircle,
            spamReported = spamReported,
            status = finalStatus,
            allottedOperator = allottedOperator,
            isTelemarketer = prefixInfo.isTelemarketer,
            webClueSummary = webClueSummary,
            businessCategory = businessCategory,
            isMnpCaveated = prefixInfo.isMnpCaveated
        )
        android.util.Log.i(
            "IshaCallerLookup",
            "Resolved $number -> name=${resolvedName ?: "none"} source=$finalSource op=${currentOperator ?: allottedOperator ?: "none"} circle=${telecomCircle ?: "none"} web=${!webClueSummary.isNullOrBlank()}"
        )

        if (resolvedName != null || currentOperator != null || spamReported == true || !webClueSummary.isNullOrBlank()) {
            cache[number] = finalResult
            IshaCallerVault.saveResolvedIdentity(
                context = context,
                normalizedNumber = number,
                name = resolvedName,
                source = finalSource,
                currentOperator = currentOperator,
                allottedOperator = allottedOperator,
                registeredCircle = telecomCircle,
                businessCategory = businessCategory,
                spamReported = spamReported == true,
                userVerified = local?.source in setOf("Phone contacts", "ISHA memory")
            )
        }
        finalResult
    }

    private fun localIdentity(context: Context, number: String): CallerIdentityResult? {
        val last10 = number.filter(Char::isDigit).takeLast(10)

        // 1. Phone Contacts
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            val name = try {
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.NUMBER),
                    null, null, null
                )?.use { rows ->
                    var firstCandidate: String? = null
                    while (rows.moveToNext()) {
                        val disp = rows.getString(0)?.trim()
                        val rawRowNum = rows.getString(1).orEmpty()
                        val rowDigits = rawRowNum.filter(Char::isDigit).takeLast(10)
                        if (normalize(rawRowNum) == number || (last10.length >= 7 && rowDigits == last10)) {
                            if (!disp.isNullOrBlank()) return@use disp
                        }
                        if (firstCandidate == null && !disp.isNullOrBlank() && IshaCallerVault.isValidCallerName(disp)) {
                            firstCandidate = disp
                        }
                    }
                    firstCandidate
                }
            } catch (_: SecurityException) { null }
            if (!name.isNullOrBlank()) return CallerIdentityResult(number, "Phone contacts", name)
        }

        // 2. ISHA Contact Memory
        if (number.matches(Regex("""\+91[6-9][0-9]{9}"""))) {
            IshaContactMemoryManager.resolveIncomingNumber(context, number)?.let {
                val label = if (it.isOldNumber) "${it.name} (purana number)" else it.name
                return CallerIdentityResult(number, "ISHA memory", label)
            }
        }

        // 3. Persistent ISHA Caller Vault (previously resolved via CNAP / Notifications / Web / Dialer screen)
        IshaCallerVault.get(context, number)?.let { vault ->
            if (!vault.name.isNullOrBlank() && (vault.isUserVerified || vault.source in setOf(
                    "Eyecon", "Truecaller", "Telecom CNAP", "Truecaller Banner", "Dialer Banner",
                    "Truecaller Screen", "Google Phone Screen", "Dialer Screen", "ISHA Community",
                    "Call Log", "Live Caller ID", "Phone contacts", "ISHA memory",
                    "Google Search Grounding", "OpenRouter Web Search", "Web + AI Search"
                ) || vault.source.startsWith("Google Search") || vault.source.startsWith("Public Web Clue"))) {
                return CallerIdentityResult(
                    number = number,
                    source = vault.source,
                    name = vault.name,
                    currentOperator = vault.currentOperator,
                    telecomCircle = vault.registeredCircle,
                    spamReported = vault.spamReported.takeIf { it },
                    allottedOperator = vault.allottedOperator,
                    businessCategory = vault.businessCategory
                )
            }
        }

        // 4. Android Call Log cached CNAP/Dialer name
        if (last10.length >= 7 && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            val callLogName = try {
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME),
                    null, null,
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    var checked = 0
                    while (cursor.moveToNext() && checked < 80) {
                        checked++
                        val rowNum = cursor.getString(0).orEmpty()
                        val rowLast10 = rowNum.filter(Char::isDigit).takeLast(10)
                        if (normalize(rowNum) == number || rowLast10 == last10) {
                            val cachedName = cursor.getString(1)?.trim()
                            if (IshaCallerVault.isValidCallerName(cachedName)) return@use cachedName
                        }
                    }
                    null
                }
            } catch (_: Exception) { null }
            if (!callLogName.isNullOrBlank()) {
                return CallerIdentityResult(number, "Call Log", callLogName)
            }
        }

        return null
    }

    private fun JsonObject.string(key: String) = get(key)?.takeIf {
        it.isJsonPrimitive && it.asJsonPrimitive.isString
    }?.asString?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonElement.firstObject(): JsonObject? = when {
        isJsonObject -> asJsonObject
        isJsonArray -> asJsonArray.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        else -> null
    }

    internal fun parseListing(number: String, source: String, json: JsonElement): CallerIdentityResult {
        val entry = json.firstObject()
        val profile = entry?.get("data")?.firstObject() ?: entry
        val phones = profile?.get("phones")?.takeIf { it.isJsonArray }?.asJsonArray
        val phone = phones?.firstOrNull {
            it.isJsonObject && it.asJsonObject.string("e164Format")?.let(::normalize) == number
        }?.asJsonObject
        if (phones != null && phones.size() > 0 && phone == null) {
            return CallerIdentityResult(number, source, status = "unlisted")
        }
        val name = profile?.string("name") ?: profile?.string("fullName") ?: profile?.string("displayName")
            ?: profile?.get("names")?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        val carrier = phone?.string("carrier") ?: profile?.string("carrier")
        val current = phone?.string("currentOperator") ?: profile?.string("currentOperator")
        val circle = phone?.string("telecomCircle") ?: profile?.string("telecomCircle")
        val spam = profile?.get("spamInfo")?.firstObject()
        val reported = spam?.let {
            !it.string("spamType").isNullOrBlank() ||
                (it.get("spamScore")?.takeIf { score -> score.isJsonPrimitive }?.asString?.toIntOrNull() ?: 0) >= 30
        }
        val listedName = name?.trim()?.takeIf {
            it.length in 1..120 && it.any(Char::isLetter) &&
                it.lowercase() !in setOf("unknown", "unknown caller", "spam", "private number", "telemarketer")
        }
        val found = listedName != null || carrier != null || current != null || circle != null || reported == true
        return CallerIdentityResult(
            number, source, listedName, carrier, current, circle, reported,
            if (found) "found" else "unlisted"
        )
    }

    private fun directoryLookup(context: Context, number: String): CallerIdentityResult {
        val key = ApiKeyManager.getRapidApiKey(context)
        val token = ApiKeyManager.getTruecallerToken(context)
        var bestResult: CallerIdentityResult? = null

        if (key.isNotBlank()) {
            val host = "caller-id-social-search-eyecon.p.rapidapi.com"
            val url = HttpUrl.Builder().scheme("https").host(host)
                .addPathSegment("lookup").addQueryParameter("phone", number).build()
            val req = Request.Builder().url(url)
                .header("X-RapidAPI-Key", key).header("X-RapidAPI-Host", host).build()
            bestResult = executeDirectoryRequest(req, number, "Eyecon")
            if (bestResult.name != null) return bestResult
        }

        if (token.isNotBlank()) {
            val urlBuilder = HttpUrl.Builder().scheme("https").host("search5-noneu.truecaller.com")
                .addPathSegments("v2/search")
                .addQueryParameter("q", number).addQueryParameter("type", "4").addQueryParameter("encoding", "json")
            if (number.startsWith("+91")) urlBuilder.addQueryParameter("countryCode", "IN")
            val req = Request.Builder().url(urlBuilder.build())
                .header("Authorization", "Bearer $token").build()
            val tcResult = executeDirectoryRequest(req, number, "Truecaller")
            if (tcResult.name != null || bestResult == null || bestResult.status != "found") {
                return tcResult
            }
        }

        return bestResult ?: CallerIdentityResult(number, "", status = "unconfigured")
    }

    private fun executeDirectoryRequest(request: Request, number: String, source: String): CallerIdentityResult {
        val unavailable = CallerIdentityResult(number, source, status = "unavailable")
        return try {
            client.newCall(request).execute().use { response ->
                if (response.code == 404) return@use CallerIdentityResult(number, source, status = "unlisted")
                if (response.code in setOf(401, 403)) return@use unavailable.copy(status = "unauthorized")
                if (response.code == 429) return@use unavailable.copy(status = "rate_limited")
                if (!response.isSuccessful) return@use unavailable
                val body = response.body?.string() ?: return@use unavailable
                parseListing(number, source, JsonParser.parseString(body))
            }
        } catch (_: IOException) {
            unavailable
        } catch (_: com.google.gson.JsonParseException) {
            unavailable
        }
    }

    fun extractCleanTruecallerToken(rawInput: String): String {
        var token = rawInput.trim()
        if (token.startsWith("Bearer ", ignoreCase = true)) {
            token = token.substring(7).trim()
        }
        if (token.startsWith("tc_user=", ignoreCase = true)) {
            token = token.substring(8).trim()
        }
        return token
    }
}
