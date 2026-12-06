package com.aura.assistant.plugins

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.ai.IshaToolRegistry
import com.aura.assistant.execution.ScreenControl
import com.aura.assistant.execution.ScreenControlPolicy
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import java.util.Locale

data class DiscoveredAppInfo(
    val appName: String,
    val packageName: String,
    val isSystemApp: Boolean
)

/**
 * Structured, screen-aware automation engine for unfamiliar Android applications.
 *
 * Lifecycle:
 * Discover Apps -> Launch/Inspect UI Hierarchy -> Select Button/Input safely ->
 * Execute Action -> Re-analyze Screen -> Recover on mismatch -> Persist Verified Workflow.
 */
object UniversalAppController {

    private const val APPS_CACHE_TTL_MS = 30_000L
    @Volatile private var cachedApps: List<DiscoveredAppInfo> = emptyList()
    @Volatile private var cachedAppsAtMs: Long = 0L

    fun discoverInstalledApps(context: Context, query: String = ""): List<DiscoveredAppInfo> {
        val cleanQuery = query.trim().lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        val baseList = if (cachedApps.isNotEmpty() && (now - cachedAppsAtMs) < APPS_CACHE_TTL_MS) {
            cachedApps
        } else {
            try {
                val pm = context.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = pm.queryIntentActivities(launcherIntent, 0)
                val seen = HashSet<String>()
                val apps = mutableListOf<DiscoveredAppInfo>()
                for (info in resolved) {
                    val pkg = info.activityInfo?.packageName ?: continue
                    if (pkg == context.packageName || !seen.add(pkg)) continue
                    val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifBlank { pkg }
                    val appFlags = info.activityInfo?.applicationInfo?.flags ?: 0
                    val isSystem = (appFlags and ApplicationInfo.FLAG_SYSTEM) != 0
                    apps += DiscoveredAppInfo(appName = label, packageName = pkg, isSystemApp = isSystem)
                }
                val sorted = apps.sortedWith(compareBy<DiscoveredAppInfo> { it.isSystemApp }.thenBy { it.appName.lowercase(Locale.ROOT) })
                if (sorted.isNotEmpty()) {
                    cachedApps = sorted
                    cachedAppsAtMs = System.currentTimeMillis()
                }
                sorted
            } catch (_: Throwable) {
                emptyList()
            }
        }
        if (cleanQuery.isEmpty()) return baseList
        return baseList.filter {
            it.appName.lowercase(Locale.ROOT).contains(cleanQuery) ||
                it.packageName.lowercase(Locale.ROOT).contains(cleanQuery)
        }
    }

