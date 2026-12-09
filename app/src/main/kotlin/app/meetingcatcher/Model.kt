package app.meetingcatcher

import app.meetingcatcher.parser.Candidate
import app.meetingcatcher.parser.Kind
import app.meetingcatcher.parser.Mode
import app.meetingcatcher.parser.Rule
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime

/** An SMS as stored locally. [key] dedupes the receiver copy against the provider copy. */
data class Msg(
    val key: String,
    val sender: String,
    val body: String,
    val received: Long,
    val sentAt: Long,
    val providerId: Long? = null,
) {
    companion object {
        /** Same for the broadcast PDU and the content://sms row: sender, SC timestamp (date_sent), body. */
        fun keyOf(sender: String, sentAt: Long, body: String): String {
            val raw = "${app.meetingcatcher.parser.normalizeSender(sender)}|$sentAt|${body.trim()}"
            val d = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            return d.take(10).joinToString("") { "%02x".format(it) }
        }
    }
}

/** A calendar event before it is written: what Ask, Edit, Almost and Quick add all work on. */
data class EventDraft(
    val title: String,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val location: String? = null,
    val subject: String? = null,
    val identity: String? = null,
    val templateId: String? = null,
    val sender: String? = null,
    val kind: Kind = Kind.CREATE,
    val warnings: List<String> = emptyList(),
    val calendarId: Long? = null,
    val reminderMinutes: Int? = 60,
    val excerpt: String? = null,
    val msgKey: String? = null,
    /** Date only (start = local midnight, end = next midnight). Reminder minutes count back from midnight. */
    val allDay: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("title", title); put("start", start.toString()); put("end", end.toString())
        putOpt("location", location); putOpt("subject", subject); putOpt("identity", identity)
        putOpt("templateId", templateId); putOpt("sender", sender); put("kind", kind.name)
        put("warnings", JSONArray(warnings)); putOpt("calendarId", calendarId)
        put("reminderMinutes", reminderMinutes ?: JSONObject.NULL); putOpt("excerpt", excerpt); putOpt("msgKey", msgKey)
        put("allDay", allDay)
    }

    companion object {
        fun fromJson(o: JSONObject) = EventDraft(
            title = o.getString("title"),
            start = LocalDateTime.parse(o.getString("start")),
            end = LocalDateTime.parse(o.getString("end")),
            location = o.optStringOrNull("location"),
            subject = o.optStringOrNull("subject"),
            identity = o.optStringOrNull("identity"),
            templateId = o.optStringOrNull("templateId"),
            sender = o.optStringOrNull("sender"),
            kind = Kind.valueOf(o.optString("kind", "CREATE")),
            warnings = o.optJSONArray("warnings")?.strings().orEmpty(),
            calendarId = if (o.has("calendarId")) o.getLong("calendarId") else null,
            reminderMinutes = o.optIntOrDefault("reminderMinutes", 60),
            excerpt = o.optStringOrNull("excerpt"),
            msgKey = o.optStringOrNull("msgKey"),
            allDay = o.optBoolean("allDay", false),
        )

        fun from(c: Candidate, t: Template, msg: Msg) = EventDraft(
            title = c.title, start = c.start, end = c.end, location = c.location, subject = c.subject,
            identity = c.identity, templateId = t.rule.id, sender = msg.sender, kind = c.kind,
            warnings = c.warnings.map { it.name }, calendarId = t.calendarId,
            reminderMinutes = if (c.allDay) t.allDayReminderMinutes else t.reminderMinutes,
            excerpt = msg.body.take(500), msgKey = msg.key, allDay = c.allDay,
        )
    }
}

/** A Rule plus how its events reach the calendar. */
data class Template(
    val rule: Rule,
    val enabled: Boolean = true,
    val mode: Mode = Mode.ASK,
    val calendarId: Long? = null,
    val reminderMinutes: Int? = 60,
    /** For all-day events: minutes before midnight (900 = 09:00 the day before). */
    val allDayReminderMinutes: Int? = 900,
    val accepts: Int = 0,
    val promotionOffered: Boolean = false,
) {
    val id: String get() = rule.id
    val name: String get() = rule.title.substringBefore(":").substringBefore("{").trim().ifEmpty { rule.source }

    fun toJson(): JSONObject = JSONObject().apply {
        val r = rule
        put("id", r.id); put("source", r.source); put("title", r.title); put("durationMinutes", r.durationMinutes)
        put("mustContain", JSONArray(r.mustContain)); put("ignoreIf", JSONArray(r.ignoreIf))
        putOpt("whenAfter", r.whenAfter); putOpt("whoAfter", r.whoAfter); put("whoWords", r.whoWords)
        putOpt("whereAfter", r.whereAfter); putOpt("whereUntil", r.whereUntil); putOpt("customRegex", r.customRegex)
        put("enabled", enabled); put("mode", mode.name); putOpt("calendarId", calendarId)
        put("reminderMinutes", reminderMinutes ?: JSONObject.NULL); put("allDayReminderMinutes", allDayReminderMinutes ?: JSONObject.NULL)
        put("allDayIfNoTime", r.allDayIfNoTime); put("accepts", accepts); put("promotionOffered", promotionOffered)
    }

    companion object {
        fun fromJson(o: JSONObject) = Template(
            rule = Rule(
                id = o.getString("id"),
                source = o.getString("source"),
                mustContain = o.optJSONArray("mustContain")?.strings().orEmpty(),
                ignoreIf = o.optJSONArray("ignoreIf")?.strings().orEmpty(),
                title = o.optString("title", "{sender}: {subject}"),
                durationMinutes = o.optLong("durationMinutes", 60),
                whenAfter = o.optStringOrNull("whenAfter"),
                whoAfter = o.optStringOrNull("whoAfter"),
                whoWords = o.optInt("whoWords", 3),
                whereAfter = o.optStringOrNull("whereAfter"),
                whereUntil = o.optStringOrNull("whereUntil"),
                customRegex = o.optStringOrNull("customRegex"),
                allDayIfNoTime = o.optBoolean("allDayIfNoTime", false),
            ),
            enabled = o.optBoolean("enabled", true),
            mode = Mode.valueOf(o.optString("mode", "ASK")),
            calendarId = if (o.has("calendarId")) o.getLong("calendarId") else null,
            reminderMinutes = o.optIntOrDefault("reminderMinutes", 60),
            allDayReminderMinutes = o.optIntOrDefault("allDayReminderMinutes", 900),
            accepts = o.optInt("accepts", 0),
            promotionOffered = o.optBoolean("promotionOffered", false),
        )
    }
}

/** Absent key -> [default] (older files); explicit null -> null ("No reminder"). */
fun JSONObject.optIntOrDefault(k: String, default: Int?): Int? = when {
    !has(k) -> default
    isNull(k) -> null
    else -> getInt(k)
}

fun JSONObject.optStringOrNull(k: String): String? = if (has(k) && !isNull(k)) getString(k) else null
fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
