package inc.`fun`.joyride

import android.content.Context
import inc.`fun`.joyride.skydive.WakeWord
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/**
 * Phase 4 voice model delivery: same rules as the planner models
 * (ModelStore) — downloaded in-app on first use, never bundled, pinned
 * by exact size + SHA-256 — except voice models ship as .tar.bz2
 * archives with many files, so extraction is SELECTIVE: only the files
 * the engines actually load are written out (the ASR archive alone
 * carries ~400 MB of fp32 duplicates and test wavs the phone never
 * needs). Pins were taken from the upstream release assets and verified
 * against two independent downloads (Dec 18, 2026).
 */
data class VoiceSpec(
    val id: String,
    val displayName: String,
    val url: String,
    val archiveName: String,
    val sizeBytes: Long,
    val sha256: String,
    /** Paths inside the archive, relative to its top folder, to keep. */
    val keepFiles: Set<String>,
    /** Directory prefixes inside the archive to keep whole. */
    val keepDirs: Set<String> = emptySet(),
)

object VoiceCatalog {
    val ASR = VoiceSpec(
        id = "asr-zipformer-en",
        displayName = "Speech recognition (streaming Zipformer EN)",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-streaming-zipformer-en-2023-06-26.tar.bz2",
        archiveName = "sherpa-onnx-streaming-zipformer-en-2023-06-26.tar.bz2",
        sizeBytes = 310_414_022L,
        sha256 = "639e25b578e9e997131402199419c13a941f8e4e198e2da1ce57dbf5cf401282",
        keepFiles = setOf(
            "encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
            "decoder-epoch-99-avg-1-chunk-16-left-128.onnx",
            "joiner-epoch-99-avg-1-chunk-16-left-128.onnx",
            "tokens.txt",
        ),
    )
    val KWS = VoiceSpec(
        id = "kws-gigaspeech",
        displayName = "Wake word (KWS GigaSpeech)",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/" +
            "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2",
        archiveName = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2",
        sizeBytes = 17_626_723L,
        sha256 = "f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a",
        keepFiles = setOf(
            "encoder-epoch-12-avg-2-chunk-16-left-64.onnx",
            "decoder-epoch-12-avg-2-chunk-16-left-64.onnx",
            "joiner-epoch-12-avg-2-chunk-16-left-64.onnx",
            "tokens.txt",
        ),
    )
    val TTS = VoiceSpec(
        id = "tts-kokoro-en",
        displayName = "Voice (Kokoro EN, int8)",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
            "kokoro-int8-en-v0_19.tar.bz2",
        archiveName = "kokoro-int8-en-v0_19.tar.bz2",
        sizeBytes = 103_248_205L,
        sha256 = "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd",
        keepFiles = setOf("model.int8.onnx", "voices.bin", "tokens.txt"),
        keepDirs = setOf("espeak-ng-data"),
    )
    val ALL = listOf(ASR, KWS, TTS)
}

object VoiceStore {
    fun dir(context: Context, spec: VoiceSpec): File =
        File(File(context.filesDir, "voice").apply { mkdirs() }, spec.id).apply { mkdirs() }

    fun isInstalled(context: Context, spec: VoiceSpec): Boolean {
        val root = dir(context, spec)
        if (!File(root, ".installed").isFile) return false
        return spec.keepFiles.all { File(root, it).isFile }
    }

    fun allInstalled(context: Context): Boolean = VoiceCatalog.ALL.all { isInstalled(context, it) }

    fun missing(context: Context): List<VoiceSpec> = VoiceCatalog.ALL.filter { !isInstalled(context, it) }

