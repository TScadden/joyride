package inc.`fun`.joyride.skydive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout

/**
 * fix4: run one blocking planner call under a timeout that actually
 * fires on time.
 *
 * The fix2/fix3 shape — `withTimeoutOrNull { withContext(Default) {
 * plan() } }` — could not do that: withContext waits for its block,
 * and a blocking native generation never notices its coroutine was
 * cancelled, so the "60 s timeout" only took effect when the
 * generation happened to return on its own. In the Dec 18, 2026
 * field run the prefill counter sailed past 60 s to 112 s while the
 * step was supposedly bounded, and the timeout message was computed
 * only after the orphan finally surfaced.
 *
 * Here the blocking call runs in an async child and the caller awaits
 * it: await() IS cancellation-responsive, so the timeout lands on
 * schedule. The child is deliberately NOT cancelled on timeout — a
 * native generation cannot be interrupted anyway; the caller
 * abandons it (CancellablePlanner.abandon + PlannerProgress epoch
 * invalidation) and its late result is dropped unread. A stop of the
 * calling session still propagates: await() throws the caller's
 * CancellationException, which is not caught here.
 */
object PlanCall {
    /**
     * The plan, or null when [timeoutMs] elapsed first. Throws
     * CancellationException when the CALLER is cancelled (a stop) —
     * that path is the session's, not the timeout's.
     */
    suspend fun <T> run(scope: CoroutineScope, timeoutMs: Long, block: () -> T): T? {
        val deferred = scope.async(Dispatchers.Default) { block() }
        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            null
        }
    }
}
