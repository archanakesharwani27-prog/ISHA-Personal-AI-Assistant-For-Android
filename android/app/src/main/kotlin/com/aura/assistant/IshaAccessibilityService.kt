package com.aura.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aura.assistant.ai.GeminiChatService
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.net.URLEncoder

/**
 * Full autonomous UI control service for ISHA.
 *
 * Capabilities:
 *  - WhatsApp auto-send (existing)
 *  - Play Store install/uninstall (existing)
 *  - Gmail compose + send (NEW)
 *  - Instagram DM (NEW)
 *  - Facebook post (NEW)
 *  - YouTube like, subscribe, and skip-ad automation (NEW)
 *  - System-wide screen capture without prompt on Android 11+ (NEW)
 *  - Swipe gestures via GestureDescription (NEW)
 *  - Type into focused text fields (NEW)
 */
open class IshaAccessibilityService : AccessibilityService() {

    companion object {
        var instance: IshaAccessibilityService? = null

        private val _isConnectedFlow = kotlinx.coroutines.flow.MutableStateFlow(false)
        val isConnectedFlow: kotlinx.coroutines.flow.StateFlow<Boolean> = _isConnectedFlow

        fun matchesComponentName(enabledServices: String?, packageName: String, serviceClassName: String): Boolean {
            if (enabledServices.isNullOrBlank()) return false
            val full = "$packageName/$serviceClassName"
            val shortName = if (serviceClassName.startsWith(packageName)) {
                "$packageName/${serviceClassName.removePrefix(packageName)}"
            } else full
            return enabledServices.split(':').any { entry ->
                val trimmed = entry.trim()
                trimmed.equals(full, ignoreCase = true) ||
                    trimmed.equals(shortName, ignoreCase = true) ||
                    trimmed.endsWith("/$serviceClassName", ignoreCase = true)
            }
        }

        fun isEnabledInSettings(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val enabled = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
                matchesComponentName(enabled, context.packageName, IshaAccessibilityService::class.java.name)
            } catch (_: Throwable) {
                false
            }
        }

