package inc.`fun`.joyride.skydive

/**
 * Live planner progress, split by PHASE (fix3).
 *
 * fix2 made Thinking a moving state (elapsed + tokens), but the field
 * screenshot of Dec 18, 2026 — "Thinking · 15s · 0 tokens" — proved the
 * remaining blindness: with zero tokens generated, the elapsed time is
 * being burned BEFORE generation, in model load or prompt prefill, and
 * a single "Thinking" label cannot say which. This tracker therefore
 * models the three phases a plan call passes through —
 *
 *   LOADING  (weights coming off disk; fraction when the engine reports it)
 *   PREFILL  ("Reading screen": prompt tokens processed / total, fed by
 *             llama.cpp's prompt-progress events, which batch)
 *   DECODE   ("Writing plan": tokens generated so far)
 *
 * — each with its own clock, so a stall is attributable to a phase at a
 * glance on the status screen and the overlay pill. It also records the
 * last generation's full timing breakdown (prompt tokens, cached
 * tokens, prefill ms, time to first token, decode tok/s, finish
 * reason) for the session log and summary.
 *
 * Epochs guard against orphans: every phase run is stamped with an
 * epoch, and [invalidate] (called when a session is stopped) bumps it,
 * so a generation orphaned by a stop can no longer write progress into
 * a later session's UI. Pure Kotlin (monotonic clock is injectable)
 * so the state machine runs under the JVM unit tests.
 */
object PlannerProgress {
    enum class Phase { NONE, LOADING, PREFILL, DECODE }

    /** The last completed generation's timing breakdown. */
    data class GenStats(
        /** Prompt tokens actually processed this step (`prompt_n`). */
        val promptTokens: Int,
        /** Prompt tokens reused from the engine's prompt cache (`cache_n`). */
        val cachedTokens: Int,
        /** Time spent processing the prompt, ms. */
        val prefillMs: Long,
        /** Time from generation start to the first generated token, ms. */
        val ttftMs: Long,
        /** Tokens generated. */
        val decodeTokens: Int,
        /** Decode speed, tokens per second (0 when the engine reported none). */
        val decodeTps: Double,
        /** "grammar_close" | "eos" | "max_tokens" | "error". */
        val finishReason: String,
    ) {
        val promptTotalTokens get() = promptTokens + cachedTokens

        /** fix4: effective prefill rate of this generation, tok/s. */
        val promptTps: Double
            get() = if (prefillMs > 0) promptTokens * 1000.0 / prefillMs else 0.0
    }

    /** Injectable monotonic clock (ms); tests drive a fake one. */
    internal var nowMs: () -> Long = { System.nanoTime() / 1_000_000 }

    /** fix4: publish a prefill update at least this many tokens apart… */
    private const val PUBLISH_MIN_TOKENS = 16
    /** …or this many ms apart, whichever comes first. */
    private const val PUBLISH_MIN_MS = 200L
    /** fix4: a prefill count unmoved for this long is labeled stalled. */
    private const val STALL_LABEL_MS = 5_000L

    @Volatile private var epoch = 0

    @Volatile var phase: Phase = Phase.NONE
        private set

    @Volatile private var phaseStartMs = 0L
    @Volatile private var generationStartMs = 0L

    /** Load fraction 0..1 while LOADING, or -1 when the engine gives none. */
    @Volatile var loadFraction: Float = -1f
        private set

    @Volatile var promptProcessed: Int = 0
        private set

    @Volatile var promptTotal: Int = 0
        private set

    @Volatile var promptCached: Int = 0
        private set

    // fix4: progress-event coalescing + stall honesty. The engine's
    // prompt-progress events can arrive per token; publishing every
    // one into shared state (and the UI surfaces polling it) is work
    // the prefill path should not pay per token, so events are held
    // in these latest-value fields and published at most every
    // [PUBLISH_MIN_TOKENS] tokens or [PUBLISH_MIN_MS] ms. Separately,
    // [lastAdvanceMs] records when the published count last MOVED:
    // the Dec 18, 2026 field run froze at 603/1591 for 46+ s, and a
    // frozen number reads as a hang — the label now says "stalled Ns"
    // and names the engine batch the count is waiting on instead.
    @Volatile private var latestProcessed = 0
    @Volatile private var latestTotal = 0
    @Volatile private var latestCached = 0
    @Volatile private var lastPublishMs = 0L
    @Volatile private var lastAdvanceMs = 0L
    /** The engine's prompt micro-batch (tokens), for the batch label. */
    @Volatile private var batchTokens = 0

