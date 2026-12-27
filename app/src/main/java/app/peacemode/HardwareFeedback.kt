package app.peacemode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.quicksettings.TileService

// Use the application's vibrator for both alarms and shortcuts so switching off
// can cancel a running waveform without ending an alarm or changing its sound.
@Suppress("DEPRECATION")
internal fun appVibrator(context: Context): Vibrator? {
    val app = context.applicationContext
    return if (Build.VERSION.SDK_INT >= 31)
        app.getSystemService(VibratorManager::class.java)?.defaultVibrator
    else app.getSystemService(Vibrator::class.java)
}

internal fun stopAppVibration(context: Context) {
    platformOr("Cannot stop app vibration", Unit) { appVibrator(context)?.cancel() }
}

internal fun showUnknownProtectionFeedback(context: Context, enabled: Boolean) {
    platformOr("Cannot vibrate for the unknown number shortcut", Unit) {
        if (!PeaceEngine.get(context).store.buttonVibration) return@platformOr
        val vibrator = appVibrator(context)
        val effect = if (enabled) VibrationEffect.createOneShot(310L, VibrationEffect.DEFAULT_AMPLITUDE)
            else VibrationEffect.createWaveform(longArrayOf(0L, 90L, 100L, 90L), -1)
        if (Build.VERSION.SDK_INT >= 33) vibrator?.vibrate(effect,
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
        else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
        }
    }
    platformOr("Cannot show unknown number shortcut status", Unit) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager?.areNotificationsEnabled() == true) {
            val channel = NotificationChannel("hardware_shortcut_result", "Hardware shortcut feedback", NotificationManager.IMPORTANCE_LOW)
            channel.setSound(null, null)
            channel.enableVibration(false)
            manager.createNotificationChannel(channel)
            manager.notify(115, Notification.Builder(context, channel.id)
                .setSmallIcon(R.drawable.ic_status)
                .setContentTitle(if (enabled) "Unknown Number Protection: ON" else "Unknown Number Protection: OFF")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(4_000L)
                .setContentIntent(PeacePlatform.activityIntent(context, 115))
                .build())
        }
    }
    platformOr("Cannot update the unknown number tile", Unit) {
        TileService.requestListeningState(context, ComponentName(context, UnknownProtectionTile::class.java))
    }
}
