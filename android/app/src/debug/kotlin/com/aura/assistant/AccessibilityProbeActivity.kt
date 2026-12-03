package com.aura.assistant

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.aura.assistant.execution.ExecutionEngine
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.*
import java.io.File

/** Debug-only controlled fixture. No user apps, network, messages, or arbitrary commands. */
class AccessibilityProbeActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var container: LinearLayout
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var alternate: EditText
    private lateinit var password: EditText
    private lateinit var scroll: ScrollView
    private lateinit var targetButton: Button
    private var clicks = 0
    private var duplicates = 0
    private var running = false
    private val observations = JsonArray()
    private var typingDiagnostic = JsonObject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 48, 24, 24)
            isFocusableInTouchMode = true
        }
        fun label(text: String) = TextView(this).apply { this.text = text; textSize = 17f; container.addView(this) }
        label("ISHA screen-control test · local dummy data")
        status = label("Enable ISHA Test Accessibility, then run checks.")
        Button(this).apply { text = "Run screen checks"; setOnClickListener { runChecks() }; container.addView(this) }
        Button(this).apply { text = "Check screen-off guard"; setOnClickListener { checkScreenOffGuard() }; container.addView(this) }
        targetButton = Button(this).apply { text = "ISHA probe target"; setOnClickListener { clicks++ }; container.addView(this) }
        val duplicateRow = LinearLayout(this)
        repeat(2) {
            duplicateRow.addView(Button(this).apply {
                text = "ISHA duplicate"
                setOnClickListener { duplicates++ }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        container.addView(duplicateRow)
        input = EditText(this).apply { hint = "Dummy input"; isSingleLine = true; container.addView(this) }
        alternate = EditText(this).apply { hint = "Second input"; visibility = View.GONE; container.addView(this) }
        password = EditText(this).apply {
            hint = "Dummy password · never type"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            visibility = View.GONE
            container.addView(this)
        }
        label("ISHA probe text 999") // Non-editable text must not count as typing evidence.
        scroll = ScrollView(this)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        repeat(80) { index -> rows.addView(TextView(this).apply { text = "Dummy list row $index"; textSize = 22f; setPadding(12, 22, 12, 22) }) }
        scroll.addView(rows)
        container.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(container)
    }

    private fun service(): IshaAccessibilityService {
        val service = checkNotNull(IshaAccessibilityService.instance) { "ISHA Test Accessibility is not connected" }
        check(service.rootInActiveWindow?.packageName?.toString() == packageName) { "Fixture is no longer foreground; stopped" }
        return service
    }

    private suspend fun until(check: () -> Boolean): Boolean {
        repeat(30) { if (check()) return true; delay(40) }
        return check()
    }

    private fun record(name: String, passed: Boolean, started: Long) {
        observations.add(JsonObject().apply {
            addProperty("case", name); addProperty("passed", passed)
            addProperty("elapsed_ms", SystemClock.elapsedRealtime() - started)
        })
        persist()
    }

    private fun persist() {
        File(filesDir, "accessibility-probe.json").writeText(JsonObject().apply {
            addProperty("device", android.os.Build.MODEL)
            addProperty("android", android.os.Build.VERSION.RELEASE)
            addProperty("package", packageName)
            addProperty("running", running)
            add("checks", observations)
            add("typing_readback", typingDiagnostic)
        }.toString())
    }

    private fun runChecks() {
        if (running) return
        running = true
        observations.asList().clear()
        typingDiagnostic = JsonObject()
        clicks = 0; duplicates = 0
        input.setText("")
        alternate.visibility = View.GONE
        password.visibility = View.GONE
        scroll.scrollTo(0, 0)
        status.text = "Checking actual button, field and scroll state…"
        scope.launch {
            try {
                delay(250)
                suspend fun checkCase(name: String, check: suspend () -> Boolean) {
                    service()
                    val started = SystemClock.elapsedRealtime()
                    record(name, check(), started)
                }
                checkCase("exact_label_tap") { service().performClickByText("ISHA probe target", packageName) && until { clicks == 1 } }
                checkCase("changed_control_no_stale_tap") {
                    val stale = service().rootInActiveWindow?.findAccessibilityNodeInfosByText("ISHA probe target")?.firstOrNull { it.isClickable }
                    targetButton.text = "Changed probe target"
                    delay(150)
                    val rejected = stale != null && !service().clickNodeOrTap(stale) && clicks == 1
                    targetButton.text = "ISHA probe target"
                    delay(150)
                    rejected
                }
                checkCase("duplicate_label_no_tap") { !service().performClickByText("ISHA duplicate", packageName) && duplicates == 0 }
                checkCase("partial_label_no_tap") { !service().performClickByText("ISHA probe", packageName) && clicks == 1 }
                checkCase("autonomous_partial_label_no_tap") { !service().armAutonomousUiAction(listOf("ISHA probe")) && clicks == 1 }
                checkCase("missing_label_no_navigation") { !service().performClickByText("Missing ISHA control", packageName) && service().rootInActiveWindow?.packageName?.toString() == packageName }
                checkCase("wrong_package_no_tap") { !service().performClickByText("ISHA probe target", "invalid.package") && clicks == 1 }
                input.requestFocus()
                delay(150)
                checkCase("type_and_exact_field_readback") {
                    val dispatched = service().performTypeText("ISHA probe text 123", packageName)
                    val observed = until { input.text.toString() == "ISHA probe text 123" && service().hasExactEditableText("ISHA probe text 123", packageName) }
                    typingDiagnostic = JsonObject().apply {
                        addProperty("dispatched", dispatched)
                        addProperty("field_matches", input.text.toString() == "ISHA probe text 123")
                        addProperty("evidence_matched", observed)
                    }
                    dispatched && observed
                }
                checkCase("matching_prefix_is_not_verified") { !service().hasExactEditableText("ISHA probe text 999", packageName) }
                input.setText("")
                checkCase("noneditable_text_is_not_evidence") { !service().hasExactEditableText("ISHA probe text 999", packageName) }
                password.visibility = View.VISIBLE
                password.requestFocus()
                delay(150)
                checkCase("password_field_not_typed") { !service().performTypeText("dummy-secret", packageName) && password.text.isEmpty() }
                password.visibility = View.GONE
                alternate.visibility = View.VISIBLE
                container.requestFocus()
                delay(150)
                checkCase("multiple_unfocused_fields_no_type") { !service().performTypeText("ambiguous", packageName) && input.text.isEmpty() && alternate.text.isEmpty() }
                alternate.visibility = View.GONE
                input.requestFocus()
                delay(150)
                checkCase("wrong_package_no_type") { !service().performTypeText("wrong-app", "invalid.package") && input.text.isEmpty() }
                checkCase("shared_runner_typing_verified") {
                    val result = withContext(Dispatchers.IO) { ExecutionEngine.executeTool(this@AccessibilityProbeActivity, "type_message",
                        JsonObject().apply { addProperty("text", "ISHA runner text 456") }) }
                    input.text.toString() == "ISHA runner text 456" && result.get("verified")?.asBoolean == true
                }
                checkCase("nested_scroll_actual_movement") {
                    val before = scroll.scrollY
                    service().scrollWindow(true, packageName) && until { scroll.scrollY > before }
                }
                checkCase("wrong_package_no_scroll") {
                    val before = scroll.scrollY
                    !service().scrollWindow(true, "invalid.package") && scroll.scrollY == before
                }
                val passed = observations.count { it.asJsonObject.get("passed").asBoolean }
                status.text = "Screen checks: $passed/${observations.size()} passed"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { status.text = "Stopped: ${error.message}" }
            finally { running = false; persist() }
        }
    }

    private fun checkScreenOffGuard() {
        if (running) return
        status.text = "Turn the screen off within 2 seconds to check the guard."
        scope.launch {
            delay(2_000)
            val power = getSystemService(android.os.PowerManager::class.java)
            val keyguard = getSystemService(android.app.KeyguardManager::class.java)
            val blockedState = power?.isInteractive == false || keyguard?.isKeyguardLocked == true
            val a11y = IshaAccessibilityService.instance
            val before = input.text.toString()
            val beforeClicks = clicks
            val result = JsonObject().apply {
                addProperty("locked_or_screen_off", blockedState)
                addProperty("service_connected", a11y != null)
                // Execute negative tests only once Android actually reports the blocked state.
                if (blockedState && a11y != null) {
                    addProperty("tap_rejected", !a11y.performTap(100f, 100f))
                    addProperty("label_tap_rejected", !a11y.performClickByText("ISHA probe target", packageName))
                    addProperty("typing_rejected", !a11y.performTypeText("screen-off-test", packageName))
                    addProperty("scroll_rejected", !a11y.scrollWindow(true, packageName))
                    addProperty("fixture_unchanged", input.text.toString() == before && clicks == beforeClicks)
                }
            }
            File(filesDir, "accessibility-lock-probe.json").writeText(result.toString())
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
