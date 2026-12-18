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
 */
object LocalStatus {
    data class Snapshot(
        val stage: String,
        val detail: String,
        val steps: Int,
        val actions: Int,
        val running: Boolean,
        val log: List<String>,
    )

    private const val MAX_LOG = 120

    @Volatile private var stage = "Idle"
    @Volatile private var detail = ""
    @Volatile private var steps = 0
    @Volatile private var actions = 0
    @Volatile private var running = false
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun snapshot(): Snapshot = synchronized(lines) {
        Snapshot(stage, detail, steps, actions, running, lines.toList())
    }

    fun reset() {
        synchronized(lines) { lines.clear() }
        stage = "Starting"
        detail = ""
        steps = 0
        actions = 0
        running = true
        notifyChanged()
    }

    fun update(
        stage: String? = null,
        detail: String? = null,
        steps: Int? = null,
        actions: Int? = null,
        running: Boolean? = null,
    ) {
        if (stage != null) this.stage = stage
        if (detail != null) this.detail = detail
        if (steps != null) this.steps = steps
        if (actions != null) this.actions = actions
        if (running != null) this.running = running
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
