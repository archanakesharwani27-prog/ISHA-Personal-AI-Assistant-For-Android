package com.aura.assistant

import android.content.ContextWrapper
import com.aura.assistant.ai.IshaMemoryManager
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.ai.IshaToolRouter
import com.aura.assistant.brain.IntentRouter
import com.aura.assistant.brain.LocalCommandPlanner
import com.aura.assistant.brain.OfflineReflexEngine
import com.aura.assistant.security.PolicyDecision
import com.aura.assistant.security.PolicyEngine
import com.aura.assistant.tools.RiskLevel
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Master verification matrix across ALL 129 tools, router domains, offline plans,
 * safety/complaint guards, and multi-style (English / Hinglish / Devanagari / Misspelled) commands.
 */
class FullFeatureAndCommandMatrixTest {

    @Test
    fun all129DeclaredToolsHaveValidSchemasAndAreRoutable() {
        val decls = IshaToolRegistry.getGeminiToolDeclarations()
        assertEquals("Expected 129 tools registered cleanly", 129, decls.size())

        val allRoutableTools = buildSet {
            addAll(IshaToolRouter.MEDIA_TOOLS)
            addAll(IshaToolRouter.HARDWARE_TOOLS)
            addAll(IshaToolRouter.COMMS_TOOLS)
            addAll(IshaToolRouter.SCREEN_INTERACTIVE_TOOLS)
            addAll(IshaToolRouter.MCP_META_TOOLS)
            addAll(IshaToolRouter.VIDEO_STUDIO_TOOLS)
            addAll(IshaToolRouter.TIME_PRODUCTIVITY_TOOLS)
            addAll(IshaToolRouter.SYSTEM_DIAGNOSTICS_TOOLS)
            addAll(IshaToolRouter.APPS_NAV_TOOLS)
            addAll(IshaToolRouter.WEB_TOOLS)
            addAll(IshaToolRouter.EVERYDAY_COMMERCE_SOCIAL_TOOLS)
            addAll(IshaToolRouter.CODE_AND_FILE_TOOLS)
            addAll(IshaToolRouter.LIVE_VOICE_CORE_TOOLS)
        }

        val declaredNames = mutableListOf<String>()
        for (i in 0 until decls.size()) {
            val obj = decls[i].asJsonObject
            val name = obj.get("name")?.asString.orEmpty()
            val desc = obj.get("description")?.asString.orEmpty()
            val params = obj.getAsJsonObject("parameters")
            assertTrue("Tool name blank at index $i", name.isNotBlank())
            assertTrue("Description blank for $name", desc.isNotBlank())
            assertNotNull("Parameters object missing for $name", params)
            assertEquals("OBJECT", params.get("type")?.asString?.uppercase())
            declaredNames.add(name)
        }

        val unreachable = declaredNames.filterNot { it in allRoutableTools }
        assertTrue("All 129 declared tools must be reachable via IshaToolRouter; missing=$unreachable", unreachable.isEmpty())

        // Verify OpenAI conversion succeeds for full tool set without dropping entries
        val openAiTools = IshaToolRegistry.convertGeminiDeclarationsToOpenAi(decls)
        assertEquals(129, openAiTools.size())
    }

    @Test
    fun routingCoversAllFeatureCategoriesAcrossEnglishHinglishHindiAndTypos() {
        val cases = listOf(
            "turn on flashlight and set volume 80" to setOf("toggle_flashlight", "set_volume"),
            "tarch on krdo aur volum 80 krdo" to setOf("toggle_flashlight", "set_volume"),
            "टॉर्च चालू करो और ब्राइटनेस 50 करो" to setOf("toggle_flashlight", "set_brightness"),
            "blutoth earbuds aur default assistant status batao" to setOf("manage_bluetooth_assistant"),
            "wifi network aur hotspot status batao" to setOf("get_wifi_networks", "get_device_connectivity_and_usage"),
            "battery percentage aur device health check karo" to setOf("get_battery_status", "check_device_health"),
            "running apps aur storage space check karo" to setOf("get_running_apps", "get_storage_space"),
            "gallery organize kardo" to setOf("organize_gallery"),
            "alrm lga do subah 7 bje" to setOf("create_alarm"),
            "3 minute ka timer aur kal ka calendar meeting add karo" to setOf("set_timer", "add_calendar_event"),
            "abhi time aur date batao" to setOf("get_current_time"),
            "aaj mumbai me mausm kesa rhega" to setOf("get_weather"),
            "gold rate aur latest news search karo" to setOf("search_internet", "get_latest_news"),
            "chrome history clear karo" to setOf("clear_chrome_history"),
            "youtube watch history clear karo" to setOf("clear_youtube_history"),
            "youtbe pr lofi video play karo" to setOf("play_youtube", "play_media"),
            "लेटेस्ट वीडियो प्ले करके देखो" to setOf("play_youtube", "play_media"),
            "spotify par gaana play karo" to setOf("spotify_control", "play_media"),
            "watsap par ansh ko message bhejo" to setOf("send_whatsapp"),
            "9721829880 par call aur caller identify karo" to setOf("make_call", "identify_caller"),
            "whatsapp media delete karo" to setOf("delete_whatsapp_media"),
            "recent sms aur notifications read karo" to setOf("read_recent_sms", "read_notifications"),
            "screen capture karke screen par kya dikh raha hai read karo" to setOf("take_screenshot", "read_screen_text"),
            "Settings open karke universal app controller se Display tap karo" to setOf("open_app", "universal_app_control"),
            "Google Maps par Delhi navigation dikhao" to setOf("navigate_maps"),
            "Instagram par @google search karke follow karo aur reel WhatsApp share karo" to setOf("instagram_user_action", "social_share_to_app"),
            "Facebook Snapchat Telegram Twitter actions" to setOf("facebook_control", "snapchat_control", "telegram_action", "twitter_control"),
            "Zomato par khana aur Uber ride aur Amazon cart check karo" to setOf("food_delivery_control", "ride_booking_control", "shopping_control"),
            "GPay se UPI QR scan karo" to setOf("upi_payment_control"),
            "HTML calculator file save karo aur JavaScript code run karo" to setOf("write_local_file", "execute_code"),
            "mere phone ke videos list karo aur video trim karo" to setOf("list_device_videos", "edit_video"),
            "mere phone ke videos list karo" to setOf("list_device_videos"),
            "connected mcp servers sync karo" to setOf("list_mcp_servers", "sync_mcp_server"),
            "connected mcp servers dikhao" to setOf("list_mcp_servers"),
            "emergency siren bajao" to setOf("play_siren"),
            "morning routine chalao aur dusre phone par camera kholo" to setOf("run_named_routine", "dispatch_remote_command")
        )

        for ((prompt, expectedTools) in cases) {
            val resolved = IshaToolRouter.resolveToolNamesForPrompt(prompt)
            for (expected in expectedTools) {
                assertTrue(
                    "Expected '$expected' for prompt '$prompt', got=$resolved",
                    expected in resolved
                )
            }
        }
    }

