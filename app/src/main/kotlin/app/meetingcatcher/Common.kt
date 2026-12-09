package app.meetingcatcher

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.Suggester
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

/** Loads [load] off the main thread, again whenever the nav version changes. */
@Composable
fun <T> loaded(nav: Nav, initial: T, vararg keys: Any?, load: (Context) -> T): State<T> {
    val ctx = LocalContext.current
    return produceState(initial, nav.version.intValue, *keys) {
        value = withContext(Dispatchers.IO) { runCatching { load(ctx) }.getOrDefault(initial) }
    }
}

/** Runs work off the main thread, then refreshes with its result message (errors are shown too). */
fun CoroutineScope.work(ctx: Context, nav: Nav, after: () -> Unit = {}, block: (Processor) -> String?) {
    launch {
        val msg = withContext(Dispatchers.IO) {
            runCatching { block(Processor(ctx)) }.getOrElse { "Failed: ${it.message}" }
        }
        after()
        nav.refresh(msg)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Page(
    nav: Nav,
    title: String,
    back: Boolean = true,
    actions: @Composable () -> Unit = {},
    bottom: @Composable () -> Unit = {},
    fab: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val snack = remember { SnackbarHostState() }
    val msg = nav.message.value
    LaunchedEffect(msg) { if (msg != null) { snack.showSnackbar(msg); nav.message.value = null } }
    Scaffold(
        // Edge-to-edge (targetSdk 35+): adjustResize no longer shrinks the window, so pad for the keyboard here.
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { if (back && (nav.stack.size > 1 || nav.finish != null)) TextButton(onClick = { nav.back() }) { Text("‹ Back") } },
                actions = { actions() },
            )
        },
        bottomBar = bottom,
        floatingActionButton = fab,
        snackbarHost = { SnackbarHost(snack) },
        content = content,
    )
}

@Composable
fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp))

@Composable
fun CardBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Card(modifier.fillMaxWidth().padding(vertical = 4.dp)) { Column(Modifier.padding(14.dp), content = content) }

@Composable
fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun ButtonsRow(content: @Composable () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { content() }

/** Radio list of writable calendars. */
@Composable
fun CalendarList(calendars: List<Calendars.Info>, selected: Long?, onPick: (Long) -> Unit) {
    if (calendars.isEmpty()) Muted("No writable calendar found. Add a Google or Samsung account calendar first.")
    calendars.forEach { c ->
        Row(Modifier.fillMaxWidth().clickable { onPick(c.id) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = c.id == selected, onClick = { onPick(c.id) })
            Box(Modifier.size(12.dp).background(Color(c.color), CircleShape))
            Spacer(Modifier.width(8.dp))
            Column { Text(c.name); Muted(c.account) }
        }
    }
}

/** Compact calendar selector: "Calendar ■ Familie ▾". null = the default calendar. */
@Composable
fun CalendarChooser(calendars: List<Calendars.Info>, selected: Long?, defaultId: Long?, onPick: (Long?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val shown = calendars.firstOrNull { it.id == (selected ?: defaultId) }
    Box {
        TextButton(onClick = { open = true }) {
            Box(Modifier.size(10.dp).background(Color(shown?.color ?: 0xFF888888.toInt()), CircleShape))
            Spacer(Modifier.width(6.dp))
            Text((shown?.name ?: "Calendar") + (if (selected == null) " (default)" else "") + " ▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Default calendar") }, onClick = { onPick(null); open = false })
            calendars.forEach { c -> DropdownMenuItem(text = { Text(c.name) }, onClick = { onPick(c.id); open = false }) }
        }
    }
}

@Composable
fun ModeChooser(mode: Mode, onPick: (Mode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text((if (mode == Mode.ASK) "Ask me" else "Add automatically") + " ▾") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Ask me") }, onClick = { onPick(Mode.ASK); open = false })
            DropdownMenuItem(text = { Text("Add automatically") }, onClick = { onPick(Mode.AUTO); open = false })
        }
    }
}

