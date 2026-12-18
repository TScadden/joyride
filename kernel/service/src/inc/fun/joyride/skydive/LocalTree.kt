package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 1 local protocol (SCOPE §2.1), pure data layer.
 *
 * This file has no Android imports on purpose: the pruning, serialization,
 * plan JSON and expectation checks below are plain Kotlin + org.json so they
 * run under the JVM unit tests. The Android side lives in LocalCapture.kt,
 * which reads live accessibility nodes into [RawNode] trees; everything after
 * that point is decided here, identically on device and in tests.
 */

/** An accessibility node as read by the Android adapter, before pruning. */
class RawNode(
    val role: String,
    val text: String,
    val desc: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val visible: Boolean,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val focused: Boolean,
    val inputFocused: Boolean,
    val focusable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val children: List<RawNode> = emptyList(),
    /** Live AccessibilityNodeInfo on device; always null in the pure layer/tests. */
    val handle: Any? = null,
)

/** One node of the pruned Observation tree. Bounds are screen pixels. */
data class TreeNodeData(
    val id: Int,
    val role: String,
    val text: String,
    val desc: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val editable: Boolean,
    val focused: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    /** Live node handle (device only; see [RawNode.handle]). Never serialized. */
    val handle: Any? = null,
) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2

    /** Stable content fingerprint used by tree-diff verification. */
    fun signature() = listOf(role, text, desc, left, top, right, bottom,
        editable, focused, checked, selected).joinToString("|")

    fun toJson(): JSONObject {
        val actions = JSONArray()
        if (clickable) actions.put("click")
        if (longClickable) actions.put("long_click")
        if (scrollable) actions.put("scroll")
        if (editable) actions.put("set_text")
        // fix3: compact planner serialization. Prefill pays per token,
        // and the old form spent ~150 chars per node, much of it on
        // fields that carry no information: empty text/desc, and the
        // editable/scrollable booleans that the actions list already
        // states ("set_text" / "scroll"). Only true-valued flags are
        // emitted now (focused/checked/selected/password, enabled only
        // when false). Measured on a representative 120-node screen:
        // 18,054 chars before, ~10k after (see Fix3Test).
        val json = JSONObject()
            .put("id", id)
            .put("role", role)
            .put("bounds", JSONArray().put(left).put(top).put(width).put(height))
            .put("actions", actions)
        if (text.isNotEmpty()) json.put("text", text)
        if (desc.isNotEmpty()) json.put("desc", desc)
        if (focused) json.put("focused", true)
        if (checked) json.put("checked", true)
        if (selected) json.put("selected", true)
        if (password) json.put("password", true)
        if (!enabled) json.put("enabled", false)
        return json
    }
}

