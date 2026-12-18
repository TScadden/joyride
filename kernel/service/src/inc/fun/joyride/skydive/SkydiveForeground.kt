package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * The local session service. Phase 5 removed the cloud session wholesale
 * (peer, signaling, video, QuickJS kernel, ChatGPT sign-in): this service
 * now exists only to host [LocalSession] with the overlay/gesture
 * machinery the local loop dispatches through. Three entrances, all
 * local: `local_task` (typed, from the app screen, with the projection
 * grant that legitimizes the media-projection foreground type),
 * `voice_task` (Phase 4 voice service) and `assist_task` (Phase 5
 * assistant session) — the latter two run projection-free under the
 * microphone type, because the local loop never captures frames.
 */
class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var local: LocalSession? = null
    private var localProjection: MediaProjection? = null
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    private var w = 0
    private var h = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val localTask = intent?.getStringExtra("local_task")
        val voiceTask = intent?.getStringExtra("voice_task")
        val assistTask = intent?.getStringExtra("assist_task")
        val localPlanner = intent?.getStringExtra("planner") ?: "stub"
        val localModel = intent?.getStringExtra("model")
        val localBenchmark = intent?.getIntExtra("benchmark", 0) ?: 0
        val localText = localTask ?: voiceTask ?: assistTask
        val access = SkydiveWindows.instance
        if (access == null || localText == null ||
            (localTask != null && projection == null)) {
            stopSelf(); return START_NOT_STICKY
        }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText("Tap to stop Rusty")
            .setContentIntent(stop).setOngoing(true).build()
        if (projection == null) {
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        }
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"),
                onStopRequested = { end() })
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            StartWidget.refresh(this)
            // Voice and assistant tasks address the screen the user is
            // looking at; sending them Home first would break commands
            // like "scroll down". Typed local tasks keep the Home start.
            if (voiceTask == null && assistTask == null) {
                check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            }
            startLocal(localText, projection, localPlanner, localModel, localBenchmark)
        } catch (_: Exception) { end("Could not start. Check app control and try again.") }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        controls?.connected(voice)
        observe()
        Log.i("Joyride", "Session connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    /** Local loop stage line for the session overlay (fix1). */
    fun localStage(text: String) {
        if (active !== this) return
        controls?.setStatus(text)
    }

    /**
     * Start the local loop. The projection grant, when present, is still
     * consumed so the media-projection foreground type stays legitimate
     * and the user revoking it still ends the session; no frame is ever
     * captured from it. The loop drives the same dispatch() path, with
     * picture coordinates equal to screen pixels.
     */
    private fun startLocal(
        task: String,
        projection: Intent?,
        plannerKind: String,
        modelId: String?,
        benchmarkId: Int,
    ) {
        if (projection != null) runCatching {
            val manager = getSystemService(MediaProjectionManager::class.java)!!
            localProjection = manager.getMediaProjection(Activity.RESULT_OK, projection)!!.apply {
                registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() { main.post { end("Screen sharing stopped") } }
                }, main)
            }
        }.onFailure { Log.w("Joyride", "Local projection grant unused", it) }
        armLocalDisplay()
        if (benchmarkId > 0) Log.i("Joyride", "local benchmark task #$benchmarkId")
        val (planner, label) = buildPlanner(plannerKind, modelId)
        local = LocalSession(this, ax, task, planner,
            buildVision(), seed = AssistSeed.take(), plannerLabel = label)
            .also { it.start() }
    }

    /**
     * Phase 3 vision fallback: available whenever both vision model
     * files are installed, whatever planner the session uses. The
     * consult loads lazily through the shared model slot, so sessions
     * that never need eyes never pay for it.
     */
    private fun buildVision(): VisionConsult? {
        val spec = VisionCatalog.DEFAULT
        val modelFile = inc.`fun`.joyride.ModelStore.file(this, spec.model)
        val mmprojFile = inc.`fun`.joyride.ModelStore.file(this, spec.mmproj)
        if (!inc.`fun`.joyride.ModelStore.isInstalled(this, spec.model) ||
            !inc.`fun`.joyride.ModelStore.isInstalled(this, spec.mmproj)) {
            Log.i("Joyride", "vision fallback not installed; tree-only session")
            return null
        }
        return LlamaVisionConsult(this, spec, modelFile, mmprojFile)
    }

    /**
     * Planner construction goes through [PlannerResolution] (fix2):
     * the session runs EXACTLY the planner that was chosen. A chosen
     * model that is not installed yields an [UnavailablePlanner] whose
     * first plan fails the session loudly with the reason — the old
     * silent fallback to the stub is gone.
     */
    private fun buildPlanner(plannerKind: String, modelId: String?): Pair<LocalPlanner, String> {
        val resolution = PlannerResolution.resolve(plannerKind, modelId) { spec ->
            inc.`fun`.joyride.ModelStore.isInstalled(this, spec)
        }
        Log.i("Joyride", "local planner: ${resolution.describe()}")
        val planner = when (resolution) {
            is PlannerResolution.Stub -> StubPlanner()
            is PlannerResolution.Llama -> LlamaPlanner(this, resolution.spec,
                inc.`fun`.joyride.ModelStore.file(this, resolution.spec))
            is PlannerResolution.MissingModel -> UnavailablePlanner(
                "The ${resolution.spec.displayName} model is not downloaded yet. " +
                    "Open Rusty and download it, or pick the stub planner.")
        }
        return planner to resolution.describe()
    }

    /** In local mode the picture is the display itself; keep dispatch armed. */
    internal fun armLocalDisplay() {
        if (w == 0) {
            w = screen.width()
            h = screen.height()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            if (local != null) armLocalDisplay()
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: return done(false)
        if (p.optLong("input_window", -1) != generation || w == 0) return done(false)
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> done(controls?.announce(p.getString("text")) == true)
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> done(SkydiveEditor.apply(ax, window, p, p.getString("text")))
                "press_key" -> done(when (p.getString("key").lowercase()) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                        val pkg = home?.activityInfo?.packageName ?: return done(false)
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }
                    else -> SkydiveEditor.apply(ax, window, p, null)
                })
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    fun end(reason: String? = null) {
        if (active !== this) return
        // fix3: stop the session FIRST. LocalSession.stop() flips the
        // cancel state, abandons any in-flight generation, and writes
        // the terminal "Stopped" state synchronously — the proof of
        // ending exists BEFORE any UI comes down. The old order tore
        // the overlays down first and stopped the session almost as
        // an afterthought; in the field that read as: Stop makes
        // everything disappear while the session keeps going.
        val session = local
        local = null
        session?.stop()
        val message = reason ?: when {
            session != null -> LocalStatus.snapshot().stage
                .takeIf { it == "Stopped" } ?: "Session ended"
            else -> "Session ended"
        }
        // The end pill shows the outcome briefly (Stopped, or the
        // finish reason) and closes the main overlay layer itself.
        // It is the LAST visual of the session, shown only after the
        // session is confirmed dead above — the UI disappearing is
        // the end of the stop, never the beginning of it.
        val pillShown = (session != null || reason != null) &&
            controls?.showEndPill(message) == true
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        localProjection?.stop()
        localProjection = null
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null) StartWidget.sessionCompleted(this)
        if (reason != null) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
