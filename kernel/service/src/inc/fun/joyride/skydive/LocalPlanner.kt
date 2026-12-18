package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject

/**
 * The brain side of the SCOPE §2.1 boundary: Observation in, ActionPlan out.
 *
 * The boundary is an in-process interface on purpose (Dec 18, 2026 decision:
 * the brain is phone-only). Phase 1 ships [StubPlanner]; Phase 2 swaps in a
 * real on-device model behind this same interface without touching the loop.
 */
interface LocalPlanner {
    fun plan(task: String, obs: Observation): ActionPlan
}

/** One executable step of an [ActionPlan]. Coordinates are screen pixels. */
data class PlanAction(
    val op: String,
    val node: Int = -1,
    val text: String = "",
    val key: String = "",
    val dir: String = "",
    /** Relative 0..1000 coordinates for a node-less tap (Phase 3 vision). */
    val x: Int = -1,
    val y: Int = -1,
    val expect: Expect = Expect.NONE,
) {
    fun toJson(): JSONObject {
        val json = JSONObject().put("op", op)
        when (op) {
            "tap", "long_press" -> {
                if (node >= 0) json.put("node", node)
                else if (x >= 0 && y >= 0) json.put("x", x).put("y", y)
            }
            "type" -> {
                json.put("text", text)
                if (node >= 0) json.put("node", node)
            }
            "open_app" -> json.put("text", text)
            "key" -> json.put("key", key)
            "scroll", "swipe" -> json.put("dir", dir)
        }
        return json
    }

    companion object {
        fun fromJson(json: JSONObject): PlanAction = PlanAction(
            op = json.getString("op"),
            node = json.optInt("node", -1),
            text = json.optString("text"),
            key = json.optString("key"),
            dir = json.optString("dir"),
            x = json.optInt("x", -1),
            y = json.optInt("y", -1),
        )
    }
}

/** Brain → phone message of SCOPE §2.1. */
data class ActionPlan(
    val planId: Long,
    val forObs: Long,
    val actions: List<PlanAction>,
    val say: String = "",
    val done: Boolean = false,
    val needVision: Boolean = false,
    /**
     * fix2: the planner is reporting a FAILURE, not a completion. Before
     * this flag existed, give-up plans (done=true, say=reason) were
     * indistinguishable from success and the session reported them as
     * "Done". The loop ends any failed plan loudly as a failure.
     */
    val failed: Boolean = false,
) {
    fun toJson(): JSONObject {
        val array = JSONArray()
        for (action in actions) {
            array.put(action.toJson())
            action.expect.toJson()?.let { array.put(it) }
        }
        return JSONObject()
            .put("plan_id", planId)
            .put("for_obs", forObs)
            .put("actions", array)
            .put("say", say)
            .put("done", done)
            .put("need_vision", needVision)
            .put("failed", failed)
    }

    companion object {
        /** Parse the §2.1 wire shape; `expect` entries fold into the prior action. */
        fun fromJson(json: JSONObject): ActionPlan {
            val raw = json.getJSONArray("actions")
            val actions = ArrayList<PlanAction>()
            for (i in 0 until raw.length()) {
                val entry = raw.getJSONObject(i)
                if (entry.getString("op") == "expect") {
                    val expect = Expect.fromJson(entry)
                    if (actions.isNotEmpty())
                        actions[actions.lastIndex] = actions[actions.lastIndex].copy(expect = expect)
                } else actions.add(PlanAction.fromJson(entry))
            }
            return ActionPlan(
                planId = json.getLong("plan_id"),
                forObs = json.getLong("for_obs"),
                actions = actions,
                say = json.optString("say"),
                done = json.optBoolean("done"),
                needVision = json.optBoolean("need_vision"),
                failed = json.optBoolean("failed"),
            )
        }
    }
}

/**
 * Phase 1 scripted planner: deterministic rules over the Observation, no
 * model, no network. It proves the perceive → plan → act → verify loop and
 * the §2.1 contract before any model is involved.
 *
 * Proof task: "Open Clock and start a 30 second timer" (any duration in
 * seconds or minutes). Generic "open <App>" tasks are also handled by
 * finding the app's launcher label.
 *
 * The stub is stateful per task: it remembers whether it has launched the
 * app, opened the drawer, entered the timer digits, and pressed Start.
 * State resets whenever the task string changes.
 */
