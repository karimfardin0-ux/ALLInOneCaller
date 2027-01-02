package app.peacemode

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.Telephony.Sms
import android.telephony.SubscriptionManager
import java.security.MessageDigest
import kotlin.math.abs

internal data class ManualSmsResult(val id: Long, val status: SmsReplyStatus, val partsSent: Int, val partsTotal: Int)
internal data class SmsAccount(val id: Int, val label: String, val slotIndex: Int = -1) {
    val shortLabel get() = if (slotIndex >= 0) "SIM ${slotIndex + 1}" else "SIM"
}
internal data class SmsMessage(
    val body: String, val timestamp: Long, val sent: Boolean, val status: SmsReplyStatus? = null,
    val localId: Long? = null, val deliveredAt: Long? = null, val subscription: Int? = null,
    val attachment: Attachment? = null, val mmsError: String? = null, val partsSent: Int = 0,
    val deviceId: Long? = null, val replyId: Long? = null, val relayClientId: String? = null,
    val canRecall: Boolean = false, val recallPending: Boolean = false, val directRelay: Boolean = false
) {
    val identity: SmsMessageId? get() = when {
        localId != null -> SmsMessageId(SmsOrigin.CHAT, localId)
        replyId != null -> SmsMessageId(SmsOrigin.REPLY, replyId)
        deviceId != null -> SmsMessageId(SmsOrigin.DEVICE, deviceId)
        else -> null
    }
}
internal enum class SmsOrigin { CHAT, REPLY, DEVICE }
internal data class SmsMessageId(val origin: SmsOrigin, val id: Long)
internal data class RecentSmsThread(val number: String, val key: String, val latest: SmsMessage)

internal fun ChatMessage.toBubble() = SmsMessage(
    body, time, sent, status, id, deliveredAt, subscription, attachment, mmsError, partsSent, replyId = replyId,
    relayClientId = relayClientId, canRecall = canRecall, recallPending = recallPending, directRelay = directRelay
)

internal fun SmsMessage.deletedMessageText(): String? = if (status != SmsReplyStatus.DELETED_FOR_EVERYONE) null
    else if (sent) "🚫 You deleted this message" else "🚫 This message was deleted"

internal fun canResend(message: SmsMessage): Boolean =
    message.sent && (message.localId != null || message.replyId != null) &&
        (message.status == SmsReplyStatus.FAILED || message.status == SmsReplyStatus.DELIVERY_FAILED)

internal const val SMS_MIRROR_WINDOW = 2 * MINUTE
internal data class DeletedSmsMirror(val id: Long, val key: String, val hash: String, val timestamp: Long)
internal data class DeviceSmsMirror(val id: Long, val key: String, val hash: String, val timestamp: Long)
internal data class SmsVisibility(
    val hidden: Set<Long>, val clearedAt: Map<String, Long>, val pending: List<DeletedSmsMirror>
) {
    fun includes(id: Long, key: String, time: Long) = id !in hidden && time > (clearedAt[key] ?: Long.MIN_VALUE)
}

