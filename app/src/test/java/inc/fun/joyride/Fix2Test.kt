package inc.`fun`.joyride.skydive

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * fix2 regression tests (field reports Dec 18, 2026):
 * - Root Cause A: a planner choice resolves to exactly that planner;
 *   a missing chosen model is a loud MissingModel, never a silent stub.
 * - Root Cause B: the stub, landed in the wrong app, retries bounded
 *   times and then fails LOUDLY — no more empty plans until a watchdog.
 * - The proof task end to end on synthetic trees: open the app, then
 *   keep working inside it until the in-app goal completes.
 * - Failed plans round-trip through the wire JSON.
 * - The planner prompt's node budget keeps interactive nodes.
 */
class Fix2Test {
    private fun node(
        id: Int, text: String = "", desc: String = "", selected: Boolean = false,
        enabled: Boolean = true, editable: Boolean = false,
    ) = TreeNodeData(id, "TextView", text, desc, 0, 0, 100, 100,
        clickable = true, longClickable = false, scrollable = false, editable = editable,
        focused = false, checkable = false, checked = false, selected = selected,
        enabled = enabled, password = false)

    private fun obs(app: String, nodes: List<TreeNodeData>) =
        Observation(1, 1, app, 1080, 2400, nodes, -1, truncated = false, lastResult = "none")

    // --- Root Cause A: planner resolution --------------------------------

    @Test fun chosenModelResolvesToThatModel() {
        val spec = ModelCatalog.ALL.first { it.id.contains("3b", ignoreCase = true) }
        val resolution = PlannerResolution.resolve("llama", spec.id) { it == spec }
        assertEquals(PlannerResolution.Llama(spec), resolution)
    }

    @Test fun chosenModelMissingIsLoudNeverStub() {
        val spec = ModelCatalog.DEFAULT
        val resolution = PlannerResolution.resolve("llama", spec.id) { false }
        assertTrue(resolution is PlannerResolution.MissingModel)
        assertEquals(spec, (resolution as PlannerResolution.MissingModel).spec)
    }

    @Test fun unknownModelIdFallsToDefaultSpecNotStub() {
        val resolution = PlannerResolution.resolve("llama", "no-such-model") { true }
        assertEquals(PlannerResolution.Llama(ModelCatalog.DEFAULT), resolution)
    }

    @Test fun stubChoiceResolvesToStub() {
        assertEquals(PlannerResolution.Stub,
            PlannerResolution.resolve("stub", null) { false })
        assertEquals(PlannerResolution.Stub,
            PlannerResolution.resolve(null, null) { false })
    }

    @Test fun unavailablePlannerFailsLoudlyAtStepOne() {
        val planner = UnavailablePlanner("model not downloaded")
        val plan = planner.plan("anything", obs("com.example", listOf(node(1))))
        assertTrue(plan.failed)
        assertTrue(plan.done)
        assertEquals("model not downloaded", plan.say)
    }

    // --- Failed flag on the wire ------------------------------------------

    @Test fun failedPlanRoundTrips() {
        val plan = ActionPlan(3, 1, emptyList(), say = "nope", done = true, failed = true)
        val parsed = ActionPlan.fromJson(JSONObject(plan.toJson().toString()))
        assertEquals(plan, parsed)
        assertTrue(parsed.failed)
    }

    // --- Root Cause B: wrong-app recovery ---------------------------------

    @Test fun stubLandedInWrongAppRetriesThenFailsLoudly() {
        val stub = StubPlanner()
        val task = "Open Clock and start a 30 second timer"
        val launcher = obs("com.google.android.apps.nexuslauncher", listOf(node(1)))
        val messages = obs("com.google.android.apps.messaging", listOf(node(1)))

        val first = stub.plan(task, launcher)
        assertEquals("open_app", first.actions.single().op)

        var empties = 0
        var failure: ActionPlan? = null
        for (i in 1..10) {
            val plan = stub.plan(task, messages)
            if (plan.actions.isEmpty() && !plan.done) empties++
            if (plan.failed) {
                failure = plan
                break
            }
        }
        assertNotNull("stub must fail loudly instead of idling", failure)
        assertTrue(failure!!.say.contains("messaging"))
        assertTrue("empty wait plans stay rare, saw $empties", empties <= 2)
    }

    @Test fun stubInTargetWithoutTimerUiFailsLoudly() {
        val stub = StubPlanner()
        val task = "Open Clock and start a 30 second timer"
        stub.plan(task, obs("com.google.android.apps.nexuslauncher", listOf(node(1))))
        val plan = stub.plan(task, obs("com.google.android.deskclock",
            listOf(node(1), node(2, text = "Alarm"))))
        assertTrue(plan.failed)
        assertTrue(plan.say.contains("no Timer tab"))
    }

    // --- Proof task end to end on synthetic trees --------------------------

    @Test fun proofTaskOpensAppThenWorksInsideIt() {
        val stub = StubPlanner()
        val task = "Open Clock and start a 30 second timer"
        val launcher = obs("com.google.android.apps.nexuslauncher", listOf(node(1)))
        val clockMain = obs("com.google.android.deskclock", listOf(
            node(1), node(2, text = "Alarm"), node(3, text = "Timer")))
        val timerPad = obs("com.google.android.deskclock", listOf(
            node(1), node(2, text = "3"), node(3, text = "0"),
            node(4, desc = "Start")))
        val running = obs("com.google.android.deskclock", listOf(
            node(1), node(2, text = "0:30")))

        var world = launcher
        var actionsAfterOpen = 0
        var opened = false
        var finalPlan: ActionPlan? = null
        for (i in 1..12) {
            val plan = stub.plan(task, world)
            assertFalse("plan must not fail: ${plan.say}", plan.failed)
            for (action in plan.actions) {
                if (opened) actionsAfterOpen++
                when {
                    action.op == "open_app" -> {
                        opened = true
                        world = clockMain
                    }
                    action.op == "tap" && world == clockMain &&
                        world.node(action.node)?.text == "Timer" -> world = timerPad
                    action.op == "tap" && world == timerPad &&
                        world.node(action.node)?.desc == "Start" -> world = running
                }
            }
            if (plan.done) {
                finalPlan = plan
                break
            }
        }
        assertNotNull("task must complete", finalPlan)
        assertTrue("the task continues INSIDE the app after opening it " +
            "(saw $actionsAfterOpen in-app actions)", actionsAfterOpen >= 4)
        assertEquals(running, world)
    }

    // --- Planner prompt node budget ----------------------------------------

    @Test fun plannerSerializationKeepsInteractiveNodesWithinBudget() {
        val nodes = ArrayList<TreeNodeData>()
        nodes += node(1)
        // 130 inert labels push the interesting nodes past a naive cut.
        for (i in 2..131) nodes += node(i, text = "Label $i").copy(clickable = false)
        nodes += node(132, text = "Send")                       // clickable, late
        nodes += node(133, text = "", editable = true)          // editable, later
        val observation = Observation(1, 1, "com.example", 1080, 2400,
            nodes, focusedNode = 133, truncated = false, lastResult = "none")
        val tree = observation.toJson(120).getJSONArray("tree")
        assertEquals(120, tree.length())
        val ids = (0 until tree.length()).map { tree.getJSONObject(it).getInt("id") }
        assertTrue("clickable node survives the cut", 132 in ids)
        assertTrue("focused/editable node survives the cut", 133 in ids)
        assertTrue(observation.toJson(120).getBoolean("tree_truncated"))
        // The uncapped serialization is untouched for other consumers.
        assertEquals(133, observation.toJson().getJSONArray("tree").length())
    }
}