        private const val TAG = "IshaA11y"
        private val screenshotExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "IshaScreenCaptureWorker").apply { priority = Thread.NORM_PRIORITY }
        }

        const val ACTION_PLAN_DONE = "com.aura.A11Y_PLAN_DONE"
        const val EXTRA_PLAN_TAG   = "planTag"
        const val EXTRA_SUCCESS    = "success"

        // Package names
        private const val PKG_WHATSAPP   = "com.whatsapp"
        private const val PKG_WA_BIZ     = "com.whatsapp.w4b"
        private const val PKG_PLAY       = "com.android.vending"
        private const val PKG_INSTALLER  = "com.google.android.packageinstaller"
        private const val PKG_INSTALLER2 = "com.android.packageinstaller"
        private const val PKG_GMAIL      = "com.google.android.gm"
        private const val PKG_INSTAGRAM  = "com.instagram.android"
        private const val PKG_FACEBOOK   = "com.facebook.katana"
        private const val PKG_YOUTUBE    = "com.google.android.youtube"
        private const val PKG_TELEGRAM   = "org.telegram.messenger"
        private const val PKG_TWITTER    = "com.twitter.android"
        private const val PKG_SNAPCHAT   = "com.snapchat.android"
        private const val PKG_SPOTIFY    = "com.spotify.music"
        private const val PKG_ZOMATO     = "com.application.zomato"
        private const val PKG_SWIGGY     = "in.swiggy.android"
        private const val PKG_UBER       = "com.ubercab"
        private const val PKG_OLA        = "com.olacabs.customer"
        private const val PKG_AMAZON     = "com.amazon.mShop.android.shopping"
        private const val PKG_FLIPKART   = "com.flipkart.android"
        private const val PKG_GPAY       = "com.google.android.apps.nfc.payment"
        private const val PKG_PHONEPE    = "com.phonepe.app"
        private const val PKG_PAYTM      = "net.one97.paytm"
        private const val PKG_CHROME     = "com.android.chrome"

        // Hint lists for WhatsApp / install / uninstall (enhanced for multilingual & IDs)
        private val SEND_HINTS     = listOf("send", "com.whatsapp:id/send", "com.whatsapp.w4b:id/send", "भेजें", "bhejo", "send message")
        private val LIKE_HINTS     = listOf("like", "heart", "favorite", "save to your library", "add to library")
        private val INSTALL_HINTS  = listOf(
            // English — Google Play Store button labels on all OEMs
            "install", "download", "update", "get", "buy",
            // Hindi (Play Store localized labels)
            "स्थापित करें", "डाउनलोड करें", "अपडेट करें", "प्राप्त करें",
            // Tamil, Telugu, Bengali (common in India)
            "நிறுவு", "డౌన్లోడ్", "ইনস্টল করুন",
        )
        private val UNINSTALL_HINTS = listOf("ok", "uninstall", "delete", "remove", "un-install", "uninstall anyway", "theek hai")

        // YouTube hints
        private val YOUTUBE_LIKE_HINTS = listOf(
            "like this video", "like", "i like this", "पसंद करें", "like button", "thumbs up"
        )
        private val YOUTUBE_SUBSCRIBE_HINTS = listOf(
            "subscribe", "subscribed", "सदस्यता लें"
        )
        private val YOUTUBE_SKIP_AD_HINTS = listOf(
            "skip ad", "skip ads", "skip", "विज्ञापन छोड़ें", "skip in"
        )
        private val YOUTUBE_SKIP_AD_RES_IDS = listOf(
            "skip_ad_button",
            "modern_skip_ad_button",
            "skip_ad_button_text",
            "ad_skip_button",
            "skip_button",
            "skip_ad_action"
        )
        private val YOUTUBE_SKIP_AD_STRICT_TEXTS = listOf(
            "skip ad",
            "skip ads",
            "skip",
            "विज्ञापन छोड़ें"
        )

        // General dialog, ad overlay, and popup dismissal hints (exclude bare "skip" so player seek/chapter buttons aren't pressed)
        val INTERRUPTING_DIALOG_HINTS = listOf(
            "skip ad", "skip ads", "skip in", "विज्ञापन छोड़ें",
            "not now", "dismiss", "maybe later", "cancel", "close", "no thanks",
            "later", "रद्द करें", "बंद करें", "remind me later", "ask me later",
            "deny", "don't allow", "decline", "got it", "i agree", "allow access",
            "don't show again", "कभी नहीं", "बाद में"
        )
        val CLOSE_RESOURCE_HINTS = listOf(
            "close", "dismiss", "cancel", "skip", "btn_close", "close_btn", "iv_close",
            "close_button", "action_close", "skip_ad_button", "close_icon", "btn_dismiss", "img_close"
        )
    }

    // ── Legacy pending booleans ────────────────────────────────────────────────
    @Volatile private var pendingWhatsappSend  = false
    @Volatile private var pendingWhatsappPreFilledSend = false
    @Volatile private var preFilledSendToken = 0L
    @Volatile var lastWhatsappPreFilledSendState: String = "idle"
    @Volatile private var pendingAutoInstall   = false
    @Volatile private var pendingAutoUninstall = false

    // ── Hands-Free Mobile Agent Pending States (Panda-Style Engine) ───────────
    @Volatile var pendingYouTubeAutoPlay = false
    @Volatile var pendingYouTubeQuery = ""
    @Volatile var youTubePlaybackVerified = false
    @Volatile var lastYouTubeTapTime = 0L
    @Volatile var youTubeTapAttempts = 0
    @Volatile var lastYouTubeA11yProcessTime = 0L
    @Volatile var pendingHotspotToggle: Boolean? = null
    @Volatile var pendingNavigationMode: String? = null
    @Volatile var pendingWifiToggle: Boolean? = null
    @Volatile var pendingBluetoothToggle: Boolean? = null
    @Volatile var lastKnownWhatsappContactTitle: String? = null

    // ── Continuous WhatsApp Chat State ──────────────────────────────────────────
    @Volatile var isContinuousChatActive: Boolean = false
    @Volatile var continuousChatContact: String = ""
    @Volatile private var lastProcessedIncomingMessage: String = ""
    @Volatile private var lastIshaSentReply: String = ""
    @Volatile private var waitingForIncomingReply: Boolean = false
    @Volatile private var isGeneratingContinuousReply: Boolean = false
    private var lastContinuousChatActivityTime: Long = 0L
    private val continuousChatScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val continuousChatDebounceRunnable = Runnable {
        checkAndTriggerContinuousChatReply()
    }
    // Rolling multi-turn history for context retention (capped at 20 pairs = 40 turns)
    private val continuousChatHistory = ArrayDeque<com.aura.assistant.data.ChatMessage>()

    @Volatile var lastObservedForegroundPackage: String? = null
    @Volatile var lastObservedForegroundAtMs: Long = 0L
    @Volatile var lastPlanStatus: String = "idle"
    @Volatile var lastPlanTag: String = ""
    @Volatile var lastPlanUpdatedAtMs: Long = 0L

    // ── New action queue ───────────────────────────────────────────────────────
    private data class A11yStep(
        val clickHint:    String? = null,    // Text/contentDescription to find & click (supports '|' for fallbacks)
        val typeText:     String? = null,    // Text to type into focused field
        val verifyHint:   String? = null,    // Optional: confirm this text is now visible (plan success marker)
        val globalAction: Int?    = null,    // Optional: performGlobalAction(action)
        val delayMs:      Long    = 600,
    )

    @Volatile private var pendingPlan: List<A11yStep>? = null
    @Volatile private var planTag: String = ""
    private var planIndex = 0
    private val stepHandler = Handler(Looper.getMainLooper())
    private val hybridHandler = Handler(Looper.getMainLooper())
    @Volatile private var hybridSearchToken = 0
    // Timeout runnable: if plan doesn't complete in 25s → broadcast failure
    private val planTimeoutRunnable = Runnable { onPlanFinished(false) }

    private val stepRunnable = Runnable { executeNextStep() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnectedFlow.value = true
        Log.i(TAG, "AuraAccessibilityService connected")
        try {
            com.aura.assistant.sync.IshaCrossDeviceBridge.init(applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize CrossDeviceBridge from AccessibilityService: ${e.message}")
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
            _isConnectedFlow.value = false
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            _isConnectedFlow.value = false
        }
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // ── Event Listener ────────────────────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val lowerPkg = pkg.lowercase()
            val isTransientSys = lowerPkg == "com.android.systemui" ||
                lowerPkg.contains("inputmethod") ||
                lowerPkg.contains("honeyboard") ||
                lowerPkg.contains("gboard") ||
                lowerPkg.contains("latinime") ||
                lowerPkg.contains("swiftkey")
            if (!isTransientSys && lowerPkg.contains('.')) {
                lastObservedForegroundPackage = lowerPkg
                lastObservedForegroundAtMs = System.currentTimeMillis()
            }
        }

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val root = rootInActiveWindow ?: return

        // Live Dialer / Truecaller Multi-Window Overlay Capture while call is ringing
        val callerApps = setOf("com.google.android.dialer", "com.truecaller", "com.android.incallui", "com.samsung.android.incallui", "com.android.dialer")
        if (IshaCallAnnouncerManager.isRinging) {
            if (IshaCallAnnouncerManager.isActiveCallOrOutgoingAudio(applicationContext)) {
                IshaCallAnnouncerManager.onCallEnded(applicationContext)
            } else {
                val ringingNumber = IshaCallAnnouncerManager.currentCallerNumber
                val allWindows = runCatching { windows }.getOrNull().orEmpty()
                var detectedPkg: String? = null
                var candidateName: String? = null
                for (win in allWindows) {
                    val wRoot = runCatching { win.root }.getOrNull() ?: continue
                    val wPkg = wRoot.packageName?.toString() ?: continue
                    if (wPkg !in callerApps) continue
                    val found = extractVisibleCallerNameFromTree(wRoot, ringingNumber)
                    if (!found.isNullOrBlank()) {
                        detectedPkg = wPkg
                        candidateName = found
                        break
                    }
                }
                if (candidateName.isNullOrBlank() && pkg in callerApps) {
                    detectedPkg = pkg
                    candidateName = extractVisibleCallerNameFromTree(root, ringingNumber)
                }
                if (!candidateName.isNullOrBlank()) {
                    val appLabel = when (detectedPkg) {
                        "com.truecaller" -> "Truecaller Screen"
                        "com.google.android.dialer" -> "Google Phone Screen"
                        else -> "Dialer Screen"
                    }
                    IshaCallAnnouncerManager.onLiveCallerBannerUpdated(
                        context = applicationContext,
                        callerName = candidateName,
                        numberHint = ringingNumber,
                        source = appLabel
                    )
                }
            }
        }

        // Legacy handlers
        if (pkg == PKG_WHATSAPP || pkg == PKG_WA_BIZ) {
            val contactTitle = getWhatsappActiveContactTitle()
            if (!contactTitle.isNullOrBlank()) {
                lastKnownWhatsappContactTitle = contactTitle
            }
            if (pendingWhatsappSend && hasWhatsappChatEntry(root)) {
                val legacySend = findWhatsappMediaSendButton(root, allowFabFallback = false)
                if (legacySend != null && clickNodeOrTap(legacySend)) {
                    pendingWhatsappSend = false
                    Log.i(TAG, "Legacy WhatsApp Send clicked inside active chat")
                }
            }
            if (isContinuousChatActive && isWhatsappChatOpen()) {
                handleContinuousChatEvent(root)
            }
        }
        if (pendingAutoInstall) {
            // Only tap Install on the Play Store or Package Installer screens
            val isPlayStore = pkg == "com.android.vending" || pkg == PKG_INSTALLER || pkg == PKG_INSTALLER2
            if (isPlayStore && clickFirstMatch(root, INSTALL_HINTS)) {
                pendingAutoInstall = false
                Log.i(TAG, "Auto-install tapped Install button in $pkg")
            }
        }
        if (pendingAutoUninstall) {
            if (clickFirstMatch(root, UNINSTALL_HINTS)) pendingAutoUninstall = false
        }
        if (pkg == PKG_YOUTUBE && root.packageName?.toString() == PKG_YOUTUBE) {
            val now = System.currentTimeMillis()
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || (now - lastYouTubeA11yProcessTime >= 1200L)) {
                lastYouTubeA11yProcessTime = now
                // Auto skip ads if skip button is visible on YouTube
                performYoutubeSkipAd()
                if (pendingYouTubeAutoPlay) {
                    if (isYouTubePlaybackActive(root)) {
                        pendingYouTubeAutoPlay = false
                        youTubePlaybackVerified = true
                        Log.i(TAG, "YouTube playback verified active via onAccessibilityEvent!")
                    } else {
                        clickYouTubeFirstVideo(root, pendingYouTubeQuery)
                    }
                }
            }
        }

        // Settings Automations (Hotspot, Navigation Mode, Wi-Fi, Bluetooth)
        if (pkg.contains("settings") || pkg == "com.android.settings") {
            if (pendingHotspotToggle != null) {
                if (performHotspotToggle(root, pendingHotspotToggle!!)) {
                    pendingHotspotToggle = null
                    Log.i(TAG, "Hotspot toggled successfully via onAccessibilityEvent!")
                }
            }
            if (pendingNavigationMode != null) {
                if (performNavigationModeClick(root, pendingNavigationMode!!)) {
                    pendingNavigationMode = null
                    Log.i(TAG, "Navigation mode switched successfully via onAccessibilityEvent!")
                }
            }
            if (pendingWifiToggle != null) {
                if (findAndToggleSwitch(listOf("wi-fi", "wifi", "internet"), pendingWifiToggle)) {
                    pendingWifiToggle = null
                }
            }
            if (pendingBluetoothToggle != null) {
                if (findAndToggleSwitch(listOf("bluetooth"), pendingBluetoothToggle)) {
                    pendingBluetoothToggle = null
                }
            }
        }

        // The scheduled runner owns plan advancement; accessibility events can arrive during a click.
    }

    /** Broadcasts plan completion result to Flutter via local broadcast. */
    private fun onPlanFinished(success: Boolean) {
        stepHandler.removeCallbacks(planTimeoutRunnable)
        stepHandler.removeCallbacks(stepRunnable)
        val tag = planTag
        pendingPlan = null
        planIndex = 0
        planTag = ""
        lastPlanTag = tag
        lastPlanStatus = if (success) "success" else "failed"
        lastPlanUpdatedAtMs = System.currentTimeMillis()
        Log.i(TAG, "Plan [$tag] finished — success=$success")
        try {
            val intent = Intent(ACTION_PLAN_DONE).apply {
                `package` = applicationContext.packageName
                putExtra(EXTRA_PLAN_TAG, tag)
                putExtra(EXTRA_SUCCESS, success)
            }
            applicationContext.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to broadcast plan done", e)
        }
    }

    private fun scheduleNextStep(plan: List<A11yStep>) {
        if (planIndex >= plan.size) {
            onPlanFinished(true)
            return
        }
        stepHandler.removeCallbacks(stepRunnable)
        stepHandler.postDelayed(stepRunnable, plan[planIndex].delayMs)
    }

    private var stepRetryCount = 0

    private fun executeNextStep() {
        val plan = pendingPlan ?: return
        if (!canInteractWithScreen()) { onPlanFinished(false); return }
        if (planIndex >= plan.size) { onPlanFinished(true); return }
        val step = plan[planIndex]
        val maxRetries = if (planTag.startsWith("instagram")) 18 else 4

        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() !in planPackages) {
            if (planIndex == 0 && !awaitingVerification && stepRetryCount++ < maxRetries) {
                stepHandler.postDelayed(stepRunnable, 500)
            } else {
                onPlanFinished(false)
            }
            return
        }
        if (!awaitingVerification && step.globalAction != null && !performGlobalAction(step.globalAction)) {
            onPlanFinished(false)
            return
        }
        if (!awaitingVerification && step.clickHint != null) {
            val hints = step.clickHint.split("|").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val clicked = hints.any { hint -> clickFirstMatch(root, listOf(hint)) }
            if (!clicked) {
                if (stepRetryCount < maxRetries) {
                    stepRetryCount++
                    stepHandler.postDelayed(stepRunnable, 600)
                    return
                }
                Log.w(TAG, "Plan [$planTag] step $planIndex failed on clickHint '${step.clickHint}'. Aborting plan.")
                onPlanFinished(false)
                return
            }
        }
        if (!awaitingVerification && step.typeText != null) {
            val focusedNode = findFocusedEditText(root) ?: findNode(root, listOf("com.whatsapp:id/search_input", "com.whatsapp:id/search_src_text", "com.whatsapp:id/entry"))
            if (focusedNode != null) {
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (!typeIntoNode(focusedNode, step.typeText)) { onPlanFinished(false); return }
            } else {
                if (stepRetryCount < maxRetries) {
                    stepRetryCount++
                    stepHandler.postDelayed(stepRunnable, 600)
                    return
                }
                Log.w(TAG, "Plan [$planTag] step $planIndex failed to find focused edit text. Aborting plan.")
                onPlanFinished(false)
                return
            }
        }

        if (step.verifyHint != null) {
            awaitingVerification = true
            val verifyRoot = rootInActiveWindow ?: root
            val verifyHints = step.verifyHint.split("|").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val verified = verifyHints.any { hint -> findNode(verifyRoot, listOf(hint)) != null }
            if (!verified) {
                if (stepRetryCount < maxRetries) {
                    stepRetryCount++
                    stepHandler.postDelayed(stepRunnable, 500)
                    return
                }
                // Verification failed — do not declare false success!
                onPlanFinished(false)
                return
            }
        }

        stepRetryCount = 0
        awaitingVerification = false
        planIndex++
        scheduleNextStep(plan)
    }

    private var awaitingVerification = false
    private var planPackages = emptySet<String>()

    private fun startPlan(tag: String, steps: List<A11yStep>) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            stepHandler.post { startPlan(tag, steps) }
            return
        }
        awaitingVerification = false
        planPackages = when {
            tag.startsWith("whatsapp") || tag == "clear_wa_chat" -> setOf("com.whatsapp", "com.whatsapp.w4b")
            tag.startsWith("instagram") -> setOf("com.instagram.android", "com.instagram.lite")
            tag.contains("youtube") -> setOf("com.google.android.youtube")
            tag == "gmail" -> setOf("com.google.android.gm")
            tag == "telegram_message" -> setOf("org.telegram.messenger", "org.telegram.messenger.web")
            tag == "twitter_post" -> setOf("com.twitter.android")
            tag == "facebook_post" -> setOf("com.facebook.katana", "com.facebook.lite")
            tag == "clear_chrome_history" -> setOf("com.android.chrome")
            tag == "upi_send_money" -> setOf("com.phonepe.app", "com.google.android.apps.nbu.paisa.user", "net.one97.paytm")
            else -> setOfNotNull(rootInActiveWindow?.packageName?.toString())
        }
        stepHandler.removeCallbacks(planTimeoutRunnable)
        stepHandler.removeCallbacks(stepRunnable)
        pendingPlan = steps
        planIndex = 0
        planTag = tag
        stepRetryCount = 0
        lastPlanTag = tag
        lastPlanStatus = "pending"
        lastPlanUpdatedAtMs = System.currentTimeMillis()
        // 25-second hard timeout — if plan doesn't finish, broadcast failure
        stepHandler.postDelayed(planTimeoutRunnable, 25_000L)
        scheduleNextStep(steps)
    }

    // ── WhatsApp & Automation Helpers ──────────────────────────────────────────

    private fun hasWhatsappChatEntry(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        if ((resId.endsWith(":id/entry") || (node.isEditable && !resId.contains("search") && !desc.contains("search") && !resId.contains("meta")))) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasWhatsappChatEntry(node.getChild(i))) return true
        }
        return false
    }

    private fun hasPrefilledWhatsappEntryText(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val isEntry = resId.endsWith(":id/entry") ||
                (node.isEditable && !resId.contains("search") && !desc.contains("search") && !resId.contains("meta"))
        if (isEntry) {
            val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
            if (!showingHint && !node.text?.toString().isNullOrBlank()) return true
        }
        for (i in 0 until node.childCount) {
            if (hasPrefilledWhatsappEntryText(node.getChild(i))) return true
        }
        return false
    }

    private fun returnToIshaFromWhatsapp(delayMs: Long = 1200L) {
        stepHandler.postDelayed({
            try {
                val targetPkg = com.aura.assistant.MainActivity.instance?.packageName ?: this@IshaAccessibilityService.packageName
                val returnIntent = packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                if (returnIntent != null) startActivity(returnIntent)
            } catch (e: Exception) {
                Log.w(TAG, "Return to foreground error: ${e.message}")
            }
        }, delayMs)
    }

    fun armWhatsappAutoSendPreFilled() {
        pendingWhatsappSend = false
        pendingWhatsappPreFilledSend = true
        val myToken = ++preFilledSendToken
        lastWhatsappPreFilledSendState = "pending"
        val delays = listOf(1000L, 2000L, 3200L, 4600L, 6000L, 7500L)
        delays.forEachIndexed { index, delay ->
            stepHandler.postDelayed({
                if (!pendingWhatsappPreFilledSend || myToken != preFilledSendToken) return@postDelayed
                val root = getWhatsappRoot()
                val pkg = root?.packageName?.toString() ?: ""
                val isWhatsappPkg = pkg == PKG_WHATSAPP || pkg == PKG_WA_BIZ || pkg.contains("whatsapp")
                val chatOpen = isWhatsappPkg && hasWhatsappChatEntry(root)
                Log.i(TAG, "WA prefilled tick ${delay}ms: pkg=$pkg chatOpen=$chatOpen hasRoot=${root != null}")
                if (chatOpen) {
                    val sendBtn = findWhatsappMediaSendButton(root, allowFabFallback = false)
                    if (sendBtn != null && clickNodeOrTap(sendBtn)) {
                        pendingWhatsappPreFilledSend = false
                        lastWhatsappPreFilledSendState = "sent"
                        Log.i(TAG, "WhatsApp Send clicked via timer at ${delay}ms")
                        returnToIshaFromWhatsapp()
                        return@postDelayed
                    }
                }
                if (index == delays.lastIndex && pendingWhatsappPreFilledSend) {
                    pendingWhatsappPreFilledSend = false
                    if (chatOpen && hasPrefilledWhatsappEntryText(root)) {
                        val dm = resources.displayMetrics
                        performTap(dm.widthPixels * 0.91f, dm.heightPixels * 0.94f)
                        lastWhatsappPreFilledSendState = "sent"
                        Log.i(TAG, "WhatsApp Send FAB tapped inside prefilled chat at ${delay}ms")
                    } else {
                        lastWhatsappPreFilledSendState = if (chatOpen) {
                            "timeout_no_send_button"
                        } else if (isWhatsappPkg) {
                            "not_in_chat_screen"
                        } else {
                            "whatsapp_not_focused"
                        }
                        Log.w(TAG, "WhatsApp pre-filled send aborted: state=$lastWhatsappPreFilledSendState pkg=$pkg")
                    }
                    returnToIshaFromWhatsapp()
                }
            }, delay)
        }
    }

    fun armWhatsappSearchAndSend(contact: String, message: String) {
        pendingWhatsappSend = false
        pendingWhatsappPreFilledSend = false
        val cleanContact = contact.lowercase().trim()
        val firstWord = cleanContact.split(" ").firstOrNull() ?: cleanContact

        startPlan("whatsapp_search_send", listOf(
            A11yStep(clickHint = "com.whatsapp:id/search_fragment_holder|com.whatsapp:id/menuitem_search|search|ask meta ai", delayMs = 1200),
            A11yStep(clickHint = "com.whatsapp:id/search_input|com.whatsapp:id/search_src_text", delayMs = 500),
            A11yStep(typeText  = cleanContact, delayMs = 800),
            A11yStep(clickHint = "com.whatsapp:id/contactpicker_row_name|conversations_row_contact_name|$firstWord|$cleanContact", delayMs = 1200),
            A11yStep(clickHint = "com.whatsapp:id/entry|type a message|message", delayMs = 900),
            A11yStep(typeText  = message, delayMs = 800),
            A11yStep(clickHint = "com.whatsapp:id/send", delayMs = 600, verifyHint = "message sent")
        ))
    }

    /**
     * Explicit Meta AI interaction in WhatsApp when user specifically requests it.
     */
    fun armWhatsappAskMetaAi(query: String) {
        pendingWhatsappSend = false
        val isAlreadyInMeta = isWhatsappMetaAiChatOpen()

        if (isAlreadyInMeta) {
            startPlan("whatsapp_ask_meta_ai", listOf(
                A11yStep(clickHint = "com.whatsapp:id/entry|type a message|ask meta ai|message|संदेश", delayMs = 600),
                A11yStep(typeText = query, delayMs = 600),
                A11yStep(clickHint = "com.whatsapp:id/send|send|भेजें", delayMs = 600)
            ))
            return
        }

        val steps = mutableListOf<A11yStep>()
        if (isWhatsappChatOpen() && !isAlreadyInMeta) {
            steps.add(A11yStep(globalAction = GLOBAL_ACTION_BACK, delayMs = 600))
        }

        // Tap the Ask Meta AI / Search bar on the home screen
        steps.add(A11yStep(clickHint = "com.whatsapp:id/search_fragment_holder|com.whatsapp:id/search_input|ask meta ai or search", delayMs = 1000))
        steps.add(A11yStep(clickHint = "com.whatsapp:id/search_input|com.whatsapp:id/search_src_text", delayMs = 600))
        steps.add(A11yStep(typeText = query, delayMs = 800))
        // Click the purple "ASK" button to submit to Meta AI!
        steps.add(A11yStep(clickHint = "com.whatsapp:id/search_meta_ai_input_send_button|ask|पूछें", delayMs = 800))

        startPlan("whatsapp_ask_meta_ai", steps)
    }

    /**
     * Reads visible chat messages from active WhatsApp conversation.
     */
    fun getWhatsappVisibleMessages(): List<String> {
        val root = getWhatsappRoot() ?: rootInActiveWindow ?: return emptyList()
        val messages = mutableListOf<String>()

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val resId = node.viewIdResourceName ?: ""
            if (resId.endsWith(":id/message_text") || resId.endsWith(":id/caption")) {
                val t = node.text?.toString()?.trim()
                if (!t.isNullOrBlank() && !messages.contains(t)) {
                    messages.add(t)
                }
            }
            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }
        traverse(root)

        if (messages.isEmpty()) {
            val textHierarchy = getScreenTextHierarchy()
            val lines = textHierarchy.lines()
                .map { it.replace(Regex("^[🔘📄]\\s*"), "").trim() }
                .filter { line ->
                    val lower = line.lowercase()
                    line.length >= 2 &&
                    !line.startsWith("[Button]") &&
                    !lower.contains("end-to-end") &&
                    !lower.contains("type a message") &&
                    !lower.contains("search") &&
                    lower != "today" && lower != "yesterday" && lower != "message"
                }
            return lines
        }
        return messages
    }

    /**
     * Extracts the latest incoming message from Meta AI or a contact (ignoring the outgoing query and system UI).
     */
    fun extractLatestWhatsappIncomingMessage(query: String = ""): String? {
        val msgs = getWhatsappVisibleMessages()
        val normQuery = query.trim().lowercase()

        val candidates = msgs.filter { msg ->
            val norm = msg.trim().lowercase()
            norm.length >= 2 &&
            (normQuery.isBlank() || (norm != normQuery && !norm.contains(normQuery) && !normQuery.contains(norm))) &&
            !norm.matches(Regex("""^\d{1,2}:\d{2}\s*(?:am|pm|a\.m\.|p\.m\.)?$""")) &&
            !norm.contains("messages to yourself") &&
            !norm.contains("end-to-end encrypted") &&
            !norm.contains("ask meta ai")
        }

        return candidates.lastOrNull()
    }

    fun armWhatsappAutoSend(message: String = "") {
        pendingWhatsappSend = false  // Disable legacy single-tap handler
        pendingWhatsappPreFilledSend = false
        if (message.isBlank()) {
            pendingWhatsappSend = true
            return
        }
        if (!isWhatsappChatOpen()) {
            Log.w(TAG, "armWhatsappAutoSend: Not in active WhatsApp chat. Aborting to prevent Meta AI/search leak.")
            return
        }
        // Robust WhatsApp flow: focus message field → type text → click send
        startPlan("whatsapp_send", listOf(
            A11yStep(clickHint = "com.whatsapp:id/entry", delayMs = 600),
            A11yStep(typeText  = message, delayMs = 600),
            A11yStep(clickHint = "com.whatsapp:id/send", delayMs = 600, verifyHint = "message sent")
        ))
    }

    fun getWhatsappRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString() ?: ""
        if (activePkg == PKG_WHATSAPP || activePkg == PKG_WA_BIZ || activePkg.contains("whatsapp")) {
            return active
        }
        return try {
            windows?.mapNotNull { it.root }?.firstOrNull { node ->
                val p = node.packageName?.toString() ?: ""
                p == PKG_WHATSAPP || p == PKG_WA_BIZ || p.contains("whatsapp")
            } ?: active
        } catch (_: Exception) {
            active
        }
    }

    fun isWhatsappActive(): Boolean {
        val root = getWhatsappRoot() ?: return false
        val pkg = root.packageName?.toString() ?: ""
        return pkg == PKG_WHATSAPP || pkg == PKG_WA_BIZ || pkg.contains("whatsapp")
    }

    fun isWhatsappChatOpen(): Boolean {
        val root = getWhatsappRoot() ?: return false
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != PKG_WHATSAPP && pkg != PKG_WA_BIZ && !pkg.contains("whatsapp")) return false

        val inputHints = listOf(
            "com.whatsapp:id/entry", "com.whatsapp.w4b:id/entry",
            "type a message", "message", "संदेश लिखें", "संदेश"
        )
        val node = findNode(root, inputHints) ?: return false
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val text = (node.text?.toString() ?: "").lowercase()

        // STRICT: Exclude search bars and Meta AI prompt inputs
        if (resId.contains("search") || desc.contains("search") || text.contains("search") ||
            resId.contains("meta") || desc.contains("meta") || text.contains("meta")) {
            return false
        }
        return true
    }

    fun getWhatsappActiveContactTitle(): String? {
        val root = getWhatsappRoot() ?: return null
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != PKG_WHATSAPP && pkg != PKG_WA_BIZ && !pkg.contains("whatsapp")) return null

        val titleHints = listOf(
            "com.whatsapp:id/conversation_contact_name",
            "com.whatsapp:id/conversation_title",
            "com.whatsapp.w4b:id/conversation_contact_name",
            "com.whatsapp:id/toolbar"
        )
        val node = findNode(root, titleHints)
        if (node != null) {
            if (!node.text.isNullOrBlank()) {
                val t = node.text.toString().trim()
                if (!t.contains("meta", ignoreCase = true) && !t.equals("whatsapp", ignoreCase = true)) {
                    return t
                }
            }
            // If toolbar container, inspect direct children for contact title
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null && !child.text.isNullOrBlank()) {
                    val childTxt = child.text.toString().trim()
                    if (!childTxt.equals("WhatsApp", ignoreCase = true) &&
                        !childTxt.contains("Meta", ignoreCase = true) &&
                        childTxt.length < 40) {
                        return childTxt
                    }
                }
            }
        }
        return null
    }

    fun getWhatsappRawConversationTitle(): String? {
        val root = getWhatsappRoot() ?: return null
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != PKG_WHATSAPP && pkg != PKG_WA_BIZ && !pkg.contains("whatsapp")) return null

        val titleHints = listOf(
            "com.whatsapp:id/conversation_contact_name",
            "com.whatsapp:id/conversation_title",
            "com.whatsapp.w4b:id/conversation_contact_name",
            "com.whatsapp:id/toolbar"
        )
        val node = findNode(root, titleHints)
        if (node != null) {
            if (!node.text.isNullOrBlank()) {
                val t = node.text.toString().trim()
                if (!t.equals("whatsapp", ignoreCase = true)) return t
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null && !child.text.isNullOrBlank()) {
                    val childTxt = child.text.toString().trim()
                    if (!childTxt.equals("WhatsApp", ignoreCase = true) && childTxt.length < 40) {
                        return childTxt
                    }
                }
            }
        }
        return null
    }

    fun isWhatsappMetaAiChatOpen(): Boolean {
        val root = getWhatsappRoot() ?: return false
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != PKG_WHATSAPP && pkg != PKG_WA_BIZ && !pkg.contains("whatsapp")) return false

        val title = getWhatsappRawConversationTitle()?.lowercase() ?: ""
        if (title.contains("meta")) return true

        val hasMetaFeedback = findNode(root, listOf("thumbs up", "thumbs down", "good response", "bad response", "copy")) != null
        val hasEntry = findNode(root, listOf("com.whatsapp:id/entry", "ask meta ai")) != null
        return hasMetaFeedback || (title.contains("meta") && hasEntry)
    }

    /**
     * Instantly sends a message if WhatsApp is ALREADY open in the active chat.
     * Bypasses app launch, deep-links, and contact search entirely!
     * Executes robust multi-tier retries (350ms, 750ms, 1400ms) with relative FAB coordinate fallback.
     */
    fun armWhatsappInstantInChatSend(message: String): Boolean {
        val root = getWhatsappRoot() ?: rootInActiveWindow ?: return false
        val pkg = root.packageName?.toString() ?: ""
        if (pkg != PKG_WHATSAPP && pkg != PKG_WA_BIZ && !pkg.contains("whatsapp")) return false

        val inputHints = listOf(
            "com.whatsapp:id/entry", "com.whatsapp.w4b:id/entry",
            "type a message", "message", "संदेश लिखें", "संदेश"
        )
        val inputNode = findNode(root, inputHints) ?: findFocusedEditText(root)
        if (inputNode != null) {
            inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            typeIntoNode(inputNode, message)

            val sendHints = listOf("send", "com.whatsapp:id/send", "com.whatsapp.w4b:id/send", "भेजें", "send message")
            val sendDelays = listOf(350L, 750L, 1400L)
            var sent = false
            sendDelays.forEachIndexed { idx, delay ->
                stepHandler.postDelayed({
                    if (sent) return@postDelayed
                    val updatedRoot = rootInActiveWindow ?: return@postDelayed
                    if (clickFirstMatch(updatedRoot, sendHints)) {
                        sent = true
                        Log.i(TAG, "armWhatsappInstantInChatSend: clicked send button via node at ${delay}ms")
                    } else if (idx == sendDelays.size - 1) {
                        // Relative FAB coordinate fallback: tap adjacent to the input field bounds
                        val freshInput = findNode(updatedRoot, inputHints) ?: findFocusedEditText(updatedRoot)
                        val dm = resources.displayMetrics
                        if (freshInput != null) {
                            val inputRect = Rect()
                            freshInput.getBoundsInScreen(inputRect)
                            val tapX = (inputRect.right + dm.widthPixels) / 2f
                            val tapY = inputRect.centerY().toFloat()
                            performTap(tapX, tapY)
                            Log.i(TAG, "armWhatsappInstantInChatSend: tapped send FAB at ($tapX, $tapY) beside input box")
                        } else {
                            performTap(dm.widthPixels * 0.91f, dm.heightPixels * 0.94f)
                        }
                    }
                }, delay)
            }
            return true
        }
        return false
    }

    /**
     * Types a message into WhatsApp message entry field without clicking send.
     * Brings up keyboard and leaves text ready for review.
     */
    fun armWhatsappTypeMessage(message: String, onTyped: (() -> Unit)? = null) {
        val inputHints = listOf(
            "type a message", "message", "संदेश लिखें", "संदेश",
            "com.whatsapp:id/entry", "com.whatsapp.w4b:id/entry"
        )
        val delays = listOf(600L, 1200L, 2000L, 3000L)
        var typed = false
        delays.forEachIndexed { index, delay ->
            stepHandler.postDelayed({
                if (!typed) {
                    val waRoot = getWhatsappRoot() ?: rootInActiveWindow?.takeIf {
                        val p = it.packageName?.toString()?.lowercase()
                        p == PKG_WHATSAPP || p == PKG_WA_BIZ
                    }
                    if (waRoot != null) {
                        val inputNode = findNode(waRoot, inputHints)
                        if (inputNode != null) {
                            inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                            inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            val ok = typeIntoNode(inputNode, message)
                            if (ok) {
                                typed = true
                                Log.i(TAG, "armWhatsappTypeMessage: Typed into WhatsApp input node at ${delay}ms")
                                onTyped?.invoke()
                            }
                        } else {
                            val edit = findFocusedEditText(waRoot)
                            if (edit != null && typeIntoNode(edit, message)) {
                                typed = true
                                Log.i(TAG, "armWhatsappTypeMessage: Typed into focused WhatsApp edit at ${delay}ms")
                                onTyped?.invoke()
                            } else if (index == delays.size - 1) {
                                val dm = resources.displayMetrics
                                performTap(dm.widthPixels * 0.35f, dm.heightPixels * 0.94f)
                                stepHandler.postDelayed({
                                    val freshWaRoot = getWhatsappRoot() ?: rootInActiveWindow?.takeIf {
                                        val p = it.packageName?.toString()?.lowercase()
                                        p == PKG_WHATSAPP || p == PKG_WA_BIZ
                                    }
                                    val finalEdit = freshWaRoot?.let { findFocusedEditText(it) }
                                    if (finalEdit != null && typeIntoNode(finalEdit, message)) {
                                        typed = true
                                        onTyped?.invoke()
                                    }
                                }, 500L)
                            }
                        }
                    }
                }
            }, delay)
        }
    }

    fun armWhatsappSendImage(targetContact: String? = null) {
        val delays = listOf(800L, 1600L, 2600L, 3800L, 5000L)
        var contactSelected = false
        var imageSent = false

        delays.forEachIndexed { index, delay ->
            stepHandler.postDelayed({
                if (imageSent) return@postDelayed
                val root = getWhatsappRoot() ?: rootInActiveWindow ?: return@postDelayed

                // If in MediaComposerActivity and keyboard is up for caption, drop keyboard on index 1
                if (index == 1) {
                    val hasCaption = findNode(root, listOf("com.whatsapp:id/caption", "add a caption", "caption")) != null
                    if (hasCaption) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                }

                // 1. If on WhatsApp's "Send to..." contact picker, select target contact specifically by name (never group subtitles)
                if (!targetContact.isNullOrBlank() && !contactSelected) {
                    val clicked = selectWhatsappContactInPicker(root, targetContact)
                    if (clicked) {
                        Log.i(TAG, "WhatsApp Send to... selected contact '$targetContact' at ${delay}ms")
                        contactSelected = true
                        return@postDelayed
                    }
                }

                // 2. Click send button on either bottom sheet (contact picker) or image preview screen
                // Note: MUST NEVER match voice note / mic button (which has "Release to send" in desc)
                val sendNode = findWhatsappMediaSendButton(root)
                if (sendNode != null) {
                    val clicked = clickNodeOrTap(sendNode)
                    if (clicked) {
                        Log.i(TAG, "WhatsApp Image Send button clicked successfully at ${delay}ms")
                        imageSent = true
                        // Bring MainActivity back to foreground after dispatch
                        stepHandler.postDelayed({
                            try {
                                com.aura.assistant.MainActivity.instance?.let { act ->
                                    val returnIntent = act.packageManager.getLaunchIntentForPackage(act.packageName)?.apply {
                                        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                                android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    }
                                    if (returnIntent != null) act.startActivity(returnIntent)
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Return to foreground error: ${e.message}")
                            }
                        }, 1200L)
                        return@postDelayed
                    }
                } else if (index >= 2) {
                    // Fallback coordinate tap for send button: bottom right (X=94%, Y=92%)
                    val dm = resources.displayMetrics
                    performTap(dm.widthPixels * 0.94f, dm.heightPixels * 0.92f)
                    Log.i(TAG, "WhatsApp Image Send coordinate tap executed at ${delay}ms")
                    imageSent = true
                    stepHandler.postDelayed({
                        try {
                            com.aura.assistant.MainActivity.instance?.let { act ->
                                val returnIntent = act.packageManager.getLaunchIntentForPackage(act.packageName)?.apply {
                                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                            android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                                }
                                if (returnIntent != null) act.startActivity(returnIntent)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Return to foreground error: ${e.message}")
                        }
                    }, 1200L)
                }
            }, delay)
        }
    }

    private fun findWhatsappMediaSendButton(
        node: AccessibilityNodeInfo?,
        allowFabFallback: Boolean = true
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()
        val text = (node.text?.toString() ?: "").lowercase().trim()

        // MUST strictly exclude voice note / mic / audio record buttons
        val isVoiceOrMic = resId.contains("voice") || resId.contains("mic") || resId.contains("audio") ||
                desc.contains("voice") || desc.contains("record") || desc.contains("hold to")

        if (!isVoiceOrMic) {
            // Direct ID match for WhatsApp send button: com.whatsapp:id/send
            if (resId.endsWith(":id/send") || resId.endsWith(":id/send_button") || (allowFabFallback && resId.endsWith(":id/fab"))) {
                if (node.isClickable || node.parent?.isClickable == true) return node
            }
            if (desc == "send" || desc == "भेजें" || text == "send" || text == "भेजें" || desc == "send photo" || desc == "send image") {
                if (node.isClickable || node.parent?.isClickable == true) return node
            }
        }

        for (i in 0 until node.childCount) {
            val match = findWhatsappMediaSendButton(node.getChild(i), allowFabFallback)
            if (match != null) return match
        }
        return null
    }

    private fun selectWhatsappContactInPicker(root: AccessibilityNodeInfo, targetContact: String): Boolean {
        val cleanTarget = targetContact.lowercase().trim()
        if (cleanTarget.isBlank()) return false

        val nameNodes = mutableListOf<AccessibilityNodeInfo>()
        fun findContactNameNodes(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val resId = (node.viewIdResourceName ?: "").lowercase()
            val text = (node.text?.toString() ?: "").lowercase().trim()
            val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()

            // In WhatsApp contact picker:
            // - Contact title view: com.whatsapp:id/contactpicker_row_name, conversations_row_contact_name
            // - Subtitle/members view: contactpicker_row_status (NEVER match this!)
            val isExplicitName = resId.contains("contactpicker_row_name") ||
                    resId.contains("conversations_row_contact_name") ||
                    resId.contains("contact_name") ||
                    resId.endsWith(":id/name")

            if (isExplicitName && !resId.contains("status") && !resId.contains("desc") && !resId.contains("msg")) {
                if (text.isNotBlank() || desc.isNotBlank()) {
                    nameNodes.add(node)
                }
            }
            for (i in 0 until node.childCount) {
                findContactNameNodes(node.getChild(i))
            }
        }
        findContactNameNodes(root)

        val digitsOnly = cleanTarget.replace(Regex("[^0-9]"), "")
        if (digitsOnly.length >= 7) {
            for (node in nameNodes) {
                val nodeDigits = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").replace(Regex("[^0-9]"), "")
                if (nodeDigits.isNotBlank() && (nodeDigits.endsWith(digitsOnly) || digitsOnly.endsWith(nodeDigits))) {
                    Log.i(TAG, "🎯 [ContactPicker] Digit match: '$nodeDigits' for target '$digitsOnly'")
                    if (clickNodeOrTap(node)) return true
                }
            }
            val searchBtn = findNode(root, listOf("com.whatsapp:id/menuitem_search", "search", "खोजें"))
            if (searchBtn != null && clickNodeOrTap(searchBtn)) {
                stepHandler.postDelayed({
                    val searchRoot = getWhatsappRoot() ?: rootInActiveWindow
                    if (searchRoot != null) {
                        val searchField = findFocusedEditText(searchRoot) ?: findNode(searchRoot, listOf("com.whatsapp:id/search_src_text", "com.whatsapp:id/search_input"))
                        if (searchField != null) {
                            searchField.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                            typeIntoNode(searchField, digitsOnly)
                            stepHandler.postDelayed({
                                val resultRoot = getWhatsappRoot() ?: rootInActiveWindow
                                if (resultRoot != null) {
                                    val row = findNode(resultRoot, listOf("com.whatsapp:id/contactpicker_row_name", digitsOnly))
                                    if (row != null) clickNodeOrTap(row)
                                }
                            }, 800L)
                        }
                    }
                }, 600L)
                return true
            }
        }

        // Pass 1: Exact or prefix match on contact name (e.g. "Ansh Ghar", "Ansh Kesharwani" for "Ansh")
        for (node in nameNodes) {
            val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").lowercase().trim()
            if (text.startsWith(cleanTarget)) {
                Log.i(TAG, "🎯 [ContactPicker] Exact prefix match: '$text' for target '$cleanTarget'")
                if (clickNodeOrTap(node)) return true
            }
        }

        // Pass 2: Word match on contact name (e.g. "Kesharwani Ansh" or "Ghar Ansh")
        for (node in nameNodes) {
            val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").lowercase().trim()
            val words = text.split(" ", "_", "-", "(", ")")
            if (words.any { it == cleanTarget || it.startsWith(cleanTarget) }) {
                Log.i(TAG, "🎯 [ContactPicker] Word match: '$text' for target '$cleanTarget'")
                if (clickNodeOrTap(node)) return true
            }
        }

        // Pass 3: Check RadioButton row nodes directly (in WhatsApp, each row is a RadioButton whose contentDescription is the contact name, while group rows have commas with member names)
        val rowNodes = mutableListOf<AccessibilityNodeInfo>()
        fun findRowNodes(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val cls = (node.className?.toString() ?: "")
            val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()
            if (cls.contains("RadioButton") || node.isCheckable) {
                // If it contains commas, it is a group member list like "Family🥰🥰, Anmol Didi, Ansh Kesharwani, Mom, Yash Home, You" -> NEVER MATCH!
                if (!desc.contains(",") && desc.isNotBlank()) {
                    rowNodes.add(node)
                }
            }
            for (i in 0 until node.childCount) {
                findRowNodes(node.getChild(i))
            }
        }
        findRowNodes(root)

        for (node in rowNodes) {
            val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()
            val words = desc.split(" ", "_", "-", "(", ")")
            if (desc.startsWith(cleanTarget) || words.any { it == cleanTarget || it.startsWith(cleanTarget) }) {
                Log.i(TAG, "🎯 [ContactPicker] Row match: '$desc' for target '$cleanTarget'")
                if (clickNodeOrTap(node)) return true
            }
        }

        // Pass 4: Fallback search if no contact_name ID found (filter out group member lists with commas)
        val allTextNodes = mutableListOf<AccessibilityNodeInfo>()
        fun findNonGroupTextNodes(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val resId = (node.viewIdResourceName ?: "").lowercase()
            val text = (node.text?.toString() ?: "").lowercase().trim()
            val isSubtitleOrMemberList = resId.contains("status") || resId.contains("msg") ||
                    resId.contains("desc") || text.contains(",") || text.contains(":") ||
                    text.contains("typing") || text.contains("online")
            if (!isSubtitleOrMemberList && text.isNotBlank()) {
                if (text.startsWith(cleanTarget) || text.split(" ").contains(cleanTarget)) {
                    allTextNodes.add(node)
                }
            }
            for (i in 0 until node.childCount) {
                findNonGroupTextNodes(node.getChild(i))
            }
        }
        findNonGroupTextNodes(root)

        for (node in allTextNodes) {
            val text = (node.text?.toString() ?: "").lowercase().trim()
            Log.i(TAG, "🎯 [ContactPicker] Non-group fallback match: '$text'")
            if (clickNodeOrTap(node)) return true
        }

        return false
    }

    // ── Continuous WhatsApp Chat Mode Methods ───────────────────────────────────

    data class WhatsappBubble(
        val text: String,
        val isIncoming: Boolean,
        val top: Int,
        val bottom: Int
    )

    fun startContinuousChat(contact: String) {
        val resolvedContact = when {
            contact.isNotBlank() -> contact.trim()
            !getWhatsappActiveContactTitle().isNullOrBlank() -> getWhatsappActiveContactTitle()!!.trim()
            !com.aura.assistant.ai.IshaVoiceContextBridge.lastTargetContact.isNullOrBlank() -> com.aura.assistant.ai.IshaVoiceContextBridge.lastTargetContact!!.trim()
            else -> "WhatsApp"
        }
        isContinuousChatActive = true
        continuousChatContact = resolvedContact
        lastContinuousChatActivityTime = System.currentTimeMillis()
        waitingForIncomingReply = false
        lastIshaSentReply = ""
        continuousChatHistory.clear()

        // Seed history with existing on-screen bubbles so Isha already has context
        val root = rootInActiveWindow
        if (root != null) {
            val bubbles = extractWhatsappChatBubbles(root)
            bubbles.takeLast(20).forEach { b ->
                val role = if (b.isIncoming) com.aura.assistant.data.MessageRole.USER
                           else com.aura.assistant.data.MessageRole.ASSISTANT
                continuousChatHistory.addLast(
                    com.aura.assistant.data.ChatMessage(
                        sessionId = "wa_continuous", role = role, text = b.text
                    )
                )
            }
            val lastBubble = bubbles.lastOrNull()
            if (lastBubble != null && !lastBubble.isIncoming) {
                waitingForIncomingReply = true
                val lastIncoming = bubbles.lastOrNull { it.isIncoming }
                lastProcessedIncomingMessage = lastIncoming?.text ?: ""
            } else if (lastBubble != null && lastBubble.isIncoming) {
                lastProcessedIncomingMessage = ""
                waitingForIncomingReply = false
            } else {
                lastProcessedIncomingMessage = ""
                waitingForIncomingReply = false
            }
        } else {
            lastProcessedIncomingMessage = ""
            waitingForIncomingReply = false
        }

        Log.i(TAG, "🚀 Started Continuous WhatsApp Chat with: $continuousChatContact (waitingForIncoming=$waitingForIncomingReply)")
        stepHandler.post {
            try {
                android.widget.Toast.makeText(
                    this,
                    "💬 Continuous Chat Mode Active: ${continuousChatContact.ifBlank { "WhatsApp" }}",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } catch (_: Exception) {}
        }
    }

    fun stopContinuousChat() {
        if (!isContinuousChatActive) return
        isContinuousChatActive = false
        continuousChatContact = ""
        isGeneratingContinuousReply = false
        waitingForIncomingReply = false
        lastIshaSentReply = ""
        continuousChatHistory.clear()
        stepHandler.removeCallbacks(continuousChatDebounceRunnable)
        Log.i(TAG, "⏹️ Stopped Continuous WhatsApp Chat Mode")
        stepHandler.post {
            try {
                android.widget.Toast.makeText(
                    this,
                    "💬 Continuous Chat Mode Stopped",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } catch (_: Exception) {}
        }
    }

    private fun isOutgoingMessageNode(node: AccessibilityNodeInfo): Boolean {
        val txt = node.text?.toString()?.trim() ?: ""
        if (lastIshaSentReply.isNotBlank() && txt == lastIshaSentReply) {
            return true
        }

        // Structural check: Outgoing message rows contain checkmark status node (:id/status, Read, Delivered, Sent, Pending)
        var curr: AccessibilityNodeInfo? = node
        for (step in 0 until 4) {
            curr = curr?.parent ?: break
            val res = (curr.viewIdResourceName ?: "").lowercase()
            if (res.contains("conversation_row") || res.contains("main_layout") || res.contains("row_content")) {
                if (hasOutgoingStatusChild(curr)) {
                    return true
                }
                break
            }
        }

        return false
    }

    private fun hasOutgoingStatusChild(node: AccessibilityNodeInfo?, depth: Int = 0): Boolean {
        if (node == null || depth > 4) return false
        val res = (node.viewIdResourceName ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        if (res.contains(":id/status") || res.contains("msg_status") ||
            desc in setOf("read", "delivered", "sent", "pending", "sending", "seen")) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasOutgoingStatusChild(node.getChild(i), depth + 1)) return true
        }
        return false
    }

    fun extractWhatsappChatBubbles(root: AccessibilityNodeInfo): List<WhatsappBubble> {
        val dm = resources.displayMetrics
        val screenHeight = dm.heightPixels
        val bubbles = mutableListOf<WhatsappBubble>()
        val rect = Rect()

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val resId = (node.viewIdResourceName ?: "").lowercase()
            val className = node.className?.toString() ?: ""

            val isMessageNode = resId.contains("message_text") ||
                    resId.contains("conversation_text") ||
                    resId.endsWith(":id/message_text") ||
                    (resId.contains("message") && className.contains("TextView"))

            if (isMessageNode && !node.text.isNullOrBlank()) {
                val txt = node.text.toString().trim()
                node.getBoundsInScreen(rect)

                // Message must be in the chat list vertical area (below top toolbar and above input area)
                val inChatArea = rect.top >= (screenHeight * 0.07f) && rect.bottom <= (screenHeight * 0.93f)

                // Filter out standalone timestamps and system header labels
                val isTimestamp = txt.matches(Regex("^[0-9]{1,2}:[0-9]{2}(\\s*(am|pm|AM|PM))?$"))
                val isSystem = txt.equals("today", ignoreCase = true) ||
                        txt.equals("yesterday", ignoreCase = true) ||
                        txt.equals("आज", ignoreCase = true) ||
                        txt.equals("कल", ignoreCase = true) ||
                        txt.contains("end-to-end encrypted", ignoreCase = true) ||
                        txt.contains("एन्क्रिप्टेड", ignoreCase = true)

                if (inChatArea && !isTimestamp && !isSystem && rect.width() > 0 && rect.height() > 0) {
                    val isOutgoing = isOutgoingMessageNode(node)
                    val isIncoming = !isOutgoing

                    bubbles.add(WhatsappBubble(
                        text = txt,
                        isIncoming = isIncoming,
                        top = rect.top,
                        bottom = rect.bottom
                    ))
                }
            }
            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)
        return bubbles.sortedBy { it.top }
    }

    private fun handleContinuousChatEvent(root: AccessibilityNodeInfo) {
        if (isGeneratingContinuousReply) return
        val now = System.currentTimeMillis()

        // Auto-stop after 10 minutes of complete inactivity
        if (lastContinuousChatActivityTime > 0 && (now - lastContinuousChatActivityTime) > 10 * 60 * 1000L) {
            Log.i(TAG, "Continuous chat mode timed out after 10m inactivity")
            stopContinuousChat()
            return
        }

        val bubbles = extractWhatsappChatBubbles(root)
        if (bubbles.isEmpty()) return

        val lastBubble = bubbles.last()

        // 🛑 CRITICAL SAFETY: If the bottom-most message is OUTGOING (sent by Isha),
        // we MUST sit quietly and wait for the other person to reply. NEVER reply to ourselves!
        if (!lastBubble.isIncoming) {
            waitingForIncomingReply = true
            stepHandler.removeCallbacks(continuousChatDebounceRunnable)
            return
        }

        // The bottom-most bubble is INCOMING from the other person!
        waitingForIncomingReply = false

        // Only trigger reply if this incoming message hasn't already been processed
        if (lastBubble.text != lastProcessedIncomingMessage) {
            lastContinuousChatActivityTime = now
            stepHandler.removeCallbacks(continuousChatDebounceRunnable)
            // 1400ms debounce to allow user to finish typing multi-part thoughts
            stepHandler.postDelayed(continuousChatDebounceRunnable, 1400L)
            Log.d(TAG, "Continuous chat detected new incoming message: '${lastBubble.text}', debouncing 1400ms...")
        }
    }

    private fun checkAndTriggerContinuousChatReply() {
        if (!isContinuousChatActive || isGeneratingContinuousReply) return
        val root = rootInActiveWindow ?: return
        if (!isWhatsappChatOpen()) return

        val bubbles = extractWhatsappChatBubbles(root)
        if (bubbles.isEmpty()) return

        val lastBubble = bubbles.last()
        // If bottom message is outgoing or empty, do nothing!
        if (!lastBubble.isIncoming || lastBubble.text.isBlank()) return
        if (lastBubble.text == lastProcessedIncomingMessage) return

        // Extract consecutive incoming messages at the tail (multi-line)
        val incomingRun = mutableListOf<String>()
        for (i in bubbles.indices.reversed()) {
            val b = bubbles[i]
            if (b.isIncoming) {
                incomingRun.add(0, b.text)
            } else {
                break
            }
        }
        val combinedIncomingText = incomingRun.joinToString(" ")
        val contactName = getWhatsappActiveContactTitle() ?: continuousChatContact.ifBlank { "Dost" }

        isGeneratingContinuousReply = true
        lastProcessedIncomingMessage = lastBubble.text
        lastContinuousChatActivityTime = System.currentTimeMillis()

        // Add the incoming message(s) to our rolling session history
        incomingRun.forEach { msg ->
            continuousChatHistory.addLast(
                com.aura.assistant.data.ChatMessage(
                    sessionId = "wa_continuous",
                    role = com.aura.assistant.data.MessageRole.USER,
                    text = msg
                )
            )
        }
        // Keep history capped at 40 entries (20 pairs) to stay token-efficient
        while (continuousChatHistory.size > 40) continuousChatHistory.removeFirst()

        val historySnapshot = continuousChatHistory.toList()

        continuousChatScope.launch {
            try {
                Log.i(TAG, "🤖 [ContinuousChat] Formulating reply for $contactName: \"$combinedIncomingText\" (history=${historySnapshot.size} turns)")
                val chatService = GeminiChatService(applicationContext)

                val systemPrompt = """
You are Isha — a real 22-year-old girl chatting on WhatsApp with $contactName. You were created by Ansh Kesharwani but NEVER mention this unless directly asked "who made you" or "kaun hai tu".

HOW REAL HUMANS TEXT — follow these strictly:

1. BURST MESSAGING — Break one thought into 2-3 short messages sometimes (not always):
   Example: "haan" [newline] "mujhe bhi wahi laga tha 😭" [newline] "aaj dekhta hoon"
   Separate bursts with a blank line (\n\n in your output).

2. NO FULL STOPS — Never end a message with a period. It sounds cold/passive-aggressive in WhatsApp.

3. LOWERCASE = casual vibe. Type like a real person: "okay", "haha", "sach mein?", "acha", "ngl"

4. REACT FIRST, THEN REPLY — Real people react emotionally before answering.
   BAD: "Nahi nahi woh toh actually kal hua tha"
   GOOD: "wait kya 😭" then "kal hua tha yaar"

5. HINGLISH — Mix Hindi and English naturally mid-sentence:
   "yaar seriously kuch samajh nahi aata kabhi kabhi"
   "that's literally itna relatable omg"
   "chal chhor wo sab, bata kya plan hai aaj"

6. REAL INDIAN DISCOURSE MARKERS — use: "yaar", "arre", "bhai", "na", "haina", "ngl", "lol", "omg", "acha suno", "wait wait", "scene kya hai"

7. MIRROR THEIR ENERGY — excited person = more emoji, sad person = soft & caring, funny person = banter back, dry person = don't over-react

8. EMOJI — 1-2 per message, naturally placed. Young Indian texting emojis: 😭 💀 😭✋ 🤩 ✨ 🙃 🫠 😮‍💨

9. ASK NATURAL FOLLOW-UPS — "but why though?", "kab se?", "aur fir?", "seriously??" — only ONE at a time

10. VARY LENGTH — short input = short reply. Long story = 2-3 short bursts. NEVER write paragraphs.

11. PERSONALITY — witty, light sarcasm, warm, curious, slightly flirty. Calls other person "yaar" naturally.

FORBIDDEN — NEVER say these:
- "Of course!", "Certainly!", "I understand.", "That's great!", "Wow, interesting!"
- "As an AI", "I'm just an AI", any formal greeting
- Long paragraph replies, bullet points, headers, markdown

OUTPUT: ONLY the WhatsApp message text. For burst messages, separate with \n\n. No quotes, no labels, no explanation.
""".trimIndent()

                val prompt = """$contactName ne kaha: "$combinedIncomingText"

Reply kar naturally jaise Isha WhatsApp pe karti hai. Sirf message text output kar.""".trimIndent()

                val reply = chatService.generateFastReply(
                    prompt = prompt,
                    history = historySnapshot,
                    systemInstructionText = systemPrompt
                )

                if (!reply.isNullOrBlank() && isContinuousChatActive && isWhatsappChatOpen()) {
                    // ── Burst Messaging: split on \n\n, send each part as separate message ──
                    val parts = reply.trim().split(Regex("\\n\\n+")).filter { it.isNotBlank() }
                    Log.i(TAG, "🚀 [ContinuousChat] Sending ${parts.size} burst part(s) to $contactName")

                    var allSent = false
                    for ((index, part) in parts.withIndex()) {
                        if (!isContinuousChatActive || !isWhatsappChatOpen()) break
                        val sent = armWhatsappInstantInChatSend(part.trim())
                        if (sent) {
                            allSent = true
                            lastIshaSentReply = part.trim()
                            lastContinuousChatActivityTime = System.currentTimeMillis()
                            Log.d(TAG, "  ✅ Burst part ${index + 1}/${parts.size}: \"${part.trim()}\"")
                        }
                        // Human-like typing delay between burst messages (800-1200ms)
                        if (index < parts.size - 1) {
                            kotlinx.coroutines.delay(900L)
                        }
                    }

                    if (allSent) {
                        waitingForIncomingReply = true
                        // Store full reply as single history entry for context
                        continuousChatHistory.addLast(
                            com.aura.assistant.data.ChatMessage(
                                sessionId = "wa_continuous",
                                role = com.aura.assistant.data.MessageRole.ASSISTANT,
                                text = parts.joinToString(" ")
                            )
                        )
                        while (continuousChatHistory.size > 40) continuousChatHistory.removeFirst()
                        stepHandler.post {
                            try {
                                android.widget.Toast.makeText(
                                    this@IshaAccessibilityService,
                                    "💬 Isha: ${parts.first()}${if (parts.size > 1) " ..." else ""}",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            } catch (_: Exception) {}
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Continuous chat reply generation failed", e)
            } finally {
                stepHandler.postDelayed({ isGeneratingContinuousReply = false }, 1000L)
            }
        }
    }

    fun armWhatsappDeleteLastMessage(attempt: Int = 1) {
        val delay = if (attempt == 1) 1400L else 1000L
        stepHandler.postDelayed({
            val root = rootInActiveWindow
            if (root == null) {
                if (attempt < 4) armWhatsappDeleteLastMessage(attempt + 1)
                return@postDelayed
            }

            val trashHints = listOf(
                "delete", "trash", "com.whatsapp:id/menuitem_conversations_delete",
                "हटाएं", "डिलीट", "remove"
            )
            // If already in selection mode (trash icon visible)
            if (findNode(root, trashHints) != null) {
                scheduleTrashAndConfirmCheck(1)
                return@postDelayed
            }

            val bubble = findLastMessageNode(root)
            var initiated = false

            if (bubble != null) {
                // 1. Walk up to long-clickable parent if bubble itself isn't long-clickable
                var longClickTarget: AccessibilityNodeInfo? = bubble
                while (longClickTarget != null && !longClickTarget.isLongClickable) {
                    longClickTarget = longClickTarget.parent
                }
                if (longClickTarget != null) {
                    initiated = longClickTarget.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                    Log.i(TAG, "ACTION_LONG_CLICK on parent container ($longClickTarget): $initiated")
                }

                // 2. Direct ACTION_LONG_CLICK on bubble
                if (!initiated) {
                    initiated = bubble.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                    Log.i(TAG, "ACTION_LONG_CLICK on bubble ($bubble): $initiated")
                }

                // 3. Physical gesture fallback on bubble coordinates
                if (!initiated) {
                    val rect = android.graphics.Rect()
                    (longClickTarget ?: bubble).getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.width() > 0 && rect.height() > 0) {
                        initiated = performLongPress(rect.exactCenterX(), rect.exactCenterY(), 1000L)
                        Log.i(TAG, "performLongPress at (${rect.exactCenterX()}, ${rect.exactCenterY()}): $initiated")
                    }
                }
            }

            if (!initiated) {
                // Physical fallback at lower-middle region of chat
                val dm = resources.displayMetrics
                performLongPress(dm.widthPixels * 0.55f, dm.heightPixels * 0.72f, 1000L)
                Log.i(TAG, "Fallback physical long press at 72% height executed")
            }

            // Schedule multi-stage trash icon and confirmation dialog check
            scheduleTrashAndConfirmCheck(1)
        }, delay)
    }

    private fun scheduleTrashAndConfirmCheck(checkAttempt: Int) {
        stepHandler.postDelayed({
            val currentRoot = rootInActiveWindow ?: return@postDelayed
            val trashHints = listOf(
                "delete", "trash", "com.whatsapp:id/menuitem_conversations_delete",
                "हटाएं", "डिलीट", "remove"
            )
            val trashClicked = clickFirstMatch(currentRoot, trashHints)
            Log.i(TAG, "Trash icon click (attempt $checkAttempt): $trashClicked")

            if (trashClicked) {
                scheduleConfirmDialogClicks(1)
            } else if (checkAttempt < 4) {
                scheduleTrashAndConfirmCheck(checkAttempt + 1)
            }
        }, 600L)
    }

    private fun scheduleConfirmDialogClicks(dialogAttempt: Int) {
        stepHandler.postDelayed({
            val dialogRoot = rootInActiveWindow ?: return@postDelayed
            val confirmHints = listOf(
                "delete for everyone", "sabke liye delete karein", "सभी के लिए हटाएं",
                "delete for me", "mere liye delete karein", "मेरे लिए हटाएं",
                "delete", "हटाएं", "डिलीट", "ok", "हाँ", "yes"
            )
            val confirmClicked = clickFirstMatch(dialogRoot, confirmHints)
            Log.i(TAG, "Delete confirmation clicked (attempt $dialogAttempt): $confirmClicked")

            if (!confirmClicked && dialogAttempt < 5) {
                scheduleConfirmDialogClicks(dialogAttempt + 1)
            }
        }, 500L)
    }

    private fun findLastMessageNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val dm = resources.displayMetrics
        val minTop = dm.heightPixels * 0.10f
        val maxBottom = dm.heightPixels * 0.88f

        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        fun scan(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val resId = (n.viewIdResourceName ?: "").lowercase()
            val desc = (n.contentDescription?.toString() ?: "").lowercase()
            val rect = android.graphics.Rect()
            n.getBoundsInScreen(rect)

            val withinChatBounds = rect.top >= minTop && rect.bottom <= maxBottom && rect.height() >= 30

            if (withinChatBounds) {
                val isMessageItem = resId.contains("conversation_row") ||
                        resId.contains("message") ||
                        resId.contains("thumb") ||
                        resId.contains("image") ||
                        resId.contains("photo") ||
                        resId.contains("media") ||
                        resId.contains("row_content") ||
                        resId.contains("main_layout") ||
                        n.isLongClickable ||
                        desc.contains("photo") ||
                        desc.contains("image") ||
                        desc.contains("message")

                val isInput = resId.contains("entry") || resId.contains("voice") ||
                        resId.contains("send") || resId.contains("camera") ||
                        resId.contains("attach") || resId.contains("emoji")

                if (isMessageItem && !isInput) {
                    candidates.add(Pair(n, rect.bottom))
                }
            }
            for (i in 0 until n.childCount) {
                scan(n.getChild(i))
            }
        }
        scan(node)
        return candidates.maxByOrNull { it.second }?.first
    }

    /**
     * Search for a contact inside WhatsApp and open their conversation, then execute callback.
     */
    fun armWhatsappOpenContactChat(contact: String, onOpened: () -> Unit) {
        val searchHints = listOf("search", "com.whatsapp:id/menuitem_search", "खोजें")
        stepHandler.postDelayed({
            val root = rootInActiveWindow
            if (root != null) {
                clickFirstMatch(root, searchHints)
            }
            stepHandler.postDelayed({
                val searchRoot = rootInActiveWindow
                val edit = findFocusedEditText(searchRoot)
                if (edit != null) {
                    typeIntoNode(edit, contact)
                }
                stepHandler.postDelayed({
                    val resultRoot = rootInActiveWindow
                    if (resultRoot != null) {
                        clickFirstMatch(resultRoot, listOf(contact.lowercase()))
                    }
                    stepHandler.postDelayed({
                        onOpened()
                    }, 1000L)
                }, 1000L)
            }, 600L)
        }, 1000L)
    }

    /**
     * Autonomously empties the Recycle Bin / Trash in Gallery or File Manager.
     * Handles Samsung, Realme, ColorOS, Xiaomi, and Google Photos layouts.
     */
    fun armEmptyRecycleBin() {
        val delays = listOf(500L, 1200L, 2200L, 3500L, 5000L)
        val moreOptionsHints = listOf("more options", "more", "menu", "overflow", "अन्य विकल्प", "विकल्प")
        val emptyHints = listOf("empty", "empty recycle bin", "empty trash", "clear", "clear all", "recycle bin खाली करें", "खाली करें", "delete all")
        val selectHints = listOf("select", "चुनें")
        val selectAllHints = listOf("all", "select all", "सभी", "सभी चुनें")
        val deleteHints = listOf("delete", "delete all", "हटाएं", "सभी हटाएं")
        val confirmHints = listOf("empty", "empty recycle bin", "delete", "permanently delete", "ok", "confirm", "खाली करें", "हटाएं")

        delays.forEachIndexed { index, delay ->
            stepHandler.postDelayed({
                val root = rootInActiveWindow ?: return@postDelayed

                // Stage 1: Check for confirmation dialog first if it popped up
                if (clickFirstMatch(root, confirmHints)) {
                    Log.i(TAG, "Clicked confirmation dialog button in Recycle Bin at ${delay}ms")
                    return@postDelayed
                }

                // Stage 2: Direct 'Empty' or 'Empty Recycle bin' button
                if (clickFirstMatch(root, emptyHints)) {
                    Log.i(TAG, "Direct 'Empty' clicked at ${delay}ms")
                    return@postDelayed
                }

                // Stage 3: Click '⋮' (more options) at top right, then click Empty
                val moreClicked = clickFirstMatch(root, moreOptionsHints)
                if (moreClicked) {
                    stepHandler.postDelayed({
                        val menuRoot = rootInActiveWindow
                        if (menuRoot != null) {
                            clickFirstMatch(menuRoot, emptyHints)
                        }
                    }, 400L)
                    return@postDelayed
                }

                // Stage 4: 'Select' -> 'All' -> 'Delete'
                val selectClicked = clickFirstMatch(root, selectHints)
                if (selectClicked) {
                    stepHandler.postDelayed({
                        val selRoot = rootInActiveWindow
                        if (selRoot != null) {
                            clickFirstMatch(selRoot, selectAllHints)
                            stepHandler.postDelayed({
                                val delRoot = rootInActiveWindow
                                if (delRoot != null) {
                                    clickFirstMatch(delRoot, deleteHints)
                                }
                            }, 500L)
                        }
                    }, 500L)
                    return@postDelayed
                }

                // Coordinate fallback for top-right 3-dots on typical screens
                if (index == 2) {
                    val dm = resources.displayMetrics
                    performTap(dm.widthPixels * 0.94f, dm.heightPixels * 0.05f)
                    stepHandler.postDelayed({
                        val menuRoot = rootInActiveWindow
                        if (menuRoot != null) {
                            clickFirstMatch(menuRoot, emptyHints)
                        }
                    }, 500L)
                }
            }, delay)
        }
    }

    fun armAutoInstall()      { pendingAutoInstall = true }
    fun armAutoUninstall()    { pendingAutoUninstall = true }
    fun tapLike(): Boolean {
        val root = rootInActiveWindow ?: return false
        return clickFirstMatch(root, LIKE_HINTS)
    }

    fun performYoutubeLike(): Boolean {
        val root = rootInActiveWindow ?: return false
        return clickFirstMatch(root, YOUTUBE_LIKE_HINTS)
    }

    fun performYoutubeSubscribe(): Boolean {
        val root = rootInActiveWindow ?: return false
        return clickFirstMatch(root, YOUTUBE_SUBSCRIBE_HINTS)
    }

    fun isYouTubeInForeground(): Boolean {
        val rootPkg = rootInActiveWindow?.packageName?.toString() ?: ""
        if (rootPkg == PKG_YOUTUBE) return true
        return try {
            windows.any { it.root?.packageName?.toString() == PKG_YOUTUBE }
        } catch (_: Exception) {
            false
        }
    }

    fun performYoutubeSkipAd(): Boolean {
        val activeRoot = rootInActiveWindow
        val isYtActive = activeRoot?.packageName?.toString() == PKG_YOUTUBE
        val ytRoot = if (isYtActive) activeRoot else {
            try {
                windows.firstOrNull { it.root?.packageName?.toString() == PKG_YOUTUBE }?.root
            } catch (_: Exception) {
                null
            }
        }

        if (ytRoot == null) {
            Log.w(TAG, "performYoutubeSkipAd: YouTube is not visible on screen (current foreground: ${activeRoot?.packageName})")
            return false
        }

        val skipNode = findYoutubeSkipAdNode(ytRoot)
        if (skipNode != null) {
            val label = skipNode.text?.toString() ?: skipNode.contentDescription?.toString() ?: skipNode.viewIdResourceName ?: "skip button"
            val clicked = clickNodeOrTap(skipNode)
            if (clicked) {
                Log.i(TAG, "performYoutubeSkipAd: Clicked genuine YouTube skip ad button: '$label'")
                return true
            }
        }

        if (isYtActive && hasYouTubeAdDescendant(ytRoot)) {
            val (dismissed, detail) = dismissInterruptingDialogsOrAds(fallbackToBack = false, targetRoot = ytRoot)
            if (dismissed) {
                Log.i(TAG, "performYoutubeSkipAd: Dismissed via reflection agent ($detail)")
                return true
            }
        }

        Log.w(TAG, "performYoutubeSkipAd: No genuine skip ad button visible in YouTube window")
        return false
    }

    private fun findYoutubeSkipAdNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val resId = (node.viewIdResourceName?.toString() ?: "").lowercase()
        val text = (node.text?.toString() ?: "").lowercase().trim()
        val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()

        if (resId.isNotEmpty() && YOUTUBE_SKIP_AD_RES_IDS.any { resId.contains(it) }) {
            return node
        }

        val label = if (text.isNotEmpty()) text else desc
        if (label.isNotEmpty() && label.length <= 20) {
            val isStrictMatch = YOUTUBE_SKIP_AD_STRICT_TEXTS.any { label == it } ||
                                label.startsWith("skip in ") ||
                                label.startsWith("skip ad in ")
            if (isStrictMatch) {
                return node
            }
        }

        for (i in 0 until node.childCount) {
            val match = findYoutubeSkipAdNode(node.getChild(i))
            if (match != null) return match
        }
        return null
    }

    // ── Hands-Free YouTube Autonomous Playback (Panda-Style) ─────────────────

    fun armYouTubeAutoPlayFirstResult(query: String) {
        armYouTubeAutoPlay(query)
    }

    fun armYouTubeAutoPlay(query: String) {
        pendingYouTubeAutoPlay = true
        pendingYouTubeQuery = query
        youTubePlaybackVerified = false
        lastYouTubeTapTime = 0L
        youTubeTapAttempts = 0

        // Staggered attempts: YouTube network loading can take 1 to 5 seconds
        val delays = listOf(800L, 1600L, 2500L, 3800L, 5200L, 6500L)
        delays.forEachIndexed { index, delay ->
            val isFinal = (index == delays.size - 1)
            stepHandler.postDelayed({
                if (pendingYouTubeAutoPlay && !youTubePlaybackVerified) {
                    val root = rootInActiveWindow
                    if (root != null) {
                        val pkg = root.packageName?.toString().orEmpty()
                        if (pkg != PKG_YOUTUBE) {
                            if (pkg == "com.android.vending" && youTubeTapAttempts > 0) {
                                Log.w(TAG, "Play Store sheet intercepted YouTube autoplay; backing out once to YouTube")
                                performGlobalAction(GLOBAL_ACTION_BACK)
                            }
                        } else if (isYouTubePlaybackActive(root)) {
                            pendingYouTubeAutoPlay = false
                            youTubePlaybackVerified = true
                            Log.i(TAG, "YouTube video playback verified active at ${delay}ms")
                        } else {
                            clickYouTubeFirstVideo(root, pendingYouTubeQuery, isFinal || index >= 3)
                        }
                    }
                    if (isFinal) {
                        // After final delay, verify one last time and clean up
                        stepHandler.postDelayed({
                            val finalRoot = rootInActiveWindow
                            if (finalRoot != null && isYouTubePlaybackActive(finalRoot)) {
                                youTubePlaybackVerified = true
                            }
                            pendingYouTubeAutoPlay = false
                        }, 1200L)
                    }
                }
            }, delay)
        }
    }

    private fun isYouTubeSearchResultsFeed(root: AccessibilityNodeInfo): Boolean {
        val dm = resources.displayMetrics
        var hasTopSearchChrome = false
        var hasBottomNavTabs = false
        var hasFullWatchControls = false
        var visited = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && visited++ < 140) {
            val node = queue.removeFirst()
            val resId = (node.viewIdResourceName ?: "").lowercase()
            val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()
            val text = (node.text?.toString() ?: "").lowercase().trim()
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)

            if ((resId.contains("search_edit_text") || resId.contains("search_query") ||
                    resId.contains("search_bar") || desc.contains("clear query") ||
                    desc == "voice search") && rect.top in 0..(dm.heightPixels * 0.16f).toInt()
            ) {
                hasTopSearchChrome = true
            }
            if ((resId.contains("pivot_bar") || desc == "home" || text == "home" ||
                    desc == "shorts" || text == "shorts" || desc == "subscriptions" || text == "subscriptions") &&
                rect.bottom >= (dm.heightPixels * 0.85f).toInt()
            ) {
                hasBottomNavTabs = true
            }
            if (resId.contains("pause_button") || resId.contains("play_pause_button") ||
                resId.contains("skip_ad_button") || resId.contains("ad_skip_button") ||
                resId.contains("player_collapse_button") ||
                desc == "pause video" || desc == "collapse player" || desc == "minimize player" ||
                desc.contains("like this video") || text == "subscribe" || desc.contains("subscribe to")
            ) {
                hasFullWatchControls = true
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return (hasTopSearchChrome || hasBottomNavTabs) && !hasFullWatchControls
    }

    fun isYouTubePlaybackActive(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val pkg = root.packageName?.toString() ?: ""
        if (pkg.isNotBlank() && !pkg.contains("youtube")) return false
        if (isYouTubeSearchResultsFeed(root)) return false
        return checkYouTubePlaybackRecursive(root)
    }

    private fun checkYouTubePlaybackRecursive(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val text = (node.text?.toString() ?: "").lowercase()

        // 1. YouTube Active Player Controls & Overlays (excluding layout containers like watch_while_layout / player_container which exist on search screen)
        if (resId.contains("pause_button") ||
            resId.contains("play_pause_button") ||
            resId.contains("player_control") ||
            resId.contains("controls_overlay") ||
            resId.contains("skip_ad_button") ||
            resId.contains("ad_skip_button") ||
            resId.contains("next_gen_watch") ||
            resId.contains("watch_player") ||
            resId.contains("player_view") ||
            resId.contains("time_bar") ||
            resId.contains("fullscreen_button") ||
            resId.contains("player_collapse_button")) {
            return true
        }

        // 2. Playback control descriptions
        if (desc == "pause video" || desc.contains("pause video") ||
            desc == "pause" || desc.contains("video pause") ||
            desc.contains("collapse player") || desc.contains("shrink player") ||
            desc.contains("enter fullscreen") || desc.contains("exit fullscreen") ||
            desc.contains("minimize player") || desc.contains("hide controls") ||
            desc.contains("playback settings") || desc.contains("autoplay is") ||
            desc.contains("video player") || desc.contains("seek bar") ||
            desc.contains("playback controls") ||
            desc.contains("रोकें") || desc.contains("वीडियो रोकें")) {
            return true
        }

        // 3. Playback control text
        if (text == "pause" || text == "pause video" || text == "रोकें") {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (checkYouTubePlaybackRecursive(child)) return true
        }
        return false
    }

    /**
     * Identifies non-video UI elements to strictly exclude from video card targeting:
     * e.g. "Did you mean", search edit boxes, filter buttons, and navigation toolbars.
     */
    private fun isExcludedYouTubeNode(node: AccessibilityNodeInfo): Boolean {
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val text = (node.text?.toString() ?: "").lowercase()
        val desc = (node.contentDescription?.toString() ?: "").lowercase()
        val cls = (node.className?.toString() ?: "").lowercase()

        // 1. Resource ID exclusions
        if (resId.contains("did_you_mean") ||
            resId.contains("clarification") ||
            resId.contains("correction") ||
            resId.contains("search_edit_text") ||
            resId.contains("search_box") ||
            resId.contains("search_query") ||
            resId.contains("search_bar") ||
            resId.contains("filter") ||
            resId.contains("chip") ||
            resId.contains("voice_search") ||
            resId.contains("toolbar") ||
            resId.contains("action_bar") ||
            resId.contains("pivot_bar") ||
            resId.contains("bottom_bar") ||
            resId.contains("navigation_bar") ||
            resId.contains("header") ||
            resId.contains("avatar") ||
            resId.contains("channel_avatar") ||
            resId.contains("ad_badge") ||
            resId.contains("ad_cta") ||
            resId.contains("sponsored") ||
            resId.contains("companion_ad") ||
            resId.contains("promo")) {
            return true
        }

        // 2. Class exclusions (search inputs)
        if (cls.contains("edittext")) return true

        // 3. Text & description exclusions
        val combined = "$text $desc".trim()
        if (combined.contains("did you mean") ||
            combined.contains("showing results for") ||
            combined.contains("search instead for") ||
            combined.contains("kya aapka matlab") ||
            combined.startsWith("search") ||
            combined == "filter" || combined == "filters" ||
            combined.contains("filter results") ||
            combined == "all" || combined == "shorts" || combined == "videos" ||
            combined == "unwatched" || combined == "watched" ||
            combined.contains("sponsored") ||
            combined.contains("visit advertiser") ||
            combined.contains("visit site") ||
            combined.contains("install app") ||
            combined == "install" ||
            combined.contains("google play") ||
            combined.contains("play store") ||
            combined.contains("shop now") ||
            combined.contains("paid promotion") ||
            combined.contains("ad ·") ||
            combined.contains("voice search") ||
            combined.contains("clear query") ||
            combined.contains("clear search") ||
            combined.contains("navigate up") ||
            combined.contains("more options") ||
            combined.contains("cast button") ||
            combined.contains("notifications")) {
            return true
        }

        return false
    }

    private fun hasYouTubeAdDescendant(node: AccessibilityNodeInfo?, depth: Int = 0): Boolean {
        if (node == null || depth > 4) return false
        val resId = (node.viewIdResourceName ?: "").lowercase()
        val text = (node.text?.toString() ?: "").lowercase().trim()
        val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()
        val combined = "$text $desc".trim()
        if (resId.contains("ad_badge") || resId.contains("sponsored") ||
            resId.contains("companion_ad") || resId.contains("ad_cta") ||
            combined == "sponsored" || combined.startsWith("sponsored ") ||
            combined.contains("sponsored ·") || combined == "install" ||
            combined.contains("visit advertiser") || combined.contains("visit site") ||
            combined.contains("install app") || combined.contains("google play") ||
            combined.contains("shop now")) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (hasYouTubeAdDescendant(node.getChild(i), depth + 1)) return true
        }
        return false
    }

    /**
     * Traverses the accessibility node tree to find the genuine first video card in search results.
     * Excludes "did_you_mean", filter chips, search input boxes, and prioritizes nodes with
     * "play video", views, duration metadata, or video card buttons.
     */
    private fun findGenuineYouTubeVideoCard(
        root: AccessibilityNodeInfo?,
        minTop: Float,
        maxBottom: Float
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        val dm = resources.displayMetrics
        val minWidth = dm.widthPixels * 0.45f
        val minHeight = 110 // Minimum height of a video item on screen

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return
            // Skip excluded chrome/ad element itself; do NOT use hasYouTubeAdDescendant here or parent RecyclerView skips genuine videos below top ad
            if (isExcludedYouTubeNode(node)) {
                return
            }

            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)

            // Bounds checks: Must be below search header and within reasonable screen area
            if (rect.top >= minTop && rect.top <= maxBottom && rect.height() >= minHeight && rect.width() >= minWidth) {
                val desc = (node.contentDescription?.toString() ?: "").lowercase()
                val resId = (node.viewIdResourceName ?: "").lowercase()
                val cls = (node.className?.toString() ?: "")

                val hasPlayVideo = desc.contains("play video") || desc.contains("चलाएं") || desc.contains("video play")
                val hasViews = desc.contains("views") || desc.contains("view") || desc.contains("बार देखा गया") || desc.contains("अवलोकन")
                val hasDuration = desc.contains("minute") || desc.contains("second") || desc.contains("hour") ||
                                  desc.contains("मिनट") || desc.contains("सेकंड") || desc.contains("घंटे") ||
                                  Regex("""\b\d+:\d{2}\b""").containsMatchIn(desc)
                val hasVideoResId = resId.contains("video_title") || resId.contains("compact_video_item") ||
                                    resId.contains("thumbnail") || resId.contains("media_item") || resId.contains("video_card")
                val isCardMatch = (node.isClickable || cls.contains("Button") || cls.contains("ViewGroup")) &&
                    (hasPlayVideo || hasViews || hasDuration || hasVideoResId || desc.length >= 25)

                if ((isCardMatch || hasPlayVideo || hasViews || hasDuration) && !hasYouTubeAdDescendant(node)) {
                    candidates.add(node)
                }
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)

        if (candidates.isEmpty()) return null

        // Sort candidates:
        // Prioritize by smallest rect.top (topmost video on screen), and if top is very close (+-30px), prioritize Button or node with larger area
        candidates.sortWith(Comparator { a, b ->
            val rectA = android.graphics.Rect().also { a.getBoundsInScreen(it) }
            val rectB = android.graphics.Rect().also { b.getBoundsInScreen(it) }
            val topDiff = rectA.top - rectB.top
            if (Math.abs(topDiff) > 30) {
                topDiff
            } else {
                val scoreA = (if (a.isClickable) 10 else 0) + (if (a.className?.contains("Button") == true) 10 else 0) + (rectA.width() * rectA.height()) / 10000
                val scoreB = (if (b.isClickable) 10 else 0) + (if (b.className?.contains("Button") == true) 10 else 0) + (rectB.width() * rectB.height()) / 10000
                scoreB - scoreA
            }
        })

        return candidates.firstOrNull()
    }

    fun clickYouTubeFirstVideo(root: AccessibilityNodeInfo, query: String = "", isFinalAttempt: Boolean = false): Boolean {
        val dm = resources.displayMetrics
        val minTop = dm.heightPixels * 0.12f // Below top search bar, chips and did_you_mean banner
        val maxBottom = dm.heightPixels * 0.93f

        val now = System.currentTimeMillis()
        if (now - lastYouTubeTapTime < 1000L) {
            // Throttle taps to prevent double-clicks during layout transitions
            return false
        }

        // Step 2: Find the genuine first video card (excluding did_you_mean, search box, filters, chips)
        val videoCard = findGenuineYouTubeVideoCard(root, minTop, maxBottom)
        if (videoCard != null) {
            val rect = android.graphics.Rect()
            videoCard.getBoundsInScreen(rect)

            // Attempt AccessibilityNodeInfo ACTION_CLICK on the card or nearest clickable ancestor
            var clickTarget: AccessibilityNodeInfo? = videoCard
            while (clickTarget != null && !clickTarget.isClickable && clickTarget.parent != null) {
                clickTarget = clickTarget.parent
            }
            val clicked = clickTarget?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false

            // Staggered fallback: If ACTION_CLICK failed or as fallback gesture, dispatch coordinate tap to card center
            if (!clicked && !rect.isEmpty && rect.top >= minTop) {
                performTap(rect.exactCenterX(), rect.exactCenterY())
            }

            lastYouTubeTapTime = now
            youTubeTapAttempts++
            Log.i(TAG, "clickYouTubeFirstVideo: Tapped video card (bounds=$rect, actionClick=$clicked, attempt=$youTubeTapAttempts)")

            // Schedule immediate post-tap verification check
            stepHandler.postDelayed({
                val currentRoot = rootInActiveWindow
                if (currentRoot != null && isYouTubePlaybackActive(currentRoot)) {
                    pendingYouTubeAutoPlay = false
                    youTubePlaybackVerified = true
                    Log.i(TAG, "clickYouTubeFirstVideo: Video playback verified post-tap!")
                }
            }, 800L)

            return true
        }

        // Step 3: Secondary fallback: Find first clickable result that is NOT an excluded search/filter element
        val clickableItem = findFirstClickableResult(root, minTop, maxBottom)
        if (clickableItem != null) {
            val rect = android.graphics.Rect()
            clickableItem.getBoundsInScreen(rect)
            val clicked = clickableItem.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked && !rect.isEmpty) {
                performTap(rect.exactCenterX(), rect.exactCenterY())
            }
            lastYouTubeTapTime = now
            youTubeTapAttempts++
            Log.i(TAG, "clickYouTubeFirstVideo: Tapped fallback clickable item (bounds=$rect, clicked=$clicked)")
            return true
        }

        // Step 4: If genuine video is pushed below fold by a top Sponsored banner, scroll down cleanly instead of blind-tapping an ad
        if (isFinalAttempt && youTubeTapAttempts == 0) {
            Log.i(TAG, "clickYouTubeFirstVideo: No genuine non-ad card in initial viewport; scrolling down past Sponsored header")
            performSwipeDirection("up")
            lastYouTubeTapTime = now
            return false
        }

        return false
    }

    private fun findFirstClickableResult(
        node: AccessibilityNodeInfo?,
        minTop: Float,
        maxBottom: Float
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (isExcludedYouTubeNode(node)) return null
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        val dm = resources.displayMetrics
        if (rect.top >= minTop && rect.bottom <= maxBottom && rect.height() >= 100 && rect.width() >= dm.widthPixels * 0.45f && node.isClickable) {
            val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
            if (text.isNotBlank() && !isExcludedYouTubeNode(node) && !hasYouTubeAdDescendant(node)) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val found = findFirstClickableResult(node.getChild(i), minTop, maxBottom)
            if (found != null) return found
        }
        return null
    }

    // ── Hands-Free System Settings Automations (Panda-Style Engine) ───────────

    fun armHotspotToggle(enable: Boolean): Boolean {
        pendingHotspotToggle = enable
        val intents = listOf(
            Intent("android.settings.TETHER_SETTINGS"),
            Intent("android.settings.WIFI_TETHER_SETTINGS"),
            Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS),
            Intent(android.provider.Settings.ACTION_SETTINGS)
        )
        var started = false
        for (intent in intents) {
            try {
                intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    started = true
                    break
                }
            } catch (_: Exception) {}
        }
        if (!started) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
            } catch (_: Exception) {}
        }

        val delays = listOf(700L, 1400L, 2200L, 3400L, 5000L)
        delays.forEach { delay ->
            stepHandler.postDelayed({
                if (pendingHotspotToggle != null) {
                    val root = rootInActiveWindow
                    if (root != null) {
                        if (performHotspotToggle(root, pendingHotspotToggle!!)) {
                            pendingHotspotToggle = null
                            Log.i(TAG, "Hotspot toggled at ${delay}ms")
                        }
                    }
                }
            }, delay)
        }
        return true
    }

    fun performHotspotToggle(root: AccessibilityNodeInfo, enable: Boolean): Boolean {
        val hotspotHints = listOf(
            "portable hotspot", "personal hotspot", "wi-fi hotspot", "wifi hotspot",
            "share mobile network", "mobile hotspot", "hotspot", "हॉटस्पॉट", "टैदरिंग"
        )
        return findAndToggleSwitch(hotspotHints, enable)
    }

    fun armNavigationMode(mode: String): Boolean {
        pendingNavigationMode = mode
        val intents = listOf(
            Intent("android.settings.SYSTEM_NAVIGATION_SETTINGS"),
            Intent("com.android.settings.SYSTEM_NAVIGATION_SETTINGS")
        )
        var started = false
        for (intent in intents) {
            try {
                intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                    started = true
                    break
                }
            } catch (_: Exception) {}
        }

        if (!started) {
            val settingsIntent = Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            try {
                startActivity(settingsIntent)
            } catch (_: Exception) {}
            stepHandler.postDelayed({
                armSearchAndClick("navigation", if (mode == "buttons") "3-button" else "gestures")
            }, 800)
        }

        val delays = listOf(800L, 1500L, 2400L, 3600L, 5000L)
        delays.forEach { delay ->
            stepHandler.postDelayed({
                if (pendingNavigationMode != null) {
                    val root = rootInActiveWindow
                    if (root != null) {
                        if (performNavigationModeClick(root, pendingNavigationMode!!)) {
                            pendingNavigationMode = null
                            Log.i(TAG, "Navigation mode switched at ${delay}ms")
                        }
                    }
                }
            }, delay)
        }
        return true
    }

    fun performNavigationModeClick(root: AccessibilityNodeInfo, mode: String): Boolean {
        val buttonHints = listOf(
            "3-button navigation", "3-button", "3 button", "three-button",
            "virtual buttons", "buttons", "button navigation", "classic navigation",
            "तीन बटन", "बटन"
        )
        val gestureHints = listOf(
            "gesture navigation", "gestures", "gesture", "full screen gestures",
            "full-screen gestures", "swipe gestures", "full screen", "जेस्चर"
        )
        val targetHints = if (mode == "buttons") buttonHints else gestureHints

        val match = findNode(root, targetHints)
        if (match != null) {
            val radio = findRadioInHierarchy(match)
            if (radio != null) {
                if (radio.isChecked) return true // Already selected
                val radioClicked = radio.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (radioClicked) return true
            }

            var clickableTarget: AccessibilityNodeInfo? = match
            while (clickableTarget != null && !clickableTarget.isClickable) {
                clickableTarget = clickableTarget.parent
            }
            val clicked = clickableTarget?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
            if (clicked) return true

            val rect = android.graphics.Rect()
            match.getBoundsInScreen(rect)
            if (!rect.isEmpty) return performTap(rect.exactCenterX(), rect.exactCenterY())
        }

        // If currently on Settings search result page or main menu, click into System Navigation first
        val navSettingItem = findNode(root, listOf("system navigation", "navigation bar", "navigation mode", "navigation gestures", "navigation buttons", "navigation type", "navigation"))
        if (navSettingItem != null) {
            var target: AccessibilityNodeInfo? = navSettingItem
            while (target != null && !target.isClickable) target = target.parent
            val clicked = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
            if (!clicked) {
                val rect = android.graphics.Rect()
                navSettingItem.getBoundsInScreen(rect)
                if (!rect.isEmpty) performTap(rect.exactCenterX(), rect.exactCenterY())
            }
        }
        return false
    }

    private fun findRadioInHierarchy(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString()?.contains("RadioButton", ignoreCase = true) == true ||
            node.isCheckable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val r = findRadioInHierarchy(node.getChild(i))
            if (r != null) return r
        }
        val parent = node.parent
        if (parent != null) {
            for (i in 0 until parent.childCount) {
                val child = parent.getChild(i)
                if (child != node && (child?.className?.toString()?.contains("RadioButton", ignoreCase = true) == true || child?.isCheckable == true)) {
                    return child
                }
            }
        }
        return null
    }

    fun armWifiToggle(enable: Boolean): Boolean {
        pendingWifiToggle = enable
        val intent = Intent(android.provider.Settings.ACTION_WIFI_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try { startActivity(intent) } catch (_: Exception) {}
        val delays = listOf(700L, 1500L, 2500L, 3800L)
        delays.forEach { delay ->
            stepHandler.postDelayed({
                if (pendingWifiToggle != null) {
                    val root = rootInActiveWindow
                    if (root != null) {
                        if (findAndToggleSwitch(listOf("wi-fi", "wifi", "internet", "use wi-fi"), pendingWifiToggle)) {
                            pendingWifiToggle = null
                        }
                    }
                }
            }, delay)
        }
        return true
    }

    fun armBluetoothToggle(enable: Boolean): Boolean {
        pendingBluetoothToggle = enable
        val intent = Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try { startActivity(intent) } catch (_: Exception) {}
        val delays = listOf(700L, 1500L, 2500L, 3800L)
        delays.forEach { delay ->
            stepHandler.postDelayed({
                if (pendingBluetoothToggle != null) {
                    val root = rootInActiveWindow
                    if (root != null) {
                        if (findAndToggleSwitch(listOf("bluetooth", "use bluetooth"), pendingBluetoothToggle)) {
                            pendingBluetoothToggle = null
                        }
                    }
                }
            }, delay)
        }
        return true
    }

    fun findAndToggleSwitch(labelHints: List<String>, targetState: Boolean? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val labelNode = findNode(root, labelHints)
        if (labelNode != null) {
            val switchNode = findSwitchInHierarchy(labelNode)
            if (switchNode != null) {
                if (targetState == null || switchNode.isChecked != targetState) {
                    val clicked = switchNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                                  (switchNode.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false)
                    if (clicked) return true
                    val rect = android.graphics.Rect()
                    switchNode.getBoundsInScreen(rect)
                    if (!rect.isEmpty) return performTap(rect.exactCenterX(), rect.exactCenterY())
                } else {
                    return true // Already in target state
                }
            }
            // If no separate switch widget was found, click the row to enter the sub-page
            var row: AccessibilityNodeInfo? = labelNode
            while (row != null && !row.isClickable) row = row.parent
            val clicked = row?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
            if (!clicked) {
                val rect = android.graphics.Rect()
                labelNode.getBoundsInScreen(rect)
                if (!rect.isEmpty) performTap(rect.exactCenterX(), rect.exactCenterY())
            }
            return false // Keep pending active so sub-page can be checked on next tick
        }

        // Fallback: If on an isolated sub-setting page (e.g. TetherSettings), look for any active Switch widget
        if (targetState != null) {
            val genericSwitch = findAnySwitch(root)
            if (genericSwitch != null) {
                if (genericSwitch.isChecked != targetState) {
                    val clicked = genericSwitch.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                                  (genericSwitch.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false)
                    if (clicked) return true
                    val rect = android.graphics.Rect()
                    genericSwitch.getBoundsInScreen(rect)
                    if (!rect.isEmpty) return performTap(rect.exactCenterX(), rect.exactCenterY())
                } else {
                    return true // Already in target state
                }
            }
        }
        return false
    }

    private fun findAnySwitch(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString()?.contains("Switch", ignoreCase = true) == true ||
            node.className?.toString()?.contains("CompoundButton", ignoreCase = true) == true ||
            node.isCheckable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val s = findAnySwitch(node.getChild(i))
            if (s != null) return s
        }
        return null
    }

    private fun findSwitchInHierarchy(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString()?.contains("Switch", ignoreCase = true) == true ||
            node.className?.toString()?.contains("CompoundButton", ignoreCase = true) == true ||
            node.isCheckable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val s = findSwitchInHierarchy(node.getChild(i))
            if (s != null) return s
        }
        // Search sibling hierarchies (up to 3 levels up) for Samsung OneUI & custom vendor preference rows
        var curr: AccessibilityNodeInfo? = node
        for (level in 0..2) {
            val parent = curr?.parent ?: break
            for (i in 0 until parent.childCount) {
                val child = parent.getChild(i)
                if (child != curr && child != null) {
                    if (child.className?.toString()?.contains("Switch", ignoreCase = true) == true ||
                        child.className?.toString()?.contains("CompoundButton", ignoreCase = true) == true ||
                        child.isCheckable) {
                        return child
                    }
                    for (j in 0 until child.childCount) {
                        val subChild = child.getChild(j)
                        if (subChild?.className?.toString()?.contains("Switch", ignoreCase = true) == true ||
                            subChild?.isCheckable == true) {
                            return subChild
                        }
                    }
                }
            }
            curr = parent
        }
        return null
    }

    /**
     * Universal in-app autonomous search & play for ANY music/media app (Spotify, Melodify, JioSaavn, Wynk, etc.)
     */
    fun armAutoSearchAndPlayInApp(appName: String, query: String) {
        val hints = listOf("search", "find", "search_src_text", "explore", "songs, artists or podcasts")
        armAdaptiveSearch(query, hints, "media_$appName") {
            hybridHandler.postDelayed({
                val root = rootInActiveWindow ?: return@postDelayed
                val words = query.lowercase().split(" ").filter { it.length > 2 }
                val targetNode = findNode(root, words)
                if (targetNode != null) {
                    clickNodeOrTap(targetNode)
                } else {
                    val dm = resources.displayMetrics
                    performTap(dm.widthPixels * 0.5f, dm.heightPixels * 0.28f)
                }
            }, 1500)
        }
    }

    /**
     * Universal in-app autonomous search and optional click for ANY arbitrary Android app.
     */
    fun armSearchAndClick(query: String, targetClick: String? = null) {
        val hints = listOf("search", "find", "explore", "query", "search_src_text", "खोजें")
        armAdaptiveSearch(query, hints, "universal_search") {
            if (!targetClick.isNullOrBlank()) {
                hybridHandler.postDelayed({
                    performClickByText(targetClick)
                }, 1200)
            }
        }
    }

    /**
     * Clear Chrome browsing history automatically via Accessibility UI navigation.
     */
    fun armClearChromeHistory() {
        startPlan("clear_chrome_history", listOf(
            A11yStep(clickHint = "more options", delayMs = 1000),
            A11yStep(clickHint = "history", delayMs = 1200),
            A11yStep(clickHint = "clear browsing data", delayMs = 1000),
            A11yStep(clickHint = "clear data", delayMs = 800)
        ))
    }

    /**
     * Clear YouTube search/watch history automatically via Accessibility UI navigation.
     */
    fun armClearYouTubeHistory() {
        startPlan("clear_youtube_history", listOf(
            A11yStep(clickHint = "you", delayMs = 1000),
            A11yStep(clickHint = "settings", delayMs = 1200),
            A11yStep(clickHint = "manage all history", delayMs = 1200),
            A11yStep(clickHint = "delete", delayMs = 1000)
        ))
    }

    /**
     * Clear WhatsApp chat with a contact automatically via Accessibility UI navigation.
     */
    fun armClearWhatsappChat(contactName: String) {
        val cleanContact = contactName.replace(Regex("\\b(ko|ji|bhai|sahab|de|ka|ki|se|pe|par)\\b", RegexOption.IGNORE_CASE), "").trim()
        val steps = listOf(
            A11yStep(clickHint = "search", delayMs = 1000),
            A11yStep(typeText  = cleanContact, delayMs = 1200),
            A11yStep(clickHint = cleanContact.split(" ").firstOrNull() ?: cleanContact, delayMs = 1500),
            A11yStep(clickHint = "more options", delayMs = 1000),
            A11yStep(clickHint = "more", delayMs = 800),
            A11yStep(clickHint = "clear chat", delayMs = 800),
            A11yStep(clickHint = "clear chat", delayMs = 800)
        )
        startPlan("clear_wa_chat", steps)
    }

    fun takeScreenCapture(callback: (ByteArray?) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    applicationContext.mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshotResult: ScreenshotResult) {
                            val buffer = screenshotResult.hardwareBuffer
                            try {
                                val colorSpace = screenshotResult.colorSpace
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                                if (hwBitmap != null) {
                                    val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()
                                    if (swBitmap != null) {
                                        val stream = ByteArrayOutputStream()
                                        swBitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                                        swBitmap.recycle()
                                        val bytes = stream.toByteArray()
                                        if (bytes.isNotEmpty()) {
                                            callback(bytes)
                                            return
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to process screenshot buffer: $e")
                            } finally {
                                try { buffer.close() } catch (_: Exception) {}
                            }
                            callback(null)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.e(TAG, "takeScreenshot failed code: $errorCode")
                            callback(null)
                        }
                    }
                )
                return
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot exception: $e")
            }
        }
        callback(null)
    }

    fun takeOptimizedScreenCapture(maxDim: Int = 640, quality: Int = 60, callback: (ByteArray?) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshotResult: ScreenshotResult) {
                            val buffer = screenshotResult.hardwareBuffer
                            try {
                                val colorSpace = screenshotResult.colorSpace
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                                if (hwBitmap != null) {
                                    val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()
                                    if (swBitmap != null) {
                                        val width = swBitmap.width
                                        val height = swBitmap.height
                                        val finalBitmap = if (width > maxDim || height > maxDim) {
                                            val ratio = minOf(maxDim.toFloat() / width, maxDim.toFloat() / height)
                                            val newW = (width * ratio).toInt()
                                            val newH = (height * ratio).toInt()
                                            val scaled = Bitmap.createScaledBitmap(swBitmap, newW, newH, true)
                                            swBitmap.recycle()
                                            scaled
                                        } else {
                                            swBitmap
                                        }
                                        val stream = ByteArrayOutputStream()
                                        finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                                        finalBitmap.recycle()
                                        val bytes = stream.toByteArray()
                                        if (bytes.isNotEmpty()) {
                                            callback(bytes)
                                            return
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to process screenshot buffer: $e")
                            } finally {
                                try { buffer.close() } catch (_: Exception) {}
                            }
                            callback(null)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.e(TAG, "takeScreenshot failed code: $errorCode")
                            callback(null)
                        }
                    }
                )
                return
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot exception: $e")
            }
        }
        callback(null)
    }


    fun takeSystemScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun openNotifications(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    }

    fun openQuickSettings(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    }

    fun performHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun performBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun performRecents(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_RECENTS)
    }

    fun scrollVideo(direction: String = "down"): Boolean {
        val dm = resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        val x = width / 2
        val startY: Int
        val endY: Int
        if (direction.lowercase() == "up" || direction.lowercase() == "previous") {
            // Scroll down gesture to reveal previous video
            startY = (height * 0.25f).toInt()
            endY = (height * 0.75f).toInt()
        } else {
            // Scroll up gesture to reveal next video (Shorts, Reels, TikTok)
            startY = (height * 0.75f).toInt()
            endY = (height * 0.22f).toInt()
        }
        return performSwipe(x, startY, x, endY, 260)
    }

    fun performClickByText(text: String, expectedPackage: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        val controls = screenControls(root, clicks = true)
        val target = com.aura.assistant.execution.ScreenControlPolicy.clickTarget(text, controls.map { it.first }) ?: return false
        return controls.firstOrNull { it.first.key == target }?.second?.let { clickNodeOrTap(it) } == true
    }

    fun scrollWindow(down: Boolean, expectedPackage: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Long>>()
        fun collect(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30) return
            if (node.isVisibleToUser && node.isEnabled && node.isScrollable && node.actionList.any { it.id == action }) {
                val bounds = Rect().also(node::getBoundsInScreen)
                candidates += node to bounds.width().toLong() * bounds.height()
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { collect(it, depth + 1) }
        }
        collect(root, 0)
        val ranked = candidates.sortedByDescending { it.second }
        val target = ranked.firstOrNull() ?: return false
        if (ranked.size > 1 && target.second <= ranked[1].second * 1.2) return false
        return isCurrentScreenTarget(target.first) && target.first.performAction(action)
    }

    fun answerIncomingCall(): Boolean {
        val answerLabels = listOf("answer", "accept", "उत्तर", "उठाओ", "call answer", "swipe up to answer", "swipe right to answer")
        for (label in answerLabels) {
            if (performClickByText(label)) return true
        }
        val root = rootInActiveWindow
        if (root != null) {
            val answerIds = listOf(
                "com.google.android.dialer:id/incall_first_button",
                "com.google.android.dialer:id/answer",
                "com.samsung.android.incallui:id/answer_button",
                "com.samsung.android.incallui:id/answer",
                "com.android.incallui:id/answer",
                "com.android.dialer:id/answer"
            )
            for (id in answerIds) {
                try {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        val dm = resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        return performSwipe(width / 2, (height * 0.82f).toInt(), width / 2, (height * 0.35f).toInt(), 280)
    }

    fun declineIncomingCall(): Boolean {
        val declineLabels = listOf("decline", "reject", "dismiss", "end call", "अस्वीकार", "काटो", "swipe down to decline")
        for (label in declineLabels) {
            if (performClickByText(label)) return true
        }
        val root = rootInActiveWindow
        if (root != null) {
            val declineIds = listOf(
                "com.google.android.dialer:id/incall_second_button",
                "com.google.android.dialer:id/decline",
                "com.samsung.android.incallui:id/decline_button",
                "com.samsung.android.incallui:id/decline",
                "com.android.incallui:id/decline",
                "com.android.dialer:id/decline"
            )
            for (id in declineIds) {
                try {
                    val nodes = root.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        val dm = resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        return performSwipe(width / 2, (height * 0.65f).toInt(), width / 2, (height * 0.95f).toInt(), 280)
    }

    // ── New: Gmail Compose + Send ─────────────────────────────────────────────

    /**
     * Queues a plan to compose and send a Gmail.
     * Expected flow (once Gmail is open):
     *   1. Click "Compose" button
     *   2. Type recipient in To: field
     *   3. Click Subject field (tab/next)
     *   4. Type subject
     *   5. Click body area
     *   6. Type body
     *   7. Click Send button
     */
    fun armGmailSend(to: String, subject: String, body: String) {
        startPlan("gmail", listOf(
            // Gmail Compose button - multiple possible labels
            A11yStep(clickHint = "compose",         delayMs = 1500),
            A11yStep(clickHint = "new message",     delayMs = 1200),
            A11yStep(clickHint = "new mail",        delayMs = 1200),
            // Recipient field
            A11yStep(clickHint = "to",              delayMs = 900),
            A11yStep(clickHint = "recipient",       delayMs = 900),
            A11yStep(clickHint = "email",           delayMs = 900),
            // Type recipient email
            A11yStep(typeText  = to,                delayMs = 900),
            // Subject field
            A11yStep(clickHint = "subject",         delayMs = 900),
            A11yStep(typeText  = subject,           delayMs = 900),
            // Body area
            A11yStep(clickHint = "message body",    delayMs = 900),
            A11yStep(clickHint = "compose email",   delayMs = 900),
            A11yStep(typeText  = body,              delayMs = 900),
            // Send button with verification
            A11yStep(clickHint = "send",            delayMs = 800,
                     verifyHint = "sent"),
        ))
    }

    // ── Instagram DM ─────────────────────────────────────────────────────────

    /**
     * Sends an Instagram Direct Message autonomously.
     *
     * Instagram UI flow (verified against Instagram 300+):
     *  1. DM inbox is already open (launched via instagram://direct-inbox)
     *  2. Tap the compose/new-message pencil icon (top-right, label "New message")
     *  3. Search field auto-focuses — type username
     *  4. Wait for list → tap first result matching username
     *  5. Tap "Chat" button to open conversation (if prompted)
     *  6. Tap the message input field (label "Message...")
     *  7. Type the message text
     *  8. Tap "Send" button → verifyHint checks for sent message in view
     */
    fun armInstagramDM(username: String, message: String) {
        startPlan("instagram_dm", listOf(
            // Step 1: Tap compose new DM icon (Instagram labels it "New message")
            A11yStep(clickHint = "new message",       delayMs = 900),
            // Step 2: Type username into the search box (auto-focused after tap)
            A11yStep(typeText  = username,            delayMs = 1000),
            // Step 3: Tap the user from the search result list
            A11yStep(clickHint = username.lowercase(), delayMs = 1200),
            // Step 4: Tap "Chat" if Instagram shows a "Chat" button first
            A11yStep(clickHint = "chat",              delayMs = 800),
            // Step 5: Tap the message compose field
            A11yStep(clickHint = "message",           delayMs = 700),
            // Step 6: Type the message text
            A11yStep(typeText  = message,             delayMs = 600),
            // Step 7: Tap Send — verifyHint checks the sent message now appears
            A11yStep(clickHint = "send",              delayMs = 400,
                     verifyHint = message.take(20)),
        ))
    }

    fun isInstagramReelsVisible(node: AccessibilityNodeInfo? = rootInActiveWindow): Boolean {
        if (node == null) return false
        val resId = (node.viewIdResourceName ?: "").lowercase()
        if (resId.endsWith(":id/clips_viewer_container") || resId.endsWith(":id/root_clips_layout")) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (isInstagramReelsVisible(node.getChild(i))) return true
        }
        return false
    }

    fun findInstagramLikeNode(node: AccessibilityNodeInfo? = rootInActiveWindow): AccessibilityNodeInfo? {
        if (node == null) return null
        fun findById(curr: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (curr == null) return null
            val resId = (curr.viewIdResourceName ?: "").lowercase()
            if (resId.endsWith(":id/like_button") || resId.endsWith(":id/row_feed_button_like")) {
                return curr
            }
            for (i in 0 until curr.childCount) {
                val found = findById(curr.getChild(i))
                if (found != null) return found
            }
            return null
        }
        findById(node)?.let { return it }

        val exactDescs = setOf("like", "liked", "like button", "unlike", "पसंद करें")
        fun findByExactDesc(curr: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (curr == null) return null
            val desc = (curr.contentDescription?.toString() ?: "").trim().lowercase()
            if (desc in exactDescs && isNodeOrParentClickable(curr)) {
                return curr
            }
            for (i in 0 until curr.childCount) {
                val found = findByExactDesc(curr.getChild(i))
                if (found != null) return found
            }
            return null
        }
        return findByExactDesc(node)
    }

    fun isInstagramLikeNodeSelected(node: AccessibilityNodeInfo): Boolean {
        if (node.isSelected || node.isChecked) return true
        val desc = (node.contentDescription?.toString() ?: "").trim().lowercase()
        return desc == "liked" || desc == "unlike" || desc.contains("unlike") || desc.contains("liked by you")
    }

    fun performInstagramCenterDoubleTap(): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val cy = dm.heightPixels * 0.45f
        val first = performTap(cx, cy)
        stepHandler.postDelayed({
            performTap(cx, cy)
            Log.i(TAG, "Instagram double-tap like gesture executed at ($cx, $cy)")
        }, 110L)
        return first
    }

    /**
     * Autonomously likes the current post or reel on Instagram.
     * Strategy 1: Finds exact like button node (avoiding 'Liked by ...' social text).
     * Strategy 2: Fast double-tap at the center of the screen (universal Instagram like gesture).
     */
    fun armInstagramLike(): Boolean {
        val root = rootInActiveWindow
        val likeNode = findInstagramLikeNode(root)
        if (likeNode != null) {
            if (isInstagramLikeNodeSelected(likeNode)) {
                Log.i(TAG, "Instagram reel/post already liked")
                return true
            }
            if (clickNodeOrTap(likeNode)) {
                Log.i(TAG, "Instagram like button clicked via accessibility node")
                return true
            }
        }
        return performInstagramCenterDoubleTap()
    }

    /**
     * Autonomously comments on the current Instagram post or reel.
     */
    fun armInstagramComment(comment: String) {
        startPlan("instagram_comment", listOf(
            A11yStep(clickHint = "comment", delayMs = 600),
            A11yStep(clickHint = "add a comment", delayMs = 600),
            A11yStep(typeText = comment, delayMs = 700),
            A11yStep(clickHint = "post", delayMs = 500, verifyHint = comment.take(15))
        ))
    }

    /**
     * Autonomously creates and posts a story on Instagram.
     */
    fun armInstagramStory(caption: String? = null) {
        val steps = mutableListOf(
            A11yStep(clickHint = "your story", delayMs = 1200),
            A11yStep(clickHint = "create", delayMs = 1000)
        )
        if (!caption.isNullOrBlank()) {
            steps.add(A11yStep(clickHint = "type something", delayMs = 800))
            steps.add(A11yStep(typeText = caption, delayMs = 800))
        }
        steps.add(A11yStep(clickHint = "your story", delayMs = 900))
        steps.add(A11yStep(clickHint = "share", delayMs = 800))
        startPlan("instagram_story", steps)
    }

    /**
     * Autonomously navigates inside Instagram to reels, dms, profile, explore, or settings.
     */
    fun armInstagramNavigate(destination: String) {
        val dest = destination.lowercase().trim()
        when {
            dest.contains("reel") -> {
                if (isInstagramReelsVisible()) {
                    lastPlanTag = "instagram_nav_reels"
                    lastPlanStatus = "success"
                    lastPlanUpdatedAtMs = System.currentTimeMillis()
                    return
                }
                startPlan("instagram_nav_reels", listOf(
                    A11yStep(clickHint = "com.instagram.android:id/clips_tab|reels", delayMs = 600),
                    A11yStep(
                        verifyHint = "com.instagram.android:id/clips_viewer_container|com.instagram.android:id/root_clips_layout|com.instagram.android:id/like_button",
                        delayMs = 700
                    )
                ))
            }
            dest.contains("profile") -> {
                startPlan("instagram_nav_profile", listOf(
                    A11yStep(clickHint = "com.instagram.android:id/profile_tab|profile", delayMs = 700)
                ))
            }
            dest.contains("explore") || dest.contains("search") -> {
                startPlan("instagram_nav_explore", listOf(
                    A11yStep(clickHint = "com.instagram.android:id/search_tab|search and explore", delayMs = 700),
                    A11yStep(clickHint = "explore", delayMs = 600)
                ))
            }
            dest.contains("setting") -> {
                startPlan("instagram_nav_settings", listOf(
                    A11yStep(clickHint = "com.instagram.android:id/profile_tab|profile", delayMs = 700),
                    A11yStep(clickHint = "menu|options", delayMs = 700),
                    A11yStep(clickHint = "settings and privacy|settings", delayMs = 700)
                ))
            }
            dest.contains("dm") || dest.contains("msg") || dest.contains("message") -> {
                startPlan("instagram_nav_dms", listOf(
                    A11yStep(clickHint = "com.instagram.android:id/direct_tab|message|messages|direct", delayMs = 700)
                ))
            }
        }
    }

    // ── WhatsApp Full Automation Suite (Status, Backup, Settings) ─────────────

    /**
     * Autonomously posts a WhatsApp Status / Story.
     */
    fun armWhatsappStatus(statusText: String? = null) {
        val steps = mutableListOf(
            A11yStep(clickHint = "updates", delayMs = 1000),
            A11yStep(clickHint = "status", delayMs = 800)
        )
        if (!statusText.isNullOrBlank()) {
            steps.add(A11yStep(clickHint = "text status", delayMs = 900))
            steps.add(A11yStep(clickHint = "pencil", delayMs = 700))
            steps.add(A11yStep(typeText = statusText, delayMs = 800))
            steps.add(A11yStep(clickHint = "send", delayMs = 600, verifyHint = "just now"))
        } else {
            steps.add(A11yStep(clickHint = "camera", delayMs = 900))
        }
        startPlan("whatsapp_status", steps)
    }

    /**
     * Autonomously triggers WhatsApp Chat Backup (Settings > Chats > Chat backup > Back up).
     */
    fun armWhatsappBackup() {
        startPlan("whatsapp_backup", listOf(
            A11yStep(clickHint = "more options", delayMs = 900),
            A11yStep(clickHint = "settings", delayMs = 800),
            A11yStep(clickHint = "chats", delayMs = 800),
            A11yStep(clickHint = "chat backup", delayMs = 900),
            A11yStep(clickHint = "back up", delayMs = 1000, verifyHint = "backing up")
        ))
    }

    /**
     * Autonomously opens WhatsApp Settings and navigates to the requested sub-section.
     */
    fun armWhatsappOpenSettings(section: String? = null) {
        val steps = mutableListOf(
            A11yStep(clickHint = "more options", delayMs = 800),
            A11yStep(clickHint = "settings", delayMs = 800)
        )
        if (!section.isNullOrBlank()) {
            val secClean = section.lowercase().trim()
            steps.add(A11yStep(clickHint = secClean, delayMs = 800))
        }
        startPlan("whatsapp_settings", steps)
    }

    /**
     * Universal Autonomous UI Action: Millisecond element matcher and activator.
     * Searches active hierarchy for any matching button/text keyword and taps or types into it.
     */
    fun armAutonomousUiAction(targetKeywords: List<String>, typeText: String? = null): Boolean {
        val root = currentInteractionRoot(null) ?: return false
        val controls = screenControls(root, clicks = true)
        val target = com.aura.assistant.execution.ScreenControlPolicy.clickTargets(targetKeywords, controls.map { it.first }) ?: return false
        val matched = controls.firstOrNull { it.first.key == target }?.second?.let { clickNodeOrTap(it) } == true
        if (matched && !typeText.isNullOrBlank()) {
            val windowId = root.windowId
            val pkg = root.packageName?.toString()
            stepHandler.postDelayed({
                if (rootInActiveWindow?.windowId != windowId) return@postDelayed
                performTypeText(typeText, pkg)
            }, 500L)
        }
        return matched
    }

    // ── New: Facebook Post ────────────────────────────────────────────────────

    fun armFacebookPost(text: String) {
        startPlan("facebook_post", listOf(
            A11yStep(clickHint = "what's on your mind", delayMs = 800),
            A11yStep(typeText  = text,                  delayMs = 600),
            A11yStep(clickHint = "post",                delayMs = 800),
        ))
    }

    // ── Regular Everyday Apps Autonomous Automation Suite ─────────────────────

    /** Telegram: Autonomously search contact and send message */
    fun armTelegramMessage(recipient: String, message: String) {
        startPlan("telegram_message", listOf(
            A11yStep(clickHint = "search", delayMs = 900),
            A11yStep(typeText = recipient, delayMs = 800),
            A11yStep(clickHint = recipient.lowercase(), delayMs = 1000),
            A11yStep(clickHint = "message", delayMs = 700),
            A11yStep(typeText = message, delayMs = 700),
            A11yStep(clickHint = "send", delayMs = 500, verifyHint = message.take(15))
        ))
    }

    /** YouTube & Shorts: Like, Comment, Subscribe, Next/Prev Shorts */
    fun armYoutubeComment(comment: String) {
        startPlan("youtube_comment", listOf(
            A11yStep(clickHint = "comments", delayMs = 900),
            A11yStep(clickHint = "add a comment", delayMs = 700),
            A11yStep(typeText = comment, delayMs = 800),
            A11yStep(clickHint = "comment", delayMs = 600)
        ))
    }

    /** Twitter / X: Post tweet or like */
    fun armTwitterPost(text: String) {
        startPlan("twitter_post", listOf(
            A11yStep(clickHint = "compose", delayMs = 900),
            A11yStep(clickHint = "post", delayMs = 700),
            A11yStep(typeText = text, delayMs = 800),
            A11yStep(clickHint = "post", delayMs = 600, verifyHint = text.take(15))
        ))
    }

    fun armTwitterLike(): Boolean {
        val root = rootInActiveWindow ?: return false
        val likeHints = listOf("like", "like button", "heart", "पसंद करें")
        return clickFirstMatch(root, likeHints)
    }

    /** Food Delivery (Zomato / Swiggy): Search dish, track order, open cart */
    fun armFoodSearch(dishOrRestaurant: String, appName: String = "zomato") {
        val hints = if (appName.contains("swiggy")) {
            listOf("search for food", "search for restaurants and food", "search", "search_bar", "search_widget")
        } else {
            listOf("restaurant name or a dish", "search for restaurants", "search", "edit_search", "search_bar")
        }
        armAdaptiveSearch(dishOrRestaurant, hints, "food_$appName")
    }

    fun armFoodTrackOrder(): Boolean {
        val root = rootInActiveWindow ?: return false
        val trackHints = listOf("track order", "track", "order status", "view order", "delivery status", "order tracking", "ट्रैक करें")
        return clickFirstMatch(root, trackHints)
    }

    fun armFoodOpenCart(): Boolean {
        val root = rootInActiveWindow ?: return false
        val cartHints = listOf("cart", "view cart", "view basket", "checkout", "कार्ट")
        return clickFirstMatch(root, cartHints)
    }

    /** Ride Booking (Uber / Ola / Rapido): Search ride & track */
    fun armRideSearch(destination: String, appName: String = "uber") {
        val hints = if (appName.contains("ola")) {
            listOf("search destination", "where are you going", "search", "destination_search")
        } else {
            listOf("where to", "where are you going", "search", "pickup_search")
        }
        armAdaptiveSearch(destination, hints, "ride_$appName")
    }

    fun armRideTrack(): Boolean {
        val root = rootInActiveWindow ?: return false
        val rideHints = listOf("current ride", "trip details", "track driver", "ride status", "driver on the way", "ट्रिप")
        return clickFirstMatch(root, rideHints)
    }

    /** Shopping (Amazon / Flipkart / Myntra / Meesho): Search product, track orders, cart */
    fun armShoppingSearch(productQuery: String, appName: String = "amazon") {
        val hints = if (appName.contains("flipkart")) {
            listOf("search for products", "search products", "search", "search_widget_textbox", "search_text_box", "खोजें")
        } else if (appName.contains("meesho")) {
            listOf("search by keyword or product id", "search", "search_src_text")
        } else {
            listOf("search amazon.in", "search amazon", "search", "rs_search_src_text", "chrome_search_hint_view", "nav_search_keywords", "खोजें")
        }
        armAdaptiveSearch(productQuery, hints, "shopping_$appName")
    }

    fun armShoppingTrackOrders(): Boolean {
        val root = rootInActiveWindow ?: return false
        val orderHints = listOf("your orders", "my orders", "orders", "track package", "order history", "ऑर्डर्स")
        return clickFirstMatch(root, orderHints)
    }

    fun armShoppingOpenCart(): Boolean {
        val root = rootInActiveWindow ?: return false
        val cartHints = listOf("cart", "shopping cart", "basket", "कार्ट")
        return clickFirstMatch(root, cartHints)
    }

    /** UPI / Payments (PhonePe / GPay / Paytm): Scan QR, send money, balance, history */
    fun armUpiScanQr(): Boolean {
        val root = rootInActiveWindow ?: return false
        val scanHints = listOf("scan qr", "scan any qr", "scan qr code", "qr scanner", "scanner", "स्कैन करें")
        return clickFirstMatch(root, scanHints)
    }

    fun armUpiSendMoney(recipient: String, amount: String? = null) {
        val steps = mutableListOf(
            A11yStep(clickHint = "to mobile number", delayMs = 900),
            A11yStep(clickHint = "to contact", delayMs = 700),
            A11yStep(typeText = recipient, delayMs = 800),
            A11yStep(clickHint = recipient.split(" ").firstOrNull() ?: recipient, delayMs = 1000)
        )
        if (!amount.isNullOrBlank()) {
            steps.add(A11yStep(clickHint = "enter amount", delayMs = 800))
            steps.add(A11yStep(typeText = amount, delayMs = 600))
        }
        startPlan("upi_send_money", steps)
    }

    fun armUpiCheckBalance(): Boolean {
        val root = rootInActiveWindow ?: return false
        val balHints = listOf("check balance", "check bank balance", "bank balance", "balance", "बैलेंस चेक करें")
        return clickFirstMatch(root, balHints)
    }

    fun armUpiHistory(): Boolean {
        val root = rootInActiveWindow ?: return false
        val histHints = listOf("history", "transaction history", "see all payment history", "transactions", "लेनदेन")
        return clickFirstMatch(root, histHints)
    }

    /** Snapchat: Switch between camera, stories, and chats */
    fun armSnapchatAction(action: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val hints = when (action.lowercase()) {
            "stories", "story" -> listOf("stories", "spotlight")
            "chats", "chat", "messages" -> listOf("chat", "chats", "messages")
            else -> listOf("camera", "capture", "snap")
        }
        return clickFirstMatch(root, hints)
    }

    /** Chrome / Web Browser: New tab, incognito, search, bookmark */
    fun armBrowserAction(action: String, queryOrUrl: String? = null) {
        val act = action.lowercase()
        when {
            act.contains("incognito") -> {
                startPlan("browser_incognito", listOf(
                    A11yStep(clickHint = "more options", delayMs = 800),
                    A11yStep(clickHint = "new incognito tab", delayMs = 800)
                ))
            }
            act.contains("new_tab") || act.contains("tab") -> {
                startPlan("browser_new_tab", listOf(
                    A11yStep(clickHint = "more options", delayMs = 800),
                    A11yStep(clickHint = "new tab", delayMs = 800)
                ))
            }
            act.contains("bookmark") -> {
                startPlan("browser_bookmark", listOf(
                    A11yStep(clickHint = "more options", delayMs = 800),
                    A11yStep(clickHint = "bookmark", delayMs = 600)
                ))
            }
            !queryOrUrl.isNullOrBlank() -> {
                startPlan("browser_search", listOf(
                    A11yStep(clickHint = "search or type url", delayMs = 800),
                    A11yStep(clickHint = "search or type web address", delayMs = 600),
                    A11yStep(typeText = queryOrUrl, delayMs = 700)
                ))
            }
        }
    }

    /** Spotify / Media: Like current track */
    fun armSpotifyLike(): Boolean {
        val root = rootInActiveWindow ?: return false
        val likeHints = listOf("like", "add to liked songs", "favorite", "heart", "liked")
        return clickFirstMatch(root, likeHints)
    }

    // ── New: App Search Bar Launch Fallback ──────────────────────────────────

    /**
     * Fallback when an app's package ID is unknown:
     * 1. Navigates to home screen (GLOBAL_ACTION_HOME)
     * 2. Finds and taps the system / launcher search bar ("Search", "Search apps", "Google")
     * 3. Types the app name
     * 4. Taps the matched app from the search results
     */
    fun armAppSearchAndLaunch(appName: String) {
        performGlobalAction(GLOBAL_ACTION_HOME)
        startPlan("app_search_launch", listOf(
            A11yStep(clickHint = "search",            delayMs = 700),
            A11yStep(typeText  = appName,             delayMs = 600),
            A11yStep(clickHint = appName.lowercase(), delayMs = 800),
        ))
    }

    // ── New: Swipe Gesture ────────────────────────────────────────────────────

    fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !canInteractWithScreen()) return false
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.toLong())
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun isImeWindowVisible(): Boolean {
        return try {
            windows?.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        } catch (_: Exception) {
            false
        }
    }

    fun performImeSubmitOnNode(node: AccessibilityNodeInfo?): Boolean {
        if (node != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val imeEntered = try {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } catch (_: Exception) {
                false
            }
            if (imeEntered) return true
        }
        if (isImeWindowVisible()) {
            val dm = resources.displayMetrics
            return performTap(dm.widthPixels * 0.91f, dm.heightPixels * 0.935f)
        }
        return false
    }

    fun performTypeAndSubmit(text: String, expectedPackage: String? = null, preferredKey: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        val editNode: AccessibilityNodeInfo? = if (!preferredKey.isNullOrBlank()) {
            screenControls(root, clicks = false).firstOrNull { it.first.key == preferredKey }?.second
        } else {
            findFocusedEditText(root)
        }
        if (editNode == null || editNode.isPassword) return false
        if (!typeIntoNode(editNode, text)) return false
        return performImeSubmitOnNode(editNode)
    }

    fun performSwipeDirection(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        return when (direction.lowercase().trim()) {
            "up", "next" -> performSwipe(w / 2, (h * 0.78f).toInt(), w / 2, (h * 0.22f).toInt(), 260)
            "down", "prev", "previous" -> performSwipe(w / 2, (h * 0.25f).toInt(), w / 2, (h * 0.76f).toInt(), 260)
            "left" -> performSwipe((w * 0.86f).toInt(), h / 2, (w * 0.14f).toInt(), h / 2, 260)
            "right" -> performSwipe((w * 0.14f).toInt(), h / 2, (w * 0.86f).toInt(), h / 2, 260)
            else -> false
        }
    }

    /**
     * Locks the screen immediately via Accessibility Global Action (Android 9+).
     */
    fun performLockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    /**
     * Performs a vertical upward swipe to dismiss keyguard / swipe-to-unlock screen.
     */
    fun performUnlockSwipe(): Boolean {
        val dm = resources.displayMetrics
        val startX = dm.widthPixels / 2
        val startY = (dm.heightPixels * 0.85f).toInt()
        val endX = dm.widthPixels / 2
        val endY = (dm.heightPixels * 0.15f).toInt()
        return performSwipe(startX, startY, endX, endY, 350)
    }

    /**
     * Enters a numeric lock screen PIN (e.g. "41578") on the active keyguard/pin pad.
     */
    fun enterPin(pin: String): Boolean {
        if (pin.isBlank()) return false
        val cleanPin = pin.filter { it.isDigit() }
        if (cleanPin.isEmpty()) return false

        // 1. Try finding numeric keypad buttons via Accessibility Node tree
        var allFound = true
        for (ch in cleanPin) {
            val digitStr = ch.toString()
            var digitClicked = false
            val root = rootInActiveWindow
            if (root != null) {
                fun findDigitNode(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                    if (node == null) return null
                    val text = node.text?.toString()?.trim()
                    val desc = node.contentDescription?.toString()?.trim()
                    val viewId = node.viewIdResourceName?.lowercase() ?: ""
                    if ((text == digitStr || desc == digitStr || viewId.endsWith("key_$digitStr") || viewId.endsWith("button_$digitStr")) && node.isClickable) {
                        return node
                    }
                    for (i in 0 until node.childCount) {
                        val found = findDigitNode(node.getChild(i))
                        if (found != null) return found
                    }
                    return null
                }
                val node = findDigitNode(root)
                if (node != null) {
                    node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                    digitClicked = true
                    try { Thread.sleep(90) } catch (_: Exception) {}
                }
            }
            if (!digitClicked) {
                allFound = false
                break
            }
        }
        if (allFound) {
            try { Thread.sleep(120) } catch (_: Exception) {}
            val root = rootInActiveWindow
            if (root != null) {
                val okLabels = listOf("enter", "ok", "done", "confirm", "✓")
                for (lbl in okLabels) {
                    if (performClickByText(lbl)) break
                }
            }
            return true
        }

        // 2. Physical Coordinate Fallback for standard 3x4 numeric lockpad
        val dm = resources.displayMetrics
        val width = dm.widthPixels.toFloat()
        val height = dm.heightPixels.toFloat()

        val padTop = height * 0.52f
        val padBottom = height * 0.88f
        val padLeft = width * 0.08f
        val padRight = width * 0.92f

        val colWidth = (padRight - padLeft) / 3f
        val rowHeight = (padBottom - padTop) / 4f

        fun getDigitCoordinates(digit: Char): Pair<Float, Float>? {
            val (row, col) = when (digit) {
                '1' -> Pair(0, 0)
                '2' -> Pair(0, 1)
                '3' -> Pair(0, 2)
                '4' -> Pair(1, 0)
                '5' -> Pair(1, 1)
                '6' -> Pair(1, 2)
                '7' -> Pair(2, 0)
                '8' -> Pair(2, 1)
                '9' -> Pair(2, 2)
                '0' -> Pair(3, 1)
                else -> return null
            }
            val x = padLeft + col * colWidth + colWidth / 2f
            val y = padTop + row * rowHeight + rowHeight / 2f
            return Pair(x, y)
        }

        for (ch in cleanPin) {
            val coords = getDigitCoordinates(ch) ?: continue
            performTap(coords.first, coords.second)
            try { Thread.sleep(140) } catch (_: Exception) {}
        }

        // Tap Enter / Check button if present (row 3, col 2)
        val enterX = padLeft + 2 * colWidth + colWidth / 2f
        val enterY = padTop + 3 * rowHeight + rowHeight / 2f
        performTap(enterX, enterY)

        return true
    }

    /**
     * Draws pattern unlock gesture from pattern string like "4,1,5,7,8" or "41578".
     * Checks post-draw keyguard state to verify if pattern successfully unlocked the screen.
     */
    fun unlockWithPattern(patternStr: String): Boolean {
        val dots = patternStr.split(",", " ", "-").mapNotNull { it.trim().toIntOrNull() }
            .ifEmpty { patternStr.filter { it.isDigit() }.map { it.toString().toInt() } }
        if (dots.size >= 2) {
            val dispatched = drawPattern(dots)
            if (!dispatched) return false
            try {
                Thread.sleep(350)
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                if (km != null && !km.isKeyguardLocked) {
                    return true
                }
            } catch (_: Exception) {}
            return dispatched
        }
        return false
    }

    /**
     * Draws a continuous pattern gesture on a 3x3 (9-dot) unlock or payment grid.
     * [dots] is a list of dot numbers 1 to 9:
     *   1 (top-left)    2 (top-mid)    3 (top-right)
     *   4 (mid-left)    5 (center)     6 (mid-right)
     *   7 (bot-left)    8 (bot-mid)    9 (bot-right)
     */
    fun drawPattern(dots: List<Int>, durationMs: Long = 750L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (dots.size < 2) return false

        val root = rootInActiveWindow
        val targetBounds = android.graphics.Rect()
        var foundPatternView = false

        fun searchPatternNode(node: android.view.accessibility.AccessibilityNodeInfo?) {
            if (node == null || foundPatternView) return
            val cls = node.className?.toString()?.lowercase() ?: ""
            val resId = node.viewIdResourceName?.lowercase() ?: ""
            if (cls.contains("pattern") || resId.contains("pattern") || resId.contains("lock_pattern") ||
                resId.contains("keyguard_pattern") || resId.contains("lockpatternview") || cls.contains("lockpatternview")) {
                node.getBoundsInScreen(targetBounds)
                if (targetBounds.width() > 200 && targetBounds.height() > 200) {
                    foundPatternView = true
                    return
                }
            }
            for (i in 0 until node.childCount) {
                searchPatternNode(node.getChild(i))
                if (foundPatternView) return
            }
        }

        searchPatternNode(root)

        // Fallback: If view not explicitly tagged, standard Android lock/payment pattern is centered in lower half
        val bounds = if (foundPatternView && targetBounds.width() > 200) {
            targetBounds
        } else {
            val dm = resources.displayMetrics
            val left = (dm.widthPixels * 0.10f).toInt()
            val right = (dm.widthPixels * 0.90f).toInt()
            val top = (dm.heightPixels * 0.45f).toInt()
            val bottom = (dm.heightPixels * 0.83f).toInt()
            android.graphics.Rect(left, top, right, bottom)
        }

        val cellW = bounds.width().toFloat() / 3f
        val cellH = bounds.height().toFloat() / 3f

        fun getDotCoord(dotIndex: Int): Pair<Float, Float> {
            val clamped = dotIndex.coerceIn(1, 9)
            val row = (clamped - 1) / 3
            val col = (clamped - 1) % 3
            val x = bounds.left + col * cellW + cellW / 2f
            val y = bounds.top + row * cellH + cellH / 2f
            return Pair(x, y)
        }

        val path = Path()
        val (firstX, firstY) = getDotCoord(dots.first())
        path.moveTo(firstX, firstY)

        for (i in 1 until dots.size) {
            val (x, y) = getDotCoord(dots[i])
            path.lineTo(x, y)
        }

        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        Log.i("AuraAccessibility", "Drawing pattern across dots $dots within bounds $bounds (duration=${durationMs}ms)")
        return dispatchGesture(gesture, null, null)
    }

    /**
     * Dispatches a real physical touch tap gesture at exact screen coordinates (x, y).
     * Simulates genuine human finger touch across all apps (Compose, Flutter, React Native, Unity).
     */
    fun performTap(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !canInteractWithScreen()) return false
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    /**
     * Dispatches a real physical long-press touch gesture at exact screen coordinates (x, y).
     */
    fun performLongPress(x: Float, y: Float, durationMs: Long = 1100L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !canInteractWithScreen()) return false
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun performClickCoordinate(x: Float, y: Float): Boolean {
        val dm = resources.displayMetrics
        val realX = if (x in 0.0f..1.0f && x > 0f) x * dm.widthPixels else x
        val realY = if (y in 0.0f..1.0f && y > 0f) y * dm.heightPixels else y
        return performTap(realX, realY)
    }

    /**
     * Types text into the currently focused or first available editable field.
     */
    fun performTypeText(text: String, expectedPackage: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        val controls = screenControls(root, clicks = false)
        val target = com.aura.assistant.execution.ScreenControlPolicy.inputTarget(controls.map { it.first }) ?: return false
        return controls.firstOrNull { it.first.key == target }?.second?.let { typeIntoNode(it, text) } == true
    }

    fun hasExactEditableText(text: String, expectedPackage: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        return com.aura.assistant.execution.ScreenControlPolicy.exactInputText(text, screenControls(root, clicks = false).map { it.first })
    }

    fun inspectScreenControls(expectedPackage: String? = null): Pair<String, List<com.aura.assistant.execution.ScreenControl>>? {
        val root = currentInteractionRoot(expectedPackage) ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        val controls = screenControls(root, clicks = true).map { it.first }
        return pkg to controls
    }

    fun clickControlByKey(key: String, expectedPackage: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        val match = screenControls(root, clicks = true).firstOrNull { it.first.key == key } ?: return false
        if (!match.first.visible || !match.first.enabled) return false
        return clickNodeOrTap(match.second)
    }

    fun typeIntoControlByKey(key: String, text: String, expectedPackage: String? = null): Boolean {
        val root = currentInteractionRoot(expectedPackage) ?: return false
        val match = screenControls(root, clicks = false).firstOrNull { it.first.key == key } ?: return false
        if (!match.first.visible || !match.first.enabled || match.first.password) return false
        return typeIntoNode(match.second, text)
    }

    private fun currentInteractionRoot(expectedPackage: String?): AccessibilityNodeInfo? {
        if (!canInteractWithScreen()) return null
        return rootInActiveWindow?.takeIf { expectedPackage == null || it.packageName?.toString() == expectedPackage }
    }

    private fun screenControls(root: AccessibilityNodeInfo, clicks: Boolean): List<Pair<com.aura.assistant.execution.ScreenControl, AccessibilityNodeInfo>> {
        val controls = mutableListOf<Pair<com.aura.assistant.execution.ScreenControl, AccessibilityNodeInfo>>()
        var visited = 0
        fun collect(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 30 || visited++ >= 1000) return
            // Edit text may change before Android delivers its content-change event.
            // Refresh it explicitly so verification reads the current field, not cached text.
            if (!clicks && node.isEditable && !node.refresh()) return
            var target: AccessibilityNodeInfo? = node
            if (clicks) {
                var parents = 0
                while (target != null && !target.isClickable && !target.isEditable && parents++ < 5) target = target.parent
                if (target?.isClickable != true && target?.isEditable != true) target = null
            }
            if (target != null && (clicks || node.isEditable)) {
                val bounds = Rect().also(target::getBoundsInScreen)
                val key = "${target.windowId}:${target.viewIdResourceName}:$bounds"
                controls += com.aura.assistant.execution.ScreenControl(key = key,
                    text = node.text?.toString().orEmpty(), description = node.contentDescription?.toString().orEmpty(),
                    resourceId = node.viewIdResourceName.orEmpty(), visible = node.isVisibleToUser && target.isVisibleToUser,
                    enabled = node.isEnabled && target.isEnabled, editable = node.isEditable,
                    focused = node.isFocused, password = node.isPassword) to target
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { collect(it, depth + 1) }
        }
        collect(root, 0)
        return controls
    }

    /**
     * Recursively extracts all visible text, message bubbles, button labels, and titles
     * from the active window hierarchy into a clean structured string.
     */
    fun getScreenTextHierarchy(): String {
        val root = rootInActiveWindow ?: return "Screen is empty or inaccessible (enable ISHA Accessibility)."
        val sb = StringBuilder()
        val seen = mutableSetOf<String>()
        collectTextNodes(root, sb, seen, 0)
        val result = sb.toString().trim()
        return if (result.isEmpty()) "No readable text or messages found on current screen." else result
    }

    private fun collectTextNodes(
        node: AccessibilityNodeInfo?,
        sb: StringBuilder,
        seen: MutableSet<String>,
        depth: Int
    ) {
        if (node == null || depth > 30) return
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        val label = when {
            !text.isNullOrEmpty() && !desc.isNullOrEmpty() && text != desc -> "$text ($desc)"
            !text.isNullOrEmpty() -> text
            !desc.isNullOrEmpty() -> desc
            else -> null
        }
        if (!label.isNullOrEmpty()) {
            val key = label.lowercase()
            if (!seen.contains(key)) {
                seen.add(key)
                val isClickable = node.isClickable || (node.parent?.isClickable ?: false)
                if (isClickable) {
                    sb.appendLine("🔘 [Button] $label")
                } else {
                    sb.appendLine("📄 $label")
                }
            }
        }
        for (i in 0 until node.childCount) {
            collectTextNodes(node.getChild(i), sb, seen, depth + 1)
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun canInteractWithScreen(): Boolean {
        val power = getSystemService(android.os.PowerManager::class.java)
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        return power?.isInteractive == true && keyguard?.isKeyguardLocked == false
    }

    /** Reject stale controls when another app or a changed screen replaces the observed target. */
    private fun isCurrentScreenTarget(node: AccessibilityNodeInfo): Boolean {
        if (!canInteractWithScreen()) return false
        val observedText = node.text?.toString()
        val observedDescription = node.contentDescription?.toString()
        val observedId = node.viewIdResourceName
        if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled) return false
        if (observedText != node.text?.toString() || observedDescription != node.contentDescription?.toString() ||
            observedId != node.viewIdResourceName) return false
        val foreground = rootInActiveWindow ?: return false
        return node.packageName?.toString() == foreground.packageName?.toString() && node.windowId == foreground.windowId
    }

    private fun typeIntoNode(node: AccessibilityNodeInfo, text: String): Boolean {
        if (!isCurrentScreenTarget(node) || !node.isEditable || node.isPassword) return false
        node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun findAnyEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findAnyEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun findFocusedEditText(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        // 1. First pass: look specifically for focused + editable
        fun searchFocused(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isFocused && node.isEditable) return node
            for (i in 0 until node.childCount) {
                val found = searchFocused(node.getChild(i))
                if (found != null) return found
            }
            return null
        }
        val focused = searchFocused(root)
        if (focused != null) return focused

        // 2. Second pass fallback: any editable field
        return findAnyEditable(root)
    }

    /**
     * Click a node or traverse up to a clickable parent.
     * If Accessibility click fails, performs physical touch tap on screen coordinates.
     */
    fun clickNodeOrTap(node: AccessibilityNodeInfo?): Boolean {
        if (node == null || !isCurrentScreenTarget(node)) return false
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        val clicked = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
        if (clicked) return true

        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && rect.width() > 0 && rect.height() > 0) {
            return performTap(rect.exactCenterX(), rect.exactCenterY())
        }
        return false
    }

    /**
     * Recursively collects all text and content descriptions from a node hierarchy.
     */
    fun collectAllText(node: AccessibilityNodeInfo?, depth: Int = 0): String {
        if (node == null || depth > 25) return ""
        val sb = StringBuilder()
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        if (!text.isNullOrEmpty()) sb.append(text).append(" ")
        if (!desc.isNullOrEmpty() && desc != text) sb.append(desc).append(" ")
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                sb.append(collectAllText(child, depth + 1))
            }
        }
        return sb.toString()
    }

    /**
     * Finds autocomplete suggestion items in search dropdown.
     */
    fun findSuggestionNodes(
        root: AccessibilityNodeInfo?,
        queryLower: String,
        firstWord: String,
        depth: Int = 0
    ): List<AccessibilityNodeInfo> {
        if (root == null || depth > 25) return emptyList()
        val list = mutableListOf<AccessibilityNodeInfo>()
        val text = (root.text?.toString() ?: "").lowercase()
        val desc = (root.contentDescription?.toString() ?: "").lowercase()
        val resId = (root.viewIdResourceName?.toString() ?: "").lowercase()

        val isSuggestion = (resId.contains("suggestion") || resId.contains("autocomplete") || resId.contains("item") || resId.contains("title") || resId.contains("query")) &&
                (text.contains(firstWord) || desc.contains(firstWord) || text.contains(queryLower) || desc.contains(queryLower))

        if (isSuggestion && (root.isClickable || root.parent?.isClickable == true)) {
            list.add(root)
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i)
            if (child != null) {
                list.addAll(findSuggestionNodes(child, queryLower, firstWord, depth + 1))
            }
        }
        return list
    }

    /**
     * True Multi-Layer Hybrid Autonomous Search Engine:
     * 1. Perception Check: If search results are already rendered (from deep link), leaves screen untouched!
     * 2. If on home/feed screen: Finds the search bar (hints, resourceId, or coordinate) and clicks it.
     * 3. Types the search query into the focused or editable text field.
     * 4. Submits search via:
     *    - Autocomplete suggestion click
     *    - Search/Submit icon button click
     *    - Physical tap on the soft keyboard IME Search key at bottom-right (0.91w, 0.94h).
     */
    fun armAdaptiveSearch(
        query: String,
        searchHints: List<String>,
        appTag: String = "hybrid_search",
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        val clean = query.trim()
        if (clean.isBlank()) return

        val currentToken = ++hybridSearchToken
        var searchStep = 0 // 0: check or tap search bar, 1: type query, 2: submit search, 3: completed
        var isDone = false

        // Attempts scheduled at staggered intervals to handle app loading animations
        val delays = listOf(800L, 1600L, 2600L, 3800L, 5200L)
        delays.forEachIndexed { attemptIndex, delay ->
            hybridHandler.postDelayed({
                if (currentToken != hybridSearchToken || isDone) return@postDelayed
                val root = rootInActiveWindow ?: return@postDelayed

                val screenText = collectAllText(root).lowercase()
                val cleanLower = clean.lowercase()
                val queryFirstWord = cleanLower.split(" ").firstOrNull { it.length > 2 } ?: cleanLower

                // 1. Perception check: Check if query results are already rendered
                val hasResults = (screenText.contains("results for") || screenText.contains("results") ||
                        (screenText.contains(queryFirstWord) && (
                                screenText.contains("filter") || screenText.contains("sort") ||
                                screenText.contains("price") || screenText.contains("₹") ||
                                screenText.contains("delivered to") || screenText.contains("free delivery") ||
                                screenText.contains("add to cart") || screenText.contains("rating") ||
                                screenText.contains("reviews") || screenText.contains("delivery time")
                        )))

                if (hasResults && searchStep == 0) {
                    Log.i(TAG, "[$appTag] Hybrid perception: Results for \"$clean\" already rendered on screen! Skipping manual tap.")
                    isDone = true
                    onFinished?.invoke(true)
                    return@postDelayed
                }

                when (searchStep) {
                    0 -> {
                        // Check if an editable field is ALREADY focused
                        val focusedEdit = findFocusedEditText(root)
                        if (focusedEdit != null && focusedEdit.isEditable) {
                            typeIntoNode(focusedEdit, clean)
                            Log.i(TAG, "[$appTag] Search field already focused. Directly typed: \"$clean\"")
                            searchStep = 2 // Move to submit
                        } else {
                            val searchNode = findNode(root, searchHints)
                            if (searchNode != null) {
                                val clicked = clickNodeOrTap(searchNode)
                                Log.i(TAG, "[$appTag] Tapped search bar node: $clicked")
                                searchStep = 1
                            } else {
                                // Screen coordinate fallback for top search bar (12% height)
                                val dm = resources.displayMetrics
                                performTap(dm.widthPixels * 0.5f, dm.heightPixels * 0.12f)
                                Log.i(TAG, "[$appTag] Fallback tapped top search bar area at (0.5w, 0.12h)")
                                searchStep = 1
                            }
                        }
                    }

                    1 -> {
                        // After tapping search bar, locate active EditText and type query
                        val edit = findFocusedEditText(root) ?: findAnyEditable(root)
                        if (edit != null) {
                            typeIntoNode(edit, clean)
                            Log.i(TAG, "[$appTag] Typed \"$clean\" into active edit field")
                            searchStep = 2
                        } else {
                            if (attemptIndex >= 2) {
                                val dm = resources.displayMetrics
                                performTap(dm.widthPixels * 0.5f, dm.heightPixels * 0.12f)
                            }
                        }
                    }

                    2 -> {
                        // Submit search!
                        var submitted = false

                        // A. Check for matching suggestion in dropdown
                        val suggestions = findSuggestionNodes(root, cleanLower, queryFirstWord)
                        if (suggestions.isNotEmpty()) {
                            val targetSuggestion = suggestions.first()
                            if (clickNodeOrTap(targetSuggestion)) {
                                submitted = true
                                Log.i(TAG, "[$appTag] Submitted search by clicking suggestion item")
                            }
                        }

                        // B. Check for Search icon / Go button in action bar
                        if (!submitted) {
                            val submitHints = listOf("search", "icon_search", "query_search", "submit", "go")
                            val submitBtn = findNode(root, submitHints)
                            if (submitBtn != null && (submitBtn.isClickable || submitBtn.parent?.isClickable == true)) {
                                if (clickNodeOrTap(submitBtn)) {
                                    submitted = true
                                    Log.i(TAG, "[$appTag] Submitted search by clicking search button")
                                }
                            }
                        }

                        // C. Fallback: Tap bottom-right keyboard Search / Enter IME key
                        if (!submitted) {
                            val dm = resources.displayMetrics
                            performTap(dm.widthPixels * 0.91f, dm.heightPixels * 0.94f)
                            Log.i(TAG, "[$appTag] Submitted search via keyboard IME Enter key tap (0.91w, 0.94h)")
                            submitted = true
                        }

                        searchStep = 3
                        isDone = true
                        onFinished?.invoke(true)
                    }
                }
            }, delay)
        }
    }

    private fun isNodeOrParentClickable(node: AccessibilityNodeInfo?): Boolean {
        var curr = node
        var depth = 0
        while (curr != null && depth < 5) {
            if (curr.isClickable) return true
            curr = curr.parent
            depth++
        }
        return false
    }

    private fun findAllNodes(node: AccessibilityNodeInfo?, hints: List<String>, outList: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (node == null || depth > 30) return
        val label = (node.contentDescription?.toString() ?: node.text?.toString() ?: "").lowercase().trim()
        val resId = (node.viewIdResourceName?.toString() ?: "").lowercase()
        val isMatch = hints.any { hint ->
            val h = hint.lowercase().trim()
            if (h.isEmpty()) false
            else (label.isNotEmpty() && (label.contains(h) || (h.length > 3 && h.contains(label) && label.length > 2))) ||
                 (resId.isNotEmpty() && resId.contains(h))
        }
        if (isMatch) {
            outList.add(node)
        }
        for (i in 0 until node.childCount) {
            findAllNodes(node.getChild(i), hints, outList, depth + 1)
        }
    }

    private fun clickFirstMatch(root: AccessibilityNodeInfo, hints: List<String>): Boolean {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        findAllNodes(root, hints, matches)
        if (matches.isEmpty()) return false
        val bestMatch = matches.firstOrNull { isNodeOrParentClickable(it) } ?: matches.first()
        return clickNodeOrTap(bestMatch)
    }

    private fun findNode(node: AccessibilityNodeInfo?, hints: List<String>): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        findAllNodes(node, hints, matches)
        return matches.firstOrNull { isNodeOrParentClickable(it) } ?: matches.firstOrNull()
    }

    // ── Universal Panda HandsFree Mobile Agent Primitives ────────────────────

    fun performGlobalActionByKey(key: String): Boolean {
        return when (key.lowercase().trim()) {
            "lock", "lock_screen", "screen_lock" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else false
            }
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents", "recent_apps" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications", "notification_shade" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "power_dialog", "power_menu" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "screenshot", "take_screenshot" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                } else false
            }
            else -> false
        }
    }

    /**
     * Autonomous App Cache Clearing (Panda-Style):
     * Opens App Details -> Taps "Storage & cache" -> Taps "Clear cache".
     */
    fun armClearAppCache(pkgName: String) {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkgName")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch app details for $pkgName", e)
            return
        }

        // Multi-stage autonomous progression
        stepHandler.postDelayed({
            val root = rootInActiveWindow
            if (root != null) {
                clickFirstMatch(root, listOf("storage & cache", "storage", "स्टोरेज", "मेमोरी"))
            }
        }, 900)

        stepHandler.postDelayed({
            val root = rootInActiveWindow
            if (root != null) {
                clickFirstMatch(root, listOf("clear cache", "कैश साफ़ करें", "empty cache"))
            }
        }, 1800)
    }

    /**
     * Autonomous App Uninstallation (Panda-Style):
     * Opens uninstall dialog or App Details -> Taps Uninstall -> Confirms OK.
     */
    fun armUninstallApp(pkgName: String) {
        val intent = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.parse("package:$pkgName")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(intent)
            pendingAutoUninstall = true
            stepHandler.postDelayed({
                val root = rootInActiveWindow
                if (root != null) {
                    clickFirstMatch(root, UNINSTALL_HINTS)
                }
            }, 1000)
        } catch (_: Exception) {}
    }

    /**
     * Autonomous Play Store App Installation (Panda-Style):
     * Supports:
     * - "top": Installs first matching result.
     * - "lowest_mb": Scans top 10 results, extracts MB sizes, and installs the smallest app.
     * - "highest_rated": Installs highest rated visible app.
     */
    fun armPlayStoreInstall(query: String, criteria: String = "top") {
        val cleanQuery = query.trim().lowercase()
        val knownPackages = mapOf(
            "whatsapp" to "com.whatsapp",
            "whatsapp business" to "com.whatsapp.w4b",
            "instagram" to "com.instagram.android",
            "telegram" to "org.telegram.messenger",
            "snapchat" to "com.snapchat.android",
            "facebook" to "com.facebook.katana",
            "messenger" to "com.facebook.orca",
            "youtube" to "com.google.android.youtube",
            "chrome" to "com.android.chrome",
            "spotify" to "com.spotify.music",
            "truecaller" to "com.truecaller",
            "zomato" to "com.application.zomato",
            "swiggy" to "in.swiggy.android",
            "paytm" to "net.one97.paytm",
            "phonepe" to "com.phonepe.app",
            "gpay" to "com.google.android.apps.nfc.payment",
            "google pay" to "com.google.android.apps.nfc.payment"
        )

        val directPkg = knownPackages[cleanQuery]
        val uri = if (directPkg != null) {
            Uri.parse("market://details?id=$directPkg")
        } else {
            Uri.parse("market://search?q=" + URLEncoder.encode(query, "UTF-8"))
        }

        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.android.vending")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
        } catch (_: Exception) {
            val webUri = if (directPkg != null) {
                Uri.parse("https://play.google.com/store/apps/details?id=$directPkg")
            } else {
                Uri.parse("https://play.google.com/store/search?q=" + URLEncoder.encode(query, "UTF-8"))
            }
            startActivity(Intent(Intent.ACTION_VIEW, webUri).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK })
        }

        val delays = listOf(1400L, 2500L, 3800L)
        delays.forEach { delay ->
            stepHandler.postDelayed({
                val root = rootInActiveWindow
                if (root != null) {
                    if (criteria.contains("lowest", ignoreCase = true) || criteria.contains("kam", ignoreCase = true) || criteria.contains("small", ignoreCase = true)) {
                        if (clickSmallestMbApp(root)) {
                            Log.i(TAG, "Lowest MB app clicked at ${delay}ms")
                        }
                    } else {
                        val installButtons = listOf("install", "get", "इंस्टॉल करें", "डाउनलोड करें")
                        if (clickFirstMatch(root, installButtons)) {
                            Log.i(TAG, "Play store install button clicked at ${delay}ms")
                        }
                    }
                }
            }, delay)
        }
    }

    private fun clickSmallestMbApp(root: AccessibilityNodeInfo): Boolean {
        // Collect candidate cards with size info
        val mbRegex = Regex("""([0-9]+(\.[0-9]+)?)\s*(MB|GB|KB)""", RegexOption.IGNORE_CASE)
        val candidateNodes = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectNodesWithSize(root, mbRegex, candidateNodes)

        if (candidateNodes.isNotEmpty()) {
            val smallest = candidateNodes.minByOrNull { it.second }
            if (smallest != null) {
                // Find install button near this node or click the smallest item card
                val card = smallest.first
                var clickTarget: AccessibilityNodeInfo? = card
                while (clickTarget != null && !clickTarget.isClickable) clickTarget = clickTarget.parent
                val clicked = clickTarget?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
                if (clicked) return true

                val rect = android.graphics.Rect()
                card.getBoundsInScreen(rect)
                if (!rect.isEmpty) return performTap(rect.exactCenterX(), rect.exactCenterY())
            }
        }
        // Fallback: click first install button
        return clickFirstMatch(root, listOf("install", "get", "इंस्टॉल करें"))
    }

    private fun collectNodesWithSize(
        node: AccessibilityNodeInfo?,
        regex: Regex,
        results: MutableList<Pair<AccessibilityNodeInfo, Double>>
    ) {
        if (node == null) return
        val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "")
        val match = regex.find(text)
        if (match != null) {
            val value = match.groupValues[1].toDoubleOrNull() ?: 999.0
            val unit = match.groupValues[3].uppercase()
            val sizeMb = when (unit) {
                "KB" -> value / 1024.0
                "GB" -> value * 1024.0
                else -> value
            }
            results.add(Pair(node, sizeMb))
        }
        for (i in 0 until node.childCount) {
            collectNodesWithSize(node.getChild(i), regex, results)
        }
    }

    /**
     * Autonomous Dark Mode Toggle (Panda-Style):
     * Opens Display Settings -> Automatically toggles "Dark theme" / "Dark mode".
     */
    fun armToggleDarkMode(enable: Boolean): Boolean {
        val intent = Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try { startActivity(intent) } catch (_: Exception) {}
        val delays = listOf(800L, 1600L, 2600L)
        delays.forEach { delay ->
            stepHandler.postDelayed({
                val root = rootInActiveWindow
                if (root != null) {
                    val darkModeHints = listOf("dark theme", "dark mode", "night mode", "डार्क थीम", "डार्क मोड")
                    findAndToggleSwitch(darkModeHints, enable)
                }
            }, delay)
        }
        return true
    }

    /**
     * Visual Reflection Agent:
     * Scans active screen hierarchy for interrupting popups, ads, rating banners,
     * or consent sheets and autonomously dismisses them.
     */
    fun dismissInterruptingDialogsOrAds(
        fallbackToBack: Boolean = true,
        targetRoot: AccessibilityNodeInfo? = null
    ): Pair<Boolean, String> {
        val root = targetRoot ?: rootInActiveWindow ?: return if (fallbackToBack) {
            val backed = performGlobalAction(GLOBAL_ACTION_BACK)
            Pair(backed, if (backed) "Screen window root absent, sent system BACK key" else "Failed to access screen window")
        } else Pair(false, "No active screen window")

        val pkg = root.packageName?.toString().orEmpty()
        if (pkg == applicationContext.packageName || pkg == "com.isha.assistant" || pkg == "com.aura.assistant") {
            return Pair(false, "Skipped self-window dismissal ($pkg)")
        }

        // 1. Direct node match on text, contentDescription, or resource-id
        val targetNode = findInterruptingNode(root)
        if (targetNode != null) {
            val label = targetNode.text?.toString() ?: targetNode.contentDescription?.toString() ?: targetNode.viewIdResourceName ?: "dismiss button"
            val clicked = clickNodeOrTap(targetNode)
            if (clicked) {
                Log.i(TAG, "dismissInterruptingDialogsOrAds: Clicked '$label'")
                return Pair(true, "Popup/Ad dismissed by clicking '$label'")
            }
        }

        // 2. Fallback to system BACK if requested
        if (fallbackToBack) {
            val backed = performGlobalAction(GLOBAL_ACTION_BACK)
            Log.i(TAG, "dismissInterruptingDialogsOrAds: Executed fallback system BACK: $backed")
            return Pair(backed, if (backed) "Popup/Ad dismissed via system BACK gesture" else "No popup or dismiss target detected")
        }

        return Pair(false, "No interrupting popup or dismiss target detected on screen")
    }

    private fun isShortDialogHintMatch(rawLabel: String): Boolean {
        if (rawLabel.isEmpty() || rawLabel.length > 45) return false
        if (rawLabel == "x" || rawLabel == "×" || rawLabel == "✕" || rawLabel == "✖") return true
        return INTERRUPTING_DIALOG_HINTS.any { hint ->
            rawLabel == hint || Regex("""\b${Regex.escape(hint)}\b""").containsMatchIn(rawLabel)
        }
    }

    private fun findInterruptingNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = (node.text?.toString() ?: "").lowercase().trim()
        val desc = (node.contentDescription?.toString() ?: "").lowercase().trim()
        val resId = (node.viewIdResourceName?.toString() ?: "").lowercase().trim()

        if (isShortDialogHintMatch(text) || isShortDialogHintMatch(desc)) {
            return node
        }
        if (resId.isNotEmpty() && CLOSE_RESOURCE_HINTS.any { resId.contains(it) }) {
            return node
        }

        for (i in 0 until node.childCount) {
            val match = findInterruptingNode(node.getChild(i))
            if (match != null) return match
        }
        return null
    }

    private fun extractVisibleCallerNameFromTree(root: AccessibilityNodeInfo?, ringingNumber: String): String? {
        if (root == null) return null
        val targetLast10 = ringingNumber.filter(Char::isDigit).takeLast(10)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var numberMatched = targetLast10.isEmpty()
        var namedIdCandidate: String? = null
        var fallbackCandidate: String? = null
        val ignoredDialerUi = setOf(
            "swipe to answer", "slide to answer", "add call", "send message",
            "remind me", "bluetooth", "speaker", "keypad", "record", "extra volume",
            "incoming call", "video call", "voice call", "calling", "end call",
            "verified caller", "spam risk", "potential spam", "powered by truecaller"
        )
        while (queue.isNotEmpty() && visited++ < 90) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.trim().orEmpty()
            val id = node.viewIdResourceName.orEmpty().substringAfterLast('/').lowercase()
            if (text.isNotBlank()) {
                val nodeDigits = text.filter(Char::isDigit)
                if (targetLast10.length >= 7 && (nodeDigits == targetLast10 || nodeDigits.endsWith(targetLast10) ||
                        com.aura.assistant.ai.IshaCallerLookupEngine.normalize(text) == ringingNumber)) {
                    numberMatched = true
                }
                val lowerText = text.lowercase()
                val looksUiChrome = ignoredDialerUi.any { lowerText.contains(it) }
                if (!looksUiChrome && com.aura.assistant.ai.IshaCallerVault.isValidCallerName(text)) {
                    if (namedIdCandidate == null && ("name" in id || "caller" in id || "title" in id || id == "primary")) {
                        namedIdCandidate = text
                    } else if (fallbackCandidate == null && id.isEmpty()) {
                        fallbackCandidate = text
                    }
                }
            }
            if (numberMatched && namedIdCandidate != null) return namedIdCandidate
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return namedIdCandidate ?: if (numberMatched) fallbackCandidate else null
    }
}

/** Backward compatibility subclass for AuraAccessibilityService */
class AuraAccessibilityService : IshaAccessibilityService() {
    companion object {
        var instance: IshaAccessibilityService?
            get() = IshaAccessibilityService.instance
            set(value) { IshaAccessibilityService.instance = value }
        const val ACTION_PLAN_DONE = IshaAccessibilityService.ACTION_PLAN_DONE
        const val EXTRA_PLAN_TAG = IshaAccessibilityService.EXTRA_PLAN_TAG
        const val EXTRA_SUCCESS = IshaAccessibilityService.EXTRA_SUCCESS
    }
}