    /**
     * Pure matching logic separated for deterministic JVM verification alongside live Accessibility runs.
     */
    internal fun findBestControl(
        targetLabel: String,
        goal: String,
        controls: List<ScreenControl>,
        wantEditable: Boolean = false
    ): Pair<ScreenControl?, String?> {
        if (wantEditable) {
            val editables = controls.filter { it.visible && it.enabled && it.editable }
            if (editables.any { it.password } && targetLabel.isBlank() && editables.size == 1) {
                return null to "Protected password field detect hua hai — ISHA password input automate nahi karegi."
            }
            val safeEditables = editables.filterNot { it.password }
            if (targetLabel.isNotBlank()) {
                val exactKey = ScreenControlPolicy.clickTarget(targetLabel, safeEditables)
                if (exactKey != null) {
                    return safeEditables.firstOrNull { it.key == exactKey } to null
                }
                val needle = targetLabel.trim().lowercase(Locale.ROOT)
                val fuzzy = safeEditables.filter { c ->
                    c.text.lowercase(Locale.ROOT).contains(needle) ||
                        c.description.lowercase(Locale.ROOT).contains(needle) ||
                        c.resourceId.lowercase(Locale.ROOT).contains(needle)
                }
                if (fuzzy.size == 1) return fuzzy.single() to null
                if (fuzzy.size > 1) return null to "Screen par ek se zyada '$targetLabel' input fields hain — kaunsa field bharna hai?"
            }
            val focused = safeEditables.filter { it.focused }
            if (focused.size == 1) return focused.single() to null
            if (safeEditables.size == 1) return safeEditables.single() to null
            if (safeEditables.size > 1) return null to "Screen par ${safeEditables.size} input boxes hain — pehle target field tap ya specify karein."
            return null to "Screen par koi editable input field nahi mila."
        }

        val candidates = buildList {
            if (targetLabel.isNotBlank()) add(targetLabel.trim())
            val goalTokens = goal.split(Regex("[^a-zA-Z0-9\\u0900-\\u097F]+"))
                .map { it.trim() }
                .filter { it.length >= 3 && it.lowercase(Locale.ROOT) !in STOP_WORDS }
            if (targetLabel.isBlank() && goalTokens.isNotEmpty()) {
                add(goalTokens.joinToString(" "))
                addAll(goalTokens)
            }
        }.distinct()

        // 1. Strict exact match via ScreenControlPolicy
        for (q in candidates) {
            val exactKey = ScreenControlPolicy.clickTarget(q, controls)
            if (exactKey != null) {
                return controls.firstOrNull { it.key == exactKey } to null
            }
        }

        // 2. Unambiguous substring match across visible enabled clickable controls
        val visibleEnabled = controls.filter { it.visible && it.enabled }
        for (q in candidates) {
            val needle = q.lowercase(Locale.ROOT)
            val matched = visibleEnabled.filter { ctrl ->
                listOf(ctrl.text, ctrl.description, ctrl.resourceId.substringAfter(":id/", ""))
                    .any { it.isNotBlank() && it.lowercase(Locale.ROOT).contains(needle) }
            }.distinctBy { it.key }
            if (matched.size == 1) return matched.single() to null
            if (matched.size > 1 && q.equals(targetLabel.trim(), ignoreCase = true)) {
                return null to "Screen par '$targetLabel' jaise ${matched.size} buttons hain — exact option batayein."
            }
        }
        return null to null
    }

    suspend fun executeGoal(
        context: Context,
        appName: String,
        goal: String,
        actionType: String = "auto",
        targetLabel: String = "",
        inputText: String = "",
        scrollIfNeeded: Boolean = true,
        allowVisionFallback: Boolean = true
    ): JsonObject {
        val out = JsonObject()
        val a11y = IshaAccessibilityService.instance
        if (a11y == null) {
            out.addProperty("status", "permission_needed")
            out.addProperty("message", "Universal App Controller ke liye ISHA Accessibility Service ON karna zaroori hai Boss.")
            return out
        }

        // 1. Resolve & optionally launch unfamiliar/target app cleanly
        var targetPackage: String? = null
        var resolvedAppName = appName.trim()
        if (appName.isNotBlank()) {
            var launchIntent = IshaToolRegistry.resolveAppIntent(context, appName)
            targetPackage = launchIntent?.`package` ?: launchIntent?.component?.packageName
            if (launchIntent == null || targetPackage.isNullOrBlank()) {
                val discovered = discoverInstalledApps(context, appName)
                val exactMatch = discovered.firstOrNull { it.appName.equals(appName.trim(), ignoreCase = true) }
                    ?: discovered.firstOrNull()
                if (exactMatch != null) {
                    targetPackage = exactMatch.packageName
                    resolvedAppName = exactMatch.appName
                    if (launchIntent == null) {
                        launchIntent = IshaToolRegistry.resolveAppIntent(context, exactMatch.packageName)
                    }
                }
            }
            if (launchIntent == null && targetPackage == null) {
                out.addProperty("status", "not_found")
                out.addProperty("message", "Device par '$appName' app install nahi mila Boss.")
                return out
            }
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val currentPkg = a11y.inspectScreenControls()?.first
                if (targetPackage == null || !targetPackage.equals(currentPkg, ignoreCase = true)) {
                    runCatching { context.startActivity(launchIntent) }
                    for (poll in 0 until 15) {
                        delay(400L)
                        val livePkg = a11y.inspectScreenControls()?.first.orEmpty()
                        if (targetPackage != null && livePkg.equals(targetPackage, ignoreCase = true)) break
                        if (targetPackage == null && livePkg.isNotBlank() && livePkg != context.packageName) break
                    }
                    delay(450L)
                }
            }
        }

