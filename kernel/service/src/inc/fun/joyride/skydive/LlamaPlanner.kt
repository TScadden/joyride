package inc.`fun`.joyride.skydive

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.suhel.llamabro.ContextSize
import com.suhel.llamabro.DeviceKind
import com.suhel.llamabro.DevicePolicy
import com.suhel.llamabro.LlamaBro
import com.suhel.llamabro.Model
import com.suhel.llamabro.ModelSource
import com.suhel.llamabro.chat
import com.suhel.llamabro.chat.ChatEvent
import com.suhel.llamabro.chat.ChatRequest
import com.suhel.llamabro.chat.Message
import com.suhel.llamabro.chat.ResponseFormat
import com.suhel.llamabro.chat.Timings
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Phase 2 real planner (PHASE2-PLAN): an on-device GGUF model served by
 * llama.cpp through llama-bro's core engine module, behind the same
 * [LocalPlanner] boundary the Phase 1 stub uses. In-process only — no
 * server module, no sockets; the brain never leaves the phone.
 *
 * Shape notes, where the plan met the code:
 * - SCOPE.md contains no verbatim system prompt (the plan's "§2.2" is the
 *   serving-options section), so [SYSTEM_PROMPT] is authored here to the
 *   §2.1 protocol exactly as [LocalTree] / [ActionPlan] implement it.
 * - Generation is stateless per step (system prompt + task + rolling
 *   summary + current observation) instead of a growing chat history:
 *   the context stays bounded no matter how long the task runs, and the
 *   engine's prompt cache still reuses the static prefix. The rolling
 *   summary is ours, closed out with each observation's `last_result`.
 * - Output is grammar-constrained to [PLAN_SCHEMA], then parsed and
 *   validated by [PlanValidator]; one repair retry feeds the validation
 *   errors back, and a second failure ends the step loudly (done plan
 *   whose `say` carries the reason) rather than guessing.
 * - The model loads lazily on the first plan, stays resident for the
 *   life of this planner (one per session), and its load time is logged.
 *   Generation stops at the closing brace of the plan object, so a step
 *   costs roughly the plan's own tokens, not the token cap.
 *
 * fix3: the load is no longer buried inside the first plan call —
 * [preload] runs it at session start under its own LOADING phase, and
 * generation reports its PREFILL (prompt-progress events) and DECODE
 * phases separately through [PlannerProgress], with the full timing
 * breakdown logged per generation. The engine runs on the device's
 * performance cores ([ThreadPolicy]) with a 2048-token logical batch.
 * [abandon] drops an in-flight generation when the session is stopped:
 * consumption halts at the next event, and a result that still arrives
 * is discarded here and again at the session's post-plan checkpoint.
 *
 * fix4: three hardenings from the Dec 18, 2026 field session.
 * - The micro-batch is set EXPLICITLY ([MICRO_BATCH_SIZE]); fix3 only
 *   logged the number while the engine silently used its own default.
 *   The load log now carries the EFFECTIVE placement from the
 *   engine's LoadReport (device, backend, context, and every device
 *   attempt that was skipped, with its reason).
 * - [gpuEnabled] is the opt-in GPU evaluation: on, the load asks the
 *   engine for its fastest device (NPU → GPU → CPU, falling back with
 *   the reason logged); off, the CPU is pinned, which is the proven
 *   path. The OpenCL backend artifact is on the classpath either way.
 * - [abandon] is honored at generation ENTRY and before the repair
 *   retry, not just at the next streamed event: a generation orphaned
 *   by the session's planning timeout must never start a second
 *   generation (the repair) that re-opens a progress epoch over a
 *   later session's UI.
 *
 * plan() blocks; [LocalSession] calls it off the main thread.
 */
