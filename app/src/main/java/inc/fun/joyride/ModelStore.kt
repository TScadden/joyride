package inc.`fun`.joyride

import android.content.Context
import inc.`fun`.joyride.skydive.ModelSpec
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phase 2 model delivery (PHASE2-PLAN): models are downloaded by the app
 * on first use, never bundled in the APK. A download lands in app-private
 * storage only after its size AND SHA-256 match the [ModelSpec] pin in
 * ModelCatalog; anything else is deleted and reported. Nothing about the
 * model or its use leaves the phone.
 *
 * fix2: transfers run on [DownloadEngine] — resumable with a stall
 * watchdog, and progress is reported per stage (downloading, then
 * verifying) so the screen never sits on a frozen bar.
 */
object ModelStore {
    fun file(context: Context, spec: ModelSpec): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, spec.fileName)

    /** Installed means: present, with exactly the pinned byte size. */
    fun isInstalled(context: Context, spec: ModelSpec): Boolean {
        val f = file(context, spec)
        return f.isFile && f.length() == spec.sizeBytes
    }

    /**
     * Download [spec] to its model file, verifying the pin as it lands.
     * [onProgress] receives (stage, bytesDone, bytesTotal). Throws on
     * network failure or pin mismatch; a transfer failure leaves the
     * partial file in place so a retry resumes, while a pin mismatch
     * deletes it (resuming corrupt bytes would never verify).
     */
    suspend fun download(
        context: Context,
        spec: ModelSpec,
        onProgress: (stage: DownloadEngine.Stage, downloaded: Long, total: Long) -> Unit,
    ): File {
        val target = file(context, spec)
        val part = File(target.parentFile, spec.fileName + ".part")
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
            // The file is complete on disk (fetch guarantees the
            // pinned size before verify runs); Retry re-verifies it
            // in place instead of downloading again (fix3).
            throw IllegalStateException(
                "Verification stalled for ${spec.fileName}: ${e.message} " +
                    "The downloaded file is complete on disk — Retry re-verifies " +
                    "it without downloading again.", e)
        }
        if (part.length() != spec.sizeBytes || sha != spec.sha256) {
            val got = part.length()
            part.delete()
            throw IllegalStateException(
                "Model pin mismatch for ${spec.fileName}: got $got bytes " +
                    "(want ${spec.sizeBytes}), sha256 $sha")
        }
        check(part.renameTo(target)) { "Could not move the downloaded model into place" }
        onProgress(DownloadEngine.Stage.DONE, spec.sizeBytes, spec.sizeBytes)
        return target
    }
}
