package app.meetingcatcher.parser

import java.time.LocalDateTime

/** How a template's events reach the calendar. */
enum class Mode { ASK, AUTO }

/** One appointment MeetingCatcher put in the calendar (the ledger is the source of truth). */
data class LedgerEntry(
    val identity: String,
    val eventId: Long,
    val sender: String,
    val subject: String?,
    val start: LocalDateTime,
    val status: Status,
) {
    enum class Status { ACTIVE, CANCELLED, UNDONE }
}

/** What to do with a parsed candidate. `ask` means the user confirms in a notification first. */
sealed interface Action {
    data class Insert(val candidate: Candidate, val ask: Boolean, val why: String) : Action
    /**
     * [explicit]: the message says it is a new time ("flyttet", "ny tid"). Otherwise it is a new
     * booking for someone who already has an upcoming appointment with the sender: in real dentist history
     * that was always a rebooking, but two real appointments are possible, so it is always asked.
     */
    data class Move(val from: LedgerEntry, val candidate: Candidate, val ask: Boolean, val explicit: Boolean = true) : Action
    data class Delete(val entry: LedgerEntry, val candidate: Candidate, val ask: Boolean) : Action
    data class Duplicate(val entry: LedgerEntry) : Action
    data class Skip(val reason: String) : Action
}

/**
 * Pure decision logic, separate from Android so it is testable:
 * - reminders of a known appointment never create a second event;
 * - a reschedule moves the existing event (always asked);
 * - a new booking for a person who already has an upcoming one with the sender asks to replace it;
 * - a cancellation removes it (asked unless the template is automatic);
 * - anything with a warning is asked even on automatic templates;
 * - an appointment the user undid is never re-added.
 */
object Policy {
    fun decide(c: Candidate, mode: Mode, ledger: List<LedgerEntry>, now: LocalDateTime): Action {
        val same = ledger.firstOrNull { it.identity == c.identity }
        // A guessed year within the next ~300 days is normal ("22. august"); every other warning asks.
        val warned = (c.warnings - Warning.YEAR_INFERRED).isNotEmpty()
        return when (c.kind) {
            Kind.IGNORE -> Action.Skip("ignored")
            Kind.CANCEL -> when {
                same?.status == LedgerEntry.Status.ACTIVE -> Action.Delete(same, c, ask = mode == Mode.ASK || warned)
                else -> Action.Skip("cancellation of an appointment that is not in the calendar")
            }
            Kind.UPDATE -> when {
                same?.status == LedgerEntry.Status.ACTIVE -> Action.Duplicate(same)
                c.end <= now -> Action.Skip("in the past")
                else -> previous(c, ledger, now)?.let { Action.Move(it, c, ask = true) }
                    ?: Action.Insert(c, ask = true, why = "new time for an appointment not in the calendar")
            }
            Kind.CREATE, Kind.REMINDER -> when {
                same?.status == LedgerEntry.Status.ACTIVE -> Action.Duplicate(same)
                same?.status == LedgerEntry.Status.UNDONE -> Action.Skip("you removed or ignored this appointment before")
                c.end <= now -> Action.Skip("in the past")
                same == null -> rebooking(c, ledger, now)?.let { Action.Move(it, c, ask = true, explicit = false) }
                    ?: insertOrAsk(c, mode, warned)
                else -> insertOrAsk(c, mode, warned)
            }
        }
    }

    private fun insertOrAsk(c: Candidate, mode: Mode, warned: Boolean): Action = when {
        warned -> Action.Insert(c, ask = true, why = "check: " + (c.warnings - Warning.YEAR_INFERRED).joinToString { it.label })
        else -> Action.Insert(c, ask = mode == Mode.ASK, why = if (mode == Mode.ASK) "template asks first" else "automatic")
    }

    /**
     * An implicit rebooking: same sender and same named person, the old one still strictly in the
     * future (a booking made right after a visit is a new appointment, not a move). Needs a subject:
     * two taxi trips without a name are simply two trips.
     */
    fun rebooking(c: Candidate, ledger: List<LedgerEntry>, now: LocalDateTime): LedgerEntry? {
        // All-day series (pickups) repeat on purpose; and "for <Street>" is not a person.
        if (c.allDay || Identity.firstName(c.subject).isEmpty()) return null
        return ledger.filter {
            it.status == LedgerEntry.Status.ACTIVE && it.start > now && it.start != c.start &&
                normalizeSender(it.sender) == normalizeSender(c.source) &&
                Identity.firstName(it.subject) == Identity.firstName(c.subject)
        }.minByOrNull { kotlin.math.abs(java.time.Duration.between(it.start, c.start).toMinutes()) }
    }

    /**
     * Setup: replays a sender's history in arrival order against a scratch ledger and returns what
     * is still booked and upcoming. Cancelled appointments drop out; a reschedule replaces the old time.
     */
    fun <M : Any> replay(events: List<Pair<M, Candidate>>, now: LocalDateTime): List<Pair<M, Candidate>> {
        val ledger = linkedMapOf<String, Pair<LedgerEntry, Pair<M, Candidate>>>()
        fun active(c: Candidate) = LedgerEntry(c.identity, -1, c.source, c.subject, c.start, LedgerEntry.Status.ACTIVE)
        for ((m, c) in events) {
            when (val a = decide(c, Mode.AUTO, ledger.values.map { it.first }, now)) {
                is Action.Insert -> ledger[c.identity] = active(c) to (m to c)
                // An implicit rebooking may be a second real visit: keep both rather than lose one.
                is Action.Move -> { if (a.explicit) ledger.remove(a.from.identity); ledger[c.identity] = active(c) to (m to c) }
                is Action.Delete -> ledger.remove(a.entry.identity)
                is Action.Duplicate, is Action.Skip -> Unit
            }
        }
        return ledger.values.map { it.second }.sortedBy { it.second.start }
    }

    /** The upcoming appointment a reschedule refers to: same sender and person, nearest in time. */
    fun previous(c: Candidate, ledger: List<LedgerEntry>, now: LocalDateTime): LedgerEntry? {
        return ledger.filter {
            it.status == LedgerEntry.Status.ACTIVE && it.start >= now.minusHours(1) &&
                normalizeSender(it.sender) == normalizeSender(c.source) &&
                Identity.firstName(it.subject) == Identity.firstName(c.subject)
        }.minByOrNull { kotlin.math.abs(java.time.Duration.between(it.start, c.start).toMinutes()) }
    }
}

val Warning.label: String
    get() = when (this) {
        Warning.YEAR_INFERRED -> "year guessed"
        Warning.YEAR_FAR_AHEAD -> "date far ahead"
        Warning.WEEKDAY_MISMATCH -> "weekday does not match date"
        Warning.ALTERNATIVES -> "several dates offered"
        Warning.TIME_ONLY -> "no date, assumed message day"
        Warning.WEEKDAY_ONLY -> "only a weekday"
        Warning.LOOSE_PAIRING -> "date and time were far apart"
    }
