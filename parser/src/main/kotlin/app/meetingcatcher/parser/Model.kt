package app.meetingcatcher.parser

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

val OSLO: ZoneId = ZoneId.of("Europe/Oslo")

/** What a message wants done with its appointment. Decided by cue words, see [Cues]. */
enum class Kind { CREATE, REMINDER, UPDATE, CANCEL, IGNORE }

enum class Warning {
    /** Year was not in the text and was inferred from the message time. */
    YEAR_INFERRED,
    /** The inferred date is more than 300 days after the message: probably wrong. */
    YEAR_FAR_AHEAD,
    /** Text says e.g. "Man" but the date is not a Monday. */
    WEEKDAY_MISMATCH,
    /** "onsdag 21 eller torsdag 22": several dates offered, none chosen. */
    ALTERNATIVES,
    /** A time without any date; the message day was assumed (quick add only). */
    TIME_ONLY,
    /** Only a weekday name ("på torsdag"); the next such day was assumed. */
    WEEKDAY_ONLY,
    /** Date and time were not adjacent in the text (quick add only). */
    LOOSE_PAIRING,
}

data class SmsMessage(val sender: String, val body: String, val received: ZonedDateTime)

/**
 * A date with an optional time (range). Times are local Europe/Oslo wall-clock times:
 * never derived from the SMS's UTC offset, so DST changes between message and event are harmless.
 */
data class DateTimeMatch(
    val date: LocalDate,
    val startTime: LocalTime?,
    val endTime: LocalTime?,
    /** Character range in the normalised text, for highlighting. */
    val range: IntRange,
    val patterns: List<String>,
    val warnings: Set<Warning>,
) {
    val hasTime get() = startTime != null
    val start: LocalDateTime get() = date.atTime(startTime ?: LocalTime.MIDNIGHT)
    val end: LocalDateTime?
        get() = endTime?.let { e -> date.atTime(e).let { if (it <= start) it.plusDays(1) else it } }
}

data class Candidate(
    val kind: Kind,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val title: String,
    val subject: String?,
    val location: String?,
    val identity: String,
    val ruleId: String,
    val warnings: Set<Warning>,
    val match: DateTimeMatch,
    /** The template's sender, used to link reschedules to the event they move. */
    val source: String = "",
    /** Date only: start is local midnight, end the next midnight. */
    val allDay: Boolean = false,
) {
    val startZoned: ZonedDateTime get() = start.atZone(OSLO)
    val endZoned: ZonedDateTime get() = end.atZone(OSLO)
}

sealed interface Outcome {
    data class Event(val candidate: Candidate) : Outcome
    /** Looked relevant but could not become an event (e.g. date without time). Shown as "Almost". */
    data class Almost(val ruleId: String, val reason: String, val match: DateTimeMatch?) : Outcome
    data class Ignored(val ruleId: String, val reason: String) : Outcome
    data object NoMatch : Outcome
}
