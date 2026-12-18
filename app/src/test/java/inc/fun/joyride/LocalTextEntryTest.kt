package inc.`fun`.joyride.skydive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * fix1 tests: the verified text-entry chain (ordering, fallbacks,
 * password refusal), the launcher-search node shape that stalled the
 * on-device run, open_app validation, and app-label matching.
 */
class LocalTextEntryTest {

    /** A scripted field: each mechanism can be made to refuse or to lie. */
    private class FakeField(
        var setTextOk: Boolean = true,
        var pasteOk: Boolean = true,
        var editorOk: Boolean = true,
        var setTextLies: Boolean = false,
        override val password: Boolean = false,
    ) : TextFieldPort {
        val calls = ArrayList<String>()
        var field = ""
        var hint = false

        override fun focus(): Boolean { calls += "focus"; return true }
        override fun existingText(): String = if (hint) "" else field
        override fun currentText(): String = field
        override fun setText(fullText: String): Boolean {
            calls += "set_text"
            if (setTextOk && !setTextLies) field = fullText
            return setTextOk
        }
        override fun paste(text: String): Boolean {
            calls += "paste"
            if (pasteOk) field += text
            return pasteOk
        }
        override suspend fun editorCommit(text: String): Boolean {
            calls += "editor"
            if (editorOk) field += text
            return editorOk
        }
    }

    @Test fun setTextIsTriedFirstAndVerified() = runBlocking {
        val field = FakeField()
        val result = TextEntry.enter(field, "Clock")
        assertEquals(TextEntry.Result.Ok("set_text"), result)
        assertEquals(listOf("focus", "set_text"), field.calls)
        assertEquals("Clock", field.field)
    }

    @Test fun pasteIsTheFallbackWhenSetTextRefuses() = runBlocking {
        val field = FakeField(setTextOk = false)
        val result = TextEntry.enter(field, "Clock")
        assertEquals(TextEntry.Result.Ok("paste"), result)
        assertEquals(listOf("focus", "set_text", "paste"), field.calls)
    }

    @Test fun unverifiedSetTextFallsThroughToPaste() = runBlocking {
        // set_text claims success but the text never appears: not a success.
        val field = FakeField(setTextLies = true)
        val result = TextEntry.enter(field, "Clock")
        assertEquals(TextEntry.Result.Ok("paste"), result)
        assertEquals(listOf("focus", "set_text", "paste"), field.calls)
    }

    @Test fun editorIsTheLastResort() = runBlocking {
        val field = FakeField(setTextOk = false, pasteOk = false)
        val result = TextEntry.enter(field, "Clock")
        assertEquals(TextEntry.Result.Ok("editor"), result)
        assertEquals(listOf("focus", "set_text", "paste", "editor"), field.calls)
    }

    @Test fun totalFailureReportsEveryReason() = runBlocking {
        val field = FakeField(setTextOk = false, pasteOk = false, editorOk = false)
        val result = TextEntry.enter(field, "Clock")
        val failed = result as TextEntry.Result.Failed
        assertEquals(3, failed.reasons.size)
        assertTrue(failed.reasons[0].contains("set_text"))
        assertTrue(failed.reasons[1].contains("paste"))
        assertTrue(failed.reasons[2].contains("editor"))
    }

    @Test fun passwordFieldIsRefusedBeforeAnyMechanism() = runBlocking {
        val field = FakeField(password = true)
        val result = TextEntry.enter(field, "hunter2")
        assertEquals(TextEntry.Result.PasswordRefused, result)
        assertTrue(field.calls.isEmpty())
        assertEquals("", field.field)
    }

    @Test fun typingAppendsToExistingText() = runBlocking {
        val field = FakeField()
        field.field = "clo"
        val result = TextEntry.enter(field, "ck")
        assertEquals(TextEntry.Result.Ok("set_text"), result)
        assertEquals("clock", field.field)
    }

    // --- The Pixel Launcher search field shape -----------------------------

