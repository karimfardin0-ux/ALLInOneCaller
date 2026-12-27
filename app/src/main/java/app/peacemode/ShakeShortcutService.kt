package app.peacemode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock

class ShakeShortcutService : Service(), SensorEventListener {
    private lateinit var sensors: SensorManager
    private var listening: Request? = null
    private var detector: ShakeDetector? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel(CHANNEL, "Focus shake shortcut", NotificationManager.IMPORTANCE_LOW)
        channel.setSound(null, null)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_status).setContentTitle("Focus shake shortcut is listening")
            .setContentIntent(PeacePlatform.activityIntent(this, STATUS_ID)).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(STATUS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(STATUS_ID, notification)

        val engine = PeaceEngine.get(this)
        val active = engine.active()?.takeIf { it.isProtecting && it.remaining(engine.now()) > 0L }
        val target = request(engine.store.shortcuts, active?.id)
        if (target == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (target != listening) {
            sensors = getSystemService(SensorManager::class.java)
            val accelerometer = sensor(sensors)
            sensors.unregisterListener(this)
            if (accelerometer != null && sensors.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME)) {
                detector = ShakeDetector(target.sensitivity)
                listening = target
                running = target
            } else {
                listening = null
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onSensorChanged(event: SensorEvent) {
        val target = listening ?: return
        if (HardwareKeyService.recording) return
        if (SystemClock.elapsedRealtimeNanos() - event.timestamp > 600_000_000L) return
        if (detector?.sample(event.values, event.timestamp / 1_000_000L) == true) {
            PeaceEngine.get(this).runFocusShortcut(target.session, FocusGesture.SHAKE)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDestroy() {
        if (::sensors.isInitialized) sensors.unregisterListener(this)
        running = null
        detector = null
        listening = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private data class Request(val session: String, val sensitivity: ShakeSensitivity)

    companion object {
        private const val CHANNEL = "focus_shake_shortcut"
        private const val STATUS_ID = 116
        private var requested: Request? = null
        @Volatile private var running: Request? = null

        private fun request(settings: HardwareShortcuts, session: String?): Request? =
            session?.takeIf { settings.focusEnabled && settings.focusGesture == FocusGesture.SHAKE }
                ?.let { Request(it, settings.sensitivity) }

        internal fun sensor(manager: SensorManager): Sensor? =
            manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        internal fun sync(context: Context, settings: HardwareShortcuts, session: String?, retry: Boolean) {
            val next = request(settings, session)
            if (requested == next && (!retry || next == null || next == running)) return
            requested = next
            val intent = Intent(context, ShakeShortcutService::class.java)
            platformOr("Cannot update the focus shake shortcut service", Unit) {
                if (next == null) context.stopService(intent) else context.startForegroundService(intent)
            }
        }
    }
}
