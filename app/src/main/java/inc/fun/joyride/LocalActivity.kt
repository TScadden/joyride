package inc.`fun`.joyride

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import inc.`fun`.joyride.skydive.BenchmarkTasks
import inc.`fun`.joyride.skydive.LocalStatus
import inc.`fun`.joyride.skydive.ModelCatalog
import inc.`fun`.joyride.skydive.ModelSpec
import inc.`fun`.joyride.skydive.PendingInstruction
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Local-mode entry point (SCOPE §5). Deliberately separate from
 * MainActivity: the local loop needs no ChatGPT sign-in, and the stock
 * sign-in flow stays byte-for-byte untouched. This screen collects a
 * typed task, checks that Joyride Controls are enabled, takes the same
 * screen-sharing consent the stock flow takes (the foreground service's
 * media-projection type requires the grant; the local loop itself reads
 * the accessibility tree, never frames), and starts the session service
 * with a `local_task` extra.
 *
 * Phase 2 additions: a planner selector (the Phase 1 stub, or the
 * on-device llama.cpp model planner), the model download-on-first-use
 * flow (pinned size + SHA-256, see ModelStore), and the 10-task
 * benchmark list.
 *
 * fix1: the screen now respects the status-bar / cutout insets (nothing
 * renders under the Dynamic Island), leads with a live session status
 * area fed by [LocalStatus] (stage, step count, scrolling session log —
 * the same events the session logs), and keeps the benchmark list
 * behind one expander instead of ten full-screen buttons.
 *
 * Launch it with: adb shell am start -a inc.fun.joyride.LOCAL_TASK
 */
class LocalActivity : Activity() {
    private lateinit var taskInput: EditText
    private lateinit var plannerSpinner: Spinner
    private lateinit var modelStatus: TextView
    private lateinit var downloadButton: Button
    private lateinit var downloadProgress: ProgressBar
    private lateinit var gpuButton: Button
    private lateinit var assistantStatus: TextView
    private lateinit var assistantButton: Button
    private lateinit var visionStatus: TextView
    private lateinit var visionDownloadButton: Button
    private lateinit var voiceDownloadButton: Button
    private lateinit var voiceStatus: TextView
    private lateinit var wakeButton: Button
    private lateinit var statusStage: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusSteps: TextView
    private lateinit var stopButton: Button
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pendingBenchmark = 0
    // fix2: the planner choice, captured in start() BEFORE the
    // projection-consent round-trip and used verbatim when the result
    // comes back — never re-read from the spinner after an async gap.
    private var pendingPlannerKind: String? = null
    private var pendingModelId: String? = null
    private var pendingGpu = false
    // fix2: per-section download errors, kept on screen (with a Retry
    // button) instead of evaporating into a toast.
    private var modelError: String? = null
    private var voiceError: String? = null
    private var visionError: String? = null
    private var downloading = false

    private val statusListener: () -> Unit = { runOnUiThread { renderStatus() } }

    /** Spinner rows: index 0 is the stub; 1.. are ModelCatalog entries. */
    private val spinnerLabels: List<String>
        get() = listOf("Stub planner (Phase 1, deterministic)") +
            ModelCatalog.ALL.map { "On-device model: ${it.displayName}" }

