package inc.`fun`.joyride.skydive

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.suhel.llamabro.ContextSize
import com.suhel.llamabro.LlamaBro
import com.suhel.llamabro.chat
import com.suhel.llamabro.Model
import com.suhel.llamabro.ModelSource
import com.suhel.llamabro.chat.ChatEvent
import com.suhel.llamabro.chat.ChatRequest
import com.suhel.llamabro.chat.Content
import com.suhel.llamabro.chat.Message
import com.suhel.llamabro.chat.ResponseFormat
import java.io.File
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Phase 3 vision fallback (SCOPE §2/§3): when the accessibility tree
 * cannot support the next step, the loop captures ONE screenshot and
 * asks an on-device vision model where the target is. The answer
 * re-enters the same plan/validate/execute path as a coordinate tap in
 * the protocol's 0..1000 relative space, under the same staleness
 * discipline (the tap is bound to the observation it was consulted
 * from). Vision is a fallback, not the loop: LocalSession caps and
 * logs every invocation so the benchmark can measure the rate against
 * the <20%-of-steps target.
 */
internal interface VisionConsult {
    /**
     * Locate [target] in [shot] for [task]. Returns relative 0..1000
     * coordinates of the target's center, or null when it is not
     * visible / the model cannot answer.
     */
    fun locate(task: String, target: String, shot: LocalScreenshot.Shot): VisionTarget?
}

/** A grounded target in the protocol's relative coordinate space. */
data class VisionTarget(val x: Int, val y: Int, val label: String)

/** Pure reply parsing: the model's JSON in, a validated target out. */
object VisionReply {
    fun parse(raw: String): VisionTarget? {
        val jsonText = PlanValidator.extractJsonObject(raw) ?: return null
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        if (!json.optBoolean("found", false)) return null
        if (!json.has("x") || !json.has("y")) return null
        val x = json.optInt("x", -1)
        val y = json.optInt("y", -1)
        if (x !in 0..1000 || y !in 0..1000) return null
        return VisionTarget(x, y, json.optString("label").take(60))
    }
}

/** Pure trigger predicate for the tree-side vision invitation. */
object VisionTrigger {
    /**
     * A tree this empty cannot support any next step: nothing to tap,
     * type into, or scroll. (Editor surfaces without a view tree yield
     * an empty node list and are handled by the type path instead, so
     * they are excluded by the caller's focused-field check.)
     */
    fun isTreeBare(obs: Observation): Boolean =
        obs.nodes.none { it.clickable || it.editable || it.scrollable || it.longClickable }
}

/**
 * The on-device implementation: Qwen3-VL-4B (GGUF Q4_K_M + Q8_0
 * mmproj) through the same llama-bro runtime as the planner, loaded
 * through [LlamaModelSlot] so only one model is ever resident.
 */
internal class LlamaVisionConsult(
    context: Context,
    private val spec: VisionSpec,
    private val modelFile: File,
    private val mmprojFile: File,
) : VisionConsult {
    private val appContext = context.applicationContext

    override fun locate(task: String, target: String, shot: LocalScreenshot.Shot): VisionTarget? {
        if (!modelFile.isFile || !mmprojFile.isFile) {
            Log.w(TAG, "vision model files missing; consult skipped")
            return null
        }
        val model = try {
            ensureLoaded()
        } catch (e: Exception) {
            Log.e(TAG, "vision model load failed", e)
            return null
        }
        if (!model.info.supportsVision) {
            Log.w(TAG, "vision model reports supportsVision=false")
            return null
        }
        val raw = try {
            generate(model, task, target, shot)
        } catch (e: Exception) {
            Log.e(TAG, "vision generation failed", e)
            return null
        }
        val parsed = VisionReply.parse(raw)
        Log.i(TAG, "vision reply='${raw.take(160)}' parsed=$parsed")
        return parsed
    }

    private fun ensureLoaded(): Model =
        LlamaModelSlot.acquire("vision:${spec.id}") {
            val start = SystemClock.elapsedRealtime()
            // fix3: same thread policy as the planner — the device's
            // performance-core count, not a hard-coded guess. (Image
            // prefill is the vision path's expensive stage.)
            val threadCount = ThreadPolicy.deviceThreadCount()
            val loaded = runBlocking {
                LlamaBro.create(appContext).loadModel(
                    ModelSource.file(modelFile.absolutePath) {
                        mmproj = mmprojFile.absolutePath
                    },
                ) {
                    contextSize = ContextSize.Fixed(CONTEXT_TOKENS)
                    threads = threadCount
                    // fix4: the CPU is pinned here on purpose. The
                    // OpenCL backend artifact joined the classpath
                    // for the PLANNER's opt-in GPU setting; with the
                    // library-default policy (Auto) this load could
                    // silently move to the GPU too, and the vision
                    // path must not change behavior — or take on the
                    // GPU's failure modes — behind a planner setting.
                    devicePolicy = com.suhel.llamabro.DevicePolicy.Only(
                        com.suhel.llamabro.DeviceKind.Cpu)
                }
            }
            Log.i(TAG, "vision load model=${spec.id} ms=${SystemClock.elapsedRealtime() - start} " +
                "threads=$threadCount supportsVision=${loaded.info.supportsVision}")
            loaded
        }

    private fun generate(model: Model, task: String, target: String, shot: LocalScreenshot.Shot): String =
        runBlocking {
            val request = ChatRequest {
                messages = listOf(
                    Message.system(SYSTEM_PROMPT),
                    Message.user(
                        Content.Text("Task: $task\nFind: $target"),
                        Content.Image(shot.jpeg, "image/jpeg"),
                    ),
                )
                responseFormat = ResponseFormat.JsonSchema(REPLY_SCHEMA, "vision_target")
                sampling {
                    temperature = 0.1f
                    maxTokens = 160
                }
                reasoning { enableThinking = false }
            }
            val text = StringBuilder()
            val start = SystemClock.elapsedRealtime()
            model.chat(request).collect { event ->
                if (event is ChatEvent.ContentDelta) text.append(event.delta)
            }
            Log.i(TAG, "vision gen ms=${SystemClock.elapsedRealtime() - start}")
            text.toString()
        }

    companion object {
        private const val TAG = "Joyride"
        private const val CONTEXT_TOKENS = 8192

        const val SYSTEM_PROMPT = """You are the vision fallback for a phone-control agent. You get one screenshot of the phone screen. Reply with ONE JSON object only: {"found":true,"x":500,"y":500,"label":"..."} giving the CENTER of the requested target in relative coordinates (x: 0=left edge, 1000=right edge; y: 0=top edge, 1000=bottom edge), or {"found":false} when the target is not visible. Never guess a location for something you cannot see."""

        const val REPLY_SCHEMA = """{
  "type": "object",
  "properties": {
    "found": {"type": "boolean"},
    "x": {"type": "integer"},
    "y": {"type": "integer"},
    "label": {"type": "string"}
  },
  "required": ["found"]
}"""
    }
}