internal fun smsBodyHash(body: String): String = MessageDigest.getInstance("SHA-256")
    .digest(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun matchDeletedSmsMirrors(
    pending: List<DeletedSmsMirror>, candidates: List<DeviceSmsMirror>
): Map<Long, Long> {
    val available = candidates.groupBy { it.key to it.hash }.mapValues { it.value.toMutableList() }
    return buildMap {
        for (record in pending.sortedBy { it.timestamp }) {
            val group = available[record.key to record.hash] ?: continue
            val match = group.minByOrNull { abs(it.timestamp - record.timestamp) } ?: continue
            if (abs(match.timestamp - record.timestamp) <= SMS_MIRROR_WINDOW) {
                put(record.id, match.id)
                group.remove(match)
            }
        }
    }
}

internal fun mergeSmsHistory(provider: List<SmsMessage>, local: List<ChatMessage>): List<SmsMessage> {
    val matchedStates = setOf(SmsReplyStatus.SENT, SmsReplyStatus.DELIVERED, SmsReplyStatus.DELIVERY_FAILED,
        SmsReplyStatus.QUEUED, SmsReplyStatus.SENDING)
    // Look up only the nearest sent copy with this body, even in a long conversation.
    val unmatched = mutableMapOf<String, java.util.TreeMap<Long, ArrayDeque<Int>>>()
    local.forEachIndexed { index, row ->
        val body = row.mirroredSmsBody ?: return@forEachIndexed
        if (row.status in matchedStates || row.status == SmsReplyStatus.FAILED && row.partsSent > 0) {
            unmatched.getOrPut(body) { java.util.TreeMap() }
                .getOrPut(row.time) { ArrayDeque() }.addLast(index)
        }
    }
    val linked = mutableMapOf<Int, Long>()
    val providerOnly = provider.filter { message ->
        if (!message.sent) return@filter true
        val times = unmatched[message.body] ?: return@filter true
        val match = listOfNotNull(times.floorEntry(message.timestamp)?.value?.first(),
            times.ceilingEntry(message.timestamp)?.value?.first()).minWithOrNull(
                compareBy<Int> { abs(local[it].time - message.timestamp) }.thenBy { it }
            )
        if (match == null || abs(local[match].time - message.timestamp) > SMS_MIRROR_WINDOW) true
        else {
            val queue = times.getValue(local[match].time)
            queue.removeFirst()
            if (queue.isEmpty()) times.remove(local[match].time)
            message.deviceId?.let { linked[match] = it }
            false
        }
    }
    return (providerOnly + local.mapIndexed { index, row -> row.toBubble().copy(deviceId = linked[index]) })
        .sortedBy { it.timestamp }
}

internal fun canClearScheduledDraft(original: String, current: String, attachment: Boolean) =
    !attachment && original.isNotBlank() && current.trim() == original.trim()

private val smsScheme = Regex("^(?:tel|sms|smsto):(?://)?", RegexOption.IGNORE_CASE)

internal fun smsPhoneNumber(value: String): String? {
    val address = value.trim().replaceFirst(smsScheme, "")
    val clean = StringBuilder()
    for (c in address) {
        when {
            c.isDigit() -> clean.append(c.digitToInt())
            (c == '+' || c == '＋') && clean.isEmpty() -> clean.append('+')
            c.isWhitespace() || c in "-().\u2010\u2011\u2012\u2013\u2014\u2212" ||
                c in "\u200b\u200e\u200f\ufeff" || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' -> Unit
            else -> return null // Reject extension, USSD and multi-recipient syntax.
        }
    }
    val number = clean.toString()
    if (number.isEmpty() || number == "+" || number.startsWith("+0")) return null
    // Preserve short codes and domestic trunk prefixes.
    return if (number.startsWith("00") && number.length >= 9 && number[2] != '0')
        "+" + number.drop(2) else number
}

internal fun smsDestination(address: String, simCountry: String?): String? {
    val number = smsPhoneNumber(address) ?: return null
    if (number.startsWith("+")) return number.takeIf { it.length <= 16 }
    if (number.length > 15) return null
    // A local or bare country-prefixed Indian mobile number is unambiguous on an
    // Indian subscription. Never add a country code to short codes or foreign SIMs.
    if (simCountry.equals("IN", ignoreCase = true)) {
        indianNationalNumber(number)?.takeIf { it.first() in '6'..'9' }?.let { return "+91$it" }
    }
    return number
}

// Keep non-replyable sender IDs (including bank and OTP senders) out of the phone-number namespace.
internal fun smsHistoryKey(address: String, normalize: (String) -> String): String {
    val sender = address.trim()
    if (sender.isEmpty()) return ""
    return smsPhoneNumber(sender)?.let(normalize) ?: "sender:$sender"
}

internal fun readRecentSms(
    resolver: ContentResolver, key: String, normalize: (String) -> String, now: Long, chat: ChatStore
): List<SmsMessage>? {
    val visibility = reconcileDeletedSms(resolver, normalize, chat.smsVisibility(key, now), chat)
    val normalized = mutableMapOf<String, String>()
    return deviceSmsRows(resolver)?.use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val address = rows.getString(0) ?: continue
                if (normalized.getOrPut(address) { smsHistoryKey(address, normalize) } != key ||
                    !visibility.includes(rows.getLong(5), key, rows.getLong(2))) continue
                add(rows.readDeviceMessage())
            }
        }.asReversed()
    }
}

internal fun readSmsConversations(
    resolver: ContentResolver, normalize: (String) -> String, now: Long, chat: ChatStore
): List<RecentSmsThread>? {
    val visibility = reconcileDeletedSms(resolver, normalize, chat.smsVisibility(null, now), chat)
    val normalized = mutableMapOf<String, String>()
    return deviceSmsRows(resolver)?.use { rows ->
        val seen = mutableSetOf<String>()
        buildList {
            while (rows.moveToNext()) {
                val address = rows.getString(0) ?: continue
                val key = normalized.getOrPut(address) { smsHistoryKey(address, normalize) }
                if (key.isBlank() || !visibility.includes(rows.getLong(5), key, rows.getLong(2)) || !seen.add(key)) continue
                add(RecentSmsThread(smsPhoneNumber(address) ?: address.trim(), key, rows.readDeviceMessage()))
            }
        }
    }
}

internal fun deleteSmsConversations(engine: PeaceEngine, keys: Set<String>, cutoff: Long) {
    val context = engine.context
    val ids = if (context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
        platformOr("Cannot list device SMS to hide", emptySet()) {
            val identity = PhoneIdentity(context)
            readSmsIdsForThreads(context.contentResolver, keys, identity::key)
        }
    } else emptySet()
    engine.store.chat.deleteThreads(keys, ids, cutoff)
}

