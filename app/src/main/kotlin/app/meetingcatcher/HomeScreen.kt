package app.meetingcatcher

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.meetingcatcher.Store.PendingType
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.Suggester
import app.meetingcatcher.parser.normalizeSender
import java.text.DateFormat
import java.util.Date

@Composable
fun HomeScreen(nav: Nav) {
    val ctx = LocalContext.current
    val tab = nav.homeTab.intValue
    val problems by loaded(nav, emptyList()) { Health.problems(it) }
    val pendingCount by loaded(nav, 0) { Store.get(it).pending().size }
    Page(
        nav, "MeetingCatcher", back = false,
        actions = { TextButton(onClick = { nav.go(Screen.Settings) }) { Text(if (problems.isEmpty()) "Settings" else "Settings ⚠") } },
        bottom = {
            NavigationBar {
                listOf("Inbox" + if (pendingCount > 0) " ($pendingCount)" else "", "Senders", "Activity", "Messages").forEachIndexed { i, label ->
                    NavigationBarItem(selected = tab == i, onClick = { nav.homeTab.intValue = i }, icon = {}, label = { Text(label) })
                }
            }
        },
        fab = { if (tab == 0) ExtendedFloatingActionButton(onClick = { nav.go(Screen.Editor(null, seedText = "")) }) { Text("Quick add") } },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (problems.isNotEmpty()) CardBox(Modifier.padding(horizontal = 12.dp).clickable { nav.go(Screen.Settings) }) {
                Text("⚠ ${problems.first().title}", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                Muted("SMS may be missed. Tap to fix in Settings.")
            }
            when (tab) {
                0 -> InboxTab(nav)
                1 -> SendersTab(nav)
                2 -> ActivityTab(nav)
                else -> MessagesTab(nav)
            }
        }
    }
}

// ---- Inbox: things that need you ---------------------------------------------------------------

@Composable
private fun InboxTab(nav: Nav) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    val items by loaded(nav, emptyList()) { Store.get(it).pending() }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        if (items.isEmpty()) item { Muted("Nothing needs you. New appointments show up here when a sender is set to \"Ask me\".") ; }
        items(items, key = { it.id }) { p ->
            val d = p.draft
            CardBox {
                when (p.type) {
                    PendingType.ASK_INSERT, PendingType.ASK_MOVE, PendingType.ASK_DELETE -> {
                        Text(d?.title ?: "?", style = MaterialTheme.typography.titleMedium)
                        d?.let { Text(Processor.whenText(it) + (it.location?.let { l -> " · $l" } ?: "")) }
                        p.reason?.let { Muted(it) }
                        d?.warnings?.takeIf { it.isNotEmpty() }?.let { Text("Check: " + Processor.warningsText(it), color = MaterialTheme.colorScheme.secondary) }
                        ButtonsRow {
                            Button(onClick = { scope.work(ctx, nav) { it.accept(p.id) } }) {
                                Text(when (p.type) { PendingType.ASK_MOVE -> "Move"; PendingType.ASK_DELETE -> "Remove"; else -> "Add" })
                            }
                            if (p.type == PendingType.ASK_MOVE && !p.payload.optBoolean("explicit", true)) OutlinedButton(onClick = { scope.work(ctx, nav) { it.keepBoth(p.id) } }) { Text("Keep both") }
                            else if (p.type == PendingType.ASK_INSERT || p.type == PendingType.ALMOST) OutlinedButton(onClick = { nav.go(Screen.Editor(d, p.id, store.message(p.msgKey)?.body)) }) { Text("Edit") }
                            TextButton(onClick = { scope.work(ctx, nav) { it.dismiss(p.id); "Ignored" } }) { Text("Ignore") }
                        }
                    }
                    PendingType.ALMOST -> {
                        val t = store.template(p.templateId)
                        val m = store.message(p.msgKey)
                        Text("Looks like ${t?.name ?: "a template"} but didn't fit", style = MaterialTheme.typography.titleMedium)
                        p.reason?.let { Muted(it) }
                        m?.let { Text(it.body.take(240), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
                        ButtonsRow {
                            Button(onClick = { nav.go(Screen.Editor(d, p.id, m?.body)) }) { Text("Add…") }
                            if (t != null) OutlinedButton(onClick = { nav.go(Screen.Adjust(t, p.msgKey, focus = Field.WHEN)) }) { Text("Fix") }
                            TextButton(onClick = { scope.work(ctx, nav) { it.dismiss(p.id); "Dismissed" } }) { Text("Dismiss") }
                        }
                    }
                    PendingType.NEW_SENDER -> {
                        val t = Template.fromJson(p.payload.getJSONObject("template"))
                        Text("New sender: ${t.rule.source}", style = MaterialTheme.typography.titleMedium)
                        Text(p.payload.optString("explanation"))
                        Muted("Title: ${t.rule.title} · ${t.rule.durationMinutes} min")
                        ButtonsRow {
                            Button(onClick = { scope.work(ctx, nav) { it.accept(p.id) } }) { Text("Turn on") }
                            OutlinedButton(onClick = { nav.go(Screen.Adjust(t, p.msgKey, p.id)) }) { Text("Adjust") }
                            TextButton(onClick = { scope.work(ctx, nav) { it.dismiss(p.id); "Won't suggest ${t.rule.source} again" } }) { Text("Not this") }
                        }
                    }
                    PendingType.PROMOTE -> {
                        Text("Add ${p.payload.optString("name")} automatically from now on?", style = MaterialTheme.typography.titleMedium)
                        p.reason?.let { Muted(it) }
                        Muted("Anything with a warning, a new time or a cancellation still asks.")
                        ButtonsRow {
                            Button(onClick = { scope.work(ctx, nav) { it.accept(p.id) } }) { Text("Yes") }
                            TextButton(onClick = { scope.work(ctx, nav) { it.dismiss(p.id); null } }) { Text("No") }
                        }
                    }
                }
            }
        }
        item { androidx.compose.foundation.layout.Spacer(Modifier.padding(40.dp)) }
    }
}

