package inc.`fun`.joyride

import android.content.Context
import inc.`fun`.joyride.skydive.ModelSpec
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phase 2 model delivery (PHASE2-PLAN): models are downloaded by the app
 * on first use, never bundled in the APK. A download lands in app-private
 * storage only after its size AND SHA-256 match the [ModelSpec] pin in
 * ModelCatalog; anything else is deleted and reported. Nothing about the
 * model or its use leaves the phone.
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
     * [onProgress] receives (bytesDownloaded, totalBytes) on the IO thread.
     * Throws on network failure or pin mismatch; the partial file is
     * removed either way it fails.
     */
    suspend fun download(
        context: Context,
        spec: ModelSpec,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val target = file(context, spec)
        val part = File(target.parentFile, spec.fileName + ".part")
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
        } catch (e: Exception) {
            part.delete()
            throw e
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (downloaded != spec.sizeBytes || sha != spec.sha256) {
            part.delete()
            throw IllegalStateException(
                "Model pin mismatch for ${spec.fileName}: got $downloaded bytes " +
                    "(want ${spec.sizeBytes}), sha256 $sha")
        }
        check(part.renameTo(target)) { "Could not move the downloaded model into place" }
        onProgress(downloaded, spec.sizeBytes)
        target
    }
}
