package app.meetingcatcher

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract.Calendars as Cal
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import app.meetingcatcher.parser.OSLO

/**
 * CalendarContract access as a normal (non-sync-adapter) app. No ExtendedProperties: the provider
 * rejects them from non-sync adapters. The DESCRIPTION ends with `[mc:identity]`.
 */
class Calendars(private val ctx: Context) {
    data class Info(val id: Long, val name: String, val account: String, val color: Int, val primary: Boolean)

    /** Writable, visible, synced calendars; Google primary calendars first. */
    fun writable(): List<Info> {
        val proj = arrayOf(Cal._ID, Cal.CALENDAR_DISPLAY_NAME, Cal.ACCOUNT_NAME, Cal.CALENDAR_COLOR, Cal.IS_PRIMARY, Cal.OWNER_ACCOUNT, Cal.ACCOUNT_TYPE)
        val sel = "${Cal.VISIBLE}=1 AND ${Cal.SYNC_EVENTS}=1 AND ${Cal.CALENDAR_ACCESS_LEVEL}>=${Cal.CAL_ACCESS_CONTRIBUTOR}"
        return ctx.contentResolver.query(Cal.CONTENT_URI, proj, sel, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val primary = c.getInt(4) == 1 || (c.getString(6) == "com.google" && c.getString(5) == c.getString(2))
                    add(Info(c.getLong(0), c.getString(1) ?: "?", c.getString(2) ?: "", c.getInt(3), primary))
                }
            }
        }.orEmpty().sortedWith(compareByDescending<Info> { it.primary }.thenBy { it.name })
    }

    fun insert(d: EventDraft, calendarId: Long): Long {
        val uri = ctx.contentResolver.insert(Events.CONTENT_URI, values(d).apply { put(Events.CALENDAR_ID, calendarId) })
            ?: error("calendar insert refused")
        val id = ContentUris.parseId(uri)
        d.reminderMinutes?.let { m ->
            ctx.contentResolver.insert(Reminders.CONTENT_URI, ContentValues().apply {
                put(Reminders.EVENT_ID, id); put(Reminders.MINUTES, m); put(Reminders.METHOD, Reminders.METHOD_ALERT)
            })
        }
        return id
    }

    /** Moves an event to the draft's time (and title/location); returns false when the event is gone. */
    fun update(eventId: Long, d: EventDraft): Boolean {
        val v = ContentValues().apply {
            times(d)
            put(Events.TITLE, d.title)
            d.location?.let { put(Events.EVENT_LOCATION, it) }
            // Keep the marker in step with the ledger's (new) identity.
            if (d.identity != null) put(Events.DESCRIPTION, description(d))
        }
        val ok = ctx.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), v.apply {
            put(Events.HAS_ALARM, if (d.reminderMinutes != null) 1 else 0)
        }, null, null) > 0
        if (ok) {
            // Timed <-> all-day changes what the minutes mean: rewrite the reminder.
            ctx.contentResolver.delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID}=?", arrayOf(eventId.toString()))
            d.reminderMinutes?.let { addReminder(eventId, it) }
        }
        return ok
    }

    private fun addReminder(eventId: Long, minutes: Int) {
        ctx.contentResolver.insert(Reminders.CONTENT_URI, ContentValues().apply {
            put(Reminders.EVENT_ID, eventId); put(Reminders.MINUTES, minutes); put(Reminders.METHOD, Reminders.METHOD_ALERT)
        })
    }

    fun delete(eventId: Long): Boolean =
        ctx.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), null, null) > 0

    fun exists(eventId: Long): Boolean =
        ctx.contentResolver.query(
            ContentUris.withAppendedId(Events.CONTENT_URI, eventId), arrayOf(Events._ID, Events.DELETED), null, null, null,
        )?.use { it.moveToFirst() && it.getInt(1) == 0 } ?: false

    /** Re-finds an event by its description marker when the ledger's _ID went stale (e.g. after re-sync). */
    fun findByMarker(identity: String): Long? =
        ctx.contentResolver.query(
            Events.CONTENT_URI, arrayOf(Events._ID), "${Events.DESCRIPTION} LIKE ? AND ${Events.DELETED}=0",
            arrayOf("%${marker(identity)}%"), null,
        )?.use { if (it.moveToFirst()) it.getLong(0) else null }

    data class Existing(val eventId: Long, val title: String, val start: java.time.LocalDateTime, val allDay: Boolean)

    /**
     * Events you made yourself (no `[mc:` marker) that look like the same appointment, in any
     * visible calendar: a timed event starting within ±15 min, or an all-day event that day whose
     * title shares a word with ours. Recurring events are included (Instances table).
     */
    fun findSimilar(d: EventDraft): List<Existing> = runCatching {
        val zone = if (d.allDay) java.time.ZoneOffset.UTC else OSLO
        val from = d.start.minusMinutes(if (d.allDay) 0 else 15).atZone(zone).toInstant().toEpochMilli()
        val to = (if (d.allDay) d.start.plusDays(1) else d.start.plusMinutes(15)).atZone(zone).toInstant().toEpochMilli()
        val proj = arrayOf(Instances.EVENT_ID, Instances.TITLE, Instances.BEGIN, Instances.ALL_DAY, Instances.DESCRIPTION, Instances.VISIBLE, Instances.RRULE)
        Instances.query(ctx.contentResolver, proj, from, to)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (c.getInt(5) == 0 || (c.getString(4) ?: "").contains("[mc:")) continue
                    val allDay = c.getInt(3) == 1
                    val begin = java.time.Instant.ofEpochMilli(c.getLong(2)).atZone(if (allDay) java.time.ZoneOffset.UTC else OSLO).toLocalDateTime()
                    val title = c.getString(1) ?: ""
                    val match = if (d.allDay) allDay && begin.toLocalDate() == d.start.toLocalDate() && sharesWord(title, d.title)
                    // Timed: same title word, or a one-off event at that time (a daily standup is not it).
                    else !allDay && kotlin.math.abs(java.time.Duration.between(begin, d.start).toMinutes()) <= 15 &&
                        (sharesWord(title, d.title) || c.getString(6).isNullOrEmpty())
                    if (match) add(Existing(c.getLong(0), title, begin, allDay))
                }
            }
        }.orEmpty()
    }.getOrDefault(emptyList())

    private fun sharesWord(a: String, b: String): Boolean {
        val words = { s: String -> s.lowercase().split(Regex("[^\\p{L}\\d]+")).filter { it.length >= 4 }.toSet() }
        return (words(a) intersect words(b)).isNotEmpty()
    }

    /** Ledger id if still valid, otherwise the marker search. */
    fun resolve(eventId: Long, identity: String?): Long? =
        if (exists(eventId)) eventId else identity?.let(::findByMarker)

    /** All-day events must be UTC midnights with timezone UTC; timed ones are Oslo wall-clock. */
    private fun ContentValues.times(d: EventDraft) {
        if (d.allDay) {
            val day = d.start.toLocalDate()
            put(Events.DTSTART, day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli())
            put(Events.DTEND, day.plusDays(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli())
            put(Events.EVENT_TIMEZONE, "UTC")
            put(Events.ALL_DAY, 1)
        } else {
            put(Events.DTSTART, d.start.atZone(OSLO).toInstant().toEpochMilli())
            put(Events.DTEND, d.end.atZone(OSLO).toInstant().toEpochMilli())
            put(Events.EVENT_TIMEZONE, OSLO.id)
            put(Events.ALL_DAY, 0)
        }
    }

    private fun values(d: EventDraft) = ContentValues().apply {
        times(d)
        put(Events.TITLE, d.title)
        d.location?.let { put(Events.EVENT_LOCATION, it) }
        put(Events.DESCRIPTION, description(d))
        put(Events.HAS_ALARM, if (d.reminderMinutes != null) 1 else 0)
    }

    private fun description(d: EventDraft) = buildString {
        d.sender?.let { append("SMS from ").append(it).append(":\n") }
        d.excerpt?.let { append(it.trim()).append("\n\n") }
        append("Added by MeetingCatcher")
        d.identity?.let { append(' ').append(marker(it)) }
    }

    companion object {
        fun marker(identity: String) = "[mc:$identity]"
        fun viewUri(eventId: Long) = ContentUris.withAppendedId(Events.CONTENT_URI, eventId)
    }
}
