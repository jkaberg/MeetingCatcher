package app.meetingcatcher.parser

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GrammarTest {
    private val ref = LocalDate.of(2026, 10, 20) // a Tuesday

    private fun one(text: String, pairing: Pairing = Pairing.STRICT, r: LocalDate = ref) =
        DateTimeGrammar.find(NormalizedText.of(text).text, r, pairing).first { it.hasTime }

    private fun at(s: String) = LocalDateTime.parse(s)

    @Test fun `weekday abbreviation plus date plus Kl`() =
        assertEquals(at("2026-10-26T14:25"), one("for Ola hos oss Man 26.10.2026 Kl. 14:25. Mvh").start)

    @Test fun `comma kl variant`() =
        assertEquals(at("2026-11-19T10:30"), one("HOSPITAL HF 19.11.2026, kl. 10:30.").start)

    @Test fun `time before date with den`() =
        assertEquals(at("2026-06-18T06:21"), one("Beregnet hentetidspunkt er: Kl. 06:21 den 18.06.2026.").start)

    @Test fun `workshop kl colon with odd spacing`() =
        assertEquals(at("2026-05-19T08:00"), one("time hos oss den 19.05.2026 kl.:  8.00 .").start)

    @Test fun `bare time right after date`() =
        assertEquals(at("2026-09-14T07:00"), one("rødboksen i Eksempelvegen 14.09.2026 07:00 Sett").start)

    @Test fun `time range`() {
        val m = one("i Eksempelvegen 6, 30.09.2026 kl. 09:15-10:30 som du")
        assertEquals(at("2026-09-30T09:15"), m.start); assertEquals(at("2026-09-30T10:30"), m.end)
    }

    @Test fun `fra kl til kl`() {
        val m = one("Den 11.12.2025 fra kl. 01:00 til kl. 06:00 vil det bli utført arbeid")
        assertEquals(at("2025-12-11T01:00"), m.start); assertEquals(at("2025-12-11T06:00"), m.end)
    }

    @Test fun `hour only range after kl`() {
        val m = one("lørdag 22. august kl. 11-14 hos", r = LocalDate.of(2026, 8, 10))
        assertEquals(at("2026-08-22T11:00"), m.start); assertEquals(at("2026-08-22T14:00"), m.end)
    }

    @Test fun `month name without year infers next occurrence`() {
        val m = one("Hentes X, den 4 mai 08:00.", r = LocalDate.of(2026, 4, 28))
        assertEquals(at("2026-05-04T08:00"), m.start)
        assertTrue(Warning.YEAR_INFERRED in m.warnings)
    }

    @Test fun `year inference rolls into next year across new year`() =
        assertEquals(at("2027-01-05T09:00"), one("den 5. januar kl. 09:00", r = LocalDate.of(2026, 12, 20)).start)

    @Test fun `far ahead inferred date is flagged`() =
        assertTrue(Warning.YEAR_FAR_AHEAD in one("den 1. oktober kl. 09:00", r = LocalDate.of(2026, 10, 20)).warnings)

    @Test fun `weekday mismatch is a warning not a failure`() {
        val m = one("Tir 26.10.2026 Kl. 14:25") // 26.10.2026 is a Monday
        assertEquals(at("2026-10-26T14:25"), m.start)
        assertTrue(Warning.WEEKDAY_MISMATCH in m.warnings)
    }

    @Test fun `dd dot MM without year needs kl next to it`() {
        assertEquals(at("2026-11-30T09:00"), one("Når: 30.11, kl. 09:00", r = LocalDate.of(2026, 11, 29)).start)
        assertTrue(DateTimeGrammar.find("Pris 30.11 kr", ref).isEmpty())
    }

    @Test fun `times are not read as dates`() =
        assertTrue(DateTimeGrammar.find("Kan vi ta det 14.30 eller 16.00", ref).none { it.date.monthValue == 30 })

    @Test fun `alternative dates are flagged`() {
        val ms = DateTimeGrammar.find("onsdag 21.10.2026 eller torsdag 22.10.2026 kl. 10:00", ref)
        assertTrue(ms.all { Warning.ALTERNATIVES in it.warnings })
    }

    @Test fun `deadline innen kl is not an appointment time`() =
        assertTrue(DateTimeGrammar.find("Svar innen kl 12 den 22.10.2026", ref).none { it.hasTime })

    @Test fun `phone numbers and prices are ignored`() =
        assertTrue(DateTimeGrammar.find("tlf 74 17 60 10, belastes kr 800 ved uteblivelse", ref).isEmpty())

    @Test fun `relative words resolve against the message day in Oslo - not UTC`() {
        // 23:30 UTC on 20 Oct is 01:30 on 21 Oct in Oslo: "i morgen" is the 22nd.
        val received = ZonedDateTime.parse("2026-10-20T23:30:00Z")
        val m = QuickAdd.extract("Passer det ca 16.00 i morgen?", received).first()
        assertEquals(at("2026-10-22T16:00"), m.start)
    }

    @Test fun `loose pairing across a sentence`() {
        val m = one("I morgen starter skolen kl 11.00. Taxi går kl 09.30.", Pairing.LOOSE)
        assertEquals(at("2026-10-21T11:00"), m.start)
        assertTrue(Warning.LOOSE_PAIRING in m.warnings)
    }

    @Test fun `time only falls back to message day in loose mode only`() {
        assertTrue(DateTimeGrammar.find("middag kl 16.00?", ref).isEmpty())
        val m = one("middag kl 16.00?", Pairing.LOOSE)
        assertEquals(at("2026-10-20T16:00"), m.start)
        assertTrue(Warning.TIME_ONLY in m.warnings)
    }

    @Test fun `weekday with day of month`() =
        assertEquals(at("2026-04-15T14:30"), one("Onsdag 15. kl 14.30?", r = LocalDate.of(2026, 4, 7)).start)

    @Test fun `dialect tida range`() {
        val m = one("i mårra. Kan komme I 10-11 tida", Pairing.LOOSE)
        assertEquals(at("2026-10-21T10:00"), m.start); assertEquals(at("2026-10-21T11:00"), m.end)
    }

    @Test fun `normaliser maps back to original offsets`() {
        val n = NormalizedText.of("Hei\n\n Kl. 14:25")
        assertEquals("Hei Kl. 14:25", n.text)
        assertEquals(6..14, n.toOriginal(4..12))
    }

    @Test fun `invalid dates are skipped`() = assertNull(DateTimeGrammar.find("den 31.02.2026 kl. 10:00", ref).firstOrNull())

    @Test fun `two full date-times joined by eller are alternatives`() {
        val ms = DateTimeGrammar.find(NormalizedText.of("Ledig time 25.03.2027 kl 10:15 eller 26.03.2027 kl 12:00. Svar JA.").text, LocalDate.of(2027, 3, 1))
        assertEquals(2, ms.size)
        assertTrue(ms.all { Warning.ALTERNATIVES in it.warnings })
    }
}
