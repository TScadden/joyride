package inc.`fun`.joyride.skydive

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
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
    /** fix2: the resolved planner's display name, printed in the
     *  session header so the active brain is never a guess. */
    private val plannerLabel: String = planner.javaClass.simpleName,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /**
     * fix3: the one real stop/terminal state. [stop] flips it, the
     * loop's checkpoints read it, and every exit path terminates
     * through it (first-wins) — a stopped or finished session ALWAYS
     * publishes its terminal state, so no surface can go on calling
     * it alive (the Dec 18, 2026 "Stop doesn't stop" field failure).
     */
    private val control = SessionControl()
    private var sessionStartMs = 0L
    private var obsCounter = 0L
    private var totalActions = 0
    private var plans = 0
    private val planTimes = ArrayList<Long>()
    private val stepTimes = ArrayList<Long>()
    private val prefillTimes = ArrayList<Long>()
    private val ttftTimes = ArrayList<Long>()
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

    /**
     * Terminate the session (first-wins through [control]) and write
     * the terminal state to every visible surface. Whoever wins the
     * termination owns the write; later calls are no-ops, so a stop
     * racing a finish can never overwrite the real outcome.
     */
    private fun terminate(kind: SessionControl.Kind, message: String) {
        if (!control.terminate(kind, message)) return
        if (sessionStartMs > 0) logSummary(sessionStartMs)
        // Read the EFFECTIVE kind back: a recorded stop promotes any
        // racing ending to STOPPED inside control, and the surfaces
        // must show what control decided.
        LocalStatus.update(
            stage = when (control.kind) {
                SessionControl.Kind.DONE -> "Done"
                SessionControl.Kind.FAILED -> "Failed"
                SessionControl.Kind.STOPPED -> "Stopped"
                SessionControl.Kind.RUNNING -> "Done"
            },
            detail = message,
            steps = plans, actions = totalActions, running = false,
            planMedianMs = median(planTimes), stepMedianMs = median(stepTimes),
            phaseText = "")
    }

    /** End the session with the outcome on every visible surface. */
    private fun finish(message: String, failed: Boolean) {
        terminate(
            if (failed) SessionControl.Kind.FAILED else SessionControl.Kind.DONE,
            message)
        owner.localStage(if (failed) "Failed" else "Done")
        owner.end(message)
    }

    private fun stoppedDetail(): String =
        "Session stopped · steps=$plans actions=$totalActions"

    private fun median(values: List<Long>): Long =
        if (values.isEmpty()) -1 else values.sorted()[values.size / 2]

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

    /**
     * THE stop path (fix3) — every entry point (status-area button,
     * overlay chip, notification) converges on the service's end(),
     * which calls this. It does not merely dismiss UI:
     * 1. [control] flips inactive, so the loop's checkpoints refuse
     *    any further action — including one from a plan already
     *    generated (the post-plan checkpoint reads the same state);
     * 2. an in-flight generation is abandoned (its result is dropped
     *    by the planner, and [PlannerProgress.invalidate] stops its
     *    orphaned events from writing into any later session);
     * 3. the terminal "Stopped" state, with the step summary, is
     *    written SYNCHRONOUSLY here — before the owner tears down a
     *    single view, so the proof of ending exists first and the UI
     *    disappearing is the last thing that happens.
     */
    fun stop() {
        control.stop()
        (planner as? CancellablePlanner)?.abandon()
        PlannerProgress.invalidate()
        terminate(SessionControl.Kind.STOPPED, stoppedDetail())
        scope.cancel()
    }

    private val alive get() = control.isActive && SkydiveForeground.active === owner

    private suspend fun run() {
        val sessionStart = SystemClock.elapsedRealtime()
        sessionStartMs = sessionStart
        lastProgressMs = sessionStart
        LocalStatus.reset()
        // fix3: the planner phase ticker. While a phase is active
        // (model loading, prefill, decode) its label owns the status
        // screen's phase line and the overlay pill, refreshed on the
        // phase's own clock; between phases the loop's stage() calls
        // own the pill again.
        val phaseTicker = scope.launch {
            var lastLabel = ""
            while (true) {
                delay(PHASE_TICK_MS)
                val label = PlannerProgress.label()
                if (label.isNotEmpty()) {
                    LocalStatus.update(phaseText = label)
                    owner.localStage(label)
                } else if (lastLabel.isNotEmpty()) {
                    LocalStatus.update(phaseText = "")
                }
                lastLabel = label
            }
        }
        // fix3: warm the planner model NOW, at session start, under
        // its own LOADING phase — never lazily inside the first plan
        // call, where its seconds sat invisible under "Thinking".
        (planner as? SessionWarmup)?.let { warm ->
            scope.launch(Dispatchers.Default) { runCatching { warm.preload() } }
        }
        // The active planner, in the header from the first second: a
        // session must never run a different brain than the screen
        // says it is running (fix2, Root Cause A).
        LocalStatus.update(detail = "Planner: $plannerLabel")
        logi("local session start task='$task' planner=$plannerLabel seed=${seed != null}")
        owner.connected(false)
        var lastResult = "none"
        var emptyPlans = 0
        try {
        while (alive) {
            if (plans >= MAX_PLANS || totalActions >= MAX_ACTIONS) {
                finish("Local task stopped: budget reached", failed = true)
                return
            }
            // Session policy (SCOPE §6.4): no wall-clock cap, but an
            // idle timeout — 90 s without a single successful step ends
            // the session instead of looping forever.
            if (SystemClock.elapsedRealtime() - lastProgressMs > IDLE_TIMEOUT_MS) {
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
                        finish(resolution.plan.say.ifBlank { "Done" }, failed = false)
                        return
                    }
                    if (outcome == "type_failed") {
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
            stage("Thinking", plannerLabel)
            // Planners may block (Phase 2 runs a model); never on Main.
            // Hard per-step timeout: a generation that produces no plan
            // inside the bound ends the session loudly, with the
            // message naming the PHASE that ate the budget (fix3).
            // Live progress rides the session phase ticker above.
            val statsBefore = PlannerProgress.lastStats
            // fix4: the plan call runs through PlanCall (an async
            // child whose await is cancellation-responsive), so the
            // 60 s bound lands ON TIME even though the native
            // generation underneath cannot be interrupted — the old
            // withContext shape only "timed out" when the generation
            // happened to return, which is how a field step sailed to
            // 112 s under a 60 s bound. On timeout the message is
            // read from the phase state FIRST (it names the phase and
            // its counts), then the generation is abandoned and its
            // progress epoch invalidated: the orphan can neither move
            // this session's UI nor open a repair generation over the
            // next one, and the pill dies with the step.
            val plan = PlanCall.run(scope, PLAN_TIMEOUT_MS) { planner.plan(task, obs) }
            if (plan == null) {
                if (control.stopped) {
                    terminate(SessionControl.Kind.STOPPED, stoppedDetail())
                    return
                }
                val message = PlannerProgress.timeoutMessage(PLAN_TIMEOUT_MS, plannerLabel)
                (planner as? CancellablePlanner)?.abandon()
                PlannerProgress.invalidate()
                finish(message, failed = true)
                return
            }
            // fix3 CHECKPOINT (the emergency-brake guarantee): a stop
            // that landed while the planner was generating kills the
            // plan HERE — after generation, before any bookkeeping
            // that could lead to a dispatch. The plan is dropped,
            // never executed, however it arrived.
            if (!control.isActive) {
                terminate(SessionControl.Kind.STOPPED, stoppedDetail())
                return
            }
            val planMs = SystemClock.elapsedRealtime() - planStart
            planTimes += planMs
            plans++
            LocalStatus.update(lastPlanMs = planMs, planMedianMs = median(planTimes))
            val freshStats = PlannerProgress.lastStats
                ?.takeIf { it !== statsBefore }
            if (freshStats != null) {
                prefillTimes += freshStats.prefillMs
                ttftTimes += freshStats.ttftMs
            }
            logi("local step obs=${obs.obsId} gen=${obs.windowGen} app=${obs.app} " +
                "nodes=${obs.nodes.size} truncated=${obs.truncated} serialize=${serializeMs}ms plan=${planMs}ms " +
                (if (freshStats != null) "prefill=${freshStats.prefillMs}ms ttft=${freshStats.ttftMs}ms " +
                    "prompt_tokens=${freshStats.promptTotalTokens} cached=${freshStats.cachedTokens} " +
                    "prompt_tps=${freshStats.promptTps} decode_tps=${freshStats.decodeTps} " else "") +
                "plan_id=${plan.planId} actions=${plan.actions.size} done=${plan.done} say='${plan.say}'")
            if (plan.say.isNotBlank()) stage("Thinking", plan.say)
            if (plan.forObs != obs.obsId) {
                Log.w(TAG, "local plan for stale obs ${plan.forObs}, re-planning")
                lastResult = "failed"
                continue
            }
            if (plan.failed) {
                // A planner reporting failure (fix2) ends the session
                // AS a failure — never as a quiet "Done".
                finish(plan.say.ifBlank { "Planner failed" }, failed = true)
                return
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
                    finish(plan.say.ifBlank { "Local task done" }, failed = false)
                    return
                }
                // Planner is waiting for the world to settle; don't spin.
                if (++emptyPlans > EMPTY_PLAN_LIMIT) {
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
            LocalStatus.update(stepMedianMs = median(stepTimes))
            logi("local step result=$outcome step_total=${stepTotal}ms")
            if (outcome == "type_failed") {
                // Loud, with the reasons — never a silent retry loop.
                finish("Typing failed: ${typeFailure ?: "unknown reason"}", failed = true)
                return
            }
            if (plan.done) {
                logi("local session complete in ${SystemClock.elapsedRealtime() - sessionStart}ms " +
                    "plans=$plans actions=$totalActions outcome=$outcome")
                if (outcome == "ok") finish(plan.say.ifBlank { "Local task done" }, failed = false)
                else finish("Local task stopped: final step $outcome", failed = true)
                return
            }
        }
        } catch (ce: CancellationException) {
            // A stop (or owner teardown) cancelled the loop while it
            // was suspended — mid-generation, mid-wait, mid-dispatch.
            // The finally below writes the terminal state: a session
            // NEVER exits silently (fix3, the "Stop doesn't stop"
            // failure — the loop died and every surface kept calling
            // it alive because nothing published its death).
        } finally {
            phaseTicker.cancel()
            if (!control.isTerminal) {
                if (control.stopped) terminate(SessionControl.Kind.STOPPED, stoppedDetail())
                else terminate(SessionControl.Kind.FAILED, "Session ended unexpectedly")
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
        logi("local summary planner=$plannerLabel handled_by=$handledBy " +
            "vision_consults=$visionConsults " +
            "vision_rate=${if (plans > 0) visionConsults * 100 / plans else 0}% " +
            "total_ms=${SystemClock.elapsedRealtime() - sessionStart} plans=$plans " +
            "actions=$totalActions plan_median_ms=${median(planTimes)} " +
            "step_median_ms=${median(stepTimes)} " +
            "prefill_median_ms=${median(prefillTimes)} ttft_median_ms=${median(ttftTimes)}")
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
            // fix4 (Defect 1): open_app verifies itself inline (the
            // foreground wait below) and skips the generic expect
            // check after the dispatch — that check is the one that
            // failed a successful cold launch at 135 ms.
            var verifiedInline = false
            when (action.op) {
                "open_app" -> {
                    val targetPkg = LocalApps.resolvePackage(ax, action.text)
                    val ok = LocalApps.open(ax, action.text)
                    logi("local action op=open_app label='${action.text}' ok=$ok " +
                        "target=$targetPkg " +
                        "dispatch=${SystemClock.elapsedRealtime() - dispatchStart}ms")
                    if (!ok) return "open_failed"
                    if (targetPkg != null) {
                        // Success means exactly one thing: the target
                        // package is the foreground window. A cold
                        // launch takes seconds to get there, so wait
                        // it out (bounded) instead of sampling once.
                        val waitStart = SystemClock.elapsedRealtime()
                        owner.observe()
                        val front = ForegroundWait.await(
                            foreground = {
                                LocalCapture.capture(ax, owner, before.obsId, "ok")?.app
                            },
                            target = targetPkg,
                            nowMs = { SystemClock.elapsedRealtime() },
                        )
                        logi("local open verify target=$targetPkg ok=$front " +
                            "wait=${SystemClock.elapsedRealtime() - waitStart}ms")
                        if (!front) return "open_failed"
                        verifiedInline = true
                        LocalCapture.capture(ax, owner, before.obsId, "ok")
                            ?.let { before = it }
                    }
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
            if (verifiedInline) {
                // open_app: verified by the foreground wait above.
            } else if (action.expect.kind != Expect.Kind.NONE) {
                val verifyStart = SystemClock.elapsedRealtime()
                val after = awaitObservation(before, action.expect.kind)
                val verified = after != null && TreeDiff.verify(action.expect, before, after)
                logi("local verify expect=${action.expect.kind} ok=$verified " +
                    "verify=${SystemClock.elapsedRealtime() - verifyStart}ms")
                if (!verified) return "failed"
                if (after != null) before = after
            } else {
                // fix2: event-driven settle. The old code always paid
                // a fixed 250 ms wait here; now the step proceeds the
                // moment the tree is stable and only polls (briefly)
                // while it keeps changing.
                awaitStable(before)?.let { before = it }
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
    private suspend fun awaitObservation(before: Observation, kind: Expect.Kind): Observation? {
        // Change-class expects resolve the moment the tree moves, so
        // their budget only bounds a genuinely dead screen; text
        // results can legitimately take longer to land.
        val budget = if (kind == Expect.Kind.TEXT_PRESENT) {
            VERIFY_TIMEOUT_MS
        } else {
            VERIFY_CHANGE_TIMEOUT_MS
        }
        val deadline = SystemClock.elapsedRealtime() + budget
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

    /**
     * Wait until the tree stops changing, then return the freshest
     * capture. Returns immediately when the first capture already
     * matches [before] — the common case, and the one the old fixed
     * settle wait taxed on every action.
     */
    private suspend fun awaitStable(before: Observation): Observation? {
        owner.observe()
        var latest = LocalCapture.capture(ax, owner, before.obsId, "ok") ?: return null
        if (TreeDiff.signatures(latest) == TreeDiff.signatures(before)) return latest
        val deadline = SystemClock.elapsedRealtime() + STABLE_TIMEOUT_MS
        while (alive && SystemClock.elapsedRealtime() < deadline) {
            delay(STABLE_POLL_MS)
            owner.observe()
            val next = LocalCapture.capture(ax, owner, before.obsId, "ok") ?: return latest
            val stable = TreeDiff.signatures(next) == TreeDiff.signatures(latest)
            latest = next
            if (stable) return latest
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
        private const val VERIFY_POLL_MS = 50L
        private const val VERIFY_TIMEOUT_MS = 1500L
        private const val VERIFY_CHANGE_TIMEOUT_MS = 1000L
        private const val STABLE_TIMEOUT_MS = 400L
        private const val STABLE_POLL_MS = 50L
        /** Hard per-step planning bound (fix2): 60 s for one plan. */
        private const val PLAN_TIMEOUT_MS = 60_000L
        /** fix3: how often the planner phase label is refreshed. */
        private const val PHASE_TICK_MS = 300L
    }
}
