package app.meetingcatcher.parser

import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * The predefined Norwegian date/time pattern library ("atoms"). [DateTimeGrammar] combines
 * atoms into appointments. Every pattern here is backed by real messages.
 */
internal object Library {
    private val FLAGS = Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or UNICODE_CLASSES

    val WEEKDAYS: Map<String, DayOfWeek> = buildMap {
        listOf(
            DayOfWeek.MONDAY to listOf("mandag", "man"),
            DayOfWeek.TUESDAY to listOf("tirsdag", "tirs", "tir"),
            DayOfWeek.WEDNESDAY to listOf("onsdag", "ons"),
            DayOfWeek.THURSDAY to listOf("torsdag", "tors", "tor"),
            DayOfWeek.FRIDAY to listOf("fredag", "fre"),
            DayOfWeek.SATURDAY to listOf("lørdag", "lør"),
            DayOfWeek.SUNDAY to listOf("søndag", "søn"),
        ).forEach { (d, names) -> names.forEach { put(it, d) } }
    }

    val MONTHS: Map<String, Int> = buildMap {
        listOf(
            "januar" to 1, "jan" to 1, "februar" to 2, "feb" to 2, "mars" to 3, "mar" to 3, "april" to 4,
            "apr" to 4, "mai" to 5, "juni" to 6, "jun" to 6, "juli" to 7, "jul" to 7, "august" to 8, "aug" to 8,
            "september" to 9, "sept" to 9, "sep" to 9, "oktober" to 10, "okt" to 10, "november" to 11,
            "nov" to 11, "desember" to 12, "des" to 12,
        ).forEach { (k, v) -> put(k, v) }
    }

    private fun alt(keys: Collection<String>) = keys.sortedByDescending { it.length }.joinToString("|")
    private val WD = "(?:${alt(WEEKDAYS.keys)})"
    private const val WD_FULL = "(?:mandag|tirsdag|onsdag|torsdag|fredag|lørdag|søndag)"
    private val MON = "(?:${alt(MONTHS.keys)})"
    private const val KL = "(?:klokken|klokka|kl\\.?:?)"
    private const val TIME_LEAD = "(?:\\b(?:fra|mellom|ca\\.?|rundt|ved)\\s+)?"

    // ---- date atoms ----
    /** `26.10.2026`, `Man 26.10.2026`, `torsdag 22.10.2026`, `15.06.26` */
    private val DMY = Pattern.compile("(?:\\b($WD)\\.?,?\\s+)?(?<![\\d.])(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4}|\\d{2})(?!\\d)", FLAGS)

    /** `22. august`, `21 NOV`, `15 jun. 2026`, `Mandag 10. november`, `4 mai` */
    private val DMONTH = Pattern.compile(
        "(?:\\b($WD)\\.?,?\\s+)?(?<![\\d.])(\\d{1,2})\\.?\\s*($MON)\\.?(?:\\s+(\\d{4}))?(?![\\p{L}])", FLAGS,
    )

    /** `Onsdag 15.` (day of month only). */
    private val WD_D = Pattern.compile("\\b($WD_FULL)\\s+(\\d{1,2})\\.(?!\\d)", FLAGS)

    /** `30.11`, `den 22.10`. Weak without a weekday/"den" prefix: only kept next to a `kl` time. */
    private val DM = Pattern.compile("(?:\\b($WD)\\.?,?\\s+|\\b(den)\\s+)?(?<![\\d.])(\\d{1,2})\\.(\\d{1,2})(?!\\d)(?!\\.\\d)", FLAGS)

    /** `i dag`, `idag`, `i morgen`, `imorgen`, `i kveld`, `i overmorgen`, `i mårra`. */
    private val RELATIVE = Pattern.compile("\\bi\\s?(overmorgen|morgen|dag|kveld|mårr?a|morra)\\b", FLAGS)

    /** `på torsdag`, `onsdag` with no date. */
    private val WEEKDAY_ONLY = Pattern.compile("\\b(?:på\\s+)?($WD_FULL)\\b(?!\\s+\\d)", FLAGS)