        val beforeTuple = a11y.inspectScreenControls(expectedPackage = null)
        if (beforeTuple == null) {
            out.addProperty("status", "blocked")
            out.addProperty("message", "Screen abhi locked ya inaccessible hai — pehle phone unlock karein Boss.")
            return out
        }

        val (beforePkg, beforeControls) = beforeTuple
        val effectivePkg = targetPackage ?: beforePkg
        if (targetPackage != null && beforePkg != targetPackage && beforePkg == context.packageName) {
            out.addProperty("status", "error")
            out.addProperty("message", "$resolvedAppName foreground mein open nahi ho paya.")
            return out
        }

        val normAction = actionType.trim().lowercase(Locale.ROOT).ifBlank {
            if (inputText.isNotBlank()) "type" else "auto"
        }

        // Inspection-only mode: expose structured screen elements cleanly (with Layer-05 AI Vision fallback if opaque)
        if (normAction == "inspect" || normAction == "read") {
            val summary = buildScreenElementSummary(beforePkg, beforeControls)
            val labeledControls = beforeControls.count {
                it.text.isNotBlank() || it.description.isNotBlank()
            }
            if (labeledControls < 2 && allowVisionFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val visionRes = IshaScreenVisionEngine.analyzeAndActWithVision(
                    context = context,
                    goal = goal.ifBlank { "Describe visible screen controls and content" },
                    tapIfFound = false,
                    a11y = a11y
                )
                if (visionRes.get("status")?.asString == "success") {
                    visionRes.addProperty("controls_count", beforeControls.size)
                    visionRes.add("elements", controlsToJsonArray(beforeControls.take(15)))
                    return visionRes
                }
            }
            out.addProperty("status", "success")
            out.addProperty("verified", true)
            out.addProperty("layer_used", ControlLayer.ACCESSIBILITY_AUTOMATION.shortLabel)
            out.addProperty("package_name", beforePkg)
            out.addProperty("controls_count", beforeControls.size)
            out.add("elements", controlsToJsonArray(beforeControls.take(25)))
            out.addProperty("message", summary)
            return out
        }

        // Check Workflow Memory for learned hint
        val learned = IshaPluginManager.findMatchingWorkflow(context, effectivePkg.ifBlank { resolvedAppName }, goal)
        val effectiveTarget = targetLabel.ifBlank { learned?.targetLabel.orEmpty() }
        val beforeSig = screenSignature(beforeControls)

        // Navigation Back action
        if (normAction == "back") {
            val backed = a11y.performGlobalActionByKey("back")
            delay(500L)
            val afterTuple = a11y.inspectScreenControls(expectedPackage = null)
            val afterPkg = afterTuple?.first.orEmpty()
            val afterControls = afterTuple?.second.orEmpty()
            val changed = backed && (afterPkg != beforePkg || screenSignature(afterControls) != beforeSig)
            out.addProperty("status", if (backed) "success" else "error")
            out.addProperty("verified", changed)
            out.addProperty("package_name", afterPkg.ifBlank { beforePkg })
            out.add("visible_controls", controlsToJsonArray(afterControls.take(22)))
            out.addProperty("message", if (backed) "Previous screen par back kar diya Boss." else "Back navigation dispatch nahi ho paya.")
            return out
        }