// ---- Senders: on / suggested --------------------------------------------------------------------

@Composable
private fun SendersTab(nav: Nav) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    val templates by loaded(nav, emptyList()) { Store.get(it).templates() }
    val calendars by loaded(nav, emptyList()) { Calendars(it).writable() }
    var suggestions by remember { mutableStateOf<List<Suggester.Suggestion>?>(null) }
    var scanning by remember { mutableStateOf(false) }
    // Only the changed setting is written, on top of the latest saved copy (accept counts may have moved).
    fun save(id: String, f: (Template) -> Template) { store.updateTemplate(id, f); nav.refresh() }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        item { SectionTitle("On") }
        if (templates.isEmpty()) item { Muted("No senders yet. Scan your messages below.") }
        items(templates, key = { it.id }) { t ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t.name, style = MaterialTheme.typography.titleMedium)
                        Muted("${t.rule.source} · \"${t.rule.title}\" · ${t.rule.durationMinutes} min" +
                            (if (t.rule.allDayIfNoTime) " · all-day if no time" else "") + if (t.rule.customRegex != null) " · regex" else "")
                    }
                    Switch(checked = t.enabled, onCheckedChange = { save(t.id) { x -> x.copy(enabled = it) } })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CalendarChooser(calendars, t.calendarId, store.defaultCalendarId) { save(t.id) { x -> x.copy(calendarId = it) } }
                    ModeChooser(t.mode) { save(t.id) { x -> x.copy(mode = it, promotionOffered = true) } }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ReminderChooser(t.reminderMinutes, allDay = false) { m -> save(t.id) { x -> x.copy(reminderMinutes = m) } }
                    if (t.rule.allDayIfNoTime) ReminderChooser(t.allDayReminderMinutes, allDay = true) { m -> save(t.id) { x -> x.copy(allDayReminderMinutes = m) } }
                }
                ButtonsRow {
                    OutlinedButton(onClick = { nav.go(Screen.Adjust(t)) }) { Text("Adjust") }
                    TextButton(onClick = { store.deleteTemplate(t.id); nav.refresh("Removed ${t.name}") }) { Text("Remove") }
                }
            }
        }
        item {
            ButtonsRow { OutlinedButton(onClick = { nav.go(Screen.PickSender) }) { Text("Add sender…") } }
            SectionTitle("Suggested")
            ButtonsRow {
                OutlinedButton(enabled = !scanning, onClick = {
                    scanning = true
                    scope.work(ctx, nav, after = { scanning = false }) { p ->
                        val dismissed = store.dismissedSenders
                        suggestions = p.scanHistory().filter { normalizeSender(it.sender) !in dismissed }
                        "${suggestions?.size ?: 0} suggestions"
                    }
                }) { Text(if (scanning) "Scanning…" else "Scan SMS history") }
            }
        }
        val watched = store.templates().map { normalizeSender(it.rule.source) }.toSet()
        items(suggestions.orEmpty().filter { normalizeSender(it.sender) !in watched }, key = { "s:" + it.sender }) { s ->
            SuggestionCard(
                s, calendars, store.defaultCalendarId,
                onTurnOn = { mode, cal, add ->
                    scope.work(ctx, nav, after = { suggestions = suggestions?.minus(s) }) { p ->
                        val n = p.turnOn(s, mode, cal, add); "${s.sender} on" + if (n > 0) ", added $n" else ""
                    }
                },
                onAdjust = { nav.go(Screen.Adjust(Template(s.rule.copy(id = "t:${normalizeSender(s.sender)}:${System.currentTimeMillis()}")))) },
                onNotThis = { store.dismissedSenders = store.dismissedSenders + normalizeSender(s.sender); suggestions = suggestions?.minus(s) },
            )
        }
        item { androidx.compose.foundation.layout.Spacer(Modifier.padding(24.dp)) }
    }
}

