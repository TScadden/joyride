package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

/**
 * Phase 2 pure-layer tests: the plan validator that stands between the
 * model and the phone, the model catalog pins, and the benchmark list.
 * The model itself and the llama.cpp engine are device-only and are not
 * exercised here.
 */
class Phase2PlannerTest {
    private fun node(
        id: Int, text: String = "", desc: String = "",
        clickable: Boolean = false, longClickable: Boolean = false,
        scrollable: Boolean = false, editable: Boolean = false,
        enabled: Boolean = true, password: Boolean = false,
    ) = TreeNodeData(id, "Button", text, desc, 0, 0, 100, 100,
        clickable = clickable, longClickable = longClickable, scrollable = scrollable,
        editable = editable, focused = false, checkable = false, checked = false,
        selected = false, enabled = enabled, password = password)

    /** Root, a Start button (2), a password field (3), a label (4), an editor (5). */
    private fun obs(withEditor: Boolean = true): Observation {
        val nodes = mutableListOf(
            node(1),
            node(2, text = "Start", clickable = true, longClickable = true),
            node(3, desc = "Password", editable = true, password = true),
            node(4, text = "Hello"),
        )
        if (withEditor) nodes += node(5, desc = "Message", editable = true)
        return Observation(7, 1, "com.example", 1080, 2400, nodes, -1,
            truncated = false, lastResult = "none")
    }

    private fun invalid(text: String, observation: Observation = obs()): List<String> {
        val result = PlanValidator.parseAndValidate(text, observation, 1)
        if (result is PlanValidator.Result.Ok) fail("expected Invalid, got Ok: ${result.plan}")
        return (result as PlanValidator.Result.Invalid).errors
    }

    // --- Validator: happy paths -------------------------------------------

    @Test fun validPlanParsesAndFoldsExpect() {
        val result = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"tap","node":2},{"op":"expect","any_change":true}],
               "say":"Starting","done":false}""", obs(), 42)
        val plan = (result as PlanValidator.Result.Ok).plan
        assertEquals(42L, plan.planId)
        assertEquals(7L, plan.forObs)
        assertEquals(1, plan.actions.size)
        assertEquals("tap", plan.actions[0].op)
        assertEquals(Expect.Kind.ANY_CHANGE, plan.actions[0].expect.kind)
        assertFalse(plan.done)
    }

    @Test fun fencedJsonIsExtracted() {
        val result = PlanValidator.parseAndValidate(
            "Here is the plan:\n```json\n{\"actions\":[],\"done\":true,\"say\":\"All set\"}\n```",
            obs(), 1)
        val plan = (result as PlanValidator.Result.Ok).plan
        assertTrue(plan.done)
        assertEquals("All set", plan.say)
    }

    @Test fun typeIntoEditableFieldIsValid() {
        val result = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"type","text":"hello"},{"op":"key","key":"enter_safe"}],
               "say":"Typing","done":false}""", obs(), 1)
        assertTrue(result is PlanValidator.Result.Ok)
    }

    // --- Validator: rejections ---------------------------------------------

    @Test fun proseWithoutJsonIsRejected() {
        assertTrue(invalid("I will tap the Start button now.").isNotEmpty())
    }

    @Test fun unknownNodeIsRejected() {
        val errors = invalid("""{"actions":[{"op":"tap","node":99}],"done":false}""")
        assertTrue(errors.joinToString().contains("99"))
    }

    @Test fun passwordNodeTapIsRejected() {
        val errors = invalid("""{"actions":[{"op":"tap","node":3}],"done":false}""")
        assertTrue(errors.joinToString().contains("password"))
    }

    @Test fun tapOnNonClickableNodeIsRejected() {
        assertTrue(invalid("""{"actions":[{"op":"tap","node":4}],"done":false}""").isNotEmpty())
    }

    @Test fun typeWithoutEditableFieldIsRejected() {
        val errors = invalid("""{"actions":[{"op":"type","text":"hi"}],"done":false}""",
            obs(withEditor = false).let { base ->
                // Remove the password field too: no editable node at all.
                Observation(base.obsId, base.windowGen, base.app, base.width, base.height,
                    base.nodes.filter { !it.editable }, base.focusedNode, base.truncated,
                    base.lastResult)
            })
        assertTrue(errors.joinToString().contains("editable"))
    }

    @Test fun emptyPlanMustBeDone() {
        assertTrue(invalid("""{"actions":[],"done":false}""").isNotEmpty())
        assertTrue(PlanValidator.parseAndValidate(
            """{"actions":[],"done":true,"say":"Finished"}""", obs(), 1)
            is PlanValidator.Result.Ok)
    }

    @Test fun tooManyActionsAreRejected() {
        val taps = (1..PlanValidator.MAX_ACTIONS + 1)
            .joinToString(",") { """{"op":"tap","node":2}""" }
        assertTrue(invalid("""{"actions":[$taps],"done":false}""").isNotEmpty())
    }

    @Test fun unknownKeyAndDirectionAreRejected() {
        assertTrue(invalid("""{"actions":[{"op":"key","key":"volume_up"}],"done":false}""")
            .isNotEmpty())
        assertTrue(invalid("""{"actions":[{"op":"scroll","dir":"left"}],"done":false}""")
            .isNotEmpty())
    }

    @Test fun unknownOpIsRejected() {
        assertTrue(invalid("""{"actions":[{"op":"teleport","node":2}],"done":false}""")
            .isNotEmpty())
    }

    @Test fun extractionIgnoresBracesInsideStrings() {
        val text = """{"actions":[],"done":true,"say":"use {curly} braces"}"""
        assertEquals(text, PlanValidator.extractJsonObject("prefix $text suffix"))
    }

    // --- Model catalog ------------------------------------------------------

    @Test fun modelPinsAreWellFormed() {
        val sha = Regex("[0-9a-f]{64}")
        assertEquals(ModelCatalog.ALL.size, ModelCatalog.ALL.map { it.id }.toSet().size)
        for (spec in ModelCatalog.ALL) {
            assertTrue("${spec.id} sha", sha.matches(spec.sha256))
            assertTrue("${spec.id} size", spec.sizeBytes > 0)
            assertTrue("${spec.id} url", spec.url.endsWith(spec.fileName))
        }
        assertEquals(ModelCatalog.QWEN_1_5B, ModelCatalog.DEFAULT)
        assertEquals("Apache-2.0", ModelCatalog.QWEN_1_5B.license)
        assertTrue(ModelCatalog.QWEN_3B.license.contains("Research"))
    }

    // --- Benchmark -----------------------------------------------------------

    @Test fun benchmarkHasTheTenPlanTasks() {
        // The original ten, plus the two Phase 3 vision tasks (11, 12).
        assertEquals(12, BenchmarkTasks.ALL.size)
        assertEquals((1..12).toList(), BenchmarkTasks.ALL.map { it.id })
        assertTrue(BenchmarkTasks.ALL.all { it.text.isNotBlank() })
        assertEquals("Open Clock and start a 30 second timer", BenchmarkTasks.ALL[0].text)
    }
}
