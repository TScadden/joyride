package inc.`fun`.joyride.skydive

/**
 * The deterministic local command layer (Opensky-inspired addition,
 * Dec 18, 2026 — see SCOPE.md decision log). Plain requests execute
 * WITHOUT waking the planner model: the voice loop and typed tasks check
 * this layer first, and only requests it cannot resolve go to the
 * planner. A request is claimed only when the WHOLE request matches one
 * command shape — a compound request ("open Clock and start a timer")
 * is never half-claimed.
 *
 * Resolution is pure (request text + observation in, plan out), so the
 * whole layer is unit-testable on synthetic trees. The plans it returns
 * re-enter the exact same execute/verify path as planner plans.
 *
 * Numbered targets: node ids in the observation ARE the target numbers,
 * so "tap 2" resolves against the current observation's node 2 — no
 * parallel numbering system (SCOPE §2 protocol stays the only one).
 */
object LocalCommands {
    sealed class Resolution {
        data class Handled(val plan: ActionPlan, val label: String) : Resolution()
        object NeedsPlanner : Resolution()
    }

    private val OPEN = Regex("^open\\s+(?:the\\s+)?(?:app\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val SCROLL = Regex("^(?:scroll|swipe)(?:\\s+(up|down|left|right))?$", RegexOption.IGNORE_CASE)
    private val TAP_NUMBER = Regex("^(?:tap|click|press|select)(?:\\s+on)?\\s+(?:number\\s+|#)?(\\d+)$", RegexOption.IGNORE_CASE)
    // fix4 (Defect 3a): ordinal references — "click the first one".
    // The field run needed a planner trip for this trivial tap. Note
    // the distinction the words carry: "tap 2" names node id 2 (the
    // numbered-target system), while "tap the second one" names the
    // second TAPPABLE control in reading order — what a person means
    // looking at a list of conversations, results, or icons.
    private val TAP_ORDINAL = Regex(
        "^(?:tap|click|press|select)(?:\\s+on)?\\s+(?:the\\s+)?" +
            "(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|last)(?:\\s+one)?$",
        RegexOption.IGNORE_CASE)
    private val ORDINALS = mapOf(
        "first" to 1, "second" to 2, "third" to 3, "fourth" to 4,
        "fifth" to 5, "sixth" to 6, "seventh" to 7, "eighth" to 8,
        "ninth" to 9, "tenth" to 10,
    )
    private val TAP_LABEL = Regex("^(?:tap|click|press|select)(?:\\s+on)?\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val TYPE = Regex("^type\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val BACK = Regex("^(?:go\\s+)?back$", RegexOption.IGNORE_CASE)
    private val HOME = Regex("^(?:go\\s+)?home$", RegexOption.IGNORE_CASE)

    /** Wake-word and politeness prefixes the voice loop may leave in. */
    private fun clean(task: String): String {
        var text = task.trim().trimEnd('.', '!', '?', ',', ';')
        text = WakeWord.strip(text)
        if (text.startsWith("please ", ignoreCase = true)) text = text.drop(7)
        return text.trim().trimEnd('.', '!', '?', ',', ';')
    }

    fun resolve(task: String, obs: Observation, planId: Long): Resolution {
        val text = clean(task)
        if (text.isEmpty()) return Resolution.NeedsPlanner
        fun handled(action: PlanAction, say: String, label: String) =
            Resolution.Handled(ActionPlan(planId, obs.obsId, listOf(action), say, done = true), label)

        OPEN.find(text)?.let { match ->
            val label = match.groupValues[1].trim()
            // A compound request is the planner's job, not a label.
            if (label.isNotEmpty() && label.length <= 40 &&
                !label.contains(" and ", ignoreCase = true)) {
                return handled(
                    PlanAction("open_app", text = label, expect = Expect(Expect.Kind.WINDOW_CHANGE)),
                    say = "Opening $label", label = "open $label")
            }
            return Resolution.NeedsPlanner
        }
        if (BACK.matches(text)) {
            return handled(PlanAction("key", key = "back", expect = Expect(Expect.Kind.ANY_CHANGE)),
                say = "Going back", label = "go back")
        }
        if (HOME.matches(text)) {
            return handled(PlanAction("key", key = "home", expect = Expect(Expect.Kind.WINDOW_CHANGE)),
                say = "Going home", label = "go home")
        }
        SCROLL.find(text)?.let { match ->
            val dir = (match.groupValues[1].ifBlank { "down" }).lowercase()
            val scrollable = obs.nodes.filter { it.scrollable }
                .maxByOrNull { (it.right - it.left).toLong() * (it.bottom - it.top) }
            return if (scrollable != null) {
                handled(PlanAction("scroll", node = scrollable.id, dir = dir,
                    expect = Expect(Expect.Kind.ANY_CHANGE)),
                    say = "Scrolling $dir", label = "scroll $dir")
            } else {
                // Finger travels opposite to the content direction.
                val finger = when (dir) {
                    "down" -> "up"; "up" -> "down"; "left" -> "right"; else -> "left"
                }
                handled(PlanAction("swipe", dir = finger, expect = Expect(Expect.Kind.ANY_CHANGE)),
                    say = "Scrolling $dir", label = "scroll $dir")
            }
        }
        TAP_NUMBER.find(text)?.let { match ->
            val id = match.groupValues[1].toInt()
            val node = obs.node(id) ?: return Resolution.NeedsPlanner
            val name = node.text.ifBlank { node.desc }.ifBlank { "target $id" }
            return handled(PlanAction("tap", node = id, expect = Expect(Expect.Kind.ANY_CHANGE)),
                say = "Tapping $name", label = "tap $id ($name)")
        }
        // fix4 (Defect 3a): ordinals resolve against the tappable
        // nodes in reading order — the window root (the first node)
        // is never a target, as everywhere in the local layer. The
        // pattern is anchored, so "tap the first national bank" is
        // NOT stolen from the label matcher below; an ordinal past
        // the end of the list goes to the planner like any miss.
        TAP_ORDINAL.find(text)?.let { match ->
            val word = match.groupValues[1].lowercase()
            val tappable = obs.nodes.drop(1).filter { it.clickable }
            val node = (if (word == "last") tappable.lastOrNull()
                else tappable.getOrNull(ORDINALS.getValue(word) - 1))
                ?: return Resolution.NeedsPlanner
            val name = node.text.ifBlank { node.desc }.ifBlank { "target ${node.id}" }
            return handled(
                PlanAction("tap", node = node.id, expect = Expect(Expect.Kind.ANY_CHANGE)),
                say = "Tapping $name", label = "tap $word one ($name)")
        }
        TAP_LABEL.find(text)?.let { match ->
            val label = match.groupValues[1].trim()
                .replace(Regex("^the\\s+", RegexOption.IGNORE_CASE), "").trim()
            val node = matchLabel(label, obs.nodes) ?: return Resolution.NeedsPlanner
            val name = node.text.ifBlank { node.desc }
            return handled(PlanAction("tap", node = node.id, expect = Expect(Expect.Kind.ANY_CHANGE)),
                say = "Tapping $name", label = "tap \"$label\"")
        }
        TYPE.find(text)?.let { match ->
            val typed = match.groupValues[1].trim()
            if (typed.isNotEmpty()) {
                return handled(PlanAction("type", text = typed, expect = Expect(Expect.Kind.ANY_CHANGE)),
                    say = "Typing", label = "type \"$typed\"")
            }
        }
        return Resolution.NeedsPlanner
    }

    /**
     * Best node for a spoken/typed label: exact text-or-desc match beats
     * prefix beats substring; clickable nodes win ties; an ambiguous top
     * score resolves to null (the planner gets the request instead of a
     * coin flip).
     */
    internal fun matchLabel(label: String, nodes: List<TreeNodeData>): TreeNodeData? {
        if (label.isBlank()) return null
        fun score(node: TreeNodeData): Int {
            var best = 0
            for (candidate in listOf(node.text, node.desc)) {
                if (candidate.isBlank()) continue
                best = maxOf(best, when {
                    candidate.equals(label, ignoreCase = true) -> 3
                    candidate.startsWith(label, ignoreCase = true) -> 2
                    candidate.contains(label, ignoreCase = true) -> 1
                    else -> 0
                })
            }
            return best
        }
        val scored = nodes.map { it to score(it) }.filter { it.second > 0 }
        if (scored.isEmpty()) return null
        val top = scored.maxOf { it.second }
        val winners = scored.filter { it.second == top }.map { it.first }
        val clickable = winners.filter { it.clickable }
        val pool = clickable.ifEmpty { winners }
        return if (pool.size == 1) pool[0] else null
    }
}
