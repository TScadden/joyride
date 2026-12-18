package inc.`fun`.joyride

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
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
import inc.`fun`.joyride.skydive.ModelCatalog
import inc.`fun`.joyride.skydive.ModelSpec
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
 * benchmark list — tapping a benchmark fills the task and starts it.
 *
 * Launch it with: adb shell am start -a inc.fun.joyride.LOCAL_TASK
 */
class LocalActivity : Activity() {
    private lateinit var taskInput: EditText
    private lateinit var plannerSpinner: Spinner
    private lateinit var modelStatus: TextView
    private lateinit var downloadButton: Button
    private lateinit var downloadProgress: ProgressBar
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pendingBenchmark = 0
    private var downloading = false

    /** Spinner rows: index 0 is the stub; 1.. are ModelCatalog entries. */
    private val spinnerLabels: List<String>
        get() = listOf("Stub planner (Phase 1, deterministic)") +
            ModelCatalog.ALL.map { "On-device model: ${it.displayName}" }

    private fun selectedSpec(): ModelSpec? {
        val index = plannerSpinner.selectedItemPosition
        return if (index <= 0) null else ModelCatalog.ALL[index - 1]
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Local task (Phase 2)"
            textSize = 20f
        }, MATCH_PARENT, WRAP_CONTENT)
        root.addView(TextView(this).apply {
            text = "Runs entirely on this phone. No account, no network " +
                "(except the one-time model download). Try: open Clock and " +
                "start a 30 second timer."
            setPadding(0, pad / 2, 0, pad / 2)
        }, MATCH_PARENT, WRAP_CONTENT)

        root.addView(TextView(this).apply { text = "Planner" }, MATCH_PARENT, WRAP_CONTENT)
        plannerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LocalActivity,
                android.R.layout.simple_spinner_dropdown_item, spinnerLabels)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) =
                    refreshModelUi()
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        root.addView(plannerSpinner, MATCH_PARENT, WRAP_CONTENT)
        modelStatus = TextView(this).apply { setPadding(0, pad / 4, 0, 0) }
        root.addView(modelStatus, MATCH_PARENT, WRAP_CONTENT)
        downloadButton = Button(this).apply {
            text = "Download model"
            setOnClickListener { downloadSelected() }
        }
        root.addView(downloadButton, MATCH_PARENT, WRAP_CONTENT)
        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.GONE
        }
        root.addView(downloadProgress, MATCH_PARENT, WRAP_CONTENT)

        taskInput = EditText(this).apply {
            setText("Open Clock and start a 30 second timer")
            setSingleLine(false)
        }
        root.addView(taskInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Start local task"
            setOnClickListener { pendingBenchmark = 0; start() }
        }, MATCH_PARENT, WRAP_CONTENT)

        root.addView(TextView(this).apply {
            text = "Benchmark tasks (tap one to run it)"
            textSize = 16f
            setPadding(0, pad, 0, pad / 4)
        }, MATCH_PARENT, WRAP_CONTENT)
        for (task in BenchmarkTasks.ALL) {
            root.addView(Button(this).apply {
                text = "${task.id}. ${task.text}"
                setOnClickListener {
                    taskInput.setText(task.text)
                    pendingBenchmark = task.id
                    start()
                }
            }, MATCH_PARENT, WRAP_CONTENT)
        }
        setContentView(ScrollView(this).apply { addView(root) })
        refreshModelUi()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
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
        modelStatus.text = if (installed) {
            "Model installed (${spec.license})."
        } else {
            "Model not downloaded yet (${spec.license}). " +
                "It is fetched once, checked against its pinned SHA-256, " +
                "and stored privately on this phone."
        }
        downloadButton.visibility = if (installed || downloading) View.GONE else View.VISIBLE
    }

    private fun downloadSelected() {
        val spec = selectedSpec() ?: return
        if (downloading) return
        downloading = true
        downloadButton.visibility = View.GONE
        downloadProgress.visibility = View.VISIBLE
        downloadProgress.progress = 0
        scope.launch {
            try {
                ModelStore.download(this@LocalActivity, spec) { done, total ->
                    runOnUiThread {
                        downloadProgress.progress =
                            if (total > 0) (done * 1000 / total).toInt() else 0
                        modelStatus.text = "Downloading: ${done / 1_000_000} MB of " +
                            "${total / 1_000_000} MB"
                    }
                }
                Toast.makeText(this@LocalActivity, "Model downloaded and verified.",
                    Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this@LocalActivity, "Download failed: ${e.message}",
                    Toast.LENGTH_LONG).show()
            } finally {
                downloading = false
                downloadProgress.visibility = View.GONE
                refreshModelUi()
            }
        }
    }

    private fun start() {
        if (SkydiveForeground.active != null) {
            Toast.makeText(this, "A session is already running.", Toast.LENGTH_SHORT).show()
            return
        }
        if (SkydiveWindows.instance == null) {
            Toast.makeText(this, "Enable Joyride Controls in Accessibility first.",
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
        if (code != SCREEN) return
        if (result != RESULT_OK || data == null) {
            Toast.makeText(this, "Screen sharing was not allowed.", Toast.LENGTH_SHORT).show()
            return
        }
        val spec = selectedSpec()
        startForegroundService(Intent(this, SkydiveForeground::class.java)
            .putExtra("projection", data)
            .putExtra("local_task", taskInput.text.toString())
            .putExtra("planner", if (spec == null) "stub" else "llama")
            .putExtra("model", spec?.id)
            .putExtra("benchmark", pendingBenchmark))
        finish()
    }

    companion object {
        private const val SCREEN = 3
    }
}
