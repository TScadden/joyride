package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.ActionPlan
import inc.`fun`.joyride.skydive.CancellablePlanner
import inc.`fun`.joyride.skydive.LocalPlanner
import inc.`fun`.joyride.skydive.Observation
import inc.`fun`.joyride.skydive.PlanAction
import inc.`fun`.joyride.skydive.PlannerProgress
import inc.`fun`.joyride.skydive.SessionControl
import inc.`fun`.joyride.skydive.ThreadPolicy
import inc.`fun`.joyride.skydive.TreeNodeData
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * fix3 regression tests.
 *
 * 1. The planner phase machine (field evidence Dec 18, 2026, 11:24 AM:
 *    "Thinking · 15s · 0 tokens" — load and prefill hid under one
 *    label): phases split into LOADING / PREFILL / DECODE, each with
 *    its own clock, live counts, and a phase-shaped timeout message.
 * 2. The verify watchdog (same morning: "Verifying … 310 MB of
 *    310 MB" frozen for 4+ minutes): streaming SHA-256 reports
 *    bytes-hashed progress and a stalled stream fails loudly.
 * 3. Extraction progress (the freeze's true root cause): the tar
 *    pass must report progress CONTINUOUSLY, including while it
 *    decompresses entries it will skip.
 * 4. The emergency brake (11:29 AM: "Clicking stop doesn't stop the
 *    session"): a stopped session never dispatches another action,
 *    including from a plan generated before the stop landed.
 * 5. Thread policy and the compact node JSON (the prefill diet).
 */
class Fix3Test {

    // ---------- PlannerProgress phase machine ----------

    private var fakeNow = 0L

    @Before fun installFakeClock() {
        fakeNow = 0L
        PlannerProgress.nowMs = { fakeNow }
        PlannerProgress.invalidate()
    }

    @After fun restoreClock() {
        PlannerProgress.invalidate()
        PlannerProgress.nowMs = { System.nanoTime() / 1_000_000 }
    }

    @Test fun phasesSplitWithOwnClocksAndCounts() {
        // LOADING: its own label, percent, and clock.
        val load = PlannerProgress.beginLoad()
        PlannerProgress.onLoadProgress(load, 0.62f)
        fakeNow = 4_000
        var label = PlannerProgress.label()
        assertTrue(label, label.contains("Loading model"))
        assertTrue(label, label.contains("62%"))
        assertTrue(label, label.contains("4s"))
        PlannerProgress.loadDone(load)
        assertEquals("", PlannerProgress.label())

        // PREFILL: starts at 5 s wall time but its clock starts at 0.
        fakeNow = 5_000
        val gen = PlannerProgress.beginGeneration()
        assertTrue(PlannerProgress.label().contains("Reading screen"))
        PlannerProgress.onPromptProgress(gen, 412, 1180, 0)
        fakeNow = 11_000
        label = PlannerProgress.label()
        assertTrue(label, label.contains("412/1180"))
        assertTrue(label, label.contains("6s"))

        // DECODE: token count, clock from the first token.
        repeat(23) { PlannerProgress.onToken(gen) }
        fakeNow = 13_500
        label = PlannerProgress.label()
        assertTrue(label, label.contains("Writing plan"))
        assertTrue(label, label.contains("23 tokens"))
        assertTrue(label, label.contains("2s"))

        val stats = PlannerProgress.GenStats(
            promptTokens = 1180, cachedTokens = 0, prefillMs = 6_000,
            ttftMs = 6_100, decodeTokens = 23, decodeTps = 9.2,
            finishReason = "grammar_close",
        )
        PlannerProgress.endGeneration(gen, stats)
        assertEquals("", PlannerProgress.label())
        assertEquals(stats, PlannerProgress.lastStats)
        assertEquals(1180, PlannerProgress.lastStats!!.promptTotalTokens)
        assertFalse(PlannerProgress.generating)
    }

    @Test fun timeoutMessageNamesThePhaseThatAteTheBudget() {
        val planner = "Qwen2.5 1.5B (on-device)"
        // No phase at all: the fix2 shape.
        assertEquals(
            "Planning timed out after 60s — $planner produced no plan",
            PlannerProgress.timeoutMessage(60_000, planner),
        )
        // Stuck loading.
        val load = PlannerProgress.beginLoad()
        assertEquals(
            "Loading model timed out after 60s — $planner was still loading",
            PlannerProgress.timeoutMessage(60_000, planner),
        )
        PlannerProgress.loadFailed(load)
        // Stuck in prefill, total known: the field-report shape.
        val gen = PlannerProgress.beginGeneration()
        PlannerProgress.onPromptProgress(gen, 412, 1180, 0)
        assertEquals(
            "Prefill timed out after 60s — 412 of 1180 prompt tokens processed",
            PlannerProgress.timeoutMessage(60_000, planner),
        )
        // Stuck decoding.
        PlannerProgress.onToken(gen)
        PlannerProgress.onToken(gen)
        assertEquals(
            "Writing plan timed out after 60s — 2 tokens generated",
            PlannerProgress.timeoutMessage(60_000, planner),
        )
        PlannerProgress.endWithError(gen)
        // Stuck in prefill, total unknown (fresh generation).
        val gen2 = PlannerProgress.beginGeneration()
        PlannerProgress.onPromptProgress(gen2, 500, 0, 0)
        assertEquals(
            "Prefill timed out after 60s — 500 of an unknown number of " +
                "prompt tokens processed",
            PlannerProgress.timeoutMessage(60_000, planner),
        )
        PlannerProgress.endWithError(gen2)
    }

    @Test fun staleEpochEventsAreIgnoredAfterInvalidate() {
        val statsBefore = PlannerProgress.lastStats
        val gen = PlannerProgress.beginGeneration()
        PlannerProgress.onPromptProgress(gen, 100, 1000, 0)
        // The session is stopped mid-generation: the phase machine is
        // invalidated, and the orphaned generation's late events must
        // not write into the next session's progress.
        PlannerProgress.invalidate()
        PlannerProgress.onPromptProgress(gen, 900, 1000, 0)
        PlannerProgress.onToken(gen)
        PlannerProgress.endGeneration(
            gen,
            PlannerProgress.GenStats(1, 0, 1, 1, 1, 1.0, "stop"),
        )
        assertEquals("", PlannerProgress.label())
        assertEquals(0, PlannerProgress.tokens)
        assertEquals(100, PlannerProgress.promptProcessed)
        assertTrue(statsBefore === PlannerProgress.lastStats)
        // A fresh generation on the new epoch works normally.
        val gen2 = PlannerProgress.beginGeneration()
        PlannerProgress.onToken(gen2)
        assertEquals(1, PlannerProgress.tokens)
        PlannerProgress.endWithError(gen2)
    }

    // ---------- Thread policy ----------

    @Test fun bigCoreCountMatchesTensorG4Shape() {
        // Pixel 9a (Tensor G4): 1×3.11 GHz + 3×2.60 GHz + 4×1.95 GHz.
        val g4 = listOf(3_110_000L, 2_600_000L, 2_600_000L, 2_600_000L,
            1_950_000L, 1_950_000L, 1_950_000L, 1_950_000L)
        assertEquals(4, ThreadPolicy.bigCoreCount(g4, fallback = 4))
        // Homogeneous cores: all of them, clamped to 8.
        assertEquals(8, ThreadPolicy.bigCoreCount(List(8) { 2_000_000L }, 4))
        assertEquals(8, ThreadPolicy.bigCoreCount(List(12) { 3_000_000L }, 4))
        // Nothing readable: the caller's fallback.
        assertEquals(3, ThreadPolicy.bigCoreCount(emptyList(), fallback = 3))
        assertEquals(1, ThreadPolicy.bigCoreCount(listOf(3_000_000L), 4))
    }

    // ---------- Verify: streaming hash + watchdog ----------

    /** Deterministic byte source: byte at pos p is (p*31+7) & 0xFF. */
    private class PatternStream(private val total: Long) : InputStream() {
        var pos = 0L
        @Volatile var closed = false
        override fun read(): Int {
            if (pos >= total) return -1
            return ((pos++ * 31 + 7) and 0xFF).toInt()
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= total) return -1
            val n = minOf(len.toLong(), total - pos).toInt()
            for (i in 0 until n) b[off + i] = ((pos + i) * 31 + 7).toByte()
            pos += n
            return n
        }
        override fun close() { closed = true }
    }

    @Test fun verifyHashesLargeStreamWithProgress() {
        val total = 128L * 1024 * 1024
        val progress = mutableListOf<Long>()
        val hash = DownloadEngine.sha256(
            { PatternStream(total) }, total, 20_000,
        ) { done, _ -> progress += done }
        // Independent digest over the same pattern.
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(1 shl 20)
        var p = 0L
        while (p < total) {
            val n = minOf(chunk.size.toLong(), total - p).toInt()
            for (i in 0 until n) chunk[i] = ((p + i) * 31 + 7).toByte()
            digest.update(chunk, 0, n)
            p += n
        }
        val expected = digest.digest().joinToString("") { "%02x".format(it) }
        assertEquals(expected, hash)
        // Progress fires per 1 MB hashed from the watcher thread; the
        // exact count depends on hash speed, so the contract asserted
        // here is: at least one in-flight report plus the final one,
        // monotonic, ending exactly at the total. (On the phone the
        // 310 MB archive takes seconds and reports land ~300 times.)
        assertTrue("progress must be reported", progress.size >= 2)
        assertEquals(total, progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test fun verifyWatchdogTripsOnStalledStream() {
        val latch = CountDownLatch(1)
        val stream = object : InputStream() {
            @Volatile var closedFlag = false
            override fun read(): Int {
                latch.await(30, TimeUnit.SECONDS)
                return -1
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                latch.await(30, TimeUnit.SECONDS)
                return -1
            }
            override fun close() { closedFlag = true }
        }
        val start = System.nanoTime()
        try {
            DownloadEngine.sha256({ stream }, 310_000_000, 500) { _, _ -> }
            fail("a stalled verify must throw VerifyStalledException")
        } catch (e: DownloadEngine.VerifyStalledException) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue("watchdog must trip promptly, took ${elapsedMs}ms",
                elapsedMs < 10_000)
            assertTrue("the stalled stream must be closed", stream.closedFlag)
            assertTrue(e.message!!.contains("310"))
        } finally {
            latch.countDown()
        }
    }

    // ---------- Extraction progress ----------

    @Test fun extractReportsProgressWhileSkippingUnkeptEntries() {
        val dir = Files.createTempDirectory("fix3-extract").toFile()
        val archive = File(dir, "voice.tar.bz2")
        // 5 MB of incompressible data in an UNKEPT entry, first in the
        // archive: pre-fix, extraction reported nothing until a kept
        // entry finished — minutes of frozen "Verifying" on the real
        // 310 MB archive. Progress must move during this entry.
        val big = ByteArray(5 * 1024 * 1024).also { Random(42).nextBytes(it) }
        val keptText = "hello tokens"
        TarArchiveOutputStream(
            BZip2CompressorOutputStream(FileOutputStream(archive)),
        ).use { tar ->
            fun entry(name: String, bytes: ByteArray) {
                val e = TarArchiveEntry(name)
                e.size = bytes.size.toLong()
                tar.putArchiveEntry(e)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
            entry("root/big-fp32.bin", big)
            entry("root/tokens.txt", keptText.toByteArray())
        }
        val spec = VoiceSpec(
            id = "test", displayName = "Test", url = "https://example.invalid/x",
            archiveName = "x.tar.bz2", sizeBytes = archive.length(),
            sha256 = "", keepFiles = setOf("tokens.txt"),
        )
        val outDir = File(dir, "out").apply { mkdirs() }
        val progress = mutableListOf<Long>()
        var callbacksBeforeKeptFile = 0
        VoiceStore.extract(archive, outDir, spec) { done, _ ->
            progress += done
            if (!File(outDir, "tokens.txt").exists()) callbacksBeforeKeptFile++
        }
        assertEquals(keptText, File(outDir, "tokens.txt").readText())
        assertFalse(File(outDir, "big-fp32.bin").exists())
        assertTrue(
            "progress must advance during skipped entries (was $callbacksBeforeKeptFile)",
            callbacksBeforeKeptFile >= 1,
        )
        assertTrue(progress.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(
            "final progress ${progress.last()} of ${archive.length()}",
            progress.last() >= (archive.length() * 0.95).toLong(),
        )
    }

    // ---------- The emergency brake ----------

    private fun obs() = Observation(
        obsId = 1, windowGen = 1, app = "com.example", width = 1080,
        height = 2400, nodes = emptyList(), focusedNode = -1,
        truncated = false, lastResult = "none",
    )

    /**
     * Mirrors LocalSession.run()'s plan block exactly: plan under a
     * timeout on Dispatchers.Default, then the post-generation
     * checkpoint, then dispatch. If the harness and the loop ever
     * disagree, the loop is the one to fix — this shape is the
     * contract the brief demands.
     */
    @Test fun stopDuringBlockedGenerationDispatchesNothing() = runBlocking {
        val control = SessionControl()
        val latch = CountDownLatch(1)
        var dispatched = 0
        val planner = object : LocalPlanner, CancellablePlanner {
            @Volatile var abandoned = false
            override fun abandon() { abandoned = true }
            override fun plan(task: String, obs: Observation): ActionPlan {
                // A native generation that cannot be interrupted: it
                // returns its plan whenever it returns it.
                latch.await(30, TimeUnit.SECONDS)
                return ActionPlan(1, 1, listOf(PlanAction("tap", node = 1)), done = false)
            }
        }
        val job = launch(Dispatchers.Default) {
            val plan = withTimeoutOrNull(30_000) {
                withContext(Dispatchers.Default) { planner.plan("task", obs()) }
            }
            if (plan != null) {
                if (!control.isActive) {
                    control.terminateStopped("Session stopped")
                    return@launch
                }
                dispatched++
            }
        }
        delay(300) // generation is in flight and blocked
        // == LocalSession.stop(): the one real cancel path ==
        control.stop()
        (planner as? CancellablePlanner)?.abandon()
        control.terminateStopped("Session stopped · steps=0 actions=0")
        latch.countDown() // the orphaned generation now returns
        job.join()
        assertEquals("no action may dispatch after stop", 0, dispatched)
        assertTrue(planner.abandoned)
        assertEquals(SessionControl.Kind.STOPPED, control.kind)
        assertFalse(control.isActive)
        assertTrue(control.isTerminal)
    }

    @Test fun stopBetweenPlanCompletionAndDispatchNeverExecutes() = runBlocking {
        val control = SessionControl()
        var dispatched = 0
        // The plan already exists — generation finished a heartbeat
        // before the user hit Stop.
        val plan = withContext(Dispatchers.Default) {
            ActionPlan(1, 1, listOf(PlanAction("tap", node = 1)), done = false)
        }
        // Stop lands here: after generation, before dispatch.
        control.stop()
        control.terminateStopped("Session stopped · steps=1 actions=0")
        // The checkpoint is the only thing between the plan and the screen.
        if (!control.isActive) {
            // dropped, as required
        } else {
            dispatched++
        }
        assertEquals(0, dispatched)
        assertEquals(SessionControl.Kind.STOPPED, control.kind)
        assertEquals("Session stopped · steps=1 actions=0", control.message)
        assertEquals(1, plan.actions.size) // the plan existed; it still never ran
    }

    @Test fun terminalStateIsFirstWinsAndStopBeatsLateFailure() {
        val control = SessionControl()
        control.terminate(SessionControl.Kind.DONE, "Task done")
        control.stop()
        control.terminateStopped("Session stopped")
        assertEquals(SessionControl.Kind.DONE, control.kind)
        assertEquals("Task done", control.message)

        // A stop recorded first promotes a racing failure to STOPPED:
        // the emergency brake's outcome is never relabeled.
        val stopped = SessionControl()
        stopped.stop()
        stopped.terminate(SessionControl.Kind.FAILED, "boom")
        assertEquals(SessionControl.Kind.STOPPED, stopped.kind)
        assertFalse(stopped.isActive)
    }

    // ---------- Compact node JSON (the prefill diet) ----------

    private fun node(
        id: Int, text: String = "", desc: String = "",
        editable: Boolean = false, focused: Boolean = false,
        clickable: Boolean = true, scrollable: Boolean = false,
    ) = TreeNodeData(
        id = id, role = if (editable) "edit_text" else "button",
        text = text, desc = desc,
        left = 0, top = id * 10, right = 500, bottom = id * 10 + 40,
        clickable = clickable, longClickable = false, scrollable = scrollable,
        editable = editable, focused = focused, checkable = false,
        checked = false, selected = false, enabled = true, password = false,
    )

    /** The pre-fix3 serializer shape: every field, always emitted. */
    private fun legacyNodeJson(n: TreeNodeData): String {
        val actions = JSONArray()
        if (n.clickable) actions.put("click")
        if (n.longClickable) actions.put("long_click")
        if (n.scrollable) actions.put("scroll")
        if (n.editable) actions.put("set_text")
        return JSONObject()
            .put("id", n.id).put("role", n.role)
            .put("text", n.text).put("desc", n.desc)
            .put("bounds", JSONArray().put(n.left).put(n.top).put(n.width).put(n.height))
            .put("actions", actions)
            .put("checked", n.checked).put("selected", n.selected)
            .put("password", n.password).put("enabled", n.enabled)
            .put("editable", n.editable).put("scrollable", n.scrollable)
            .put("focused", n.focused)
            .toString()
    }

    @Test fun compactNodeJsonOmitsEmptyAndDerivableFields() {
        val bare = node(1).toJson().toString()
        assertFalse(bare, bare.contains("\"text\""))
        assertFalse(bare, bare.contains("\"desc\""))
        assertFalse(bare, bare.contains("\"editable\""))
        assertFalse(bare, bare.contains("\"scrollable\""))
        assertFalse(bare, bare.contains("\"focused\""))
        assertFalse(bare, bare.contains("\"enabled\""))
        // Editability survives — carried by the actions list now.
        val edit = node(2, editable = true).toJson()
        assertTrue(edit.getJSONArray("actions").toString().contains("set_text"))
        // Focus survives as an explicit true flag.
        assertTrue(node(3, focused = true).toJson().toString().contains("\"focused\":true"))
        // Labels survive verbatim.
        assertTrue(node(4, text = "Timer").toJson().toString().contains("\"text\":\"Timer\""))
    }

    @Test fun compactTreeIsMateriallySmallerThanLegacyShape() {
        // A representative dense screen: 120 nodes in the measured
        // mix (labels on ~40%, a few editable/focused/scrollable).
        val nodes = (1..120).map { i ->
            node(
                id = i,
                text = if (i % 5 < 2) "Item $i" else "",
                desc = if (i % 7 == 0) "Desc $i" else "",
                editable = i % 23 == 0,
                focused = i == 42,
                scrollable = i % 11 == 0,
            )
        }
        val compact = nodes.sumOf { it.toJson().toString().length }
        val legacy = nodes.sumOf { legacyNodeJson(it).length }
        assertTrue(
            "compact $compact must be at least 30% under legacy $legacy",
            compact < legacy * 0.7,
        )
    }
}
