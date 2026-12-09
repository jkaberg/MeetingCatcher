package app.meetingcatcher

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.OSLO
import app.meetingcatcher.parser.SmsMessage
import app.meetingcatcher.parser.Suggester
import app.meetingcatcher.parser.normalizeSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.time.Instant
import java.util.Date

/**
 * Pick any conversation to watch, including personal numbers (never suggested on their own).
 * Opens Adjust with the best starting template for that sender's messages.
 */
@Composable
fun PickSenderScreen(nav: Nav) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = Store.get(ctx)
    var filter by remember { mutableStateOf("") }
    val namesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { nav.refresh() }
    val showNames = Health.granted(ctx, Health.CONTACTS)
    val senders by loaded(nav, emptyList()) { c ->
        val watched = Store.get(c).templates().map { normalizeSender(it.rule.source) }.toSet()
        Store.get(c).senders().map { s -> Triple(s, normalizeSender(s.sender) in watched, if (showNames) contactName(c, s.sender) else null) }
    }
    val fmt = remember { DateFormat.getDateInstance(DateFormat.SHORT) }

    Page(nav, "Add sender") { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 12.dp).fillMaxSize()) {
            OutlinedTextField(filter, { filter = it }, label = { Text("Search name, number or text") }, modifier = Modifier.fillMaxWidth())
            if (!showNames) TextButton(onClick = { namesLauncher.launch(Health.CONTACTS) }) { Text("Show contact names (optional)") }
            Muted("Personal numbers are never suggested automatically. Messages from a sender you add here are read like any template; \"Ask me\" is the default.")
            val shown = senders.filter { (s, _, name) ->
                filter.isBlank() || listOf(s.sender, name.orEmpty(), s.lastBody).any { it.contains(filter, ignoreCase = true) }
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.first.sender }) { (s, watched, name) ->
                    CardBox(Modifier.clickable(enabled = !watched) {
                        scope.launch {
                            val (t, key) = withContext(Dispatchers.IO) {
                                startingTemplate(ctx, s.sender, name) to store.messagesFrom(s.sender).firstOrNull()?.key
                            }
                            nav.go(Screen.Adjust(t, key))
                        }
                    }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(name ?: s.sender, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            Muted(if (watched) "watched" else if (Suggester.isPersonal(s.sender)) "personal" else "")
                        }
                        if (name != null) Muted(s.sender)
                        Muted("${s.count} message${if (s.count == 1) "" else "s"} · last ${fmt.format(Date(s.last))}")
                        Text(s.lastBody.lineSequence().first().take(100), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/** The suggester's template when it finds appointments, otherwise a plain one titled after the sender. */
private fun startingTemplate(ctx: Context, sender: String, name: String?): Template {
    val msgs = Store.get(ctx).messagesFrom(sender).map { SmsMessage(it.sender, it.body, Instant.ofEpochMilli(it.received).atZone(OSLO)) }
    val id = "t:${normalizeSender(sender)}:${System.currentTimeMillis()}"
    val suggested = if (Suggester.isPersonal(sender)) null else Suggester.suggest(msgs)
    return suggested?.let { Template(it.rule.copy(id = id), mode = Mode.ASK) }
        ?: blankTemplate(sender).let { it.copy(rule = it.rule.copy(id = id, title = name ?: sender)) }
}

private fun contactName(ctx: Context, number: String): String? = runCatching {
    if (number.none(Char::isDigit) || number.count(Char::isDigit) < 5) return null
    ctx.contentResolver.query(Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
        arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull()
