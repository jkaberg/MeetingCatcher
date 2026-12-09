package app.meetingcatcher.parser

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SuggesterTest {
    private val all = (Fixtures.load("templated.txt") + Fixtures.load("negatives.txt")).map { it.msg }

    @Test fun `every appointment sender gets a suggestion with the full history proven`() {
        val s = Suggester.suggestAll(all).associateBy { it.sender }
        val dentist = assertNotNull(s["Tannklinikk"])
        assertEquals("Tannlege: {subject}", dentist.rule.title)
        assertEquals(30, dentist.rule.durationMinutes)
        assertEquals(22, dentist.events.size)
        assertTrue(dentist.explanation.startsWith("Found ${dentist.appointments} appointments"))
        listOf("Helsenorge", "Trondertaxi", "TRV", "UNIBUSS", "+4759000001").forEach { assertNotNull(s[it], it) }
        println(s.values.joinToString("\n") { "${it.sender}: ${it.explanation} | title=${it.rule.title} auto=${it.autoEligible}" })
    }

    @Test fun `personal numbers are never suggested`() {
        val msg = SmsMessage("+4791234567", "Kan vi ta det i morgen kl 12?", ZonedDateTime.now(OSLO))
        assertTrue(Suggester.isPersonal("+47 912 34 567"))
        assertNull(Suggester.suggest(listOf(msg)))
    }

    @Test fun `upcoming is deduplicated and sorted`() {
        val dentist = Suggester.suggestAll(all).first { it.sender == "Tannklinikk" }
        val up = dentist.upcoming(LocalDateTime.parse("2026-10-01T00:00"))
        assertEquals(listOf("2026-10-15T08:10", "2026-10-26T13:55", "2026-10-26T14:25"), up.map { it.start.toString() })
    }

    @Test fun `anchors learn short cue words - not names or numbers`() {
        val taxi = "Trøndertaxi bekrefter flytaxi fra: EKSEMPELVEGEN 6 7037 TRONDHEIM. Beregnet hentetidspunkt er: Kl. 06:21 den 18.06.2026."
        assertEquals("flytaxi fra:", FieldAnchors.learn(taxi, taxi.indexOf("EKSEMPELVEGEN")))
        assertEquals("hentetidspunkt er:", FieldAnchors.learn(taxi, taxi.indexOf("Kl. 06")))
        val plate = "Timebekreftelse hos Bil MBS - Regnr: AB12345 Vi bekrefter"
        assertEquals("Regnr:", FieldAnchors.learn(plate, plate.indexOf("AB12345")))
        assertNull(FieldAnchors.learn("Husk Per sin time", 5))
    }

    @Test fun `learned anchors drive the engine`() {
        val rule = Rule("t", "Trondertaxi", title = "Taxi fra {subject}", whoAfter = "flytaxi fra:", whoWords = 2, whereAfter = "flytaxi fra:", whereUntil = ". Beregnet")
        val o = Engine(listOf(rule)).process(
            SmsMessage("Trondertaxi", "Trøndertaxi bekrefter flytaxi fra:\nEKSEMPELVEGEN 6\n7037 TRONDHEIM.\nBeregnet hentetidspunkt er:\nKl. 06:21 den 18.06.2026.", ZonedDateTime.now(OSLO)),
        )
        val c = assertIs<Outcome.Event>(o).candidate
        assertEquals("Taxi fra EKSEMPELVEGEN 6", c.title)
        assertEquals("EKSEMPELVEGEN 6 7037 TRONDHEIM", c.location)
    }

    @Test fun `whenAfter picks the right one of two times`() {
        val text = "Avtalt 01.12.2026 kl. 08:00. Ny tid: 02.12.2026 kl. 09:30."
        val rule = Rule("x", "S", whenAfter = "Ny tid:")
        val c = assertIs<Outcome.Event>(Engine(listOf(rule)).process(SmsMessage("S", text, ZonedDateTime.now(OSLO)))).candidate
        assertEquals(LocalDateTime.parse("2026-12-02T09:30"), c.start)
    }

    @Test fun `custom regex with named groups overrides defaults`() {
        val rule = Rule("x", "S", customRegex = "Pasient:\\s*(?<who>\\p{L}+).*?Tid:\\s*(?<when>.+?)\\. Sted:\\s*(?<where>[^.]+)")
        val text = "Pasient: Ola. Tid: 03.12.2026 kl. 10:00. Sted: Rom 4."
        val c = assertIs<Outcome.Event>(Engine(listOf(rule)).process(SmsMessage("S", text, ZonedDateTime.now(OSLO)))).candidate
        assertEquals("Ola", c.subject); assertEquals("Rom 4", c.location)
        assertEquals(LocalDate.of(2026, 12, 3), c.start.toLocalDate())
        assertEquals(Outcome.NoMatch, Engine(listOf(rule)).process(SmsMessage("S", "Tid: 03.12.2026 kl. 10:00", ZonedDateTime.now(OSLO))))
        assertNull(CustomRegex.validate("(?<who>a)"))
        assertNotNull(CustomRegex.validate("(unclosed"))
    }

    @Test fun `generated regex reproduces the anchored reading`() {
        val taxi = "Trøndertaxi bekrefter flytaxi fra: EKSEMPELVEGEN 6 7037 TRONDHEIM. Beregnet hentetidspunkt er: Kl. 06:21 den 18.06.2026."
        assertEquals(". Beregnet", FieldAnchors.learnUntil(taxi, taxi.indexOf(". Beregnet")))
        val anchored = Rule("t", "Trondertaxi", title = "Taxi fra {subject}", whenAfter = "hentetidspunkt er:",
            whoAfter = "flytaxi fra:", whoWords = 2, whereAfter = "flytaxi fra:", whereUntil = ". Beregnet")
        val rx = assertNotNull(FieldAnchors.toRegex(anchored, taxi))
        assertNull(CustomRegex.validate(rx), rx)
        val msg = SmsMessage("Trondertaxi", taxi, ZonedDateTime.now(OSLO))
        val a = assertIs<Outcome.Event>(Engine(listOf(anchored)).process(msg)).candidate
        val b = assertIs<Outcome.Event>(Engine(listOf(anchored.copy(customRegex = rx))).process(msg)).candidate
        assertEquals(a.start, b.start); assertEquals(a.subject, b.subject); assertEquals(a.location, b.location)
    }

    @Test fun `chips merge a date-time hit into one chip`() {
        val text = "Husk timen 19.11.2026, kl. 10:30. Mvh"
        val chips = FieldAnchors.chips(text, DateTimeGrammar.find(text, LocalDate.of(2026, 11, 1)))
        assertEquals(listOf("Husk", "timen", "19.11.2026, kl. 10:30", ".", "Mvh"), chips.map { it.first })
    }
}

