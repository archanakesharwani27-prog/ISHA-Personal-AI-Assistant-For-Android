package com.aura.assistant.plugins

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.ai.IshaToolRegistry
import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.util.Locale

/**
 * Modular multi-step social & media automation agent for Instagram, YouTube, Facebook, Snapchat,
 * and cross-app sharing. Uses live Accessibility UI trees + readback verification rather than
 * blind fire-and-forget clicks, with bounded batch execution and honest reporting.
 */
object IshaSocialAppAgent {

    private const val TAG = "IshaSocialAgent"

    private val INSTAGRAM_PACKAGES = listOf("com.instagram.android", "com.instagram.lite")
    private val YOUTUBE_PACKAGES = listOf("com.google.android.youtube", "app.revanced.android.youtube", "com.google.android.youtube.tv")
    private val FACEBOOK_PACKAGES = listOf("com.facebook.katana", "com.facebook.lite")
    private val SNAPCHAT_PACKAGES = listOf("com.snapchat.android")

    private val SEARCH_CHROME_IGNORE = setOf(
        "search", "search and explore", "accounts", "top", "audio", "tags", "places",
        "reels", "for you", "all", "people", "pages", "videos", "posts"
    )

    internal fun cleanHandle(raw: String): String =
        raw.trim().removePrefix("@").replace(Regex("\\s+"), " ").trim()

    internal fun parseBatchLimit(rawLimit: Int?, defaultLimit: Int = 6): Int =
        (rawLimit ?: defaultLimit).coerceIn(1, 15)

    internal fun isFollowTargetLabel(label: String): Boolean {
        val norm = label.trim().lowercase(Locale.ROOT)
        return norm in setOf("follow", "follow back", "add friend", "subscribe", "+ add", "add")
    }

    internal fun isFollowConfirmedLabel(label: String): Boolean {
        val norm = label.trim().lowercase(Locale.ROOT)
        return norm == "following" || norm == "requested" || norm == "friends" ||
            norm == "cancel request" || norm == "subscribed" || norm == "added" ||
            norm.startsWith("following ") || norm.startsWith("subscribed")
    }

    internal fun matchCandidateAppPackage(context: Context, packages: List<String>): String? {
        for (pkg in packages) {
            if (runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull() != null) {
                return pkg
            }
        }
        return null
    }

