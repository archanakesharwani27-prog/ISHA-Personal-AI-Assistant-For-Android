package com.aura.assistant

import com.aura.assistant.ai.IndiaTelecomDirectory
import com.aura.assistant.ai.IshaCallerLookupEngine as Lookup
import com.aura.assistant.ai.IshaCallerVault
import com.aura.assistant.ai.IshaSearchGroundingClient
import com.aura.assistant.ai.IshaWeatherEngine
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CallerIdentificationTest {
    @Test fun numbersKeepTheirCountryCode() {
        assertEquals("+919876543210", Lookup.normalize("098765 43210"))
        assertEquals("+449876543210", Lookup.normalize("0044 98765-43210"))
        assertEquals("+911800123456", Lookup.normalize("1800 123 456"))
        assertEquals("+911409876543", Lookup.normalize("1409876543"))
        assertEquals("+915222234567", Lookup.normalize("0522-2234567"))
        assertNull(Lookup.normalize("private"))
        assertNull(Lookup.normalize("12+3456789"))
    }

    @Test fun timeoutAndDirectoryCanOnlySpeakOncePerCall() {
        val first = CallerAnnouncement("+12345678")
        assertEquals(
            "Incoming call from plus 1 2 3 4 5 6 7 8. Caller name unknown.",
            first.speech(null)
        )
        assertNull(first.speech(null))
        assertEquals(
            "Incoming call from First Shop. Identified by Isha.",
            first.speech("First Shop")
        )
        assertNull(first.speech("First Shop"))

        val next = CallerAnnouncement("+12345679")
        assertEquals(
            "Incoming call from Next Shop. Identified by Isha.",
            next.speech("Next Shop")
        )
        assertNull(next.speech(null))
        assertNull(next.speech("Next Shop"))

        val indianNamed = CallerAnnouncement("+919876543210")
        assertEquals(
            "Incoming call from Rahul Verma. Identified by Isha.",
            indianNamed.speech("Rahul Verma", "Reliance Jio", "Uttar Pradesh (East)")
        )

        val indianUnknownWithCarrier = CallerAnnouncement("+918081635899")
        assertEquals(
            "Incoming call from plus 9 1 8 0 8 1 6 3 5 8 9 9. Caller name unknown.",
            indianUnknownWithCarrier.speech(null, "Reliance Jio", "Uttar Pradesh (East)", false)
        )
    }

    @Test fun providerCityAndListedCarrierAreNeverSimRegistrationOrCurrentOperator() {
        val directory = JsonParser.parseString("""{"data":[{"name":"Example Shop","phones":[{"e164Format":"+919876543210","carrier":"Example Tel"}],"addresses":[{"city":"Delhi"}]}]}""")
        val result = Lookup.parseListing("+919876543210", "Directory", directory)
        assertEquals("Example Shop", result.name)
        assertEquals("Example Tel", result.reportedCarrier)
        assertNull(result.currentOperator)
        assertNull(result.telecomCircle)
        assertFalse(result.summary().contains("Delhi"))
        assertNull(Lookup.parseListing("+449876543210", "Directory", directory).name)
    }

    @Test fun directoryCanReturnNetworkWithoutAName() {
        val result = Lookup.parseListing("+919876543210", "Directory",
            JsonParser.parseString("""{"name":"Unknown","currentOperator":"Example Tel","telecomCircle":"Delhi"}"""))
        assertNull(result.name)
        assertEquals("Example Tel", result.currentOperator)
        assertEquals("Delhi", result.telecomCircle)
        assertNull(result.spamReported)
    }

    @Test fun dotDirectoryResolvesIndianOperatorCircleStdAndDlt() {
        val upJio = IndiaTelecomDirectory.lookup("+918081635899")
        assertEquals("Reliance Jio", upJio.allottedOperator)
        assertEquals("Uttar Pradesh (East)", upJio.registeredCircle)
        assertTrue(upJio.isMnpCaveated)

        val up8707 = IndiaTelecomDirectory.lookup("+918707807072")
        assertEquals("Airtel (Telenor)", up8707.allottedOperator)
        assertEquals("Uttar Pradesh (East)", up8707.registeredCircle)

        val up9956 = IndiaTelecomDirectory.lookup("+919956592069")
        assertEquals("Airtel", up9956.allottedOperator)
        assertEquals("Uttar Pradesh (East)", up9956.registeredCircle)

        val up9236 = IndiaTelecomDirectory.lookup("+919236269135")
        assertEquals("Airtel (Tata DoCoMo)", up9236.allottedOperator)
        assertEquals("Uttar Pradesh (East)", up9236.registeredCircle)

        val delhiAirtel = IndiaTelecomDirectory.lookup("+919810012345")
        assertEquals("Airtel", delhiAirtel.allottedOperator)
        assertEquals("Delhi NCR", delhiAirtel.registeredCircle)

        val lucknowStd = IndiaTelecomDirectory.lookup("+915222234567")
        assertEquals("Lucknow (UP East)", lucknowStd.registeredCircle)
        assertFalse(lucknowStd.isMnpCaveated)

        val tollFree = IndiaTelecomDirectory.lookup("+911800123456")
        assertTrue(tollFree.isTollFree)
        assertFalse(tollFree.isMnpCaveated)

        val dltSpam = IndiaTelecomDirectory.lookup("+911403123456")
        assertTrue(dltSpam.isTelemarketer)
        assertFalse(dltSpam.isMnpCaveated)

        val tollFreeResult = Lookup.CallerIdentityResult(
            number = "+9118001801111",
            source = "Google Search Grounding",
            allottedOperator = tollFree.allottedOperator,
            telecomCircle = tollFree.registeredCircle,
            webClueSummary = "PMJJBY helpline number",
            isMnpCaveated = tollFree.isMnpCaveated
        )
        assertFalse(tollFreeResult.summary().contains("nahi mila"))
        assertFalse(tollFreeResult.summary().contains("MNP port"))
    }

    @Test fun callerVaultRejectsGenericDialerLabels() {
        assertTrue(IshaCallerVault.isValidCallerName("Ansh Kesharwani"))
        assertTrue(IshaCallerVault.isValidCallerName("Apollo Pharmacy Lucknow"))
        assertFalse(IshaCallerVault.isValidCallerName("Unknown Caller"))
        assertFalse(IshaCallerVault.isValidCallerName("Incoming call"))
        assertFalse(IshaCallerVault.isValidCallerName("VoLTE"))
        assertFalse(IshaCallerVault.isValidCallerName("SIM 1"))
        assertFalse(IshaCallerVault.isValidCallerName("9876543210"))
    }

    @Test fun searchGroundingJsonParserHandlesFencedResponses() {
        val validJson = """
            ```json
            {"found":true,"owner_name":"City Medical Store","category":"Business","location":"Lucknow, UP","verified_operator":null,"spam_reported":false,"summary":"Listed on Justdial as City Medical Store in Lucknow."}
            ```
        """.trimIndent()
        val parsed = IshaSearchGroundingClient.parseGroundedCallerJson(validJson, "Google Search")
        assertNotNull(parsed)
        assertEquals("City Medical Store", parsed?.ownerName)
        assertEquals("Business", parsed?.category)
        assertEquals("Lucknow, UP", parsed?.locationOrCity)
        assertFalse(parsed?.spamReported ?: true)

        val notFoundJson = """{"found":false,"owner_name":null,"category":"None","location":null,"spam_reported":false,"summary":""}"""
        assertNull(IshaSearchGroundingClient.parseGroundedCallerJson(notFoundJson, "Google Search"))
    }

    @Test fun weatherEngineParsesOpenMeteoAndWmoCodes() {
        val sampleJson = """
            {
              "current": {
                "temperature_2m": 24.4,
                "apparent_temperature": 23.8,
                "relative_humidity_2m": 58,
                "weather_code": 1,
                "wind_speed_10m": 11.2
              },
              "daily": {
                "weather_code": [1, 61],
                "temperature_2m_max": [26.8, 22.1],
                "temperature_2m_min": [13.2, 12.0],
                "precipitation_probability_max": [5, 70]
              }
            }
        """.trimIndent()
        val report = IshaWeatherEngine.parseOpenMeteoJson("Lucknow, Uttar Pradesh", sampleJson)
        assertNotNull(report)
        val summary = report!!.formatSummary()
        assertTrue(summary.contains("Lucknow, Uttar Pradesh"))
        assertTrue(summary.contains("24°C"))
        assertTrue(summary.contains("Mainly clear"))
        assertTrue(summary.contains("Humidity: 58%"))
        assertTrue(summary.contains("Rain 70%"))
    }

    @Test fun weatherPlaceExtractorIgnoresConversationalFollowUpQuestions() {
        assertEquals("", IshaWeatherEngine.extractRequestedPlace("kal barish hogi kya"))
        assertEquals("", IshaWeatherEngine.extractRequestedPlace("aaj weather kaisa hai"))
        assertEquals("lucknow", IshaWeatherEngine.extractRequestedPlace("aaj lucknow ka weather kaisa hai").lowercase())
    }
}
