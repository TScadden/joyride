package inc.`fun`.joyride

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows

/**
 * Phase 1 local-mode entry point (SCOPE §5). Deliberately separate from
 * MainActivity: the local loop needs no ChatGPT sign-in, and the stock
 * sign-in flow stays byte-for-byte untouched. This screen collects a typed
 * task, checks that Joyride Controls are enabled, takes the same
 * screen-sharing consent the stock flow takes (the foreground service's
 * media-projection type requires the grant; the local loop itself reads
 * the accessibility tree, never frames), and starts the session service
 * with a `local_task` extra.
 *
 * Launch it with: adb shell am start -a inc.fun.joyride.LOCAL_TASK
 */
class LocalActivity : Activity() {
    private lateinit var taskInput: EditText

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Local task (Phase 1)"
            textSize = 20f
        }, MATCH_PARENT, WRAP_CONTENT)
        root.addView(TextView(this).apply {
            text = "Runs entirely on this phone with the built-in stub planner. " +
                "No account, no network. Try: open Clock and start a 30 second timer."
            setPadding(0, pad / 2, 0, pad / 2)
        }, MATCH_PARENT, WRAP_CONTENT)
        taskInput = EditText(this).apply {
            setText("Open Clock and start a 30 second timer")
            setSingleLine(false)
        }
        root.addView(taskInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(Button(this).apply {
            text = "Start local task"
            setOnClickListener { start() }
        }, MATCH_PARENT, WRAP_CONTENT)
        setContentView(root)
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
        startForegroundService(Intent(this, SkydiveForeground::class.java)
            .putExtra("projection", data)
            .putExtra("local_task", taskInput.text.toString()))
        finish()
    }

    companion object {
        private const val SCREEN = 3
    }
}
