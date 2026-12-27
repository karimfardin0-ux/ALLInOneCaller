package app.peacemode

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony

internal fun canReceiveEmergencySms(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED

class EmergencySmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION || !canReceiveEmergencySms(context)) return
        val receivedAt = System.currentTimeMillis()
        val app = context.applicationContext
        val pending = goAsync()
        IncomingRules.worker.execute {
            try {
                platformOr("Cannot check emergency SMS", Unit) {
                    val engine = PeaceEngine.get(app)
                    if (!engine.store.options.smsEmergency || !canReceiveEmergencySms(app)) return@platformOr
                    val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                    val sender = parts.firstOrNull()?.originatingAddress ?: return@platformOr
                    if (!PHONE_SENDER.matches(sender) || parts.any { it?.originatingAddress != sender }) return@platformOr
                    val body = parts.joinToString("") { it?.messageBody.orEmpty() }
                    val key = PhoneIdentity(app).key(sender)
                    if (key.isBlank()) return@platformOr
                    synchronized(engine) {
                        val options = engine.store.options
                        if (options.smsEmergency && canReceiveEmergencySms(app) && containsEmergencyKeyword(body, options.smsKeywords)) {
                            engine.store.allowEmergencyFromSms(key, receivedAt,
                                options.smsLookbackMinutes, options.smsBreakthroughMinutes)
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val PHONE_SENDER = Regex("""\+?[0-9][0-9 .()-]{2,24}""")
    }
}
