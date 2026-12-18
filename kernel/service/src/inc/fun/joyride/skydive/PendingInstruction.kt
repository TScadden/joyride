package inc.`fun`.joyride.skydive

/**
 * fix4 (Defect 3b): ONE instruction may wait behind a running
 * session.
 *
 * The field failure (Dec 18, 2026): a second instruction — "click
 * the first one" — arrived while a session was stuck in a long
 * planner step, and every entrance dropped it silently: the typed
 * screen toasted "already running" and discarded the text, the
 * session service's busy guard returned without a word, the voice
 * loop said "already running" and forgot the request. An instruction
 * the user gave must never just vanish.
 *
 * The contract now: whoever receives an instruction while a session
 * is running OFFERS it here and acknowledges the user out loud
 * (TTS on the voice path, toast + status on the typed path) —
 * "Still working on it" — whether it queued or not. One slot only:
 * a second waiting instruction is refused (and its refusal is also
 * acknowledged, never silent). When the running session ends or is
 * stopped, the session service takes the queued instruction and
 * runs it as the next session.
 *
 * The planner choice rides along, captured at offer time (fix2's
 * discipline: the session runs the choice that was in force when
 * the user spoke, never a later re-read).
 */
object PendingInstruction {
    data class Queued(
        val task: String,
        val plannerKind: String,
        val modelId: String?,
        val gpu: Boolean = false,
    )

    @Volatile private var slot: Queued? = null

    /** True when queued; false when the slot was taken or the task blank. */
    @Synchronized
    fun offer(task: String, plannerKind: String, modelId: String?, gpu: Boolean = false): Boolean {
        if (slot != null || task.isBlank()) return false
        slot = Queued(task, plannerKind, modelId, gpu)
        return true
    }

    /** Remove and return the queued instruction, if any. */
    @Synchronized
    fun take(): Queued? {
        val queued = slot
        slot = null
        return queued
    }

    @Synchronized
    fun peek(): Queued? = slot

    @Synchronized
    fun clear() {
        slot = null
    }
}
