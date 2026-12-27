package app.peacemode

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.util.Locale

internal fun hasLocationAccess(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun locationText(location: Location, live: Boolean = false): String {
    val coords = String.format(Locale.US, "%.5f,%.5f", location.latitude, location.longitude)
    val label = if (live) "Location update" else "My location"
    return "$label: $coords\nhttps://maps.google.com/?q=$coords"
}

internal class CurrentLocation(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(LocationManager::class.java)
    private var listener: LocationListener? = null

    fun fetch(result: (Location?) -> Unit) {
        cancel()
        if (manager == null || !hasLocationAccess(context) || !manager.isLocationEnabled) {
            result(null)
            return
        }
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val providers = manager.getProviders(true).filter {
            it == LocationManager.NETWORK_PROVIDER || it == "fused" || (fine && it == LocationManager.GPS_PROVIDER)
        }
        val recent = providers.mapNotNull { provider ->
            platformOr("Cannot read a recent location fix", null) { manager.getLastKnownLocation(provider) }
        }.filter { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0L..15_000_000_000L }
            .minByOrNull { it.accuracy }
        if (recent != null) {
            result(recent)
            return
        }
        val callback = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (listener !== this) return
                cancel()
                result(location)
            }
            @Deprecated("Required on Android 10")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        listener = callback
        var started = false
        for (provider in providers) {
            platformOr("Cannot request a location fix", Unit) {
                manager.requestLocationUpdates(provider, 0L, 0f, callback, Looper.getMainLooper())
                started = true
            }
        }
        if (!started) {
            cancel()
            result(null)
            return
        }
        main.postDelayed({
            if (listener === callback) {
                cancel()
                result(null)
            }
        }, 25_000L)
    }

    fun cancel() {
        main.removeCallbacksAndMessages(null)
        listener?.let { callback ->
            platformOr("Cannot stop location updates", Unit) { manager?.removeUpdates(callback) }
        }
        listener = null
    }
}

class LocationShareService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val gps by lazy { CurrentLocation(this) }
    private val engine get() = PeaceEngine.get(this)
    private var number = ""
    private var sim: Int? = null
    private var endsAt = 0L
    private var interval = MINUTE
    @Volatile private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START || !hasLocationAccess(this) || !CallerSms.hasPermission(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val recipient = smsPhoneNumber(intent.getStringExtra("number").orEmpty()).orEmpty()
        val selected = intent.getIntExtra("sim", -1).takeIf(::usableSmsId)
        val subscription = CallerSms.resolveSim(this, selected)
        if (subscription == null || !CallerSms.canSendTo(recipient)) {
            stopSelf()
            return START_NOT_STICKY
        }
        main.removeCallbacksAndMessages(null)
        gps.cancel()
        val session = ++generation
        number = recipient
        sim = subscription
        val duration = intent.getIntExtra("minutes", 15).coerceIn(5, 60) * MINUTE
        interval = intent.getIntExtra("interval", 5).coerceIn(1, 15) * MINUTE
        endsAt = SystemClock.elapsedRealtime() + duration
        val started = platformOr("Cannot start foreground location sharing", false) {
            startForeground(NOTICE, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            true
        }
        if (started) {
            activeShare = ActiveShare(java.util.UUID.randomUUID().toString(), endsAt)
            activeNumber = number
            CallerSms.changed()
            main.postDelayed({ if (generation == session) stopSelf() }, duration)
            update(session)
        } else stopSelf()
        return START_NOT_STICKY
    }

    private fun update(session: Int) {
        if (generation != session || SystemClock.elapsedRealtime() >= endsAt) return
        if (!hasLocationAccess(this) || !CallerSms.hasPermission(this)) {
            stopSelf()
            return
        }
        val recipient = number
        val token = activeShare?.token ?: return
        val subscription = sim
        gps.fetch { location ->
            if (location != null && generation == session && SystemClock.elapsedRealtime() < endsAt) {
                val message = locationText(location, live = true)
                val deadline = endsAt
                ScheduledSms.worker.execute {
                    if (generation != session || !isCurrent(token) || SystemClock.elapsedRealtime() >= deadline) return@execute
                    platformOr("Cannot send the location update", Unit) {
                        CallerSms.sendManual(engine, recipient, message, subscription, locationToken = token)
                    }
                }
            }
        }
        main.postDelayed({ update(session) }, interval)
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live location sharing", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle("SMS location sharing is active")
            .setContentText("Updates every ${interval / MINUTE} min")
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "Stop sharing", stop).build())
            .build()
    }

    override fun onDestroy() {
        generation++
        main.removeCallbacksAndMessages(null)
        gps.cancel()
        activeShare = null
        activeNumber = null
        CallerSms.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "sms_location"
        private const val NOTICE = 137
        private const val START = "app.peacemode.START_SMS_LOCATION"
        private const val STOP = "app.peacemode.STOP_SMS_LOCATION"
        private data class ActiveShare(val token: String, val endsAt: Long)
        @Volatile private var activeShare: ActiveShare? = null
        internal fun isCurrent(token: String) = activeShare?.let {
            it.token == token && SystemClock.elapsedRealtime() < it.endsAt
        } == true

        var activeNumber: String? = null
            private set

        fun start(context: Context, number: String, sim: Int, minutes: Int, interval: Int): Boolean =
            platformOr("Cannot start location sharing", false) {
                context.startForegroundService(Intent(context, LocationShareService::class.java).setAction(START)
                    .putExtra("number", number).putExtra("sim", sim).putExtra("minutes", minutes)
                    .putExtra("interval", interval))
                true
            }

        fun stop(context: Context) {
            activeShare = null
            context.stopService(Intent(context, LocationShareService::class.java))
        }
    }
}
