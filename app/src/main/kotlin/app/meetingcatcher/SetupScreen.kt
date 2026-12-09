package app.meetingcatcher

import app.meetingcatcher.parser.normalizeSender
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.OSLO
import app.meetingcatcher.parser.Suggester
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

/** First run: checks → calendar → scan with suggestions. Ends with events in the calendar. */
@Composable
fun SetupScreen(nav: Nav) {
    var step by nav.setupStep
    when (step) {
        0 -> SetupChecks(nav) { step = 1 }
        1 -> SetupCalendar(nav) { step = 2 }
        else -> SetupScan(nav)
    }
}

@Composable
private fun SetupChecks(nav: Nav, next: () -> Unit) {
    val problems by loaded(nav, listOf<Health.Check>(Health.Check("", false, true, "", Health.Fix.NONE))) { Health.problems(it) }
    val blocking = problems.filter { it.fix != Health.Fix.PICK_CALENDAR }
    Page(nav, "Welcome", back = false) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState())) {
            Text("MeetingCatcher reads appointment SMS (dentist, doctor, taxi, workshop…) and puts them in your calendar. Messages never leave the phone.")
            SectionTitle("So it keeps working")
            HealthList(nav)
            Button(onClick = next, enabled = blocking.isEmpty(), modifier = Modifier.padding(top = 12.dp)) { Text("Continue") }
            if (blocking.isNotEmpty()) {
                Muted("Fix the ✗ items first. Battery: choose Unrestricted.")
                OutlinedButton(onClick = next) { Text("Continue anyway") }
            }
        }
    }
}

@Composable
private fun SetupCalendar(nav: Nav, next: () -> Unit) {
    val ctx = LocalContext.current
    val store = Store.get(ctx)
    val calendars by loaded(nav, emptyList()) { Calendars(it).writable() }
    var picked by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(calendars) { if (picked == null) picked = store.defaultCalendarId ?: calendars.firstOrNull { it.primary }?.id ?: calendars.firstOrNull()?.id }
    Page(nav, "Default calendar", back = false) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState())) {
            Muted("New appointments go here unless a sender is set to another calendar.")
            CalendarList(calendars, picked) { picked = it }
            Button(onClick = { store.defaultCalendarId = picked; next() }, enabled = picked != null, modifier = Modifier.padding(top = 12.dp)) { Text("Scan my messages") }
        }
    }
}

@Composable
private fun SetupScan(nav: Nav) {
    val ctx = LocalContext.current
    val store = Store.get(ctx)
    val scope = rememberCoroutineScope()
    var suggestions by nav.setupSuggestions
    var review by remember { mutableStateOf(false) }
    val calendars by loaded(nav, emptyList()) { Calendars(it).writable() }
    LaunchedEffect(Unit) {
        if (suggestions != null) return@LaunchedEffect
        suggestions = withContext(Dispatchers.IO) { runCatching { Processor(ctx).scanHistory() }.getOrDefault(emptyList()) }
    }
    fun finish() {
        store.setupDone = true
        Work.schedule(ctx)
        nav.replace(Screen.Home)
    }
    Page(nav, "Your appointment senders", back = false) { pad ->
        val list = suggestions
        if (list == null) {
            Column(Modifier.padding(pad).padding(24.dp)) { CircularProgressIndicator(); Muted("Reading your SMS on the phone…") }
            return@Page
        }
        val now = LocalDateTime.now(OSLO)
        val upcoming = list.sumOf { it.upcoming(now).size }
        LazyColumn(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp)) {
            item {
                Text(
                    if (list.isEmpty()) "No appointment senders found yet. New senders will be suggested in Inbox."
                    else "${list.size} sender${if (list.size == 1) "" else "s"} send appointments. $upcoming upcoming found.",
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 12.dp),
                )
                ButtonsRow {
                    if (list.isNotEmpty() && !review) Button(onClick = {
                        scope.work(ctx, nav, after = ::finish) { p ->
                            val n = list.sumOf { s -> p.turnOn(s, if (s.autoEligible) Mode.AUTO else Mode.ASK, null, addUpcoming = true) }
                            "Watching ${list.size} senders, added $n appointments"
                        }
                    }) { Text("Add all") }
                    if (list.isNotEmpty() && !review) OutlinedButton(onClick = { review = true }) { Text("Review") }
                    if (review || list.isEmpty()) Button(onClick = ::finish) { Text("Done") }
                }
                if (!review && list.isNotEmpty()) Muted("Add all turns every sender on (automatic where the history was clean, otherwise Ask me) and adds the upcoming ones.")
            }
            if (review) items(list.filter { s -> store.templates().none { normalizeSender(it.rule.source) == normalizeSender(s.sender) } }, key = { it.sender }) { s ->
                SuggestionCard(
                    s, calendars, store.defaultCalendarId,
                    onTurnOn = { mode, cal, add ->
                        scope.work(ctx, nav, after = { suggestions = suggestions?.minus(s) }) { p ->
                            val n = p.turnOn(s, mode, cal, add); "${s.sender} on" + if (n > 0) ", added $n" else ""
                        }
                    },
                    onAdjust = { nav.go(Screen.Adjust(Template(s.rule.copy(id = "t:${app.meetingcatcher.parser.normalizeSender(s.sender)}:${System.currentTimeMillis()}")))) },
                    onNotThis = {
                        store.dismissedSenders = store.dismissedSenders + app.meetingcatcher.parser.normalizeSender(s.sender)
                        suggestions = suggestions?.minus(s)
                    },
                )
            }
        }
    }
}
