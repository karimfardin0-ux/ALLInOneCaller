package app.peacemode

import java.text.Normalizer
import java.text.Collator
import java.util.Locale
import kotlin.math.abs

internal data class ContactReference(val id: Long, val lookupKey: String?)

internal data class PhoneContact(
    val name: String, val numbers: List<String>, val reference: ContactReference? = null
)

internal const val CONTACT_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ#"

internal fun contactLetter(name: String): Char {
    val first = Normalizer.normalize(name.trimStart(), Normalizer.Form.NFD).firstOrNull()?.uppercaseChar()
    return first?.takeIf { it in 'A'..'Z' } ?: '#'
}

internal fun contactsByAlphabet(contacts: List<PhoneContact>, locale: Locale = Locale.getDefault()): List<PhoneContact> {
    val nameOrder = Collator.getInstance(locale)
    return contacts.sortedWith(compareBy<PhoneContact> { CONTACT_ALPHABET.indexOf(contactLetter(it.name)) }
        .thenComparator { a, b -> nameOrder.compare(a.name, b.name) })
}

internal fun contactSectionStarts(people: List<PhoneContact>): Map<Char, Int> = buildMap {
    people.forEachIndexed { index, person -> putIfAbsent(contactLetter(person.name), index) }
}

internal enum class PhoneCallType(val label: String, val glyph: String) {
    INCOMING("Incoming", "INCOMING"),
    OUTGOING("Outgoing", "OUTGOING"),
    MISSED("Missed", "MISSED"),
    REJECTED("Rejected", "SCREENED"),
    BLOCKED("Blocked", "SCREENED"),
    OTHER("Phone call", "PHONE")
}

internal data class CallHistoryKey(val fromDevice: Boolean, val id: Long)
internal data class DeviceCallRecord(val id: Long, val time: Long)

internal data class DeviceCall(
    val name: String?,
    val number: String?,
    val time: Long,
    val type: PhoneCallType,
    val screened: Boolean = false,
    val event: CallEvent? = null,
    val recordId: Long? = null,
    val durationSeconds: Long? = null
) {
    val historyKey: CallHistoryKey? get() = recordId?.let { CallHistoryKey(true, it) }
        ?: event?.let { CallHistoryKey(false, it.id) }
    val deviceRecord: DeviceCallRecord? get() = recordId?.let { DeviceCallRecord(it, time) }

    val direction: String get() = if (screened) "PeaceMode screened · ${type.label}" else type.label
    val glyph: String get() = if (screened) "SCREENED" else type.glyph
    val historyStatus: String get() = if (event?.action == CallAction.DECLINED || (screened && type == PhoneCallType.BLOCKED))
        "Declined by PeaceMode" else type.label
    val historyDuration: String get() = when {
        type in listOf(PhoneCallType.MISSED, PhoneCallType.REJECTED, PhoneCallType.BLOCKED) && (durationSeconds ?: 0) == 0L ->
            "0s · Not connected"
        durationSeconds == null -> "Duration unavailable"
        else -> callLength(durationSeconds)
    }
}

internal fun callLength(seconds: Long): String {
    val total = seconds.coerceAtLeast(0L)
    return buildList {
        if (total >= 3_600) add("${total / 3_600}h")
        if (total >= 60 && total / 60 % 60 != 0L) add("${total / 60 % 60}m")
        add("${total % 60}s")
    }.joinToString(" ")
}

internal fun CallEvent.deviceCall(): DeviceCall = DeviceCall(name, number, time,
    if (action == CallAction.DECLINED) PhoneCallType.BLOCKED else PhoneCallType.INCOMING,
    screened = true, event = this)

internal fun mergeScreenedCalls(
    calls: List<DeviceCall>, inbox: List<CallEvent>, normalize: (String) -> String
): List<DeviceCall> {
    val byNumber = inbox.groupBy { normalize(it.number) }
    val linked = mutableSetOf<Long>()
    return calls.map { call ->
        val key = call.number?.let(normalize).orEmpty()
        if (key.isBlank() || call.type in setOf(PhoneCallType.OUTGOING, PhoneCallType.OTHER) ||
            (call.type == PhoneCallType.BLOCKED && !call.screened)) return@map call
        val event = byNumber[key].orEmpty().asSequence()
            .filter { it.id !in linked && abs(it.time - call.time) <= 5_000L }
            .filter {
                when (call.type) {
                    PhoneCallType.BLOCKED -> it.action == CallAction.DECLINED
                    PhoneCallType.REJECTED -> true
                    else -> it.action != CallAction.DECLINED
                }
            }
            .take(2)
            .toList().singleOrNull() ?: return@map call
        linked.add(event.id)
        call.copy(name = call.name ?: event.name, screened = true, event = event)
    }
}

internal fun phoneSearchMatches(query: String, name: String?, number: String?): Boolean {
    val term = query.trim()
    if (term.isEmpty() || name?.contains(term, ignoreCase = true) == true) return true
    if (term.any { !it.isDigit() && it !in "+-(). " }) return false
    val digits = term.mapNotNull(Char::digitToIntOrNull).joinToString("")
    if (digits.isEmpty()) return false
    return number?.mapNotNull(Char::digitToIntOrNull)?.joinToString("")?.contains(digits) == true ||
        name?.let(::t9Code)?.contains(digits) == true
}

private fun t9Code(name: String): String {
    val letters = Normalizer.normalize(name, Normalizer.Form.NFD).uppercase(Locale.ROOT)
    return buildString {
        for (letter in letters) {
            when (letter) {
                in 'A'..'C' -> append('2')
                in 'D'..'F' -> append('3')
                in 'G'..'I' -> append('4')
                in 'J'..'L' -> append('5')
                in 'M'..'O' -> append('6')
                in 'P'..'S' -> append('7')
                in 'T'..'V' -> append('8')
                in 'W'..'Z' -> append('9')
            }
        }
    }
}
