package inc.`fun`.joyride

import android.content.Context
import inc.`fun`.joyride.skydive.WakeWord
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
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
     * [onProgress] receives (bytesDownloaded, totalBytes) for the
     * download phase. Throws on any failure; a failed model is never
     * marked installed.
     */
    suspend fun download(
        context: Context,
        spec: VoiceSpec,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        val root = dir(context, spec)
        val part = File(root, spec.archiveName + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        var lastReport = 0L
        try {
            val connection = URL(spec.url).openConnection() as HttpURLConnection
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            connection.connect()
            check(connection.responseCode in 200..299) {
                "Download failed: HTTP ${connection.responseCode}"
            }
            connection.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReport >= 4_194_304L) {
                            lastReport = downloaded
                            onProgress(downloaded, spec.sizeBytes)
                        }
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            check(downloaded == spec.sizeBytes && sha == spec.sha256) {
                "Voice model pin mismatch for ${spec.archiveName}: got $downloaded bytes " +
                    "(want ${spec.sizeBytes}), sha256 $sha"
            }
            extract(part, root, spec)
            if (spec.id == VoiceCatalog.KWS.id) {
                // The wake keyword for this model's BPE vocabulary,
                // tokenized with its own sentencepiece model and verified
                // against the archive's shipped keyword examples.
                File(root, "keywords.txt").writeText(WakeWord.KEYWORD_LINE + "\n")
            }
            File(root, ".installed").writeText(spec.sha256)
        } finally {
            part.delete()
        }
    }

    /** Extract only the kept entries, stripping the archive's top folder. */
    private fun extract(archive: File, root: File, spec: VoiceSpec) {
        FileInputStream(archive).use { fileIn ->
            BZip2CompressorInputStream(fileIn).use { bz ->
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
                    }
                }
            }
        }
        check(spec.keepFiles.all { File(root, it).isFile }) {
            "Extraction incomplete for ${spec.id}"
        }
    }
}
