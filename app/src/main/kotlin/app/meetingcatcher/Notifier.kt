package app.meetingcatcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest

/** Three quiet channels: Ask, Added, Needs a look. Never heads-up. */
class Notifier(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannels(listOf(
            NotificationChannel(ASK, "Ask me", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Appointments waiting for your OK" },
            NotificationChannel(ADDED, "Added", NotificationManager.IMPORTANCE_LOW).apply { description = "Added automatically, with Undo" },
            NotificationChannel(LOOK, "Needs a look", NotificationManager.IMPORTANCE_LOW).apply { description = "Looked like an appointment but didn't fit" },
        ))
    }

    fun ask(pendingId: Long, d: EventDraft, why: String, type: Store.PendingType, implicitMove: Boolean = false) = post(
        pendingNotif(pendingId), ASK, d.title, "${Processor.whenText(d)} · $why",
        open = MainActivity.openPending(ctx, pendingId),
        actions = listOfNotNull(
            when (type) {
                Store.PendingType.ASK_MOVE -> "Move"
                Store.PendingType.ASK_DELETE -> "Remove"
                else -> "Add"
            } to ActionReceiver.intent(ctx, ActionReceiver.ACCEPT, pendingId),
            // Editing a cancellation makes no sense; its only choices are Remove or Keep.
            when (type) {
                Store.PendingType.ASK_DELETE -> null
                // "Keep both" only when the move is our guess; a stated reschedule replaces the old time.
                Store.PendingType.ASK_MOVE -> if (implicitMove) "Keep both" to ActionReceiver.intent(ctx, ActionReceiver.KEEP_BOTH, pendingId) else null
                else -> "Edit" to MainActivity.openPending(ctx, pendingId, edit = true)
            },
            (if (type == Store.PendingType.ASK_DELETE) "Keep" else "Ignore") to ActionReceiver.intent(ctx, ActionReceiver.DISMISS, pendingId),
        ),
    )

    fun added(activityId: Long, d: EventDraft) = post(
        activityNotif(activityId), ADDED, "Added: ${d.title}", Processor.whenText(d),
        open = MainActivity.openActivity(ctx, activityId),
        actions = listOf(
            "Undo" to MainActivity.openActivity(ctx, activityId, undo = true),
            "Open" to MainActivity.openActivity(ctx, activityId),
        ),
    )

    fun removed(activityId: Long, d: EventDraft) = post(
        activityNotif(activityId), ADDED, "Removed: ${d.title}", "Cancelled by SMS",
        open = MainActivity.openActivity(ctx, activityId),
        actions = listOf("Undo" to MainActivity.openActivity(ctx, activityId, undo = true)),
    )

    fun almost(pendingId: Long, t: Template, m: Msg, reason: String) = post(
        pendingNotif(pendingId), LOOK, "Looks like ${t.name} but didn't fit", reason,
        open = MainActivity.openPending(ctx, pendingId),
        actions = listOf(
            "Add" to MainActivity.openPending(ctx, pendingId, edit = true),
            "Fix" to MainActivity.openFix(ctx, t.id, m.key),
        ),
    )

    fun cancel(id: Int) = nm.cancel(id)

    private fun post(id: Int, channel: String, title: String, text: String, open: PendingIntent, actions: List<Pair<String, PendingIntent>>) {
        if (!Health.granted(ctx, Health.NOTIFY)) return
        val n = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setGroup(channel)
            .setCategory(Notification.CATEGORY_EVENT)
        actions.forEach { (label, pi) -> n.addAction(Notification.Action.Builder(null, label, pi).build()) }
        nm.notify(id, n.build())
    }

    companion object {
        const val ASK = "ask"
        const val ADDED = "added"
        const val LOOK = "look"
        fun pendingNotif(id: Long) = 1_000 + id.toInt()
        fun activityNotif(id: Long) = 500_000 + id.toInt()
    }
}

/** Notification buttons that need no UI: Add and Ignore. */
class ActionReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra(EXTRA_ID, -1)
        val action = intent.action
        val result: PendingResult? = goAsync() // null only when called directly (tests)
        Thread {
            try {
                runCatching {
                    val p = Processor(ctx)
                    when (action) {
                        ACCEPT -> p.accept(id)
                        DISMISS -> p.dismiss(id)
                        KEEP_BOTH -> p.keepBoth(id)
                    }
                }.onFailure { e ->
                    // Keep the card in Inbox and say why, instead of crashing the process.
                    Store.get(ctx).log("ERROR", "Notification action failed", e.message)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(ctx, "MeetingCatcher: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                result?.finish()
            }
        }.start()
    }

    companion object {
        const val ACCEPT = "app.meetingcatcher.ACCEPT"
        const val DISMISS = "app.meetingcatcher.DISMISS"
        const val KEEP_BOTH = "app.meetingcatcher.KEEP_BOTH"
        private const val EXTRA_ID = "id"

        fun intent(ctx: Context, action: String, id: Long): PendingIntent = PendingIntent.getBroadcast(
            ctx, (action.hashCode() * 31 + id).toInt(),
            Intent(ctx, ActionReceiver::class.java).setAction(action).putExtra(EXTRA_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
