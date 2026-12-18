package inc.`fun`.joyride.skydive

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject

/**
 * The Android [TextFieldPort]: one live accessibility node in the target
 * window, plus the clipboard and the cloud editor as fallbacks.
 *
 * The clipboard is only ever written for a non-password field — the
 * [TextEntry] chain refuses passwords before any method runs, and
 * [paste] re-checks here, because a typed password must never sit on the
 * shared clipboard.
 */
internal class LiveTextField(
    private val ax: SkydiveWindows,
    private val owner: SkydiveForeground,
    private val node: AccessibilityNodeInfo,
    private val observedPassword: Boolean,
) : TextFieldPort {
    override val password: Boolean
        get() = observedPassword || node.isPassword

    override fun focus(): Boolean {
        if (node.isFocused) return true
        if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return true
        if (node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return false
    }

    override fun existingText(): String =
        if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

    override fun currentText(): String? =
        if (node.refresh()) node.text?.toString() else null

    override fun setText(fullText: String): Boolean =
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fullText)
        })

    override fun paste(text: String): Boolean {
        if (password) return false
        val clipboard = ax.getSystemService(ClipboardManager::class.java) ?: return false
        return runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("Rusty", text))
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
    }

    override suspend fun editorCommit(text: String): Boolean =
        suspendCancellableCoroutine { cont ->
            val params = JSONObject()
                .put("input_window", owner.generation)
                .put("text", text)
            owner.dispatch("type_text", params) { ok ->
                if (cont.isActive) cont.resume(ok)
            }
        }
}
