package inc.`fun`.joyride.skydive

/**
 * fix2 (field report Dec 18, 2026, Root Cause A): the ONE place a
 * planner choice becomes a planner. A session ran the stub while the
 * picker showed the 3B model selected and installed — the choice was
 * re-read across an async boundary and every fallback was silent, so
 * the UI and the session disagreed without a trace.
 *
 * The rules here are the fix, and they are testable:
 * - kind "llama" + model installed → that model, never anything else.
 * - kind "llama" + model NOT installed → [MissingModel], which the
 *   session surfaces as a loud step-1 failure. It NEVER degrades to
 *   the stub silently.
 * - anything else → the stub, which is a legitimate explicit choice.
 *
 * Every entry point (typed tasks, voice, the assistant panel) resolves
 * through here, and the session header prints [describe] so the active
 * planner is visible at a glance.
 */
sealed interface PlannerResolution {
    fun describe(): String

    data object Stub : PlannerResolution {
        override fun describe(): String = "Stub planner"
    }

    data class Llama(val spec: ModelSpec) : PlannerResolution {
        override fun describe(): String = spec.displayName
    }

    data class MissingModel(val spec: ModelSpec) : PlannerResolution {
        override fun describe(): String = "${spec.displayName} (not downloaded)"
    }

    companion object {
        fun resolve(
            kind: String?,
            modelId: String?,
            isInstalled: (ModelSpec) -> Boolean,
        ): PlannerResolution {
            if (kind != "llama") return Stub
            val spec = ModelCatalog.byId(modelId) ?: ModelCatalog.DEFAULT
            return if (isInstalled(spec)) Llama(spec) else MissingModel(spec)
        }
    }
}

/**
 * A planner that exists only to say, loudly and immediately, why the
 * chosen planner cannot run. Returned for [PlannerResolution.MissingModel]
 * so the session ends at step 1 with the reason in the visible status
 * instead of silently running a different brain.
 */
class UnavailablePlanner(private val reason: String) : LocalPlanner {
    private var counter = 0L

    override fun plan(task: String, obs: Observation): ActionPlan =
        ActionPlan(++counter, obs.obsId, emptyList(), say = reason,
            done = true, failed = true)
}