    @Test
    fun offlineReflexAndLocalPlannerCoverCoreControlsAndRejectComplaintsOrFragments() = runBlocking {
        val dummyContext = ContextWrapper(null)

        // Safe OfflineReflex dry runs (execute = false) + negative guards
        val offlineHits = listOf(
            "torch jalao" to "toggle_flashlight",
            "tarch bnd krdo" to "toggle_flashlight",
            "volume 75 karo" to "set_volume",
            "brihtnes 40 krdo" to "set_brightness",
            "wifi chalu karo" to "toggle_wifi",
            "blutoth band karo" to "toggle_bluetooth",
            "dnd on karo" to "set_dnd",
            "alarm 6:30 am set karo" to "create_alarm",
            "5 minute ka timer lagao" to "set_timer",
            "abhi time kya hua hai" to "get_current_time",
            "camra kholo" to "open_camera",
            "watsap kholo" to "open_app",
            "sun rahi ho" to "attention_check"
        )
        for ((prompt, expectedTool) in offlineHits) {
            val res = OfflineReflexEngine.tryExecute(dummyContext, prompt, execute = false)
            assertNotNull("Expected offline plan for '$prompt'", res)
            assertTrue("Expected '$expectedTool' for '$prompt', got '${res?.toolName}'", res!!.toolName.contains(expectedTool))
        }

        // Negative & complaint guards
        val guardPrompts = listOf(
            "mera wifi kharab ho gaya hai kaam nahi chal raha",
            "battery me bahut problem aa rahi hai",
            "bluetooth awaz me dikkat hai",
            "touch screen me dikkat aa rahi hai"
        )
        assertTrue(com.aura.assistant.brain.IshaSpeechCorrector.normalizeForRouting("touch screen check karo").contains("touch"))
        for (prompt in guardPrompts) {
            assertTrue("Complaint guard failed for '$prompt'", IntentRouter.isComplaintOrProblem(prompt))
            assertNull("Offline reflex must NOT execute hardware tools on complaint '$prompt'",
                OfflineReflexEngine.tryExecute(dummyContext, prompt, execute = false))
            val routed = IshaToolRouter.resolveToolNamesForPrompt(prompt)
            assertFalse("toggle_wifi must not be attached on complaint '$prompt'", "toggle_wifi" in routed)
            assertFalse("toggle_bluetooth must not be attached on complaint '$prompt'", "toggle_bluetooth" in routed)
        }

        // Incomplete ASR fragment guard
        assertNull(LocalCommandPlanner.parse("Open your"))

        // High-risk confirmations & security boundaries
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, PolicyEngine.evaluate("send_whatsapp", RiskLevel.HIGH))
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, PolicyEngine.evaluate("send_sms", RiskLevel.HIGH))
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, PolicyEngine.evaluate("make_call", RiskLevel.HIGH))
        assertEquals(PolicyDecision.REQUIRE_CONFIRMATION, PolicyEngine.evaluate("delete_file", RiskLevel.HIGH))
        assertEquals(PolicyDecision.DENY_UNSAFE, PolicyEngine.evaluate("any_critical_tool", RiskLevel.CRITICAL))

        // Live frame sampler deduplication & reset contract
        var sentFrames = 0
        val sampler = com.aura.assistant.vision.ScreenFrameSampler { sentFrames++ }
        val sampleJpeg = ByteArray(1024) { (it % 127).toByte() }
        sampler.processJpeg(sampleJpeg, forceSend = true)
        assertEquals(1, sentFrames)
        sampler.processJpeg(sampleJpeg, forceSend = false)
        assertEquals(1, sentFrames) // identical frame skipped
        sampler.reset()
        sampler.processJpeg(sampleJpeg, forceSend = true)
        assertEquals(2, sentFrames)

        // Secret redaction guard in MemoryManager
        assertTrue(IshaMemoryManager.containsSensitiveSecret("AIzaSyD123456789012345678901234"))
        assertTrue(IshaMemoryManager.containsSensitiveSecret("Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.123456"))
    }
}