        // Swipe gesture actions (Reels/Shorts/Carousel navigation)
        if (normAction in setOf("swipe_up", "swipe_down", "swipe_left", "swipe_right")) {
            val dir = normAction.removePrefix("swipe_")
            val swiped = a11y.performSwipeDirection(dir)
            delay(750L)
            val afterTuple = a11y.inspectScreenControls(expectedPackage = null)
            val afterPkg = afterTuple?.first.orEmpty()
            val afterControls = afterTuple?.second.orEmpty()
            val changed = swiped && (afterPkg != beforePkg || screenSignature(afterControls) != beforeSig)
            out.addProperty("status", if (swiped) "success" else "error")
            out.addProperty("verified", changed || swiped)
            out.addProperty("package_name", afterPkg.ifBlank { beforePkg })
            out.add("visible_controls", controlsToJsonArray(afterControls.take(22)))
            out.addProperty("message", if (swiped) "Screen par $dir swipe kar diya Boss." else "Swipe dispatch nahi hua.")
            return out
        }

        // Double tap center / target action
        if (normAction == "double_tap") {
            val tapped = a11y.performInstagramCenterDoubleTap()
            delay(650L)
            val afterTuple = a11y.inspectScreenControls(expectedPackage = null)
            val afterControls = afterTuple?.second.orEmpty()
            out.addProperty("status", if (tapped) "success" else "error")
            out.addProperty("verified", tapped)
            out.addProperty("package_name", afterTuple?.first.orEmpty().ifBlank { beforePkg })
            out.add("visible_controls", controlsToJsonArray(afterControls.take(22)))
            out.addProperty("message", if (tapped) "Screen par double-tap execute kar diya Boss." else "Double-tap execute nahi ho paya.")
            return out
        }

        // Check if requested action is typing (with optional IME Enter submit)
        val submitAfterType = normAction == "type_and_submit" || normAction == "search"
        if (normAction == "type" || submitAfterType || (normAction == "auto" && inputText.isNotBlank())) {
            if (inputText.isBlank()) {
                out.addProperty("status", "error")
                out.addProperty("message", "Type karne ke liye text khali hai Boss.")
                return out
            }
            val (inputCtrl, errMsg) = findBestControl(effectiveTarget, goal, beforeControls, wantEditable = true)
            if (inputCtrl == null) {
                if (errMsg == null && allowVisionFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val visionType = IshaScreenVisionEngine.analyzeAndActWithVision(
                        context = context,
                        goal = goal,
                        targetLabel = effectiveTarget,
                        tapIfFound = true,
                        inputText = inputText,
                        a11y = a11y
                    )
                    if (visionType.get("status")?.asString == "success") {
                        return visionType
                    }
                }
                out.addProperty("status", "blocked")
                out.add("visible_controls", controlsToJsonArray(beforeControls.take(22)))
                out.addProperty("message", errMsg ?: "Screen par compatible editable box nahi mila.")
                return out
            }
            val typed = if (submitAfterType) {
                a11y.performTypeAndSubmit(inputText, expectedPackage = beforePkg, preferredKey = inputCtrl.key)
            } else {
                a11y.typeIntoControlByKey(inputCtrl.key, inputText, expectedPackage = beforePkg)
            }
            delay(if (submitAfterType) 1_100L else 380L)
            val afterTuple = a11y.inspectScreenControls(expectedPackage = beforePkg)
            val afterControls = afterTuple?.second.orEmpty()
            val verifiedTyped = typed && (submitAfterType ||
                a11y.hasExactEditableText(inputText, beforePkg) ||
                afterControls.any { it.editable && it.text.contains(inputText.trim(), ignoreCase = true) })
            if (verifiedTyped) {
                IshaPluginManager.saveAppWorkflow(
                    context = context,
                    packageName = beforePkg,
                    appName = resolvedAppName.ifBlank { beforePkg },
                    goalPattern = goal.ifBlank { "type $effectiveTarget" },
                    targetLabel = effectiveTarget.ifBlank { inputCtrl.text.ifBlank { inputCtrl.description } },
                    actionType = if (submitAfterType) "type_and_submit" else "type",
                    stepsSummary = "Opened ${resolvedAppName.ifBlank { beforePkg }} -> typed into input"
                )
            }
            out.addProperty("status", if (verifiedTyped) "success" else "error")
            out.addProperty("verified", verifiedTyped)
            out.addProperty("package_name", afterTuple?.first ?: beforePkg)
            out.add("visible_controls", controlsToJsonArray(afterControls.take(22)))
            out.addProperty("message", if (verifiedTyped) {
                if (submitAfterType) "Screen par '$inputText' search/submit aur verify kar diya Boss."
                else "Screen par '$inputText' type aur verify kar diya Boss."
            } else {
                "Text input verify nahi ho paya (protected ya read-only screen ho sakti hai)."
            })
            return out
        }

