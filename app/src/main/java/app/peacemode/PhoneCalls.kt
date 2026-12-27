package app.peacemode

import android.content.ContentResolver
import android.net.Uri
import android.provider.CallLog.Calls
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup

internal fun readPhoneContacts(resolver: ContentResolver, includeWithoutNumbers: Boolean = false): List<PhoneContact> {
    data class Person(val name: String, val reference: ContactReference, val numbers: MutableSet<String> = linkedSetOf())
    val people = linkedMapOf<Long, Person>()
    if (includeWithoutNumbers) {
        resolver.query(Contacts.CONTENT_URI, arrayOf(Contacts._ID, Contacts.DISPLAY_NAME_PRIMARY, Contacts.LOOKUP_KEY),
            null, null, "${Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE")?.use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getLong(0)
                people[id] = Person(rows.getString(1).orEmpty().ifBlank { "Unnamed contact" },
                    ContactReference(id, rows.getString(2)))
            }
        }
    }
    resolver.query(Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER, Phone.LOOKUP_KEY),
        null, null, "${Phone.DISPLAY_NAME} COLLATE NOCASE")?.use { rows ->
        while (rows.moveToNext()) {
            val number = rows.getString(2)?.takeIf { it.any(Char::isDigit) } ?: continue
            val id = rows.getLong(0)
            val person = people.getOrPut(id) {
                Person(rows.getString(1)?.takeIf(String::isNotBlank) ?: number, ContactReference(id, rows.getString(3)))
            }
            person.numbers.add(number)
        }
    }
    return people.values.map { PhoneContact(it.name, it.numbers.toList(), it.reference) }
}

internal fun findContactsByNumber(
    resolver: ContentResolver, number: String, normalize: (String) -> String
): List<PhoneContact> {
    val key = normalize(number).takeIf(String::isNotBlank) ?: return emptyList()
    val found = linkedMapOf<Long, PhoneContact>()
    val projection = arrayOf(PhoneLookup._ID, PhoneLookup.LOOKUP_KEY, PhoneLookup.DISPLAY_NAME, PhoneLookup.NUMBER)
    for (value in listOf(number, key).distinct()) {
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(value))
        resolver.query(uri, projection, null, null, null)?.use { rows ->
            while (rows.moveToNext()) {
                val saved = rows.getString(3) ?: continue
                if (normalize(saved) != key) continue
                val id = rows.getLong(0)
                found[id] = PhoneContact(rows.getString(2).orEmpty().ifBlank { number }, listOf(saved),
                    ContactReference(id, rows.getString(1)))
            }
        }
    }
    return found.values.toList()
}

internal fun readDeviceCalls(resolver: ContentResolver, packageName: String, limit: Int): List<DeviceCall>? =
    readCallLog(resolver, packageName, Calls.CONTENT_URI, limit)

internal fun readDeviceCallHistory(
    resolver: ContentResolver, packageName: String, number: String, normalize: (String) -> String
): List<DeviceCall>? {
    val key = normalize(number)
    if (key.isBlank()) return emptyList()
    val filtered = listOf(number, key).distinct().mapNotNull { value ->
        val uri = Uri.withAppendedPath(Calls.CONTENT_FILTER_URI, Uri.encode(value))
        platformOr("Call log number filter unavailable", null) { readCallLog(resolver, packageName, uri, null) }
    }
    val calls = if (filtered.isEmpty()) readCallLog(resolver, packageName, Calls.CONTENT_URI, null) ?: return null
        else filtered.flatten()
    return calls.filter { it.number?.let(normalize) == key }
        .distinctBy { it.recordId }.sortedByDescending { it.time }
}

private fun readCallLog(resolver: ContentResolver, packageName: String, uri: Uri, limit: Int?): List<DeviceCall>? =
    try {
        readCallLog(resolver, packageName, uri, limit, includeScreening = true)
    } catch (_: IllegalArgumentException) {
        readCallLog(resolver, packageName, uri, limit, includeScreening = false)
    }

private fun readCallLog(
    resolver: ContentResolver, packageName: String, uri: Uri, limit: Int?, includeScreening: Boolean
): List<DeviceCall>? {
    val core = arrayOf(Calls.CACHED_NAME, Calls.NUMBER, Calls.NUMBER_PRESENTATION, Calls.DATE, Calls.TYPE, Calls._ID, Calls.DURATION)
    val columns = if (includeScreening) core + arrayOf(Calls.BLOCK_REASON, Calls.CALL_SCREENING_COMPONENT_NAME) else core
    val requested = limit?.let { uri.buildUpon().appendQueryParameter(Calls.LIMIT_PARAM_KEY, it.toString()).build() } ?: uri
    return resolver.query(requested, columns, null, null, "${Calls.DATE} DESC")?.use { rows ->
        buildList {
            while ((limit == null || size < limit) && rows.moveToNext()) {
                val type = when (rows.getInt(4)) {
                    Calls.INCOMING_TYPE -> PhoneCallType.INCOMING
                    Calls.OUTGOING_TYPE -> PhoneCallType.OUTGOING
                    Calls.MISSED_TYPE -> PhoneCallType.MISSED
                    Calls.REJECTED_TYPE -> PhoneCallType.REJECTED
                    Calls.BLOCKED_TYPE -> PhoneCallType.BLOCKED
                    else -> PhoneCallType.OTHER
                }
                val number = rows.getString(1)?.trim()?.takeIf {
                    rows.getInt(2) == Calls.PRESENTATION_ALLOWED &&
                        it !in setOf("-1", "-2", "-3") && it.any(Char::isDigit)
                }
                val screened = includeScreening && type == PhoneCallType.BLOCKED &&
                    rows.getInt(7) == Calls.BLOCK_REASON_CALL_SCREENING_SERVICE &&
                    rows.getString(8)?.substringBefore('/') == packageName
                add(DeviceCall(rows.getString(0)?.takeIf { number != null && it.isNotBlank() },
                    number, rows.getLong(3), type, screened,
                    recordId = rows.getLong(5), durationSeconds = if (rows.isNull(6)) null else rows.getLong(6)))
            }
        }
    }
}
