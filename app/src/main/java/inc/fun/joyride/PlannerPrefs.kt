package inc.`fun`.joyride

import android.content.Context
import inc.`fun`.joyride.skydive.ModelCatalog

/**
 * fix2 (Root Cause A): the planner choice has ONE home. The Local task
 * screen's picker writes it here the moment it changes; every session
 * entry point (typed start, voice, the assistant panel) reads it from
 * here — captured at start time, never re-read across an async gap —
 * and [inc.`fun`.joyride.skydive.PlannerResolution] turns it into the
 * planner the session actually runs. The picker and the session can
 * no longer silently disagree.
 */
object PlannerPrefs {
    private const val FILE = "planner_choice"
    private const val KEY_KIND = "kind"
    private const val KEY_MODEL = "model"

    data class Choice(val kind: String, val modelId: String?)

    fun save(context: Context, kind: String, modelId: String?) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_KIND, kind)
            .putString(KEY_MODEL, modelId)
            .apply()
    }

    /** The saved choice; defaults to the stub, the picker's own default. */
    fun load(context: Context): Choice {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return Choice(
            kind = prefs.getString(KEY_KIND, "stub") ?: "stub",
            modelId = prefs.getString(KEY_MODEL, null),
        )
    }

    /** Spinner position for a saved choice (0 = stub, 1.. = catalog). */
    fun spinnerIndex(choice: Choice): Int {
        if (choice.kind != "llama") return 0
        val index = ModelCatalog.ALL.indexOfFirst { it.id == choice.modelId }
        return if (index >= 0) index + 1 else 0
    }

    // fix4: GPU acceleration opt-in (the llama-bro OpenCL backend).
    // Default OFF — CPU is the proven path; turning it on routes the
    // planner's model load through DevicePolicy.Auto (accelerator,
    // then CPU), and any backend failure falls back to CPU inside
    // the engine, with the attempts recorded in the load log.
    private const val KEY_GPU = "gpu"

    fun loadGpu(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_GPU, false)

    fun saveGpu(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_GPU, enabled)
            .apply()
    }
}