private fun readSmsIdsForThreads(
    resolver: ContentResolver, keys: Set<String>, normalize: (String) -> String
): Set<Long> {
    val normalized = mutableMapOf<String, String>()
    val columns = arrayOf(Sms.ADDRESS, Sms._ID)
    return resolver.query(Sms.CONTENT_URI, columns, SMS_HISTORY_TYPES, SMS_HISTORY_TYPE_ARGS, null)?.use { rows ->
        buildSet {
            while (rows.moveToNext()) {
                val address = rows.getString(0) ?: continue
                if (normalized.getOrPut(address) { smsHistoryKey(address, normalize) } in keys) add(rows.getLong(1))
            }
        }
    }.orEmpty()
}

private fun reconcileDeletedSms(
    resolver: ContentResolver, normalize: (String) -> String, visibility: SmsVisibility, chat: ChatStore
): SmsVisibility {
    if (visibility.pending.isEmpty()) return visibility
    val groups = visibility.pending.groupBy { it.key }
    val range = (visibility.pending.minOf { it.timestamp } - SMS_MIRROR_WINDOW)..
        (visibility.pending.maxOf { it.timestamp } + SMS_MIRROR_WINDOW)
    val matches = platformOr("Cannot reconcile deleted SMS history", emptyMap()) {
        val candidates = resolver.query(Sms.CONTENT_URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms._ID),
            "${Sms.TYPE} = ? AND ${Sms.DATE} BETWEEN ? AND ?",
            arrayOf(Sms.MESSAGE_TYPE_SENT.toString(), range.first.toString(), range.last.toString()), null)?.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val key = rows.getString(0)?.let { smsHistoryKey(it, normalize) } ?: continue
                    val pending = groups[key] ?: continue
                    val time = rows.getLong(2)
                    val id = rows.getLong(3)
                    if (!visibility.includes(id, key, time) || pending.none { abs(it.timestamp - time) <= SMS_MIRROR_WINDOW }) continue
                    val body = rows.getString(1) ?: continue
                    val hash = smsBodyHash(body)
                    if (pending.any { it.hash == hash }) add(DeviceSmsMirror(id, key, hash, time))
                }
            }
        }.orEmpty()
        matchDeletedSmsMirrors(visibility.pending, candidates).also(chat::rememberDeviceMirrors)
    }
    return visibility.copy(hidden = visibility.hidden + matches.values)
}

private val SMS_HISTORY_TYPES = "${Sms.TYPE} IN (?,?)"
private val SMS_HISTORY_TYPE_ARGS = arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), Sms.MESSAGE_TYPE_SENT.toString())

private fun deviceSmsRows(resolver: ContentResolver): Cursor? {
    val columns = arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE, Sms.STATUS, Sms._ID)
    return resolver.query(Sms.CONTENT_URI, columns, SMS_HISTORY_TYPES, SMS_HISTORY_TYPE_ARGS, "${Sms.DATE} DESC, ${Sms._ID} DESC")
}

private fun Cursor.readDeviceMessage(): SmsMessage {
    val sent = getInt(3) == Sms.MESSAGE_TYPE_SENT
    val status = if (!sent) null else if (!isNull(4) && getInt(4) == Sms.STATUS_COMPLETE) SmsReplyStatus.DELIVERED
        else SmsReplyStatus.SENT
    return SmsMessage(getString(1).orEmpty(), getLong(2), sent, status, deviceId = getLong(5))
}

internal fun usableSmsId(id: Int) = id in 1 until Int.MAX_VALUE

// null means that Android hid the subscription list. An empty list means no active SIM.
internal fun activeSmsAccounts(context: Context): List<SmsAccount>? =
    platformOr("Cannot list SMS SIMs", null) {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED)
            return@platformOr null
        context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList
            ?.mapNotNull { info ->
                val id = info.subscriptionId
                val index = info.simSlotIndex
                if (!usableSmsId(id) || index < 0) return@mapNotNull null
                val slot = "SIM ${index + 1}"
                val name = info.displayName?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != slot }
                SmsAccount(id, if (name == null) slot else "$slot · $name", index)
            }?.sortedBy { it.slotIndex }?.distinctBy { it.id }
    }

// Slot indices are only for display. A real subscription may itself have ID 1.
internal fun smsRouteIds(active: List<SmsAccount>?, chosen: Int?, default: Int?): List<Int> {
    val ids = active?.map { it.id }?.filter(::usableSmsId)?.distinct()
    return listOfNotNull(
        chosen?.takeIf { ids != null && it in ids },
        default?.takeIf { usableSmsId(it) && (ids == null || it in ids) },
        ids?.singleOrNull()
    ).distinct()
}