    /** Tokens generated so far by the in-flight generation. */
    @Volatile var tokens: Int = 0
        private set

    @Volatile var lastStats: GenStats? = null
        private set

    /** "grammar_close" | "eos" | "max_tokens" | "error" | "" (none yet). */
    @Volatile var lastFinishReason: String = ""
        private set

    @Volatile var lastTokens: Int = 0
        private set

    @Volatile var lastLoadMs: Long = -1
        private set

    val generating: Boolean get() = phase == Phase.PREFILL || phase == Phase.DECODE

    /** The current epoch; a new one starts with every phase run. */
    fun currentEpoch(): Int = epoch

    private fun nextEpoch(): Int {
        epoch += 1
        return epoch
    }

    // --- Loading ------------------------------------------------------------

    /** Begin the LOADING phase; returns the epoch to report against. */
    fun beginLoad(): Int {
        val e = nextEpoch()
        phase = Phase.LOADING
        phaseStartMs = nowMs()
        loadFraction = -1f
        return e
    }

    fun onLoadProgress(e: Int, fraction: Float) {
        if (e != epoch || phase != Phase.LOADING) return
        loadFraction = fraction.coerceIn(0f, 1f)
    }

    /** The load finished (or was already resident); LOADING ends. */
    fun loadDone(e: Int) {
        if (e != epoch || phase != Phase.LOADING) return
        lastLoadMs = nowMs() - phaseStartMs
        phase = Phase.NONE
        loadFraction = -1f
    }

    fun loadFailed(e: Int) {
        if (e == epoch && phase == Phase.LOADING) phase = Phase.NONE
    }

    // --- Generation -----------------------------------------------------------

    /**
     * Begin a generation: PREFILL until the first token lands.
     * [ubatchTokens] is the engine's prompt micro-batch size, used
     * only to label which batch the prefill is inside (fix4).
     */
    fun beginGeneration(ubatchTokens: Int = 0): Int {
        val e = nextEpoch()
        phase = Phase.PREFILL
        generationStartMs = nowMs()
        phaseStartMs = generationStartMs
        promptProcessed = 0
        promptTotal = 0
        promptCached = 0
        latestProcessed = 0
        latestTotal = 0
        latestCached = 0
        batchTokens = ubatchTokens
        lastPublishMs = generationStartMs
        lastAdvanceMs = generationStartMs
        tokens = 0
        return e
    }

    /**
     * llama.cpp prompt-progress: the prompt is evaluated in batches.
     * fix4: events are COALESCED — the newest values are always kept,
     * but the published counters move at most every
     * [PUBLISH_MIN_TOKENS] new tokens or [PUBLISH_MIN_MS] ms (the
     * final event, and the first one, always publish). The published
     * count is what the label and the timeout message read.
     */
    fun onPromptProgress(e: Int, processed: Int, total: Int, cached: Int) {
        if (e != epoch || phase != Phase.PREFILL) return
        latestProcessed = processed
        if (total > 0) latestTotal = total
        latestCached = cached
        val now = nowMs()
        val due = processed - promptProcessed >= PUBLISH_MIN_TOKENS ||
            now - lastPublishMs >= PUBLISH_MIN_MS ||
            (promptProcessed == 0 && processed > 0) ||
            (latestTotal > 0 && processed >= latestTotal)
        if (!due) return
        if (processed > promptProcessed) lastAdvanceMs = now
        promptProcessed = processed
        if (latestTotal > 0) promptTotal = latestTotal
        promptCached = cached
        lastPublishMs = now
    }

