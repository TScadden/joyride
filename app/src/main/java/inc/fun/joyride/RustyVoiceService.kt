package inc.`fun`.joyride

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import inc.`fun`.joyride.skydive.LocalStatus
import inc.`fun`.joyride.skydive.ModelCatalog
import inc.`fun`.joyride.skydive.PendingInstruction
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import inc.`fun`.joyride.skydive.WakeWord

/**
 * Phase 4 voice loop (SCOPE §5 Phase 4). A microphone foreground
 * service — visible persistent notification, in-app toggle — that:
 *
 *  1. listens for the wake word "Rusty" with sherpa-onnx keyword
 *     spotting (ASR-transcript matching as the fallback when the KWS
 *     model is absent),
 *  2. captures one spoken command with the streaming ASR,
 *  3. hands it to the existing session service as a `voice_task`
 *     (the deterministic command layer gets first crack at it inside
 *     LocalSession; the planner handles the rest),
 *  4. speaks the session outcome with Kokoro TTS, then goes back to
 *     listening.
 *
 * Honest Android limits (SCOPE decision log): no privileged DSP wake
 * path, so listening is a real foreground service with a real battery
 * cost, and deep screen-off wake is constrained by the platform. The
 * always-available fallbacks are the in-app "Talk now" button, the
 * floating Talk button this service adds when overlay permission is
 * granted, and the notification. A spoken command is never treated as
 * authentication; nothing here stores or speaks any credential.
 */
