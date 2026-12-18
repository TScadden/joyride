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
    private val vision: VisionConsult? = null,
    private val seed: Observation? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var stopped = false
    private var obsCounter = 0L
    private var totalActions = 0
    private var plans = 0
    private val planTimes = ArrayList<Long>()
    private val stepTimes = ArrayList<Long>()
    private var typeFailure: String? = null
    private var commandTried = false
    private var handledBy = "planner"
    private var visionConsults = 0
    private var visionTapJustLanded = false
    private var seedPending = seed != null
    private var lastProgressMs = 0L

    fun start() {
        scope.launch { run() }
    }

    // --- Visible state (fix1) ---------------------------------------------
    // Everything the session knows is mirrored into LocalStatus (the Local
    // task screen renders it) and the stage line also goes to the session
    // overlay, so "thinking" and "stuck" are never indistinguishable again.

    private fun stage(stage: String, detail: String = "") {
        LocalStatus.update(stage = stage, detail = detail,
            steps = plans, actions = totalActions)
        owner.localStage(if (detail.isBlank()) stage else "$stage: $detail")
    }

    private fun logi(message: String) {
        Log.i(TAG, message)
        LocalStatus.log(message)
    }

    /** End the session with the outcome on every visible surface. */
    private fun finish(message: String, failed: Boolean) {
        LocalStatus.update(
            stage = if (failed) "Failed" else "Done", detail = message,
            steps = plans, actions = totalActions, running = false)
        owner.localStage(if (failed) "Failed" else "Done")
        owner.end(message)
    }

    private fun describe(action: PlanAction, obs: Observation): String {
        val node = if (action.node >= 0) obs.node(action.node) else null
        val label = node?.text?.ifBlank { node.desc }?.ifBlank { null }
        return when (action.op) {
            "tap" -> if (action.node >= 0) "tap ${label ?: "node ${action.node}"}"
                else "tap (${action.x}, ${action.y})"
            "long_press" -> "long-press ${label ?: "node ${action.node}"}"
            "type" -> "type \"${action.text.take(24)}\""
            "key" -> "key ${action.key}"
            "scroll", "swipe" -> "${action.op} ${action.dir}"
            "open_app" -> "open ${action.text}"
            else -> action.op
        }
    }

    fun stop() {
        stopped = true
        scope.cancel()
    }

    private val alive get() = !stopped && SkydiveForeground.active === owner

    private suspend fun run() {
        val sessionStart = SystemClock.elapsedRealtime()
        lastProgressMs = sessionStart
        LocalStatus.reset()
        logi("local session start task='$task' seed=${seed != null}")
        owner.connected(false)
        var lastResult = "none"
        var emptyPlans = 0
        while (alive) {
            if (plans >= MAX_PLANS || totalActions >= MAX_ACTIONS) {
                logSummary(sessionStart)
                finish("Local task stopped: budget reached", failed = true)
                return
            }
            // Session policy (SCOPE §6.4): no wall-clock cap, but an
            // idle timeout — 90 s without a single successful step ends
            // the session instead of looping forever.
            if (SystemClock.elapsedRealtime() - lastProgressMs > IDLE_TIMEOUT_MS) {
                logSummary(sessionStart)
                finish("Local task stopped: no progress for 90 seconds", failed = true)
                return
            }
            val stepStart = SystemClock.elapsedRealtime()
            stage("Reading screen")
            owner.observe()
            // Phase 5: an assistant-invoked session may open on the
            // AssistStructure seed instead of a fresh capture. It is
            // re-stamped with the live window generation; the first
            // verify diff catches any drift, as with any observation.
            val obs = if (seedPending) {
                seedPending = false
                seed?.copy(obsId = ++obsCounter, windowGen = owner.generation,
                    lastResult = lastResult)
                    ?: LocalCapture.capture(ax, owner, obsCounter, lastResult)
            } else {
                LocalCapture.capture(ax, owner, ++obsCounter, lastResult)
            }
            if (obs == null) {
                // No controllable window (lock screen, system dialog, …).
                // The rails say hands off; wait briefly, then give up.
                if (++emptyPlans > NO_WINDOW_LIMIT) {
                    logSummary(sessionStart)
                    finish("Local task stopped: no controllable window", failed = true)
                    return
                }
                delay(SETTLE_MS)
                continue
            }
            // Deterministic command layer first (Opensky-inspired,
            // Dec 18, 2026): a plain request the layer fully resolves
            // never wakes the planner. Only the first step is eligible —
            // the layer speaks in whole requests, not follow-ups. A
            // claimed command whose execution fails falls through to the
            // planner with a fresh observation, like any failed step.
            if (!commandTried) {
                commandTried = true
                val resolution = LocalCommands.resolve(task, obs, planId = 1)
                if (resolution is LocalCommands.Resolution.Handled) {
                    plans++
                    handledBy = "command"
                    logi("local path=command label='${resolution.label}' " +
                        "actions=${resolution.plan.actions.size}")
                    val outcome = execute(resolution.plan, obs)
                    lastResult = outcome
                    logi("local command result=$outcome " +
                        "step_total=${SystemClock.elapsedRealtime() - stepStart}ms")
                    if (outcome == "ok") {
                        logSummary(sessionStart)
                        finish(resolution.plan.say.ifBlank { "Done" }, failed = false)
                        return
                    }
                    if (outcome == "type_failed") {
                        logSummary(sessionStart)
                        finish("Typing failed: ${typeFailure ?: "unknown reason"}", failed = true)
                        return
                    }
                    if (!alive) return
                    logi("local path=planner (command fell through: $outcome)")
                    handledBy = "planner"
                    continue
                }
                logi("local path=planner")
            }
            // Vision fallback, tree-side trigger (Phase 3): a bare tree
            // (nothing tappable, typeable, or scrollable) cannot support
            // any next step. Consult vision once for the task itself —
            // capped per session, and never twice in a row off the back
            // of a vision tap that already landed.
            if (vision != null && visionConsults < MAX_VISION_CONSULTS &&
                !visionTapJustLanded && obs.focusedNode < 0 &&
                VisionTrigger.isTreeBare(obs)) {
                val outcome = consultVision(task, obs, reason = "bare_tree")
                lastResult = outcome
                if (outcome == "vision_ok") visionTapJustLanded = true
                if (!alive) return
                continue
            }
            if (!VisionTrigger.isTreeBare(obs)) visionTapJustLanded = false
            val serializeMs = SystemClock.elapsedRealtime() - stepStart
            val planStart = SystemClock.elapsedRealtime()
            stage("Thinking", planner.javaClass.simpleName)
            // Planners may block (Phase 2 runs a model); never on Main.
            val plan = withContext(Dispatchers.Default) { planner.plan(task, obs) }
            val planMs = SystemClock.elapsedRealtime() - planStart
            planTimes += planMs
            plans++
            logi("local step obs=${obs.obsId} gen=${obs.windowGen} app=${obs.app} " +
                "nodes=${obs.nodes.size} truncated=${obs.truncated} serialize=${serializeMs}ms plan=${planMs}ms " +
                "plan_id=${plan.planId} actions=${plan.actions.size} done=${plan.done} say='${plan.say}'")
            if (plan.say.isNotBlank()) stage("Thinking", plan.say)
            if (plan.forObs != obs.obsId) {
                Log.w(TAG, "local plan for stale obs ${plan.forObs}, re-planning")
                lastResult = "failed"
                continue
            }
            if (plan.needVision) {
                // The planner asked for eyes (Phase 3): consult vision
                // INSTEAD of executing this plan's actions blind.
                if (vision == null || visionConsults >= MAX_VISION_CONSULTS) {
                    logi("local vision requested but unavailable " +
                        "(installed=${vision != null}, consults=$visionConsults)")
                    lastResult = "vision_unavailable"
                    continue
                }
                val target = plan.say
                    .replace(Regex("^find:\\s*", RegexOption.IGNORE_CASE), "")
                    .ifBlank { task }
                val outcome = consultVision(target, obs, reason = "planner_request")
                lastResult = outcome
                if (!alive) return
                continue
            }
            if (plan.actions.isEmpty()) {
                if (plan.done) {
                    logi("local session complete in ${SystemClock.elapsedRealtime() - sessionStart}ms " +
                        "plans=$plans actions=$totalActions")
                    logSummary(sessionStart)
                    finish(plan.say.ifBlank { "Local task done" }, failed = false)
                    return
                }
                // Planner is waiting for the world to settle; don't spin.
                if (++emptyPlans > EMPTY_PLAN_LIMIT) {
                    logSummary(sessionStart)
                    finish("Local task stopped: no progress", failed = true)
                    return
                }
                delay(SETTLE_MS)
                continue
            }
            emptyPlans = 0
            val outcome = execute(plan, obs)
            if (outcome == "ok") lastProgressMs = SystemClock.elapsedRealtime()
            lastResult = outcome
            val stepTotal = SystemClock.elapsedRealtime() - stepStart
            stepTimes += stepTotal
            logi("local step result=$outcome step_total=${stepTotal}ms")
            if (outcome == "type_failed") {
                // Loud, with the reasons — never a silent retry loop.
                logSummary(sessionStart)
                finish("Typing failed: ${typeFailure ?: "unknown reason"}", failed = true)
                return
            }
            if (plan.done) {
                logi("local session complete in ${SystemClock.elapsedRealtime() - sessionStart}ms " +
                    "plans=$plans actions=$totalActions outcome=$outcome")
                logSummary(sessionStart)
                if (outcome == "ok") finish(plan.say.ifBlank { "Local task done" }, failed = false)
                else finish("Local task stopped: final step $outcome", failed = true)
                return
            }
        }
    }

    /**
     * One vision consult (Phase 3): screenshot, locate, and — when the
     * target is found — a coordinate tap through the normal execute
     * path, verified like any other action. Every consult is logged
     * with its reason and result so the benchmark can measure the
     * vision rate against the <20%-of-steps target. Returns an outcome
     * string for the loop's lastResult bookkeeping.
     */
    private suspend fun consultVision(target: String, obs: Observation, reason: String): String {
        val consult = vision ?: return "vision_unavailable"
        visionConsults++
        stage("Looking", target)
        val shot = LocalScreenshot.capture(ax)
        if (shot == null) {
            logi("local vision n=$visionConsults reason=$reason target='$target' screenshot=failed")
            return "vision_failed"
        }
        val found = withContext(Dispatchers.Default) { consult.locate(task, target, shot) }
        logi("local vision n=$visionConsults reason=$reason target='$target' " +
            "found=${found != null} at=${found?.let { "${it.x},${it.y}" } ?: "-"} " +
            "label='${found?.label ?: ""}'")
        if (found == null) return "vision_not_found"
        val tapPlan = ActionPlan(
            planId = 10_000L + visionConsults,
            forObs = obs.obsId,
            actions = listOf(PlanAction("tap", x = found.x, y = found.y,
                expect = Expect(Expect.Kind.ANY_CHANGE))),
            say = "Tap ${found.label.ifBlank { target }} (vision)",
            done = false,
        )
        val outcome = execute(tapPlan, obs)
        if (outcome == "ok") lastProgressMs = SystemClock.elapsedRealtime()
        logi("local vision tap result=$outcome")
        return if (outcome == "ok") "vision_ok" else outcome
    }

    /**
     * The benchmark record (SCOPE §5 Phase 2 gate): one summary line per
     * session with per-stage medians, next to the per-step lines above.
     */
    private fun logSummary(sessionStart: Long) {
        fun median(values: List<Long>): Long =
            if (values.isEmpty()) -1 else values.sorted()[values.size / 2]
        logi("local summary planner=${planner.javaClass.simpleName} handled_by=$handledBy " +
            "vision_consults=$visionConsults " +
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
            if ((action.op == "tap" || action.op == "long_press" || action.op == "type") &&
                node?.password == true) {
                Log.w(TAG, "local refused ${action.op} on password node ${action.node}")
                return "failed"
            }
            stage("Acting", describe(action, obs))
            val dispatchStart = SystemClock.elapsedRealtime()
            when (action.op) {
                "open_app" -> {
                    val ok = LocalApps.open(ax, action.text)
                    logi("local action op=open_app label='${action.text}' ok=$ok " +
                        "dispatch=${SystemClock.elapsedRealtime() - dispatchStart}ms")
                    if (!ok) return "open_failed"
                }
                "type" -> {
                    val failure = typeText(action, obs)
                    logi("local action op=type node=${action.node} " +
                        "failure=${failure ?: "none"} " +
                        "dispatch=${SystemClock.elapsedRealtime() - dispatchStart}ms")
                    if (failure != null) {
                        typeFailure = failure
                        return "type_failed"
                    }
                }
                else -> {
                    val ok = dispatch(action, node, before)
                    logi("local action op=${action.op} node=${action.node} ok=$ok " +
                        "dispatch=${SystemClock.elapsedRealtime() - dispatchStart}ms")
                    if (!ok) return "interrupted"
                }
            }
            if (action.expect.kind != Expect.Kind.NONE) {
                val verifyStart = SystemClock.elapsedRealtime()
                val after = awaitObservation(before)
                val verified = after != null && TreeDiff.verify(action.expect, before, after)
                logi("local verify expect=${action.expect.kind} ok=$verified " +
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

    /**
     * Type [action]'s text into its field (fix1). The field is resolved
     * from the observation — the action's node, else the focused node,
     * else the first editable node — focused by a coordinate tap when it
     * does not already hold input focus, then committed through the
     * [TextEntry] chain, which verifies against the field's real text.
     * Returns null on success, or the failure reason.
     */
    private suspend fun typeText(action: PlanAction, obs: Observation): String? {
        val target = when {
            action.node >= 0 -> obs.node(action.node)
            obs.focusedNode >= 0 -> obs.node(obs.focusedNode)
            else -> obs.nodes.firstOrNull { it.editable }
        } ?: return "no text field on this screen"
        if (target.password) return "refused: password field"
        var live = LocalCapture.liveNode(ax, target) ?: return "the field left the screen"
        if (!live.isFocused) {
            // A real tap through the existing gesture path is the reliable
            // way to focus launcher-style fields; then re-resolve the node.
            val params = JSONObject().put("input_window", obs.windowGen)
                .put("x", target.centerX).put("y", target.centerY)
            callDispatch("click", params)
            delay(SETTLE_MS)
            live = LocalCapture.liveNode(ax, target) ?: return "the field left the screen"
        }
        val port = LiveTextField(ax, owner, live, target.password)
        return when (val result = TextEntry.enter(port, action.text)) {
            is TextEntry.Result.Ok -> {
                logi("local type ok via ${result.method}")
                null
            }
            is TextEntry.Result.PasswordRefused -> "refused: password field"
            is TextEntry.Result.Failed -> result.reasons.joinToString("; ")
        }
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
    private suspend fun dispatch(action: PlanAction, node: TreeNodeData?, obs: Observation): Boolean {
        val windowGen = obs.windowGen
        val params = JSONObject().put("input_window", windowGen)
        val method = when (action.op) {
            "tap" -> {
                if (node != null) {
                    params.put("x", node.centerX).put("y", node.centerY)
                } else if (action.x in 0..1000 && action.y in 0..1000) {
                    // Vision-grounded coordinate tap (Phase 3): action
                    // x/y are the protocol's relative 0..1000 space; the
                    // local picture is the display itself, so scale to
                    // the observation's pixel dimensions.
                    params.put("x", action.x * obs.width / 1000)
                        .put("y", action.y * obs.height / 1000)
                } else return false
                "click"
            }
            "long_press" -> {
                if (node == null) return false
                params.put("x", node.centerX).put("y", node.centerY).put("mouse_button", "right")
                "click"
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
        private const val MAX_VISION_CONSULTS = 3
        private const val IDLE_TIMEOUT_MS = 90_000L
        private const val SETTLE_MS = 250L
        private const val VERIFY_POLL_MS = 75L
        private const val VERIFY_TIMEOUT_MS = 1500L
    }
}
