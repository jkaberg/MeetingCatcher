package app.meetingcatcher.parser

/**
 * Learns and applies the cue text in front of a field. Adjust lets the user tap the span of a
 * field in one example message; we keep only the 1–2 short cue words right before it
 * ("Regnr:", "hentetidspunkt er:"), never names, numbers or boilerplate, so the rule keeps
 * working when names, dates and footers change.
 */
object FieldAnchors {
    private val TOKEN = Regex("\\S+")

    /**
     * Cue before [spanStart] in [text] (normalised), or null when there is no usable cue.
     * Skips tokens with digits; stops at a capitalised word unless it ends like a label ("Regnr:", "Kl.").
     */
    fun learn(text: String, spanStart: Int): String? {
        val before = TOKEN.findAll(text.substring(0, spanStart)).toList().asReversed()
        val picked = mutableListOf<String>()
        for (t in before) {
            val w = t.value
            if (w.any(Char::isDigit) || w.none(Char::isLetter)) break // numbers, "-", "/" end the cue
            val label = w.endsWith(":") || w.endsWith(".")
            val capitalised = w.first().isUpperCase() && w.any(Char::isLowerCase)
            if (capitalised && !label) {
                // Could be a name or sentence start: fine as the outermost word, never past it.
                if (picked.isEmpty()) break
                picked.add(0, w)
                break
            }
            picked.add(0, w)
            if (picked.size == 2) break
        }
        return picked.joinToString(" ").takeIf { it.length >= 2 }
    }

    /** What follows a span ("." + next word, e.g. ". Beregnet"), so a location knows where to stop. */
    fun learnUntil(text: String, spanEnd: Int): String? {
        if (spanEnd >= text.length) return null
        val m = Regex("^[\\s]*([.,;:]?\\s*[\\p{L}]+)").find(text.substring(spanEnd)) ?: return null
        return m.groupValues[1].takeIf { it.length >= 2 }
    }

    /**
     * The Advanced view: the learned cues as one editable regex with named groups, in the order
     * they appear in [example]. Only cues present in the example are included.
     */
    fun toRegex(rule: Rule, example: String): String? {
        val q = { s: String -> Regex.escape(s) }
        val parts = listOfNotNull(
            rule.whenAfter?.let { it to "${q(it)}\\s*(?<when>\\S+)" },
            rule.whoAfter?.let { it to "${q(it)}\\s*(?<who>\\S+(?:\\s\\S+){0,${(rule.whoWords - 1).coerceAtLeast(0)}})" },
            rule.whereAfter?.let { a ->
                a to (q(a) + "\\s*(?<where>" + (rule.whereUntil?.let { ".+?)(?=${q(it)})" } ?: "[^.,;]+)"))
            },
        ).mapNotNull { (anchor, rx) -> example.indexOf(anchor, ignoreCase = true).takeIf { it >= 0 }?.let { it to rx } }
            .sortedBy { it.first }.map { it.second }
        // Two cues may be identical (who and where after "fra:"); a group name must appear once per cue.
        if (parts.isEmpty()) return null
        return mergeSameAnchor(parts).joinToString(".*?")
    }

    private fun mergeSameAnchor(parts: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (p in parts) {
            val anchor = p.substringBefore("\\s*(?<")
            val prev = out.lastOrNull()
            if (prev != null && prev.substringBefore("\\s*(?<") == anchor) {
                // Same cue: nest the shorter group inside a lookahead so both capture from one position.
                out[out.size - 1] = "$anchor(?=\\s*${p.substringAfter(anchor).removePrefix("\\s*")})\\s*" + prev.substringAfter(anchor).removePrefix("\\s*")
            } else out += p
        }
        return out
    }

    /** Up to [words] words after [anchor], stopping at sentence punctuation. */
    fun after(text: String, anchor: String, words: Int): String? {
        val i = text.indexOf(anchor, ignoreCase = true).takeIf { it >= 0 } ?: return null
        val rest = text.substring(i + anchor.length).trimStart()
        val clause = rest.split(Regex("[,;!?]|\\.(\\s|$)")).first()
        return clause.split(' ').filter { it.isNotBlank() }.take(words).joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    /** Text between [anchor] and [until] (or the end of the sentence). */
    fun between(text: String, anchor: String, until: String?): String? {
        val i = text.indexOf(anchor, ignoreCase = true).takeIf { it >= 0 } ?: return null
        val from = i + anchor.length
        val end = until?.let { u -> text.indexOf(u, from, ignoreCase = true).takeIf { it >= 0 } }
            ?: Regex("[,;!?]|\\.(\\s|$)").find(text, from)?.range?.first ?: text.length
        return text.substring(from, end).trim().takeIf { it.isNotEmpty() && it.length <= 80 }
    }

    /** Word chips for the Adjust screen: (text, range) with library date/time hits merged into one chip. */
    fun chips(text: String, matches: List<DateTimeMatch>): List<Pair<String, IntRange>> {
        val out = mutableListOf<Pair<String, IntRange>>()
        var i = 0
        val sorted = matches.sortedBy { it.range.first }
        while (i < text.length) {
            val m = sorted.firstOrNull { it.range.first == i }
            if (m != null) {
                out += text.substring(m.range.first, m.range.last + 1) to m.range
                i = m.range.last + 1
                continue
            }
            if (text[i] == ' ') { i++; continue }
            val next = sorted.firstOrNull { it.range.first > i }?.range?.first ?: Int.MAX_VALUE
            var j = i
            while (j < text.length && text[j] != ' ' && j < next) j++
            out += text.substring(i, j) to (i until j)
            i = j
        }
        return out
    }
}