    private fun selectedSpec(): ModelSpec? {
        val index = plannerSpinner.selectedItemPosition
        return if (index <= 0) null else ModelCatalog.ALL[index - 1]
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun LinearLayout.spaced(view: View, topDp: Int = 0, height: Int = WRAP_CONTENT) {
        addView(view, LinearLayout.LayoutParams(MATCH_PARENT, height).apply {
            if (topDp > 0) topMargin = dp(topDp)
        })
    }

    private fun sectionHeader(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(TextView(this).apply {
            text = "Local task"
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, MATCH_PARENT, WRAP_CONTENT)
        root.addView(TextView(this).apply {
            text = "Runs entirely on this phone. No account, no network " +
                "(except the one-time model download)."
            textSize = 14f
            setPadding(0, dp(4), 0, 0)
        }, MATCH_PARENT, WRAP_CONTENT)

        // --- Session status (fix1): stage, detail, steps, live log. ---
        root.spaced(sectionHeader("Session"), topDp = 20)
        statusStage = TextView(this).apply {
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        root.spaced(statusStage, topDp = 4)
        statusDetail = TextView(this).apply { textSize = 14f }
        root.spaced(statusDetail, topDp = 2)
        statusSteps = TextView(this).apply { textSize = 13f }
        root.spaced(statusSteps, topDp = 2)
        // fix2: a Stop control in the status area. The same stop is on
        // the session overlay chip and the session notification.
        stopButton = Button(this).apply {
            text = "Stop session"
            visibility = View.GONE
            setOnClickListener {
                startService(Intent(this@LocalActivity, SkydiveForeground::class.java)
                    .setAction("stop"))
            }
        }
        root.spaced(stopButton, topDp = 6, height = dp(44))
        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xffe0e0e0.toInt())
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        logScroll = ScrollView(this).apply {
            setBackgroundColor(0xff101014.toInt())
            addView(logView, MATCH_PARENT, WRAP_CONTENT)
        }
        root.spaced(logScroll, topDp = 8, height = dp(150))

        // --- Task + Start: the primary action, first. ---
        root.spaced(sectionHeader("Task"), topDp = 20)
        taskInput = EditText(this).apply {
            setText("Open Clock and start a 30 second timer")
            hint = "Try: open Clock and start a 30 second timer"
            setSingleLine(false)
            textSize = 16f
        }
        root.spaced(taskInput, topDp = 6)
        root.spaced(Button(this).apply {
            text = "Start local task"
            textSize = 16f
            setOnClickListener { pendingBenchmark = 0; start() }
        }, topDp = 10, height = dp(54))

        // --- Planner + model, compact. ---
        root.spaced(sectionHeader("Planner"), topDp = 20)
        plannerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LocalActivity,
                android.R.layout.simple_spinner_dropdown_item, spinnerLabels)
            // Restore the saved choice (fix2): the picker and every
            // session entry point share PlannerPrefs as the one home
            // for this choice.
            setSelection(PlannerPrefs.spinnerIndex(PlannerPrefs.load(this@LocalActivity)))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    val spec = if (pos <= 0) null else ModelCatalog.ALL[pos - 1]
                    PlannerPrefs.save(this@LocalActivity,
                        if (spec == null) "stub" else "llama", spec?.id)
                    refreshModelUi()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        root.spaced(plannerSpinner, topDp = 4)
        modelStatus = TextView(this).apply { textSize = 13f }
        root.spaced(modelStatus, topDp = 4)
        downloadButton = Button(this).apply {
            text = "Download model"
            setOnClickListener { downloadSelected() }
        }
        root.spaced(downloadButton, topDp = 6)
        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.GONE
        }
        root.spaced(downloadProgress, topDp = 6)
        // fix4: GPU acceleration opt-in. Default off (CPU is the
        // proven path); on routes the planner's load through the
        // engine's accelerator policy with automatic CPU fallback.
        gpuButton = Button(this).apply {
            setOnClickListener {
                PlannerPrefs.saveGpu(this@LocalActivity,
                    !PlannerPrefs.loadGpu(this@LocalActivity))
                refreshGpuUi()
            }
        }
        root.spaced(gpuButton, topDp = 6)
        refreshGpuUi()

        // --- Voice (Phase 4): models, wake word toggle, talk now. ---
        root.spaced(sectionHeader("Voice"), topDp = 20)
        voiceStatus = TextView(this).apply { textSize = 13f }
        root.spaced(voiceStatus, topDp = 4)
        voiceDownloadButton = Button(this).apply {
            text = "Download voice models"
            setOnClickListener { downloadVoice() }
        }
        root.spaced(voiceDownloadButton, topDp = 6)
        wakeButton = Button(this).apply {
            setOnClickListener { toggleWake() }
        }
        root.spaced(wakeButton, topDp = 6, height = dp(48))
        root.spaced(Button(this).apply {
            text = "Talk now"
            setOnClickListener { talkNow() }
        }, topDp = 6, height = dp(48))

        // --- Vision fallback (Phase 3): model pair download. ---
        root.spaced(sectionHeader("Vision fallback"), topDp = 20)
        visionStatus = TextView(this).apply { textSize = 13f }
        root.spaced(visionStatus, topDp = 4)
        visionDownloadButton = Button(this).apply {
            text = "Download vision model"
            setOnClickListener { downloadVision() }
        }
        root.spaced(visionDownloadButton, topDp = 6)

        // --- Default assistant (Phase 5): ROLE_ASSISTANT flow. ---
        root.spaced(sectionHeader("Default assistant"), topDp = 20)
        assistantStatus = TextView(this).apply { textSize = 13f }
        root.spaced(assistantStatus, topDp = 4)
        assistantButton = Button(this).apply {
            setOnClickListener { requestAssistantRole() }
        }
        root.spaced(assistantButton, topDp = 6, height = dp(48))

        // --- Benchmarks behind one expander (fix1). ---
        val benchmarkBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        for (task in BenchmarkTasks.ALL) {
            benchmarkBox.spaced(Button(this).apply {
                text = "${task.id}. ${task.text}"
                textSize = 13f
                setOnClickListener {
                    taskInput.setText(task.text)
                    pendingBenchmark = task.id
                    start()
                }
            }, topDp = 6, height = dp(46))
        }
        val benchmarkToggle = Button(this).apply {
            text = "Benchmark tasks ▸"
            setOnClickListener {
                val show = benchmarkBox.visibility == View.GONE
                benchmarkBox.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "Benchmark tasks ▾" else "Benchmark tasks ▸"
            }
        }
        root.spaced(benchmarkToggle, topDp = 20, height = dp(48))
        root.spaced(benchmarkBox, topDp = 2)

        val scroll = ScrollView(this).apply { addView(root) }
        // Keep every row clear of the status bar, cutout and nav bar:
        // edge-to-edge is enforced at this targetSdk, so pad from insets.
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            root.setPadding(pad + bars.left, pad + bars.top,
                pad + bars.right, pad + bars.bottom)
            insets
        }
        setContentView(scroll)
        refreshModelUi()
        refreshVoiceUi()
        refreshVisionUi()
        refreshAssistantUi()
        renderStatus()
    }

    override fun onResume() {
        super.onResume()
        LocalStatus.addListener(statusListener)
        renderStatus()
        refreshVoiceUi()
        refreshVisionUi()
        refreshAssistantUi()
    }

    override fun onPause() {
        LocalStatus.removeListener(statusListener)
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun renderStatus() {
        if (!::statusStage.isInitialized) return
        val snap = LocalStatus.snapshot()
        // fix3: while the planner is in a phase (loading, prefill,
        // decode) the phase label — with its own elapsed clock — is
        // the headline; the plain stage shows otherwise. A stall is
        // attributable to a phase at a glance.
        statusStage.text = snap.phaseText.ifBlank { snap.stage }
        statusDetail.text = snap.detail
        statusSteps.text = buildString {
            append("Steps: ${snap.steps} · Actions: ${snap.actions}")
            if (snap.running) append(" · Running")
            if (snap.lastPlanMs >= 0) append(" · Last plan ${snap.lastPlanMs} ms")
            if (snap.planMedianMs >= 0) append(" · Plan median ${snap.planMedianMs} ms")
            if (snap.stepMedianMs >= 0) append(" · Step median ${snap.stepMedianMs} ms")
        }
        if (::stopButton.isInitialized) {
            stopButton.visibility = if (snap.running) View.VISIBLE else View.GONE
        }
        logView.text = if (snap.log.isEmpty()) "No session yet this launch."
            else snap.log.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** fix4: the GPU toggle's label mirrors the saved setting. */
    private fun refreshGpuUi() {
        if (!::gpuButton.isInitialized) return
        gpuButton.text = "GPU acceleration: " +
            if (PlannerPrefs.loadGpu(this)) "on" else "off"
    }

    private fun refreshModelUi() {
        if (!::modelStatus.isInitialized) return
        val spec = selectedSpec()
        if (spec == null) {
            modelStatus.text = "The stub planner needs no download."
            downloadButton.visibility = View.GONE
            return
        }
        val installed = ModelStore.isInstalled(this, spec)
        modelStatus.text = when {
            modelError != null -> modelError
            installed -> "Model installed (${spec.license})."
            else -> "Model not downloaded yet (${spec.license}). " +
                "It is fetched once, checked against its pinned SHA-256, " +
                "and stored privately on this phone."
        }
        downloadButton.text = if (modelError != null) "Retry download" else "Download model"
        downloadButton.visibility = if (installed || downloading) View.GONE else View.VISIBLE
    }

    /**
     * Error line for a stopped download (fix2, refined in fix3): the
     * suffix matches the stage — a transfer resumes mid-file, an
     * extraction resumes from the kept verified archive, and a verify
     * stall needs no suffix because the store's message already says
     * the file is complete on disk and Retry re-verifies it in place.
     */
    private fun downloadErrorText(stage: DownloadEngine.Stage, e: Exception): String =
        "Download stopped while ${stage.name.lowercase()}: ${e.message}" + when (stage) {
            DownloadEngine.Stage.DOWNLOADING ->
                " Progress is saved — Retry resumes where it stopped."
            DownloadEngine.Stage.EXTRACTING ->
                " The verified download is kept — Retry resumes from extraction."
            else -> ""
        }

    /** Stage label for the shared download progress UI (fix2). */
    private fun stageText(
        name: String,
        stage: DownloadEngine.Stage,
        done: Long,
        total: Long,
    ): String = when (stage) {
        DownloadEngine.Stage.DOWNLOADING ->
            "Downloading $name: ${done / 1_000_000} MB of ${total / 1_000_000} MB"
        DownloadEngine.Stage.VERIFYING ->
            "Verifying $name: ${done / 1_000_000} MB of ${total / 1_000_000} MB"
        DownloadEngine.Stage.EXTRACTING ->
            if (total > 0) "Extracting $name: ${done / 1_000_000} MB of ${total / 1_000_000} MB"
            else "Extracting $name: ${done / 1_000_000} MB processed"
        DownloadEngine.Stage.DONE -> "$name installed."
    }

    private fun downloadSelected() {
        val spec = selectedSpec() ?: return
        if (downloading) return
        downloading = true
        modelError = null
        downloadButton.visibility = View.GONE
        downloadProgress.visibility = View.VISIBLE
        downloadProgress.progress = 0
        scope.launch {
            var stage = DownloadEngine.Stage.DOWNLOADING
            try {
                ModelStore.download(this@LocalActivity, spec) { st, done, total ->
                    stage = st
                    runOnUiThread {
                        downloadProgress.progress =
                            if (total > 0) (done * 1000 / total).toInt() else 0
                        modelStatus.text = stageText(spec.displayName, st, done, total)
                    }
                }
                Toast.makeText(this@LocalActivity, "Model downloaded and verified.",
                    Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                modelError = downloadErrorText(stage, e)
            } finally {
                downloading = false
                downloadProgress.visibility = View.GONE
                refreshModelUi()
            }
        }
    }

    // --- Default assistant (Phase 5) ----------------------------------------

    private fun refreshAssistantUi() {
        if (!::assistantStatus.isInitialized) return
        val roles = getSystemService(android.app.role.RoleManager::class.java)
        when {
            roles == null || !roles.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT) -> {
                assistantStatus.text = "This Android build does not offer the assistant " +
                    "role to apps. The button opens the voice input settings instead."
                assistantButton.text = "Open voice input settings"
            }
            roles.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT) -> {
                assistantStatus.text = "Rusty is your default assistant. Long-press Home " +
                    "(or use your assistant gesture) and Rusty's panel opens on the " +
                    "current screen."
                assistantButton.text = "Default assistant: Rusty ✓"
            }
            else -> {
                assistantStatus.text = "Make Rusty the default assistant and the " +
                    "long-press Home gesture opens Rusty instead of Gemini."
                assistantButton.text = "Set Rusty as the default assistant"
            }
        }
    }

    private fun requestAssistantRole() {
        val roles = getSystemService(android.app.role.RoleManager::class.java)
        if (roles == null || !roles.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT)) {
            startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            return
        }
        if (roles.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)) {
            startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(
            roles.createRequestRoleIntent(android.app.role.RoleManager.ROLE_ASSISTANT),
            ASSIST_ROLE)
    }

    // --- Vision fallback (Phase 3) ------------------------------------------

    private fun refreshVisionUi() {
        if (!::visionStatus.isInitialized) return
        val spec = inc.`fun`.joyride.skydive.VisionCatalog.DEFAULT
        val missing = spec.files.filter { !ModelStore.isInstalled(this, it) }
        visionStatus.text = when {
            visionError != null -> visionError
            missing.isEmpty() ->
                "Vision model installed (${spec.displayName}). Used only when " +
                    "the screen tree cannot support the next step."
            else ->
                "Vision model not downloaded (${spec.displayName}). " +
                    "It lets Rusty look at the screen when the control tree " +
                    "comes up empty — pictures, unlabeled icons, canvas areas."
        }
        if (::visionDownloadButton.isInitialized) {
            visionDownloadButton.text =
                if (visionError != null) "Retry download" else "Download vision model"
            visionDownloadButton.visibility =
                if (missing.isEmpty() || downloading) View.GONE else View.VISIBLE
        }
    }

    private fun downloadVision() {
        if (downloading) return
        val spec = inc.`fun`.joyride.skydive.VisionCatalog.DEFAULT
        val missing = spec.files.filter { !ModelStore.isInstalled(this, it) }
        if (missing.isEmpty()) {
            Toast.makeText(this, "Vision model is already installed.", Toast.LENGTH_SHORT).show()
            return
        }
        downloading = true
        visionError = null
        downloadProgress.visibility = View.VISIBLE
        downloadProgress.progress = 0
        scope.launch {
            var stage = DownloadEngine.Stage.DOWNLOADING
            try {
                for (file in missing) {
                    ModelStore.download(this@LocalActivity, file) { st, done, total ->
                        stage = st
                        runOnUiThread {
                            downloadProgress.progress =
                                if (total > 0) (done * 1000 / total).toInt() else 0
                            visionStatus.text = stageText(file.displayName, st, done, total)
                        }
                    }
                }
                Toast.makeText(this@LocalActivity, "Vision model downloaded and verified.",
                    Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                visionError = downloadErrorText(stage, e)
            } finally {
                downloading = false
                downloadProgress.visibility = View.GONE
                refreshVisionUi()
            }
        }
    }

    // --- Voice (Phase 4) ---------------------------------------------------

    private fun refreshVoiceUi() {
        if (!::voiceStatus.isInitialized) return
        val missing = VoiceStore.missing(this)
        if (::voiceDownloadButton.isInitialized) {
            voiceDownloadButton.text =
                if (voiceError != null) "Retry download" else "Download voice models"
            voiceDownloadButton.visibility =
                if (missing.isEmpty() || downloading) View.GONE else View.VISIBLE
        }
        voiceStatus.text = if (voiceError != null) {
            voiceError
        } else if (missing.isEmpty()) {
            "Voice models installed: speech recognition, wake word, and " +
                "Kokoro voice. Everything is heard and spoken on this phone."
        } else {
            "Voice models not downloaded yet: " +
                missing.joinToString { it.displayName } +
                ". One download, each file checked against its pinned SHA-256."
        }
        wakeButton.text = if (RustyVoiceService.running) {
            "Wake word “Rusty”: ON — tap to stop listening"
        } else {
            "Wake word “Rusty”: OFF — tap to start listening"
        }
    }

    private fun downloadVoice() {
        if (downloading) return
        val missing = VoiceStore.missing(this)
        if (missing.isEmpty()) {
            Toast.makeText(this, "Voice models are already installed.", Toast.LENGTH_SHORT).show()
            return
        }
        downloading = true
        voiceError = null
        downloadProgress.visibility = View.VISIBLE
        downloadProgress.progress = 0
        scope.launch {
            var stage = DownloadEngine.Stage.DOWNLOADING
            try {
                for (spec in missing) {
                    VoiceStore.download(this@LocalActivity, spec) { st, done, total ->
                        stage = st
                        runOnUiThread {
                            downloadProgress.progress =
                                if (total > 0) (done * 1000 / total).toInt() else 0
                            voiceStatus.text = stageText(spec.displayName, st, done, total)
                        }
                    }
                }
                Toast.makeText(this@LocalActivity, "Voice models downloaded and verified.",
                    Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                voiceError = downloadErrorText(stage, e)
            } finally {
                downloading = false
                downloadProgress.visibility = View.GONE
                refreshVoiceUi()
            }
        }
    }

    private fun micGranted(): Boolean =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun toggleWake() {
        if (RustyVoiceService.running) {
            startService(Intent(this, RustyVoiceService::class.java)
                .setAction(RustyVoiceService.ACTION_STOP))
            wakeButton.text = "Wake word “Rusty”: OFF — tap to start listening"
            return
        }
        if (!VoiceStore.isInstalled(this, VoiceCatalog.ASR)) {
            Toast.makeText(this, "Download the voice models first.", Toast.LENGTH_LONG).show()
            return
        }
        if (!micGranted()) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), MIC)
            return
        }
        startWake()
    }

    private fun startWake() {
        startForegroundService(Intent(this, RustyVoiceService::class.java)
            .setAction(RustyVoiceService.ACTION_START))
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this,
                "Optional: allow “Display over other apps” so the floating " +
                    "Talk button can appear while Rusty listens.",
                Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:$packageName")))
        }
        wakeButton.text = "Wake word “Rusty”: ON — tap to stop listening"
    }

    private fun talkNow() {
        if (!VoiceStore.isInstalled(this, VoiceCatalog.ASR)) {
            Toast.makeText(this, "Download the voice models first.", Toast.LENGTH_LONG).show()
            return
        }
        if (!micGranted()) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), MIC_ONESHOT)
            return
        }
        startForegroundService(Intent(this, RustyVoiceService::class.java)
            .setAction(RustyVoiceService.ACTION_ONESHOT))
        Toast.makeText(this, "Listening — say your task.", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        code: Int, permissions: Array<out String>, grants: IntArray,
    ) {
        super.onRequestPermissionsResult(code, permissions, grants)
        val granted = grants.isNotEmpty() &&
            grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) return
        when (code) {
            MIC -> startWake()
            MIC_ONESHOT -> talkNow()
        }
    }

    private fun start() {
        if (SkydiveForeground.active != null) {
            // fix4 (Defect 3b): a typed instruction during a running
            // session is QUEUED, never dropped — it runs when the
            // current session ends, and the user is told so. The
            // planner choice is captured now, with the text.
            val text = taskInput.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                val choice = PlannerPrefs.load(this)
                val queued = PendingInstruction.offer(text, choice.kind, choice.modelId,
                    PlannerPrefs.loadGpu(this))
                Toast.makeText(this,
                    if (queued) "Still working on it — queued to run next."
                    else "Still working on it — one request is already queued.",
                    Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "A session is already running.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (SkydiveWindows.instance == null) {
            Toast.makeText(this, "Enable Rusty Controls in Accessibility first.",
                Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (taskInput.text.isNullOrBlank()) {
            Toast.makeText(this, "Type a task first.", Toast.LENGTH_SHORT).show()
            return
        }
        val spec = selectedSpec()
        if (spec != null && !ModelStore.isInstalled(this, spec)) {
            Toast.makeText(this, "Download the model first, or pick the stub planner.",
                Toast.LENGTH_LONG).show()
            return
        }
        // Capture the choice NOW (fix2): the consent round-trip below
        // is an async gap across which the spinner must not be re-read.
        pendingPlannerKind = if (spec == null) "stub" else "llama"
        pendingModelId = spec?.id
        pendingGpu = PlannerPrefs.loadGpu(this)
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(prompt, SCREEN)
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == ASSIST_ROLE) {
            refreshAssistantUi()
            if (result == RESULT_OK) {
                Toast.makeText(this, "Rusty is now your default assistant.",
                    Toast.LENGTH_LONG).show()
            }
            return
        }
        if (code != SCREEN) return
        if (result != RESULT_OK || data == null) {
            Toast.makeText(this, "Screen sharing was not allowed.", Toast.LENGTH_SHORT).show()
            return
        }
        // Use the choice captured in start() (fix2); fall back to the
        // persisted choice, never to a fresh spinner read.
        val choice = if (pendingPlannerKind != null) {
            PlannerPrefs.Choice(pendingPlannerKind!!, pendingModelId)
        } else {
            PlannerPrefs.load(this)
        }
        startForegroundService(Intent(this, SkydiveForeground::class.java)
            .putExtra("projection", data)
            .putExtra("local_task", taskInput.text.toString())
            .putExtra("planner", choice.kind)
            .putExtra("model", choice.modelId)
            .putExtra("gpu", pendingGpu)
            .putExtra("benchmark", pendingBenchmark))
        finish()
    }

    companion object {
        private const val SCREEN = 3
        private const val MIC = 4
        private const val MIC_ONESHOT = 5
        private const val ASSIST_ROLE = 6
    }
}
