package inc.`fun`.joyride.skydive

/**
 * The session's stop/terminal state (fix3) — the one real cancel path.
 *
 * Field failure this fixes (Dec 18, 2026): pressing Stop tore down the
 * overlay UI while the session kept running underneath. The old
 * session had a bare `stopped` flag plus coroutine cancellation, and
 * cancellation delivered into a suspension (the common case: mid-
 * generation) killed the loop WITHOUT writing any terminal state —
 * LocalStatus kept reporting running=true forever, the status screen
 * kept showing "Thinking" with its Stop button up, and the voice
 * service waited minutes for a finish that never published. The
 * session LOOKED alive because, as far as every visible surface knew,
 * it was.
 *
 * This class is the single source of truth the loop, the stop entry
 * points, and the UI all read:
 * - [stop] records the user's stop and flips [isActive] immediately,
 *   so the loop's checkpoints (between generation and dispatch, and
 *   before every action) refuse any further work.
 * - [terminate] is first-wins: whichever path ends the session first
 *   (completion, failure, stop) sets the terminal kind and message,
 *   and every later call is a no-op — a finish can never be
 *   overwritten by a stop racing behind it, nor the reverse.
 *
 * Pure Kotlin so the stop semantics run under the JVM unit tests.
 */
class SessionControl {
    enum class Kind { RUNNING, DONE, FAILED, STOPPED }

    private val lock = Object()

    @Volatile var stopped: Boolean = false
        private set

    @Volatile var kind: Kind = Kind.RUNNING
        private set

    @Volatile var message: String = ""
        private set

    /** True while the session may still plan and dispatch. */
    val isActive: Boolean get() = !stopped && kind == Kind.RUNNING

    val isTerminal: Boolean get() = kind != Kind.RUNNING

    /** Record a user stop. Idempotent; does not itself terminate. */
    fun stop() {
        stopped = true
    }

    /**
     * Set the terminal state if none is set yet. Returns true when
     * this call won — the winner owns writing the visible terminal
     * state (status screen, summary log, end pill).
     */
    fun terminate(kind: Kind, message: String): Boolean {
        require(kind != Kind.RUNNING) { "terminate() needs a terminal kind" }
        synchronized(lock) {
            if (this.kind != Kind.RUNNING) return false
            // A recorded stop outranks any other ending that arrives
            // after it: however the loop unwinds (a failure racing
            // the stop, the finally-guard's fallback), a session the
            // user stopped reports STOPPED — the emergency brake's
            // outcome is never relabeled.
            val effective = if (stopped && kind != Kind.STOPPED) Kind.STOPPED else kind
            this.kind = effective
            this.message = message
            if (effective == Kind.STOPPED) stopped = true
            return true
        }
    }

    /** Stop and terminate as STOPPED in one step; see [terminate]. */
    fun terminateStopped(message: String): Boolean {
        stop()
        return terminate(Kind.STOPPED, message)
    }
}

/** A planner that can be told to abandon an in-flight generation. */
interface CancellablePlanner {
    /**
     * Drop whatever generation is in flight: its result, if the native
     * call cannot be interrupted and completes anyway, is discarded by
     * the planner itself and by the session's post-plan checkpoint.
     */
    fun abandon()
}

/** A planner whose model should load at session start, not first use. */
interface SessionWarmup {
    /** Load and hold the model; called off the main thread. */
    fun preload()
}
