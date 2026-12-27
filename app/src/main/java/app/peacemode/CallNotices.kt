package app.peacemode

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.util.UUID

internal enum class IncomingAlert { QUIET, VISUAL, VIBRATE, RING_CHANNEL }

internal fun incomingAlert(
    allowed: Boolean, ownsRing: Boolean, ringerMode: Int, directPlayback: Boolean, vibrateWithRing: Boolean,
    vibrationEnabled: Boolean = true
): IncomingAlert = when {
    !allowed || !ownsRing || ringerMode == AudioManager.RINGER_MODE_SILENT -> IncomingAlert.QUIET
    ringerMode == AudioManager.RINGER_MODE_VIBRATE -> if (vibrationEnabled) IncomingAlert.VIBRATE else IncomingAlert.VISUAL
    !directPlayback -> IncomingAlert.RING_CHANNEL
    vibrateWithRing && vibrationEnabled -> IncomingAlert.VIBRATE
    else -> IncomingAlert.VISUAL
}

internal class CallNotices(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        val vibrate = NotificationChannel(VIBRATE, "Incoming calls · vibrate", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(true)
        }
        val silent = NotificationChannel(SILENT, "Silent incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val ongoing = NotificationChannel(ONGOING, "Ongoing calls", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
        }
        val visual = NotificationChannel(VISUAL, "Incoming call screen", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
        }
        manager?.createNotificationChannels(listOf(visual, vibrate, silent, ongoing))
    }

    fun ringerMode(): Int = platformOr("Cannot read the phone ringer mode", AudioManager.RINGER_MODE_SILENT) {
        context.getSystemService(AudioManager::class.java)?.ringerMode ?: AudioManager.RINGER_MODE_SILENT
    }

    fun vibratesWithRing(): Boolean = platformOr("Cannot read the ring vibration setting", false) {
        Settings.System.getInt(context.contentResolver, "vibrate_when_ringing", 0) != 0
    }

    fun directPlaybackAllowed(): Boolean = platformOr("Cannot check Android's interruption filter", false) {
        val notifications = manager ?: return@platformOr false
        when (notifications.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> true
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> {
                val policy = notifications.consolidatedNotificationPolicy
                policyAllowsCalls(policy.priorityCategories, policy.priorityCallSenders)
            }
            else -> false
        }
    }

    fun audibleChannel(ringtone: CallRingtone, vibrationEnabled: Boolean): String {
        val default = IncomingRingtones.systemDefault().uri
        val choice = ringtone.uri
        // Android keeps the vibration settings of an existing channel. Preserve
        // the original channel when on and use a sound-only channel when off.
        val base = if (vibrationEnabled) RING else "$RING-sound-only"
        val id = if (choice == default) base else "$base-${UUID.nameUUIDFromBytes(choice.toString().toByteArray())}"
        val configured = platformOr("Cannot register the selected ringtone channel", false) {
            createAudibleChannel(id, choice, vibrationEnabled)
            true
        }
        if (configured) return id
        platformOr("Cannot register the system ringtone channel", Unit) { createAudibleChannel(base, default, vibrationEnabled) }
        return base
    }

    private fun createAudibleChannel(id: String, sound: Uri, vibrationEnabled: Boolean) {
        val notifications = manager ?: return
        if (notifications.getNotificationChannel(id) != null) return
        val label = if (vibrationEnabled) "Incoming calls · ringtone" else "Incoming calls · sound only"
        notifications.createNotificationChannel(NotificationChannel(id, label,
            NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(sound, IncomingRingtones.attributes)
            enableVibration(vibrationEnabled)
        })
    }

    fun incoming(id: String, name: String, number: String?, alert: IncomingAlert, ringChannel: String?,
        fullScreen: Boolean, waiting: WaitingLine? = null): Notification {
        val open = openIntent(id)
        val answer = action(id, PeaceInCallService.ANSWER)
        val decline = action(id, PeaceInCallService.DECLINE)
        val channel = when (alert) {
            IncomingAlert.QUIET -> SILENT
            IncomingAlert.VISUAL -> VISUAL
            IncomingAlert.VIBRATE -> VIBRATE
            IncomingAlert.RING_CHANNEL -> ringChannel ?: RING
        }
        val builder = base(channel, open).setContentTitle(name)
            .setContentText(if (waiting != null) "Call waiting · Tap for options" else "Incoming call")
        if (alert == IncomingAlert.QUIET) {
            builder.setGroup("peacemode_quiet_calls").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                .setOnlyAlertOnce(true)
        }
        if (alert == IncomingAlert.VISUAL) builder.setOnlyAlertOnce(true)
        if (waiting != null) {
            builder.setOnlyAlertOnce(true)
            builder.addAction(button("Decline", decline))
            if (waiting.canHold && !waiting.busy)
                builder.addAction(button("Hold & answer", action(id, PeaceInCallService.HOLD_ANSWER, waiting.id)))
            builder.addAction(button("View options", open))
        } else if (Build.VERSION.SDK_INT >= 31) {
            builder.setStyle(Notification.CallStyle.forIncomingCall(caller(name, number), decline, answer))
        } else {
            builder.addAction(button("Decline", decline)).addAction(button("Answer", answer))
        }
        if (fullScreen) builder.setFullScreenIntent(open, true)
        val notice = builder.build()
        if (alert == IncomingAlert.RING_CHANNEL) {
            notice.flags = notice.flags or Notification.FLAG_INSISTENT
        }
        return notice
    }

    fun ongoing(id: String, name: String, number: String?): Notification {
        val open = openIntent(id)
        val hangUp = action(id, PeaceInCallService.END)
        val builder = base(ONGOING, open).setContentTitle(name).setContentText("Return to call")
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= 31) builder.setStyle(Notification.CallStyle.forOngoingCall(caller(name, number), hangUp))
        else builder.addAction(button("End call", hangUp))
        return builder.build()
    }

    fun openFromService(id: String, showDialpad: Boolean = false) {
        platformOr("Cannot request the call screen", Unit) {
            val options = if (Build.VERSION.SDK_INT >= 34) ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            }.toBundle() else null
            try {
                openIntent(id, showDialpad, fromService = true).send(context, 0, null, null, null, null, options)
            } catch (error: PendingIntent.CanceledException) {
                Log.w(PeacePlatform.TAG, "The call screen request was cancelled", error)
            }
        }
    }

    private fun caller(name: String, number: String?) = Person.Builder().setName(name).apply {
        if (!number.isNullOrBlank()) setUri(Uri.fromParts("tel", number, null).toString())
    }.build()

    fun cancel(id: Int) { manager?.cancel(id) }

    private fun base(channel: String, open: PendingIntent): Notification.Builder =
        Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_status)
            .setCategory(Notification.CATEGORY_CALL).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true).setContentIntent(open).apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }

    private fun openIntent(id: String, showDialpad: Boolean = false, fromService: Boolean = false): PendingIntent {
        val purpose = when {
            showDialpad -> "open-keypad"
            fromService -> "open-from-service"
            else -> "open"
        }
        val intent = inCallIntent(context, id).setData(key(id, purpose))
            .putExtra(InCallActivity.SHOW_DIALPAD, showDialpad)
        val options = if (Build.VERSION.SDK_INT >= 35) ActivityOptions.makeBasic().apply {
            setPendingIntentCreatorBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }.toBundle() else null
        return PendingIntent.getActivity(context, 0, intent, FLAGS, options)
    }

    private fun action(id: String, command: String, first: String? = null): PendingIntent =
        PendingIntent.getBroadcast(context, 0, Intent(context, CallActionReceiver::class.java)
            .setAction(command).setData(key(id, if (first == null) command else "$command-$first"))
            .putExtra(PeaceInCallService.CALL_ID, id).putExtra("first_line", first), FLAGS)

    private fun key(id: String, command: String) = Uri.Builder().scheme("peacemode")
        .authority("live-call").appendPath(id).appendPath(command).build()

    private fun button(label: String, intent: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_status), label, intent).build()

    fun publish(id: Int, notice: Notification) {
        platformOr("Cannot display the call notification", Unit) { manager?.notify(id, notice) }
    }

    companion object {
        private const val RING = "peace_incoming_ring_v2"
        private const val VISUAL = "peace_incoming_visual_v2"
        private const val VIBRATE = "peacemode_vibrate_only_calls"
        private const val SILENT = "peacemode_silent_incoming_calls"
        private const val ONGOING = "peacemode_live_calls"
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }
}

internal fun inCallIntent(context: Context, id: String? = null) =
    Intent(context, InCallActivity::class.java).putExtra(PeaceInCallService.CALL_ID, id)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(PeaceInCallService.CALL_ID) ?: return
        val action = intent.action ?: return
        if (action == PeaceInCallService.HOLD_ANSWER) {
            val first = intent.getStringExtra("first_line") ?: return
            PeaceInCallService.live?.answerWaiting(id, first, endFirst = false)
        } else PeaceInCallService.live?.action(id, action)
    }
}
