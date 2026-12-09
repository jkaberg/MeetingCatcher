package app.meetingcatcher.parser

import java.time.LocalDateTime
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class EngineTest {
    private val received = ZonedDateTime.parse("2026-10-19T09:00:00+02:00[Europe/Oslo]")
    private val dentist = Rule(id = "dent", source = "Tannklinikk", title = "Tannlege: {subject}", durationMinutes = 30)
    private val engine = Engine(listOf(dentist))

    private fun event(body: String, sender: String = "Tannklinikk") =
        assertIs<Outcome.Event>(engine.process(SmsMessage(sender, body, received))).candidate

    private val booking = "Hei. Vi har satt av tid hos Tannpleier Kari Berg for Ola Nordmann Hansen, Man 26.10.2026 Kl. 14:25. Ved endringer, kontakt oss."
    private val reminder = "Vi minner om timeavtale for Ola Nordmann hos oss Man 26.10.2026 Kl. 14:25. Voksne belastes kr 800 ved avbestilling senere enn 24 timer."

    @Test fun `booking becomes a 30 minute event with title from subject`() {
        val e = event(booking)
        assertEquals(Kind.CREATE, e.kind)
        assertEquals(LocalDateTime.parse("2026-10-26T14:25"), e.start)
        assertEquals(LocalDateTime.parse("2026-10-26T14:55"), e.end)
        assertEquals("Tannlege: Ola Nordmann Hansen", e.title)
    }

    @Test fun `booking and reminder share one identity despite full vs short name`() {
        val a = event(booking); val b = event(reminder)
        assertEquals(Kind.REMINDER, b.kind)
        assertEquals(a.identity, b.identity)
    }

    @Test fun `different child at the same time is a different event`() =
        assertNotEquals(event(booking).identity, event(booking.replace("Ola Nordmann Hansen", "Per Nordmann")).identity)

    @Test fun `fee boilerplate does not count as a cancellation`() = assertEquals(Kind.REMINDER, event(reminder).kind)

    @Test fun `reschedule is an update`() = assertEquals(
        Kind.UPDATE,
        event("OBS! Vi har flyttet timen for Ola fordi tannpleier ikke er på jobb. Vi har reservert en NY timeavtale for Ola Nordmann hos oss Man 23.03.2026 Kl. 10:30.").kind,
    )

    @Test fun `cancellation`() = assertEquals(Kind.CANCEL, event("Timen for Ola Nordmann Man 26.10.2026 Kl. 14:25 er avlyst.").kind)

    @Test fun `ignore cue wins`() = assertIs<Outcome.Ignored>(
        Engine(listOf(Rule("w", "+4790000000"))).process(
            SmsMessage("+47 9000 0000", "Bilen er nå ferdig og klar for henting. Verksted åpent man-fre kl. 07.30-17.00.", received),
        ),
    )

    @Test fun `date without time is Almost - not an event`() = assertIs<Outcome.Almost>(
        engine.process(SmsMessage("Tannklinikk", "Vi minner om timeavtale for Ola 26.10.2026.", received)),
    )

    @Test fun `unknown sender is ignored entirely`() =
        assertEquals(Outcome.NoMatch, engine.process(SmsMessage("Nordea", booking, received)))

    @Test fun `mustContain narrows a sender to one kind of message`() {
        val e = Engine(listOf(Rule("h", "Helsenorge", mustContain = listOf("husk"))))
        assertEquals(Outcome.NoMatch, e.process(SmsMessage("Helsenorge", "Ola har fått time hos X 13.05.2026, kl. 09:50.", received)))
        assertIs<Outcome.Event>(e.process(SmsMessage("Helsenorge", "Husk Ola sin time hos X 13.05.2026, kl. 09:50.", received)))
    }

    @Test fun `event times are Oslo wall clock on both sides of DST`() {
        val winter = event("Vi minner om timeavtale for Ola Man 26.10.2026 Kl. 14:25.") // after DST ends 25 Oct
        assertEquals("+01:00", winter.startZoned.offset.id)
        val summer = event("Vi minner om timeavtale for Ola Fre 23.10.2026 Kl. 14:25.")
        assertEquals("+02:00", summer.startZoned.offset.id)
        assertEquals(14, winter.startZoned.hour); assertEquals(14, summer.startZoned.hour)
    }

    @Test fun `subject and location extractors`() {
        assertEquals("Per", Extractors.subject("Husk Per sin time hos ST. EKSEMPEL HOSPITAL HF 06.03.2026, kl. 13:50."))
        assertEquals("ST. EKSEMPEL HOSPITAL HF", Extractors.location("Husk Per sin time hos ST. EKSEMPEL HOSPITAL HF 06.03.2026, kl. 13:50."))
        assertEquals("AB12345", Extractors.subject("Timebekreftelse hos Bil - Regnr: AB12345 Vi bekrefter"))
        assertEquals("EKSEMPELVEGEN 6 7037 TRONDHEIM", Extractors.location("Trøndertaxi bekrefter flytaxi fra: EKSEMPELVEGEN 6 7037 TRONDHEIM. Beregnet hentetidspunkt er:"))
    }
}
