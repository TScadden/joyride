package inc.`fun`.joyride.skydive

import android.graphics.Rect
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Android adapter for the local protocol: reads the focused window's live
 * accessibility tree into [RawNode]s and builds the [Observation].
 *
 * This is the only place the local path touches live nodes. All policy —
 * pruning, serialization, diffing — lives in the pure layer (LocalTree.kt).
 *
 * Safety inheritance: the window comes from [SkydiveWindows.target], so the
 * existing rails apply unchanged — no observation exists at all for the
 * lock screen, permission-controller or package-installer windows, and a
 * focused password field retires the target. Password node text is never
 * copied into an observation.
 *
 * Main thread only, like the rest of the accessibility plumbing.
 */
internal object LocalCapture {
    fun capture(ax: SkydiveWindows, owner: SkydiveForeground, obsId: Long, lastResult: String): Observation? {
        val target = ax.target() ?: return null
        val window = ax.windows.firstOrNull { it.id == target.id } ?: return null
        val root = window.root
        val metrics = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        if (root == null) {
            // Editor surface without a view tree (see SkydiveWindows.target):
            // the planner can still type and send safe keys, nothing else.
            return Observation(obsId, owner.generation, target.app, metrics.width(), metrics.height(),
                emptyList(), -1, truncated = false, lastResult = lastResult)
        }
        val inputFocus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val raw = read(root, inputFocus)
        val flat = LocalTree.flatten(raw)
        val bounds = Rect().also { root.getBoundsInScreen(it) }
        return Observation(obsId, owner.generation, target.app, bounds.width(), bounds.height(),
            flat.nodes, flat.focusedNode, flat.truncated, lastResult)
    }

    private fun read(node: AccessibilityNodeInfo, inputFocus: AccessibilityNodeInfo?): RawNode {
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val password = node.isPassword
        val children = ArrayList<RawNode>(node.childCount)
        for (i in 0 until node.childCount) node.getChild(i)?.let { children.add(read(it, inputFocus)) }
        return RawNode(
            role = role(node.className),
            // A password field's content never enters an observation.
            text = if (password) "" else node.text?.toString().orEmpty(),
            desc = node.contentDescription?.toString().orEmpty(),
            left = bounds.left, top = bounds.top, right = bounds.right, bottom = bounds.bottom,
            visible = node.isVisibleToUser,
            clickable = node.isClickable, longClickable = node.isLongClickable,
            scrollable = node.isScrollable, editable = node.isEditable,
            focused = node.isFocused,
            inputFocused = inputFocus != null && node == inputFocus,
            focusable = node.isFocusable, checkable = node.isCheckable,
            checked = node.isChecked, selected = node.isSelected,
            enabled = node.isEnabled, password = password,
            children = children,
            handle = node,
        )
    }

    /**
     * Resolve an observed node back to a live [AccessibilityNodeInfo].
     * First tries the handle captured with the observation (refreshed in
     * place); if that node is gone, re-walks the current target window and
     * matches by content signature. Null when the field has left the screen.
     */
    fun liveNode(ax: SkydiveWindows, data: TreeNodeData): AccessibilityNodeInfo? {
        (data.handle as? AccessibilityNodeInfo)?.let { if (it.refresh()) return it }
        val target = ax.target() ?: return null
        val window = ax.windows.firstOrNull { it.id == target.id } ?: return null
        val root = window.root ?: return null
        val inputFocus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val flat = LocalTree.flatten(read(root, inputFocus))
        return flat.nodes.firstOrNull { it.signature() == data.signature() }
            ?.handle as? AccessibilityNodeInfo
    }

    /** "android.widget.Button" → "Button"; keeps the simple class name. */
    private fun role(className: CharSequence?): String =
        className?.toString()?.substringAfterLast('.')?.ifEmpty { "Node" } ?: "Node"
}