        // Explicit scroll action (with swipe fallback for RecyclerView/ViewPager feeds)
        if (normAction == "scroll" || normAction == "scroll_down" || normAction == "scroll_up") {
            val down = normAction != "scroll_up"
            var scrolled = a11y.scrollWindow(down = down, expectedPackage = beforePkg)
            if (!scrolled) {
                scrolled = a11y.performSwipeDirection(if (down) "up" else "down")
            }
            delay(450L)
            val afterControls = a11y.inspectScreenControls(expectedPackage = beforePkg)?.second.orEmpty()
            val changed = scrolled && screenSignature(afterControls) != beforeSig
            out.addProperty("status", if (scrolled) "success" else "error")
            out.addProperty("verified", changed)
            out.addProperty("package_name", beforePkg)
            out.add("visible_controls", controlsToJsonArray(afterControls.take(22)))
            out.addProperty("message", if (changed) {
                "Screen ${if (down) "niche" else "upar"} scroll ho gaya Boss."
            } else {
                "Screen scroll nahi hua (list end ya non-scrollable screen ho sakti hai)."
            })
            return out
        }

        // Tap / Auto navigation with bounded scroll-to-find & popup recovery
        var currentPkg = beforePkg
        var currentControls = beforeControls
        var matchedCtrl: ScreenControl? = null
        var matchError: String? = null
        val maxScrollRetries = if (scrollIfNeeded) 2 else 0

        for (attempt in 0..maxScrollRetries) {
            val (found, err) = findBestControl(effectiveTarget, goal, currentControls, wantEditable = false)
            if (err != null) {
                matchError = err
                break
            }
            if (found != null) {
                matchedCtrl = found
                break
            }
            if (attempt == 0) {
                val (dismissed, _) = a11y.dismissInterruptingDialogsOrAds(fallbackToBack = false)
                if (dismissed) {
                    delay(350L)
                    val refreshed = a11y.inspectScreenControls(expectedPackage = null)
                    if (refreshed != null) {
                        currentPkg = refreshed.first
                        currentControls = refreshed.second
                        val (afterPopup, errPopup) = findBestControl(effectiveTarget, goal, currentControls, wantEditable = false)
                        if (errPopup != null) {
                            matchError = errPopup
                            break
                        }
                        if (afterPopup != null) {
                            matchedCtrl = afterPopup
                            break
                        }
                    }
                }
            }
            if (attempt < maxScrollRetries && a11y.scrollWindow(down = true, expectedPackage = currentPkg)) {
                delay(420L)
                val scrolledSnapshot = a11y.inspectScreenControls(expectedPackage = currentPkg)
                if (scrolledSnapshot != null) {
                    currentControls = scrolledSnapshot.second
                }
            } else {
                break
            }
        }

        if (matchedCtrl == null) {
            if (matchError == null && allowVisionFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val visionRes = IshaScreenVisionEngine.analyzeAndActWithVision(
                    context = context,
                    goal = goal,
                    targetLabel = effectiveTarget,
                    tapIfFound = true,
                    a11y = a11y
                )
                if (visionRes.get("status")?.asString == "success") {
                    return visionRes
                }
                visionRes.get("vision_summary")?.asString?.takeIf { it.isNotBlank() }?.let {
                    out.addProperty("vision_summary", it)
                }
                out.addProperty("vision_fallback_attempted", true)
            }
            out.addProperty("status", if (matchError != null) "needs_clarification" else "not_found")
            out.addProperty("verified", false)
            out.addProperty("package_name", currentPkg)
            out.add("available_elements", controlsToJsonArray(currentControls.take(12)))
            out.addProperty(
                "message",
                matchError ?: "Screen par '${effectiveTarget.ifBlank { goal }}' button nahi mila. Available options scan kar liye hain."
            )
            return out
        }

