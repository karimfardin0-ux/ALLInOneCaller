package app.peacemode

import android.app.*
import android.content.*
import android.net.Uri
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

internal fun smsRequest(intent: Intent): Pair<String, String>? {
    val uri = intent.data ?: return null
    if (uri.scheme !in setOf("sms", "smsto", "mms", "mmsto")) return null
    val raw = uri.encodedSchemeSpecificPart.orEmpty()
    val address = Uri.decode(raw.substringBefore('?')).removePrefix("//")
        .ifBlank { intent.getStringExtra("address").orEmpty() }
    val number = if (address.isBlank()) "" else smsPhoneNumber(address)?.takeIf(CallerSms::canSendTo) ?: return null
    val body = intent.getCharSequenceExtra("sms_body") ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        ?: raw.substringAfter('?', "").split('&').firstOrNull { it.startsWith("body=") }
            ?.substringAfter('=')?.let(Uri::decode)
    return number to body?.toString().orEmpty()
}

private fun Intent.smsSim() = getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX,
    getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID))

internal fun Context.isSmsOwner() = Telephony.Sms.getDefaultSmsPackage(this) == packageName

// Only the privileged Telecom service may use this direct-send path.
class RespondViaMessageService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ScheduledSms.worker.execute {
            try {
                if (intent?.action != TelephonyManager.ACTION_RESPOND_VIA_MESSAGE || !isSmsOwner()) return@execute
                val (number, body) = smsRequest(intent) ?: return@execute
                if (number.isNotEmpty() && body.isNotBlank()) {
                    CallerSms.sendManual(PeaceEngine.get(this), number, body, intent.smsSim())
                }
            } catch (e: Exception) {
                android.util.Log.w(PeacePlatform.TAG, "Quick response failed", e)
            } finally {
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }
}

private fun BroadcastReceiver.receive(context: Context, save: () -> Unit) {
    val pending = goAsync()
    ScheduledSms.worker.execute {
        try {
            if (context.isSmsOwner()) save()
        } catch (e: Exception) {
            android.util.Log.e(PeacePlatform.TAG, "Cannot save incoming message", e)
            platformOr("Cannot show message issue", Unit) { context.messageNotice("Could not save incoming message") }
        } finally {
            pending.finish()
        }
    }
}

private fun Context.messageNotice(title: String, number: String? = null) {
    val manager = getSystemService(NotificationManager::class.java) ?: return
    if (!manager.areNotificationsEnabled()) return
    val channel = "incoming_messages"
    manager.createNotificationChannel(NotificationChannel(channel, "Incoming messages", NotificationManager.IMPORTANCE_DEFAULT))
    val open = Intent(this, MainActivity::class.java).apply {
        if (number != null && CallerSms.canSendTo(number)) {
            action = Intent.ACTION_SENDTO
            data = Uri.fromParts("smsto", number, null)
        } else putExtra("open_sms_inbox", true)
    }
    val tap = PendingIntent.getActivity(this, 7151, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    manager.notify(number?.hashCode()?.toString(), 7151, Notification.Builder(this, channel)
        .setSmallIcon(R.drawable.ic_status).setContentTitle(title).setAutoCancel(true)
        .setCategory(Notification.CATEGORY_MESSAGE).setVisibility(Notification.VISIBILITY_PRIVATE)
        .setContentIntent(tap).build())
}

class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        receive(context) {
            val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).filterNotNull()
            val first = parts.firstOrNull() ?: return@receive
            val sender = first.displayOriginatingAddress ?: first.originatingAddress
            val body = parts.joinToString("") { it.displayMessageBody ?: it.messageBody.orEmpty() }
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, sender)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE_SENT, first.timestampMillis)
                put(Telephony.Sms.DATE, System.currentTimeMillis())
                put(Telephony.Sms.READ, 0)
                put(Telephony.Sms.SEEN, 0)
                put(Telephony.Sms.SUBSCRIPTION_ID, intent.smsSim())
            }
            checkNotNull(context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values))
            CallerSms.changed()
            context.messageNotice("New SMS", sender)
        }
    }
}

class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION ||
            intent.type != "application/vnd.wap.mms-message") return
        receive(context) {
            val pdu = intent.getByteArrayExtra("data") ?: return@receive
            // M-Notification.ind, not delivery/read receipts. Keep the carrier notice
            // in the MMS provider without fetching an untrusted URL from the push.
            val location = mmsNoticeLocation(pdu) ?: return@receive
            val resolver = context.contentResolver
            val inbox = Telephony.Mms.Inbox.CONTENT_URI
            if (resolver.query(inbox, arrayOf("_id"), "ct_l = ?", arrayOf(location), null)
                    ?.use { it.moveToFirst() } == true) return@receive
            val values = ContentValues().apply {
                put(Telephony.Mms.MESSAGE_TYPE, 130)
                put(Telephony.Mms.CONTENT_LOCATION, location)
                put(Telephony.Mms.DATE, System.currentTimeMillis() / 1000)
                put(Telephony.Mms.SUBSCRIPTION_ID, intent.smsSim())
                put(Telephony.Mms.READ, 0)
            }
            checkNotNull(resolver.insert(inbox, values))
            context.messageNotice("MMS notice saved. Use an MMS app to retrieve media.")
        }
    }
}

internal fun mmsNoticeLocation(data: ByteArray): String? {
    if (data.size < 4 || data[0] != 0x8c.toByte() || data[1] != 0x82.toByte()) return null
    for (i in 2 until data.lastIndex) {
        if (data[i] != 0x83.toByte()) continue
        val start = i + if (data[i + 1] == 0x7f.toByte()) 2 else 1
        val end = (start until minOf(data.size, start + 4097)).firstOrNull { data[it] == 0.toByte() } ?: continue
        val value = String(data, start, end - start, Charsets.ISO_8859_1)
        if (value.startsWith("http://") || value.startsWith("https://")) return value
    }
    return null
}
