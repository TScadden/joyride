package inc.`fun`.joyride.skydive

/**
 * The wake word is "Rusty" (Tyson, Dec 18, 2026). Detection itself runs
 * in sherpa-onnx's KeywordSpotter with the BPE keyword line for this
 * model's vocabulary — "▁RU S TY", produced by the model's own
 * sentencepiece tokenizer and verified against the model's shipped
 * keywords.txt examples (see VoiceStore). This object holds the pure
 * text helpers around it: stripping a spoken wake word out of a command
 * transcript, and the fallback transcript matcher used if the spotter is
 * unavailable. A spoken wake word is NOT authentication and never
 * unlocks anything (settled rule, SCOPE decision log).
 */
object WakeWord {
    /** The exact BPE token line the gigaspeech KWS model spots. */
    const val KEYWORD_LINE = "▁RU S TY"

    private val WORD = Regex("(?i)(?<![a-z])rusty(?![a-z])")
    private val LEADING = Regex(
        "^(?:hey|ok|okay)?\\s*(?<![a-z])rusty(?![a-z])[\\s,!:]*", RegexOption.IGNORE_CASE)

    /** True when [text] contains "rusty" as a whole word. */
    fun heard(text: String): Boolean = WORD.containsMatchIn(text)

    /**
     * Remove a leading wake phrase ("Rusty, …", "Hey Rusty …") from a
     * command transcript. Text without a leading wake word is returned
     * unchanged.
     */
    fun strip(text: String): String {
        val trimmed = text.trim()
        val match = LEADING.find(trimmed) ?: return text
        return trimmed.substring(match.range.last + 1).trim()
    }

    /** What follows the wake word in the same breath, if anything. */
    fun remainder(text: String): String? {
        val match = WORD.find(text) ?: return null
        return text.substring(match.range.last + 1).trim().trimStart(',', '!', ':', ' ')
    }
}