    // ---- time atoms ----
    /** `kl. 14:25`, `Kl 8.00`, `kl.:  8.00`, `klokken 06:15`, `kl. 11-14`, `fra kl. 01:00 til kl. 06:00` */
    private val KL_TIME = Pattern.compile(
        "$TIME_LEAD\\b$KL\\s*(\\d{1,2})(?:[:.](\\d{2}))?(?!\\d)" +
            "(?:\\s*(?:-|–|til)\\s*(?:$KL\\s*)?(\\d{1,2})(?:[:.](\\d{2}))?(?!\\d))?",
        FLAGS,
    )

    /** `07:00`, `14.30`, `09:15-10:30` (needs to sit right next to a date to count). */
    private val BARE_TIME = Pattern.compile(
        "(?:\\b(?:ca\\.?|rundt)\\s+)?(?<![\\d.:,])(\\d{1,2})[:.](\\d{2})(?!\\d)(?!\\.\\d)" +
            "(?:\\s*(?:-|–)\\s*(\\d{1,2})[:.](\\d{2})(?!\\d))?",
        FLAGS,
    )

    /** `10-11 tida` (dialect: "around 10 to 11"). */
    private val TIDA = Pattern.compile("\\b(\\d{1,2})\\s*-\\s*(\\d{1,2})\\s*-?\\s*tida\\b", FLAGS)

    private val DEADLINE_BEFORE = Pattern.compile("\\binnen\\s*$", FLAGS)

    fun scan(text: String, ref: LocalDate): List<Atom> {
        val atoms = mutableListOf<Atom>()
        fun each(p: Pattern, f: (Matcher) -> Atom?) {
            val m = p.matcher(text)
            while (m.find()) f(m)?.let(atoms::add)
        }
        each(DMY) { m ->
            val y = m.group(4).toInt().let { if (it < 100) 2000 + it else it }
            date(m, "date.dmy", y, m.group(3).toInt(), m.group(2).toInt(), m.group(1), ref, weak = false)
        }
        each(DMONTH) { m ->
            val month = MONTHS.getValue(m.group(3).lowercase())
            date(m, "date.dmonth", m.group(4)?.toInt(), month, m.group(2).toInt(), m.group(1), ref, weak = false)
        }
        each(DM) { m ->
            val weak = m.group(1) == null && m.group(2) == null
            date(m, "date.dm", null, m.group(4).toInt(), m.group(3).toInt(), m.group(1), ref, weak)
        }
        each(WD_D) { m ->
            val wd = WEEKDAYS.getValue(m.group(1).lowercase())
            val day = m.group(2).toInt()
            var d: LocalDate? = null
            var probe = ref.minusDays(1).withDayOfMonth(1)
            for (i in 0 until 13) {
                val c = runCatching { probe.withDayOfMonth(day) }.getOrNull()
                if (c != null && !c.isBefore(ref.minusDays(1))) { d = c; break }
                probe = probe.plusMonths(1)
            }
            d?.let {
                val w = mutableSetOf(Warning.YEAR_INFERRED)
                if (it.dayOfWeek != wd) w += Warning.WEEKDAY_MISMATCH
                DateAtom(m.start()..<m.end(), "date.wd_d", it, w, weak = false)
            }
        }
        each(RELATIVE) { m ->
            val offset = when (m.group(1).lowercase()) {
                "overmorgen" -> 2L
                "dag", "kveld" -> 0L
                else -> 1L
            }
            DateAtom(m.start()..<m.end(), "date.relative", ref.plusDays(offset), emptySet(), weak = false)
        }
        each(WEEKDAY_ONLY) { m ->
            val wd = WEEKDAYS.getValue(m.group(1).lowercase())
            var d = ref.plusDays(1)
            while (d.dayOfWeek != wd) d = d.plusDays(1)
            DateAtom(m.start()..<m.end(), "date.weekday", d, setOf(Warning.WEEKDAY_ONLY), weak = false)
        }
        each(KL_TIME) { m ->
            time(m, "time.kl", m.group(1), m.group(2), m.group(3), m.group(4), bare = false, text)
        }
        each(BARE_TIME) { m ->
            time(m, "time.bare", m.group(1), m.group(2), m.group(3), m.group(4), bare = true, text)
        }
        each(TIDA) { m -> time(m, "time.tida", m.group(1), null, m.group(2), null, bare = false, text) }
        return resolveOverlaps(atoms)
    }