    /** Milliseconds since the published prefill count last advanced. */
    fun prefillStallMs(): Long =
        if (phase == Phase.PREFILL && promptProcessed > 0) nowMs() - lastAdvanceMs else 0

    /** One generated token; the first one ends PREFILL and starts DECODE. */
    fun onToken(e: Int) {
        if (e != epoch) return
        if (phase == Phase.PREFILL) {
            phase = Phase.DECODE
            phaseStartMs = nowMs()
        }
        if (phase == Phase.DECODE) tokens++
    }

    fun endGeneration(e: Int, stats: GenStats) {
        if (e == epoch) {
            phase = Phase.NONE
            lastStats = stats
        }
        lastFinishReason = stats.finishReason
        lastTokens = stats.decodeTokens
    }

    fun endWithError(e: Int) {
        if (e == epoch) phase = Phase.NONE
        lastFinishReason = "error"
        lastTokens = tokens
    }

    /**
     * Orphan guard: a stopped session invalidates its epoch, so a
     * generation still finishing in the background can no longer move
     * this state — its events arrive with a stale epoch and are dropped.
     */
    fun invalidate() {
        nextEpoch()
        phase = Phase.NONE
        loadFraction = -1f
    }

    // --- Presentation ---------------------------------------------------------

    fun phaseElapsedMs(): Long =
        if (phase == Phase.NONE) 0 else nowMs() - phaseStartMs

    /** Time from generation start to now (or to the first token once decoding). */
    fun generationElapsedMs(): Long =
        if (generationStartMs == 0L) 0 else nowMs() - generationStartMs

    /**
     * The one-line phase label for the status screen and the overlay
     * pill, with the phase's own elapsed seconds:
     * "Loading model · 62% · 4s", "Reading screen · 412/1180 tokens · 6s",
     * "Writing plan · 23 tokens · 2s". Empty when no phase is active.
     */
    fun label(): String {
        val secs = phaseElapsedMs() / 1000
        return when (phase) {
            Phase.NONE -> ""
            Phase.LOADING -> buildString {
                append("Loading model")
                if (loadFraction >= 0f) append(" · ${(loadFraction * 100).toInt()}%")
                append(" · ${secs}s")
            }
            Phase.PREFILL -> buildString {
                append("Reading screen")
                if (promptTotal > 0) append(" · $promptProcessed/$promptTotal tokens")
                // fix4: the batch structure, when the engine's
                // micro-batch is known — progress inside one batch is
                // invisible by construction (the engine reports at
                // batch boundaries), so the label names the batch
                // instead of letting a frozen count read as a hang.
                if (batchTokens > 0 && promptTotal > 0) {
                    val batches = (promptTotal + batchTokens - 1) / batchTokens
                    val current = minOf(batches, promptProcessed / batchTokens + 1)
                    append(" · batch $current of $batches")
                }
                append(" · ${secs}s")
                // fix4: a count that has not moved in a while says
                // so, with the wait's own duration.
                val stallMs = prefillStallMs()
                if (stallMs >= STALL_LABEL_MS) append(" · stalled ${stallMs / 1000}s")
            }
            Phase.DECODE -> "Writing plan · $tokens tokens · ${secs}s"
        }
    }

    /**
     * The per-phase-aware timeout message (fix3): the same 60 s bound,
     * but the failure string names the phase that ate it and how far
     * it got, so a stall report is diagnosable from the screenshot.
     */
    fun timeoutMessage(timeoutMs: Long, plannerLabel: String): String {
        val secs = timeoutMs / 1000
        return when (phase) {
            Phase.LOADING ->
                "Loading model timed out after ${secs}s — $plannerLabel was still loading"
            Phase.PREFILL ->
                "Prefill timed out after ${secs}s — $promptProcessed of " +
                    (if (promptTotal > 0) "$promptTotal" else "an unknown number of") +
                    " prompt tokens processed"
            Phase.DECODE ->
                "Writing plan timed out after ${secs}s — $tokens tokens generated"
            Phase.NONE ->
                "Planning timed out after ${secs}s — $plannerLabel produced no plan"
        }
    }
}
