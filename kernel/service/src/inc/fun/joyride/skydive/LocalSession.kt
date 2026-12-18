package inc.`fun`.joyride.skydive

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Phase 1 local agent loop (SCOPE §5 Phase 1, §3.1 latency budget).
 *
 * Observe → plan → execute → verify, entirely on-device:
 * - Observations come from [LocalCapture] (accessibility tree, never pixels).
 * - Plans come from a [LocalPlanner] — the Phase 1 [StubPlanner]; the
 *   boundary is this in-process call, nothing here knows or cares whether a
 *   script or a model produced the plan.
 * - Actions execute through the existing [SkydiveForeground.dispatch] path,
 *   so the gesture/editor executors and every safety rail they carry
 *   (generation binding, password refusal, target allow-list) apply as-is.
 * - Verification is a tree diff against the plan's `expect`, never a
 *   second planner call.
 *
 * Staleness (SCOPE §2.1): an action is dispatched with the observation's
 * window generation; if the window changed since, dispatch refuses it and
 * the loop re-plans from a fresh observation. Nothing is ever replayed.
 *
 * Every stage is timed and logged (tag "Joyride", lines prefixed "local"),
 * producing the per-step latency record Phase 1 is required to ship.
 */
internal class LocalSession(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val task: String,
    private val planner: LocalPlanner = StubPlanner(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var stopped = false
    private var obsCounter = 0L
    private var totalActions = 0
    private var plans = 0
    private val planTimes = ArrayList<Long>()
    private val stepTimes = ArrayList<Long>()

    fun start() {
        scope.launch { run() }
    }

    fun stop() {
        stopped = true
        scope.cancel()
    }

    private val alive get() = !stopped && SkydiveForeground.active === owner

    private suspend fun run() {
        val sessionStart = SystemClock.elapsedRealtime()
        Log.i(TAG, "local session start task='$task'")
        owner.connected(false)
        var lastResult = "none"
        var emptyPlans = 0
        while (alive) {
            if (plans >= MAX_PLANS || totalActions >= MAX_ACTIONS) {
                logSummary(sessionStart)
                owner.end("Local task stopped: budget reached")
                return
            }
            val stepStart = SystemClock.elapsedRealtime()
            owner.observe()
            val obs = LocalCapture.capture(ax, owner, ++obsCounter, lastResult)
            if (obs == null) {
                // No controllable window (lock screen, system dialog, …).
                // The rails say hands off; wait briefly, then give up.
                if (++emptyPlans > NO_WINDOW_LIMIT) { logSummary(sessionStart); owner.end("Local task stopped: no controllable window"); return }
                delay(SETTLE_MS)
                continue
            }
            val serializeMs = SystemClock.elapsedRealtime() - stepStart
            val planStart = SystemClock.elapsedRealtime()
            // Planners may block (Phase 2 runs a model); never on Main.
            val plan = withContext(Dispatchers.Default) { planner.plan(task, obs) }
            val planMs = SystemClock.elapsedRealtime() - planStart
            planTimes += planMs
            plans++
            Log.i(TAG, "local step obs=${obs.obsId} gen=${obs.windowGen} app=${obs.app} " +
                "nodes=${obs.nodes.size} truncated=${obs.truncated} serialize=${serializeMs}ms plan=${planMs}ms " +
                "plan_id=${plan.planId} actions=${plan.actions.size} done=${plan.done} say='${plan.say}'")
            if (plan.forObs != obs.obsId) {
                Log.w(TAG, "local plan for stale obs ${plan.forObs}, re-planning")
                lastResult = "failed"
                continue
            }
            if (plan.actions.isEmpty()) {
                if (plan.done) {
                    Log.i(TAG, "local session complete in ${SystemClock.elapsedRealtime() - sessionStart}ms " +
                        "plans=$plans actions=$totalActions")
                    logSummary(sessionStart)
                    owner.end(plan.say.ifBlank { "Local task done" })
                    return
                }
                // Planner is waiting for the world to settle; don't spin.
                if (++emptyPlans > EMPTY_PLAN_LIMIT) { logSummary(sessionStart); owner.end("Local task stopped: no progress"); return }
                delay(SETTLE_MS)
                continue
            }
            emptyPlans = 0
            val outcome = execute(plan, obs)
            lastResult = outcome
            val stepTotal = SystemClock.elapsedRealtime() - stepStart
            stepTimes += stepTotal
            Log.i(TAG, "local step result=$outcome step_total=${stepTotal}ms")
            if (plan.done) {
                Log.i(TAG, "local session complete in ${SystemClock.elapsedRealtime() - sessionStart}ms " +
                    "plans=$plans actions=$totalActions outcome=$outcome")
                logSummary(sessionStart)
                if (outcome == "ok") owner.end(plan.say.ifBlank { "Local task done" })
                else owner.end("Local task stopped: final step $outcome")
                return
            }
        }
    }

    /**
     * The benchmark record (SCOPE §5 Phase 2 gate): one summary line per
     * session with per-stage medians, next to the per-step lines above.
     */
    private fun logSummary(sessionStart: Long) {
        fun median(values: List<Long>): Long =
            if (values.isEmpty()) -1 else values.sorted()[values.size / 2]
        Log.i(TAG, "local summary planner=${planner.javaClass.simpleName} " +
            "total_ms=${SystemClock.elapsedRealtime() - sessionStart} plans=$plans " +
            "actions=$totalActions plan_median_ms=${median(planTimes)} " +
            "step_median_ms=${median(stepTimes)}")
    }

    /** Execute one plan against the observation it was planned from. */
    private suspend fun execute(plan: ActionPlan, obs: Observation): String {
        var before = obs
        for (action in plan.actions) {
            if (!alive) return "interrupted"
            if (++totalActions > MAX_ACTIONS) return "failed"
            val node = if (action.node >= 0) obs.node(action.node) else null
            if ((action.op == "tap" || action.op == "long_press") && node?.password == true) {
                Log.w(TAG, "local refused tap on password node ${action.node}")
                return "failed"
            }
            val dispatchStart = SystemClock.elapsedRealtime()
            val ok = dispatch(action, node, before.windowGen)
            val dispatchMs = SystemClock.elapsedRealtime() - dispatchStart
            Log.i(TAG, "local action op=${action.op} node=${action.node} ok=$ok dispatch=${dispatchMs}ms")
            if (!ok) return "interrupted"
            if (action.expect.kind != Expect.Kind.NONE) {
                val verifyStart = SystemClock.elapsedRealtime()
                val after = awaitObservation(before)
                val verified = after != null && TreeDiff.verify(action.expect, before, after)
                Log.i(TAG, "local verify expect=${action.expect.kind} ok=$verified " +
                    "verify=${SystemClock.elapsedRealtime() - verifyStart}ms")
                if (!verified) return "failed"
                if (after != null) before = after
            } else {
                delay(SETTLE_MS)
                LocalCapture.capture(ax, owner, obs.obsId, "ok")?.let { before = it }
            }
        }
        return "ok"
    }

    /** Poll the tree until it changes or the verify budget runs out. */
    private suspend fun awaitObservation(before: Observation): Observation? {
        val deadline = SystemClock.elapsedRealtime() + VERIFY_TIMEOUT_MS
        var latest: Observation? = null
        while (alive && SystemClock.elapsedRealtime() < deadline) {
            delay(VERIFY_POLL_MS)
            owner.observe()
            val next = LocalCapture.capture(ax, owner, before.obsId, "ok") ?: return latest
            latest = next
            if (next.windowGen != before.windowGen ||
                TreeDiff.signatures(next) != TreeDiff.signatures(before)) return next
        }
        return latest
    }

    /** Translate one protocol action into the existing dispatch vocabulary. */
    private suspend fun dispatch(action: PlanAction, node: TreeNodeData?, windowGen: Long): Boolean {
        val params = JSONObject().put("input_window", windowGen)
        val method = when (action.op) {
            "tap" -> {
                if (node == null) return false
                params.put("x", node.centerX).put("y", node.centerY)
                "click"
            }
            "long_press" -> {
                if (node == null) return false
                params.put("x", node.centerX).put("y", node.centerY).put("mouse_button", "right")
                "click"
            }
            "type" -> {
                params.put("text", action.text)
                "type_text"
            }
            "key" -> {
                params.put("key", when (action.key) {
                    "enter_safe" -> "enter"
                    else -> action.key
                })
                "press_key"
            }
            "scroll", "swipe" -> {
                // A scroll is a drag across the middle of the window; the
                // direction names where the *content* moves.
                return swipe(action.dir, windowGen)
            }
            else -> return false
        }
        return callDispatch(method, params)
    }

    private suspend fun swipe(dir: String, windowGen: Long): Boolean {
        // Geometry comes from the current target window, read live.
        val target = ax.target() ?: return false
        val window = ax.windows.firstOrNull { it.id == target.id } ?: return false
        val root = window.root ?: return false
        val bounds = android.graphics.Rect().also { root.getBoundsInScreen(it) }
        val cx = bounds.centerX()
        val params = JSONObject().put("input_window", windowGen)
            .put("from_x", cx).put("to_x", cx)
        when (dir) {
            "up" -> params.put("from_y", (bounds.top + bounds.height() * 0.85).toInt())
                .put("to_y", (bounds.top + bounds.height() * 0.35).toInt())
            "down" -> params.put("from_y", (bounds.top + bounds.height() * 0.25).toInt())
                .put("to_y", (bounds.top + bounds.height() * 0.75).toInt())
            else -> return false
        }
        return callDispatch("drag", params)
    }

    private suspend fun callDispatch(method: String, params: JSONObject): Boolean =
        suspendCancellableCoroutine { cont ->
            owner.dispatch(method, params) { ok -> if (cont.isActive) cont.resume(ok) }
        }

    companion object {
        private const val TAG = "Joyride"
        private const val MAX_PLANS = 24
        private const val MAX_ACTIONS = 50
        private const val EMPTY_PLAN_LIMIT = 8
        private const val NO_WINDOW_LIMIT = 20
        private const val SETTLE_MS = 250L
        private const val VERIFY_POLL_MS = 75L
        private const val VERIFY_TIMEOUT_MS = 1500L
    }
}