    private fun raw(
        role: String = "TextView", text: String = "", desc: String = "",
        clickable: Boolean = false, editable: Boolean = false,
        focusable: Boolean = false, inputFocused: Boolean = false,
        children: List<RawNode> = emptyList(),
    ) = RawNode(
        role = role, text = text, desc = desc,
        left = 0, top = 0, right = 100, bottom = 100,
        visible = true, clickable = clickable, longClickable = false,
        scrollable = false, editable = editable, focused = false,
        inputFocused = inputFocused, focusable = focusable, checkable = false,
        checked = false, selected = false, enabled = true, password = false,
        children = children)

    /**
     * The drawer search session's field: an EditText-class node that does
     * NOT report itself editable — it only shows up as input-focused.
     * Pruning must keep it, and node-targeted typing must be valid for it.
     */
    @Test fun launcherSearchFieldSurvivesPruningAndAcceptsType() {
        val tree = raw(role = "FrameLayout", children = listOf(
            raw(role = "LinearLayout", clickable = true, children = listOf(
                raw(role = "EditText", editable = false, focusable = true, inputFocused = true),
            )),
            raw(text = "Clock", clickable = true),
        ))
        val flat = LocalTree.flatten(tree)
        val field = flat.nodes.first { it.role == "EditText" }
        assertFalse(field.editable)
        assertTrue(field.focused)
        val obs = Observation(1, 1, "com.google.android.apps.nexuslauncher", 1080, 2400,
            flat.nodes, flat.focusedNode, truncated = false, lastResult = "none")
        val result = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"type","text":"Clock","node":${field.id}}],"done":false}""",
            obs, 1)
        assertTrue("expected Ok, got $result", result is PlanValidator.Result.Ok)
    }

    @Test fun typeIntoPlainLabelIsRejected() {
        val nodes = listOf(
            TreeNodeData(1, "FrameLayout", "", "", 0, 0, 100, 100,
                clickable = false, longClickable = false, scrollable = false,
                editable = false, focused = false, checkable = false, checked = false,
                selected = false, enabled = true, password = false),
            TreeNodeData(2, "TextView", "Just a label", "", 0, 0, 100, 100,
                clickable = false, longClickable = false, scrollable = false,
                editable = false, focused = false, checkable = false, checked = false,
                selected = false, enabled = true, password = false),
        )
        val obs = Observation(1, 1, "com.example", 1080, 2400, nodes, -1,
            truncated = false, lastResult = "none")
        val result = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"type","text":"hi","node":2}],"done":false}""", obs, 1)
        assertTrue(result is PlanValidator.Result.Invalid)
    }

    // --- open_app ------------------------------------------------------------

    @Test fun openAppValidatesAndMatchesLabels() {
        val obs = Observation(1, 1, "com.example", 1080, 2400, emptyList(), -1,
            truncated = false, lastResult = "none")
        val ok = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"open_app","text":"Clock"}],"done":false}""", obs, 1)
        assertTrue(ok is PlanValidator.Result.Ok)
        val blank = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"open_app","text":""}],"done":false}""", obs, 1)
        assertTrue(blank is PlanValidator.Result.Invalid)

        val candidates = listOf(
            "Clock" to "com.google.android.deskclock",
            "Clockwork" to "com.example.clockwork",
            "Messages" to "com.google.android.apps.messaging",
        )
        assertEquals("com.google.android.deskclock", LocalApps.matchLabel("clock", candidates))
        assertEquals("com.google.android.deskclock", LocalApps.matchLabel("Clock", candidates))
        assertEquals("com.example.clockwork", LocalApps.matchLabel("Clockw", candidates))
        assertNull(LocalApps.matchLabel("Nope", candidates))
        assertNull(LocalApps.matchLabel("", candidates))
    }

    @Test fun openAppAndTypedNodeRoundTripThroughPlanJson() {
        val plan = ActionPlan(3, 2, listOf(
            PlanAction("open_app", text = "Clock"),
            PlanAction("type", node = 7, text = "timer"),
        ), say = "go", done = false)
        val parsed = ActionPlan.fromJson(org.json.JSONObject(plan.toJson().toString()))
        assertEquals(plan, parsed)
    }
}