/** The phone → brain message of SCOPE §2.1. */
data class Observation(
    val obsId: Long,
    val windowGen: Long,
    val app: String,
    val width: Int,
    val height: Int,
    val nodes: List<TreeNodeData>,
    val focusedNode: Int,
    val truncated: Boolean,
    val lastResult: String,
) {
    fun node(id: Int) = nodes.firstOrNull { it.id == id }

    fun toJson(): JSONObject = toJson(nodes.size)

    /** Planner-priority rank: lower wins when a view must be capped. */
    private fun plannerRank(n: TreeNodeData): Int = when {
        n.id == focusedNode -> 0
        n.editable -> 1
        n.clickable || n.longClickable -> 2
        n.scrollable -> 3
        n.checkable -> 4
        else -> 5
    }

    /**
     * Serialize at most [nodeLimit] nodes for the planner prompt
     * (fix2): when the tree is bigger than the budget, interactive
     * nodes win — focused first, then editable, tappable, scrollable,
     * checkable — and the rest follow in reading order. Node ids are
     * the full tree's ids, so a plan against this subset still
     * validates and executes against the complete observation.
     */
    fun toJson(nodeLimit: Int): JSONObject {
        val selected = if (nodes.size <= nodeLimit) nodes else {
            nodes.sortedBy { plannerRank(it) }.take(nodeLimit).sortedBy { it.id }
        }
        return JSONObject()
            .put("obs_id", obsId)
            .put("window_gen", windowGen)
            .put("app", app)
            .put("tree", JSONArray().also { array -> selected.forEach { array.put(it.toJson()) } })
            .put("focused_node", focusedNode)
            .put("tree_truncated", truncated || selected.size < nodes.size)
            .put("screenshot", JSONObject.NULL)
            .put("last_result", JSONObject().put("status", lastResult))
    }

    /**
     * fix4: serialize this observation as a DIFF against [prev] (same
     * app — the caller checks), for the planner prompt. Added and
     * changed nodes carry their full current JSON; removed nodes are
     * identified by their previous id and label; unchanged nodes
     * collapse to compact refs (id, label, actions — no bounds),
     * rank-capped at [unchangedLimit] with the omitted count stated.
     * Every id in added/changed/unchanged is a CURRENT id, so plans
     * against this view validate and execute against the full tree.
     */
    fun toDiffJson(prev: Observation, unchangedLimit: Int): JSONObject {
        val delta = TreeDiffer.diff(prev, this)
        val keptUnchanged = delta.unchanged
            .sortedBy { plannerRank(it) }.take(unchangedLimit).sortedBy { it.id }
        val omitted = delta.unchanged.size - keptUnchanged.size
        fun full(nodes: List<TreeNodeData>) =
            JSONArray().also { array -> nodes.forEach { array.put(it.toJson()) } }
        val removed = JSONArray().also { array ->
            delta.removed.forEach { n ->
                val entry = JSONObject().put("id", n.id)
                if (n.text.isNotEmpty()) entry.put("text", n.text)
                if (n.desc.isNotEmpty()) entry.put("desc", n.desc)
                array.put(entry)
            }
        }
        val unchanged = JSONArray().also { array ->
            keptUnchanged.forEach { n ->
                val actions = JSONArray()
                if (n.clickable) actions.put("click")
                if (n.longClickable) actions.put("long_click")
                if (n.scrollable) actions.put("scroll")
                if (n.editable) actions.put("set_text")
                val entry = JSONObject().put("id", n.id).put("actions", actions)
                if (n.text.isNotEmpty()) entry.put("text", n.text)
                if (n.desc.isNotEmpty()) entry.put("desc", n.desc)
                array.put(entry)
            }
        }
        val json = JSONObject()
            .put("obs_id", obsId)
            .put("window_gen", windowGen)
            .put("app", app)
            .put("diff_from_previous", true)
            .put("added", full(delta.added))
            .put("changed", full(delta.changed))
            .put("removed", removed)
            .put("unchanged", unchanged)
            .put("focused_node", focusedNode)
            .put("tree_truncated", truncated)
            .put("screenshot", JSONObject.NULL)
            .put("last_result", JSONObject().put("status", lastResult))
        if (omitted > 0) json.put("unchanged_omitted", omitted)
        return json
    }
}

/** Pruning + flattening policy for accessibility trees. */
object LocalTree {
    const val MAX_NODES = 200
    const val MAX_DEPTH = 24

    class Flattened(val nodes: List<TreeNodeData>, val focusedNode: Int, val truncated: Boolean)

    private fun interesting(node: RawNode) =
        node.clickable || node.longClickable || node.scrollable || node.editable ||
            node.checkable || node.focusable || node.focused || node.inputFocused ||
            node.text.isNotBlank() || node.desc.isNotBlank()

