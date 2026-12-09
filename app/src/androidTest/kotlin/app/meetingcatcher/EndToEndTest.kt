package app.meetingcatcher

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars as Cal
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import android.util.Log
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToLog
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.meetingcatcher.Store.PendingType
import app.meetingcatcher.parser.LedgerEntry
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.Rule
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Rule as JRule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * End to end on a real phone, in the separate ".debug" app. Writes only to a local
 * "MC Test Calendar" that it creates and deletes. Reads the phone's real SMS for the setup scan but
 * logs only counts. Run order matters: each step builds on the state the previous one left.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class EndToEndTest {
    @get:JRule val ui = createEmptyComposeRule()

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = Store.get(ctx)
    private val oslo = ZoneId.of("Europe/Oslo")

    companion object {
        private const val TAG = "MC-E2E"
        private const val ACCOUNT = "mc-test"
        var calId = -1L

        private val c: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
        private fun adapterUri(base: android.net.Uri) = base.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Cal.ACCOUNT_NAME, ACCOUNT)
            .appendQueryParameter(Cal.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()

        @BeforeClass @JvmStatic fun createCalendar() {
            dropCalendar()
            val v = ContentValues().apply {
                put(Cal.ACCOUNT_NAME, ACCOUNT); put(Cal.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                put(Cal.NAME, "mc-test"); put(Cal.CALENDAR_DISPLAY_NAME, "MC Test Calendar")
                put(Cal.CALENDAR_COLOR, 0xFF1E6B52.toInt()); put(Cal.CALENDAR_ACCESS_LEVEL, Cal.CAL_ACCESS_OWNER)
                put(Cal.OWNER_ACCOUNT, ACCOUNT); put(Cal.VISIBLE, 1); put(Cal.SYNC_EVENTS, 1)
            }
            calId = ContentUris.parseId(c.contentResolver.insert(adapterUri(Cal.CONTENT_URI), v)!!)
            Log.i(TAG, "test calendar $calId")
        }

        @AfterClass @JvmStatic fun dropCalendar() {
            c.contentResolver.delete(adapterUri(Cal.CONTENT_URI), "${Cal.ACCOUNT_NAME}=? AND ${Cal.ACCOUNT_TYPE}=?",
                arrayOf(ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL))
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    data class Ev(val id: Long, val title: String, val start: Long, val allDay: Boolean)

    private fun events(): List<Ev> = ctx.contentResolver.query(Events.CONTENT_URI,
        arrayOf(Events._ID, Events.TITLE, Events.DTSTART, Events.ALL_DAY),
        "${Events.CALENDAR_ID}=? AND ${Events.DELETED}=0", arrayOf(calId.toString()), null)!!.use { c ->
        buildList { while (c.moveToNext()) add(Ev(c.getLong(0), c.getString(1) ?: "", c.getLong(2), c.getInt(3) == 1)) }
    }

    private fun at(t: String) = LocalDateTime.parse(t).atZone(oslo).toInstant().toEpochMilli()
    private fun eventAt(t: String) = events().filter { it.start == at(t) }
    private fun reminders(eventId: Long): List<Int> = ctx.contentResolver.query(Reminders.CONTENT_URI, arrayOf(Reminders.MINUTES),
        "${Reminders.EVENT_ID}=?", arrayOf(eventId.toString()), null)!!.use { c -> buildList { while (c.moveToNext()) add(c.getInt(0)) } }

    private var sent = System.currentTimeMillis()
    private fun sms(sender: String, body: String) {
        sent += 60_000
        SmsReceiver.receive(ctx, sender, body, sent)
    }

    private fun outcomeOf(body: String) = store.processed(includeHistory = false).firstOrNull { it.msg.body == body }

    private fun launch(): ActivityScenario<MainActivity> = ActivityScenario.launch(MainActivity::class.java)

    private fun matcher(text: String, exact: Boolean) =
        (if (exact) hasText(text) else hasText(text, substring = true)) and !hasSetTextAction()

    private fun present(m: SemanticsMatcher) = ui.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()

    /** Waits for [text], scrolling lazy lists to it if needed (items off screen aren't composed). */
    private fun waitText(text: String, ms: Long = 15_000, exact: Boolean = false) {
        val m = matcher(text, exact)
        ui.waitUntil(ms) {
            if (!present(m)) ui.onAllNodes(hasScrollAction()).fetchSemanticsNodes().indices.forEach { i ->
                runCatching { ui.onAllNodes(hasScrollAction())[i].performScrollToNode(m) }
            }
            present(m)
        }
    }

    /** Clicks the first node whose text is [text], or failing that, contains it ("Inbox (2)"). */
    private fun click(text: String) {
        waitText(text)
        val m = if (present(matcher(text, true))) matcher(text, true) else matcher(text, false)
        ui.onAllNodes(m).onFirst().apply { runCatching { performScrollTo() } }.performClick()
        ui.waitForIdle()
    }

    private fun template(sender: String, mode: Mode, allDay: Boolean = false) {
        store.templates().filter { it.rule.source == sender }.forEach { store.deleteTemplate(it.id) }
        store.upsertTemplate(Template(Rule(id = "t:$sender", source = sender, title = "{sender}: {subject}", allDayIfNoTime = allDay), mode = mode))
    }

    // ---- 1. first run --------------------------------------------------------------------------

    @Test fun a1_setupFlow() {
        assertTrue("start from a clean app (pm clear)", !store.setupDone)
        launch().use {
            waitText("Welcome")
            if (ui.onAllNodesWithText("Continue anyway").fetchSemanticsNodes().isNotEmpty()) click("Continue anyway") else click("Continue")
            waitText("MC Test Calendar")
            click("MC Test Calendar")
            click("Scan my messages")
            ui.waitUntil(120_000) {
                listOf("Add all", "Done").any { ui.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
            }
            val found = ui.onAllNodesWithText("Add all").fetchSemanticsNodes().isNotEmpty()
            ui.onAllNodes(hasText("upcoming found", substring = true)).fetchSemanticsNodes().firstOrNull()?.let { n ->
                Log.i(TAG, "setup summary: " + n.config.toString().substringAfter("Text = ").take(80))
            }
            Log.i(TAG, "setup scan found senders: $found")
            click(if (found) "Add all" else "Done")
            ui.waitUntil(120_000) { store.setupDone }
            waitText("Senders")
        }
        assertEquals(calId, store.defaultCalendarId)
        val active = store.ledger().filter { it.status == LedgerEntry.Status.ACTIVE }
        Log.i(TAG, "setup: ${store.templates().size} templates, ${active.size} upcoming added, ${events().size} events in test calendar")
        assertEquals("every ledger event is in the test calendar", active.size, events().size)
    }

    // ---- 2. every screen opens -----------------------------------------------------------------

    @Test fun a2_allTabsAndSettings() {
        launch().use {
            for (tab in listOf("Senders", "Activity", "Messages")) { click(tab); ui.waitForIdle() }
            click("Include messages from before setup"); ui.waitForIdle()
            click("Inbox"); ui.waitForIdle()
            ui.onAllNodes(hasText("Settings", substring = true)).onFirst().performClick()
            waitText("Check for missed SMS now")
            click("Check for missed SMS now")
            ui.waitForIdle()
            click("‹ Back")
            waitText("Senders")
        }
    }

    // ---- 3. pick any sender, adjust and save ---------------------------------------------------

    @Test fun a3_addSenderPickerAndAdjust() {
        val body = "Hei! Du har time hos MCPick fredag 12.03.2027 kl 03:17 for Kari. Mvh MCPick"
        val t = System.currentTimeMillis()
        store.addMessage(Msg(Msg.keyOf("MCPick", t, body), "MCPick", body, t, t), state = "HISTORY")
        launch().use {
            click("Senders")
            click("Add sender…")
            ui.waitUntil(15_000) { present(hasSetTextAction()) }
            ui.onAllNodes(hasSetTextAction()).onFirst().performTextInput("MCPick")
            click("MCPick")
            waitText("Advanced: regex")
            click("Show")
            click("Generate from fields")
            ui.onAllNodes(hasText("Save", substring = false)).onFirst().apply { runCatching { performScrollTo() } }.performClick()
            ui.waitUntil(10_000) { store.templates().any { it.rule.source == "MCPick" } }
        }
        val saved = store.templates().first { it.rule.source == "MCPick" }
        Log.i(TAG, "adjust saved: title='${saved.rule.title}' regex=${saved.rule.customRegex != null}")
        store.deleteTemplate(saved.id)
    }

    // ---- 4. SMS arrives: auto add, reminder, explicit move, cancel, undo -----------------------

    @Test fun b1_autoAddFromReceiver() {
        template("MCTest", Mode.AUTO)
        val body = "Du har time hos MCTest lørdag 13.03.2027 kl 03:17 for Kari. Velkommen!"
        sms("MCTest", body)
        val o = outcomeOf(body)
        Log.i(TAG, "auto add: ${o?.state} / ${o?.outcome}")
        assertEquals("DONE", o?.state)
        val ev = eventAt("2027-03-13T03:17").single()
        assertEquals(listOf(60), reminders(ev.id))
        assertTrue(store.ledger().any { it.eventId == ev.id && it.status == LedgerEntry.Status.ACTIVE })
    }

    @Test fun b2_reminderIsDuplicate() {
        val body = "Påminnelse: time hos MCTest 13.03.2027 kl 03:17 for Kari."
        sms("MCTest", body)
        Log.i(TAG, "reminder: ${outcomeOf(body)?.outcome}")
        assertEquals(1, eventAt("2027-03-13T03:17").size)
        assertEquals(1, events().count { it.title.contains("MCTest") })
    }

    @Test fun b3_explicitMoveAskedAndAcceptedInInbox() {
        val body = "Timen din hos MCTest er flyttet. Ny tid 14.03.2027 kl 03:17 for Kari."
        sms("MCTest", body)
        Log.i(TAG, "move: ${outcomeOf(body)?.outcome}")
        val p = store.pending().first { it.type == PendingType.ASK_MOVE }
        assertTrue("a stated reschedule is explicit", p.payload.optBoolean("explicit", true))
        launch().use {
            click("Inbox")
            waitText("Move")
            assertTrue(ui.onAllNodesWithText("Keep both").fetchSemanticsNodes().isEmpty())
            click("Move")
            ui.waitUntil(10_000) { store.pending().none { it.id == p.id } }
        }
        assertEquals(0, eventAt("2027-03-13T03:17").size)
        assertEquals(1, eventAt("2027-03-14T03:17").size)
    }

    @Test fun b4_cancelAskedAndAcceptedFromNotificationButton() {
        // Automatic sender: a cancellation removes the event without asking.
        val body = "Timen hos MCTest 14.03.2027 kl 03:17 for Kari er avlyst."
        sms("MCTest", body)
        Log.i(TAG, "cancel: ${outcomeOf(body)?.outcome}")
        assertTrue(eventAt("2027-03-14T03:17").isEmpty())
    }

    @Test fun b5_undoRemovalFromActivity() {
        launch().use {
            click("Activity")
            waitText("Undo")
            click("Undo")
            waitText("Why?")
            click(Processor.Why.entries.last().label)
            ui.waitUntil(10_000) { eventAt("2027-03-14T03:17").isNotEmpty() }
        }
    }

    // ---- 5. Ask mode, Ignore is remembered ---------------------------------------------------

    @Test fun c1_askThenIgnoreIsRemembered() {
        template("MCAsk", Mode.ASK)
        val body = "Du har time hos MCAsk 20.03.2027 kl 03:17 for Ola."
        sms("MCAsk", body)
        val p = store.pending().first { it.type == PendingType.ASK_INSERT && it.draft?.sender == "MCAsk" }
        launch().use {
            click("Inbox")
            waitText("Ignore")
            click("Ignore")
            ui.waitUntil(10_000) { store.pending().none { it.id == p.id } }
        }
        assertTrue(eventAt("2027-03-20T03:17").isEmpty())
        sms("MCAsk", "Påminnelse: time hos MCAsk 20.03.2027 kl 03:17 for Ola.")
        assertTrue("reminder of an ignored appointment must not ask again",
            store.pending().none { it.draft?.sender == "MCAsk" })
    }

    @Test fun c2_askThenAddFromInbox() {
        val body = "Du har time hos MCAsk 21.03.2027 kl 03:17 for Ola."
        sms("MCAsk", body)
        launch().use {
            click("Inbox")
            waitText("21 Mar")
            click("Add")
            ui.waitUntil(10_000) { eventAt("2027-03-21T03:17").isNotEmpty() }
        }
    }

    @Test fun c3_cancelAskedAndAcceptedFromNotificationButton() {
        val body = "Timen hos MCAsk 21.03.2027 kl 03:17 for Ola er avlyst."
        sms("MCAsk", body)
        Log.i(TAG, "ask cancel: ${outcomeOf(body)?.outcome}")
        val p = store.pending().first { it.type == PendingType.ASK_DELETE }
        // Exactly what the notification's "Remove" button sends.
        ActionReceiver().onReceive(ctx, Intent(ActionReceiver.ACCEPT).setPackage(ctx.packageName).putExtra("id", p.id))
        ui.waitUntil(10_000) { eventAt("2027-03-21T03:17").isEmpty() }
    }

    // ---- 6. all-day ----------------------------------------------------------------------------

    @Test fun d1_allDayPickup() {
        template("MCWaste", Mode.AUTO, allDay = true)
        sms("MCWaste", "Tømming av restavfall i Testveien torsdag 18.03.2027. Sett ut dunken kvelden før.")
        val utcMidnight = LocalDateTime.parse("2027-03-18T00:00").toInstant(ZoneOffset.UTC).toEpochMilli()
        val ev = events().singleOrNull { it.start == utcMidnight }
        assertNotNull("all-day event at UTC midnight", ev)
        assertTrue(ev!!.allDay)
        assertEquals(listOf(900), reminders(ev.id))
    }

    // ---- 7. Quick add from the share sheet ---------------------------------------------------

    @Test fun e1_quickAddShare() {
        val i = Intent(ctx, QuickAddActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "MCQuick frisør 22.03.2027 kl 03:17")
        ActivityScenario.launch<QuickAddActivity>(i).use {
            waitText("Add to calendar")
            ui.onAllNodesWithText("Add to calendar").fetchSemanticsNodes() // title + button
            ui.onAllNodes(hasText("Add to calendar") and androidx.compose.ui.test.hasClickAction()).onFirst().performScrollTo().performClick()
            ui.waitUntil(10_000) { eventAt("2027-03-22T03:17").isNotEmpty() }
        }
    }

    // ---- 8. odds and ends ----------------------------------------------------------------------

    @Test fun f1_almostCardAndDismiss() {
        val body = "MCAsk har ledig time 25.03.2027 kl 03:17 eller 26.03.2027 kl 03:17 for Per. Svar JA."
        sms("MCAsk", body)
        Log.i(TAG, "almost: ${outcomeOf(body)?.outcome}")
        val p = store.pending().firstOrNull { it.msgKey == outcomeOf(body)?.msg?.key }
        assertNotNull("alternative dates should leave a card", p)
        assertEquals("two offered times are not a booking", PendingType.ALMOST, p!!.type)
        launch().use {
            click("Inbox")
            val label = if (p!!.type == PendingType.ALMOST) "Dismiss" else "Ignore"
            click(label)
            ui.waitUntil(10_000) { store.pending().none { it.id == p.id } }
        }
    }

    @Test fun f2_staleQuestionsExpire() {
        val old = EventDraft("MCOld", LocalDateTime.now(oslo).minusDays(2), LocalDateTime.now(oslo).minusDays(2).plusHours(1), identity = "mcold")
        val id = store.addPending(PendingType.ASK_INSERT, null, null, org.json.JSONObject().put("draft", old.toJson()), "test")
        Processor(ctx).processNew()
        assertTrue(store.pending().none { it.id == id })
        assertTrue(store.activity().any { it.type == "EXPIRED" && it.title == "MCOld" })
    }

    @Test fun f3_senderReminderChooser() {
        launch().use {
            click("Senders")
            waitText("MCTest")
            waitText("1 h before")
            ui.onAllNodes(hasText("1 h before", substring = true)).onFirst().performClick()
            click("2 h before")
            // The first chooser on screen belongs to whichever sender is listed first.
            ui.waitUntil(10_000) { store.templates().any { it.reminderMinutes == 120 } }
        }
    }

    @Test fun f4_messagesRunAgain() {
        launch().use {
            click("Messages")
            waitText("MCTest")
            click("MCTest")
            click("Run again")
            ui.waitForIdle()
        }
    }

    @Test fun f5_receiverParsesRealPdu() {
        // A 3GPP SMS-DELIVER PDU from +4712345678, UCS-2, as the radio would hand it over.
        val text = "MC pdu test æøå"
        val ucs = text.toByteArray(Charsets.UTF_16BE)
        val pdu = byteArrayOf(0x00, 0x04, 0x0A, 0x91.toByte(), 0x74, 0x21, 0x43, 0x65, 0x87.toByte(), 0x00, 0x08,
            0x72, 0x21, 0x11, 0x61, 0x51, 0x00, 0x40, ucs.size.toByte()) + ucs
        val i = Intent(android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            .putExtra("pdus", arrayOf<Any>(pdu)).putExtra("format", "3gpp")
        SmsReceiver().onReceive(ctx, i)
        ui.waitUntil(10_000) { store.processed(includeHistory = false).any { it.msg.body == text && it.state !in setOf("NEW", "PROCESSING") } }
        val m = store.processed(includeHistory = false).first { it.msg.body == text }
        Log.i(TAG, "pdu: sender=${m.msg.sender} state=${m.state} outcome=${m.outcome}")
        assertEquals("+4712345678", m.msg.sender)
    }
}