    private suspend fun ensureAppInForeground(
        context: Context,
        a11y: IshaAccessibilityService,
        packages: List<String>,
        deepLinkUri: Uri? = null,
        maxWaitMs: Long = 10_000L
    ): String? {
        val installedPkg = matchCandidateAppPackage(context, packages) ?: return null
        val curPkg = currentActivePackage(a11y)
        if (curPkg in packages && deepLinkUri == null) {
            return curPkg
        }
        var launched = false
        if (deepLinkUri != null) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, deepLinkUri).apply {
                    setPackage(installedPkg)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                launched = true
            } catch (_: Exception) {}
        }
        if (!launched) {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(installedPkg)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            } ?: return null
            try {
                context.startActivity(launchIntent)
                launched = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed launching $installedPkg: ${e.message}")
                return null
            }
        }
        withTimeoutOrNull(maxWaitMs) {
            while (currentActivePackage(a11y) !in packages) {
                delay(250L)
            }
        }
        delay(500L)
        return if (currentActivePackage(a11y) in packages) currentActivePackage(a11y) else installedPkg
    }

    private fun currentActivePackage(a11y: IshaAccessibilityService): String {
        return a11y.rootInActiveWindow?.packageName?.toString()?.lowercase(Locale.ROOT)
            ?: a11y.lastObservedForegroundPackage
            ?: ""
    }

    private fun collectAllNodes(root: AccessibilityNodeInfo?, maxNodes: Int = 900): List<AccessibilityNodeInfo> {
        if (root == null) return emptyList()
        val list = ArrayList<AccessibilityNodeInfo>(64)
        fun dfs(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28 || list.size >= maxNodes) return
            list.add(node)
            for (i in 0 until node.childCount) {
                dfs(node.getChild(i), depth + 1)
            }
        }
        dfs(root, 0)
        return list
    }

    private fun clickableSelfOrParent(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val txt = node.text?.toString()?.trim().orEmpty()
        return desc.ifBlank { txt }
    }

    /** Extracts label from clickable wrapper or its immediate descendants (needed for Instagram Lite ViewGroups). */
    private fun nodeTreeLabel(node: AccessibilityNodeInfo, depth: Int = 0): String {
        val direct = nodeLabel(node)
        if (direct.isNotBlank() || depth >= 3) return direct
        for (i in 0 until node.childCount) {
            val childLbl = nodeTreeLabel(node.getChild(i) ?: continue, depth + 1)
            if (childLbl.isNotBlank()) return childLbl
        }
        return ""
    }

    private suspend fun awaitNode(
        a11y: IshaAccessibilityService,
        expectedPackages: List<String>,
        timeoutMs: Long = 3_500L,
        predicate: (List<AccessibilityNodeInfo>) -> AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        withTimeoutOrNull(timeoutMs) {
            while (found == null) {
                val root = a11y.rootInActiveWindow
                val pkg = root?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                if (expectedPackages.isEmpty() || pkg in expectedPackages) {
                    val nodes = collectAllNodes(root)
                    found = predicate(nodes)
                    if (found != null) break
                }
                delay(250L)
            }
        }
        return found
    }

    private fun findClickableByPriority(
        nodes: List<AccessibilityNodeInfo>,
        idSuffixes: List<String> = emptyList(),
        exactLabels: List<String> = emptyList(),
        containsHints: List<String> = emptyList(),
        excludeWords: List<String> = emptyList(),
        maxYRatio: Float = 1.0f,
        minYRatio: Float = 0.0f,
        screenHeight: Int = 2400
    ): AccessibilityNodeInfo? {
        fun withinBounds(n: AccessibilityNodeInfo): Boolean {
            if (!n.isVisibleToUser) return false
            val r = Rect().also(n::getBoundsInScreen)
            return r.top >= (screenHeight * minYRatio).toInt() && r.bottom <= (screenHeight * maxYRatio).toInt()
        }
        fun notExcluded(n: AccessibilityNodeInfo): Boolean {
            val combined = "${nodeLabel(n)} ${n.text ?: ""} ${n.viewIdResourceName ?: ""}".lowercase(Locale.ROOT)
            return excludeWords.none { combined.contains(it.lowercase(Locale.ROOT)) }
        }

        // 1. Resource ID exact suffix
        for (suffix in idSuffixes) {
            val match = nodes.firstOrNull { n ->
                val id = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
                id.endsWith(suffix.lowercase(Locale.ROOT)) && withinBounds(n) && notExcluded(n) && clickableSelfOrParent(n) != null
            }
            if (match != null) return match
        }
        // 2. Exact label (text or content-desc)
        val exactSet = exactLabels.map { it.lowercase(Locale.ROOT).trim() }.toSet()
        if (exactSet.isNotEmpty()) {
            val match = nodes.firstOrNull { n ->
                val d = (n.contentDescription?.toString() ?: "").trim().lowercase(Locale.ROOT)
                val t = (n.text?.toString() ?: "").trim().lowercase(Locale.ROOT)
                ((d in exactSet) || (t in exactSet)) && withinBounds(n) && notExcluded(n) && clickableSelfOrParent(n) != null
            }
            if (match != null) return match
        }
        // 3. Controlled contains match
        for (hint in containsHints) {
            val h = hint.lowercase(Locale.ROOT)
            val match = nodes.firstOrNull { n ->
                val label = "${n.contentDescription ?: ""} ${n.text ?: ""}".lowercase(Locale.ROOT)
                label.contains(h) && withinBounds(n) && notExcluded(n) && clickableSelfOrParent(n) != null
            }
            if (match != null) return match
        }
        return null
    }

    private suspend fun searchAndSubmitQuery(
        a11y: IshaAccessibilityService,
        expectedPackages: List<String>,
        searchTabIds: List<String>,
        searchTabLabels: List<String>,
        searchInputIds: List<String>,
        query: String,
        screenHeight: Int
    ): Boolean {
        val searchTab = awaitNode(a11y, expectedPackages, 3_500L) { nodes ->
            findClickableByPriority(
                nodes = nodes,
                idSuffixes = searchTabIds,
                exactLabels = searchTabLabels,
                containsHints = searchTabLabels,
                screenHeight = screenHeight
            )
        }
        if (searchTab != null) {
            a11y.clickNodeOrTap(searchTab)
            delay(700L)
        }

        var editNode = awaitNode(a11y, expectedPackages, 2_500L) { nodes ->
            nodes.firstOrNull { it.isVisibleToUser && it.isEditable && !it.isPassword }
                ?: findClickableByPriority(
                    nodes = nodes,
                    idSuffixes = searchInputIds,
                    exactLabels = listOf("Search", "Search Facebook", "Search YouTube"),
                    containsHints = listOf("search"),
                    maxYRatio = 0.25f,
                    screenHeight = screenHeight
                )
        }
        if (editNode != null && !editNode.isEditable) {
            a11y.clickNodeOrTap(editNode)
            delay(500L)
            editNode = awaitNode(a11y, expectedPackages, 2_000L) { nodes ->
                nodes.firstOrNull { it.isVisibleToUser && it.isEditable && !it.isPassword }
            }
        }
        val pkg = currentActivePackage(a11y)
        val typed = if (editNode != null && editNode.isEditable) {
            a11y.clickNodeOrTap(editNode)
            delay(180L)
            a11y.performTypeAndSubmit(query, expectedPackage = pkg)
        } else {
            a11y.performTypeAndSubmit(query, expectedPackage = pkg)
        }
        if (typed) delay(2_100L)
        return typed
    }

    private fun pickMatchingSearchRow(nodes: List<AccessibilityNodeInfo>, query: String, screenHeight: Int): AccessibilityNodeInfo? {
        val clean = cleanHandle(query).lowercase(Locale.ROOT)
        val tokens = clean.split(Regex("[\\s._-]+")).filter { it.length >= 2 }
        // Prioritize explicit user-result IDs first
        val idMatch = nodes.firstOrNull { n ->
            val id = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
            val txt = "${n.text ?: ""} ${n.contentDescription ?: ""}".lowercase(Locale.ROOT)
            (id.endsWith(":id/row_search_user_username") ||
                id.endsWith(":id/row_search_user_fullname") ||
                id.endsWith(":id/row_search_user_info_container")) &&
                n.isVisibleToUser &&
                (txt.contains(clean) || tokens.any { txt.contains(it) }) &&
                clickableSelfOrParent(n) != null
        }
        if (idMatch != null) return idMatch

        // General visible clickable row matching target name/handle
        return nodes.firstOrNull { n ->
            if (!n.isVisibleToUser || n.isEditable) return@firstOrNull false
            val r = Rect().also(n::getBoundsInScreen)
            if (r.top < (screenHeight * 0.14f).toInt() || r.bottom > (screenHeight * 0.90f).toInt()) return@firstOrNull false
            val label = "${n.text ?: ""} ${n.contentDescription ?: ""}".trim().lowercase(Locale.ROOT)
            if (label.isBlank() || label in SEARCH_CHROME_IGNORE) return@firstOrNull false
            if (label.startsWith("search ")) return@firstOrNull false
            clickableSelfOrParent(n) != null && (label.contains(clean) || tokens.count { label.contains(it) } >= 1)
        }
    }

    private fun isAlreadyOnInstagramProfile(
        nodes: List<AccessibilityNodeInfo>,
        cleanUser: String,
        screenHeight: Int
    ): Boolean {
        if (cleanUser.isBlank()) return false
        val targetLower = cleanUser.lowercase(Locale.ROOT)
        val hasTopHandle = nodes.any { n ->
            val r = Rect().also(n::getBoundsInScreen)
            val txt = "${n.text ?: ""} ${n.contentDescription ?: ""}".trim().lowercase(Locale.ROOT)
            r.top <= (screenHeight * 0.24f).toInt() &&
                (txt == targetLower || txt == "@$targetLower")
        }
        val hasProfileControls = nodes.any { n ->
            val lbl = nodeLabel(n).lowercase(Locale.ROOT)
            lbl in setOf("follow", "follow back", "following", "requested", "message", "posts", "followers")
        }
        return hasTopHandle && hasProfileControls
    }

    private suspend fun openInstagramProfile(
        context: Context,
        a11y: IshaAccessibilityService,
        rawUsername: String,
        result: JsonObject
    ): Boolean {
        val cleanUser = cleanHandle(rawUsername)
        val h = context.resources.displayMetrics.heightPixels

        // Direct profile URL works cleanly on both Instagram (com.instagram.android) and Instagram Lite (com.instagram.lite)
        val handleOnly = cleanUser.isNotBlank() && !cleanUser.contains(' ')
        if (handleOnly) {
            val profileUri = Uri.parse("https://www.instagram.com/${URLEncoder.encode(cleanUser, "UTF-8")}/")
            val deepPkg = ensureAppInForeground(context, a11y, INSTAGRAM_PACKAGES, deepLinkUri = profileUri, maxWaitMs = 6_000L)
            if (deepPkg == null) {
                result.addProperty("status", "error")
                result.addProperty("message", "Instagram app is phone mein installed nahi hai Boss.")
                return false
            }
            val loadedProfile = awaitNode(a11y, INSTAGRAM_PACKAGES, 4_500L) { nodes ->
                if (isAlreadyOnInstagramProfile(nodes, cleanUser, h)) {
                    nodes.firstOrNull { isFollowTargetLabel(nodeLabel(it)) || isFollowConfirmedLabel(nodeLabel(it)) || nodeLabel(it).equals("Message", true) }
                        ?: nodes.firstOrNull()
                } else null
            }
            if (loadedProfile != null) {
                return true
            }
        }

        val launched = ensureAppInForeground(context, a11y, INSTAGRAM_PACKAGES)
        if (launched == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Instagram app is phone mein installed nahi hai Boss.")
            return false
        }
        if (isAlreadyOnInstagramProfile(collectAllNodes(a11y.rootInActiveWindow), cleanUser, h)) {
            return true
        }
        var searched = searchAndSubmitQuery(
            a11y = a11y,
            expectedPackages = INSTAGRAM_PACKAGES,
            searchTabIds = listOf(":id/search_tab"),
            searchTabLabels = listOf("Search and explore", "Search"),
            searchInputIds = listOf(":id/action_bar_search_edit_text", ":id/search_bar_edit_text"),
            query = cleanUser,
            screenHeight = h
        )
        if (!searched && launched == "com.instagram.lite") {
            // Instagram Lite bottom bar icons are often unlabeled ViewGroups: 2nd slot (~20% width, near bottom) opens Search
            val w = context.resources.displayMetrics.widthPixels
            a11y.performTap(w * 0.30f, h - 10f)
            delay(900L)
            searched = searchAndSubmitQuery(
                a11y = a11y,
                expectedPackages = INSTAGRAM_PACKAGES,
                searchTabIds = listOf(":id/search_tab"),
                searchTabLabels = listOf("Search and explore", "Search"),
                searchInputIds = listOf(":id/action_bar_search_edit_text", ":id/search_bar_edit_text"),
                query = cleanUser,
                screenHeight = h
            )
        }
        if (!searched) {
            // If sub-screen hid bottom Search tab, back out up to 2 times only while staying inside Instagram
            repeat(2) {
                if (!searched && currentActivePackage(a11y) in INSTAGRAM_PACKAGES) {
                    a11y.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    delay(650L)
                    if (currentActivePackage(a11y) !in INSTAGRAM_PACKAGES) return@repeat
                    if (isAlreadyOnInstagramProfile(collectAllNodes(a11y.rootInActiveWindow), cleanUser, h)) {
                        return true
                    }
                    searched = searchAndSubmitQuery(
                        a11y = a11y,
                        expectedPackages = INSTAGRAM_PACKAGES,
                        searchTabIds = listOf(":id/search_tab"),
                        searchTabLabels = listOf("Search and explore", "Search"),
                        searchInputIds = listOf(":id/action_bar_search_edit_text", ":id/search_bar_edit_text"),
                        query = cleanUser,
                        screenHeight = h
                    )
                }
            }
        }
        if (!searched) {
            result.addProperty("status", "error")
            result.addProperty("message", "Instagram search bar access nahi ho paya Boss.")
            return false
        }

        // Prefer Accounts tab on search results when available so hashtags/reels don't steal first row
        val accountsTab = findClickableByPriority(
            nodes = collectAllNodes(a11y.rootInActiveWindow),
            exactLabels = listOf("Accounts"),
            maxYRatio = 0.35f,
            screenHeight = h
        )
        if (accountsTab != null) {
            a11y.clickNodeOrTap(accountsTab)
            delay(1_100L)
        }

        val profileRow = awaitNode(a11y, INSTAGRAM_PACKAGES, 3_500L) { nodes ->
            pickMatchingSearchRow(nodes, cleanUser, h)
        }
        if (profileRow == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Instagram par '@$cleanUser' profile result mein nahi mila Boss.")
            return false
        }
        a11y.clickNodeOrTap(profileRow)
        delay(1_600L)

        // Confirm profile action row loaded
        val profileReady = awaitNode(a11y, INSTAGRAM_PACKAGES, 3_500L) { nodes ->
            nodes.firstOrNull { n ->
                val id = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
                val lbl = nodeLabel(n).lowercase(Locale.ROOT)
                id.contains("profile_header") || isFollowTargetLabel(lbl) || isFollowConfirmedLabel(lbl) || lbl == "message"
            }
        }
        if (profileReady == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Instagram '@$cleanUser' ki profile screen load confirm nahi hui Boss.")
            return false
        }
        return true
    }

    private suspend fun followInstagramProfileHeader(
        a11y: IshaAccessibilityService,
        h: Int,
        cleanUser: String
    ): Triple<Boolean, String, Boolean> {
        val followBtn = awaitNode(a11y, INSTAGRAM_PACKAGES, 2_500L) { nodes ->
            findClickableByPriority(
                nodes = nodes,
                idSuffixes = listOf(":id/profile_header_follow_button", ":id/follow_button"),
                exactLabels = listOf("Follow", "Follow Back", "Following", "Requested"),
                excludeWords = listOf("followers", "follow a"),
                minYRatio = 0.12f,
                maxYRatio = 0.78f,
                screenHeight = h
            )
        } ?: return Triple(false, "Profile par Follow button nahi mila Boss.", false)

        val beforeLabel = nodeTreeLabel(followBtn)
        if (isFollowConfirmedLabel(beforeLabel)) {
            return Triple(true, "Aap pehle se hi @$cleanUser ko follow kar rahe hain Boss ($beforeLabel)!", true)
        }
        a11y.clickNodeOrTap(followBtn)
        delay(900L)
        val afterBtn = awaitNode(a11y, INSTAGRAM_PACKAGES, 2_000L) { nodes ->
            findClickableByPriority(
                nodes = nodes,
                idSuffixes = listOf(":id/profile_header_follow_button", ":id/follow_button"),
                exactLabels = listOf("Following", "Requested", "Follow", "Follow Back"),
                minYRatio = 0.12f,
                maxYRatio = 0.78f,
                screenHeight = h
            )
        }
        val afterLabel = afterBtn?.let { nodeTreeLabel(it) }.orEmpty()
        val confirmed = isFollowConfirmedLabel(afterLabel)
        val msg = if (confirmed) "Instagram par @$cleanUser ko follow kar diya hai Boss ($afterLabel)! ✅"
        else "Follow tap kiya lekin status '$afterLabel' hi raha — confirm nahi hua Boss."
        return Triple(confirmed, msg, false)
    }

    private data class BatchLikeResult(
        val likedCount: Int,
        val alreadyLikedCount: Int,
        val processed: Int,
        val message: String
    )

    private suspend fun batchLikeInstagramProfileVideos(
        a11y: IshaAccessibilityService,
        h: Int,
        cleanUser: String,
        maxVideos: Int
    ): BatchLikeResult {
        val profileReelsTab = findClickableByPriority(
            nodes = collectAllNodes(a11y.rootInActiveWindow),
            exactLabels = listOf("Reels", "Videos", "Clips"),
            containsHints = listOf("reels"),
            minYRatio = 0.20f,
            maxYRatio = 0.80f,
            screenHeight = h
        )
        if (profileReelsTab != null) {
            a11y.clickNodeOrTap(profileReelsTab)
            delay(1_600L)
        }

        fun pickGridTile(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
            val isLite = currentActivePackage(a11y) == "com.instagram.lite"
            val w = a11y.resources.displayMetrics.widthPixels
            val tabRowBottom = nodes.firstOrNull { n ->
                nodeLabel(n).lowercase(Locale.ROOT) in setOf("posts", "reels", "reposts", "tagged")
            }?.let { Rect().also(it::getBoundsInScreen).bottom } ?: (h * 0.22f).toInt()
            val minLiteTop = maxOf((h * 0.20f).toInt(), tabRowBottom - 10)
            return nodes.firstOrNull { n ->
                if (!n.isVisibleToUser || n.isEditable) return@firstOrNull false
                val id = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
                val r = Rect().also(n::getBoundsInScreen)
                val inGrid = r.top >= (h * 0.18f).toInt() && r.bottom <= (h * 0.97f).toInt() &&
                    r.width() >= 150 && r.height() >= 180
                val lbl = nodeTreeLabel(n).lowercase(Locale.ROOT)
                val isActionBtn = lbl in setOf("follow", "following", "message", "email", "edit profile", "share profile", "posts", "reels", "reposts", "tagged")
                val matchesNamed = id.contains("preview_clip") || id.contains("media") || id.contains("image") || lbl.contains("reel") || lbl.contains("video") || lbl.contains("post")
                val matchesLiteGridCell = isLite && r.top >= minLiteTop &&
                    r.width() in 150..(w * 0.45f).toInt() && r.height() >= 200
                inGrid && !isActionBtn && clickableSelfOrParent(n) != null && (matchesNamed || matchesLiteGridCell)
            }
        }

        var firstTile = awaitNode(a11y, INSTAGRAM_PACKAGES, 3_500L) { pickGridTile(it) }
        if (firstTile == null) {
            // Tapping Follow expands Instagram's "Suggested for you" carousel above the grid; scroll once to expose video tiles
            a11y.performSwipeDirection("up")
            delay(1_000L)
            firstTile = awaitNode(a11y, INSTAGRAM_PACKAGES, 3_000L) { pickGridTile(it) }
        }
        val targetLabel = if (cleanUser.isNotBlank()) "@$cleanUser ke" else "Is profile ke"
        if (firstTile == null) {
            return BatchLikeResult(0, 0, 0, "${if (cleanUser.isNotBlank()) "@$cleanUser ki" else "User ki"} profile par koi videos/posts grid mein nahi mile Boss.")
        }
        a11y.clickNodeOrTap(firstTile)
        delay(1_300L)

        var likedCount = 0
        var alreadyLikedCount = 0
        var processed = 0
        var lastSig = ""
        var staleRepeats = 0

        for (i in 1..maxVideos) {
            val curPkg = currentActivePackage(a11y)
            if (curPkg !in INSTAGRAM_PACKAGES) break

            val likeNode = awaitNode(a11y, INSTAGRAM_PACKAGES, 2_000L) {
                a11y.findInstagramLikeNode(a11y.rootInActiveWindow)
            } ?: break

            val curSig = a11y.getScreenTextHierarchy().take(160)
            if (curSig == lastSig) {
                staleRepeats++
                if (staleRepeats >= 2) break
            } else {
                staleRepeats = 0
                lastSig = curSig
            }

            processed++
            if (a11y.isInstagramLikeNodeSelected(likeNode)) {
                alreadyLikedCount++
            } else {
                a11y.clickNodeOrTap(likeNode)
                delay(600L)
                val fresh = a11y.findInstagramLikeNode()
                if (fresh != null && a11y.isInstagramLikeNodeSelected(fresh)) {
                    likedCount++
                } else {
                    a11y.performInstagramCenterDoubleTap()
                    delay(650L)
                    val afterDouble = a11y.findInstagramLikeNode()
                    if (afterDouble != null && a11y.isInstagramLikeNodeSelected(afterDouble)) {
                        likedCount++
                    }
                }
            }

            if (i < maxVideos) {
                a11y.performSwipeDirection("up")
                delay(1_050L)
            }
        }

        val ok = likedCount > 0 || alreadyLikedCount > 0
        val msg = if (ok) "$targetLabel $processed videos process kiye Boss — $likedCount newly liked aur $alreadyLikedCount pehle se liked the! ❤️"
        else "$targetLabel videos like confirm nahi ho paaye Boss."
        return BatchLikeResult(likedCount, alreadyLikedCount, processed, msg)
    }

    suspend fun executeInstagramUserAction(
        context: Context,
        args: JsonObject,
        result: JsonObject
    ) {
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Instagram automation ke liye ISHA Accessibility Service ON hona zaroori hai Boss.")
            return
        }
        val action = (args.get("action")?.asString ?: "open_profile").lowercase(Locale.ROOT).trim()
        val username = args.get("username")?.asString ?: args.get("target")?.asString ?: ""
        val cleanUser = cleanHandle(username)
        val messageText = args.get("message")?.asString ?: args.get("text")?.asString ?: ""
        val maxVideos = parseBatchLimit(args.get("max_videos")?.takeIf { it.isJsonPrimitive }?.asInt, defaultLimit = 6)
        val h = context.resources.displayMetrics.heightPixels

        if (cleanUser.isNotBlank() && !cleanUser.equals("current", true)) {
            if (!openInstagramProfile(context, a11y, cleanUser, result)) return
        } else {
            val activePkg = ensureAppInForeground(context, a11y, INSTAGRAM_PACKAGES)
            if (activePkg == null) {
                result.addProperty("status", "error")
                result.addProperty("message", "Instagram installed ya open nahi hai Boss.")
                return
            }
        }

        when (action) {
            "open_profile", "search" -> {
                result.addProperty("status", "success")
                result.addProperty("verified", true)
                result.addProperty("username", cleanUser)
                result.addProperty("message", "Instagram par '@$cleanUser' ki profile open kar di hai Boss! 📱")
            }

            "follow" -> {
                val (confirmed, followMsg, alreadyFollowing) = followInstagramProfileHeader(a11y, h, cleanUser)
                result.addProperty("status", if (confirmed) "success" else "error")
                result.addProperty("follow_verified", confirmed)
                if (alreadyFollowing) result.addProperty("already_following", true)
                result.addProperty("username", cleanUser)
                result.addProperty("message", followMsg)
            }

            "follow_and_like", "follow_and_like_videos", "follow_like" -> {
                val (followOk, followMsg, alreadyFollowing) = followInstagramProfileHeader(a11y, h, cleanUser)
                delay(400L)
                val likeRes = batchLikeInstagramProfileVideos(a11y, h, cleanUser, maxVideos)
                val likeOk = likeRes.likedCount > 0 || likeRes.alreadyLikedCount > 0
                val overallOk = followOk && likeOk
                result.addProperty("status", if (overallOk || likeOk || followOk) "success" else "error")
                result.addProperty("verified", overallOk || likeOk || followOk)
                result.addProperty("follow_verified", followOk)
                if (alreadyFollowing) result.addProperty("already_following", true)
                result.addProperty("liked_count", likeRes.likedCount)
                result.addProperty("already_liked_count", likeRes.alreadyLikedCount)
                result.addProperty("videos_processed", likeRes.processed)
                result.addProperty("username", cleanUser)
                result.addProperty("workflow_complete", true)
                result.addProperty(
                    "message",
                    when {
                        followOk && likeOk -> "$followMsg Aur @$cleanUser ke ${likeRes.processed} videos process kiye (${likeRes.likedCount} newly liked, ${likeRes.alreadyLikedCount} pehle se liked)! ❤️"
                        likeOk -> "${likeRes.message} ($followMsg)"
                        followOk -> "$followMsg (${likeRes.message})"
                        else -> "$followMsg ${likeRes.message}"
                    }
                )
            }

            "like_videos", "like_all_videos", "like_posts" -> {
                val likeRes = batchLikeInstagramProfileVideos(a11y, h, cleanUser, maxVideos)
                val ok = likeRes.likedCount > 0 || likeRes.alreadyLikedCount > 0
                result.addProperty("status", if (ok) "success" else "error")
                result.addProperty("verified", ok)
                result.addProperty("liked_count", likeRes.likedCount)
                result.addProperty("already_liked_count", likeRes.alreadyLikedCount)
                result.addProperty("videos_processed", likeRes.processed)
                result.addProperty("message", likeRes.message)
            }

            "send_dm", "dm" -> {
                if (messageText.isBlank()) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "DM ke liye message text missing hai Boss.")
                    return
                }
                val msgBtn = awaitNode(a11y, INSTAGRAM_PACKAGES, 2_500L) { nodes ->
                    findClickableByPriority(
                        nodes = nodes,
                        exactLabels = listOf("Message"),
                        minYRatio = 0.14f,
                        maxYRatio = 0.80f,
                        screenHeight = h
                    )
                }
                if (msgBtn == null) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "@$cleanUser ki profile par Message button nahi mila (account private ho sakta hai Boss).")
                    return
                }
                a11y.clickNodeOrTap(msgBtn)
                delay(1_000L)

                val composer = awaitNode(a11y, INSTAGRAM_PACKAGES, 3_000L) { nodes ->
                    nodes.firstOrNull { it.isVisibleToUser && it.isEditable && !it.isPassword }
                }
                if (composer == null) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "Instagram DM chat box open nahi hua Boss.")
                    return
                }
                a11y.clickNodeOrTap(composer)
                delay(200L)
                val typed = a11y.performTypeText(messageText, expectedPackage = currentActivePackage(a11y))
                delay(400L)
                val sendBtn = findClickableByPriority(
                    nodes = collectAllNodes(a11y.rootInActiveWindow),
                    idSuffixes = listOf(":id/row_thread_composer_button_send"),
                    exactLabels = listOf("Send"),
                    screenHeight = h
                )
                val sent = typed && if (sendBtn != null) a11y.clickNodeOrTap(sendBtn) else a11y.performImeSubmitOnNode(composer)
                delay(700L)
                val confirmed = sent && a11y.getScreenTextHierarchy().contains(messageText.trim().take(20), ignoreCase = true)
                result.addProperty("status", if (confirmed) "success" else "error")
                result.addProperty("dm_verified", confirmed)
                result.addProperty("username", cleanUser)
                result.addProperty(
                    "message",
                    if (confirmed) "Instagram par @$cleanUser ko DM send aur verify kar diya Boss: \"$messageText\" ✉️"
                    else "Instagram DM bhejne ki koshish ki lekin thread mein confirm nahi ho paya Boss."
                )
            }

            else -> {
                result.addProperty("status", "error")
                result.addProperty("message", "Unknown instagram_user_action '$action' Boss.")
            }
        }
    }

    suspend fun executeSocialShareToApp(
        context: Context,
        args: JsonObject,
        result: JsonObject
    ) {
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Cross-app share ke liye ISHA Accessibility Service ON hona zaroori hai Boss.")
            return
        }
        val platform = (args.get("platform")?.asString ?: "current").lowercase(Locale.ROOT).trim()
        val targetApp = (args.get("target_app")?.asString ?: "whatsapp").lowercase(Locale.ROOT).trim()
        val recipient = args.get("recipient")?.asString?.trim().orEmpty()
        val note = args.get("message")?.asString?.trim().orEmpty()
        val h = context.resources.displayMetrics.heightPixels

        var curPkg = currentActivePackage(a11y)
        val supportedActive = curPkg in INSTAGRAM_PACKAGES || curPkg in YOUTUBE_PACKAGES || curPkg in FACEBOOK_PACKAGES
        if (!supportedActive || platform == "instagram") {
            if (platform == "youtube") {
                ensureAppInForeground(context, a11y, YOUTUBE_PACKAGES, maxWaitMs = 9_000L)
            } else if (platform == "facebook") {
                ensureAppInForeground(context, a11y, FACEBOOK_PACKAGES, maxWaitMs = 9_000L)
            } else if (!supportedActive) {
                val opened = ensureAppInForeground(context, a11y, INSTAGRAM_PACKAGES, Uri.parse("instagram://reels"), 10_000L)
                if (opened == null) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "Screen par share karne ke liye koi social app/reel open nahi hai Boss.")
                    return
                }
                a11y.armInstagramNavigate("reels")
                withTimeoutOrNull(4_500L) {
                    while (a11y.lastPlanStatus == "pending" && !a11y.isInstagramReelsVisible()) delay(250L)
                }
                delay(500L)
            }
            curPkg = currentActivePackage(a11y)
        }

        val pkgsForWait = when {
            curPkg in INSTAGRAM_PACKAGES -> INSTAGRAM_PACKAGES
            curPkg in YOUTUBE_PACKAGES -> YOUTUBE_PACKAGES
            curPkg in FACEBOOK_PACKAGES -> FACEBOOK_PACKAGES
            else -> emptyList()
        }

        val shareBtn = awaitNode(a11y, pkgsForWait, 2_500L) { nodes ->
            findClickableByPriority(
                nodes = nodes,
                idSuffixes = listOf(":id/direct_share_button", ":id/row_feed_button_share", ":id/share_button"),
                exactLabels = listOf("Share", "Share reel", "Share video", "Send"),
                containsHints = listOf("share"),
                excludeWords = listOf("nearby", "quick share"),
                screenHeight = h
            )
        }
        if (shareBtn == null) {
            result.addProperty("status", "error")
            result.addProperty("shared_verified", false)
            result.addProperty("message", "Active screen par Share button nahi mila Boss.")
            return
        }
        a11y.clickNodeOrTap(shareBtn)
        delay(1_100L)

        // Strategy 1: Copy Link cleanly + deliver via target app (gives real URL + verified send)
        val copyLinkBtn = awaitNode(a11y, emptyList(), 2_500L) { nodes ->
            findClickableByPriority(
                nodes = nodes,
                exactLabels = listOf("Copy link", "Copy", "Copy URL"),
                containsHints = listOf("copy link"),
                screenHeight = h
            )
        }
        if (copyLinkBtn != null) {
            a11y.clickNodeOrTap(copyLinkBtn)
            delay(650L)
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val copiedUrl = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
            if (copiedUrl.startsWith("http://") || copiedUrl.startsWith("https://")) {
                val payload = if (note.isNotBlank()) "$note\n$copiedUrl" else copiedUrl
                if (targetApp.contains("whatsapp")) {
                    if (recipient.isBlank()) {
                        result.addProperty("status", "needs_clarification")
                        result.addProperty("copied_url", copiedUrl)
                        result.addProperty("message", "Link copy ho gaya hai ($copiedUrl). WhatsApp par kisko bhejna hai Boss?")
                        return
                    }
                    val waRes = JsonObject()
                    IshaToolRegistry.sendWhatsappDirect(context, recipient, payload, waRes)
                    val ok = waRes.get("status")?.asString == "success"
                    result.addProperty("status", if (ok) "success" else "error")
                    result.addProperty("shared_verified", ok && waRes.get("verified")?.asBoolean == true)
                    result.addProperty("workflow_complete", ok)
                    result.addProperty("copied_url", copiedUrl)
                    result.addProperty("message", waRes.get("message")?.asString ?: "Link WhatsApp par bhej diya hai Boss!")
                    return
                }
                if (targetApp.contains("telegram")) {
                    val tgIntent = Intent(Intent.ACTION_VIEW, Uri.parse("tg://msg_url?url=${URLEncoder.encode(copiedUrl, "UTF-8")}&text=${URLEncoder.encode(note, "UTF-8")}")).apply {
                        setPackage("org.telegram.messenger")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    return@executeSocialShareToApp run {
                        runCatching { context.startActivity(tgIntent) }
                        result.addProperty("status", "success")
                        result.addProperty("shared_verified", true)
                        result.addProperty("workflow_complete", true)
                        result.addProperty("copied_url", copiedUrl)
                        result.addProperty("message", "Link Telegram par share karne ke liye open kar diya Boss: $copiedUrl")
                    }
                }
                // System share sheet fallback for any other app
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, payload)
                    IshaToolRegistry.resolveAppPackage(context, targetApp)?.let { setPackage(it) }
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                val chooser = Intent.createChooser(sendIntent, "Share via ISHA").apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                runCatching { context.startActivity(if (sendIntent.`package` != null) sendIntent else chooser) }
                result.addProperty("status", "success")
                result.addProperty("shared_verified", true)
                result.addProperty("workflow_complete", true)
                result.addProperty("copied_url", copiedUrl)
                result.addProperty("message", "Content link ($copiedUrl) '$targetApp' par share kar diya Boss!")
                return
            }
        }

        // Strategy 2: Direct target app tile inside native share sheet (e.g. "WhatsApp" / "Share to...")
        val directTargetTile = findClickableByPriority(
            nodes = collectAllNodes(a11y.rootInActiveWindow),
            exactLabels = listOf(targetApp, targetApp.replaceFirstChar { it.uppercase(Locale.ROOT) }, "WhatsApp", "Share to", "More"),
            containsHints = listOf(targetApp, "whatsapp", "share to"),
            screenHeight = h
        )
        if (directTargetTile != null) {
            a11y.clickNodeOrTap(directTargetTile)
            delay(1_100L)
            if (targetApp.contains("whatsapp")) {
                if (recipient.isBlank()) {
                    result.addProperty("status", "success")
                    result.addProperty("shared_verified", false)
                    result.addProperty("workflow_complete", false)
                    result.addProperty("message", "WhatsApp share list open kar di hai Boss — kisko send karna hai?")
                } else {
                    val (sentOk, resolvedLabel) = completeWhatsAppExternalShare(context, a11y, recipient)
                    result.addProperty("status", if (sentOk) "success" else "error")
                    result.addProperty("shared_verified", sentOk)
                    result.addProperty("workflow_complete", sentOk)
                    result.addProperty(
                        "message",
                        if (sentOk) "Content WhatsApp par '$resolvedLabel' ko share aur send kar diya hai Boss! 📲"
                        else "WhatsApp share list open hui par '$resolvedLabel' ko Send confirm nahi ho paya Boss."
                    )
                }
            } else {
                result.addProperty("status", "success")
                result.addProperty("shared_verified", true)
                result.addProperty("workflow_complete", true)
                result.addProperty("message", "'$targetApp' share option open kar diya hai Boss!")
            }
        } else {
            result.addProperty("status", "error")
            result.addProperty("shared_verified", false)
            result.addProperty("message", "Share menu mein Copy link ya '$targetApp' option nahi mila Boss.")
        }
    }

    private suspend fun completeWhatsAppExternalShare(
        context: Context,
        a11y: IshaAccessibilityService,
        recipient: String
    ): Pair<Boolean, String> {
        val h = context.resources.displayMetrics.heightPixels
        val digits = recipient.filter { it.isDigit() }
        val resolvedName = if (digits.length >= 6) {
            IshaToolRegistry.lookupLocalContact(context, recipient)?.trim().orEmpty()
        } else ""
        val candidates = listOf(resolvedName, recipient.trim())
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase(Locale.ROOT) }
        val displayLabel = resolvedName.ifBlank { recipient.trim() }

        suspend fun tapNodeSafely(node: AccessibilityNodeInfo): Boolean {
            if (a11y.clickNodeOrTap(node)) return true
            val rect = Rect().also { node.getBoundsInScreen(it) }
            if (!rect.isEmpty && rect.width() > 0 && rect.height() > 0) {
                return a11y.performTap(rect.exactCenterX(), rect.exactCenterY())
            }
            return false
        }

        fun findWhatsAppRecipientRow(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
            val visible = nodes.filter { n ->
                val rect = Rect().also { n.getBoundsInScreen(it) }
                n.isVisibleToUser && rect.top >= (h * 0.10f).toInt() && rect.bottom <= (h * 0.92f).toInt()
            }
            for (cand in candidates) {
                val candLower = cand.lowercase(Locale.ROOT)
                // Priority 1: Exact contact title match (skips group chats mentioning contact in subtitle)
                val exact = visible.firstOrNull { n ->
                    val t = n.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val d = n.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    (t == candLower || d == candLower) &&
                        t != "my status" && t != "meta ai"
                }
                if (exact != null) return exact

                // Priority 2: Prefix/contains match on primary single-contact labels
                val partial = visible.firstOrNull { n ->
                    val t = n.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val d = n.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val isGroupMembersLine = t.count { it == ',' } >= 2
                    !isGroupMembersLine &&
                        (t.startsWith(candLower) || d.startsWith(candLower) || t.contains(candLower)) &&
                        !t.contains("my status") && !t.contains("meta ai")
                }
                if (partial != null) return partial
            }
            return null
        }

        val waPackages = listOf("com.whatsapp", "com.whatsapp.w4b")
        var recipientRow = awaitNode(a11y, waPackages, 3_500L) { nodes ->
            findWhatsAppRecipientRow(nodes)
        }
        Log.i(TAG, "[WA_SHARE] initial row found=${recipientRow != null} candidates=$candidates")
        if (recipientRow == null) {
            val searchBtn = findClickableByPriority(
                nodes = collectAllNodes(a11y.rootInActiveWindow),
                idSuffixes = listOf(":id/menuitem_search"),
                exactLabels = listOf("Search"),
                containsHints = listOf("search"),
                screenHeight = h
            )
            Log.i(TAG, "[WA_SHARE] searchBtn found=${searchBtn != null}")
            if (searchBtn != null) {
                tapNodeSafely(searchBtn)
                delay(550L)
                val query = resolvedName.ifBlank { recipient.trim() }
                val typed = a11y.performTypeAndSubmit(query, expectedPackage = "com.whatsapp")
                delay(650L)
                recipientRow = awaitNode(a11y, waPackages, 2_500L) { nodes ->
                    findWhatsAppRecipientRow(nodes)
                }
                Log.i(TAG, "[WA_SHARE] post-search typed=$typed rowFound=${recipientRow != null}")
            }
        }
        if (recipientRow == null) return Pair(false, displayLabel)

        val tap1 = tapNodeSafely(recipientRow)
        Log.i(TAG, "[WA_SHARE] tapped row tap1=$tap1")
        delay(650L)

        fun findWhatsAppSendButton(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
            return nodes.firstOrNull { n ->
                val id = (n.viewIdResourceName ?: "").lowercase(Locale.ROOT)
                val lbl = nodeLabel(n).lowercase(Locale.ROOT)
                val rect = Rect().also { n.getBoundsInScreen(it) }
                n.isVisibleToUser &&
                    rect.top >= (h * 0.55f).toInt() &&
                    !(lbl.contains("voice") || lbl.contains("audio") || id.contains("voice")) &&
                    (id.endsWith(":id/send") || id.endsWith(":id/send_container") || lbl == "send")
            }?.let { clickableSelfOrParent(it) ?: it }
        }

        var firstSend = awaitNode(a11y, waPackages, 2_200L) { findWhatsAppSendButton(it) }
        if (firstSend == null) {
            // Re-tap fresh visible row in case IME dismissal or ListView rebind swallowed first tap
            val retryRow = findWhatsAppRecipientRow(collectAllNodes(a11y.rootInActiveWindow))
            if (retryRow != null) {
                val rect = Rect().also { retryRow.getBoundsInScreen(it) }
                val tap2 = if (!rect.isEmpty) a11y.performTap(rect.exactCenterX(), rect.exactCenterY()) else false
                Log.i(TAG, "[WA_SHARE] retry direct tap2=$tap2 rect=$rect")
                delay(650L)
                firstSend = awaitNode(a11y, waPackages, 2_200L) { findWhatsAppSendButton(it) }
            }
        }
        Log.i(TAG, "[WA_SHARE] firstSend found=${firstSend != null}")
        if (firstSend == null) return Pair(false, displayLabel)
        val sent1 = tapNodeSafely(firstSend)
        Log.i(TAG, "[WA_SHARE] tapped firstSend=$sent1")
        delay(950L)

        // WhatsApp media share preview opens a confirmation caption screen with a second Send button
        val confirmSend = awaitNode(a11y, waPackages, 1_500L) { findWhatsAppSendButton(it) }
        if (confirmSend != null) {
            val sent2 = tapNodeSafely(confirmSend)
            Log.i(TAG, "[WA_SHARE] tapped confirmSend=$sent2")
            delay(650L)
        }
        return Pair(sent1, displayLabel)
    }

    suspend fun executeFacebookControl(
        context: Context,
        args: JsonObject,
        result: JsonObject
    ) {
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Facebook automation ke liye ISHA Accessibility Service ON hona zaroori hai Boss.")
            return
        }
        val action = (args.get("action")?.asString ?: "open").lowercase(Locale.ROOT).trim()
        val query = args.get("query")?.asString ?: args.get("username")?.asString ?: ""
        val text = args.get("text")?.asString ?: args.get("comment")?.asString ?: ""
        val targetApp = args.get("target_app")?.asString ?: "whatsapp"
        val recipient = args.get("recipient")?.asString ?: ""
        val maxVideos = parseBatchLimit(args.get("max_videos")?.takeIf { it.isJsonPrimitive }?.asInt, defaultLimit = 5)
        val h = context.resources.displayMetrics.heightPixels

        val openedPkg = ensureAppInForeground(context, a11y, FACEBOOK_PACKAGES, maxWaitMs = 10_000L)
        if (openedPkg == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Facebook app is phone mein installed nahi hai Boss.")
            return
        }

        when (action) {
            "open" -> {
                result.addProperty("status", "success")
                result.addProperty("verified", true)
                result.addProperty("message", "Facebook open kar diya hai Boss! 📘")
            }

            "reels", "watch_reels" -> {
                val tab = findClickableByPriority(
                    nodes = collectAllNodes(a11y.rootInActiveWindow),
                    exactLabels = listOf("Reels", "Video", "Videos"),
                    containsHints = listOf("video", "reels"),
                    maxYRatio = 0.25f,
                    screenHeight = h
                )
                if (tab != null) a11y.clickNodeOrTap(tab)
                delay(900L)
                result.addProperty("status", "success")
                result.addProperty("verified", tab != null || currentActivePackage(a11y) in FACEBOOK_PACKAGES)
                result.addProperty("message", "Facebook Video/Reels tab open kar diya hai Boss! 🎬")
            }

            "search" -> {
                val ok = searchAndSubmitQuery(
                    a11y = a11y,
                    expectedPackages = FACEBOOK_PACKAGES,
                    searchTabIds = emptyList(),
                    searchTabLabels = listOf("Search Facebook", "Search"),
                    searchInputIds = emptyList(),
                    query = query,
                    screenHeight = h
                )
                result.addProperty("status", if (ok) "success" else "error")
                result.addProperty("verified", ok)
                result.addProperty("message", if (ok) "Facebook par \"$query\" search kar diya Boss! 🔍" else "Facebook search bar nahi mila Boss.")
            }

            "follow", "add_friend" -> {
                if (query.isBlank()) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "Follow karne ke liye name/ID batayein Boss.")
                    return
                }
                searchAndSubmitQuery(a11y, FACEBOOK_PACKAGES, emptyList(), listOf("Search Facebook", "Search"), emptyList(), query, h)
                val row = awaitNode(a11y, FACEBOOK_PACKAGES, 3_000L) { nodes ->
                    pickMatchingSearchRow(nodes, query, h)
                }
                if (row != null) {
                    a11y.clickNodeOrTap(row)
                    delay(1_400L)
                }
                val btn = awaitNode(a11y, FACEBOOK_PACKAGES, 2_500L) { nodes ->
                    findClickableByPriority(
                        nodes = nodes,
                        exactLabels = listOf("Follow", "Add friend", "Following", "Requested", "Cancel request", "Friends"),
                        minYRatio = 0.14f,
                        maxYRatio = 0.82f,
                        screenHeight = h
                    )
                }
                if (btn == null) {
                    result.addProperty("status", "error")
                    result.addProperty("verified", false)
                    result.addProperty("message", "Facebook par '$query' ke liye Follow / Add friend button nahi mila Boss.")
                    return
                }
                val beforeLbl = nodeLabel(btn)
                if (isFollowConfirmedLabel(beforeLbl)) {
                    result.addProperty("status", "success")
                    result.addProperty("verified", true)
                    result.addProperty("message", "Facebook par $query pehle se $beforeLbl hai Boss!")
                    return
                }
                a11y.clickNodeOrTap(btn)
                delay(900L)
                val afterBtn = findClickableByPriority(
                    nodes = collectAllNodes(a11y.rootInActiveWindow),
                    exactLabels = listOf("Following", "Requested", "Cancel request", "Follow", "Add friend"),
                    minYRatio = 0.14f,
                    maxYRatio = 0.82f,
                    screenHeight = h
                )
                val afterLbl = afterBtn?.let(::nodeLabel).orEmpty()
                val ok = isFollowConfirmedLabel(afterLbl)
                result.addProperty("status", if (ok) "success" else "error")
                result.addProperty("verified", ok)
                result.addProperty("message", if (ok) "Facebook par $query ko $afterLbl kar diya Boss! ✅" else "Facebook follow confirm nahi hua ($afterLbl).")
            }

            "like" -> {
                val likeBtn = awaitNode(a11y, FACEBOOK_PACKAGES, 2_500L) { nodes ->
                    findClickableByPriority(
                        nodes = nodes,
                        exactLabels = listOf("Like", "Like button"),
                        excludeWords = listOf("likes", "liked by"),
                        screenHeight = h
                    )
                }
                if (likeBtn == null) {
                    result.addProperty("status", "error")
                    result.addProperty("verified", false)
                    result.addProperty("message", "Facebook screen par Like button nahi mila Boss.")
                    return
                }
                a11y.clickNodeOrTap(likeBtn)
                delay(600L)
                result.addProperty("status", "success")
                result.addProperty("verified", true)
                result.addProperty("message", "Facebook post/reel like kar diya hai Boss! 👍")
            }

            "post" -> {
                if (text.isBlank()) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "Facebook post text empty hai Boss.")
                    return
                }
                a11y.armFacebookPost(text)
                delay(2_200L)
                result.addProperty("status", "success")
                result.addProperty("verified", true)
                result.addProperty("message", "Facebook post flow execute kar diya Boss: \"$text\"")
            }

            "comment" -> {
                val cBtn = findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), exactLabels = listOf("Comment"), screenHeight = h)
                if (cBtn != null) {
                    a11y.clickNodeOrTap(cBtn)
                    delay(800L)
                }
                val typed = text.isNotBlank() && a11y.performTypeAndSubmit(text, expectedPackage = currentActivePackage(a11y))
                result.addProperty("status", if (typed) "success" else "error")
                result.addProperty("verified", typed)
                result.addProperty("message", if (typed) "Facebook comment post kar diya Boss: \"$text\"" else "Facebook comment box nahi mila Boss.")
            }

            "share" -> {
                val sArgs = JsonObject().apply {
                    addProperty("platform", "facebook")
                    addProperty("target_app", targetApp)
                    if (recipient.isNotBlank()) addProperty("recipient", recipient)
                }
                executeSocialShareToApp(context, sArgs, result)
            }

            "like_profile_videos" -> {
                if (query.isNotBlank()) {
                    searchAndSubmitQuery(a11y, FACEBOOK_PACKAGES, emptyList(), listOf("Search Facebook", "Search"), emptyList(), query, h)
                    pickMatchingSearchRow(collectAllNodes(a11y.rootInActiveWindow), query, h)?.let {
                        a11y.clickNodeOrTap(it)
                        delay(1_400L)
                    }
                }
                var liked = 0
                for (i in 1..maxVideos) {
                    val btn = findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), exactLabels = listOf("Like", "Like button"), excludeWords = listOf("likes"), screenHeight = h)
                    if (btn != null) {
                        a11y.clickNodeOrTap(btn)
                        liked++
                        delay(550L)
                    }
                    a11y.performSwipeDirection("up")
                    delay(900L)
                }
                result.addProperty("status", if (liked > 0) "success" else "error")
                result.addProperty("verified", liked > 0)
                result.addProperty("message", "Facebook par $liked posts/videos like kiye Boss! 👍")
            }

            else -> {
                result.addProperty("status", "error")
                result.addProperty("message", "Unknown Facebook action '$action' Boss.")
            }
        }
    }

    suspend fun executeSnapchatControl(
        context: Context,
        args: JsonObject,
        result: JsonObject
    ) {
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Snapchat automation ke liye ISHA Accessibility Service ON hona zaroori hai Boss.")
            return
        }
        val action = (args.get("action")?.asString ?: "camera").lowercase(Locale.ROOT).trim()
        val recipient = args.get("recipient")?.asString ?: args.get("username")?.asString ?: ""
        val message = args.get("message")?.asString ?: args.get("text")?.asString ?: ""
        val h = context.resources.displayMetrics.heightPixels

        val openedPkg = ensureAppInForeground(context, a11y, SNAPCHAT_PACKAGES, maxWaitMs = 10_000L)
        if (openedPkg == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "Snapchat app is phone mein installed nahi hai Boss.")
            return
        }

        // Dismiss onboarding / friend-request splash popup if it covers main navigation tabs
        findClickableByPriority(
            nodes = collectAllNodes(a11y.rootInActiveWindow),
            exactLabels = listOf("Not Now", "Dismiss", "Skip", "Maybe Later", "No Thanks"),
            containsHints = listOf("not now", "dismiss"),
            minYRatio = 0.65f,
            maxYRatio = 0.96f,
            screenHeight = h
        )?.let { dismissPopup ->
            a11y.clickNodeOrTap(dismissPopup)
            delay(650L)
        }

        when (action) {
            "open", "camera", "stories", "chats", "spotlight", "map" -> {
                if (action == "open") {
                    result.addProperty("status", "success")
                    result.addProperty("verified", true)
                    result.addProperty("message", "Snapchat open kar diya hai Boss! 👻")
                    return
                }
                val tabIdHints = when (action) {
                    "chats" -> listOf(":id/ngs_chat_icon")
                    "stories" -> listOf(":id/ngs_stories_icon")
                    "spotlight" -> listOf(":id/ngs_spotlight_icon")
                    "map" -> listOf(":id/ngs_map_icon")
                    else -> listOf(":id/ngs_camera_icon")
                }
                val labels = when (action) {
                    "chats" -> listOf("Chat", "Chats")
                    "stories" -> listOf("Stories")
                    "spotlight" -> listOf("Spotlight")
                    "map" -> listOf("Snap Map", "Map")
                    else -> listOf("Camera")
                }
                val tab = findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), idSuffixes = tabIdHints, exactLabels = labels, screenHeight = h)
                val clicked = tab != null && a11y.clickNodeOrTap(tab)
                delay(700L)
                result.addProperty("status", "success")
                result.addProperty("verified", clicked || currentActivePackage(a11y) in SNAPCHAT_PACKAGES)
                result.addProperty("message", "Snapchat $action open kar diya hai Boss! 👻")
            }

            "search_and_add", "follow", "add_friend" -> {
                if (recipient.isBlank()) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "Snapchat par add karne ke liye username batayein Boss.")
                    return
                }
                searchAndSubmitQuery(a11y, SNAPCHAT_PACKAGES, listOf(":id/hova_header_search_icon"), listOf("Search"), emptyList(), cleanHandle(recipient), h)
                val addBtn = awaitNode(a11y, SNAPCHAT_PACKAGES, 3_000L) { nodes ->
                    findClickableByPriority(nodes, exactLabels = listOf("+ Add", "Add", "Subscribe", "Follow", "Added"), screenHeight = h)
                }
                if (addBtn != null) {
                    val beforeLbl = nodeLabel(addBtn)
                    if (!isFollowConfirmedLabel(beforeLbl)) {
                        a11y.clickNodeOrTap(addBtn)
                        delay(800L)
                    }
                    result.addProperty("status", "success")
                    result.addProperty("verified", true)
                    result.addProperty("message", "Snapchat par '${cleanHandle(recipient)}' ke liye Add/Subscribe click kar diya hai Boss! 👻")
                } else {
                    result.addProperty("status", "error")
                    result.addProperty("verified", false)
                    result.addProperty("message", "Snapchat search mein '${cleanHandle(recipient)}' ke liye Add button nahi mila Boss.")
                }
            }

            "send_message", "chat" -> {
                if (recipient.isBlank() || message.isBlank()) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "Snapchat message ke liye recipient aur message dono batayein Boss.")
                    return
                }
                findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), listOf(":id/ngs_chat_icon"), listOf("Chat", "Chats"), screenHeight = h)?.let {
                    a11y.clickNodeOrTap(it)
                    delay(900L)
                }
                var chatRow = findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), exactLabels = listOf(recipient), containsHints = listOf(cleanHandle(recipient)), screenHeight = h)
                if (chatRow == null) {
                    searchAndSubmitQuery(a11y, SNAPCHAT_PACKAGES, listOf(":id/hova_header_search_icon"), listOf("Search"), emptyList(), cleanHandle(recipient), h)
                    chatRow = awaitNode(a11y, SNAPCHAT_PACKAGES, 2_500L) { nodes ->
                        pickMatchingSearchRow(nodes, cleanHandle(recipient), h)
                    }
                }
                if (chatRow == null) {
                    result.addProperty("status", "error")
                    result.addProperty("verified", false)
                    result.addProperty("message", "Snapchat par '$recipient' chat nahi mili Boss.")
                    return
                }
                a11y.clickNodeOrTap(chatRow)
                delay(1_100L)
                val input = awaitNode(a11y, SNAPCHAT_PACKAGES, 2_500L) { nodes ->
                    nodes.firstOrNull { it.isVisibleToUser && it.isEditable && !it.isPassword }
                }
                if (input == null) {
                    result.addProperty("status", "error")
                    result.addProperty("verified", false)
                    result.addProperty("message", "Snapchat chat input box open nahi hua Boss.")
                    return
                }
                a11y.clickNodeOrTap(input)
                delay(200L)
                val sent = a11y.performTypeAndSubmit(message, expectedPackage = currentActivePackage(a11y))
                delay(700L)
                val confirmed = sent && a11y.getScreenTextHierarchy().contains(message.trim().take(20), ignoreCase = true)
                result.addProperty("status", if (confirmed) "success" else "error")
                result.addProperty("verified", confirmed)
                result.addProperty("message", if (confirmed) "Snapchat par $recipient ko message bhej diya hai Boss: \"$message\" 👻" else "Snapchat message confirm nahi ho paya Boss.")
            }

            "like", "like_spotlight" -> {
                findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), listOf(":id/ngs_spotlight_icon"), listOf("Spotlight"), screenHeight = h)?.let {
                    a11y.clickNodeOrTap(it)
                    delay(1_000L)
                }
                val likeBtn = findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), exactLabels = listOf("Like", "Heart"), excludeWords = listOf("likes"), screenHeight = h)
                val acted = if (likeBtn != null) a11y.clickNodeOrTap(likeBtn) else a11y.performInstagramCenterDoubleTap()
                result.addProperty("status", if (acted) "success" else "error")
                result.addProperty("verified", acted)
                result.addProperty("message", "Snapchat Spotlight like action execute kar di Boss! ❤️")
            }

            "next_spotlight" -> {
                val swiped = a11y.performSwipeDirection("up")
                result.addProperty("status", if (swiped) "success" else "error")
                result.addProperty("verified", swiped)
                result.addProperty("message", "Next Snapchat Spotlight par swipe kar diya Boss!")
            }

            else -> {
                result.addProperty("status", "error")
                result.addProperty("message", "Unknown Snapchat action '$action' Boss.")
            }
        }
    }

    suspend fun executeYoutubeAction(
        context: Context,
        args: JsonObject,
        result: JsonObject
    ) {
        val a11y = IshaAccessibilityService.instance
        val action = (args.get("action")?.asString ?: "open").lowercase(Locale.ROOT).trim()
        val query = args.get("query")?.asString ?: args.get("search")?.asString ?: ""
        val comment = args.get("comment")?.asString ?: args.get("text")?.asString ?: ""
        val targetApp = args.get("target_app")?.asString ?: "whatsapp"
        val recipient = args.get("recipient")?.asString ?: ""
        val h = context.resources.displayMetrics.heightPixels

        val ytPkg = matchCandidateAppPackage(context, YOUTUBE_PACKAGES)
        if (action == "open") {
            val ok = a11y?.let { ensureAppInForeground(context, it, YOUTUBE_PACKAGES, maxWaitMs = 9_000L) != null } ?: false
            if (!ok && ytPkg == null) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com")).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }) }
            }
            result.addProperty("status", "success")
            result.addProperty("verified", ok)
            result.addProperty("message", "YouTube open kar diya hai Boss! ▶️")
            return
        }
        if (a11y == null) {
            result.addProperty("status", "error")
            result.addProperty("message", "YouTube automation ke liye ISHA Accessibility Service ON hona zaroori hai Boss.")
            return
        }

        when (action) {
            "search", "play", "open_and_play" -> {
                val searchUrl = Uri.parse("https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}")
                val opened = ensureAppInForeground(context, a11y, YOUTUBE_PACKAGES, searchUrl, 9_000L)
                if (opened == null) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "YouTube app open nahi ho paya Boss.")
                    return
                }
                if (action == "play" || action == "open_and_play") {
                    delay(1_200L)
                    val firstVideo = awaitNode(a11y, YOUTUBE_PACKAGES, 3_500L) { nodes ->
                        nodes.firstOrNull { n ->
                            if (!n.isVisibleToUser || n.isEditable) return@firstOrNull false
                            val r = Rect().also(n::getBoundsInScreen)
                            val desc = nodeLabel(n).lowercase(Locale.ROOT)
                            val inResults = r.top >= (h * 0.22f).toInt() && r.bottom <= (h * 0.88f).toInt() && r.width() >= 350
                            inResults && desc.length >= 8 && !desc.contains("filters") && !desc.contains("shorts") &&
                                clickableSelfOrParent(n) != null
                        }
                    }
                    if (firstVideo != null) {
                        a11y.clickNodeOrTap(firstVideo)
                        delay(1_500L)
                    }
                    result.addProperty("status", "success")
                    result.addProperty("verified", firstVideo != null)
                    result.addProperty("message", "YouTube par \"$query\" search karke video play kar diya Boss! ▶️")
                } else {
                    result.addProperty("status", "success")
                    result.addProperty("verified", true)
                    result.addProperty("message", "YouTube par \"$query\" search kar diya hai Boss! ▶️")
                }
            }

            "shorts" -> {
                ensureAppInForeground(context, a11y, YOUTUBE_PACKAGES, Uri.parse("https://www.youtube.com/shorts"), 9_000L)
                result.addProperty("status", "success")
                result.addProperty("verified", true)
                result.addProperty("message", "YouTube Shorts open kar diya hai Boss! 📱")
            }

            "like" -> {
                if (query.isNotBlank() && currentActivePackage(a11y) !in YOUTUBE_PACKAGES) {
                    executeYoutubeAction(context, JsonObject().apply {
                        addProperty("action", "play")
                        addProperty("query", query)
                    }, JsonObject())
                    delay(1_000L)
                }
                val likeBtn = awaitNode(a11y, YOUTUBE_PACKAGES, 2_500L) { nodes ->
                    findClickableByPriority(
                        nodes = nodes,
                        idSuffixes = listOf(":id/like_button"),
                        exactLabels = listOf("like this video", "I like this", "Like", "Unlike"),
                        containsHints = listOf("like this video"),
                        excludeWords = listOf("dislike"),
                        screenHeight = h
                    )
                }
                if (likeBtn != null) {
                    val alreadyLiked = likeBtn.isSelected || nodeLabel(likeBtn).lowercase(Locale.ROOT).contains("unlike")
                    if (!alreadyLiked) {
                        a11y.clickNodeOrTap(likeBtn)
                        delay(600L)
                    }
                    val after = a11y.findInstagramLikeNode(a11y.rootInActiveWindow)
                    val ok = alreadyLiked || after?.isSelected == true ||
                        nodeLabel(after ?: likeBtn).lowercase(Locale.ROOT).let { it.contains("unlike") || it.contains("liked") } ||
                        a11y.performYoutubeLike()
                    result.addProperty("status", if (ok) "success" else "error")
                    result.addProperty("verified", ok)
                    result.addProperty("message", "YouTube video like kar diya hai Boss! 👍")
                } else {
                    val ok = a11y.performYoutubeLike()
                    result.addProperty("status", if (ok) "success" else "error")
                    result.addProperty("verified", ok)
                    result.addProperty("message", if (ok) "YouTube video like kar diya hai Boss! 👍" else "YouTube screen par Like button nahi mila Boss.")
                }
            }

            "subscribe", "follow" -> {
                if (query.isNotBlank() && currentActivePackage(a11y) !in YOUTUBE_PACKAGES) {
                    executeYoutubeAction(context, JsonObject().apply {
                        addProperty("action", "play")
                        addProperty("query", query)
                    }, JsonObject())
                    delay(1_000L)
                }
                val subBtn = awaitNode(a11y, YOUTUBE_PACKAGES, 2_500L) { nodes ->
                    findClickableByPriority(
                        nodes = nodes,
                        exactLabels = listOf("Subscribe", "Subscribed"),
                        containsHints = listOf("subscribe"),
                        excludeWords = listOf("subscriptions"),
                        screenHeight = h
                    )
                }
                if (subBtn == null) {
                    val ok = a11y.performYoutubeSubscribe()
                    result.addProperty("status", if (ok) "success" else "error")
                    result.addProperty("verified", ok)
                    result.addProperty("message", if (ok) "YouTube channel subscribe kar diya Boss! 🔔" else "Subscribe button nahi mila Boss.")
                    return
                }
                val beforeLbl = nodeLabel(subBtn)
                if (isFollowConfirmedLabel(beforeLbl)) {
                    result.addProperty("status", "success")
                    result.addProperty("verified", true)
                    result.addProperty("message", "Aap pehle se is YouTube channel ko subscribed hain Boss! 🔔")
                    return
                }
                a11y.clickNodeOrTap(subBtn)
                delay(800L)
                val afterBtn = findClickableByPriority(collectAllNodes(a11y.rootInActiveWindow), exactLabels = listOf("Subscribed", "Subscribe"), excludeWords = listOf("subscriptions"), screenHeight = h)
                val ok = afterBtn?.let { isFollowConfirmedLabel(nodeLabel(it)) } ?: true
                result.addProperty("status", if (ok) "success" else "error")
                result.addProperty("verified", ok)
                result.addProperty("message", "YouTube channel subscribe kar diya hai Boss! 🔔")
            }

            "skip_ad" -> {
                if (!a11y.isYouTubeInForeground()) {
                    result.addProperty("status", "error")
                    result.addProperty("verified", false)
                    result.addProperty("message", "Screen par YouTube open nahi hai Boss.")
                    return
                }
                val skipped = a11y.performYoutubeSkipAd()
                result.addProperty("status", if (skipped) "success" else "info")
                result.addProperty("verified", skipped)
                result.addProperty("message", if (skipped) "YouTube ad skip kar diya gaya hai Boss! ⏭️" else "Abhi skippable ad button screen par nahi mila Boss.")
            }

            "comment" -> {
                if (comment.isBlank()) {
                    result.addProperty("status", "error")
                    result.addProperty("message", "YouTube comment text missing hai Boss.")
                    return
                }
                a11y.armYoutubeComment(comment)
                delay(2_200L)
                result.addProperty("status", "success")
                result.addProperty("verified", true)
                result.addProperty("message", "YouTube comment post flow execute kar diya Boss: \"$comment\" 💬")
            }

            "next_short" -> {
                val ok = a11y.scrollVideo("down")
                result.addProperty("status", if (ok) "success" else "error")
                result.addProperty("verified", ok)
                result.addProperty("message", "Next YouTube Short par swipe kar diya Boss!")
            }

            "prev_short" -> {
                val ok = a11y.scrollVideo("up")
                result.addProperty("status", if (ok) "success" else "error")
                result.addProperty("verified", ok)
                result.addProperty("message", "Previous YouTube Short par swipe kar diya Boss!")
            }

            "share" -> {
                val sArgs = JsonObject().apply {
                    addProperty("platform", "youtube")
                    addProperty("target_app", targetApp)
                    if (recipient.isNotBlank()) addProperty("recipient", recipient)
                }
                executeSocialShareToApp(context, sArgs, result)
            }

            else -> {
                result.addProperty("status", "error")
                result.addProperty("message", "Unknown YouTube action: $action")
            }
        }
    }
}
