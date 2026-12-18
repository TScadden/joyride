package inc.`fun`.joyride.skydive

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Live, user-visible state of the local loop (fix1).
 *
 * Before this, everything the session knew about itself went to logcat —
 * on the phone there was no way to tell thinking from stuck. [LocalSession]
 * now publishes its stage, a plain-words detail line, step/action counts
 * and its own log lines here; the session overlay shows the stage while a
 * session runs, and the Local task screen renders the whole snapshot
 * (it survives the session, so the last run's story is still there when
 * the screen is reopened).
 *
 * fix3: the in-flight planner phase ("Loading model · 62% · 4s",
 * "Reading screen · 412/1180 tokens · 6s", "Writing plan · 23 tokens ·
 * 2s") rides here as [Snapshot.phaseText], refreshed by the session's
 * phase ticker — one label per phase, each with its own clock, so a
 * stall is attributable at a glance. And the terminal state is part of
 * the contract: a session that ends — by finishing, failing, or being
 * STOPPED — always lands here with running=false and its outcome, so
 * no surface can keep calling a dead session alive.
 */
object LocalStatus {
    data class Snapshot(
        val stage: String,
        val detail: String,
        val steps: Int,
        val actions: Int,
        val running: Boolean,
        val log: List<String>,
        /** Live timing so a wait is visible, never dead air. */
        val lastPlanMs: Long = -1,
        val planMedianMs: Long = -1,
        val stepMedianMs: Long = -1,
        /** fix3: the in-flight planner phase label, or "" when idle. */
        val phaseText: String = "",
    )

    private const val MAX_LOG = 120

    @Volatile private var stage = "Idle"
    @Volatile private var detail = ""
    @Volatile private var steps = 0
    @Volatile private var actions = 0
    @Volatile private var running = false
    @Volatile private var lastPlanMs = -1L
    @Volatile private var planMedianMs = -1L
    @Volatile private var stepMedianMs = -1L
    @Volatile private var phaseText = ""
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun snapshot(): Snapshot = synchronized(lines) {
        Snapshot(stage, detail, steps, actions, running, lines.toList(),
            lastPlanMs, planMedianMs, stepMedianMs, phaseText)
    }

    fun reset() {
        synchronized(lines) { lines.clear() }
        stage = "Starting"
        detail = ""
        steps = 0
        actions = 0
        running = true
        lastPlanMs = -1
        planMedianMs = -1
        stepMedianMs = -1
        phaseText = ""
        notifyChanged()
    }

    fun update(
        stage: String? = null,
        detail: String? = null,
        steps: Int? = null,
        actions: Int? = null,
        running: Boolean? = null,
        lastPlanMs: Long? = null,
        planMedianMs: Long? = null,
        stepMedianMs: Long? = null,
        phaseText: String? = null,
    ) {
        if (stage != null) this.stage = stage
        if (detail != null) this.detail = detail
        if (steps != null) this.steps = steps
        if (actions != null) this.actions = actions
        if (running != null) this.running = running
        if (lastPlanMs != null) this.lastPlanMs = lastPlanMs
        if (planMedianMs != null) this.planMedianMs = planMedianMs
        if (stepMedianMs != null) this.stepMedianMs = stepMedianMs
        if (phaseText != null) this.phaseText = phaseText
        notifyChanged()
    }

    fun log(line: String) {
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LOG) lines.removeFirst()
        }
        notifyChanged()
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    private fun notifyChanged() {
        for (listener in listeners) runCatching { listener() }
    }
}