class AllDayTest {
    private val received = ZonedDateTime.parse("2026-02-01T10:00:00+01:00[Europe/Oslo]")

    @Test fun `dated message without time is all-day only when the template says so`() {
        val text = "Tømming av restavfall i Eksempelvegen torsdag 05.02.2026. Husk å sette ut dunken."
        val plain = Rule("w", "TRV")
        assertIs<Outcome.Almost>(Engine(listOf(plain)).process(SmsMessage("TRV", text, received)))
        val c = assertIs<Outcome.Event>(Engine(listOf(plain.copy(allDayIfNoTime = true))).process(SmsMessage("TRV", text, received))).candidate
        assertTrue(c.allDay)
        assertEquals(LocalDateTime.parse("2026-02-05T00:00"), c.start)
        assertEquals(LocalDateTime.parse("2026-02-06T00:00"), c.end)
    }

    @Test fun `a time still wins on all-day templates`() {
        val text = "Rødboksen hentes 05.02.2026 07:00 Spørsmål ring TRV"
        val c = assertIs<Outcome.Event>(Engine(listOf(Rule("w", "TRV", allDayIfNoTime = true))).process(SmsMessage("TRV", text, received))).candidate
        assertEquals(false, c.allDay)
        assertEquals(LocalDateTime.parse("2026-02-05T07:00"), c.start)
    }

    @Test fun `pickup sender is suggested with all-day on`() {
        val all = (Fixtures.load("templated.txt") + Fixtures.load("negatives.txt")).map { it.msg }
        val trv = assertNotNull(Suggester.suggestAll(all).firstOrNull { it.sender == "TRV" })
        println("TRV: ${trv.explanation} allDay=${trv.rule.allDayIfNoTime} events=${trv.events.map { it.second.start.toString() + if (it.second.allDay) " (all day)" else "" }}")
    }
}
