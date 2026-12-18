package inc.`fun`.joyride.skydive

import kotlinx.coroutines.delay

/**
 * fix4 (Defect 1): wait for a target package to become the foreground
 * window — the open_app verification.
 *
 * The field failure (Dec 18, 2026, 12:09 PM): "open Messages" fired
 * its launch intent successfully (dispatch ok, 2,939 ms — a cold
 * start), but the plan's generic WINDOW_CHANGE verify polled the tree
 * once at ~135 ms, saw the launcher still foreground, and declared
 * the step failed. The command layer then reported a SUCCEEDED open
 * as failed and escalated a finished task to the planner. A cold
 * launch takes seconds to put its window in front; verification has
 * to wait for the thing it actually means: the target package,
 * foreground.
 *
 * The wait is a poll over the foreground-package provider (the
 * session feeds it from fresh captures; accessibility window events
 * drive those captures' contents), bounded by [budgetMs]. Success is
 * exactly "foreground == target". Pure apart from the injected clock
 * and delayer, so the slow-settling case runs under the JVM tests
 * with a fake clock: a window that lands at ~3 s passes here and
 * failed the old one-shot check.
 */
object ForegroundWait {
    /** Realistic cold-launch budget: ~5 s for the target to front. */
    const val DEFAULT_BUDGET_MS = 5_000L
    const val DEFAULT_POLL_MS = 100L

    /**
     * Poll [foreground] until it reports [target] or the budget runs
     * out. Returns true only when the target was actually seen in
     * front — never on a proxy signal like "the tree changed".
     */
    suspend fun await(
        foreground: () -> String?,
        target: String,
        budgetMs: Long = DEFAULT_BUDGET_MS,
        pollMs: Long = DEFAULT_POLL_MS,
        nowMs: () -> Long,
        delayMs: suspend (Long) -> Unit = { delay(it) },
    ): Boolean {
        val deadline = nowMs() + budgetMs
        while (true) {
            if (foreground() == target) return true
            val remaining = deadline - nowMs()
            if (remaining <= 0) return false
            delayMs(minOf(pollMs, remaining))
        }
    }
}