    /**
     * Flatten [root] into the Observation node list. The root is always kept
     * (it anchors the window). Any other node is kept when it is interactive
     * or labeled, or when it is a scrollable container of kept children.
     * Invisible subtrees never appear. Ids are assigned in reading order.
     */
    fun flatten(root: RawNode): Flattened {
        var truncated = false
        // Pass 1 (post-order): decide which nodes survive pruning.
        val wanted = HashSet<RawNode>()
        fun mark(node: RawNode, depth: Int, isRoot: Boolean): Boolean {
            if (!node.visible) return false
            if (depth > MAX_DEPTH) {
                truncated = true
                return false
            }
            var anyChild = false
            for (child in node.children) if (mark(child, depth + 1, false)) anyChild = true
            val keep = isRoot || interesting(node) || (node.scrollable && anyChild)
            if (keep) wanted.add(node)
            return keep
        }
        mark(root, 0, true)
        // Pass 2 (pre-order): assign ids in reading order and build the output.
        val out = ArrayList<TreeNodeData>()
        var focusedNode = -1
        var inputFocusNode = -1
        fun walk(node: RawNode, depth: Int) {
            if (!node.visible || depth > MAX_DEPTH) return
            if (node in wanted) {
                if (out.size >= MAX_NODES) {
                    truncated = true
                    return
                }
                val id = out.size + 1
                if (node.focused) focusedNode = id
                if (node.inputFocused) inputFocusNode = id
                out.add(TreeNodeData(
                    id = id, role = node.role, text = node.text, desc = node.desc,
                    left = node.left, top = node.top, right = node.right, bottom = node.bottom,
                    clickable = node.clickable, longClickable = node.longClickable,
                    scrollable = node.scrollable, editable = node.editable,
                    focused = node.focused || node.inputFocused, checkable = node.checkable,
                    checked = node.checked, selected = node.selected,
                    enabled = node.enabled, password = node.password,
                    handle = node.handle))
            }
            for (child in node.children) walk(child, depth + 1)
        }
        walk(root, 0)
        return Flattened(out, if (inputFocusNode >= 0) inputFocusNode else focusedNode, truncated)
    }
}

/** What the planner expects an action to change (SCOPE §2.1 `expect`). */
data class Expect(val kind: Kind, val text: String = "") {
    enum class Kind { NONE, WINDOW_CHANGE, FOCUS_CHANGE, TEXT_PRESENT, ANY_CHANGE }

    fun toJson(): JSONObject? = when (kind) {
        Kind.NONE -> null
        Kind.WINDOW_CHANGE -> JSONObject().put("op", "expect").put("window_change", true)
        Kind.FOCUS_CHANGE -> JSONObject().put("op", "expect").put("focus_change", true)
        Kind.TEXT_PRESENT -> JSONObject().put("op", "expect").put("text_present", text)
        Kind.ANY_CHANGE -> JSONObject().put("op", "expect").put("any_change", true)
    }

    companion object {
        val NONE = Expect(Kind.NONE)
        fun fromJson(json: JSONObject): Expect = when {
            json.optBoolean("window_change") -> Expect(Kind.WINDOW_CHANGE)
            json.optBoolean("focus_change") -> Expect(Kind.FOCUS_CHANGE)
            json.optBoolean("any_change") -> Expect(Kind.ANY_CHANGE)
            json.has("text_present") -> Expect(Kind.TEXT_PRESENT, json.optString("text_present"))
            else -> NONE
        }
    }
}

/**
 * fix4: the planner-view delta between two observations of the same
 * app. [added] / [changed] / [unchanged] carry CURRENT nodes (their
 * ids resolve against the current full tree at validation and
 * execution time — execution never sees the diff); [removed] carries
 * the PREVIOUS nodes that no longer exist. [unchanged] nodes are
 * serialized compactly (id, label, actions — no bounds: they did not
 * change, and node-id actions never need them).
 */
data class TreeDelta(
    val added: List<TreeNodeData>,
    val changed: List<TreeNodeData>,
    val removed: List<TreeNodeData>,
    val unchanged: List<TreeNodeData>,
) {
    /** Nothing moved at all: the diff is just the unchanged refs. */
    val isQuiet: Boolean get() = added.isEmpty() && changed.isEmpty() && removed.isEmpty()
}

