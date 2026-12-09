package app.meetingcatcher

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.meetingcatcher.parser.CustomRegex
import app.meetingcatcher.parser.DateTimeGrammar
import app.meetingcatcher.parser.Engine
import app.meetingcatcher.parser.FieldAnchors
import app.meetingcatcher.parser.NormalizedText
import app.meetingcatcher.parser.OSLO
import app.meetingcatcher.parser.Outcome
import app.meetingcatcher.parser.Rule
import app.meetingcatcher.parser.SmsMessage
import app.meetingcatcher.parser.Suggester
import java.time.Instant

/**
 * Field-first chip picker. Tap a field row, then the first and last chip of its
 * span in the example. We keep only the short cue words before the span, so the template keeps
 * working when names and dates change. Advanced shows the same as an editable regex.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdjustScreen(nav: Nav, s: Screen.Adjust) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    val msgs by loaded(nav, emptyList(), s.template.rule.source) { Store.get(it).messagesFrom(s.template.rule.source) }

    var rule by remember(s) { mutableStateOf(s.template.rule) }
    var index by remember(s) { mutableIntStateOf(0) }
    var field by remember(s) { mutableStateOf(s.focus) }
    var firstChip by remember(s) { mutableStateOf<Int?>(null) }
    var note by remember(s) { mutableStateOf<String?>(null) }
    var advanced by remember(s) { mutableStateOf(s.template.rule.customRegex != null) }
    var regexText by remember(s) { mutableStateOf(s.template.rule.customRegex ?: "") }
    var titleText by remember(s) { mutableStateOf(s.template.rule.title) }
    var durationText by remember(s) { mutableStateOf(s.template.rule.durationMinutes.toString()) }

    LaunchedEffect(msgs) { s.msgKey?.let { k -> msgs.indexOfFirst { it.key == k }.takeIf { it >= 0 }?.let { index = it } } }

    val effective = rule.copy(
        title = titleText.ifBlank { "{sender}" },
        durationMinutes = durationText.toLongOrNull()?.coerceIn(5, 24 * 60) ?: 60,
        customRegex = if (advanced) regexText.ifBlank { null } else null,
    )
    val regexError = if (advanced && regexText.isNotBlank()) CustomRegex.validate(regexText) else null

    val msg = msgs.getOrNull(index)
    val sms = msg?.let { SmsMessage(it.sender, it.body, Instant.ofEpochMilli(it.received).atZone(OSLO)) }
    val text = remember(msg) { msg?.let { NormalizedText.of(it.body).text } ?: "" }
    val matches = remember(msg) { sms?.let { DateTimeGrammar.find(text, it.received.toLocalDate()) }.orEmpty() }
    val chips = remember(text, matches) { FieldAnchors.chips(text, matches) }
    val outcome = remember(effective, sms, regexError) {
        if (sms == null || regexError != null) null else runCatching { Engine(listOf(effective)).process(sms) }.getOrNull()
    }
    val summary = remember(effective, msgs, regexError) {
        if (regexError != null || msgs.isEmpty()) null
        else runCatching {
            Suggester.evaluate(effective, msgs.map { SmsMessage(it.sender, it.body, Instant.ofEpochMilli(it.received).atZone(OSLO)) })
        }.getOrNull()
    }

    fun applySpan(a: Int, b: Int) {
        val lo = minOf(a, b); val hi = maxOf(a, b)
        // The example list can reload underneath a half-made selection (new SMS, onResume).
        if (lo < 0 || hi >= chips.size) { firstChip = null; return }
        val start = chips[lo].second.first
        val end = chips[hi].second.last + 1
        val spanText = text.substring(start, end)
        val cue = FieldAnchors.learn(text, start)
        when (field) {
            Field.WHEN -> { rule = rule.copy(whenAfter = cue); note = cue?.let { "When: first date/time after \"$it\"" } ?: "No cue words before it; using the first date/time" }
            Field.WHO -> { rule = rule.copy(whoAfter = cue, whoWords = hi - lo + 1); note = cue?.let { "Who: ${hi - lo + 1} word(s) after \"$it\"" } ?: "No cue words before it; pick a span that follows a label" }
            Field.WHERE -> {
                val until = FieldAnchors.learnUntil(text, end)
                rule = rule.copy(whereAfter = cue, whereUntil = until)
                note = cue?.let { "Where: after \"$it\"" + (until?.let { u -> " until \"$u\"" } ?: "") } ?: "No cue words before it"
            }
            Field.MUST -> { rule = rule.copy(mustContain = (rule.mustContain + spanText).distinct()); note = "Only messages containing \"$spanText\"" }
            Field.IGNORE -> { rule = rule.copy(ignoreIf = (rule.ignoreIf + spanText).distinct()); note = "Messages containing \"$spanText\" are ignored" }
            null -> Unit
        }
        firstChip = null
    }

    Page(nav, "Adjust: ${s.template.rule.source}") { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 14.dp).verticalScroll(rememberScrollState())) {
            // Example navigation
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = index > 0, onClick = { index--; firstChip = null }) { Text("‹") }
                Text(if (msgs.isEmpty()) "No messages from this sender" else "Example ${index + 1} of ${msgs.size}", modifier = Modifier.weight(1f))
                TextButton(enabled = index < msgs.size - 1, onClick = { index++; firstChip = null }) { Text("›") }
            }
            outcome?.let { ResultLine(it) }

            // Field rows
            SectionTitle("Fields: tap one, then the first and last word in the message")
            FieldRow("When", Field.WHEN, field, rule.whenAfter?.let { "after \"$it\"" } ?: "first date + time (automatic)",
                (outcome as? Outcome.Event)?.candidate?.let { "→ ${Processor.fmt(it.start)}" }, { field = it; firstChip = null }) { rule = rule.copy(whenAfter = null) }
            FieldRow("Who", Field.WHO, field, rule.whoAfter?.let { "${rule.whoWords} word(s) after \"$it\"" } ?: "\"for Name\", \"Name sin time\"… (automatic)",
                (outcome as? Outcome.Event)?.candidate?.subject?.let { "→ $it" }, { field = it; firstChip = null }) { rule = rule.copy(whoAfter = null) }
            FieldRow("Where", Field.WHERE, field, rule.whereAfter?.let { "after \"$it\"" } ?: "\"hos …\", street address (automatic)",
                (outcome as? Outcome.Event)?.candidate?.location?.let { "→ $it" }, { field = it; firstChip = null }) { rule = rule.copy(whereAfter = null, whereUntil = null) }
            FieldRow("Must contain", Field.MUST, field, rule.mustContain.joinToString { "\"$it\"" }.ifEmpty { "anything" }, null, { field = it; firstChip = null }) { rule = rule.copy(mustContain = emptyList()) }
            FieldRow("Ignore if contains", Field.IGNORE, field, rule.ignoreIf.joinToString { "\"$it\"" }.ifEmpty { "nothing" }, null, { field = it; firstChip = null }) { rule = rule.copy(ignoreIf = emptyList()) }
            note?.let { Muted(it) }

            // Message chips
            SectionTitle(field?.let { "Pick ${it.label}: " + if (firstChip == null) "tap the first word" else "now tap the last word" } ?: "Message")
            val ev = (outcome as? Outcome.Event)?.candidate
            val whenRange = ev?.match?.range
            val whoRange = ev?.subject?.let { sub -> text.indexOf(sub).takeIf { it >= 0 }?.let { it until it + sub.length } }
            val whereRange = ev?.location?.let { loc -> text.indexOf(loc).takeIf { it >= 0 }?.let { it until it + loc.length } }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                chips.forEachIndexed { i, (label, range) ->
                    val color = when {
                        whenRange != null && range.first in whenRange -> MaterialTheme.colorScheme.primaryContainer
                        whoRange != null && range.first in whoRange -> MaterialTheme.colorScheme.secondaryContainer
                        whereRange != null && range.first in whereRange -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .background(color, RoundedCornerShape(6.dp))
                            .then(if (firstChip == i) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp)) else Modifier)
                            .clickable(enabled = field != null) { val f = firstChip; if (f == null) firstChip = i else applySpan(f, i) }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
            if (whenRange != null) Muted("Highlighted: when · who · where as read now")

            // Title and duration
            SectionTitle("Event")
            OutlinedTextField(titleText, { titleText = it }, label = { Text("Title ({subject}, {sender})") }, modifier = Modifier.fillMaxWidth(),
                supportingText = { ev?.let { Text("→ ${it.title}") } })
            OutlinedTextField(durationText, { durationText = it.filter(Char::isDigit) }, label = { Text("Duration (min) when no end time") }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("All-day event when there's no time")
                    Muted("For pickups, outage days and other date-only notices")
                }
                androidx.compose.material3.Switch(checked = rule.allDayIfNoTime, onCheckedChange = { rule = rule.copy(allDayIfNoTime = it) })
            }

            // Advanced
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                Text("Advanced: regex", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Turn off" else "Show") }
            }
            if (advanced) {
                Muted("Matched against the message with spaces collapsed. The message must match; named groups (?<when>…) (?<who>…) (?<where>…) override the automatic fields.")
                OutlinedTextField(
                    regexText, { regexText = it },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(), isError = regexError != null,
                    supportingText = { Text(regexError ?: if (regexText.isBlank()) "Empty: fields above are used" else "Valid") },
                )
                ButtonsRow {
                    OutlinedButton(onClick = { FieldAnchors.toRegex(rule, text)?.let { regexText = it } ?: run { note = "Pick at least one field cue first" } }) { Text("Generate from fields") }
                    TextButton(onClick = { regexText = "" }) { Text("Clear") }
                }
            }

            // History proof
            SectionTitle("On all ${msgs.size} messages")
            Text(summary?.explanation ?: (regexError?.let { "Fix the regex first" } ?: "…"))
            summary?.almost?.take(3)?.forEach { (m, a) -> Muted("Didn't fit: ${a.reason} · ${m.body.take(60)}…") }

            ButtonsRow {
                Button(enabled = regexError == null, onClick = {
                    scope.work(ctx, nav, after = { nav.back() }) { p ->
                        val t = (store.template(s.template.id) ?: s.template).copy(rule = effective)
                        if (store.template(t.id) != null) store.updateTemplate(t.id) { it.copy(rule = effective) } else store.upsertTemplate(t)
                        s.pendingId?.let { store.resolve(it) }
                        if (s.msgKey != null && s.focus != null) "Saved. " + p.reprocess(s.msgKey) else "Saved ${t.name}"
                    }
                }) { Text(if (s.msgKey != null && s.focus != null) "Save and apply" else "Save") }
                TextButton(onClick = { nav.back() }) { Text("Cancel") }
            }
            androidx.compose.foundation.layout.Spacer(Modifier.padding(24.dp))
        }
    }
}

@Composable
private fun ResultLine(o: Outcome) {
    val (label, color) = when (o) {
        is Outcome.Event -> "✓ ${o.candidate.kind.name.lowercase()}: ${o.candidate.title} · ${Processor.fmt(o.candidate.start)}" to MaterialTheme.colorScheme.primary
        is Outcome.Almost -> "Almost: ${o.reason}" to MaterialTheme.colorScheme.secondary
        is Outcome.Ignored -> "Ignored: ${o.reason}" to MaterialTheme.colorScheme.onSurfaceVariant
        Outcome.NoMatch -> "No match" to MaterialTheme.colorScheme.error
    }
    Text(label, color = color, fontWeight = FontWeight.Medium)
}

@Composable
private fun FieldRow(
    name: String, f: Field, active: Field?, rule: String, reading: String?,
    onPick: (Field?) -> Unit, onClear: () -> Unit,
) {
    val selected = active == f
    Surface(
        shape = RoundedCornerShape(8.dp),
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else Color.Transparent,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clickable { onPick(if (selected) null else f) },
    ) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, fontWeight = FontWeight.SemiBold)
                Muted(rule)
                reading?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            TextButton(onClick = onClear) { Text("Reset") }
        }
    }
}

@Suppress("unused") private fun Rule.describe() = listOfNotNull(whenAfter, whoAfter, whereAfter).joinToString()
