package app.peacemode

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

internal class ModeAlarmQueue(private val store: PeaceStore) {
    fun add(db: SQLiteDatabase, alarm: ModeAlarm) {
        db.insertWithOnConflict("mode_alarms", null, ContentValues().apply {
            put("id", alarm.id)
            put("name", alarm.name)
            put("started", alarm.startedAt)
            put("ended", alarm.endedAt)
            put("trigger_at", alarm.triggerAt)
            put("tone", alarm.options.tone)
            put("ramp", if (alarm.options.gradual) 1 else 0)
            put("vibrate", if (alarm.options.vibrate) 1 else 0)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun next(now: Long): Long? = store.readableDatabase.rawQuery("""
        SELECT MIN(trigger_at) FROM mode_alarms
        WHERE ringing_since IS NULL AND trigger_at >= ?
        AND NOT EXISTS (SELECT 1 FROM mode_alarms WHERE ringing_since >= ?)
    """.trimIndent(), arrayOf((now - ALARM_GRACE).toString(), (now - ALARM_RING_LIMIT).toString())).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }

    fun ringing(now: Long): ModeAlarm? = store.readableDatabase.rawQuery(
        "$SELECT WHERE ringing_since >= ? LIMIT 1", arrayOf((now - ALARM_RING_LIMIT).toString())
    ).use { if (it.moveToFirst()) it.alarm() else null }

    fun snoozed(now: Long): ModeAlarm? = store.readableDatabase.rawQuery(
        "$SELECT WHERE ringing_since IS NULL AND trigger_at > ended AND trigger_at >= ? ORDER BY trigger_at LIMIT 1",
        arrayOf(now.toString())
    ).use { if (it.moveToFirst()) it.alarm() else null }

    fun claim(now: Long): ModeAlarm? {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            db.delete("mode_alarms", "(ringing_since IS NULL AND trigger_at < ?) OR ringing_since < ?",
                arrayOf((now - ALARM_GRACE).toString(), (now - ALARM_RING_LIMIT).toString()))
            val occupied = db.rawQuery("SELECT 1 FROM mode_alarms WHERE ringing_since IS NOT NULL LIMIT 1", null)
                .use { it.moveToFirst() }
            val due = if (occupied) null else db.rawQuery(
                "$SELECT WHERE ringing_since IS NULL AND trigger_at <= ? ORDER BY trigger_at LIMIT 1", arrayOf(now.toString())
            ).use { if (it.moveToFirst()) it.alarm() else null }
            if (due != null) db.execSQL("UPDATE mode_alarms SET ringing_since = ? WHERE id = ?", arrayOf<Any>(now, due.id))
            db.setTransactionSuccessful()
            return due?.copy(ringingSince = now)
        } finally {
            db.endTransaction()
        }
    }

    fun idsForMode(modeId: String): List<String> = store.readableDatabase.rawQuery(
        "SELECT a.id FROM mode_alarms a JOIN sessions s ON s.id = a.id WHERE s.mode = ?", arrayOf(modeId)
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }

    fun finish(id: String, snoozeUntil: Long?): Boolean {
        val db = store.writableDatabase
        if (snoozeUntil == null) return db.delete("mode_alarms", "id = ?", arrayOf(id)) == 1
        return db.update("mode_alarms", ContentValues().apply {
            put("trigger_at", snoozeUntil)
            putNull("ringing_since")
        }, "id = ? AND ringing_since IS NOT NULL", arrayOf(id)) == 1
    }

    fun restoreAfterBoot() {
        // A ringing service cannot survive reboot. Re-arm a recent unfinished alarm through AlarmManager.
        val now = System.currentTimeMillis()
        store.writableDatabase.execSQL("""
            UPDATE mode_alarms SET ringing_since = NULL WHERE ringing_since >= ? AND trigger_at >= ?
        """.trimIndent(), arrayOf(now - ALARM_RING_LIMIT, now - ALARM_GRACE))
    }

    private fun Cursor.alarm() = ModeAlarm(getString(0), getString(1), getLong(2), getLong(3), getLong(4),
        ModeAlarmOptions(true, getString(5), gradual = getInt(6) != 0, vibrate = getInt(7) != 0),
        if (isNull(8)) null else getLong(8))

    companion object {
        private const val SELECT =
            "SELECT id, name, started, ended, trigger_at, tone, ramp, vibrate, ringing_since FROM mode_alarms"

        fun create(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE mode_alarms (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, started INTEGER NOT NULL, ended INTEGER NOT NULL,
                    trigger_at INTEGER NOT NULL, tone TEXT, ramp INTEGER NOT NULL, vibrate INTEGER NOT NULL,
                    ringing_since INTEGER
                )
            """.trimIndent())
        }
    }
}