    /** Longest match wins; on equal length a `kl` time beats a date, which beats a bare time, which beats a weak date. */
    private fun resolveOverlaps(atoms: List<Atom>): List<Atom> {
        val accepted = mutableListOf<Atom>()
        for (a in atoms.sortedWith(compareByDescending<Atom> { it.length }.thenBy { it.priority })) {
            if (accepted.none { it.range.first <= a.range.last && a.range.first <= it.range.last }) accepted += a
        }
        return accepted.sortedBy { it.range.first }
    }

    private fun date(
        m: Matcher, id: String, year: Int?, month: Int, day: Int, weekday: String?, ref: LocalDate, weak: Boolean,
    ): DateAtom? {
        if (month !in 1..12 || day !in 1..31) return null
        val warnings = mutableSetOf<Warning>()
        val d = try {
            if (year != null) LocalDate.of(year, month, day) else inferYear(month, day, ref, warnings)
        } catch (e: DateTimeException) {
            return null
        }
        if (weekday != null && WEEKDAYS[weekday.lowercase()] != d.dayOfWeek) warnings += Warning.WEEKDAY_MISMATCH
        return DateAtom(m.start()..<m.end(), id, d, warnings, weak)
    }

    /** First occurrence on or after (message day - 1). Message day, not "now", so backfill == live. */
    fun inferYear(month: Int, day: Int, ref: LocalDate, warnings: MutableSet<Warning>): LocalDate {
        warnings += Warning.YEAR_INFERRED
        val floor = ref.minusDays(1)
        // Up to 8 years ahead covers 29 February; anything else (e.g. 30.02) is not a date.
        for (y in ref.year..ref.year + 8) {
            val d = runCatching { LocalDate.of(y, month, day) }.getOrNull() ?: continue
            if (d.isBefore(floor)) continue
            if (ChronoUnit.DAYS.between(ref, d) > 300) warnings += Warning.YEAR_FAR_AHEAD
            return d
        }
        throw DateTimeException("no valid date for $day.$month")
    }

    private fun time(
        m: Matcher, id: String, h1: String, m1: String?, h2: String?, m2: String?, bare: Boolean, text: String,
    ): TimeAtom? {
        val start = lt(h1, m1) ?: return null
        val end = if (h2 != null) lt(h2, m2) ?: return null else null
        val before = text.substring(maxOf(0, m.start() - 10), m.start())
        if (DEADLINE_BEFORE.matcher(before).find()) return null // "innen kl 12" is a deadline, not an event
        return TimeAtom(m.start()..<m.end(), id, start, end, bare)
    }

    private fun lt(h: String, m: String?): LocalTime? {
        val hh = h.toInt()
        val mm = m?.toInt() ?: 0
        return if (hh in 0..23 && mm in 0..59) LocalTime.of(hh, mm) else null
    }
}

internal sealed class Atom(val range: IntRange, val pattern: String) {
    val length get() = range.last - range.first + 1
    abstract val priority: Int
}

internal class DateAtom(
    range: IntRange, pattern: String, val date: LocalDate, val warnings: Set<Warning>, val weak: Boolean,
) : Atom(range, pattern) {
    override val priority get() = if (weak) 3 else 1
}

internal class TimeAtom(
    range: IntRange, pattern: String, val start: LocalTime, val end: LocalTime?, val bare: Boolean,
) : Atom(range, pattern) {
    override val priority get() = if (bare) 2 else 0
}