class RustyVoiceService : Service() {
    companion object {
        const val ACTION_START = "inc.fun.joyride.voice.START"
        const val ACTION_ONESHOT = "inc.fun.joyride.voice.ONESHOT"
        const val ACTION_STOP = "inc.fun.joyride.voice.STOP"
        private const val TAG = "Joyride"
        private const val CHANNEL = "voice"
        private const val NOTE_ID = 2
        private val STOP_PHRASES = setOf("stop", "cancel", "never mind", "stop rusty", "rusty stop")

        @Volatile var running = false
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var talkRequested = false
    @Volatile private var oneshot = false
    private var overlayButton: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)!!
            .createNotificationChannel(NotificationChannel(
                CHANNEL, "Rusty voice", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested = true
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ONESHOT, ACTION_START, null -> {
                if (worker?.isAlive == true) {
                    if (intent?.action == ACTION_ONESHOT) talkRequested = true
                    return START_NOT_STICKY
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED) {
                    toast("Microphone permission is needed for voice control.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                oneshot = intent?.action == ACTION_ONESHOT
                stopRequested = false
                talkRequested = false
                startForeground(NOTE_ID,
                    buildNotification(if (oneshot) "Listening…" else "Listening for “Rusty”"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                addOverlayButton()
                worker = Thread { runLoop() }.apply { start() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRequested = true
        removeOverlayButton()
        super.onDestroy()
    }

    // --- State machine (worker thread) -------------------------------------

    private fun runLoop() {
        running = true
        try {
            if (!VoiceStore.isInstalled(this, VoiceCatalog.ASR)) {
                toast("Download the voice models first.")
                return
            }
            val asr = SherpaAsr(this)
            val kws = if (VoiceStore.isInstalled(this, VoiceCatalog.KWS)) SherpaKws(this) else null
            val tts = if (VoiceStore.isInstalled(this, VoiceCatalog.TTS)) SherpaTts(this) else null
            try {
                while (!stopRequested) {
                    val woke = oneshot || listenForWake(kws, if (kws == null) asr else null)
                    if (!woke) break
                    updateNotification("Listening…")
                    val command = WakeWord.strip(captureCommand(asr)).trim()
                    if (command.isBlank()) {
                        if (oneshot) break
                        tts?.speak("I didn't catch that.")
                        updateNotification("Listening for “Rusty”")
                        continue
                    }
                    Log.i(TAG, "voice command: '$command'")
                    handleCommand(command, asr, tts)
                    if (oneshot) break
                    updateNotification("Listening for “Rusty”")
                }
            } finally {
                asr.release()
                kws?.release()
                tts?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "voice loop failed", e)
            toast("Voice stopped: ${e.message}")
        } finally {
            running = false
            main.post { stopSelf() }
        }
    }

    @SuppressLint("MissingPermission") // checked in onStartCommand
    private fun openMic(): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, 16000))
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        return record
    }

    /** Block until the wake word (or the Talk button); false means stop. */
    private fun listenForWake(kws: SherpaKws?, asr: SherpaAsr?): Boolean {
        val record = openMic() ?: return false
        try {
            record.startRecording()
            kws?.begin()
            asr?.begin()
            val buffer = ShortArray(1600)
            while (!stopRequested) {
                if (talkRequested) {
                    talkRequested = false
                    return true
                }
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                val samples = FloatArray(read) { buffer[it] / 32768f }
                if (kws != null) {
                    if (kws.feed(samples)) return true
                } else if (asr != null) {
                    asr.feed(samples)
                    if (WakeWord.heard(asr.text())) return true
                }
            }
            return false
        } finally {
            runCatching { record.stop() }
            record.release()
            kws?.end()
            asr?.end()
        }
    }

    /** Capture one command utterance; empty string when nothing was heard. */
    private fun captureCommand(asr: SherpaAsr): String {
        val record = openMic() ?: return ""
        try {
            record.startRecording()
            asr.begin()
            val buffer = ShortArray(1600)
            val start = SystemClock.elapsedRealtime()
            var heardAny = false
            while (!stopRequested && SystemClock.elapsedRealtime() - start < 12_000) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                asr.feed(FloatArray(read) { buffer[it] / 32768f })
                if (asr.text().isNotBlank()) heardAny = true
                if (heardAny && asr.isEndpoint()) break
                if (!heardAny && SystemClock.elapsedRealtime() - start > 6_000) break
            }
            return asr.finish()
        } finally {
            runCatching { record.stop() }
            record.release()
            asr.end()
        }
    }

    private fun handleCommand(command: String, asr: SherpaAsr, tts: SherpaTts?) {
        if (command.lowercase() in STOP_PHRASES) {
            if (SkydiveForeground.active != null) {
                startService(Intent(this, SkydiveForeground::class.java).setAction("stop"))
                tts?.speak("Stopped.")
            } else {
                tts?.speak("Nothing is running.")
            }
            return
        }
        if (SkydiveForeground.active != null) {
            // fix4 (Defect 3b): a spoken instruction during a running
            // session is acknowledged out loud and QUEUED (one slot)
            // — never dropped the way "A task is already running"
            // dropped it in the field. It runs when the current
            // session ends, and the wait below covers it, so its
            // outcome is spoken too.
            val busyChoice = PlannerPrefs.load(this)
            val queued = PendingInstruction.offer(command, busyChoice.kind,
                busyChoice.modelId, PlannerPrefs.loadGpu(this))
            tts?.speak(if (queued) "Still working on it. I'll do that next."
                else "Still working on it, and one request is already queued.")
            if (queued) waitAndSpeakOutcome(asr, tts, alreadyRunning = true)
            return
        }
        if (SkydiveWindows.instance == null) {
            tts?.speak("Turn on Rusty Controls in Accessibility first.")
            return
        }
        // fix2: the shared planner choice (PlannerPrefs), the same one
        // the picker shows — never a private "first installed" guess.
        val choice = PlannerPrefs.load(this)
        val resolution = inc.`fun`.joyride.skydive.PlannerResolution.resolve(
            choice.kind, choice.modelId) { ModelStore.isInstalled(this, it) }
        if (resolution is inc.`fun`.joyride.skydive.PlannerResolution.MissingModel) {
            tts?.speak("The ${resolution.spec.displayName} model is not downloaded yet.")
            return
        }
        updateNotification("Running: $command")
        startForegroundService(Intent(this, SkydiveForeground::class.java)
            .putExtra("voice_task", command)
            .putExtra("planner", choice.kind)
            .putExtra("model", choice.modelId)
            .putExtra("gpu", PlannerPrefs.loadGpu(this)))
        waitAndSpeakOutcome(asr, tts, alreadyRunning = false)
    }

    /**
     * fix4: wait out the running session — and a queued follow-up
     * session, when one is pending — then speak the outcome the last
     * session published through LocalStatus. Shared by the
     * fresh-start path and the busy-queue path, so a queued
     * instruction's result is spoken exactly like a direct one's.
     * "Done" means not running AND nothing left queued; the idle
     * check re-verifies after a settle delay because the
     * end-of-session restart flips the status within milliseconds.
     */
    private fun waitAndSpeakOutcome(asr: SherpaAsr, tts: SherpaTts?, alreadyRunning: Boolean) {
        var started = alreadyRunning
        if (!started) {
            val startDeadline = SystemClock.elapsedRealtime() + 8_000
            while (!stopRequested && SystemClock.elapsedRealtime() < startDeadline) {
                if (LocalStatus.snapshot().running) { started = true; break }
                Thread.sleep(250)
            }
        }
        if (started) {
            val deadline = SystemClock.elapsedRealtime() + 300_000
            while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
                // fix4 (Defect 3b): the Talk button stays live during
                // the wait — it is the in-session channel for a
                // follow-up instruction (the wake-word spotter is not
                // fed while a session runs). One capture: a stop
                // phrase stops the session; anything else is offered
                // to the queue and acknowledged out loud.
                if (talkRequested) {
                    talkRequested = false
                    val extra = WakeWord.strip(captureCommand(asr)).trim()
                    if (extra.isNotBlank()) {
                        if (extra.lowercase() in STOP_PHRASES) {
                            startService(Intent(this, SkydiveForeground::class.java)
                                .setAction("stop"))
                            tts?.speak("Stopped.")
                        } else {
                            val choice = PlannerPrefs.load(this)
                            val queued = PendingInstruction.offer(extra, choice.kind,
                                choice.modelId, PlannerPrefs.loadGpu(this))
                            tts?.speak(if (queued) "Still working on it. I'll do that next."
                                else "Still working on it, and one request is already queued.")
                        }
                    }
                    continue
                }
                val snap = LocalStatus.snapshot()
                if (!snap.running && PendingInstruction.peek() == null) {
                    Thread.sleep(1_500)
                    val again = LocalStatus.snapshot()
                    if (!again.running && PendingInstruction.peek() == null) break
                } else {
                    Thread.sleep(300)
                }
            }
        }
        val snap = LocalStatus.snapshot()
        val outcome = when {
            !started -> "The task did not start."
            snap.stage == "Done" -> snap.detail.ifBlank { "Done." }
            else -> snap.detail.ifBlank { snap.stage }
        }
        Log.i(TAG, "voice outcome: $outcome")
        tts?.speak(outcome)
    }

    // --- Notification + floating Talk button --------------------------------

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, LocalActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, RustyVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("Rusty voice")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Stop listening", stop)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)!!.notify(NOTE_ID, buildNotification(text))
    }

    private fun addOverlayButton() {
        if (overlayButton != null || !Settings.canDrawOverlays(this)) return
        val manager = getSystemService(WindowManager::class.java) ?: return
        val density = resources.displayMetrics.density
        val label = TextView(this).apply {
            text = "Talk to Rusty"
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xd9101014.toInt())
                cornerRadius = 18 * density
            }
            setPadding((14 * density).toInt(), (8 * density).toInt(),
                (14 * density).toInt(), (8 * density).toInt())
            setOnClickListener { talkRequested = true }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = (16 * density).toInt()
            y = (120 * density).toInt()
        }
        runCatching { manager.addView(label, params); overlayButton = label }
    }

    private fun removeOverlayButton() {
        val view = overlayButton ?: return
        overlayButton = null
        runCatching { getSystemService(WindowManager::class.java)?.removeView(view) }
    }

    private fun toast(message: String) {
        main.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }
}
