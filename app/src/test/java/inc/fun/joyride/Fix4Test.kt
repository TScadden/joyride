package inc.`fun`.joyride.skydive

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * fix4 tests, one section per defect:
 *  - Defect 1: open_app foreground verification (slow-settling tree).
 *  - Defect 2: the plan-call timeout shape, progress coalescing,
 *    batch + stall honesty in the phase label.
 *  - Defect 3b: the one-slot pending-instruction queue.
 *  - Budget guard: the prompt node-limit ladder.
 *  - Diff observations: correctness, id stability, quiet diffs, and
 *    the full-vs-diff size measurement on a synthetic two-step flow.
 */
class Fix4Test {

    private fun node(
        id: Int, text: String = "", desc: String = "", role: String = "View",
        clickable: Boolean = false, editable: Boolean = false,
        top: Int = 0,
    ) = TreeNodeData(id, role, text, desc, 0, top, 1080, top + 100,
        clickable = clickable, longClickable = false, scrollable = false,
        editable = editable, focused = false, checkable = false, checked = false,
        selected = false, enabled = true, password = false)

    private fun obs(app: String, nodes: List<TreeNodeData>, obsId: Long = 1) =
        Observation(obsId, 1, app, 1080, 2400, nodes, -1,
            truncated = false, lastResult = "none")

    // --- Defect 1: foreground verification -----------------------------

    @Test fun foregroundWaitPassesWhenTheWindowLandsAtThreeSeconds() = runBlocking {
        var now = 0L
        val foreground = { if (now >= 3_000) "com.google.messaging" else "com.android.launcher" }
        val arrived = ForegroundWait.await(
            foreground = foreground, target = "com.google.messaging",
            budgetMs = 5_000, pollMs = 100,
            nowMs = { now }, delayMs = { now += it })
        assertTrue("the ~3 s cold launch verifies under the new logic", arrived)
        assertTrue("it actually waited for the landing (now=${now}ms)", now >= 3_000)
        // The pre-fix logic sampled the foreground once, ~135 ms in,
        // and declared the same successful launch a failure:
        now = 135
        assertNotEquals("com.google.messaging", foreground())
    }

    @Test fun foregroundWaitFailsWhenTheTargetNeverComesForward() = runBlocking {
        var now = 0L
        val arrived = ForegroundWait.await(
            foreground = { "com.android.launcher" }, target = "com.google.messaging",
            budgetMs = 5_000, pollMs = 100,
            nowMs = { now }, delayMs = { now += it })
        assertFalse(arrived)
        assertEquals("the full budget was spent before failing", 5_000L, now)
    }

    @Test fun foregroundWaitIsImmediateWhenAlreadyForeground() = runBlocking {
        var now = 0L
        val arrived = ForegroundWait.await(
            foreground = { "com.google.messaging" }, target = "com.google.messaging",
            nowMs = { now }, delayMs = { now += it })
        assertTrue(arrived)
        assertEquals(0L, now)
    }

    // --- Defect 2: timeout shape + progress honesty --------------------

    @Test fun planCallTimesOutOnScheduleWhileTheBlockStaysStuck() = runBlocking {
        val latch = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val start = System.nanoTime()
            // A native generation that never notices cancellation:
            // the old withContext shape returned only when this did.
            val result = PlanCall.run(scope, 300) {
                latch.await(10, TimeUnit.SECONDS)
                "late"
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertNull("a timed-out call yields no plan", result)
            assertTrue("the timeout landed on schedule (${elapsedMs}ms in)",
                elapsedMs < 3_000)
        } finally {
            latch.countDown() // release the orphan so the JVM exits clean
            scope.cancel()
        }
    }

