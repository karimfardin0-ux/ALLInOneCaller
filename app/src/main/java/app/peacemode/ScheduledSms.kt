package app.peacemode

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.concurrent.Executors

internal data class SchedulePreset(val title: String, val time: Long)

internal fun schedulePresets(now: java.time.ZonedDateTime): List<SchedulePreset> {
    val today = now.toLocalDate()
    val later = now.plusHours(1).withSecond(0).withNano(0)
    val tonight = today.atTime(20, 0).atZone(now.zone)
    val tomorrow = today.plusDays(1).atTime(9, 0).atZone(now.zone)
    return buildList {
        if (later.toLocalDate() == today && later != tonight)
            add(SchedulePreset("Later today", later.toInstant().toEpochMilli()))
        if (tonight.isAfter(now)) add(SchedulePreset("Tonight", tonight.toInstant().toEpochMilli()))
        add(SchedulePreset("Tomorrow morning", tomorrow.toInstant().toEpochMilli()))
    }.sortedBy { it.time }
}

internal object ScheduledSms {
    val worker = Executors.newSingleThreadExecutor()

    @Synchronized
    fun rearm(engine: PeaceEngine) {
        val context = engine.context
        val alarm = checkNotNull(context.getSystemService(AlarmManager::class.java))
        val intent = PendingIntent.getBroadcast(context, 0, Intent(context, ScheduledSmsReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val time = engine.store.chat.nextSchedule()
        if (time == null) {
            alarm.cancel(intent)
            return
        }
        val trigger = maxOf(time, System.currentTimeMillis() + 250L)
        if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
            try {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
                return
            } catch (_: SecurityException) {
                // Exact alarm access can be revoked between the check and the call.
            }
        }
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
    }
}

class ScheduledSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        ScheduledSms.worker.execute {
            try {
                val engine = PeaceEngine.get(context)
                try {
                    for (message in engine.store.chat.claimDue(System.currentTimeMillis())) {
                        val id = message.id ?: continue
                        val sent = platformOr("Scheduled SMS could not be submitted", null) {
                            CallerSms.sendManual(engine, message.address, message.body, message.subscription, id)
                        }
                        if (sent == null) platformOr("Cannot mark scheduled SMS failure", Unit) {
                            engine.store.chat.fail(id)
                        }
                    }
                } finally {
                    platformOr("Cannot rearm scheduled SMS", Unit) { ScheduledSms.rearm(engine) }
                    CallerSms.changed()
                }
            } finally {
                pending.finish()
            }
        }
    }
}
