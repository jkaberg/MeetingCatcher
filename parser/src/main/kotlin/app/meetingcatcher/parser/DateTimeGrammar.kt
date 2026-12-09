package app.meetingcatcher.parser

import java.time.LocalDate
import java.util.regex.Pattern

enum class Pairing {
    /** Templates: a date pairs only with a time right next to it ("26.10.2026 Kl. 14:25", "Kl. 16:55 den 18.06.2026"). */
    STRICT,
    /** Quick add for chats: falls back to the first date + first time, or time-only on the message day. */
    LOOSE,
}

/** Combines [Library] atoms into dated appointments. */
object DateTimeGrammar {
    private val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or UNICODE_CLASSES
    private val GAP_AFTER_DATE = Pattern.compile("^[\\s,.]*(?:\\b(?:den|ved|på)\\b)?[\\s,.]*$", FLAGS)
    private val GAP_BEFORE_DATE = Pattern.compile("^[\\s,]*(?:\\b(?:den|på)\\b)?[\\s,]*$", FLAGS)
    private val GAP_BARE = Pattern.compile("^[\\s,]*$")
    // "12.03 eller 13.03", and with the first date's time in between: "12.03 kl 10:00 eller 13.03 kl 12:00".
    private val GAP_ALTERNATIVE = Pattern.compile(
        "^[\\s,]*(?:(?:kl\\.?|klokken)?\\s*\\d{1,2}[:.]\\d{2}(?:\\s*-\\s*\\d{1,2}[:.]\\d{2})?[\\s,]*)?\\beller\\b[\\s,]*$", FLAGS)
    private const val MAX_GAP_AFTER = 14
    private const val MAX_GAP_BEFORE = 8

    /**
     * All date(+time) appointments in [text] (already normalised), in text order.
     * [ref] is the message's local Oslo date: relative words and missing years resolve against it.
     * In STRICT mode, dates without an adjacent time are returned with `startTime == null`.
     */
    fun find(text: String, ref: LocalDate, pairing: Pairing = Pairing.STRICT): List<DateTimeMatch> {
        val atoms = Library.scan(text, ref)
        val dates = atoms.filterIsInstance<DateAtom>()
        val times = atoms.filterIsInstance<TimeAtom>()
        val used = mutableSetOf<TimeAtom>()
        val alternatives = alternativeDates(text, dates)
        val out = mutableListOf<DateTimeMatch>()

        for (d in dates) {
            val t = timeAfter(text, d, times, used) ?: timeBefore(text, d, times, used)
            if (t == null && d.weak) continue // "30.11" alone is too ambiguous to be a date
            if (t != null && d.weak && t.bare) continue
            t?.let(used::add)
            val warnings = d.warnings.toMutableSet()
            if (d in alternatives) warnings += Warning.ALTERNATIVES
            val range = if (t == null) d.range else minOf(d.range.first, t.range.first)..maxOf(d.range.last, t.range.last)
            out += DateTimeMatch(d.date, t?.start, t?.end, range, listOfNotNull(d.pattern, t?.pattern), warnings)
        }

        if (pairing == Pairing.LOOSE && out.none { it.hasTime }) {
            val free = times.filter { it !in used }
            val firstDate = dates.firstOrNull { !it.weak }
            if (free.isNotEmpty()) {
                val t = free.first()
                out.removeAll { firstDate != null && it.date == firstDate.date && !it.hasTime }
                out.add(
                    0,
                    if (firstDate != null) {
                        DateTimeMatch(
                            firstDate.date, t.start, t.end, t.range, listOf(firstDate.pattern, t.pattern),
                            firstDate.warnings + Warning.LOOSE_PAIRING,
                        )
                    } else {
                        DateTimeMatch(ref, t.start, t.end, t.range, listOf(t.pattern), setOf(Warning.TIME_ONLY))
                    },
                )
            }
        }
        return out.sortedBy { it.range.first }
    }

    private fun timeAfter(text: String, d: DateAtom, times: List<TimeAtom>, used: Set<TimeAtom>): TimeAtom? {
        val t = times.firstOrNull { it.range.first > d.range.last } ?: return null
        if (t in used) return null
        val gap = text.substring(d.range.last + 1, t.range.first)
        if (gap.length > MAX_GAP_AFTER) return null
        return t.takeIf { (if (it.bare) GAP_BARE else GAP_AFTER_DATE).matcher(gap).matches() }
    }

    private fun timeBefore(text: String, d: DateAtom, times: List<TimeAtom>, used: Set<TimeAtom>): TimeAtom? {
        val t = times.lastOrNull { it.range.last < d.range.first } ?: return null
        if (t in used) return null
        val gap = text.substring(t.range.last + 1, d.range.first)
        if (gap.length > MAX_GAP_BEFORE) return null
        return t.takeIf { (if (it.bare) GAP_BARE else GAP_BEFORE_DATE).matcher(gap).matches() }
    }

    /** "onsdag 21 eller torsdag 22": both dates are offers, not an appointment. */
    private fun alternativeDates(text: String, dates: List<DateAtom>): Set<DateAtom> {
        val alt = mutableSetOf<DateAtom>()
        dates.zipWithNext().forEach { (a, b) ->
            if (GAP_ALTERNATIVE.matcher(text.substring(a.range.last + 1, b.range.first)).matches()) {
                alt += a; alt += b
            }
        }
        return alt
    }
}
