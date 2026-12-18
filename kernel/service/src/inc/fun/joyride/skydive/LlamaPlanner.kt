package inc.`fun`.joyride.skydive

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.suhel.llamabro.ContextSize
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
 * plan() blocks; [LocalSession] calls it off the main thread.
 */
class LlamaPlanner(
    context: Context,
    private val spec: ModelSpec,
    private val modelFile: File,
) : LocalPlanner {
    private val appContext = context.applicationContext
    private var planCounter = 0L
    private val history = ArrayList<String>()
    private var pendingSummary: String? = null

    override fun plan(task: String, obs: Observation): ActionPlan {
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
        var result = PlanValidator.parseAndValidate(generate(loaded, prompt), obs, planId)
        if (result is PlanValidator.Result.Invalid) {
            Log.w(TAG, "llama plan rejected for obs ${obs.obsId}: ${result.errors}")
            val repair = prompt + "\n\nYour previous reply was rejected by the validator:\n" +
                result.errors.joinToString("\n") { "- $it" } +
                "\nReply again with ONLY the corrected JSON object."
            result = PlanValidator.parseAndValidate(generate(loaded, repair), obs, planId)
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
        val sb = StringBuilder()
        sb.append("Task: ").append(task).append('\n')
        sb.append("Progress so far:\n")
        if (history.isEmpty()) sb.append("(nothing yet)\n")
        else history.takeLast(MAX_HISTORY).forEach { sb.append(it).append('\n') }
        sb.append("Current screen observation (JSON):\n")
        // fix2 (Defect 2b): generation is stateless per step, so the
        // observation is re-prefilled in full every step and dominates
        // the prompt. The planner sees a prioritized subset (focused,
        // editable and tappable nodes first); the session still plans
        // and verifies against the full tree.
        sb.append(obs.toJson(PLANNER_NODE_LIMIT).toString()).append('\n')
        sb.append("Reply with the next plan as one JSON object.")
        return sb.toString()
    }

    private fun ensureLoaded(): Model =
        // Through the shared slot (Phase 3): if the vision model was
        // consulted since, this reloads the planner — one resident
        // llama.cpp model at a time, by llama-bro's own rule.
        LlamaModelSlot.acquire("planner:${spec.id}") {
            val start = SystemClock.elapsedRealtime()
            val loaded = runBlocking {
                LlamaBro.create(appContext).loadModel(
                    ModelSource.file(modelFile.absolutePath),
                ) {
                    contextSize = ContextSize.Fixed(CONTEXT_TOKENS)
                    threads = THREADS
                }
            }
            Log.i(TAG, "llama load model=${spec.id} ms=${SystemClock.elapsedRealtime() - start}")
            loaded
        }

    /** One generation; returns the raw reply text. Timings are logged. */
    private fun generate(model: Model, userPrompt: String): String = runBlocking {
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
        // fix2: publish live progress (elapsed + tokens so far) so the
        // Thinking state visibly moves, and record HOW generation ended
        // — a runaway generation that never closes its JSON shows up
        // here as finish=max_tokens at the cap, step after step.
        PlannerProgress.begin()
        try {
            model.chat(request).collect { event ->
                when (event) {
                    is ChatEvent.ContentDelta -> {
                        text.append(event.delta)
                        PlannerProgress.onToken()
                        if (PlanValidator.hasCompleteObject(text)) throw Complete()
                    }
                    is ChatEvent.Done -> timings = event.timings
                    else -> Unit
                }
            }
        } catch (complete: Complete) {
            // Stopped at the closing brace of the plan object, as designed.
            finishReason = "grammar_close"
        } catch (e: Exception) {
            PlannerProgress.end("error")
            throw e
        }
        val t = timings
        if (finishReason == "eos" && t != null && t.predictedTokens >= MAX_OUTPUT_TOKENS) {
            finishReason = "max_tokens"
        }
        PlannerProgress.end(finishReason)
        Log.i(TAG, "llama gen ms=${SystemClock.elapsedRealtime() - start} " +
            "prompt_tokens=${t?.promptTokens} cached=${t?.cachedTokens} " +
            "predicted=${t?.predictedTokens} pred_tps=${t?.predictedPerSecond} " +
            "finish=$finishReason tokens=${PlannerProgress.lastTokens}")
        text.toString()
    }

    /** Control-flow only: the plan object is complete; stop generating. */
    private class Complete : Exception()

    companion object {
        private const val TAG = "Joyride"
        private const val CONTEXT_TOKENS = 4096
        private const val THREADS = 4
        // fix2: plans are at most 6 short actions; 384 tokens is ample
        // headroom and caps the worst-case step. The closing-brace stop
        // still ends most generations far earlier.
        private const val MAX_OUTPUT_TOKENS = 384
        private const val MAX_HISTORY = 6
        private const val PLANNER_NODE_LIMIT = 120

        // Authored to the §2.1 protocol as implemented by LocalTree /
        // ActionPlan (SCOPE.md ships no verbatim prompt; see class doc).
        const val SYSTEM_PROMPT = """You are Rusty, an on-device phone agent. You control the phone one step at a time.
You are given a task and an observation of the current screen as JSON. The observation lists UI nodes; each node has an id, role, text, desc, bounds, and the actions it supports ("click", "long_click", "scroll", "set_text"). Node 1 is the window root; never tap it.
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