class LlamaPlanner(
    context: Context,
    private val spec: ModelSpec,
    private val modelFile: File,
    /** fix4: opt-in GPU acceleration (the planner setting). */
    private val gpuEnabled: Boolean = false,
) : LocalPlanner, SessionWarmup, CancellablePlanner {
    private val appContext = context.applicationContext
    private var planCounter = 0L
    private val history = ArrayList<String>()
    private var pendingSummary: String? = null

    /**
     * fix4: the last observation this planner was shown, the baseline
     * for the next step's diff view. Per planner instance = per
     * session (the service builds one planner per session).
     */
    private var lastShownObs: Observation? = null

    /** fix3: set by [abandon]; an in-flight generation drops its result. */
    @Volatile private var abandoned = false

    override fun abandon() {
        abandoned = true
    }

    /** fix3: load the model NOW (session start), under the LOADING phase. */
    override fun preload() {
        if (!modelFile.isFile) return
        try {
            ensureLoaded()
        } catch (e: Exception) {
            Log.w(TAG, "llama preload failed for ${spec.id}; first plan will retry", e)
        }
    }

    override fun plan(task: String, obs: Observation): ActionPlan {
        abandoned = false
        val planId = ++planCounter
        pendingSummary?.let {
            history += "step ${planId - 1}: $it -> result: ${obs.lastResult}"
            pendingSummary = null
        }
        if (!modelFile.isFile) return fail(planId, obs,
            "The ${spec.displayName} model is not downloaded yet. " +
                "Open the Local task screen and download it first.")
        val loaded = try {
            ensureLoaded()
        } catch (e: Exception) {
            Log.e(TAG, "llama load failed for ${spec.id}", e)
            return fail(planId, obs, "The on-device model failed to load: ${e.message}")
        }
        val prompt = buildPrompt(task, obs)
        // fix3: the prompt's real size, per step — prefill pays for
        // every char here, so the log carries what the step cost to
        // read (the engine's own token counts land in the gen line).
        Log.i(TAG, "llama prompt obs=${obs.obsId} nodes=${obs.nodes.size} " +
            "prompt_chars=${prompt.length + SYSTEM_PROMPT.length}")
        var result = try {
            var r = PlanValidator.parseAndValidate(generate(loaded, prompt), obs, planId)
            if (r is PlanValidator.Result.Invalid) {
                // fix4: a stop/timeout that landed during the first
                // generation abandons the plan HERE — the repair retry
                // must not start a second generation for a session
                // that is already dead (it would re-open a progress
                // epoch and paint a live "Reading screen" counter
                // over the failure the user already saw).
                if (abandoned) throw Abandoned()
                Log.w(TAG, "llama plan rejected for obs ${obs.obsId}: ${r.errors}")
                val repair = prompt + "\n\nYour previous reply was rejected by the validator:\n" +
                    r.errors.joinToString("\n") { "- $it" } +
                    "\nReply again with ONLY the corrected JSON object."
                r = PlanValidator.parseAndValidate(generate(loaded, repair), obs, planId)
            }
            r
        } catch (drop: Abandoned) {
            // fix3: the session was stopped mid-generation. The plan
            // is dropped here; the session's own checkpoint terminates
            // it as Stopped before this result is ever read.
            return fail(planId, obs, "Stopped")
        }
        return when (result) {
            is PlanValidator.Result.Ok -> {
                pendingSummary = describe(result.plan)
                result.plan
            }
            is PlanValidator.Result.Invalid -> {
                Log.e(TAG, "llama plan still invalid for obs ${obs.obsId}: ${result.errors}")
                fail(planId, obs, "Model planner could not produce a valid plan: " +
                    result.errors.joinToString("; "))
            }
        }
    }

    private fun fail(planId: Long, obs: Observation, why: String): ActionPlan =
        ActionPlan(planId, obs.obsId, emptyList(), say = why, done = true, failed = true)

    private fun describe(plan: ActionPlan): String {
        val ops = plan.actions.joinToString(", ") { action ->
            when (action.op) {
                "tap", "long_press" -> "${action.op} node ${action.node}"
                "open_app" -> "open ${action.text}"
                "type" -> "type \"${action.text.take(24)}\""
                "key" -> "key ${action.key}"
                "scroll", "swipe" -> "${action.op} ${action.dir}"
                else -> action.op
            }
        }
        return (plan.say.ifBlank { ops }).take(160)
    }

    private fun buildPrompt(task: String, obs: Observation): String {
        val head = StringBuilder()
        head.append("Task: ").append(task).append('\n')
        head.append("Progress so far:\n")
        if (history.isEmpty()) head.append("(nothing yet)\n")
        else history.takeLast(MAX_HISTORY).forEach { head.append(it).append('\n') }
        head.append("Current screen observation (JSON):\n")
        val tail = "\nReply with the next plan as one JSON object."
        val fixedChars = SYSTEM_PROMPT.length + head.length + tail.length

        // fix4 (budget guard): the observation view is chosen and
        // sized BEFORE generation, against a documented whole-prompt
        // token budget — never measured after the fact. The full view
        // descends the node-limit ladder until its estimate fits.
        val fullLimit = nodeLimitWithinBudget(fixedChars, obs, MAX_PROMPT_TOKENS)
        val fullJson = obs.toJson(fullLimit).toString()
        if (fullLimit < PLANNER_NODE_LIMIT) {
            Log.i(TAG, "llama prompt budget obs=${obs.obsId} node_limit " +
                "$PLANNER_NODE_LIMIT->$fullLimit est_tokens=" +
                "${estimateTokens(fixedChars + fullJson.length)}/$MAX_PROMPT_TOKENS")
        }

        // fix4 (diff observations): after the first step of a session
        // in the same app, the planner gets the DIFF against the last
        // observation it was shown — added/changed in full, removed
        // by id+label, unchanged as compact refs — whenever that is
        // smaller than the guarded full view and inside the budget.
        // The first step, an app change, or a churn-heavy step (diff
        // not smaller) gets the full view. Validation and execution
        // always use the full current tree; only this view changes.
        val prev = lastShownObs
        var viewJson = fullJson
        var viewKind = "full"
        if (prev != null && prev.app == obs.app && prev.obsId != obs.obsId) {
            val diffJson = obs.toDiffJson(prev, PLANNER_NODE_LIMIT).toString()
            if (diffJson.length < fullJson.length &&
                estimateTokens(fixedChars + diffJson.length) <= MAX_PROMPT_TOKENS) {
                viewJson = diffJson
                viewKind = "diff"
            }
        }
        lastShownObs = obs
        Log.i(TAG, "llama prompt view obs=${obs.obsId} kind=$viewKind " +
            "view_chars=${viewJson.length} est_tokens=" +
            "${estimateTokens(fixedChars + viewJson.length)}")
        return head.toString() + viewJson + tail
    }

    private fun ensureLoaded(): Model {
        // Already resident (the common case after the session-start
        // preload): no LOADING phase, no cost.
        LlamaModelSlot.peek("planner:${spec.id}")?.let { return it }
        // Through the shared slot (Phase 3): if the vision model was
        // consulted since, this reloads the planner — one resident
        // llama.cpp model at a time, by llama-bro's own rule.
        val epoch = PlannerProgress.beginLoad()
        try {
            val loaded = LlamaModelSlot.acquire("planner:${spec.id}") {
                val start = SystemClock.elapsedRealtime()
                val threadCount = ThreadPolicy.deviceThreadCount()
                val model = runBlocking {
                    LlamaBro.create(appContext).loadModel(
                        ModelSource.file(modelFile.absolutePath),
                        onProgress = { progress ->
                            if (progress is com.suhel.llamabro.LoadProgress.Loading) {
                                PlannerProgress.onLoadProgress(epoch, progress.fraction)
                            }
                        },
                    ) {
                        contextSize = ContextSize.Fixed(CONTEXT_TOKENS)
                        threads = threadCount
                        batchSize = BATCH_SIZE
                        // fix4: the micro-batch is SET here, not just
                        // logged — fix3's log line claimed 512 while
                        // the config never carried it, so the engine
                        // silently used its own default. 1024 doubles
                        // the previous default while keeping prefill
                        // progress granularity meaningful; llama-bro's
                        // own on-phone finding (F10) is that larger
                        // micro-batches did not help there, and a
                        // 2048-wide physical batch would report
                        // progress only once per whole prompt.
                        microBatchSize = MICRO_BATCH_SIZE
                        // fix4 GPU evaluation: the setting decides.
                        // Off pins the CPU (the proven path); on asks
                        // for the fastest device that loads and the
                        // engine falls back with its reasons recorded
                        // in the LoadReport attempts logged below.
                        devicePolicy = if (gpuEnabled) DevicePolicy.Auto
                            else DevicePolicy.Only(DeviceKind.Cpu)
                    }
                }
                val report = model.loadReport
                Log.i(TAG, "llama load model=${spec.id} " +
                    "ms=${SystemClock.elapsedRealtime() - start} threads=$threadCount " +
                    "batch=$BATCH_SIZE ubatch=$MICRO_BATCH_SIZE ctx=$CONTEXT_TOKENS " +
                    "device=${report.deviceName} backend=${report.backend} " +
                    "device_kind=${report.device} ctx_effective=${report.contextSize} " +
                    "ctx_reason=${report.contextReason} speculative=${report.speculative} " +
                    "gpu_setting=$gpuEnabled " +
                    "attempts=${report.attempts.joinToString("; ") { "${it.kind}:${it.reason}" }}")
                model
            }
            PlannerProgress.loadDone(epoch)
            return loaded
        } catch (e: Exception) {
            PlannerProgress.loadFailed(epoch)
            throw e
        }
    }

    /** One generation; returns the raw reply text. Timings are logged. */
    private fun generate(model: Model, userPrompt: String): String = runBlocking {
        // fix4: never OPEN a generation for a dead session. A plan
        // call orphaned by the planning timeout reaches its repair
        // retry (or any second generation) only through here, and a
        // fresh beginGeneration would mint a new progress epoch and
        // resurrect a live counter over a later session.
        if (abandoned) throw Abandoned()
        val request = ChatRequest {
            messages = listOf(Message.system(SYSTEM_PROMPT), Message.user(userPrompt))
            responseFormat = ResponseFormat.JsonSchema(PLAN_SCHEMA, "action_plan")
            sampling {
                temperature = 0.2f
                maxTokens = MAX_OUTPUT_TOKENS
            }
            reasoning { enableThinking = false }
        }
        val text = StringBuilder()
        var timings: Timings? = null
        var finishReason = "eos"
        val start = SystemClock.elapsedRealtime()
        var firstTokenMs = -1L
        // fix3: generation publishes its PHASES through PlannerProgress
        // — PREFILL from the engine's prompt-progress events (llama.cpp
        // evaluates the prompt in batches; the events carry processed/
        // total/cached), DECODE from the first content token — and the
        // full timing breakdown is recorded at the end. A stop
        // (abandon) halts consumption at the next event; the native
        // request is cancelled with the flow, and any result that
        // still lands is dropped by plan() and the session checkpoint.
        val epoch = PlannerProgress.beginGeneration(MICRO_BATCH_SIZE)
        try {
            model.chat(request).collect { event ->
                if (abandoned) throw Abandoned()
                when (event) {
                    is ChatEvent.PromptProgress ->
                        PlannerProgress.onPromptProgress(epoch,
                            event.processed, event.total, event.cached)
                    is ChatEvent.ContentDelta -> {
                        if (firstTokenMs < 0) {
                            firstTokenMs = SystemClock.elapsedRealtime() - start
                        }
                        text.append(event.delta)
                        PlannerProgress.onToken(epoch)
                        if (PlanValidator.hasCompleteObject(text)) throw Complete()
                    }
                    is ChatEvent.Done -> timings = event.timings
                    else -> Unit
                }
            }
        } catch (complete: Complete) {
            // Stopped at the closing brace of the plan object, as designed.
            finishReason = "grammar_close"
        } catch (drop: Abandoned) {
            PlannerProgress.endWithError(epoch)
            throw drop
        } catch (e: Exception) {
            PlannerProgress.endWithError(epoch)
            throw e
        }
        val genMs = SystemClock.elapsedRealtime() - start
        val t = timings
        if (finishReason == "eos" && t != null && t.predictedTokens >= MAX_OUTPUT_TOKENS) {
            finishReason = "max_tokens"
        }
        // Timing breakdown (fix3). The engine's own numbers win when
        // the Done event carried them; on the grammar_close path the
        // collection stops before Done, so prompt counts fall back to
        // the last prompt-progress event and prefill to the measured
        // time-to-first-token (prefill + first decode).
        val ttftMs = if (firstTokenMs >= 0) firstTokenMs else genMs
        val promptProcessed = t?.promptTokens ?: PlannerProgress.promptProcessed
        val promptCached = t?.cachedTokens ?: PlannerProgress.promptCached
        val engineTotal = (t?.promptTokens ?: 0) + (t?.cachedTokens ?: 0)
        val promptTotal = if (engineTotal > 0) engineTotal else PlannerProgress.promptTotal
        val prefillMs = if (t != null && t.promptPerSecond > 0) {
            (t.promptTokens / t.promptPerSecond * 1000).toLong()
        } else ttftMs
        val decodeTps = t?.predictedPerSecond ?: 0.0
        val stats = PlannerProgress.GenStats(
            promptTokens = promptProcessed,
            cachedTokens = promptCached,
            prefillMs = prefillMs,
            ttftMs = ttftMs,
            decodeTokens = PlannerProgress.tokens,
            decodeTps = decodeTps,
            finishReason = finishReason,
        )
        PlannerProgress.endGeneration(epoch, stats)
        Log.i(TAG, "llama gen ms=$genMs prompt_tokens=$promptTotal " +
            "processed=$promptProcessed cached=$promptCached prefill_ms=$prefillMs " +
            "prompt_tps=${t?.promptPerSecond ?: 0.0} " +
            "ttft_ms=$ttftMs predicted=${stats.decodeTokens} decode_tps=$decodeTps " +
            "finish=$finishReason")
        text.toString()
    }

    /** Control-flow only: the plan object is complete; stop generating. */
    private class Complete : Exception()

    /** Control-flow only: the session was stopped; drop this generation. */
    private class Abandoned : Exception()

    companion object {
        private const val TAG = "Joyride"
        // fix3: 8192 (was 4096). The compact observation (fix3) cut a
        // dense screen's prompt from ~5.4k to ~3k tokens, but the
        // system prompt plus a full history on a dense screen could
        // still crowd 4096 — an over-long prompt fails the request,
        // which presented as another silent stall. The KV cost of the
        // headroom is ~150 MB at 8192 for the 3B; the phone has it.
        private const val CONTEXT_TOKENS = 8192
        // fix3: the logical batch for prompt processing — llama.cpp's
        // own default (2048), up from llama-bro's phone default of
        // 512, so a multi-thousand-token prompt is offered to the
        // engine in fewer, larger batches. Thread count is NOT a
        // constant anymore: it comes from ThreadPolicy (the device's
        // performance-core count).
        private const val BATCH_SIZE = 2048
        // fix4: the physical micro-batch, now actually passed to the
        // engine (fix3 logged 512 without setting it). 1024 doubles
        // the previous implicit default; llama-bro's own on-phone
        // finding (F10) is that larger micro-batches did not help on
        // its test phone, and at the full 2048 the engine would
        // report prefill progress only once per whole prompt — the
        // frozen-counter failure of Dec 18, 2026 by design. This is
        // the value the progress label's batch count is computed
        // from, so what the user sees and what the engine runs agree.
        private const val MICRO_BATCH_SIZE = 1024
        // fix2: plans are at most 6 short actions; 384 tokens is ample
        // headroom and caps the worst-case step. The closing-brace stop
        // still ends most generations far earlier.
        private const val MAX_OUTPUT_TOKENS = 384
        private const val MAX_HISTORY = 6
        private const val PLANNER_NODE_LIMIT = 120
        // fix4 (prefill budget guard): no step's whole prompt —
        // system prompt, task, history, observation — may exceed this
        // estimated token count. 4096 is half the 8192 context (the
        // rest stays free for the reply and the engine's cache), and
        // it is enforced BEFORE generation by descending
        // [NODE_LIMIT_LADDER]; a monster prompt degrades to the
        // focused/editable/tappable core instead of being fed whole.
        private const val MAX_PROMPT_TOKENS = 4096
        private val NODE_LIMIT_LADDER = listOf(120, 80, 50, 30)

        /**
         * Rough token estimate for budgeting: ~3 chars per token for
         * the compact-JSON + English mix these prompts are made of.
         * fix3 measured ~3.3 chars/token on real prompts; 3 overestimates
         * the token count slightly, which is the safe side of a budget.
         */
        internal fun estimateTokens(chars: Int): Int = (chars + 2) / 3

        /**
         * fix4 budget guard, pure: the largest ladder node limit whose
         * serialized full view keeps the whole prompt (whose fixed
         * part is [fixedPromptChars] chars) within [maxTokens]
         * estimated tokens. The ladder's floor applies when even the
         * smallest view is over — the core nodes still go out.
         */
        internal fun nodeLimitWithinBudget(
            fixedPromptChars: Int,
            obs: Observation,
            maxTokens: Int,
        ): Int {
            for (limit in NODE_LIMIT_LADDER) {
                val total = estimateTokens(fixedPromptChars + obs.toJson(limit).toString().length)
                if (total <= maxTokens) return limit
            }
            return NODE_LIMIT_LADDER.last()
        }

        // Authored to the §2.1 protocol as implemented by LocalTree /
        // ActionPlan (SCOPE.md ships no verbatim prompt; see class doc).
        const val SYSTEM_PROMPT = """You are Rusty, an on-device phone agent. You control the phone one step at a time.
You are given a task and an observation of the current screen as JSON. The observation lists UI nodes; each node has an id, role, bounds, and the actions it supports ("click", "long_click", "scroll", "set_text"). A node's "text" and "desc" appear only when non-empty; a node is editable when its actions include "set_text", scrollable when they include "scroll", and "focused":true marks the focused node. Node 1 is the window root; never tap it.
Reply with ONE JSON object only, no other text:
{"actions":[ ... ], "say":"...", "done":false, "need_vision":false}
Each action is one of:
{"op":"tap","node":12} - tap node 12 (the node must list "click")
{"op":"long_press","node":12} - long-press node 12 (the node must list "long_click")
{"op":"open_app","text":"Clock"} - open an app by its name; always use this to open an app instead of the app drawer or launcher search
{"op":"type","text":"hello","node":12} - type into node 12; name the field whenever you can see it (omit "node" only when the field is already focused and not listed)
{"op":"key","key":"enter_safe"} - keys: enter_safe, back, home, delete, tab
{"op":"scroll","dir":"down"} or {"op":"swipe","dir":"up"} - dir is "up" or "down"
{"op":"expect","any_change":true} - placed after an action, verifies the screen changed; variants: "window_change":true, "text_present":"..."
After the first screen of a task, the observation may be a DIFF against the previous screen, marked "diff_from_previous":true. In a diff, "added" and "changed" list nodes in full with their CURRENT ids; "removed" lists nodes that are gone (their ids are from the previous screen — do not use them); "unchanged" lists the other current nodes compactly (id, text/desc when present, actions; bounds omitted because they did not change). Every id in "added", "changed", and "unchanged" is a current-screen id you can act on. "unchanged" may be capped ("unchanged_omitted" says how many more unchanged nodes exist beyond the ones listed).
Rules:
- Reference nodes only by ids present in the observation. Never tap a node marked "password":true.
- Batch actions that belong together (tap a field, type, press enter_safe) and put an expect after the last one.
- Keep plans short: at most 6 actions.
- Set "done":true with an empty actions list when the task is complete, and say what was accomplished in "say".
- If the screen does not contain what you need, scroll or use the back key. If you cannot proceed, set "done":true and explain why in "say".
- "say" is a short present-tense description of this step.
- Set "need_vision":true only when the tree cannot tell you what is on screen (an image, an unlabeled icon, a canvas). Then make "say" name the exact thing to find, like "Find: the round shutter button", and leave actions empty; the vision fallback will look at the actual screen and tap it."""

        const val PLAN_SCHEMA = """{
  "type": "object",
  "properties": {
    "actions": {
      "type": "array",
      "items": {
        "type": "object",
        "properties": {
          "op": {"type": "string", "enum": ["tap", "long_press", "type", "key", "scroll", "swipe", "expect", "open_app"]},
          "node": {"type": "integer"},
          "x": {"type": "integer"},
          "y": {"type": "integer"},
          "text": {"type": "string"},
          "key": {"type": "string"},
          "dir": {"type": "string"},
          "any_change": {"type": "boolean"},
          "window_change": {"type": "boolean"},
          "text_present": {"type": "string"}
        },
        "required": ["op"]
      }
    },
    "say": {"type": "string"},
    "done": {"type": "boolean"},
    "need_vision": {"type": "boolean"}
  },
  "required": ["actions", "done"]
}"""
    }
}
