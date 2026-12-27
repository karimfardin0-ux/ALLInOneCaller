package app.peacemode

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build

internal class ModeEndScheduler(private val context: Context, private val queue: ModeAlarmQueue) {
    private var last: Pair<Long?, Boolean>? = null

    fun sync(session: Session?, mode: Mode?, time: Moment, force: Boolean) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val end = session?.takeIf {
            mode?.alarm?.enabled == true && it.kind != SessionKind.BREAK && (!it.isPaused || it.isWallTimed)
        }?.expectedEnd(time)
        val at = listOfNotNull(end, queue.next(time.wall)).minOrNull()
        val exact = platformOr("Cannot check alarm access", false) { canScheduleWakeAlarm(manager) }
        val desired = at to exact
        if (!force && last == desired) return
        last = null
        val broadcast = modeAlarmBroadcast(context, ModeEndAlarmReceiver.RING, 5600)
        platformOr("Cannot schedule the mode-end alarm", Unit) {
            if (at == null) {
                manager.cancel(broadcast)
            } else {
                val trigger = at.coerceAtLeast(System.currentTimeMillis() + 250L)
                if (exact) {
                    try {
                        // A user-facing alarm clock is eligible to wake the device even in idle.
                        manager.setAlarmClock(AlarmManager.AlarmClockInfo(trigger, PeacePlatform.activityIntent(context, 5601)),
                            broadcast)
                    } catch (_: RuntimeException) {
                        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, broadcast)
                        return@platformOr
                    }
                } else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, broadcast)
            }
            last = desired
        }
    }
}

internal fun canScheduleWakeAlarm(manager: AlarmManager): Boolean =
    Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

internal fun modeAlarmBroadcast(context: Context, action: String, request: Int, id: String? = null): PendingIntent =
    PendingIntent.getBroadcast(context, request,
        Intent(context, ModeEndAlarmReceiver::class.java).setAction(action).apply {
            if (id != null) {
                data = Uri.fromParts("peace-alarm", id, null)
                putExtra("mode_alarm_id", id)
            }
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

internal fun modeAlarmScreen(context: Context, id: String): Intent =
    Intent(context, ModeAlarmActivity::class.java).setData(Uri.fromParts("peace-alarm", id, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("mode_alarm_id", id)

internal fun startModeAlarmAudio(context: Context, id: String): Boolean =
    platformOr("Cannot start alarm audio", false) {
        context.startForegroundService(Intent(context, ModeAlarmService::class.java).putExtra("mode_alarm_id", id))
        true
    }

class ModeEndAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            RING -> platformOr("Cannot open the mode-end alarm", Unit) {
                val alarm = PeaceEngine.get(context).claimModeAlarm() ?: return@platformOr
                if (!startModeAlarmAudio(context, alarm.id)) ModeAlarmNotices.showFallback(context, alarm)
            }
            DISMISS, SNOOZE -> intent.getStringExtra("mode_alarm_id")?.let {
                finishModeAlarm(context, it, intent.action == SNOOZE)
            }
        }
    }

    companion object {
        const val RING = "app.peacemode.MODE_ALARM"
        const val DISMISS = "app.peacemode.DISMISS_MODE_ALARM"
        const val SNOOZE = "app.peacemode.SNOOZE_MODE_ALARM"
    }
}

internal fun finishModeAlarm(context: Context, id: String, snooze: Boolean): Boolean =
    platformOr("Cannot update mode-end alarm", false) {
        val engine = PeaceEngine.get(context)
        val wasRinging = engine.store.modeAlarms.ringing(engine.now().wall)?.id == id
        if (!engine.finishModeAlarm(id, snooze)) return@platformOr false
        if (wasRinging) {
            context.stopService(Intent(context, ModeAlarmService::class.java))
            ModeAlarmNotices.cancel(context)
        }
        true
    }