class StubPlanner : LocalPlanner {
    private var taskKey: String? = null
    private var planCounter = 0L
    private var launched = false
    private var launchAttempts = 0
    private var openAppTried = false
    private var drawerOpened = false
    private var digitsEntered = false
    private var started = false
    private var lastObsApp: String? = null

    private fun reset(task: String) {
        taskKey = task
        planCounter = 0
        launched = false
        launchAttempts = 0
        openAppTried = false
        drawerOpened = false
        digitsEntered = false
        started = false
        lastObsApp = null
    }

    override fun plan(task: String, obs: Observation): ActionPlan {
        if (task != taskKey) reset(task)
        val planId = ++planCounter
        fun finish(actions: List<PlanAction>, say: String, done: Boolean, failed: Boolean = false) =
            ActionPlan(planId, obs.obsId, actions, say, done, failed = failed)
        fun fail(why: String) = finish(emptyList(), why, done = true, failed = true)
        if (planCounter > MAX_PLANS) return fail("Stub planner gave up.")

        val label = appLabel(task)
            ?: return fail("Stub planner needs an 'open <app>' task.")
        val inTargetApp = obs.app in targetPackages(label)
        val onLauncher = obs.app in LAUNCHERS
        val settledApp = lastObsApp
        lastObsApp = obs.app

        if (!inTargetApp) {
            if (launched && obs.app == settledApp) {
                // fix2 (Root Cause B): a launch was claimed and the world
                // has now SETTLED somewhere that is not the target — the
                // old code emitted empty "waiting" plans here forever
                // (a session idled through 9 plans in Messages until the
                // watchdog stopped it). Count the failed landing, retry
                // the fast path, and give up LOUDLY after the cap.
                launched = false
                if (++launchAttempts > 2) {
                    return if (onLauncher) fail("Stub: $label would not open.")
                    else fail("Stub: opened $label but landed in " +
                        "${obs.app.ifBlank { "another app" }} instead.")
                }
                if (!onLauncher) openAppTried = false
            }
            if (!launched) {
                // Fast path first (fix1): resolve the label through
                // PackageManager and fire the launch intent. The drawer
                // archaeology below is only the fallback for when the
                // intent could not be fired (the session reports the
                // step's outcome as "open_failed").
                if (!openAppTried) {
                    openAppTried = true
                    launched = true
                    return finish(listOf(PlanAction("open_app", text = label,
                        expect = Expect(Expect.Kind.WINDOW_CHANGE))), "Opening $label", false)
                }
                // Node 1 is always the window root; an app icon is never it.
                val icon = obs.nodes.drop(1).firstOrNull {
                    it.text.equals(label, ignoreCase = true) || it.desc.equals(label, ignoreCase = true)
                }
                if (icon != null) {
                    launched = true
                    return finish(listOf(PlanAction("tap", node = icon.id,
                        expect = Expect(Expect.Kind.WINDOW_CHANGE))), "Opening $label", false)
                }
                if (!drawerOpened) {
                    drawerOpened = true
                    return finish(listOf(PlanAction("swipe", dir = "up",
                        expect = Expect(Expect.Kind.ANY_CHANGE))), "Opening the app drawer", false)
                }
                return fail("Stub: could not find $label on this screen.")
            }
            // Launched but the new window has not settled yet: wait via re-plan.
            return finish(emptyList(), "", false)
        }

        launched = true
        if (!wantsTimer(task)) return finish(emptyList(), "Opened $label.", true)
        if (started) return finish(emptyList(), "Timer is running.", true)

        val digits = timerDigits(task)
        val digitNodes = obs.nodes.filter { it.text.length == 1 && it.text[0].isDigit() }
        val startNode = obs.nodes.firstOrNull {
            (it.desc.equals("Start", true) || it.text.equals("Start", true)) && it.enabled
        }
        if (startNode != null && digitNodes.isNotEmpty()) {
            if (!digitsEntered) {
                val taps = digits.mapNotNull { d ->
                    obs.nodes.firstOrNull { it.text == d.toString() }
                        ?.let { PlanAction("tap", node = it.id) }
                }
                if (taps.size != digits.length)
                    return fail("Stub: timer keypad is incomplete.")
                digitsEntered = true
                val withExpect = taps.dropLast(1) + taps.last().copy(expect = Expect(Expect.Kind.ANY_CHANGE))
                return finish(withExpect, "Entering $digits on the timer keypad", false)
            }
            started = true
            return finish(listOf(PlanAction("tap", node = startNode.id,
                expect = Expect(Expect.Kind.ANY_CHANGE))), "Starting the timer", true)
        }
        val timerTab = obs.nodes.firstOrNull {
            (it.text.equals("Timer", true) || it.desc.equals("Timer", true)) && !it.selected
        } ?: obs.nodes.firstOrNull { it.text.equals("Timer", true) || it.desc.equals("Timer", true) }
        if (timerTab != null) return finish(listOf(PlanAction("tap", node = timerTab.id,
            expect = Expect(Expect.Kind.ANY_CHANGE))), "Opening the Timer tab", false)
        return fail("Stub: no Timer tab or keypad in $label.")
    }

