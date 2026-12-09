package app.meetingcatcher

import kotlin.concurrent.withLock
import android.content.Context
import app.meetingcatcher.Store.PendingType
import app.meetingcatcher.parser.Action
import app.meetingcatcher.parser.Candidate
import app.meetingcatcher.parser.Engine
import app.meetingcatcher.parser.LedgerEntry
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.OSLO
import app.meetingcatcher.parser.Outcome
import app.meetingcatcher.parser.Policy
import app.meetingcatcher.parser.QuickAdd
import app.meetingcatcher.parser.SmsMessage
import app.meetingcatcher.parser.Suggester
import app.meetingcatcher.parser.Warning
import app.meetingcatcher.parser.label
import app.meetingcatcher.parser.normalizeSender
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZonedDateTime

/** Everything between "an SMS arrived" and "the calendar changed". Called from workers, receivers and UI. */
class Processor(internal val ctx: Context) {
    private val store = Store.get(ctx)
    private val cal = Calendars(ctx)
    private val notifier = Notifier(ctx)

    private fun now(): LocalDateTime = LocalDateTime.now(OSLO)

    /** Pulls SMS the receiver may have missed (Samsung battery management drops broadcasts). */
    fun catchUp(): Int = LOCK.withLock {
        val src = SmsSource(ctx)
        if (store.lastProviderId < 0) {
            // History before setup is handled by the setup scan, never replayed here.
            store.lastProviderId = src.maxId()
            return 0
        }
        val fresh = src.inboxAfter(store.lastProviderId)
        var added = 0
        // The broadcast copy may carry a different timestamp/address form than the provider row,
        // so also treat "same sender and body within 10 minutes" as already seen.
        fresh.forEach { if (!store.hasSimilar(it) && store.addMessage(it)) added++ }
        if (added > 0) {
            // These never came through SMS_RECEIVED: the app was asleep or killed when they arrived.
            store.recoveredCount += added
            store.log("RECOVERED", "Caught up on $added message${if (added == 1) "" else "s"}", "The SMS broadcast was missed (app asleep or killed)")
        }
        fresh.maxOfOrNull { it.providerId ?: 0 }?.let { store.lastProviderId = maxOf(store.lastProviderId, it) }
        added
    }

