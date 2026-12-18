package inc.`fun`.joyride.skydive

/**
 * Verified text entry for the local loop (fix1).
 *
 * Why this exists: Phase 1/2 typed through the cloud editor
 * ([SkydiveEditor.apply]) and nothing else. That editor is a strict gate
 * built for the cloud arrangement — it re-derives its target from the
 * service-level input focus and returns false if ANY of its preconditions
 * fail (focused node found, window match, `isEditable`, sane selection
 * indices, an IME connection on the accessibility service's own input
 * method, …). Fields that are not plain EditTexts — the Pixel Launcher
 * search-session field is the one Tyson hit — trip the gate, the false
 * came back to the session as a silent "interrupted", and the loop
 * re-planned the identical step forever.
 *
 * This layer replaces that single point of failure with a chain of
 * independent mechanisms against a NAMED node, in a fixed order, each
 * verified against the field's actual text before the next is tried:
 *
 * 1. focus the field (ACTION_FOCUS, then ACTION_CLICK),
 * 2. ACTION_SET_TEXT on the node,
 * 3. clipboard + ACTION_PASTE (never on a password field),
 * 4. the pre-existing cloud editor path ([SkydiveEditor] via dispatch).
 *
 * The chain is pure logic over [TextFieldPort] so the ordering and the
 * verification rule run under the JVM unit tests; the Android port is
 * [LiveTextField]. A total failure returns every reason, and the caller
 * ends the step loudly with them — silent retries are the bug being fixed.
 */
interface TextFieldPort {
    /** True when the field is a password field — entry is refused outright. */
    val password: Boolean

    /** Give the field input focus (ACTION_FOCUS, then ACTION_CLICK). */
    fun focus(): Boolean

    /** The text a commit appends to ("" while a hint is showing). */
    fun existingText(): String

    /** The field's current text, or null when it cannot be read back. */
    fun currentText(): String?

    /** ACTION_SET_TEXT with the full replacement text. */
    fun setText(fullText: String): Boolean

    /** Clipboard + ACTION_PASTE of [text] at the cursor. Never for passwords. */
    fun paste(text: String): Boolean

    /** The pre-existing cloud editor path (SkydiveEditor via dispatch). */
    suspend fun editorCommit(text: String): Boolean
}

object TextEntry {
    sealed interface Result {
        data class Ok(val method: String) : Result
        data class Failed(val reasons: List<String>) : Result
        data object PasswordRefused : Result
    }

    suspend fun enter(port: TextFieldPort, text: String): Result {
        if (port.password) return Result.PasswordRefused
        if (text.isEmpty()) return Result.Failed(listOf("nothing to type"))
        val reasons = ArrayList<String>()
        if (!port.focus()) reasons += "focus was not confirmed"
        // 1. Direct set-text on the node, append semantics like commitText.
        if (port.setText(port.existingText() + text)) {
            if (verified(port, text)) return Result.Ok("set_text")
            reasons += "set_text reported success but the text never appeared"
        } else reasons += "set_text refused by the field"
        // 2. Clipboard + paste.
        if (port.paste(text)) {
            if (verified(port, text)) return Result.Ok("paste")
            reasons += "paste reported success but the text never appeared"
        } else reasons += "paste refused by the field"
        // 3. The cloud editor path.
        if (port.editorCommit(text)) {
            if (verified(port, text)) return Result.Ok("editor")
            reasons += "editor reported success but the text never appeared"
        } else reasons += "editor refused the text"
        return Result.Failed(reasons)
    }

    /** Success means the typed text is really in the field afterwards. */
    private fun verified(port: TextFieldPort, text: String): Boolean =
        port.currentText()?.contains(text) == true
}
