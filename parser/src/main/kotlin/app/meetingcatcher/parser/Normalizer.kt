package app.meetingcatcher.parser

import java.text.Normalizer as JNormalizer

/**
 * Message text with whitespace collapsed to single spaces (newlines, tabs, NBSP included)
 * and NFC-composed letters. [originalIndex] maps each normalised char back to the input,
 * so the UI can highlight matches in the text the user actually sees.
 */
class NormalizedText private constructor(val text: String, private val originalIndex: IntArray) {

    fun toOriginal(range: IntRange): IntRange =
        originalIndex[range.first]..originalIndex[range.last]

    companion object {
        fun of(input: String): NormalizedText {
            val nfc = JNormalizer.normalize(input, JNormalizer.Form.NFC)
            val sb = StringBuilder(nfc.length)
            val map = IntArray(nfc.length)
            var pendingSpace = -1
            for (i in nfc.indices) {
                val c = nfc[i]
                if (c.isWhitespace() || c == ' ' || c == ' ') {
                    if (pendingSpace < 0 && sb.isNotEmpty()) pendingSpace = i
                    continue
                }
                if (pendingSpace >= 0) {
                    map[sb.length] = pendingSpace
                    sb.append(' ')
                    pendingSpace = -1
                }
                map[sb.length] = i
                sb.append(c)
            }
            return NormalizedText(sb.toString(), map.copyOf(sb.length))
        }
    }
}
