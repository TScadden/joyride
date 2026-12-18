package inc.`fun`.joyride

import android.app.assist.AssistStructure
import android.view.View
import inc.`fun`.joyride.skydive.LocalTree
import inc.`fun`.joyride.skydive.Observation
import inc.`fun`.joyride.skydive.RawNode

/**
 * Phase 5 assist ingestion: convert the [AssistStructure] the system
 * hands the default assistant into the local protocol's [Observation]
 * (the same shape the accessibility capture produces), so an
 * assistant-invoked session can open on it as its seed. ViewNode
 * bounds are parent-relative; they are accumulated into screen
 * coordinates on the way down. Editability is approximated from the
 * class name (ViewNode exposes no input-type flag) and password is
 * always false here — the seed informs the first plan only; execution
 * still binds to the live window through the normal rails.
 */
object AssistIngest {
    fun observationFrom(structure: AssistStructure, windowGen: Long): Observation {
        val root = if (structure.windowNodeCount > 0) {
            structure.getWindowNodeAt(0).rootViewNode
        } else null
            ?: return Observation(0, windowGen, "", 0, 0, emptyList(), -1,
                truncated = false, lastResult = "assist")
        val raw = read(root, 0, 0)
        val flat = LocalTree.flatten(raw)
        val app = structure.activityComponent?.packageName ?: ""
        return Observation(0, windowGen, app, root.width, root.height,
            flat.nodes, flat.focusedNode, flat.truncated, lastResult = "assist")
    }

    private fun read(node: AssistStructure.ViewNode, parentLeft: Int, parentTop: Int): RawNode {
        val left = parentLeft + node.left
        val top = parentTop + node.top
        val children = ArrayList<RawNode>(node.childCount)
        for (i in 0 until node.childCount) {
            children += read(node.getChildAt(i), left, top)
        }
        val role = node.className?.substringAfterLast('.') ?: "View"
        return RawNode(
            role = role,
            text = node.text?.toString() ?: "",
            desc = node.contentDescription?.toString() ?: "",
            left = left,
            top = top,
            right = left + node.width,
            bottom = top + node.height,
            visible = node.visibility == View.VISIBLE,
            clickable = node.isClickable,
            longClickable = node.isLongClickable,
            // ViewNode exposes no scrollable flag; the live tree takes
            // over after the first step and reports it properly.
            scrollable = false,
            editable = role == "EditText" || role.endsWith("EditText") ||
                role == "AutoCompleteTextView",
            focused = node.isFocused,
            inputFocused = node.isFocused,
            focusable = node.isFocusable,
            checkable = node.isCheckable,
            checked = node.isChecked,
            selected = node.isSelected,
            enabled = node.isEnabled,
            password = false,
            children = children,
        )
    }
}
