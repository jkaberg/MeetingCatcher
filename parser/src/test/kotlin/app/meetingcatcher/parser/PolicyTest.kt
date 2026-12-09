package app.meetingcatcher.parser

import java.time.LocalDateTime
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PolicyTest {
    private val rule = Rule("dentist", "Tannklinikk", title = "Tannlege: {subject}", durationMinutes = 30)
    private val engine = Engine(listOf(rule))
    private val now = LocalDateTime.parse("2026-10-01T12:00")
    private val received = ZonedDateTime.parse("2026-10-01T12:00:00+02:00[Europe/Oslo]")

    private fun cand(body: String) = assertIs<Outcome.Event>(engine.process(SmsMessage("Tannklinikk", body, received))).candidate

    private val booking = cand("Hei! Velkommen til time for Per Nordmann Man 26.10.2026 Kl. 14:25 hos Tannklinikken.")
    private fun entry(c: Candidate, status: LedgerEntry.Status = LedgerEntry.Status.ACTIVE) =
        LedgerEntry(c.identity, 7, "Tannklinikk", c.subject, c.start, status)

    @Test fun `new booking is asked in ASK mode and added in AUTO mode`() {
        assertTrue(assertIs<Action.Insert>(Policy.decide(booking, Mode.ASK, emptyList(), now)).ask)
        assertEquals(false, assertIs<Action.Insert>(Policy.decide(booking, Mode.AUTO, emptyList(), now)).ask)
    }

    @Test fun `reminder of a known appointment is a duplicate`() {
        val reminder = cand("Husk Per sin time hos oss 26.10.2026 kl. 14:25.")
        assertEquals(booking.identity, reminder.identity)
        assertIs<Action.Duplicate>(Policy.decide(reminder, Mode.AUTO, listOf(entry(booking)), now))
    }

    @Test fun `undone appointment is never re-added`() {
        assertIs<Action.Skip>(Policy.decide(booking, Mode.AUTO, listOf(entry(booking, LedgerEntry.Status.UNDONE)), now))
    }

    @Test fun `reschedule moves the existing event and always asks`() {
        val moved = cand("Timen for Per er flyttet til Ons 28.10.2026 Kl. 09:00.")
        assertEquals(Kind.UPDATE, moved.kind)
        val a = assertIs<Action.Move>(Policy.decide(moved, Mode.AUTO, listOf(entry(booking)), now))
        assertEquals(booking.identity, a.from.identity); assertTrue(a.ask)
    }

    @Test fun `cancellation deletes only a known appointment`() {
        val cancel = cand("Timen for Per Man 26.10.2026 Kl. 14:25 er avlyst.")
        assertEquals(Kind.CANCEL, cancel.kind)
        assertEquals(false, assertIs<Action.Delete>(Policy.decide(cancel, Mode.AUTO, listOf(entry(booking)), now)).ask)
        assertIs<Action.Skip>(Policy.decide(cancel, Mode.AUTO, emptyList(), now))
    }

    @Test fun `setup replay drops cancelled and moved appointments`() {
        val reminder = cand("Husk Per sin time hos oss 26.10.2026 kl. 14:25.")
        val moved = cand("Timen for Per er flyttet til Ons 28.10.2026 Kl. 09:00.")
        val other = cand("Hei! Velkommen til time for Nora Nordmann Fre 30.10.2026 Kl. 10:00 hos Tannklinikken.")
        val cancelOther = cand("Timen for Nora Fre 30.10.2026 Kl. 10:00 er avlyst.")
        val history = listOf(booking, reminder, moved, other, cancelOther).mapIndexed { i, c -> i to c }
        val kept = Policy.replay(history, now)
        assertEquals(listOf(LocalDateTime.parse("2026-10-28T09:00")), kept.map { it.second.start })
    }

    @Test fun `past appointments and warnings`() {
        assertIs<Action.Skip>(Policy.decide(booking, Mode.AUTO, emptyList(), LocalDateTime.parse("2026-11-01T00:00")))
        val mismatch = cand("Time for Per Tir 26.10.2026 Kl. 14:25.") // 26.10.2026 is a Monday
        assertTrue(Warning.WEEKDAY_MISMATCH in mismatch.warnings)
        assertTrue(assertIs<Action.Insert>(Policy.decide(mismatch, Mode.AUTO, emptyList(), now)).ask)
    }
}

/** Plays an anonymised dentist history message by message, accepting every proposal. */
class DentistHistoryTest {
    @Test fun `rebookings move the event - so the calendar ends with one entry per real visit`() {
        val cases = Fixtures.load("templated.txt").filter { it.sender == "Tannklinikk" }.sortedBy { it.msg.received }
        val engine = Engine(listOf(Rule("d", "Tannklinikk", title = "Tannlege: {subject}", durationMinutes = 30)))
        val ledger = linkedMapOf<String, LedgerEntry>()
        val moves = mutableListOf<String>()
        for (case in cases) {
            val c = (engine.process(case.msg) as? Outcome.Event)?.candidate ?: continue
            val now = case.msg.received.toLocalDateTime()
            when (val a = Policy.decide(c, Mode.AUTO, ledger.values.toList(), now)) {
                is Action.Insert -> ledger[c.identity] = LedgerEntry(c.identity, 0, c.source, c.subject, c.start, LedgerEntry.Status.ACTIVE)
                is Action.Move -> {
                    assertTrue(a.ask, "moves are always asked")
                    moves += "${case.id}: ${a.from.start} -> ${c.start} (${if (a.explicit) "explicit" else "rebooking"})"
                    // What the user answers: t19 is a second real visit (both got reminders later) -> Keep both.
                    if (case.id != "t19") ledger.remove(a.from.identity)
                    ledger[c.identity] = LedgerEntry(c.identity, 0, c.source, c.subject, c.start, LedgerEntry.Status.ACTIVE)
                }
                is Action.Delete -> ledger.remove(a.entry.identity)
                is Action.Duplicate, is Action.Skip -> Unit
            }
        }
        println(moves.joinToString("\n"))
        assertEquals(
            listOf("t05: 2026-03-20T10:30 -> 2026-03-23T10:30 (explicit)", "t09: 2026-04-24T13:00 -> 2026-05-05T13:10 (rebooking)",
                "t14: 2026-07-03T09:25 -> 2026-08-13T10:30 (rebooking)", "t19: 2026-10-15T08:10 -> 2026-10-26T13:55 (rebooking)"),
            moves,
        )
        assertEquals(
            listOf("2026-01-06T10:15", "2026-03-23T10:30", "2026-05-05T13:10", "2026-08-13T10:30", "2026-09-10T09:00",
                "2026-10-15T08:10", "2026-10-26T13:55", "2026-10-26T14:25"),
            ledger.values.map { it.start.toString() }.sorted(),
        )
    }
}
