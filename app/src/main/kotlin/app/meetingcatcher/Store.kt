package app.meetingcatcher

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.meetingcatcher.parser.LedgerEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime

/**
 * Local state. Plain SQLite (no Room) keeps the app free of annotation processing.
 * - messages: every SMS seen since setup, deduped by [Msg.key]
 * - ledger: events we wrote (source of truth; the DESCRIPTION marker `[mc:id]` is the backup link)
 * - pending: things waiting for the user (Ask, Almost, new-sender suggestion, promotion)
 * - activity: what happened, with an undo payload
 */
class Store private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "meetingcatcher.db", null, 1) {

    private val templatesFile = File(ctx.filesDir, "templates.json")
    private val prefs = ctx.getSharedPreferences("mc", Context.MODE_PRIVATE)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE messages(key TEXT PRIMARY KEY, sender TEXT NOT NULL, body TEXT NOT NULL, received INTEGER NOT NULL, sent_at INTEGER NOT NULL, provider_id INTEGER, state TEXT NOT NULL, outcome TEXT, processed_at INTEGER)")
        db.execSQL("CREATE INDEX messages_received ON messages(received)")
        db.execSQL("CREATE INDEX messages_sender ON messages(sender)")
        db.execSQL("CREATE TABLE ledger(identity TEXT PRIMARY KEY, event_id INTEGER NOT NULL, calendar_id INTEGER, template_id TEXT, sender TEXT NOT NULL, subject TEXT, start TEXT NOT NULL, end_ TEXT NOT NULL, title TEXT NOT NULL, location TEXT, reminder INTEGER, excerpt TEXT, all_day INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, msg_key TEXT, created INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE pending(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, msg_key TEXT, template_id TEXT, payload TEXT NOT NULL, reason TEXT, created INTEGER NOT NULL, resolved INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE activity(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, type TEXT NOT NULL, title TEXT NOT NULL, detail TEXT, identity TEXT, msg_key TEXT, template_id TEXT, undo TEXT, undone INTEGER NOT NULL DEFAULT 0)")
    }

    /**
     * Version 1 is the first installed schema. Every later schema change bumps the version in the
     * constructor and adds a step here (ALTER TABLE ...), so an update never loses the ledger.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // if (oldVersion < 2) db.execSQL("ALTER TABLE ...")
    }

    // ---- settings -------------------------------------------------------------------------

    var setupDone: Boolean
        get() = prefs.getBoolean("setupDone", false)
        set(v) = prefs.edit().putBoolean("setupDone", v).apply()
    var defaultCalendarId: Long?
        get() = prefs.getLong("defaultCalendar", -1).takeIf { it >= 0 }
        set(v) = prefs.edit().putLong("defaultCalendar", v ?: -1).apply()
    /** Highest content://sms _id already looked at by the catch-up scan. */
    var lastProviderId: Long
        get() = prefs.getLong("lastProviderId", -1)
        set(v) = prefs.edit().putLong("lastProviderId", v).apply()
    /** Last time background work ran; a long gap means the system is killing the app. */
    var lastBackgroundRun: Long
        get() = prefs.getLong("lastBackgroundRun", 0)
        set(v) = prefs.edit().putLong("lastBackgroundRun", v).apply()
    var lastReceiverHit: Long
        get() = prefs.getLong("lastReceiverHit", 0)
        set(v) = prefs.edit().putLong("lastReceiverHit", v).apply()
    /** SMS the broadcast receiver delivered vs. ones only the catch-up scan found (broadcast lost). */
    var receivedCount: Int
        get() = prefs.getInt("receivedCount", 0)
        set(v) = prefs.edit().putInt("receivedCount", v).apply()
    var recoveredCount: Int
        get() = prefs.getInt("recoveredCount", 0)
        set(v) = prefs.edit().putInt("recoveredCount", v).apply()
    var dismissedSenders: Set<String>
        get() = prefs.getStringSet("dismissedSenders", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("dismissedSenders", v).apply()

    // ---- templates (a JSON file, easy to back up or hand-edit) ------------------------------

    @Synchronized fun templates(): List<Template> =
        if (!templatesFile.exists()) emptyList()
        else JSONArray(templatesFile.readText()).let { a -> (0 until a.length()).map { Template.fromJson(a.getJSONObject(it)) } }

    @Synchronized fun saveTemplates(list: List<Template>) {
        val tmp = File(templatesFile.path + ".tmp")
        tmp.writeText(JSONArray(list.map { it.toJson() }).toString(2))
        tmp.renameTo(templatesFile)
    }

    fun template(id: String?): Template? = id?.let { i -> templates().firstOrNull { it.id == i } }

    /** Replaces in place: order matters (first matching template of a sender wins). */
    @Synchronized fun upsertTemplate(t: Template) {
        val list = templates()
        saveTemplates(if (list.any { it.id == t.id }) list.map { if (it.id == t.id) t else it } else list + t)
    }

    /** Read-modify-write under the same lock, so concurrent saves don't drop each other's changes. */
    @Synchronized fun updateTemplate(id: String, f: (Template) -> Template) {
        template(id)?.let { upsertTemplate(f(it)) }
    }

    @Synchronized fun deleteTemplate(id: String) = saveTemplates(templates().filter { it.id != id })

    // ---- messages -------------------------------------------------------------------------

    /** Returns true when the message was new. */
    fun addMessage(m: Msg, state: String = "NEW"): Boolean = writableDatabase.insertWithOnConflict(
        "messages", null,
        ContentValues().apply {
            put("key", m.key); put("sender", m.sender); put("body", m.body); put("received", m.received)
            put("sent_at", m.sentAt); put("provider_id", m.providerId); put("state", state)
        },
        SQLiteDatabase.CONFLICT_IGNORE,
    ) != -1L

    /** Same sender and body within 10 minutes: the broadcast copy of a provider row (or vice versa). */
    fun hasSimilar(m: Msg): Boolean {
        val window = 10 * 60_000L
        return query("SELECT * FROM messages WHERE body=? AND received BETWEEN ? AND ?",
            m.body, (m.received - window).toString(), (m.received + window).toString()) { it.msg() }
            .any { app.meetingcatcher.parser.normalizeSender(it.sender).takeLast(8) == app.meetingcatcher.parser.normalizeSender(m.sender).takeLast(8) }
    }

    /** NEW, plus PROCESSING left behind by a crash or a killed process. */
    fun newMessages(): List<Msg> = query("SELECT * FROM messages WHERE state IN ('NEW','PROCESSING') ORDER BY received") { it.msg() }

    fun markMessage(key: String, state: String, outcome: String? = null) =
        writableDatabase.execSQL(
            "UPDATE messages SET state=?, outcome=COALESCE(?, outcome), processed_at=? WHERE key=?",
            arrayOf(state, outcome, System.currentTimeMillis(), key),
        )

    /** A processed SMS for the Messages tab. HISTORY = arrived before setup (only used for suggestions). */
    data class Processed(val msg: Msg, val state: String, val outcome: String?, val processedAt: Long?)

    fun processed(limit: Int = 300, includeHistory: Boolean = false): List<Processed> =
        query("SELECT * FROM messages ${if (includeHistory) "" else "WHERE state!='HISTORY'"} ORDER BY received DESC LIMIT $limit") {
            Processed(it.msg(), it.str("state")!!, it.str("outcome"),
                if (it.isNull(it.getColumnIndexOrThrow("processed_at"))) null else it.long("processed_at"))
        }

    fun outcome(key: String): String? = query("SELECT outcome FROM messages WHERE key=?", key) { it.getString(0) }.firstOrNull()

    fun messageCounts(): Map<String, Int> =
        query("SELECT state, COUNT(*) FROM messages GROUP BY state") { it.getString(0) to it.getInt(1) }.toMap()

    fun message(key: String?): Msg? = key?.let { k -> query("SELECT * FROM messages WHERE key=?", k) { it.msg() }.firstOrNull() }

    data class SenderInfo(val sender: String, val count: Int, val last: Long, val lastBody: String)

    /** Every sender seen (history included), most recent first. */
    fun senders(): List<SenderInfo> =
        query("SELECT sender, body, received FROM messages ORDER BY received DESC") { Triple(it.getString(0), it.getString(1), it.getLong(2)) }
            .groupBy { app.meetingcatcher.parser.normalizeSender(it.first) }
            .map { (_, rows) -> SenderInfo(rows.first().first, rows.size, rows.first().third, rows.first().second) }
            .sortedByDescending { it.last }

    fun messagesFrom(sender: String): List<Msg> =
        query("SELECT * FROM messages ORDER BY received DESC") { it.msg() }
            .filter { app.meetingcatcher.parser.normalizeSender(it.sender) == app.meetingcatcher.parser.normalizeSender(sender) }

    private fun Cursor.msg() = Msg(
        key = str("key")!!, sender = str("sender")!!, body = str("body")!!, received = long("received"),
        sentAt = long("sent_at"), providerId = if (isNull(getColumnIndexOrThrow("provider_id"))) null else long("provider_id"),
    )

    // ---- ledger ---------------------------------------------------------------------------

    fun ledger(): List<LedgerEntry> = query("SELECT * FROM ledger") {
        LedgerEntry(
            identity = it.str("identity")!!, eventId = it.long("event_id"), sender = it.str("sender")!!,
            subject = it.str("subject"), start = LocalDateTime.parse(it.str("start")),
            status = LedgerEntry.Status.valueOf(it.str("status")!!),
        )
    }

    fun putLedger(d: EventDraft, eventId: Long, calendarId: Long, status: LedgerEntry.Status = LedgerEntry.Status.ACTIVE) {
        val id = d.identity ?: return
        writableDatabase.insertWithOnConflict(
            "ledger", null,
            ContentValues().apply {
                put("identity", id); put("event_id", eventId); put("calendar_id", calendarId)
                put("template_id", d.templateId); put("sender", d.sender.orEmpty()); put("subject", d.subject)
                put("start", d.start.toString()); put("end_", d.end.toString()); put("title", d.title)
                put("location", d.location); put("reminder", d.reminderMinutes); put("excerpt", d.excerpt)
                put("all_day", if (d.allDay) 1 else 0)
                put("status", status.name); put("msg_key", d.msgKey); put("created", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun setLedgerStatus(identity: String, status: LedgerEntry.Status) =
        writableDatabase.execSQL("UPDATE ledger SET status=? WHERE identity=?", arrayOf(status.name, identity))

    /** The written event as a draft (for undoing a move or a removal). */
    fun ledgerDraft(identity: String): Pair<EventDraft, Long>? =
        query("SELECT * FROM ledger WHERE identity=?", identity) {
            EventDraft(
                title = it.str("title")!!, start = LocalDateTime.parse(it.str("start")), end = LocalDateTime.parse(it.str("end_")),
                subject = it.str("subject"), identity = identity, templateId = it.str("template_id"), sender = it.str("sender"),
                calendarId = if (it.isNull(it.getColumnIndexOrThrow("calendar_id"))) null else it.long("calendar_id"),
                msgKey = it.str("msg_key"), location = it.str("location"), excerpt = it.str("excerpt"),
                reminderMinutes = if (it.isNull(it.getColumnIndexOrThrow("reminder"))) null else it.long("reminder").toInt(),
                allDay = it.long("all_day") != 0L,
            ) to it.long("event_id")
        }.firstOrNull()

    fun hasLedger(identity: String): Boolean = query("SELECT 1 FROM ledger WHERE identity=?", identity) { 1 }.isNotEmpty()

    fun ledgerEventId(identity: String): Long? =
        query("SELECT event_id FROM ledger WHERE identity=?", identity) { it.getLong(0) }.firstOrNull()

    /** Renames a row to the moved appointment's identity; an old undone/cancelled row with that identity is dropped. */
    fun moveLedger(oldIdentity: String, newIdentity: String, d: EventDraft) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (newIdentity != oldIdentity) db.execSQL("DELETE FROM ledger WHERE identity=?", arrayOf(newIdentity))
            db.execSQL(
                "UPDATE ledger SET identity=?, start=?, end_=?, title=?, subject=?, all_day=?, reminder=?, status='ACTIVE' WHERE identity=?",
                arrayOf(newIdentity, d.start.toString(), d.end.toString(), d.title, d.subject, if (d.allDay) 1 else 0, d.reminderMinutes, oldIdentity),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun identityForEvent(eventId: Long): String? =
        query("SELECT identity FROM ledger WHERE event_id=?", eventId.toString()) { it.getString(0) }.firstOrNull()

    // ---- pending --------------------------------------------------------------------------

    enum class PendingType { ASK_INSERT, ASK_MOVE, ASK_DELETE, ALMOST, NEW_SENDER, PROMOTE }

    data class Pending(
        val id: Long, val type: PendingType, val msgKey: String?, val templateId: String?,
        val payload: JSONObject, val reason: String?, val created: Long,
    ) {
        val draft: EventDraft? get() = payload.optJSONObject("draft")?.let(EventDraft::fromJson)
    }

    fun addPending(type: PendingType, msgKey: String?, templateId: String?, payload: JSONObject, reason: String?): Long =
        writableDatabase.insert("pending", null, ContentValues().apply {
            put("type", type.name); put("msg_key", msgKey); put("template_id", templateId)
            put("payload", payload.toString()); put("reason", reason); put("created", System.currentTimeMillis())
        })

    fun pending(): List<Pending> = query("SELECT * FROM pending WHERE resolved=0 ORDER BY created DESC") { it.pendingRow() }

    fun pending(id: Long): Pending? = query("SELECT * FROM pending WHERE id=?", id.toString()) { it.pendingRow() }.firstOrNull()

    fun hasPending(type: PendingType, templateOrSender: String): Boolean =
        query("SELECT id FROM pending WHERE resolved=0 AND type=? AND template_id=?", type.name, templateOrSender) { 1 }.isNotEmpty()

    /** An Ask card for this appointment is already open (booking and reminder both arrived). */
    fun openPendingFor(identity: String?): Boolean =
        identity != null && pending().any { it.draft?.identity == identity }

    fun resolve(id: Long) = writableDatabase.execSQL("UPDATE pending SET resolved=1 WHERE id=?", arrayOf(id))

    private fun Cursor.pendingRow() = Pending(
        id = long("id"), type = PendingType.valueOf(str("type")!!), msgKey = str("msg_key"), templateId = str("template_id"),
        payload = JSONObject(str("payload")!!), reason = str("reason"), created = long("created"),
    )

    // ---- activity -------------------------------------------------------------------------

    data class Activity(
        val id: Long, val ts: Long, val type: String, val title: String, val detail: String?,
        val identity: String?, val msgKey: String?, val templateId: String?, val undo: JSONObject?, val undone: Boolean,
    )

    fun log(type: String, title: String, detail: String?, identity: String? = null, msgKey: String? = null, templateId: String? = null, undo: JSONObject? = null): Long =
        writableDatabase.insert("activity", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("type", type); put("title", title); put("detail", detail)
            put("identity", identity); put("msg_key", msgKey); put("template_id", templateId); put("undo", undo?.toString())
        })

    fun activity(limit: Int = 300): List<Activity> = query("SELECT * FROM activity ORDER BY ts DESC LIMIT $limit") { it.activityRow() }

    fun activity(id: Long): Activity? = query("SELECT * FROM activity WHERE id=?", id.toString()) { it.activityRow() }.firstOrNull()

    fun markUndone(id: Long) = writableDatabase.execSQL("UPDATE activity SET undone=1 WHERE id=?", arrayOf(id))

    private fun Cursor.activityRow() = Activity(
        id = long("id"), ts = long("ts"), type = str("type")!!, title = str("title")!!, detail = str("detail"),
        identity = str("identity"), msgKey = str("msg_key"), templateId = str("template_id"),
        undo = str("undo")?.let(::JSONObject), undone = long("undone") != 0L,
    )

    // ---- helpers --------------------------------------------------------------------------

    private fun <T> query(sql: String, vararg args: String, map: (Cursor) -> T): List<T> =
        readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(map(c)) } }

    private fun Cursor.str(col: String): String? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
    private fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))

    companion object {
        @Volatile private var instance: Store? = null
        fun get(ctx: Context): Store = instance ?: synchronized(this) {
            instance ?: Store(ctx.applicationContext).also { instance = it }
        }
    }
}
