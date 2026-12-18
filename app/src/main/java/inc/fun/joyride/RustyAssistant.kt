package inc.`fun`.joyride

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import inc.`fun`.joyride.skydive.AssistSeed
import inc.`fun`.joyride.skydive.ModelCatalog
import inc.`fun`.joyride.skydive.SkydiveForeground

/**
 * Phase 5 default-assistant surface (SCOPE §5 Phase 5). Holding
 * ROLE_ASSISTANT makes Android route the assistant invocation (Home
 * long-press / gesture) here instead of to Gemini. The pieces:
 *
 * - [RustyVoiceInteractionService]: the role's entry point.
 * - [RustyVoiceInteractionSessionService] / [RustyAssistSession]: the
 *   panel the user sees on invocation. It ingests the AssistStructure
 *   + screenshot the system provides (no MediaProjection consent on
 *   this path), parks the converted Observation in [AssistSeed], and
 *   starts tasks through the same projection-free session path the
 *   voice service uses.
 * - [RustyRecognitionService]: the recognition-service stub the
 *   voice-interaction declaration requires. Real recognition lives in
 *   RustyVoiceService (sherpa-onnx); this stub declines cleanly.
 *
 * Not here, deliberately: HotwordDetectionService. It is a system API
 * (absent from the public SDK stubs and the API reference), so a
 * sideloaded app cannot implement it; the Phase 4 microphone
 * foreground service remains the wake-word path. See SCOPE decision
 * log, Dec 18, 2026.
 */
class RustyVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        Log.i("Joyride", "voice interaction service ready (Rusty holds the assistant role)")
    }
}

class RustyVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        RustyAssistSession(this)
}

class RustyRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: Callback) {
        // Stub by design: sherpa-onnx in RustyVoiceService does the real
        // listening. Declining beats pretending to recognize.
        callback.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
    }

    override fun onCancel(callback: Callback) = Unit

    override fun onStopListening(callback: Callback) = Unit
}

class RustyAssistSession(context: Context) : VoiceInteractionSession(context) {
    private var infoView: TextView? = null
    private var taskInput: EditText? = null
    private var screenshotNote = "no screenshot yet"

    override fun onCreateContentView(): View {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xfff7f3f0.toInt())
        }
        root.addView(TextView(context).apply {
            text = "Rusty"
            textSize = 20f
        })
        infoView = TextView(context).apply {
            textSize = 13f
            setPadding(0, pad / 2, 0, 0)
        }
        root.addView(infoView)
        taskInput = EditText(context).apply {
            hint = "Type a task, or tap Talk and say it"
            textSize = 15f
        }
        root.addView(taskInput, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, pad / 2, 0, 0)
        }
        buttons.addView(Button(context).apply {
            text = "Start task"
            setOnClickListener { startTypedTask() }
        })
        buttons.addView(Button(context).apply {
            text = "Talk"
            setOnClickListener {
                context.startForegroundService(Intent(context, RustyVoiceService::class.java)
                    .setAction(RustyVoiceService.ACTION_ONESHOT))
                hide()
            }
        })
        buttons.addView(Button(context).apply {
            text = "Open Rusty"
            setOnClickListener {
                context.startActivity(Intent(context, LocalActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                hide()
            }
        })
        root.addView(buttons)
        refreshInfo()
        return root
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        refreshInfo()
    }

    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        val structure = state.assistStructure ?: return
        val observation = AssistIngest.observationFrom(structure, windowGen = -1)
        AssistSeed.store(observation, screenshotNote)
        Log.i("Joyride", "assist ingest app=${observation.app} " +
            "nodes=${observation.nodes.size} focused=${observation.focusedNode}")
        refreshInfo()
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        screenshotNote = screenshot?.let { "screenshot ${it.width}x${it.height} received" }
            ?: "no screenshot"
        AssistSeed.peek()?.let { AssistSeed.store(it, screenshotNote) }
        refreshInfo()
    }

    private fun refreshInfo() {
        val seed = AssistSeed.peek()
        infoView?.text = if (seed == null) {
            "Watching this screen. Say the word or type a task."
        } else {
            "On screen: ${seed.app.ifBlank { "unknown app" }} · " +
                "${seed.nodes.size} controls · ${AssistSeed.screenshotNote()}"
        }
    }

    private fun startTypedTask() {
        val task = taskInput?.text?.toString()?.trim().orEmpty()
        if (task.isEmpty()) {
            Toast.makeText(context, "Type a task first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (SkydiveForeground.active != null) {
            // fix4 (Defect 3b): queue the typed task behind the
            // running session instead of dropping it, and say so.
            val busyChoice = PlannerPrefs.load(context)
            val queued = inc.`fun`.joyride.skydive.PendingInstruction.offer(
                task, busyChoice.kind, busyChoice.modelId,
                PlannerPrefs.loadGpu(context))
            Toast.makeText(context,
                if (queued) "Still working on it — queued to run next."
                else "Still working on it — one request is already queued.",
                Toast.LENGTH_LONG).show()
            hide()
            return
        }
        // fix2: the shared planner choice (PlannerPrefs), resolved the
        // same way as every other entry point.
        val choice = PlannerPrefs.load(context)
        val resolution = inc.`fun`.joyride.skydive.PlannerResolution.resolve(
            choice.kind, choice.modelId) { ModelStore.isInstalled(context, it) }
        if (resolution is inc.`fun`.joyride.skydive.PlannerResolution.MissingModel) {
            Toast.makeText(context,
                "The ${resolution.spec.displayName} model is not downloaded yet.",
                Toast.LENGTH_LONG).show()
            return
        }
        context.startForegroundService(Intent(context, SkydiveForeground::class.java)
            .putExtra("assist_task", task)
            .putExtra("planner", choice.kind)
            .putExtra("model", choice.modelId)
            .putExtra("gpu", PlannerPrefs.loadGpu(context)))
        hide()
    }
}
