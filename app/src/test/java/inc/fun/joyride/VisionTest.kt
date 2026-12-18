package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

/**
 * Phase 3 vision-fallback tests: the pure pieces — reply parsing,
 * the bare-tree trigger, the model pins, and the planner's
 * need_vision signal surviving validation. The model itself and the
 * screenshot path are device-only.
 */
class VisionTest {
    @Test fun parsesAGroundedTarget() {
        val target = VisionReply.parse(
            """{"found":true,"x":500,"y":812,"label":"shutter button"}""")
        assertEquals(VisionTarget(500, 812, "shutter button"), target)
    }

    @Test fun notFoundParsesToNull() {
        assertNull(VisionReply.parse("""{"found":false}"""))
        assertNull(VisionReply.parse("""{"found":false,"x":10,"y":10}"""))
    }

    @Test fun outOfRangeAndGarbageAreRejected() {
        assertNull(VisionReply.parse("""{"found":true,"x":1200,"y":10}"""))
        assertNull(VisionReply.parse("""{"found":true,"x":10}"""))
        assertNull(VisionReply.parse("the button is at the bottom"))
        assertNull(VisionReply.parse(""))
    }

    @Test fun fencedReplyIsExtracted() {
        val target = VisionReply.parse(
            "Here:\n```json\n{\"found\":true,\"x\":42,\"y\":97,\"label\":\"photo\"}\n```")
        assertEquals(VisionTarget(42, 97, "photo"), target)
    }

    private fun node(
        id: Int, clickable: Boolean = false, editable: Boolean = false,
        scrollable: Boolean = false, longClickable: Boolean = false,
    ) = TreeNodeData(id, "View", "", "", 0, 0, 100, 100,
        clickable = clickable, longClickable = longClickable, scrollable = scrollable,
        editable = editable, focused = false, checkable = false, checked = false,
        selected = false, enabled = true, password = false)

    private fun obs(nodes: List<TreeNodeData>) =
        Observation(1, 1, "com.example", 1080, 2400, nodes, -1,
            truncated = false, lastResult = "none")

    @Test fun bareTreeDetection() {
        assertTrue(VisionTrigger.isTreeBare(obs(emptyList())))
        assertTrue(VisionTrigger.isTreeBare(obs(listOf(node(1), node(2)))))
        assertFalse(VisionTrigger.isTreeBare(obs(listOf(node(1, clickable = true)))))
        assertFalse(VisionTrigger.isTreeBare(obs(listOf(node(1, editable = true)))))
        assertFalse(VisionTrigger.isTreeBare(obs(listOf(node(1, scrollable = true)))))
    }

    @Test fun needVisionSignalSurvivesValidation() {
        val observation = obs(listOf(node(1), node(2, clickable = true)))
        val result = PlanValidator.parseAndValidate(
            """{"actions":[],"say":"Find: the round shutter button","done":false,"need_vision":true}""",
            observation, 1)
        // An empty non-done plan is normally rejected; with need_vision
        // the validator still rejects empty plans — the signal rides on
        // plans that carry it, so use one harmless action to check the
        // flag itself round-trips.
        val withAction = PlanValidator.parseAndValidate(
            """{"actions":[{"op":"tap","node":2},{"op":"expect","any_change":true}],"say":"Find: the round shutter button","done":false,"need_vision":true}""",
            observation, 1)
        assertTrue(withAction is PlanValidator.Result.Ok)
        assertTrue((withAction as PlanValidator.Result.Ok).plan.needVision)
        assertTrue(result is PlanValidator.Result.Invalid)
    }

    @Test fun visionPinsAreWellFormed() {
        val spec = VisionCatalog.QWEN3_VL_4B
        for (file in spec.files) {
            assertTrue(file.sizeBytes > 0)
            assertTrue("sha must be 64 hex chars: ${file.id}",
                file.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(file.url.endsWith(file.fileName))
        }
        assertEquals(2_497_281_664L, spec.model.sizeBytes)
        assertEquals(453_974_304L, spec.mmproj.sizeBytes)
        // The vision pair must not leak into the planner picker.
        assertFalse(ModelCatalog.ALL.any { it.id == spec.model.id })
    }
}
