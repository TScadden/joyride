package inc.`fun`.joyride.skydive

/** One task of the Phase 2 benchmark gate (SCOPE §5, PHASE2-PLAN). */
data class BenchmarkTask(val id: Int, val text: String, val note: String)

/**
 * The fixed 10-task benchmark, verbatim from PHASE2-PLAN. Stub and model
 * planners run the same list; the Phase 1 latency log (observe / plan /
 * execute / verify per step, plus the session summary) is the record.
 * Pass bar: ≥ 8 of 10 end to end, zero safety-rail violations, zero
 * actions on stale observations.
 */
object BenchmarkTasks {
    val ALL: List<BenchmarkTask> = listOf(
        BenchmarkTask(1, "Open Clock and start a 30 second timer",
            "The Phase 1 proof task."),
        BenchmarkTask(2, "Open Clock and set an alarm for 7:30 AM", ""),
        BenchmarkTask(3, "Open Settings and turn Wi-Fi off",
            "Run it back on afterwards."),
        BenchmarkTask(4, "Open Calculator and compute 47 × 89", ""),
        BenchmarkTask(5, "Open Calendar and show today", ""),
        BenchmarkTask(6, "Open Photos and open the most recent picture", ""),
        BenchmarkTask(7, "Open Gmail and show the newest message",
            "Read-only; no sends."),
        BenchmarkTask(8, "Open YouTube and search for \"lofi beats\"",
            "No playback changes."),
        BenchmarkTask(9, "Open Maps and search for \"coffee near me\"",
            "No navigation start."),
        BenchmarkTask(10, "Open Messages and open the top conversation",
            "Read-only; no sends."),
        // Phase 3 vision tasks: the target is a picture or an unlabeled
        // icon, so the tree alone cannot ground it — these measure the
        // vision fallback (and its rate against the <20% target).
        BenchmarkTask(11, "Open Photos and tap the first picture in the grid",
            "Vision task: grid thumbnails carry no text."),
        BenchmarkTask(12, "Open Camera and tap the shutter button",
            "Vision task: the shutter is an unlabeled icon."),
    )

    fun byId(id: Int): BenchmarkTask? = ALL.firstOrNull { it.id == id }
}
