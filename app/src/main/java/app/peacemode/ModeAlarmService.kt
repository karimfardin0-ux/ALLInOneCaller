package app.peacemode

import android.app.Notification
import android.app.ActivityOptions
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import java.text.DateFormat
import java.util.Date

internal object ModeAlarmNotices {
    const val ID = 5610
    private const val CHANNEL = "mode_end_alarms"
    private const val FALLBACK_CHANNEL = "mode_end_alarm_alerts"

    fun notification(context: Context, alarm: ModeAlarm, fallback: Boolean = false): Notification {
        val channelId = if (fallback) FALLBACK_CHANNEL else CHANNEL
        val channel = NotificationChannel(channelId, if (fallback) "Alarm alerts" else "Mode-end alarms",
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Wake-up alarms, snooze and dismiss controls"
            setSound(if (fallback) ModeAlarmSounds.defaultUri() else null, ModeAlarmSounds.attributes)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        val launchOptions = if (Build.VERSION.SDK_INT >= 35) ActivityOptions.makeBasic()
            .setPendingIntentCreatorBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            .toBundle() else null
        val activity = PendingIntent.getActivity(context, 5611, modeAlarmScreen(context, alarm.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, launchOptions)
        val dismiss = modeAlarmBroadcast(context, ModeEndAlarmReceiver.DISMISS, 5612, alarm.id)
        val snooze = modeAlarmBroadcast(context, ModeEndAlarmReceiver.SNOOZE, 5613, alarm.id)
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(alarm.endedAt))
        return Notification.Builder(context, channelId).setSmallIcon(R.drawable.ic_status)
            .setContentTitle("${alarm.name} ended")
            .setContentText("Mode ended at $time")
            .setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true).setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(activity).setFullScreenIntent(activity, true)
            .addAction(Notification.Action.Builder(null, "Dismiss", dismiss).build())
            .addAction(Notification.Action.Builder(null, "Snooze +5 min", snooze).build()).apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                if (fallback) setTimeoutAfter(ALARM_RING_LIMIT)
            }.build()
    }

    fun showFallback(context: Context, alarm: ModeAlarm) {
        context.getSystemService(NotificationManager::class.java)?.notify(ID, notification(context, alarm, fallback = true))
    }

    fun cancel(context: Context) { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
}

class ModeAlarmService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val tone by lazy { ModeAlarmTone(this) }
    private var vibration: Vibrator? = null
    private var focus: AudioFocusRequest? = null
    private var playing: String? = null
    private val timeout = Runnable {
        playing?.let { finishModeAlarm(this, it, snooze = false) }
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = PeaceEngine.get(this)
        val alarm = engine.store.modeAlarms.ringing(engine.now().wall)
        if (alarm == null || alarm.id != intent?.getStringExtra("mode_alarm_id")) {
            if (playing == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val foreground = platformOr("Cannot post the alarm controls", false) {
            startForeground(ModeAlarmNotices.ID, ModeAlarmNotices.notification(this, alarm),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            true
        }
        if (!foreground) {
            ModeAlarmNotices.showFallback(this, alarm)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (playing == alarm.id) return START_REDELIVER_INTENT
        stopSound()
        playing = alarm.id
        ringingId = alarm.id
        val elapsed = (engine.now().wall - requireNotNull(alarm.ringingSince)).coerceAtLeast(0L)
        main.postDelayed(timeout, (ALARM_RING_LIMIT - elapsed).coerceAtLeast(1L))
        val manager = getSystemService(AudioManager::class.java)
        if (manager != null) platformOr("Cannot request alarm audio focus", Unit) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(ModeAlarmSounds.attributes).build()
            if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = request
        }
        if (alarm.options.vibrate && engine.store.buttonVibration) vibrate()
        tone.start(alarm.options.tone, looping = true, gradual = alarm.options.gradual) {
            platformOr("Cannot post a fallback alarm alert", Unit) { ModeAlarmNotices.showFallback(this, alarm) }
        }
        return START_REDELIVER_INTENT
    }

    @Suppress("DEPRECATION")
    private fun vibrate() = platformOr("Cannot vibrate the mode-end alarm", Unit) {
        val device = appVibrator(this)
        vibration = device
        device?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 650, 600, 1000), 0), ModeAlarmSounds.attributes)
        Unit
    }

    private fun stopSound() {
        main.removeCallbacks(timeout)
        tone.close()
        vibration?.cancel()
        vibration = null
        focus?.let { getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(it) }
        focus = null
        if (ringingId == playing) ringingId = null
        playing = null
    }

    override fun onDestroy() {
        stopSound()
        super.onDestroy()
    }

    companion object {
        internal var ringingId: String? = null
            private set
    }
}
