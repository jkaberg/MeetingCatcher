package app.meetingcatcher

import android.content.Context
import android.provider.Telephony.Sms

/** Reads the system SMS provider (inbox only). RCS never lands here; quick add covers it. */
class SmsSource(private val ctx: Context) {

    // No "LIMIT" in sortOrder: strict SMS providers reject it. Stop reading instead.
    fun inboxAfter(providerId: Long, limit: Int = 2000): List<Msg> = query("${Sms._ID}>?", arrayOf(providerId.toString()), "${Sms._ID} ASC", limit)

    fun all(): List<Msg> = query(null, null, "${Sms._ID} ASC")

    fun maxId(): Long = ctx.contentResolver.query(Sms.Inbox.CONTENT_URI, arrayOf(Sms._ID), null, null, "${Sms._ID} DESC")
        ?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L

    private fun query(sel: String?, args: Array<String>?, order: String, limit: Int = Int.MAX_VALUE): List<Msg> {
        val proj = arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.DATE_SENT)
        return ctx.contentResolver.query(Sms.Inbox.CONTENT_URI, proj, sel, args, order)?.use { c ->
            buildList {
                while (size < limit && c.moveToNext()) {
                    val sender = c.getString(1) ?: continue
                    val body = c.getString(2) ?: continue
                    val sent = c.getLong(4).takeIf { it > 0 } ?: c.getLong(3)
                    add(Msg(Msg.keyOf(sender, sent, body), sender, body, c.getLong(3), sent, c.getLong(0)))
                }
            }
        }.orEmpty()
    }
}