    /**
     * Every stored SMS goes NEW -> PROCESSING -> DONE (or FAILED) with a one-line outcome, so a
     * message is handled exactly once and you can see what happened to it (Messages tab).
     * PROCESSING left over from a crash is picked up again; the ledger stops it adding twice.
     */
    /**
     * For the SMS receiver: process only if the lock frees up within [waitMs], so a long setup or
     * catch-up never makes the broadcast time out. Returns false if it gave up (the worker takes over).
     */
    fun tryProcessNew(waitMs: Long = 4000): Boolean {
        if (!LOCK.tryLock(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return false
        try { processNew() } finally { LOCK.unlock() }
        return true
    }

    fun processNew() = LOCK.withLock {
        expireStale()
        store.newMessages().forEach { m ->
            store.markMessage(m.key, "PROCESSING")
            runCatching { handle(m) }.onSuccess { store.markMessage(m.key, "DONE", it) }.onFailure { e ->
                store.markMessage(m.key, "FAILED", "Error: ${e.message}")
                store.log("ERROR", "Could not process a message from ${m.sender}", e.message, msgKey = m.key)
                // Never lose it silently: put it in Inbox so it can be added by hand.
                runCatching {
                    val t = store.templates().firstOrNull { normalizeSender(it.rule.source) == normalizeSender(m.sender) }
                    val payload = JSONObject().put("reason", "error").apply { looseDraft(m, t)?.let { put("draft", it.toJson()) } }
                    val id = store.addPending(PendingType.ALMOST, m.key, t?.id, payload, "Couldn't add automatically: ${e.message}")
                    t?.let { notifier.almost(id, it, m, "Couldn't add automatically") }
                }
            }
        }
    }

    private fun sms(m: Msg) = SmsMessage(m.sender, m.body, Instant.ofEpochMilli(m.received).atZone(OSLO))

    /** How a ledger entry's time reads: date only for all-day ones. */
    private fun whenOf(e: LedgerEntry): String = store.ledgerDraft(e.identity)?.first?.let(::whenText) ?: fmt(e.start)

    /** Questions about appointments that are already over, and old "Almost" cards, leave Inbox by themselves. */
    fun expireStale() {
        val now = now()
        val cutoff = System.currentTimeMillis() - 14L * 24 * 3600 * 1000
        store.pending().forEach { p ->
            val d = p.draft
            val over = when (p.type) {
                PendingType.ASK_INSERT, PendingType.ASK_MOVE, PendingType.ASK_DELETE, PendingType.ALMOST ->
                    if (d != null) d.end <= now else p.created < cutoff
                PendingType.NEW_SENDER, PendingType.PROMOTE -> false
            }
            if (over) {
                store.resolve(p.id)
                notifier.cancel(Notifier.pendingNotif(p.id))
                store.log("EXPIRED", d?.title ?: "Unanswered question", "Not answered before it happened", d?.identity, p.msgKey, p.templateId)
            }
        }
    }

    /** Returns the outcome line stored with the message. */
    private fun handle(m: Msg): String {
        val templates = store.templates().filter { it.enabled }
        return when (val o = Engine(templates.map { it.rule }).process(sms(m))) {
            is Outcome.Event -> {
                val t = templates.first { it.id == o.candidate.ruleId }
                act(Policy.decide(o.candidate, t.mode, store.ledger(), now()), t, m)
            }
            is Outcome.Almost -> {
                val t = templates.first { it.id == o.ruleId }
                val draft = looseDraft(m, t)
                val payload = JSONObject().put("reason", o.reason).apply { draft?.let { put("draft", it.toJson()) } }
                val id = store.addPending(PendingType.ALMOST, m.key, t.id, payload, o.reason)
                notifier.almost(id, t, m, o.reason)
                "Almost (${t.name}): ${o.reason}"
            }
            is Outcome.Ignored -> {
                store.log("IGNORED", "Ignored a message from ${m.sender}", o.reason, msgKey = m.key, templateId = o.ruleId)
                "Ignored: ${o.reason}"
            }
            Outcome.NoMatch -> maybeSuggestSender(m)
        }
    }

    /** Best guess for an Almost: quick-add's loose reading of the same message. */
    fun looseDraft(m: Msg, t: Template?): EventDraft? {
        val all = QuickAdd.extract(m.body, sms(m).received)
        // A time if there is one; otherwise the date as an all-day event.
        val match = all.firstOrNull { it.hasTime } ?: all.firstOrNull() ?: return null
        val allDay = !match.hasTime
        val start = match.start
        val end = if (allDay) start.plusDays(1) else match.end ?: start.plusMinutes(t?.rule?.durationMinutes ?: 60)
        return EventDraft(
            title = t?.let { Engine.renderTitle(it.rule.title, m.sender, null) } ?: m.sender,
            start = start, end = end, templateId = t?.id, sender = m.sender,
            identity = t?.let { app.meetingcatcher.parser.Identity.of(it.rule.source, start, null) },
            warnings = match.warnings.map { it.name }, calendarId = t?.calendarId,
            reminderMinutes = when {
                t == null -> if (allDay) 900 else 60
                allDay -> t.allDayReminderMinutes
                else -> t.reminderMinutes // null = the sender is set to "No reminder"
            },
            excerpt = m.body.take(500), msgKey = m.key, allDay = allDay,
        )
    }

    private fun act(a: Action, t: Template, m: Msg): String {
        return when (a) {
            is Action.Insert -> {
                val d = EventDraft.from(a.candidate, t, m)
                // Something you typed in yourself at that time? Then ask instead of adding a twin.
                val similar = cal.findSimilar(d).firstOrNull()
                val why = similar?.let { "You may already have \"${it.title}\" at ${if (it.allDay) "that day" else fmt(it.start)}" } ?: a.why
                if (a.ask || similar != null) {
                    if (store.openPendingFor(d.identity)) {
                        store.log("DUPLICATE", "Already waiting for you", "Reminder for ${whenText(d)}", d.identity, m.key, t.id)
                        return "Duplicate of a waiting question: ${d.title} ${whenText(d)}"
                    }
                    val id = store.addPending(PendingType.ASK_INSERT, m.key, t.id, JSONObject().put("draft", d.toJson()), why)
                    notifier.ask(id, d, why, PendingType.ASK_INSERT)
                    "Asked: ${d.title} ${whenText(d)}"
                } else {
                    val act = insert(d, "ADDED")
                    notifier.added(act, d)
                    "Added: ${d.title} ${whenText(d)}"
                }
            }
            is Action.Move -> {
                val d = EventDraft.from(a.candidate, t, m)
                if (store.openPendingFor(d.identity)) {
                    store.log("DUPLICATE", "Already waiting for you", "Reminder for ${whenText(d)}", d.identity, m.key, t.id)
                    return "Duplicate of a waiting question: ${d.title} ${whenText(d)}"
                }
                val reason = if (a.explicit) "New time, was ${whenOf(a.from)}"
                else "New booking${d.subject?.let { " for $it" } ?: ""}. Replaces ${whenOf(a.from)}?"
                val payload = JSONObject().put("draft", d.toJson()).put("from", a.from.identity).put("explicit", a.explicit)
                val id = store.addPending(PendingType.ASK_MOVE, m.key, t.id, payload, reason)
                notifier.ask(id, d, reason, PendingType.ASK_MOVE, implicitMove = !a.explicit)
                "Asked: $reason"
            }
            is Action.Delete -> {
                val d = EventDraft.from(a.candidate, t, m)
                if (a.ask) {
                    val payload = JSONObject().put("draft", d.toJson()).put("target", a.entry.identity)
                    val id = store.addPending(PendingType.ASK_DELETE, m.key, t.id, payload, "cancelled")
                    notifier.ask(id, d, "Cancelled: remove from calendar?", PendingType.ASK_DELETE)
                    "Asked: remove ${d.title} ${whenOf(a.entry)}?"
                } else {
                    remove(a.entry.identity, m.key)?.let { notifier.removed(it, d) }
                    "Removed (cancelled): ${d.title} ${whenOf(a.entry)}"
                }
            }
            is Action.Duplicate -> {
                store.log("DUPLICATE", "Already in calendar", "Reminder for ${whenOf(a.entry)}", a.entry.identity, m.key, t.id)
                "Already in calendar: ${whenOf(a.entry)}"
            }
            is Action.Skip -> {
                store.log("SKIPPED", "Skipped a message from ${m.sender}", a.reason, msgKey = m.key, templateId = t.id)
                "Skipped: ${a.reason}"
            }
        }
    }

    // ---- writes (each one logs an activity with what undo needs) ------------------------------

    /** Template calendar, else default, else the first writable one; stale ids (calendar removed) are skipped. */
    fun calendarFor(d: EventDraft): Long {
        val ok = cal.writable().map { it.id }
        return listOfNotNull(d.calendarId, store.defaultCalendarId).firstOrNull { it in ok }
            ?: ok.firstOrNull() ?: error("no writable calendar (check Calendar permission)")
    }

    /** Inserts and records; returns the activity id. */
    fun insert(d: EventDraft, type: String = "ADDED"): Long = LOCK.withLock {
        val calId = calendarFor(d)
        val eventId = cal.insert(d, calId)
        if (d.identity != null) store.putLedger(d, eventId, calId)
        store.log(type, d.title, whenText(d), d.identity, d.msgKey, d.templateId,
            JSONObject().put("op", "insert").put("eventId", eventId))
    }

    private fun remove(identity: String, msgKey: String?): Long? {
        val (old, eventId) = store.ledgerDraft(identity) ?: return null
        val id = cal.resolve(eventId, identity) ?: return null
        cal.delete(id)
        store.setLedgerStatus(identity, LedgerEntry.Status.CANCELLED)
        return store.log("REMOVED", old.title, "Cancelled: ${whenText(old)}", identity, msgKey, old.templateId,
            JSONObject().put("op", "delete").put("draft", old.toJson()))
    }

    // ---- user decisions ----------------------------------------------------------------------

    /** Accepts a pending item; [edited] replaces the suggested draft. Returns a short result. */
    fun accept(pendingId: Long, edited: EventDraft? = null): String = LOCK.withLock {
        val p = store.pending(pendingId) ?: return "Already handled"
        notifier.cancel(Notifier.pendingNotif(pendingId))
        val result = when (p.type) {
            PendingType.ASK_INSERT, PendingType.ALMOST -> {
                val d = edited ?: p.draft ?: return "Open it to set a time"
                if (d.identity != null && store.ledger().any { it.identity == d.identity && it.status == LedgerEntry.Status.ACTIVE }) {
                    store.resolve(pendingId); return "Already in calendar"
                }
                insert(d)
                if (edited == null && p.type == PendingType.ASK_INSERT) countAccept(p.templateId)
                "Added: ${d.title}"
            }
            PendingType.ASK_MOVE -> {
                val d = edited ?: p.draft!!
                val from = p.payload.getString("from")
                val found = store.ledgerDraft(from)?.let { (old, eventId) -> cal.resolve(eventId, from)?.let { old to it } }
                if (found == null) {
                    // The old event was deleted by hand: offer the new time as a fresh event instead.
                    store.resolve(pendingId)
                    val nid = store.addPending(PendingType.ASK_INSERT, p.msgKey, p.templateId, JSONObject().put("draft", d.toJson()), "The original event is gone")
                    notifier.ask(nid, d, "The original event is gone: add the new time?", PendingType.ASK_INSERT)
                    return "The original event is gone"
                }
                val (old, id) = found
                cal.update(id, d)
                val newIdentity = d.identity ?: from
                store.moveLedger(from, newIdentity, d)
                store.log("MOVED", d.title, "${whenText(old)} → ${whenText(d)}", newIdentity, p.msgKey, p.templateId,
                    JSONObject().put("op", "move").put("eventId", id).put("draft", old.toJson()).put("identity", newIdentity))
                "Moved to ${whenText(d)}"
            }
            PendingType.ASK_DELETE -> {
                if (remove(p.payload.getString("target"), p.msgKey) != null) "Removed from calendar" else "It was already gone"
            }
            PendingType.NEW_SENDER -> {
                val t = Template.fromJson(p.payload.getJSONObject("template"))
                store.upsertTemplate(t)
                "Watching ${t.rule.source}"
            }
            PendingType.PROMOTE -> {
                p.templateId?.let { id -> store.updateTemplate(id) { it.copy(mode = Mode.AUTO) } }
                "Will add automatically"
            }
        }
        store.resolve(pendingId)
        result
    }

    /** "Keep both" on a possible rebooking: add the new appointment and leave the old one alone. */
    fun keepBoth(pendingId: Long): String = LOCK.withLock {
        val p = store.pending(pendingId) ?: return "Already handled"
        val d = p.draft ?: return "Nothing to add"
        notifier.cancel(Notifier.pendingNotif(pendingId))
        if (d.identity != null && store.ledger().any { it.identity == d.identity && it.status == LedgerEntry.Status.ACTIVE }) {
            store.resolve(pendingId); return "Already in calendar"
        }
        insert(d)
        store.resolve(pendingId)
        "Added ${d.title} as a separate appointment"
    }

    fun dismiss(pendingId: Long) = LOCK.withLock {
        val p = store.pending(pendingId) ?: return
        notifier.cancel(Notifier.pendingNotif(pendingId))
        if (p.type == PendingType.NEW_SENDER) store.dismissedSenders = store.dismissedSenders + p.templateId.orEmpty()
        // Remember "no" for this appointment, so its reminders don't ask again (same as Undo).
        val d = p.draft
        if (p.type in setOf(PendingType.ASK_INSERT, PendingType.ASK_MOVE) && d?.identity != null && !store.hasLedger(d.identity)) {
            store.putLedger(d, eventId = -1, calendarId = -1, status = LedgerEntry.Status.UNDONE)
        }
        store.resolve(pendingId)
        store.log("DISMISSED", p.draft?.title ?: p.type.name.lowercase(), p.reason, p.draft?.identity, p.msgKey, p.templateId)
        Unit
    }

    enum class Why(val label: String) { NOT_APPOINTMENT("Not an appointment"), WRONG("Wrong time or details"), DUPLICATE("Duplicate"), OTHER("Just undo") }

    /** Reverses an activity. The ledger remembers undone appointments so they are never re-added. */
    fun undo(activityId: Long, why: Why): String = LOCK.withLock {
        val a = store.activity(activityId) ?: return "Nothing to undo"
        if (a.undone) return "Already undone"
        val u = a.undo ?: return "This cannot be undone"
        notifier.cancel(Notifier.activityNotif(activityId))
        when (u.getString("op")) {
            "insert" -> {
                val identity = store.identityForEvent(u.getLong("eventId")) ?: a.identity
                cal.resolve(u.getLong("eventId"), identity)?.let(cal::delete)
                // "Wrong details": you'll fix the template and apply it again, so allow a re-add.
                // Otherwise remember the "no", so reminders don't bring it back.
                val status = if (why == Why.WRONG) LedgerEntry.Status.CANCELLED else LedgerEntry.Status.UNDONE
                identity?.let { store.setLedgerStatus(it, status) }
            }
            "move" -> {
                val old = EventDraft.fromJson(u.getJSONObject("draft"))
                val ev = cal.resolve(u.getLong("eventId"), u.optString("identity"))
                    ?: return "The event is no longer in your calendar"
                cal.update(ev, old)
                store.moveLedger(u.getString("identity"), old.identity ?: u.getString("identity"), old)
            }
            "delete" -> {
                val old = EventDraft.fromJson(u.getJSONObject("draft"))
                val calId = calendarFor(old)
                val eventId = cal.insert(old, calId)
                store.putLedger(old, eventId, calId)
            }
        }
        store.markUndone(activityId)
        store.log("UNDONE", a.title, why.label, a.identity, a.msgKey, a.templateId)
        "Undone"
    }

    // ---- suggestions & promotion ---------------------------------------------------------------

    private fun countAccept(templateId: String?) {
        val t = store.template(templateId) ?: return
        val n = t.copy(accepts = t.accepts + 1)
        if (n.mode == Mode.ASK && n.accepts >= 3 && !n.promotionOffered) {
            store.updateTemplate(t.id) { it.copy(accepts = n.accepts, promotionOffered = true) }
            store.addPending(PendingType.PROMOTE, null, t.id, JSONObject().put("name", t.name),
                "You accepted ${n.accepts} from ${t.rule.source} without changes")
        } else store.updateTemplate(t.id) { it.copy(accepts = n.accepts) }
    }

    /** A business sender with a date+time and no template gets one suggestion card in Inbox. */
    private fun maybeSuggestSender(m: Msg): String {
        val none = "No template for this sender"
        val key = normalizeSender(m.sender)
        if (Suggester.isPersonal(m.sender)) return "Personal number: use Quick add"
        if (key in store.dismissedSenders) return "$none (you said Not this)"
        if (store.templates().any { normalizeSender(it.rule.source) == key }) return "Didn't match this sender's template"
        if (store.hasPending(PendingType.NEW_SENDER, key)) return "$none (suggestion waiting in Inbox)"
        val history = (store.messagesFrom(m.sender) + m).distinctBy { it.key }.map(::sms)
        val s = Suggester.suggest(history) ?: return none
        val t = Template(rule = s.rule.copy(id = "t:$key:${System.currentTimeMillis()}"), mode = Mode.ASK)
        store.addPending(PendingType.NEW_SENDER, m.key, key, JSONObject().put("template", t.toJson()).put("explanation", s.explanation), s.explanation)
        return "New sender: suggested in Inbox"
    }

    /** Setup / "scan again": suggestions over the whole SMS history, minus senders already watched. */
    fun scanHistory(): List<Suggester.Suggestion> {
        val watched = store.templates().map { normalizeSender(it.rule.source) }.toSet()
        val all = SmsSource(ctx).all()
        all.forEach { store.addMessage(it, state = "HISTORY") }
        if (store.lastProviderId < 0) store.lastProviderId = all.maxOfOrNull { it.providerId ?: 0 } ?: 0
        val pairs = all.map { sms(it) to it }
        lastScan = pairs.toMap(java.util.IdentityHashMap())
        return Suggester.suggestAll(pairs.map { it.first }).filter { normalizeSender(it.sender) !in watched }
    }

    /** Turns a suggestion into a template and optionally adds its upcoming appointments. */
    fun turnOn(s: Suggester.Suggestion, mode: Mode, calendarId: Long?, addUpcoming: Boolean): Int = LOCK.withLock {
        val t = Template(rule = s.rule.copy(id = "t:${normalizeSender(s.sender)}:${System.currentTimeMillis()}"), mode = mode, calendarId = calendarId)
        store.upsertTemplate(t)
        if (!addUpcoming) return 0
        var n = 0
        val existing = store.ledger().map { it.identity }.toSet()
        Policy.replay(s.events.sortedBy { it.first.received }, now()).filter { it.second.identity !in existing }.forEach { (m, c) ->
            val ms = m.received.toInstant().toEpochMilli()
            val msg = lastScan[m] ?: Msg(Msg.keyOf(m.sender, ms, m.body), m.sender, m.body, ms, ms)
            val d = EventDraft.from(c.copy(ruleId = t.id), t, msg)
            val similar = cal.findSimilar(d).firstOrNull()
            if (similar != null) {
                // Already in your calendar (added by hand): link nothing, add nothing, say so.
                store.log("DUPLICATE", d.title, "Already in your calendar as \"${similar.title}\"", d.identity, msg.key, t.id)
                store.markMessage(msg.key, "DONE", "Already in your calendar as \"${similar.title}\"")
                return@forEach
            }
            val warned = c.warnings - Warning.YEAR_INFERRED
            if (warned.isNotEmpty()) {
                // Same rule as for new SMS: anything with a warning is asked, setup included.
                val why = "check: " + warned.joinToString { it.label }
                store.addPending(PendingType.ASK_INSERT, msg.key, t.id, JSONObject().put("draft", d.toJson()), why)
                store.markMessage(msg.key, "DONE", "Asked at setup: ${c.title} ${fmt(c.start)}")
                return@forEach
            }
            insert(d); n++
            store.markMessage(msg.key, "DONE", "Added at setup: ${c.title} ${fmt(c.start)}")
        }
        n
    }

    companion object {
        private val LOCK = java.util.concurrent.locks.ReentrantLock()
        /** Scan results map back to stored messages, so "Fix" can open the original SMS. */
        @Volatile private var lastScan: Map<SmsMessage, Msg> = emptyMap()
        private val FMT = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM HH:mm", java.util.Locale.ENGLISH)
        fun fmt(t: LocalDateTime): String = t.format(FMT)
        fun fmt(t: ZonedDateTime): String = t.format(FMT)
        private val DAY = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.ENGLISH)
        /** "Mon 26 Oct 14:25", or "Thu 5 Feb (all day)". */
        fun whenText(d: EventDraft): String = if (d.allDay) d.start.format(DAY) + " (all day)" else fmt(d.start)
        fun warningsText(names: List<String>) = names.mapNotNull { n -> Warning.entries.firstOrNull { it.name == n }?.label }.joinToString()
    }
}

/** Runs one stored message again (after Fix), replacing its open "Almost" card. */
fun Processor.reprocess(msgKey: String): String {
    val store = Store.get(ctx)
    store.pending().filter { it.msgKey == msgKey && it.type == Store.PendingType.ALMOST }.forEach {
        store.resolve(it.id)
        ctx.getSystemService(android.app.NotificationManager::class.java).cancel(Notifier.pendingNotif(it.id))
    }
    store.markMessage(msgKey, "NEW")
    processNew()
    return store.outcome(msgKey) ?: "Applied"
}
