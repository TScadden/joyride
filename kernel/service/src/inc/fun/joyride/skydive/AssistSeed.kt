package inc.`fun`.joyride.skydive

import android.os.SystemClock

/**
 * Phase 5 assist ingestion hand-off. When the user invokes Rusty as
 * the default assistant, the VoiceInteractionSession receives the
 * current screen as an AssistStructure (plus a screenshot callback) —
 * no MediaProjection consent on that path. The session converts the
 * structure into the protocol's [Observation] and parks it here; the
 * next local session started from the assistant surface takes it as
 * its first observation (re-stamped with the live window generation,
 * so the staleness discipline still applies: the first verify diff
 * catches any drift). Ten seconds of freshness, single use.
 */
object AssistSeed {
    private const val FRESH_MS = 10_000L

    @Volatile private var stored: Observation? = null
    @Volatile private var storedAtMs = 0L
    @Volatile private var screenshotNote: String = ""

    fun store(observation: Observation, screenshot: String) {
        stored = observation
        storedAtMs = SystemClock.elapsedRealtime()
        screenshotNote = screenshot
    }

    /** The parked seed without consuming it (assistant UI display). */
    fun peek(): Observation? {
        val obs = stored ?: return null
        if (SystemClock.elapsedRealtime() - storedAtMs > FRESH_MS) return null
        return obs
    }

    fun screenshotNote(): String = screenshotNote

    /** Consume the seed if it is still fresh. */
    fun take(): Observation? {
        val obs = peek() ?: return null
        stored = null
        return obs
    }
}
