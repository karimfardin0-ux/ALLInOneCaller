package app.peacemode

import android.content.ContentResolver
import android.provider.CallLog.Calls

internal data class CallDeletionResult(
    val message: String, val removed: Set<CallHistoryKey> = emptySet(), val clearedAll: Boolean = false
)

internal fun deleteSelectedCalls(engine: PeaceEngine, calls: List<DeviceCall>): CallDeletionResult {
    val removedFromDevice = deleteDeviceRecords(engine.context.contentResolver, calls.mapNotNull(DeviceCall::deviceRecord))
    val eligible = calls.filter { call ->
        val record = call.deviceRecord
        record == null || record in removedFromDevice
    }
    val removedLocal = platformOr("Cannot delete selected PeaceMode calls", false) {
        engine.store.deleteCallRecords(eligible.mapNotNull { it.event?.id })
        true
    }
    val completed = eligible.filter { removedLocal || it.event == null }.mapNotNull(DeviceCall::historyKey).toSet()
    val message = when {
        !removedLocal -> "PeaceMode could not remove some local call records."
        completed.size < calls.size -> "Deleted ${completed.size} of ${calls.size} calls. Android kept the remaining entries."
        completed.size == 1 -> "Call deleted."
        else -> "Deleted ${completed.size} calls."
    }
    return CallDeletionResult(message, removed = completed)
}

internal fun clearCallHistory(engine: PeaceEngine): CallDeletionResult {
    val resolver = engine.context.contentResolver
    val local = platformOr("Cannot list local call records to clear", null) { engine.store.callRecordIds() }
        ?: return CallDeletionResult("Couldn’t read PeaceMode’s call history.")
    val device = platformOr("Cannot list device call log to clear", null) { readDeviceRecords(resolver, null, null) }
        ?: return CallDeletionResult("Android didn’t provide access to the call log.")
    val removed = deleteDeviceRecords(resolver, device)
    if (removed.size < device.size) {
        return CallDeletionResult("Android could not delete ${device.size - removed.size} call log entries. Retry to finish clearing the history.")
    }
    val cleared = platformOr("Cannot clear PeaceMode call records", false) {
        engine.store.deleteCallRecords(local)
        true
    }
    return if (cleared) CallDeletionResult("Call history cleared.", clearedAll = true)
    else CallDeletionResult("Android’s call log cleared. PeaceMode could not clear its local records.")
}

private fun deleteDeviceRecords(resolver: ContentResolver, records: List<DeviceCallRecord>): Set<DeviceCallRecord> =
    buildSet {
        for (batch in records.distinct().chunked(100)) {
            val where = batch.joinToString(" OR ", prefix = "(", postfix = ")") { "(${Calls._ID} = ? AND ${Calls.DATE} = ?)" }
            val args = batch.flatMap { listOf(it.id.toString(), it.time.toString()) }.toTypedArray()
            val deleted = platformOr("Cannot delete device call log entries", null) {
                resolver.delete(Calls.CONTENT_URI, where, args)
            }
            if (deleted == batch.size) addAll(batch)
            else {
                // Some providers return zero when access is denied or a record has already been removed.
                val remaining = platformOr("Cannot check deleted device calls", null) {
                    readDeviceRecords(resolver, where, args)?.toHashSet()
                }
                if (remaining != null) addAll(batch.filterNot { it in remaining })
            }
        }
    }

private fun readDeviceRecords(resolver: ContentResolver, where: String?, args: Array<String>?): List<DeviceCallRecord>? =
    resolver.query(Calls.CONTENT_URI, arrayOf(Calls._ID, Calls.DATE), where, args, null)?.use { rows ->
        buildList {
            while (rows.moveToNext()) add(DeviceCallRecord(rows.getLong(0), rows.getLong(1)))
        }
    }