    /**
     * Download, pin-verify, and selectively extract one voice model.
     * [onProgress] receives (stage, bytesDone, bytesTotal) — extraction
     * reports compressed bytes consumed against the archive's size
     * (fix3). Throws on any failure; a failed model is never marked
     * installed, and a failed TRANSFER keeps the partial file so a
     * retry resumes (fix2).
     */
    suspend fun download(
        context: Context,
        spec: VoiceSpec,
        onProgress: (stage: DownloadEngine.Stage, done: Long, total: Long) -> Unit,
    ) {
        val root = dir(context, spec)
        val part = File(root, spec.archiveName + ".part")
        DownloadEngine.fetch(spec.url, part, spec.sizeBytes) { done, total ->
            onProgress(DownloadEngine.Stage.DOWNLOADING, done, total)
        }
        val sha = try {
            withContext(Dispatchers.IO) {
                DownloadEngine.sha256(part) { done, total ->
                    onProgress(DownloadEngine.Stage.VERIFYING, done, total)
                }
            }
        } catch (e: DownloadEngine.VerifyStalledException) {
            // The archive is complete on disk (fetch guarantees the
            // pinned size before verify runs) — a stall here must not
            // cost a re-download. The .part file stays; Retry lands
            // back on this same verify within a second.
            throw IllegalStateException(
                "Verification stalled for ${spec.displayName}: ${e.message} " +
                    "The downloaded file is complete on disk — Retry re-verifies " +
                    "it without downloading again.", e)
        }
        if (part.length() != spec.sizeBytes || sha != spec.sha256) {
            val got = part.length()
            part.delete()
            throw IllegalStateException(
                "Voice model pin mismatch for ${spec.archiveName}: got $got bytes " +
                    "(want ${spec.sizeBytes}), sha256 $sha")
        }
        var installed = false
        try {
            withContext(Dispatchers.IO) {
                extract(part, root, spec) { processed, archiveBytes ->
                    onProgress(DownloadEngine.Stage.EXTRACTING, processed, archiveBytes)
                }
            }
            if (spec.id == VoiceCatalog.KWS.id) {
                // The wake keyword for this model's BPE vocabulary,
                // tokenized with its own sentencepiece model and verified
                // against the archive's shipped keyword examples.
                File(root, "keywords.txt").writeText(WakeWord.KEYWORD_LINE + "\n")
            }
            File(root, ".installed").writeText(spec.sha256)
            installed = true
            onProgress(DownloadEngine.Stage.DONE, spec.sizeBytes, spec.sizeBytes)
        } finally {
            // The archive is deleted only once its contents are safely
            // installed; an extraction failure keeps the verified
            // archive so a retry skips straight back to extracting.
            if (installed) part.delete()
        }
    }

    /**
     * Extract only the kept entries, stripping the archive's top folder.
     *
     * fix3 (field report Dec 18, 2026): this pass presented as a frozen
     * "Verifying: 310 MB of 310 MB" for 4+ minutes. Two causes, both
     * fixed here: (1) progress was reported only when a KEPT entry
     * finished writing, and a tar stream must decompress every byte
     * before the kept entries too — the ASR archive's unkept fp32
     * duplicates and test wavs are most of its bulk — so the stage
     * label sat stale at the last verify value for the whole pass;
     * (2) the bzip2 bit reader was fed by a raw FileInputStream, whose
     * small reads starve commons-compress's decoder. Now the stream
     * is buffered (256 KB) and [onBytes] fires CONTINUOUSLY from the
     * counting stream — compressed bytes consumed of the archive's
     * total — including while skipping unkept entries, so the
     * Extracting stage appears the moment extraction starts and moves
     * the whole time.
     */
    internal fun extract(
        archive: File,
        root: File,
        spec: VoiceSpec,
        onBytes: (done: Long, total: Long) -> Unit,
    ) {
        val total = archive.length()
        FileInputStream(archive).use { fileIn ->
            val counting = CountingStream(java.io.BufferedInputStream(fileIn, 1 shl 18)) { done ->
                onBytes(done, total)
            }
            BZip2CompressorInputStream(counting).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val relative = entry.name.substringAfter('/', "")
                        if (relative.isEmpty()) continue
                        val keep = relative in spec.keepFiles ||
                            spec.keepDirs.any { relative == it || relative.startsWith("$it/") }
                        if (!keep) continue
                        val out = File(root, relative)
                        check(out.canonicalPath.startsWith(root.canonicalPath)) {
                            "Archive entry escapes target: ${entry.name}"
                        }
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { output ->
                            while (true) {
                                val read = tar.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                        onBytes(counting.count, total)
                    }
                }
            }
            onBytes(counting.count, total)
        }
        check(spec.keepFiles.all { File(root, it).isFile }) {
            "Extraction incomplete for ${spec.id}"
        }
    }

    /**
     * Counts compressed bytes pulled through the bzip2 layer and
     * reports them (throttled to 1 MB steps) as they flow — including
     * bytes belonging to entries that will be skipped.
     */
    private class CountingStream(
        input: java.io.InputStream,
        private val onProgress: (Long) -> Unit,
    ) : java.io.FilterInputStream(input) {
        var count = 0L
            private set
        private var lastReport = 0L

        private fun track(n: Long) {
            count += n
            if (count - lastReport >= 1_048_576L) {
                lastReport = count
                onProgress(count)
            }
        }

        override fun read(): Int = super.read().also { if (it >= 0) track(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) track(it.toLong()) }
    }
}
