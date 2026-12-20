package com.aura.assistant.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Zero-key Live Weather Engine for ISHA.
 *
 * Resolution chain:
 *  1. Resolve city / coordinates (explicit city -> Android GPS/Network Location -> ipwho.is IP location).
 *  2. Primary API: Open-Meteo (free JSON forecast + WMO codes, no API key needed).
 *  3. Secondary API: wttr.in JSON API.
 *  4. Final Fallback: Gemini `google_search` grounding via IshaSearchGroundingClient.
 */
object IshaWeatherEngine {

    private const val TAG = "IshaWeatherEngine"

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    data class WeatherReport(
        val locationLabel: String,
        val tempC: Double,
        val feelsLikeC: Double,
        val condition: String,
        val humidityPercent: Int,
        val windKmh: Double,
        val rainChancePercent: Int?,
        val todayMinC: Double?,
        val todayMaxC: Double?,
        val tomorrowSummary: String?,
        val source: String
    ) {
        fun formatSummary(): String = buildString {
            append("$locationLabel ka live weather ($source):\n")
            append("• Temperature: ${tempC.roundToInt()}°C (Feels like ${feelsLikeC.roundToInt()}°C) — $condition\n")
            val minMax = if (todayMinC != null && todayMaxC != null) {
                " | High/Low: ${todayMaxC.roundToInt()}°C / ${todayMinC.roundToInt()}°C"
            } else ""
            val rain = rainChancePercent?.let { " | Rain chance: $it%" } ?: ""
            append("• Humidity: $humidityPercent% | Wind: ${windKmh.roundToInt()} km/h$rain$minMax")
            if (!tomorrowSummary.isNullOrBlank()) {
                append("\n• Kal ka anumaan: $tomorrowSummary")
            }
        }
    }

    private data class ResolvedCoords(
        val label: String,
        val lat: Double,
        val lon: Double
    )

    private val genericLocationTokens = setOf(
        "", "today", "now", "here", "current", "local", "my location", "aaj", "abhi",
        "kal", "parso", "tomorrow", "tonight", "mere yahan", "mere pas", "mere pass",
        "mera", "city", "weather", "mausam", "mosam", "rain", "barish", "baarish",
        "current location", "yahan", "wahan", "waha"
    )

    private const val LOCATION_MEMORY_TTL_MS = 20 * 60_000L
    @Volatile private var lastResolvedCoords: ResolvedCoords? = null
    @Volatile private var lastResolvedAtMs: Long = 0L

    private fun recentLocationOrNull(): ResolvedCoords? {
        val cached = lastResolvedCoords ?: return null
        return if (System.currentTimeMillis() - lastResolvedAtMs <= LOCATION_MEMORY_TTL_MS) cached else null
    }

    internal fun extractRequestedPlace(rawLocation: String?): String {
        val repaired = rawLocation?.let {
            com.aura.assistant.brain.IshaSpeechCorrector.repairSpeechTranscript(it)
        }
        val stripped = repaired
            ?.replace(Regex("""[?!.,]+"""), " ")
            ?.replace(
                Regex(
                    """\b(weather|weathr|wether|wheather|waether|mausam|mosam|mausm|forecast|temperature|temp|temprature|barish|baarish|rain|raining|hogi|hoga|honge|rahega|rhega|rehga|rahegi|rhegi|chances?|thand|garmi|humidity|wind|hawa|aaj|aj|kal|parso|abhi|today|tomorrow|tonight|now|right|will|it|there|be|is|are|was|were|ka|ki|ke|ko|k|m|h|hn|kya|kab|kitna|kitni|kitne|kaisa|kesa|ksa|kaisi|kesi|ksi|kaise|kse|hai|hain|ho|batao|btao|bta|btana|batana|bataiye|btaiye|bata|de|do|dekho|check|current|live|please|plz|pls|jldi|jaldi|bhai|bro|yaar|boss|isha|yahan|wahan|waha|iska|uska|mein|me|par|pe|pr|in|at|of|for|on|kar|kr|kro|karo)\b""",
                    RegexOption.IGNORE_CASE
                ),
                " "
            )
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            .orEmpty()
        return if (stripped.lowercase() in genericLocationTokens) "" else stripped
    }

