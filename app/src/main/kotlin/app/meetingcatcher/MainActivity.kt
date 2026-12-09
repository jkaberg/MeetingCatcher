package app.meetingcatcher

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import app.meetingcatcher.parser.Rule

/** Where the app is. A plain back stack; no navigation library needed for six screens. */
sealed interface Screen {
    data object Setup : Screen
    data object Home : Screen
    data object Settings : Screen
    data object PickSender : Screen
    data class Editor(val draft: EventDraft?, val pendingId: Long? = null, val seedText: String? = null) : Screen
    data class Adjust(val template: Template, val msgKey: String? = null, val pendingId: Long? = null, val focus: Field? = null) : Screen
}

enum class Field(val label: String) { WHEN("When"), WHO("Who"), WHERE("Where"), MUST("Must contain"), IGNORE("Ignore if contains") }

/** App-wide UI state: the back stack, a refresh counter that screens key their loads on, and a snackbar line. */
class Nav(start: Screen) {
    val stack = mutableStateListOf(start)
    val version = mutableIntStateOf(0)
    val message = mutableStateOf<String?>(null)
    var homeTab = mutableIntStateOf(0)
    /** Setup progress lives here so a detour into Adjust returns to the same step and scan. */
    val setupStep = mutableIntStateOf(0)
    val setupSuggestions = mutableStateOf<List<app.meetingcatcher.parser.Suggester.Suggestion>?>(null)
    /** Set by a notification's Undo button; the Activity tab opens its Why? dialog. */
    val undoRequest = mutableStateOf<Long?>(null)
    val top: Screen get() = stack.last()
    fun go(s: Screen) { stack.add(s) }
    fun back() { if (stack.size > 1) stack.removeAt(stack.lastIndex) else finish?.invoke() }
    /** Set by single-screen hosts (quick add) to close the activity when the root screen is done. */
    var finish: (() -> Unit)? = null
    fun replace(s: Screen) { stack.clear(); stack.add(s) }
    fun refresh(msg: String? = null) { version.intValue++; if (msg != null) message.value = msg }
}

class MainActivity : ComponentActivity() {
    private lateinit var nav: Nav

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Test builds only: the on-device UI tests must run while the phone is locked.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            setShowWhenLocked(true); setTurnScreenOn(true)
        }
        val store = Store.get(this)
        nav = Nav(if (store.setupDone) Screen.Home else Screen.Setup)
        if (store.setupDone) Work.schedule(this)
        if (savedInstanceState == null) handle(intent) // not again on rotation
        setContent { AppTheme { Root(nav) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        // Permissions or battery settings may have changed in system Settings.
        nav.refresh()
        if (Store.get(this).setupDone) Thread { runCatching { Processor(this).catchUp(); Processor(this).processNew() }; runOnUiThread { nav.refresh() } }.start()
    }

    private fun handle(i: Intent?) {
        i ?: return
        val store = Store.get(this)
        if (!store.setupDone) return
        when {
            i.hasExtra(X_PENDING) -> {
                val p = store.pending(i.getLongExtra(X_PENDING, -1)) ?: return
                nav.replace(Screen.Home); nav.homeTab.intValue = 0
                if (i.getBooleanExtra(X_EDIT, false)) {
                    val d = p.draft ?: store.message(p.msgKey)?.let { Processor(this).looseDraft(it, store.template(p.templateId)) }
                    nav.go(Screen.Editor(d, p.id, seedText = store.message(p.msgKey)?.body))
                }
            }
            i.hasExtra(X_ACTIVITY) -> {
                nav.replace(Screen.Home); nav.homeTab.intValue = 2
                val id = i.getLongExtra(X_ACTIVITY, -1)
                if (i.getBooleanExtra(X_UNDO, false)) nav.undoRequest.value = id
                else store.activity(id)?.undo?.optLong("eventId", -1)?.takeIf { it > 0 }?.let {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Calendars.viewUri(it))) }
                }
            }
            i.hasExtra(X_FIX_TEMPLATE) -> {
                val t = store.template(i.getStringExtra(X_FIX_TEMPLATE)) ?: return
                nav.replace(Screen.Home); nav.homeTab.intValue = 1
                nav.go(Screen.Adjust(t, i.getStringExtra(X_FIX_MSG), focus = Field.WHEN))
            }
        }
        nav.refresh()
    }

    companion object {
        private const val X_PENDING = "pending"
        private const val X_EDIT = "edit"
        private const val X_ACTIVITY = "activity"
        private const val X_UNDO = "undo"
        private const val X_FIX_TEMPLATE = "fixTemplate"
        private const val X_FIX_MSG = "fixMsg"

        private fun pi(ctx: Context, code: Int, i: Intent) = PendingIntent.getActivity(
            ctx, code, i.setClass(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun openPending(ctx: Context, id: Long, edit: Boolean = false) =
            pi(ctx, (id * 4 + if (edit) 1 else 0).toInt(), Intent().putExtra(X_PENDING, id).putExtra(X_EDIT, edit))

        fun openActivity(ctx: Context, id: Long, undo: Boolean = false) =
            pi(ctx, 2_000_000 + (id * 2 + if (undo) 1 else 0).toInt(), Intent().putExtra(X_ACTIVITY, id).putExtra(X_UNDO, undo))

        fun openFix(ctx: Context, templateId: String, msgKey: String) =
            pi(ctx, 4_000_000 + Math.floorMod((templateId + msgKey).hashCode(), 1_000_000), Intent().putExtra(X_FIX_TEMPLATE, templateId).putExtra(X_FIX_MSG, msgKey))
    }
}

@Composable
fun Root(nav: Nav) {
    BackHandler(enabled = nav.stack.size > 1) { nav.back() }
    when (val s = nav.top) {
        Screen.Setup -> SetupScreen(nav)
        Screen.Home -> HomeScreen(nav)
        Screen.Settings -> SettingsScreen(nav)
        Screen.PickSender -> PickSenderScreen(nav)
        is Screen.Editor -> EditorScreen(nav, s)
        is Screen.Adjust -> AdjustScreen(nav, s)
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val green = Color(0xFF1E6B52)
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF7FD3B4), secondary = Color(0xFFE8A33D))
    else lightColorScheme(primary = green, secondary = Color(0xFFB8741A))
    MaterialTheme(colorScheme = scheme, content = content)
}

/** A fresh template for a sender that has none yet (Adjust from scratch). */
fun blankTemplate(sender: String) = Template(Rule(id = "t:${app.meetingcatcher.parser.normalizeSender(sender)}:${System.currentTimeMillis()}", source = sender))