/** The suggestion card. */
@Composable
fun SuggestionCard(
    s: Suggester.Suggestion,
    calendars: List<Calendars.Info>,
    defaultCal: Long?,
    onTurnOn: (Mode, Long?, Boolean) -> Unit,
    onAdjust: () -> Unit,
    onNotThis: () -> Unit,
) {
    var mode by remember(s.sender) { mutableStateOf(if (s.autoEligible) Mode.AUTO else Mode.ASK) }
    var cal by remember(s.sender) { mutableStateOf<Long?>(null) }
    val upcoming = remember(s) { s.upcoming(LocalDateTime.now(app.meetingcatcher.parser.OSLO)) }
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.sender, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Muted("suggested")
        }
        Text(s.explanation, style = MaterialTheme.typography.bodyMedium)
        upcoming.firstOrNull()?.let { Muted("Next: ${it.title} · ${Processor.fmt(it.start)} (${java.time.Duration.between(it.start, it.end).toMinutes()} min)") }
        if (upcoming.size > 1) Muted("${upcoming.size} upcoming in total")
        s.almost.firstOrNull()?.let { Muted("Didn't fit: ${it.second.reason}") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            CalendarChooser(calendars, cal, defaultCal) { cal = it }
            ModeChooser(mode) { mode = it }
        }
        ButtonsRow {
            androidx.compose.material3.Button(onClick = { onTurnOn(mode, cal, upcoming.isNotEmpty()) }) {
                Text(if (upcoming.isEmpty()) "Turn on" else "Turn on + add ${upcoming.size}")
            }
            OutlinedButton(onClick = onAdjust) { Text("Adjust") }
            TextButton(onClick = onNotThis) { Text("Not this") }
        }
    }
}

/** Permission and battery checks with one fix button each (first run and Settings). */
@Composable
fun HealthList(nav: Nav, onPickCalendar: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { nav.refresh() }
    val checks by loaded(nav, emptyList()) { Health.checks(it) }
    checks.forEach { c ->
        CardBox {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (c.ok) "✓" else if (c.required) "✗" else "•", color = if (c.ok) MaterialTheme.colorScheme.primary else if (c.required) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(10.dp))
                Text(c.title, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                if (!c.ok || c.fix == Health.Fix.APP_INFO && !c.required) {
                    val label = when (c.fix) {
                        Health.Fix.REQUEST_PERMISSIONS -> "Grant"
                        Health.Fix.APP_INFO -> "App info"
                        Health.Fix.BATTERY -> "Allow"
                        Health.Fix.NOTIFICATIONS -> "Open"
                        Health.Fix.PICK_CALENDAR -> "Choose"
                        Health.Fix.NONE -> null
                    }
                    if (label != null && !(c.fix == Health.Fix.PICK_CALENDAR && onPickCalendar == null)) TextButton(onClick = {
                        when (c.fix) {
                            Health.Fix.REQUEST_PERMISSIONS -> launcher.launch(Health.ALL)
                            Health.Fix.APP_INFO -> ctx.startActivity(Health.appInfo(ctx))
                            Health.Fix.BATTERY -> runCatching { ctx.startActivity(Health.batteryRequest(ctx)) }.onFailure { ctx.startActivity(Health.appInfo(ctx)) }
                            Health.Fix.NOTIFICATIONS -> ctx.startActivity(Health.notificationSettings(ctx))
                            Health.Fix.PICK_CALENDAR -> onPickCalendar?.invoke()
                            Health.Fix.NONE -> Unit
                        }
                    }) { Text(label) }
                }
            }
            if (!c.ok || !c.required) Muted(c.help)
            if (c.title.startsWith("Read and receive") && !c.ok) TextButton(onClick = { ctx.startActivity(Health.appInfo(ctx)) }) { Text("Open App info") }
        }
    }
}

val TIMED_REMINDERS = listOf(null, 10, 15, 30, 60, 120, 1440, 2880)
/** Minutes before the all-day event's midnight: 360 = 18:00 the day before, 900 = 09:00 the day before. */
val ALL_DAY_REMINDERS = listOf(null, 360, 900, 1800)

fun reminderLabel(m: Int?, allDay: Boolean): String {
    if (m == null) return "No reminder"
    if (allDay) {
        val daysBack = (m + 1439) / 1440
        val minuteOfDay = daysBack * 1440 - m
        val day = if (daysBack == 0) "Same day" else if (daysBack == 1) "Day before" else "$daysBack days before"
        return "%s at %02d:%02d".format(day, minuteOfDay / 60, minuteOfDay % 60)
    }
    return when {
        m < 60 -> "$m min before"
        m < 1440 -> "${m / 60} h before"
        else -> "${m / 1440} day${if (m >= 2880) "s" else ""} before"
    }
}

@Composable
fun ReminderChooser(value: Int?, allDay: Boolean, onPick: (Int?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text((if (allDay) "All-day: " else "⏰ ") + reminderLabel(value, allDay) + " ▾") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (if (allDay) ALL_DAY_REMINDERS else TIMED_REMINDERS).forEach { m ->
                DropdownMenuItem(text = { Text(reminderLabel(m, allDay)) }, onClick = { onPick(m); open = false })
            }
        }
    }
}
