package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Phase 2 plan gate (PHASE2-PLAN "Integration shape"): a model reply is
 * untrusted text until it survives this validator. The pipeline is
 * extract → parse → validate, all pure Kotlin + org.json so it runs under
 * the JVM unit tests with no Android and no model involved.
 *
 * Validation rules, checked against the observation the plan is FOR:
 * - the reply contains exactly one JSON object with an "actions" array;
 * - every action's op is one of the protocol ops;
 * - tap / long_press reference a node that exists in the observation, is
 *   enabled, is not a password field, and declares the matching capability
 *   ("click" / "long_click") in its serialized action list;
 * - type has non-blank text and the screen has an editable field;
 * - key is on the allow-list the dispatch layer understands;
 * - scroll / swipe name a direction the executor implements (up / down);
 * - a plan holds at most [MAX_ACTIONS] actions, and an empty plan is only
 *   legal as a finished plan (done = true).
 *
 * Errors come back as plain sentences: [LlamaPlanner] feeds them back to
 * the model verbatim for its single repair retry.
 */
object PlanValidator {
    const val MAX_ACTIONS = 6

    private val OPS = setOf("tap", "long_press", "type", "key", "scroll", "swipe", "expect", "open_app")
    private val KEYS = setOf("enter_safe", "enter", "back", "home", "delete", "tab")
    private val DIRS = setOf("up", "down")

    sealed interface Result {
        data class Ok(val plan: ActionPlan) : Result
        data class Invalid(val errors: List<String>) : Result
    }

    /**
     * Find the first balanced JSON object in [text] (models wrap replies in
     * prose or code fences despite instructions). Returns the object's raw
     * text, or null when no balanced object exists.
     */
    fun extractJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }

    /** True once [text] holds a complete balanced JSON object. */
    fun hasCompleteObject(text: CharSequence): Boolean = extractJsonObject(text.toString()) != null

    fun parseAndValidate(text: String, obs: Observation, planId: Long): Result {
        val raw = extractJsonObject(text)
            ?: return Result.Invalid(listOf("reply contained no JSON object"))
        val json = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            return Result.Invalid(listOf("reply was not valid JSON: ${e.message}"))
        }
        val structural = checkStructure(json)
        if (structural.isNotEmpty()) return Result.Invalid(structural)
        // Reuse the Phase 1 wire parser so the model path and the stub path
        // can never drift apart; plan identity is ours, not the model's.
        json.put("plan_id", planId)
        json.put("for_obs", obs.obsId)
        val plan = try {
            ActionPlan.fromJson(json)
        } catch (e: JSONException) {
            return Result.Invalid(listOf("plan JSON did not parse: ${e.message}"))
        } catch (e: NumberFormatException) {
            return Result.Invalid(listOf("plan JSON did not parse: ${e.message}"))
        }
        val errors = validate(plan, obs)
        return if (errors.isEmpty()) Result.Ok(plan) else Result.Invalid(errors)
    }

    private fun checkStructure(json: JSONObject): List<String> {
        val errors = ArrayList<String>()
        val actions = json.opt("actions")
        if (actions !is JSONArray) {
            errors.add("\"actions\" must be an array")
            return errors
        }
        for (i in 0 until actions.length()) {
            val entry = actions.opt(i)
            if (entry !is JSONObject) {
                errors.add("action ${i + 1} is not an object")
                continue
            }
            val op = entry.optString("op")
            if (op.isEmpty()) errors.add("action ${i + 1} has no \"op\"")
            else if (op !in OPS) errors.add("action ${i + 1} uses unknown op \"$op\"")
        }
        return errors
    }

    private fun validate(plan: ActionPlan, obs: Observation): List<String> {
        val errors = ArrayList<String>()
        if (plan.actions.size > MAX_ACTIONS)
            errors.add("plan has ${plan.actions.size} actions; the limit is $MAX_ACTIONS")
        if (plan.actions.isEmpty() && !plan.done)
            errors.add("plan has no actions but done is false; do something or finish")
        plan.actions.forEachIndexed { index, action ->
            val where = "action ${index + 1} (${action.op})"
            when (action.op) {
                "tap", "long_press" -> {
                    val node = obs.node(action.node)
                    when {
                        // Node-less tap: only as a vision-grounded
                        // coordinate tap in relative 0..1000 space.
                        action.node < 0 && action.op == "tap" -> {
                            if (action.x !in 0..1000 || action.y !in 0..1000)
                                errors.add("$where: node-less tap needs x and y in 0..1000")
                        }
                        node == null ->
                            errors.add("$where: node ${action.node} is not in the observation")
                        node.password ->
                            errors.add("$where: node ${action.node} is a password field; never tap it")
                        !node.enabled ->
                            errors.add("$where: node ${action.node} is disabled")
                        action.op == "tap" && !node.clickable ->
                            errors.add("$where: node ${action.node} does not support click")
                        action.op == "long_press" && !node.longClickable ->
                            errors.add("$where: node ${action.node} does not support long_click")
                    }
                }
                "type" -> {
                    if (action.text.isBlank()) {
                        errors.add("$where: type needs non-empty text")
                    } else if (action.node >= 0) {
                        // Node-targeted typing (fix1): the field is named, so
                        // it does not have to declare itself editable — the
                        // launcher search field does not. It must exist, not
                        // be a password field, and plausibly take text
                        // (editable, focused, or tappable).
                        val node = obs.node(action.node)
                        when {
                            node == null ->
                                errors.add("$where: node ${action.node} is not in the observation")
                            node.password ->
                                errors.add("$where: node ${action.node} is a password field; never type into it")
                            !node.editable && !node.focused && !node.clickable ->
                                errors.add("$where: node ${action.node} cannot receive text")
                        }
                    } else if (obs.nodes.none { it.editable } && obs.focusedNode < 0) {
                        errors.add("$where: no editable field is on this screen")
                    }
                }
                "open_app" -> {
                    if (action.text.isBlank())
                        errors.add("$where: open_app needs an app label in \"text\"")
                }
                "key" -> if (action.key !in KEYS)
                    errors.add("$where: key \"${action.key}\" is not one of ${KEYS.joinToString()}")
                "scroll", "swipe" -> if (action.dir !in DIRS)
                    errors.add("$where: dir must be \"up\" or \"down\"")
                else -> errors.add("$where: unsupported op")
            }
        }
        return errors
    }
}