    suspend fun getLiveWeather(context: Context, requestedLocation: String?): String = withContext(Dispatchers.IO) {
        val cleanQuery = extractRequestedPlace(requestedLocation)

        val geocodedExplicit = if (cleanQuery.isNotBlank()) geocodeCityOpenMeteo(cleanQuery) else null
        val coords = geocodedExplicit
            ?: recentLocationOrNull()
            ?: resolveDeviceCoords(context)
            ?: geolocateByIp()

        if (coords != null) {
            lastResolvedCoords = coords
            lastResolvedAtMs = System.currentTimeMillis()
            fetchOpenMeteo(coords)?.let { return@withContext it.formatSummary() }
        }

        val wttrTarget = coords?.label?.substringBefore(",")?.trim()
            ?: cleanQuery.takeIf { it.isNotBlank() && it.split(' ').size <= 2 }
        if (!wttrTarget.isNullOrBlank()) {
            fetchWttrIn(wttrTarget)?.let { return@withContext it.formatSummary() }
        }

        val searchTarget = coords?.label ?: cleanQuery.ifBlank { "current location" }
        IshaSearchGroundingClient.lookupWeatherViaGoogleSearch(context, searchTarget)
            ?.let { return@withContext it }

        val webRes = IshaToolRegistry.performDirectWebSearch("current weather temperature ${coords?.label ?: cleanQuery.ifBlank { "India" }}")
        val snippets = webRes.getAsJsonArray("results")
        if (snippets != null && snippets.size() > 0) {
            val top = snippets[0].asJsonObject
            val sum = top.get("summary")?.asString.orEmpty()
            val url = top.get("url")?.asString.orEmpty()
            if (sum.isNotBlank()) {
                return@withContext "${coords?.label ?: cleanQuery}: $sum" + if (url.isNotBlank()) "\nSource: $url" else ""
            }
        }
        "Boss, abhi live weather server unreachable hai. Please internet connection check karke dobara poochhein."
    }