        val clicked = a11y.clickControlByKey(matchedCtrl.key, expectedPackage = currentPkg)
        delay(480L)
        val afterSnapshot = a11y.inspectScreenControls(expectedPackage = null)
        val afterPkg = afterSnapshot?.first.orEmpty()
        val afterSig = afterSnapshot?.second?.let { screenSignature(it) }.orEmpty()
        val screenChanged = clicked && (afterPkg != currentPkg || afterSig != screenSignature(currentControls))
        val resShort = matchedCtrl.resourceId.substringAfter(":id/", "").ifBlank { matchedCtrl.resourceId }
        val targetDisplay = matchedCtrl.text
            .ifBlank { matchedCtrl.description }
            .ifBlank { resShort }
            .ifBlank { effectiveTarget }
            .ifBlank { matchedCtrl.key }

        if (clicked && screenChanged) {
            IshaPluginManager.saveAppWorkflow(
                context = context,
                packageName = currentPkg,
                appName = resolvedAppName.ifBlank { currentPkg },
                goalPattern = goal.ifBlank { targetDisplay },
                targetLabel = targetDisplay,
                actionType = "tap",
                stepsSummary = "Tapped '$targetDisplay' in ${resolvedAppName.ifBlank { currentPkg }}"
            )
        }

        out.addProperty("status", if (clicked) "success" else "error")
        out.addProperty("verified", screenChanged)
        out.addProperty("tapped_label", targetDisplay)
        out.addProperty("package_name", currentPkg)
        out.addProperty("after_package", afterPkg)
        out.addProperty("workflow_learned", clicked && screenChanged)
        out.add("visible_controls", controlsToJsonArray((afterSnapshot?.second ?: currentControls).take(22)))
        out.addProperty(
            "message",
            when {
                clicked && screenChanged -> "UI action '$targetDisplay' execute aur screen transition verify ho gaya Boss."
                clicked -> "'$targetDisplay' tap kiya gaya, lekin screen state change confirm nahi hui."
                else -> "'$targetDisplay' par tap dispatch nahi ho paya."
            }
        )
        return out
    }

    private fun screenSignature(controls: List<ScreenControl>): String =
        controls.take(25).joinToString("|") { "${it.text}:${it.description}:${it.editable}:${it.enabled}" }

    private fun controlsToJsonArray(controls: List<ScreenControl>): JsonArray = JsonArray().apply {
        for (c in controls) {
            val label = c.text.ifBlank { c.description }.ifBlank { c.resourceId.substringAfter(":id/", "") }
            if (label.isBlank() && !c.editable) continue
            add(JsonObject().apply {
                addProperty("label", label.take(60))
                addProperty("editable", c.editable)
                addProperty("enabled", c.enabled)
                if (c.resourceId.isNotBlank()) addProperty("id", c.resourceId.substringAfter(":id/", c.resourceId))
            })
        }
    }

    private fun buildScreenElementSummary(pkg: String, controls: List<ScreenControl>): String {
        val buttons = controls.filter { !it.editable }.mapNotNull {
            it.text.ifBlank { it.description }.takeIf { s -> s.isNotBlank() }
        }.distinct().take(12)
        val inputs = controls.count { it.editable && !it.password }
        return buildString {
            append("Active app: $pkg | Buttons (${buttons.size}): ${buttons.joinToString(", ").ifBlank { "none" }}")
            if (inputs > 0) append(" | Editable fields: $inputs")
        }
    }

    private val STOP_WORDS = setOf(
        "open", "kholo", "click", "tap", "button", "karo", "kro", "kar", "do",
        "the", "and", "par", "mein", "me", "pe", "ko", "se", "please", "app", "screen"
    )
}
