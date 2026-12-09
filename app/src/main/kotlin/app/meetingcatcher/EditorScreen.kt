package app.meetingcatcher

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.meetingcatcher.parser.OSLO
import app.meetingcatcher.parser.QuickAdd
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private val WHEN_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy 'kl.' HH:mm")
private val DAY_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy")
private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")

/**
 * One editor for Ask → Edit, Almost → Add, and Quick add. "When" is free text read by the same
 * Norwegian grammar as the SMS ("i morgen kl 16", "fredag 10-11"), with its reading shown live.
 */
@Composable
fun EditorScreen(nav: Nav, s: Screen.Editor) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    val calendars by loaded(nav, emptyList()) { Calendars(it).writable() }

    // Quick add without a draft: read the shared text with loose pairing.
    val seedDraft = remember(s) {
        s.draft ?: s.seedText?.takeIf { it.isNotBlank() }?.let { text ->
            val found = QuickAdd.extract(text, ZonedDateTime.now(OSLO))
            (found.firstOrNull { it.hasTime } ?: found.firstOrNull())?.let { m ->
                EventDraft(title = text.lineSequence().first().take(60), start = m.start,
                    end = if (m.hasTime) m.end ?: m.start.plusHours(1) else m.start.plusDays(1),
                    warnings = m.warnings.map { it.name }, excerpt = text.take(500), allDay = !m.hasTime,
                    reminderMinutes = if (m.hasTime) 60 else 900)
            }
        }
    }
    var allDay by remember(s) { mutableStateOf(seedDraft?.allDay ?: false) }
    var title by remember(s) { mutableStateOf(seedDraft?.title ?: "") }
    var whenText by remember(s) { mutableStateOf(seedDraft?.start?.format(if (seedDraft.allDay) DAY_FMT else WHEN_FMT) ?: "") }
    var endText by remember(s) { mutableStateOf(seedDraft?.end?.format(TIME_FMT) ?: "") }
    var location by remember(s) { mutableStateOf(seedDraft?.location ?: "") }
    var reminder by remember(s) { mutableStateOf(if (seedDraft == null) "60" else seedDraft.reminderMinutes?.toString() ?: "") }
    var calendarId by remember(s) { mutableStateOf(seedDraft?.calendarId) }

    val reading = remember(whenText, allDay) {
        QuickAdd.extract(whenText, ZonedDateTime.now(OSLO)).firstOrNull { allDay || it.hasTime }
    }
    val start: LocalDateTime? = if (allDay) reading?.date?.atStartOfDay() else reading?.start
    val end: LocalDateTime? = if (allDay) start?.plusDays(1) else start?.let { st ->
        runCatching { LocalTime.parse(endText.trim().replace('.', ':'), DateTimeFormatter.ofPattern("H:mm")) }.getOrNull()
            ?.let { t -> st.toLocalDate().atTime(t).let { if (it <= st) it.plusDays(1) else it } }
            // An end before the (moved) start would roll to tomorrow: keep the duration instead.
            ?.takeIf { java.time.Duration.between(st, it).toHours() < 12 }
            ?: reading?.end ?: seedDraft?.let { st.plusMinutes(java.time.Duration.between(it.start, it.end).toMinutes()) } ?: st.plusHours(1)
    }

    Page(nav, if (s.pendingId != null) "Check appointment" else "Add to calendar") { pad ->
        Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState())) {
            if (!Health.granted(ctx, Health.CALENDAR)) Text("Calendar permission is missing: open MeetingCatcher → Settings.", color = MaterialTheme.colorScheme.error)
            OutlinedTextField(title, { title = it }, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(whenText, { whenText = it }, label = { Text("When") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                supportingText = {
                    Text(if (start == null) "Not understood. Try \"26.10 kl 14:25\" or \"i morgen kl 16\"" else "→ ${if (allDay) Processor.whenText(EventDraft("", start, start, allDay = true)) else Processor.fmt(start)}" +
                        (reading?.warnings?.takeIf { it.isNotEmpty() }?.let { " · " + Processor.warningsText(it.map { w -> w.name }) } ?: ""))
                },
                isError = start == null && whenText.isNotBlank())
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("All day", modifier = Modifier.weight(1f))
                androidx.compose.material3.Switch(checked = allDay, onCheckedChange = {
                    allDay = it
                    reminder = (if (it) 900 else 60).toString()
                })
            }
            Row {
                if (!allDay) OutlinedTextField(endText, { endText = it }, label = { Text("Ends (HH:mm)") }, modifier = Modifier.weight(1f).padding(end = 8.dp),
                    supportingText = { end?.let { Text("→ ${Processor.fmt(it)}") } })
                OutlinedTextField(reminder, { reminder = it.filter(Char::isDigit) },
                    label = { Text(if (allDay) "Remind (min before midnight)" else "Remind (min before)") },
                    supportingText = { reminder.toIntOrNull()?.let { Text(reminderLabel(it, allDay)) } },
                    modifier = Modifier.weight(1f))
            }
            OutlinedTextField(location, { location = it }, label = { Text("Location") }, modifier = Modifier.fillMaxWidth())
            CalendarChooser(calendars, calendarId, store.defaultCalendarId) { calendarId = it }
            Button(
                enabled = start != null && end != null && title.isNotBlank(),
                modifier = Modifier.padding(top = 8.dp),
                onClick = {
                    val d = (seedDraft ?: EventDraft(title, start!!, end!!)).copy(
                        title = title.trim(), start = start!!, end = end!!, location = location.trim().ifEmpty { null },
                        calendarId = calendarId, reminderMinutes = reminder.toIntOrNull(), allDay = allDay,
                        excerpt = seedDraft?.excerpt ?: s.seedText?.take(500),
                    ).let { if (it.start != seedDraft?.start) it.copy(identity = it.identity?.let { _ -> recomputeIdentity(it) }) else it }
                    scope.work(ctx, nav, after = { nav.back() }) { p ->
                        if (s.pendingId != null) p.accept(s.pendingId, d) else { p.insert(d); "Added: ${d.title}" }
                    }
                },
            ) { Text("Add to calendar") }
            s.seedText?.takeIf { it.isNotBlank() }?.let {
                SectionTitle("Message")
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** A changed time is a different appointment: keep reminders of the new time linked to it. */
private fun recomputeIdentity(d: EventDraft): String =
    app.meetingcatcher.parser.Identity.of(d.sender.orEmpty(), d.start, d.subject)

/** Text selection → "Add to calendar", and the share sheet. Never automatic. */
class QuickAddActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) { setShowWhenLocked(true); setTurnScreenOn(true) }
        val text = intent.getCharSequenceExtra(android.content.Intent.EXTRA_PROCESS_TEXT)?.toString()
            ?: intent.getCharSequenceExtra(android.content.Intent.EXTRA_TEXT)?.toString() ?: ""
        val nav = Nav(Screen.Editor(null, seedText = text)).also { it.finish = ::finish }
        setContent { AppTheme { Root(nav) } }
    }
}
