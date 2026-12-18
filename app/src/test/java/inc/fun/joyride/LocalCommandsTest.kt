package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

/**
 * Phase 4 command-layer tests (Opensky-inspired addition): the layer
 * claims exactly the requests it can execute whole, resolves labels
 * and numbers against the current observation, and leaves everything
 * else — above all compound requests — to the planner.
 */
class LocalCommandsTest {
    private fun node(
        id: Int, text: String = "", desc: String = "",
        clickable: Boolean = false, scrollable: Boolean = false,
        left: Int = 0, top: Int = 0, right: Int = 100, bottom: Int = 100,
    ) = TreeNodeData(id, "View", text, desc, left, top, right, bottom,
        clickable = clickable, longClickable = false, scrollable = scrollable,
        editable = false, focused = false, checkable = false, checked = false,
        selected = false, enabled = true, password = false)

    private fun obs(nodes: List<TreeNodeData>) =
        Observation(1, 1, "com.example", 1080, 2400, nodes, -1,
            truncated = false, lastResult = "none")

    private fun handled(task: String, observation: Observation): LocalCommands.Resolution.Handled {
        val result = LocalCommands.resolve(task, observation, 1)
        assertTrue("expected Handled for '$task', got $result",
            result is LocalCommands.Resolution.Handled)
        return result as LocalCommands.Resolution.Handled
    }

    @Test fun openAppIsClaimed() {
        val plan = handled("Open Clock", obs(emptyList())).plan
        val action = plan.actions.single()
        assertEquals("open_app", action.op)
        assertEquals("Clock", action.text)
        assertTrue(plan.done)
    }

    @Test fun compoundRequestGoesToThePlanner() {
        val result = LocalCommands.resolve(
            "Open Clock and start a 30 second timer", obs(emptyList()), 1)
        assertEquals(LocalCommands.Resolution.NeedsPlanner, result)
    }

    @Test fun scrollUsesTheScrollableNode() {
        val observation = obs(listOf(
            node(1, text = "Header"),
            node(2, scrollable = true, right = 1080, bottom = 2000),
        ))
        val action = handled("scroll down", observation).plan.actions.single()
        assertEquals("scroll", action.op)
        assertEquals(2, action.node)
        assertEquals("down", action.dir)
    }

    @Test fun scrollWithoutScrollableNodeSwipesOpposite() {
        val action = handled("scroll down", obs(listOf(node(1)))).plan.actions.single()
        assertEquals("swipe", action.op)
        assertEquals("up", action.dir)
        val up = handled("scroll up", obs(listOf(node(1)))).plan.actions.single()
        assertEquals("down", up.dir)
    }

    @Test fun backAndHomeAreKeys() {
        assertEquals("back", handled("go back", obs(emptyList())).plan.actions.single().key)
        assertEquals("home", handled("home", obs(emptyList())).plan.actions.single().key)
    }

    @Test fun tapByNumberResolvesAgainstTheObservation() {
        val observation = obs(listOf(node(1), node(2, text = "Settings", clickable = true)))
        val action = handled("tap 2", observation).plan.actions.single()
        assertEquals("tap", action.op)
        assertEquals(2, action.node)
        assertEquals(LocalCommands.Resolution.NeedsPlanner,
            LocalCommands.resolve("tap 99", observation, 1))
    }

    @Test fun tapByLabelMatchesTextAndDesc() {
        val observation = obs(listOf(
            node(1, text = "Home"),
            node(2, desc = "Settings gear", clickable = true),
            node(3, text = "Settings", clickable = true),
        ))
        // Exact text match beats the desc substring match.
        val action = handled("tap Settings", observation).plan.actions.single()
        assertEquals(3, action.node)
        assertEquals(LocalCommands.Resolution.NeedsPlanner,
            LocalCommands.resolve("tap Nonexistent", observation, 1))
    }

    @Test fun ambiguousLabelGoesToThePlanner() {
        val observation = obs(listOf(
            node(1, text = "Delete", clickable = true),
            node(2, text = "Delete", clickable = true),
        ))
        assertEquals(LocalCommands.Resolution.NeedsPlanner,
            LocalCommands.resolve("tap Delete", observation, 1))
    }

    @Test fun typeCommandIsClaimed() {
        val action = handled("type hello there", obs(emptyList())).plan.actions.single()
        assertEquals("type", action.op)
        assertEquals("hello there", action.text)
    }

    @Test fun wakeWordPrefixIsStrippedBeforeMatching() {
        val plan = handled("Rusty, open Clock", obs(emptyList())).plan
        assertEquals("open_app", plan.actions.single().op)
    }

    @Test fun unrelatedRequestsGoToThePlanner() {
        assertEquals(LocalCommands.Resolution.NeedsPlanner,
            LocalCommands.resolve("What time is it in Denver", obs(emptyList()), 1))
        assertEquals(LocalCommands.Resolution.NeedsPlanner,
            LocalCommands.resolve("Send a text to Mom saying hi", obs(emptyList()), 1))
    }
}

class WakeWordTest {
    @Test fun wholeWordOnly() {
        assertTrue(WakeWord.heard("Rusty"))
        assertTrue(WakeWord.heard("hey rusty, open clock"))
        assertFalse(WakeWord.heard("crusty bread"))
        assertFalse(WakeWord.heard("open clock"))
    }

    @Test fun stripRemovesOnlyALeadingWakePhrase() {
        assertEquals("open Clock", WakeWord.strip("Rusty, open Clock"))
        assertEquals("open Clock", WakeWord.strip("Hey Rusty open Clock"))
        assertEquals("open Clock", WakeWord.strip("open Clock"))
        assertEquals("", WakeWord.strip("Rusty"))
    }

    @Test fun remainderFollowsTheWakeWord() {
        assertEquals("open clock", WakeWord.remainder("rusty open clock"))
        assertEquals("", WakeWord.remainder("hey rusty"))
        assertNull(WakeWord.remainder("open clock"))
    }

    @Test fun keywordLineIsTheVerifiedBpeForm() {
        // Produced by the KWS model's own sentencepiece tokenizer and
        // cross-checked against the archive's shipped keywords.txt.
        assertEquals("▁RU S TY", WakeWord.KEYWORD_LINE)
    }
}
