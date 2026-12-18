package inc.`fun`.joyride.skydive

import android.util.Log
import com.suhel.llamabro.Model
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One llama.cpp model resident at a time (Phase 3). llama-bro's own
 * rule is that two models never share memory — loading waits for a
 * close — and a Pixel 9a cannot hold the 3B planner and the 4B vision
 * model together anyway. This slot is the single doorway: acquiring a
 * model under a new key closes the previously held one first. Sessions
 * are serial, so contention is theoretical; the lock exists so a stray
 * second caller queues instead of corrupting state. A switch costs a
 * reload (seconds), which is why vision stays a fallback, not the loop.
 */
internal object LlamaModelSlot {
    private val lock = ReentrantLock()
    private var held: Model? = null
    private var heldKey: String? = null

    fun acquire(key: String, loader: () -> Model): Model = lock.withLock {
        val current = held
        if (current != null && heldKey == key) return current
        if (current != null) {
            Log.i("Joyride", "llama slot: closing $heldKey for $key")
            runCatching { current.close() }
            held = null
            heldKey = null
        }
        val loaded = loader()
        held = loaded
        heldKey = key
        loaded
    }

    /** The currently held model if it matches [key], without loading. */
    fun peek(key: String): Model? = lock.withLock {
        if (held != null && heldKey == key) held else null
    }
}
