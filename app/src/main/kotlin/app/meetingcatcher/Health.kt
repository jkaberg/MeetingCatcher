package app.meetingcatcher

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Everything that keeps SMS reaching the app on a Samsung phone. Shown at first run and in
 * Settings. Sideloaded apps also need "Allow restricted settings" before SMS can be granted.
 */
object Health {
    enum class Fix { REQUEST_PERMISSIONS, APP_INFO, BATTERY, NOTIFICATIONS, PICK_CALENDAR, NONE }

    data class Check(val title: String, val ok: Boolean, val required: Boolean, val help: String, val fix: Fix)

    val SMS = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
    val CALENDAR = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    val NOTIFY = arrayOf(Manifest.permission.POST_NOTIFICATIONS)
    val ALL = SMS + CALENDAR + NOTIFY
    /** Optional: only to show names instead of numbers in "Add sender". */
    val CONTACTS = arrayOf(Manifest.permission.READ_CONTACTS)

    fun granted(ctx: Context, perms: Array<String>) = perms.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun batteryUnrestricted(ctx: Context) =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    fun backgroundRestricted(ctx: Context) = ctx.getSystemService(ActivityManager::class.java).isBackgroundRestricted

    fun checks(ctx: Context): List<Check> {
        val store = Store.get(ctx)
        val sms = granted(ctx, SMS)
        return listOf(
            Check("Read and receive SMS", sms, true,
                if (sms) "Granted" else "If the permission prompt does nothing: App info → ⋮ → Allow restricted settings, then try again.",
                if (sms) Fix.NONE else Fix.REQUEST_PERMISSIONS),
            Check("Calendar access", granted(ctx, CALENDAR), true, "Needed to add, move and remove events.", Fix.REQUEST_PERMISSIONS),
            Check("Notifications", granted(ctx, NOTIFY), false, "For \"Ask me\", Undo and \"Needs a look\".", Fix.REQUEST_PERMISSIONS),
            Check("Battery: Unrestricted", batteryUnrestricted(ctx), true,
                "Otherwise Samsung may stop SMS from reaching the app. A catch-up scan runs every hour as a fallback.", Fix.BATTERY),
            Check("Background use allowed", !backgroundRestricted(ctx), true,
                "App info → Battery → Allow background activity.", Fix.APP_INFO),
            Check("Not in Sleeping / Deep sleeping apps", true, false,
                "Can't be checked by the app. Settings → Battery → Background usage limits: make sure MeetingCatcher is not listed (or add it to Never sleeping apps).",
                Fix.APP_INFO),
            delivery(store),
            Check("Default calendar chosen", store.defaultCalendarId != null, true, "Where new events go unless a template says otherwise.", Fix.PICK_CALENDAR),
        )
    }

    /**
     * Is background delivery actually working? Based on what happened, not on settings: the hourly
     * catch-up must have run recently, and few SMS should have arrived only through catch-up.
     */
    private fun delivery(store: Store): Check {
        if (!store.setupDone) return Check("Background delivery", true, false, "Checked after setup.", Fix.NONE)
        val now = System.currentTimeMillis()
        val lastRun = store.lastBackgroundRun
        val hours = if (lastRun == 0L) null else (now - lastRun) / 3_600_000
        val stale = hours != null && hours >= 4 // hourly job; 4 h without a run means it is being held back
        val got = store.receivedCount; val lost = store.recoveredCount
        val text = buildString {
            append(if (hours == null) "Background work hasn't run yet. " else "Last background run ${hours}h ago. ")
            append("SMS delivered directly: $got, recovered by catch-up: $lost.")
            if (lost > got && lost >= 3) append(" Most SMS arrive while the app is asleep: set Battery to Unrestricted and add it to Never sleeping apps.")
        }
        return Check("Background delivery", !stale && !(lost > got && lost >= 3), true, text, Fix.APP_INFO)
    }

    /** Required checks that fail (the "Never sleeping" row is advice only). */
    fun problems(ctx: Context) = checks(ctx).filter { it.required && !it.ok }

    fun appInfo(ctx: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    @android.annotation.SuppressLint("BatteryLife") // personal sideload: the user asked for exactly this
    fun batteryRequest(ctx: Context) = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))

    fun notificationSettings(ctx: Context) =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
}