    private fun geocodeCityOpenMeteo(city: String): ResolvedCoords? {
        return try {
            val encoded = URLEncoder.encode(city, "UTF-8")
            val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=en&format=json"
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val first = JsonParser.parseString(body).asJsonObject
                    .getAsJsonArray("results")?.firstOrNull()?.asJsonObject ?: return null
                val name = first.get("name")?.asString ?: city
                val admin1 = first.get("admin1")?.asString
                val country = first.get("country")?.asString
                val lat = first.get("latitude")?.asDouble ?: return null
                val lon = first.get("longitude")?.asDouble ?: return null
                val label = listOfNotNull(name, admin1 ?: country).distinct().joinToString(", ")
                ResolvedCoords(label, lat, lon)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Geocoding failed for '$city': ${e.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun resolveDeviceCoords(context: Context): ResolvedCoords? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        var best: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        val location = best ?: return null
        val label = runCatching {
            val addresses = Geocoder(context, Locale.getDefault()).getFromLocation(location.latitude, location.longitude, 1)
            val addr = addresses?.firstOrNull()
            listOfNotNull(addr?.locality ?: addr?.subAdminArea, addr?.adminArea).distinct().joinToString(", ")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Current Location"
        return ResolvedCoords(label, location.latitude, location.longitude)
    }

    private fun geolocateByIp(): ResolvedCoords? {
        return try {
            client.newCall(Request.Builder().url("https://ipwho.is/").build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
                if (obj.get("success")?.asBoolean == false) return null
                val lat = obj.get("latitude")?.asDouble ?: return null
                val lon = obj.get("longitude")?.asDouble ?: return null
                val city = obj.get("city")?.asString
                val region = obj.get("region")?.asString
                val label = listOfNotNull(city, region).distinct().joinToString(", ").ifBlank { "Your Location" }
                ResolvedCoords(label, lat, lon)
            }
        } catch (e: Exception) {
            Log.w(TAG, "IP geolocation failed: ${e.message}")
            null
        }
    }

    private fun fetchOpenMeteo(coords: ResolvedCoords): WeatherReport? {
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${coords.lat}&longitude=${coords.lon}" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=2"
        return try {
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseOpenMeteoJson(coords.label, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Open-Meteo fetch failed: ${e.message}")
            null
        }
    }

    internal fun parseOpenMeteoJson(locationLabel: String, jsonStr: String): WeatherReport? {
        return try {
            val root = JsonParser.parseString(jsonStr).asJsonObject
            val current = root.getAsJsonObject("current") ?: return null
            val temp = current.get("temperature_2m")?.asDouble ?: return null
            val feels = current.get("apparent_temperature")?.asDouble ?: temp
            val humidity = current.get("relative_humidity_2m")?.asInt ?: 0
            val wind = current.get("wind_speed_10m")?.asDouble ?: 0.0
            val code = current.get("weather_code")?.asInt ?: 0

            val daily = root.getAsJsonObject("daily")
            val minTemps = daily?.getAsJsonArray("temperature_2m_min")
            val maxTemps = daily?.getAsJsonArray("temperature_2m_max")
            val rainProbs = daily?.getAsJsonArray("precipitation_probability_max")
            val dailyCodes = daily?.getAsJsonArray("weather_code")

            val todayMin = minTemps?.getOrNull(0)?.asDouble
            val todayMax = maxTemps?.getOrNull(0)?.asDouble
            val rainToday = rainProbs?.getOrNull(0)?.asInt
            val tomorrowSummary = if (minTemps != null && minTemps.size() > 1 && maxTemps != null && maxTemps.size() > 1) {
                val tCode = dailyCodes?.getOrNull(1)?.asInt ?: 0
                val tRain = rainProbs?.getOrNull(1)?.asInt
                "${wmoDescription(tCode)}, ${minTemps[1].asDouble.roundToInt()}°C – ${maxTemps[1].asDouble.roundToInt()}°C" +
                    (tRain?.let { " (Rain $it%)" } ?: "")
            } else null

            WeatherReport(
                locationLabel = locationLabel,
                tempC = temp,
                feelsLikeC = feels,
                condition = wmoDescription(code),
                humidityPercent = humidity,
                windKmh = wind,
                rainChancePercent = rainToday,
                todayMinC = todayMin,
                todayMaxC = todayMax,
                tomorrowSummary = tomorrowSummary,
                source = "Open-Meteo Live"
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchWttrIn(city: String): WeatherReport? {
        return try {
            val encoded = URLEncoder.encode(city, "UTF-8")
            val req = Request.Builder()
                .url("https://wttr.in/$encoded?format=j1")
                .header("User-Agent", "ISHA-Android-Assistant/2.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
                val cur = root.getAsJsonArray("current_condition")?.firstOrNull()?.asJsonObject ?: return null
                val temp = cur.get("temp_C")?.asString?.toDoubleOrNull() ?: return null
                val feels = cur.get("FeelsLikeC")?.asString?.toDoubleOrNull() ?: temp
                val humidity = cur.get("humidity")?.asString?.toIntOrNull() ?: 0
                val wind = cur.get("windspeedKmph")?.asString?.toDoubleOrNull() ?: 0.0
                val desc = cur.getAsJsonArray("weatherDesc")?.firstOrNull()?.asJsonObject
                    ?.get("value")?.asString?.trim().orEmpty().ifBlank { "Clear" }

                val today = root.getAsJsonArray("weather")?.firstOrNull()?.asJsonObject
                val minT = today?.get("mintempC")?.asString?.toDoubleOrNull()
                val maxT = today?.get("maxtempC")?.asString?.toDoubleOrNull()

                WeatherReport(
                    locationLabel = city,
                    tempC = temp,
                    feelsLikeC = feels,
                    condition = desc,
                    humidityPercent = humidity,
                    windKmh = wind,
                    rainChancePercent = null,
                    todayMinC = minT,
                    todayMaxC = maxT,
                    tomorrowSummary = null,
                    source = "wttr.in Live"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "wttr.in fetch failed: ${e.message}")
            null
        }
    }

    private fun com.google.gson.JsonArray.getOrNull(index: Int) =
        if (index in 0 until size()) get(index) else null

    internal fun wmoDescription(code: Int): String = when (code) {
        0 -> "Clear sky"
        1 -> "Mainly clear"
        2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Fog / Mist"
        51, 53, 55 -> "Drizzle"
        56, 57 -> "Freezing drizzle"
        61, 63, 65 -> "Rain"
        66, 67 -> "Freezing rain"
        71, 73, 75, 77 -> "Snowfall"
        80, 81, 82 -> "Rain showers"
        85, 86 -> "Snow showers"
        95 -> "Thunderstorm"
        96, 99 -> "Thunderstorm with hail"
        else -> "Weather code $code"
    }
}