    companion object {
        const val MAX_PLANS = 16
        private val LAUNCHERS = setOf(
            "com.google.android.apps.nexuslauncher", "com.android.launcher3",
            "com.google.android.apps.launcher", "com.sec.android.app.launcher",
        )
        private val KNOWN_APPS = listOf(
            "Clock", "Settings", "Messages", "Camera", "Photos", "Calculator",
            "Calendar", "Phone", "Gmail", "Maps", "YouTube", "Chrome", "Files",
        )

        fun targetPackages(label: String): Set<String> = when (label) {
            "Clock" -> setOf("com.google.android.deskclock", "com.android.deskclock")
            "Settings" -> setOf("com.android.settings")
            "Camera" -> setOf("com.google.android.GoogleCamera", "com.android.camera2")
            "Messages" -> setOf("com.google.android.apps.messaging")
            "Calculator" -> setOf("com.google.android.calculator")
            "Calendar" -> setOf("com.google.android.calendar")
            "Phone" -> setOf("com.google.android.dialer")
            "Chrome" -> setOf("com.android.chrome")
            else -> emptySet()
        }

        /** "Open Clock and …" → "Clock": known apps win, else parse after "open". */
        fun appLabel(task: String): String? {
            KNOWN_APPS.firstOrNull { task.contains(it, ignoreCase = true) }?.let { return it }
            val match = Regex("""open\s+(?:the\s+)?([a-zA-Z][a-zA-Z ]*?)(?:\s+(?:and|then|to)\b|$)""",
                RegexOption.IGNORE_CASE).find(task.trim())
            val raw = match?.groupValues?.get(1)?.trim()?.trimEnd('.', ',')
            if (!raw.isNullOrEmpty()) return raw.replaceFirstChar { it.uppercase() }
            return null
        }

        fun wantsTimer(task: String) = task.contains("timer", ignoreCase = true)

        /**
         * Seconds for the timer as the digit string a clock keypad expects:
         * digits fill hours/minutes/seconds groups right to left, so 30 s is
         * "30", 90 s is "130" (1m 30s), 600 s is "1000" (10m 0s).
         */
        fun timerDigits(task: String): String {
            val lower = task.lowercase()
            val seconds = Regex("""(\d+)\s*(?:seconds?|secs?|s\b)""").find(lower)?.groupValues?.get(1)?.toIntOrNull()
            val minutes = Regex("""(\d+)\s*(?:minutes?|mins?|m\b)""").find(lower)?.groupValues?.get(1)?.toIntOrNull()
            val total = (seconds ?: 0) + (minutes ?: 0) * 60
            val totalSeconds = if (total > 0) total else 30
            val h = totalSeconds / 3600
            val m = (totalSeconds % 3600) / 60
            val s = totalSeconds % 60
            return when {
                h > 0 -> "%d%02d%02d".format(h, m, s)
                m > 0 -> "%d%02d".format(m, s)
                else -> s.toString()
            }
        }
    }
}