// ---- Activity: everything done, with Undo + Why? -------------------------------------------------

@Composable
private fun ActivityTab(nav: Nav) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    val rows by loaded(nav, emptyList()) { Store.get(it).activity() }
    var undoing by remember { mutableStateOf<Store.Activity?>(null) }
    val request = nav.undoRequest.value
    androidx.compose.runtime.LaunchedEffect(request) {
        if (request != null) {
            undoing = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.activity(request) }
            nav.undoRequest.value = null
        }
    }
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        if (rows.isEmpty()) item { Muted("Nothing yet.") }
        items(rows, key = { it.id }) { a ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(badge(a.type), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.title, fontWeight = FontWeight.Medium)
                        a.detail?.let { Muted(it) }
                        Muted(fmt.format(Date(a.ts)) + if (a.undone) " · undone" else "")
                    }
                }
                ButtonsRow {
                    if (a.undo != null && !a.undone) OutlinedButton(onClick = { undoing = a }) { Text("Undo") }
                    a.undo?.optLong("eventId", -1)?.takeIf { it > 0 && !a.undone }?.let { id ->
                        TextButton(onClick = { runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Calendars.viewUri(id))) } }) { Text("Open") }
                    }
                    val t = store.template(a.templateId)
                    if (t != null && a.msgKey != null && a.type in setOf("IGNORED", "SKIPPED", "ADDED", "UNDONE"))
                        TextButton(onClick = { nav.go(Screen.Adjust(t, a.msgKey, focus = Field.WHEN)) }) { Text("Fix") }
                }
            }
        }
    }

    undoing?.let { a ->
        AlertDialog(
            onDismissRequest = { undoing = null },
            title = { Text("Undo: ${a.title}") },
            text = {
                Column {
                    Text("Why?", modifier = Modifier.padding(bottom = 8.dp))
                    Processor.Why.entries.forEach { why ->
                        TextButton(onClick = {
                            undoing = null
                            scope.work(ctx, nav, after = {
                                val t = store.template(a.templateId)
                                if (t != null && a.msgKey != null) when (why) {
                                    Processor.Why.NOT_APPOINTMENT -> nav.go(Screen.Adjust(t, a.msgKey, focus = Field.IGNORE))
                                    Processor.Why.WRONG -> nav.go(Screen.Adjust(t, a.msgKey, focus = Field.WHEN))
                                    else -> Unit
                                }
                            }) { it.undo(a.id, why) }
                        }) { Text(why.label) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { undoing = null }) { Text("Cancel") } },
        )
    }
}

// ---- Messages: every SMS since setup and what happened to it ------------------------------------

@Composable
private fun MessagesTab(nav: Nav) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    var history by remember { mutableStateOf(false) }
    val rows by loaded(nav, emptyList(), history) { Store.get(it).processed(includeHistory = history) }
    val counts by loaded(nav, emptyMap()) { Store.get(it).messageCounts() }
    var open by remember { mutableStateOf<String?>(null) }
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        item {
            Muted("Processed ${counts["DONE"] ?: 0} · waiting ${(counts["NEW"] ?: 0) + (counts["PROCESSING"] ?: 0)} · failed ${counts["FAILED"] ?: 0} · from before setup ${counts["HISTORY"] ?: 0}")
            Row(Modifier.fillMaxWidth().clickable { history = !history }, verticalAlignment = Alignment.CenterVertically) {
                Text("Include messages from before setup", modifier = Modifier.weight(1f))
                Switch(checked = history, onCheckedChange = { history = it })
            }
        }
        if (rows.isEmpty()) item { Muted("No SMS since setup yet.") }
        items(rows, key = { it.msg.key }) { r ->
            CardBox(Modifier.clickable { open = if (open == r.msg.key) null else r.msg.key }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(r.msg.sender, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Muted(fmt.format(Date(r.msg.received)))
                }
                Text(
                    when (r.state) {
                        "NEW", "PROCESSING" -> "Waiting to be processed"
                        "HISTORY" -> r.outcome ?: "Before setup (used for suggestions only)"
                        else -> r.outcome ?: r.state
                    },
                    color = if (r.state == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (open == r.msg.key) {
                    Text(r.msg.body, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                    ButtonsRow {
                        OutlinedButton(onClick = { scope.work(ctx, nav) { it.reprocess(r.msg.key) } }) { Text("Run again") }
                        val t = store.templates().firstOrNull { normalizeSender(it.rule.source) == normalizeSender(r.msg.sender) }
                        TextButton(onClick = { nav.go(Screen.Adjust(t ?: blankTemplate(r.msg.sender), r.msg.key, focus = Field.WHEN)) }) { Text(if (t != null) "Fix" else "Make template") }
                        TextButton(onClick = { nav.go(Screen.Editor(null, seedText = r.msg.body)) }) { Text("Quick add") }
                    }
                } else Muted(r.msg.body.lineSequence().first().take(90))
            }
        }
    }
}

private fun badge(type: String) = when (type) {
    "ADDED" -> "+"; "MOVED" -> "→"; "REMOVED" -> "−"; "UNDONE" -> "↶"; "DUPLICATE" -> "="
    "IGNORED", "DISMISSED", "SKIPPED", "EXPIRED" -> "·"; "RECOVERED" -> "⟳"; "ERROR" -> "!"; else -> "•"
}

// ---- Settings -------------------------------------------------------------------------------------

@Composable
fun SettingsScreen(nav: Nav) {
    val ctx = LocalContext.current
    val store = Store.get(ctx)
    val calendars by loaded(nav, emptyList()) { Calendars(it).writable() }
    var picking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Page(nav, "Settings") { pad ->
        LazyColumn(Modifier.padding(pad).padding(horizontal = 12.dp)) {
            item {
                SectionTitle("Keeps working in the background")
                Muted("Samsung puts idle apps to sleep, and then SMS can be missed. MeetingCatcher also scans for missed SMS every hour, after a reboot and whenever you open it, but these settings make delivery immediate.")
                HealthList(nav, onPickCalendar = { picking = true })
                ButtonsRow {
                    OutlinedButton(onClick = { scope.work(ctx, nav) { p -> val n = p.catchUp(); p.processNew(); "Checked: $n new" } }) { Text("Check for missed SMS now") }
                }
            }
            item {
                SectionTitle("Default calendar")
                if (picking || store.defaultCalendarId == null) CalendarList(calendars, store.defaultCalendarId) { store.defaultCalendarId = it; picking = false; nav.refresh("Default calendar saved") }
                else {
                    val c = calendars.firstOrNull { it.id == store.defaultCalendarId }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(c?.name ?: "(missing)", modifier = Modifier.weight(1f))
                        TextButton(onClick = { picking = true }) { Text("Change") }
                    }
                }
            }
            item {
                SectionTitle("Privacy")
                Muted("SMS are read and stored only on this phone. The app has no internet permission and is excluded from backups.")
            }
        }
    }
}
