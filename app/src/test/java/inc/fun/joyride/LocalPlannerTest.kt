package inc.`fun`.joyride.skydive

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalPlannerTest {
    private fun raw(
        role: String = "TextView", text: String = "", desc: String = "",
        visible: Boolean = true, clickable: Boolean = false, scrollable: Boolean = false,
        editable: Boolean = false, focused: Boolean = false, inputFocused: Boolean = false,
        selected: Boolean = false, children: List<RawNode> = emptyList(),
    ) = RawNode(role, text, desc, 0, 0, 100, 100, visible, clickable, false, scrollable,
        editable, focused, inputFocused, clickable, false, false, selected, true, false, children)

    private fun node(
        id: Int, text: String = "", desc: String = "", selected: Boolean = false,
        enabled: Boolean = true,
    ) = TreeNodeData(id, "TextView", text, desc, 0, 0, 100, 100,
        clickable = true, longClickable = false, scrollable = false, editable = false,
        focused = false, checkable = false, checked = false, selected = selected,
        enabled = enabled, password = false)

    private fun obs(app: String, nodes: List<TreeNodeData>, gen: Long = 1) =
        Observation(1, gen, app, 1080, 2400, nodes, -1, truncated = false, lastResult = "none")

    // --- Tree pruning / serialization -------------------------------------

    @Test fun flattenKeepsRootAndInteractiveDropsInvisibleAndEmptyContainers() {
        val tree = raw(role = "FrameLayout", children = listOf(
            raw(text = "Clock", clickable = true),
            raw(visible = false, text = "Hidden", clickable = true),
            raw(children = listOf(raw(text = ""))), // empty container chain: dropped
            raw(scrollable = true, children = listOf(raw(text = "Row"))),
        ))
        val flat = LocalTree.flatten(tree)
        val texts = flat.nodes.map { it.text }
        assertEquals(listOf("", "Clock", "", "Row"), texts)
        assertEquals(listOf(1, 2, 3, 4), flat.nodes.map { it.id })
        assertFalse(flat.truncated)
    }

    @Test fun flattenReportsInputFocus() {
        val tree = raw(children = listOf(raw(editable = true, inputFocused = true)))
        val flat = LocalTree.flatten(tree)
        assertEquals(2, flat.focusedNode)
        assertTrue(flat.nodes[1].focused)
    }

    @Test fun flattenCapsNodesAndFlagsTruncation() {
        val children = (1..LocalTree.MAX_NODES + 20).map { raw(text = "Item $it", clickable = true) }
        val flat = LocalTree.flatten(raw(children = children))
        assertEquals(LocalTree.MAX_NODES, flat.nodes.size)
        assertTrue(flat.truncated)
    }

    @Test fun observationJsonMatchesScopeShape() {
        val observation = obs("com.example", listOf(node(1, text = "Send")))
        val json = observation.toJson()
        assertEquals(1L, json.getLong("obs_id"))
        assertEquals("com.example", json.getString("app"))
        assertEquals(-1, json.getInt("focused_node"))
        assertTrue(json.get("screenshot") === JSONObject.NULL)
        assertEquals("none", json.getJSONObject("last_result").getString("status"))
        val first = json.getJSONArray("tree").getJSONObject(0)
        assertEquals("Send", first.getString("text"))
        assertEquals(100, first.getJSONArray("bounds").getInt(2))
        assertEquals("click", first.getJSONArray("actions").getString(0))
    }

    // --- Plan JSON ----------------------------------------------------------

    @Test fun planJsonRoundTripsWithExpectFolding() {
        val plan = ActionPlan(7, 3, listOf(
            PlanAction("tap", node = 5, expect = Expect(Expect.Kind.WINDOW_CHANGE)),
            PlanAction("type", text = "hello"),
            PlanAction("key", key = "enter_safe"),
        ), say = "working", done = false)
        val parsed = ActionPlan.fromJson(JSONObject(plan.toJson().toString()))
        assertEquals(plan, parsed)
        val actions = plan.toJson().getJSONArray("actions")
        assertEquals("expect", actions.getJSONObject(1).getString("op"))
        assertTrue(actions.getJSONObject(1).getBoolean("window_change"))
    }

    // --- Tree diff ----------------------------------------------------------

    @Test fun verifyWindowChangeTextAndAnyChange() {
        val before = obs("app.a", listOf(node(1, text = "Home")), gen = 1)
        val after = obs("app.b", listOf(node(1, text = "Away")), gen = 2)
        assertTrue(TreeDiff.verify(Expect(Expect.Kind.WINDOW_CHANGE), before, after))
        assertTrue(TreeDiff.verify(Expect(Expect.Kind.ANY_CHANGE), before, after))
        assertTrue(TreeDiff.verify(Expect(Expect.Kind.TEXT_PRESENT, "away"), before, after))
        assertFalse(TreeDiff.verify(Expect(Expect.Kind.WINDOW_CHANGE), before, before))
        assertFalse(TreeDiff.verify(Expect(Expect.Kind.TEXT_PRESENT, "missing"), before, after))
        assertTrue(TreeDiff.verify(Expect.NONE, before, before))
    }

    // --- Stub planner -------------------------------------------------------

    @Test fun stubParsesTaskPieces() {
        assertEquals("Clock", StubPlanner.appLabel("Open Clock and start a 30 second timer"))
        assertEquals("Clock", StubPlanner.appLabel("open the clock please"))
        assertEquals("30", StubPlanner.timerDigits("start a 30 second timer"))
        assertEquals("130", StubPlanner.timerDigits("start a 90 second timer"))
        assertEquals("1000", StubPlanner.timerDigits("start a 10 minute timer"))
        assertEquals("30", StubPlanner.timerDigits("start a timer"))
        assertTrue(StubPlanner.wantsTimer("Start a Timer"))
    }

    @Test fun stubDrivesClockTimerTaskEndToEnd() {
        val stub = StubPlanner()
        val task = "Open Clock and start a 30 second timer"

        // 1. Launcher: the open_app fast path fires first (fix1), expect a
        // window change. No drawer archaeology when the intent resolves.
        val launcher = obs("com.google.android.apps.nexuslauncher", listOf(
            node(1), node(2, text = "Clock"), node(3, text = "Camera")))
        val p1 = stub.plan(task, launcher)
        assertFalse(p1.done)
        assertEquals(1, p1.actions.size)
        assertEquals("open_app", p1.actions[0].op)
        assertEquals("Clock", p1.actions[0].text)
        assertEquals(Expect.Kind.WINDOW_CHANGE, p1.actions[0].expect.kind)

        // 2. Clock app on the Alarm tab → tap the Timer tab.
        val alarmTab = obs("com.google.android.deskclock", listOf(
            node(1), node(2, text = "Alarm", selected = true), node(3, text = "Timer"),
            node(4, text = "Stopwatch")))
        val p2 = stub.plan(task, alarmTab)
        assertEquals(1, p2.actions.size)
        assertEquals(3, p2.actions[0].node)

        // 3. Timer keypad → tap "3" then "0" for 30 seconds.
        val keypadNodes = mutableListOf(node(1))
        for (d in 0..9) keypadNodes.add(node(10 + d, text = d.toString()))
        keypadNodes.add(node(30, desc = "Start"))
        val keypad = obs("com.google.android.deskclock", keypadNodes)
        val p3 = stub.plan(task, keypad)
        assertFalse(p3.done)
        assertEquals(listOf("3", "0"), p3.actions.map {
            keypadNodes.first { n -> n.id == it.node }.text
        })
        assertEquals(Expect.Kind.ANY_CHANGE, p3.actions.last().expect.kind)

        // 4. Same keypad after digits → tap Start, plan declares done.
        val p4 = stub.plan(task, keypad)
        assertTrue(p4.done)
        assertEquals(1, p4.actions.size)
        assertEquals(30, p4.actions[0].node)
    }

    @Test fun stubOpensDrawerThenFailsCleanlyWhenAppMissing() {
        val stub = StubPlanner()
        val launcher = obs("com.android.launcher3", listOf(node(1), node(2, text = "Camera")))
        // open_app first; when the phone is still on the launcher for the
        // next plan, the stub falls back to the drawer swipe, then gives
        // up cleanly when the icon is nowhere.
        val p1 = stub.plan("Open Clock", launcher)
        assertEquals("open_app", p1.actions.single().op)
        val p2 = stub.plan("Open Clock", launcher)
        assertEquals("swipe", p2.actions.single().op)
        val p3 = stub.plan("Open Clock", launcher)
        assertTrue(p3.done)
        assertTrue(p3.actions.isEmpty())
        assertTrue(p3.say.contains("could not find"))
    }

    @Test fun stubFallsBackToIconTapWhenOpenAppFails() {
        val stub = StubPlanner()
        val launcher = obs("com.google.android.apps.nexuslauncher", listOf(
            node(1), node(2, text = "Clock"), node(3, text = "Camera")))
        val p1 = stub.plan("Open Clock", launcher)
        assertEquals("open_app", p1.actions.single().op)
        // Still on the launcher next step: the icon tap takes over.
        val p2 = stub.plan("Open Clock", launcher)
        assertEquals("tap", p2.actions.single().op)
        assertEquals(2, p2.actions.single().node)
    }

    @Test fun stubStateResetsWhenTaskChanges() {
        val stub = StubPlanner()
        val launcher = obs("com.google.android.apps.nexuslauncher", listOf(
            node(1), node(2, text = "Clock"), node(3, text = "Camera")))
        stub.plan("Open Clock", launcher)
        val again = stub.plan("Open Camera", launcher)
        assertEquals("open_app", again.actions.single().op)
        assertEquals("Camera", again.actions.single().text)
    }
}
