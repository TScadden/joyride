package inc.`fun`.joyride

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * fix2 (field report Dec 18, 2026, Root Cause C): the shared transfer
 * engine behind every model download (planner, vision, voice). The old
 * code did one bare HttpURLConnection read per download: no resume, a
 * 60 s read timeout as the only stall defense, partial files deleted
 * on any failure, and no stage separation — so a voice-model download
 * could sit at "306 MB of 310 MB" forever from the user's point of
 * view, and every retry started from zero.
 *
 * This engine instead:
 * - RESUMES: bytes land in a `.part` file that survives failures; the
 *   next attempt (automatic or a user retry) sends an HTTP Range
 *   request and continues where it stopped. A server that ignores
 *   Range (plain 200) simply restarts that attempt from byte 0.
 * - WATCHES FOR STALLS: the read timeout is the watchdog — 20 s
 *   without a byte kills the attempt, and the loop resumes from the
 *   current offset with backoff (1s, 2s, 4s, …), up to [MAX_ATTEMPTS]
 *   attempts before giving up with the byte counts in the message.
 * - REPORTS STAGES: callers drive the UI through DOWNLOADING →
 *   VERIFYING → EXTRACTING → DONE, each with its own progress, so the
 *   screen always says which stage it is in.
 */
object DownloadEngine {
    enum class Stage { DOWNLOADING, VERIFYING, EXTRACTING, DONE }

    private const val MAX_ATTEMPTS = 6
    private const val READ_TIMEOUT_MS = 20_000
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val REPORT_EVERY = 1_048_576L

    /**
     * Transfer [url] into [part] until it holds exactly [sizeBytes].
     * Progress reports (bytesInPart, sizeBytes). Throws [IOException]
     * after the attempt budget with the stall point in the message;
     * the partial file is LEFT in place so a later retry resumes.
     */
    suspend fun fetch(
        url: String,
        part: File,
        sizeBytes: Long,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        part.parentFile?.mkdirs()
        var attempt = 0
        var lastError: Exception? = null
        while (true) {
            var offset = if (part.isFile) part.length() else 0L
            if (offset > sizeBytes) {
                part.delete()
                offset = 0
            }
            if (offset == sizeBytes) {
                onProgress(sizeBytes, sizeBytes)
                return@withContext
            }
            try {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.instanceFollowRedirects = true
                if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                connection.connect()
                val code = connection.responseCode
                val append = when {
                    code == HttpURLConnection.HTTP_PARTIAL -> true
                    code in 200..299 -> {
                        // Range ignored (or not requested): restart the
                        // file from byte 0 within this same attempt.
                        offset = 0
                        false
                    }
                    else -> throw IOException("HTTP $code")
                }
                connection.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(1 shl 16)
                        var inPart = offset
                        var lastReport = offset
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            inPart += read
                            if (inPart - lastReport >= REPORT_EVERY) {
                                lastReport = inPart
                                onProgress(inPart, sizeBytes)
                            }
                        }
                        onProgress(inPart, sizeBytes)
                    }
                }
                if (part.length() >= sizeBytes) return@withContext
                // Clean EOF short of the pin: counts as a failed attempt;
                // the loop resumes from the new offset.
                lastError = IOException(
                    "Connection closed at ${part.length()} of $sizeBytes bytes")
            } catch (e: Exception) {
                lastError = e
            }
            attempt++
            if (attempt >= MAX_ATTEMPTS) {
                throw IOException(
                    "Download stalled after $attempt attempts at " +
                        "${if (part.isFile) part.length() else 0} of $sizeBytes bytes " +
                        "(${lastError?.message ?: "no detail"}). " +
                        "Progress is saved; retry resumes from here.")
            }
            delay(1_000L shl (attempt - 1))
        }
    }

    /** SHA-256 of [file] as lowercase hex, with progress in bytes. */
    fun sha256(file: File, onProgress: (done: Long, total: Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val total = file.length()
        var done = 0L
        var lastReport = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                done += read
                if (done - lastReport >= REPORT_EVERY * 4) {
                    lastReport = done
                    onProgress(done, total)
                }
            }
        }
        onProgress(done, total)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
