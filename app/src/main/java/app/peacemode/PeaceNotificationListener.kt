package app.peacemode

import android.app.Notification
import android.app.Person
import android.app.RemoteInput
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.Executors

class PeaceNotificationListener : NotificationListenerService() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val posted = sbn ?: return
        if (posted.packageName != "com.whatsapp" && posted.packageName != "com.whatsapp.w4b") return
        if (worker.isShutdown) return
        platformOr("Cannot queue WhatsApp reply", Unit) {
            worker.execute {
                try { replyTo(posted) }
                catch (error: Exception) { android.util.Log.w(PeacePlatform.TAG, "WhatsApp reply failed", error) }
            }
        }
    }

    private fun replyTo(posted: StatusBarNotification) {
        val notification = posted.notification ?: return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 ||
            notification.category != Notification.CATEGORY_MESSAGE || notification.extras?.containsKey(Notification.EXTRA_REMOTE_INPUT_HISTORY) == true) return
        val action = notification.actions.orEmpty().firstOrNull { candidate ->
            candidate.semanticAction in listOf(Notification.Action.SEMANTIC_ACTION_NONE, Notification.Action.SEMANTIC_ACTION_REPLY) &&
                candidate.remoteInputs?.any { it.allowFreeFormInput } == true
        } ?: return
        val inputs = action.remoteInputs?.filter { it.allowFreeFormInput }?.toTypedArray() ?: return
        val pendingIntent = action.actionIntent ?: return
        if (pendingIntent.creatorPackage != posted.packageName) return
        val extras = notification.extras ?: Bundle.EMPTY
        if (extras.getBoolean("android.isGroupConversation")) return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf(String::isNotBlank)
        val engine = PeaceEngine.get(this)
        val store = engine.store
        if (!store.autoReplyWhatsApp) return
        val activeReply = CallerSms.activeModeReply(engine, title) ?: return
        val number = notificationNumber(extras) ?: title?.let { uniqueWhatsAppNumber(this, it) } ?: return
        val fillIn = android.content.Intent()
        RemoteInput.addResultsToIntent(inputs, fillIn, Bundle().apply {
            inputs.forEach { putCharSequence(it.resultKey, activeReply.second) }
        })
        val now = System.currentTimeMillis()
        val reserved = synchronized(engine) {
            val live = engine.active()
            validWhatsAppSession(live, engine.now(), store.autoReplyWhatsApp, activeReply.first.id) &&
                posted.postTime >= activeReply.first.startedAt && !worker.isShutdown &&
                store.reserveWhatsAppReply(number, now)
        }
        if (!reserved) return
        try {
            pendingIntent.send(this, 0, fillIn)
        } catch (error: Exception) {
            store.releaseWhatsAppReply(number, now)
            return
        }
        store.recordWhatsAppReply(number, title, activeReply.second, now, null, "notification")
    }

    @Suppress("DEPRECATION")
    private fun notificationNumber(extras: Bundle): String? {
        val candidates = mutableListOf<String>()
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let(candidates::add)
        extras.getCharSequence("android.title.big")?.toString()?.let(candidates::add)
        extras.getStringArray("android.people")?.forEach(candidates::add)
        val messages = extras.getParcelableArray("android.messages").orEmpty()
        messages.reversed().forEach { item ->
            val message = item as? Bundle ?: return@forEach
            val person = if (Build.VERSION.SDK_INT >= 28)
                runCatching { message.getParcelable("sender_person") as? Person }.getOrNull() else null
            person?.uri?.let(candidates::add)
            person?.key?.let(candidates::add)
            message.getString("sender")?.let(candidates::add)
            message.getString("sender_key")?.let(candidates::add)
        }
        val people = if (Build.VERSION.SDK_INT >= 28)
            runCatching { extras.getParcelableArrayList<android.os.Parcelable>("android.people.list") }.getOrNull()
        else null
        people.orEmpty().forEach { person ->
            when (person) {
                is Person -> { person.uri?.let(candidates::add); person.key?.let(candidates::add) }
                is Uri -> candidates.add(person.toString())
            }
        }
        return candidates.firstNotNullOfOrNull(::phoneFromCandidate)
    }

    private fun phoneFromCandidate(candidate: String): String? {
        val value = candidate.trim()
        val parsed = runCatching { Uri.parse(value) }.getOrNull()
        val phone = when {
            parsed?.scheme == "tel" -> parsed.schemeSpecificPart
            value.endsWith("@s.whatsapp.net") || value.endsWith("@c.us") -> "+" + value.substringBefore('@').removePrefix("+")
            else -> value
        }
        if (smsPhoneNumber(phone) == null) return null
        val digits = phone.filter(Char::isDigit)
        if (digits.length !in 7..15) return null
        val formatted = if (!phone.startsWith("+") && digits.length == 10) "+91$digits" else phone
        return CallerSms.whatsappE164(this, formatted)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}

internal fun validWhatsAppSession(session: Session?, time: Moment, enabled: Boolean, expected: String): Boolean =
    enabled && session != null && session.id == expected && session.isProtecting && session.remaining(time) > 0L

// Contact names alone are ambiguous. Only accept an exact, single-number match.
internal fun uniqueWhatsAppNumber(context: android.content.Context, display: String): String? {
    if (display.isBlank() || context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS)
        != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
    return platformOr("Cannot resolve WhatsApp contact", null) {
        val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        context.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
            android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " = ?", arrayOf(display), null)?.use { rows ->
            val matches = mutableSetOf<String>()
            while (rows.moveToNext()) {
                val number = rows.getString(0) ?: return@use null
                matches.add(CallerSms.whatsappE164(context, number) ?: return@use null)
                if (matches.size > 1) return@use null
            }
            matches.singleOrNull()
        }
    }
}
