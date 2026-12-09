package app.meetingcatcher.parser

import java.util.regex.Pattern

/** Who/what an appointment is for, and where. Library extractors, tried in order. */
object Extractors {
    private val U = UNICODE_CLASSES
    private const val CI = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
    private const val NAME = "\\p{Lu}[\\p{L}-]+(?:\\s+\\p{Lu}[\\p{L}-]+){0,3}"

    private val SUBJECT: List<Pattern> = listOf(
        // Case-sensitive "for" so "For at vi skal ..." is not a name.
        Pattern.compile("\\bfor\\s+($NAME)", U),
        Pattern.compile("\\b(\\p{Lu}[\\p{L}-]+)\\s+sin\\s+time\\b", U),
        Pattern.compile("\\bat\\s+(\\p{Lu}[\\p{L}-]+)\\s+har\\s+(?:en\\s+)?time", U),
        Pattern.compile("^(\\p{Lu}[\\p{L}-]+)\\s+har\\s+(?:fått|et|en)\\b", U),
        Pattern.compile("\\breg\\.?\\s*nr\\.?:?\\s*([A-Z]{2}\\s?\\d{4,5})\\b", U or CI),
    )

    private val LOCATION: List<Pattern> = listOf(
        // Taxi pickup: "fra: <ADDRESS LINES> Beregnet ..."
        Pattern.compile("\\bfra:\\s*(.+?)\\.?\\s+Beregnet\\b", U),
        // "hos ST. EKSEMPEL HOSPITAL HF 19.11.2026": stop at the date, a comma or " for ".
        Pattern.compile("\\bhos\\s+(?!oss\\b)(.+?)(?=\\s+(?:\\p{L}{3}\\s+)?\\d{1,2}\\.\\d|\\s*,|\\s+for\\s|\\s*$)", U),
        Pattern.compile(
            "\\bi\\s+(\\p{Lu}[\\p{L}]*(?:vegen|veien|gata|gate|vei|veg|vegen)\\s+\\d+\\s?[a-zA-Z]?)\\b", U,
        ),
    )

    fun subject(text: String): String? = firstGroup(SUBJECT, text)

    fun location(text: String): String? = firstGroup(LOCATION, text)?.takeIf { it.length <= 80 }

    private fun firstGroup(ps: List<Pattern>, text: String): String? {
        for (p in ps) {
            val m = p.matcher(text)
            if (m.find()) return m.group(1).trim()
        }
        return null
    }
}
