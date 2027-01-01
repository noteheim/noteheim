package com.noteheim.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

const val REMINDER = "com.noteheim.app.REMINDER"
private const val CHANNEL = "reminders"
const val WEEK = 7 * 24 * 3600_000L

/** The notes to ring for now, and the time of the next one. `rung` gives the time a note has rung for already. */
fun due(notes: List<Message>, now: Long, since: Long, rung: (String) -> Long?): Pair<List<Message>, Long?> {
    val (past, future) = notes.filter { (it.remind_at ?: 0) > since }.partition { it.remind_at!! <= now }
    return past.filter { rung(it.id) != it.remind_at } to future.minOfOrNull { it.remind_at!! }
}

/**
 * Rings for what is due, also for what was missed while the phone was off, and sets the alarm for the next reminder.
 * Never for anything older than this sign-in, or than a week.
 */
fun ring(context: Context, db: Db, outbox: List<Op>) {
    val now = System.currentTimeMillis()
    val since = maxOf(now - WEEK, db.meta("since") ?: now.also { db.put("since", it) })
    db.forgetRung(since)
    val changed = outbox.filter { it.kind == Kind.Remind }
    val stored = (db.reminders(since) + changed.mapNotNull { db.get(it.id) }).distinctBy { it.id }
    // Only their changes. This runs after every saved note, and the outbox can have all the notes of a phone.
    val ids = (stored.map { it.id } + changed.map { it.id }).toSet()
    val notes = overlay(stored.filter { !it.deleted }, outbox.filter { it.id in ids })
    val (due, next) = due(notes, now, since) { db.meta("rung:$it") }
    val manager = context.getSystemService(NotificationManager::class.java)
    // Without the permission they stay due, and ring once it is given.
    if (canRing(context)) for (m in due) {
        show(context, manager, m)
        db.put("rung:${m.id}", m.remind_at!!)
    }
    alarm(context, next)
}

/** False when they are turned off in the settings of the phone, all of the app's or only the reminders. */
fun canRing(context: Context) = context.getSystemService(NotificationManager::class.java).run {
    areNotificationsEnabled() && getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

/**
 * False when reminders can ring late, until exact alarms are allowed in the settings of the phone. They always are in the
 * APK, except on Android 12, where they can be turned off. In the app from Google Play they start turned off from Android 14 on.
 */
fun exact(context: Context) = Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

/** Where they are allowed. Only when [exact] is false, older versions don't have it. */
@RequiresApi(31)
fun allowExact(context: Context) =
    context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null)))

/** Null when there is nothing to wait for. */
fun alarm(context: Context, at: Long?) {
    val alarms = context.getSystemService(AlarmManager::class.java)
    val intent = PendingIntent.getBroadcast(context, 0, Intent(context, ReminderReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    when {
        at == null -> alarms.cancel(intent)
        exact(context) -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        else -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
    }
}

private fun show(context: Context, manager: NotificationManager, m: Message) {
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
    val open = Intent(context, MainActivity::class.java).setAction(REMINDER).putExtra("id", m.id)
    // The same rule as in web/src/lib/reminders.ts.
    val text = m.preview?.title?.ifEmpty { null } ?: readable(m.body).ifEmpty { m.files.joinToString { it.name } }
    val notification = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.mark)
        .setColor(context.getColor(R.color.marigold))
        // Android adds the name of the app by itself when the notification is expanded, and before 12 always.
        .setContentTitle(if (Build.VERSION.SDK_INT < 31) "Reminder" else "Reminder • Noteheim")
        .setContentText(text.take(300))
        .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle("Reminder").bigText(text.take(300)))
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(PendingIntent.getActivity(context, m.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .build()
    manager.notify(m.id, 0, notification)
}

/** The alarm. Android forgets it when the phone restarts and when the app is updated, so it's set again then, and once exact ones are allowed. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        MainScope().launch {
            try {
                Repo.ready()
                Repo.ring().join()
            } finally {
                result.finish()
            }
        }
    }
}

/** Finds out about reminders that were set on other devices while the app is closed, if [Push] didn't bring them. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Main) {
        Repo.catchUp()
        Result.success()
    }

    companion object {
        fun schedule(context: Context, minutes: Long) {
            val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val work = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES).setConstraints(connected).build()
            // UPDATE keeps the time of the last run, KEEP would keep the old interval too.
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.UPDATE, work)
        }

        fun cancel(context: Context) = WorkManager.getInstance(context).cancelUniqueWork("sync")
    }
}
