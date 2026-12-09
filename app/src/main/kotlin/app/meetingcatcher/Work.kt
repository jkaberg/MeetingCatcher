package app.meetingcatcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * SMS_RECEIVED: store the raw message, then process it inside goAsync (fast enough, and not
 * held back by Doze). An expedited worker is the fallback. Multipart bodies are concatenated.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return
        val result: PendingResult? = goAsync() // null only when called outside a broadcast (tests)
        Thread {
            try {
                val sender = parts[0].displayOriginatingAddress ?: return@Thread
                val body = parts.joinToString("") { it.displayMessageBody ?: "" }
                receive(ctx, sender, body, parts[0].timestampMillis)
            } finally {
                result?.finish()
            }
        }.start()
    }

    companion object {
        fun receive(ctx: Context, sender: String, body: String, sentAt: Long) {
            val store = Store.get(ctx)
            if (!store.setupDone) return
            val m = Msg(Msg.keyOf(sender, sentAt, body), sender, body, System.currentTimeMillis(), sentAt)
            store.lastReceiverHit = m.received
            // A catch-up that ran first may already hold the provider copy of this SMS.
            if (!store.hasSimilar(m) && store.addMessage(m)) store.receivedCount += 1
            // Handle it right here: parsing takes milliseconds and the calendar write well
            // under a second, within the receiver's ~10 s. Doze can delay WorkManager, but
            // not an SMS broadcast. The worker is only the fallback if this fails.
            val ok = runCatching { Processor(ctx).tryProcessNew() }.getOrDefault(false)
            if (!ok || store.newMessages().isNotEmpty()) Work.processNow(ctx)
        }
    }
}

class ProcessWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val store = Store.get(applicationContext)
        if (!store.setupDone) return Result.success()
        store.lastBackgroundRun = System.currentTimeMillis()
        val p = Processor(applicationContext)
        runCatching { p.catchUp() } // READ_SMS may be revoked; the receiver copy still gets processed
        p.processNew()
        return Result.success()
    }
}

object Work {
    fun processNow(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<ProcessWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("process", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /**
     * Catch-up scan every hour. It costs one indexed query (`_id > last`), and it is the safety net
     * when Samsung/Android kill the idle app and the SMS broadcast is lost.
     */
    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<ProcessWorker>(CATCHUP_HOURS, TimeUnit.HOURS).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("catchup", ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    const val CATCHUP_HOURS = 1L
}

/** After reboot or an app update nothing runs until something wakes us: catch up right away. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Store.get(ctx).setupDone) return
        Work.schedule(ctx)
        Work.processNow(ctx)
    }
}