    @Test fun planCallReturnsAFastBlocksValue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            assertEquals("plan", PlanCall.run(scope, 5_000) { "plan" })
        } finally {
            scope.cancel()
        }
    }

    @Test fun promptProgressPublishesInBatchesNotPerToken() {
        var clock = 0L
        PlannerProgress.nowMs = { clock }
        try {
            PlannerProgress.invalidate()
            val gen = PlannerProgress.beginGeneration(ubatchTokens = 1024)
            repeat(100) { PlannerProgress.onPromptProgress(gen, it + 1, 1591, 0) }
            val published = PlannerProgress.promptProcessed
            assertTrue("100 raw events coalesced (published=$published)",
                published in 1 until 100)
            // The time rule publishes the next event after 200 ms.
            clock = 250
            PlannerProgress.onPromptProgress(gen, 101, 1591, 0)
            assertEquals(101, PlannerProgress.promptProcessed)
        } finally {
            PlannerProgress.invalidate()
            PlannerProgress.nowMs = { System.nanoTime() / 1_000_000 }
        }
    }

    @Test fun prefillLabelShowsBatchStructureAndStall() {
        var clock = 0L
        PlannerProgress.nowMs = { clock }
        try {
            PlannerProgress.invalidate()
            val gen = PlannerProgress.beginGeneration(ubatchTokens = 1024)
            PlannerProgress.onPromptProgress(gen, 603, 1591, 0)
            val live = PlannerProgress.label()
            assertTrue("batch structure named: $live", live.contains("batch 1 of 2"))
            assertTrue("token counts kept: $live", live.contains("603/1591"))
            // The Dec 18 freeze: no advance for 46 s must READ as a stall.
            clock = 46_000
            val stalled = PlannerProgress.label()
            assertTrue("a frozen count reads as stalled: $stalled",
                stalled.contains("stalled"))
        } finally {
            PlannerProgress.invalidate()
            PlannerProgress.nowMs = { System.nanoTime() / 1_000_000 }
        }
    }

    // --- Defect 3b: the pending-instruction slot ------------------------

    @Test fun pendingInstructionHoldsExactlyOne() {
        PendingInstruction.clear()
        assertTrue(PendingInstruction.offer("open messages", "llama", "qwen", gpu = true))
        assertFalse("a second instruction is refused, never stacked",
            PendingInstruction.offer("click the first one", "llama", "qwen"))
        val queued = PendingInstruction.take()
        assertEquals("open messages", queued?.task)
        assertEquals(true, queued?.gpu)
        assertNull("the slot is empty after take", PendingInstruction.take())
        assertFalse("blank tasks never queue",
            PendingInstruction.offer("  ", "llama", "qwen"))
        PendingInstruction.clear()
    }

    // --- Budget guard ----------------------------------------------------

    @Test fun budgetGuardKeepsSmallPromptsAtFullLimit() {
        val small = obs("com.example", (1..10).map { node(it, text = "Item $it") })
        assertEquals(120, LlamaPlanner.nodeLimitWithinBudget(2_000, small, 4096))
    }

    @Test fun budgetGuardTrimsMonsterPromptsToTheFloor() {
        val huge = obs("com.example", (1..200).map {
            node(it, text = "A very long list row label number $it with extra words",
                clickable = true, top = it * 100)
        })
        val limit = LlamaPlanner.nodeLimitWithinBudget(2_000, huge, 300)
        assertEquals("the ladder's floor applies", 30, limit)
        val roomy = LlamaPlanner.nodeLimitWithinBudget(2_000, huge, 100_000)
        assertEquals(120, roomy)
        assertTrue("a tighter budget never yields a larger limit",
            limit <= roomy)
    }

    // --- Diff observations -------------------------------------------------

    /** A Messages-style list: root, title, three conversations. */
    private fun messagesScreen(unread: String) = obs("com.google.messaging", listOf(
        node(1, role = "FrameLayout"),
        node(2, text = "Messages", top = 0),
        node(3, text = "Alice", desc = unread, clickable = true, top = 100),
        node(4, text = "Bob", desc = "See you at 5", clickable = true, top = 200),
        node(5, text = "Carol", desc = "Ok", clickable = true, top = 300),
    ), obsId = 1)

    @Test fun diffCarriesTheChangedNodesNewTextUnderItsCurrentId() {
        val before = messagesScreen(unread = "2 unread")
        val after = messagesScreen(unread = "3 unread").copy(obsId = 2)
        val delta = TreeDiffer.diff(before, after)
        assertEquals(1, delta.changed.size)
        assertEquals("3 unread", delta.changed.single().desc)
        assertEquals(3, delta.changed.single().id)
        assertTrue(delta.added.isEmpty() && delta.removed.isEmpty())
        // And that is literally what the planner's diff view contains:
        val view = after.toDiffJson(before, 120).toString()
        assertTrue(view.contains("3 unread"))
        assertTrue(view.contains("\"diff_from_previous\":true"))
    }

    @Test fun diffIdsResolveInTheCurrentTreeWhenRowsShift() {
        val before = messagesScreen(unread = "2 unread")
        // A new conversation arrives at the top: every row below it
        // renumbers. Pairing must follow the rows, not the old ids.
        val after = obs("com.google.messaging", listOf(
            node(1, role = "FrameLayout"),
            node(2, text = "Messages", top = 0),
            node(3, text = "Dave", desc = "New", clickable = true, top = 100),
            node(4, text = "Alice", desc = "2 unread", clickable = true, top = 200),
            node(5, text = "Bob", desc = "See you at 5", clickable = true, top = 300),
            node(6, text = "Carol", desc = "Ok", clickable = true, top = 400),
        ), obsId = 2)
        val delta = TreeDiffer.diff(before, after)
        assertEquals(listOf("Dave"), delta.added.map { it.text })
        assertTrue("nothing was removed: ${delta.removed}", delta.removed.isEmpty())
        // Every id the diff view hands the planner exists in the
        // CURRENT tree (PlanValidator/execution resolve against it).
        val view = after.toDiffJson(before, 120)
        val changed = view.getJSONArray("changed")
        for (i in 0 until changed.length()) {
            val id = changed.getJSONObject(i).getInt("id")
            assertNotNull("changed id $id resolves now", after.node(id))
        }
        val unchanged = view.getJSONArray("unchanged")
        for (i in 0 until unchanged.length()) {
            val id = unchanged.getJSONObject(i).getInt("id")
            assertNotNull("unchanged id $id resolves now", after.node(id))
        }
    }

    @Test fun quietDiffWhenNothingChanged() {
        val before = messagesScreen(unread = "2 unread")
        val after = messagesScreen(unread = "2 unread").copy(obsId = 2)
        val delta = TreeDiffer.diff(before, after)
        assertTrue(delta.isQuiet)
        assertEquals(5, delta.unchanged.size)
    }

    @Test fun diffReportsRemovals() {
        val before = messagesScreen(unread = "2 unread")
        val after = obs("com.google.messaging", listOf(
            node(1, role = "FrameLayout"),
            node(2, text = "Messages", top = 0),
            node(3, text = "Alice", desc = "2 unread", clickable = true, top = 100),
        ), obsId = 2)
        val delta = TreeDiffer.diff(before, after)
        assertEquals(setOf("Bob", "Carol"), delta.removed.map { it.text }.toSet())
    }

    @Test fun diffViewIsMuchSmallerThanTheFullViewOnAListScreen() {
        val before = messagesScreen(unread = "2 unread")
        val after = messagesScreen(unread = "3 unread").copy(obsId = 2)
        val fullChars = after.toJson(120).toString().length
        val diffChars = after.toDiffJson(before, 120).toString().length
        println("fix4 size: full=$fullChars diff=$diffChars")
        assertTrue("diff ($diffChars) beats full ($fullChars) on a small change",
            diffChars < fullChars)
    }
}