/**
 * fix4: observation diffing for the planner prompt. Prefill pays for
 * every token of every step, and after the first step of a session
 * most of the tree is identical to the previous one — re-sending it
 * whole was the structural half of the prefill wall (the other half
 * is engine throughput). The differ pairs nodes across observations
 * deterministically:
 *
 *  1. exact signature match → unchanged;
 *  2. same role + same label → the same control, moved or restated
 *     (changed) — label pairing runs BEFORE bounds pairing because
 *     the common case is a list: a new row at the top shifts every
 *     row below it, and position pairing would mislabel each
 *     shifted row as a different control;
 *  3. same role + same bounds → the same control, new label/state
 *     (changed);
 *  4. unpaired current nodes → added; unpaired previous → removed.
 *
 * Duplicate identical controls pair in reading order. A pairing
 * mistake can only mislabel a node as changed vs added/removed —
 * every entry still carries the CURRENT node's full state, so the
 * planner's view of the current screen is never wrong, only the
 * change annotation is.
 */
object TreeDiffer {
    fun diff(prev: Observation, current: Observation): TreeDelta {
        val pool = prev.nodes.toMutableList()
        val unchanged = ArrayList<TreeNodeData>()
        val changed = ArrayList<TreeNodeData>()
        val added = ArrayList<TreeNodeData>()
        val unpaired = ArrayList<TreeNodeData>()
        for (node in current.nodes) {
            val idx = pool.indexOfFirst { it.signature() == node.signature() }
            if (idx >= 0) {
                pool.removeAt(idx)
                unchanged += node
            } else {
                unpaired += node
            }
        }
        // The tiers run as full PASSES, not per node: if each node
        // fell through to bounds pairing immediately, a NEW row at
        // the top of a list (processed first) would steal the shifted
        // row's previous slot by position before that row's label
        // pass ever ran — the exact mislabeling the tier order exists
        // to prevent.
        val stillUnpaired = ArrayList<TreeNodeData>()
        for (node in unpaired) {
            val idx = pool.indexOfFirst {
                it.role == node.role && it.text == node.text && it.desc == node.desc &&
                    (it.text.isNotEmpty() || it.desc.isNotEmpty())
            }
            if (idx >= 0) {
                pool.removeAt(idx)
                changed += node
            } else {
                stillUnpaired += node
            }
        }
        for (node in stillUnpaired) {
            val idx = pool.indexOfFirst {
                it.role == node.role && it.left == node.left && it.top == node.top &&
                    it.right == node.right && it.bottom == node.bottom
            }
            if (idx >= 0) {
                pool.removeAt(idx)
                changed += node
            } else {
                added += node
            }
        }
        return TreeDelta(added, changed, pool.toList(), unchanged)
    }
}

/** Tree-diff verification: did the world change the way the plan expected? */
object TreeDiff {
    fun verify(expect: Expect, before: Observation, after: Observation): Boolean = when (expect.kind) {
        Expect.Kind.NONE -> true
        Expect.Kind.WINDOW_CHANGE ->
            after.windowGen != before.windowGen || after.app != before.app
        Expect.Kind.FOCUS_CHANGE ->
            focusSignature(before) != focusSignature(after) || after.windowGen != before.windowGen
        Expect.Kind.TEXT_PRESENT ->
            after.nodes.any { it.text.contains(expect.text, ignoreCase = true) ||
                it.desc.contains(expect.text, ignoreCase = true) }
        Expect.Kind.ANY_CHANGE ->
            after.windowGen != before.windowGen || signatures(after) != signatures(before)
    }

    fun focusSignature(obs: Observation): String =
        obs.node(obs.focusedNode)?.signature() ?: "<none:${obs.focusedNode}>"

    fun signatures(obs: Observation): Set<String> = obs.nodes.map { it.signature() }.toSet()
}
