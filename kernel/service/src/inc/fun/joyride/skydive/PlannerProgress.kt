package inc.`fun`.joyride.skydive

/**
 * fix2: live generation progress, published by planners while they
 * generate so the session can show a Thinking state that MOVES —
 * elapsed time and tokens so far — instead of a static label that is
 * indistinguishable from a hang (field report Dec 18, 2026).
 *
 * Also carries the last generation's finish reason and token count:
 * a runaway generation (never closing the plan JSON, burning to the
 * token cap every step) must be diagnosable from the session log.
 */
object PlannerProgress {
    @Volatile var tokens: Int = 0
        private set

    @Volatile var generating: Boolean = false
        private set

    /** "grammar_close" | "eos" | "max_tokens" | "error" | "" (none yet). */
    @Volatile var lastFinishReason: String = ""
        private set

    @Volatile var lastTokens: Int = 0
        private set

    fun begin() {
        tokens = 0
        generating = true
    }

    fun onToken() {
        tokens++
    }

    fun end(finishReason: String) {
        generating = false
        lastFinishReason = finishReason
        lastTokens = tokens
    }
}
