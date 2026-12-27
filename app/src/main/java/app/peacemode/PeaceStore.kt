package app.peacemode

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

internal const val WHATSAPP_COOLDOWN = 30 * MINUTE
internal const val WHATSAPP_DISPATCH_MS = 12_000L

internal data class PendingWhatsAppReply(
    val number: String, val name: String?, val message: String, val callId: Long?,
    val sessionId: String, val modeId: String, val createdAt: Long, val targetPackage: String
)

internal data class WhatsAppReply(
    val id: Long, val number: String, val name: String?, val message: String, val time: Long, val source: String
)

internal class PeaceStore(context: Context) : SQLiteOpenHelper(context, "peacemode.db", null, 16) {
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var autoRecordCalls: AutoRecordScope
        get() {
            val value = prefs.getString("auto_record_calls", null)
            return AutoRecordScope.values().firstOrNull { it.name == value } ?: AutoRecordScope.OFF
        }
        set(value) { prefs.edit().putString("auto_record_calls", value.name).apply() }

    var buttonVibration: Boolean
        get() = prefs.getBoolean("button_vibration", true)
        set(enabled) { prefs.edit().putBoolean("button_vibration", enabled).apply() }

    // Independent from the chat picker. Only subscription IDs from Android
    // are saved. No preference keeps the original incoming-line behavior.
    var callerReplySim: Int?
        get() = prefs.getInt("caller_reply_subscription", -1).takeIf(::usableSmsId)
        set(value) {
            val edit = prefs.edit()
            if (value != null && usableSmsId(value)) edit.putInt("caller_reply_subscription", value)
            else edit.remove("caller_reply_subscription")
            edit.apply()
        }

    var autoReplyWhatsApp: Boolean
        get() = prefs.getBoolean("auto_reply_whatsapp", false)
        set(value) {
            prefs.edit().putBoolean("auto_reply_whatsapp", value).apply()
            if (!value) clearPendingWhatsAppReply()
        }

    // A dispatch is a one-use capability for this process, never restored from disk.
    @Volatile private var dispatch: PendingWhatsAppReply? = null
    init { prefs.edit().remove("pending_whatsapp_reply").apply() }

    val chat = ChatStore(this)
    val media = MediaRelayStore(this)
    val modeAlarms = ModeAlarmQueue(this)
    val recordings = RecordingCatalog(context.applicationContext, this)
    val photos by lazy { ContactPhotoStore(appContext, this) }

    var incomingRingtone: CallRingtone
        get() {
            val uri = prefs.getString("incoming_ringtone_uri", null)?.let(Uri::parse)
            return if (uri == null) IncomingRingtones.systemDefault()
            else CallRingtone(uri, prefs.getString("incoming_ringtone_name", null) ?: "Device ringtone")
        }
        set(ringtone) {
            prefs.edit().putString("incoming_ringtone_uri", ringtone.uri.toString())
                .putString("incoming_ringtone_name", ringtone.name).apply()
        }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE active (slot INTEGER PRIMARY KEY CHECK(slot = 1), data TEXT NOT NULL)")
        db.execSQL("""
            CREATE TABLE sessions (
                id TEXT PRIMARY KEY, mode TEXT NOT NULL, started INTEGER NOT NULL, ended INTEGER NOT NULL,
                duration INTEGER NOT NULL, completed INTEGER NOT NULL, spans TEXT
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE calls (
                id INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, match_key TEXT NOT NULL,
                number TEXT NOT NULL, name TEXT, time INTEGER NOT NULL, mode TEXT NOT NULL,
                action TEXT NOT NULL, reason TEXT NOT NULL, repeated INTEGER NOT NULL,
                seen INTEGER NOT NULL DEFAULT 0, active_mode TEXT, handled_at INTEGER
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX CALL_WINDOW ON calls(session, match_key, time)")
        db.execSQL("CREATE INDEX CALL_TIME ON calls(time)")
        db.execSQL("CREATE TABLE call_totals (action TEXT PRIMARY KEY, total INTEGER NOT NULL)")
        createSmsReplies(db)
        createSmsEmergencies(db)
        createManualSms(db)
        ChatStore.create(db)
        ChatStore.addAttachments(db)
        ChatStore.addMessageDeletion(db)
        MediaRelayStore.create(db)
        MediaRelayStore.addRecalls(db)
        ModeAlarmQueue.create(db)
        RecordingCatalog.create(db)
        createWhatsAppReplies(db)
        addSmsFailures(db)
        addSmsRouting(db)
        ContactPhotoStore.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) db.execSQL("ALTER TABLE sessions ADD COLUMN spans TEXT")
        if (oldVersion < 4) db.execSQL("ALTER TABLE calls ADD COLUMN active_mode TEXT")
        if (oldVersion in 2..3) {
            db.execSQL("ALTER TABLE sms_replies ADD COLUMN message TEXT")
            db.execSQL("ALTER TABLE sms_replies ADD COLUMN parts_total INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE sms_replies ADD COLUMN parts_sent INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE calls ADD COLUMN handled_at INTEGER")
            db.execSQL("UPDATE calls SET handled_at = time WHERE action IN ('SILENCED', 'DECLINED')")
            createSmsEmergencies(db)
            if (oldVersion >= 2) db.execSQL("ALTER TABLE sms_replies RENAME TO sms_replies_v4")
            createSmsReplies(db)
            if (oldVersion >= 2) {
                db.execSQL("""
                    INSERT INTO sms_replies
                        (session, match_key, call_id, status, message, parts_total, parts_sent, parts_finished, requested_at, sent_at)
                    SELECT COALESCE(c.session, CASE WHEN r.session LIKE 'contact-call:%' THEN 'single-contact' ELSE r.session END),
                        r.match_key, r.call_id, r.status, r.message, r.parts_total, r.parts_sent,
                        CASE WHEN r.status = 'QUEUED' THEN r.parts_sent ELSE r.parts_total END,
                        COALESCE(c.time, 0), CASE WHEN r.status = 'SENT' THEN c.time END
                    FROM sms_replies_v4 r LEFT JOIN calls c ON c.id = r.call_id
                """.trimIndent())
                db.execSQL("DROP TABLE sms_replies_v4")
            }
        }
        if (oldVersion < 6) createManualSms(db)
        if (oldVersion < 7) ChatStore.create(db)
        if (oldVersion < 8) ChatStore.addAttachments(db)
        if (oldVersion < 9) ChatStore.addMessageDeletion(db)
        if (oldVersion < 10) MediaRelayStore.create(db)
        if (oldVersion < 11) MediaRelayStore.addRecalls(db)
        if (oldVersion < 12) {
            ModeAlarmQueue.create(db)
            RecordingCatalog.create(db)
        }
        if (oldVersion < 13) createWhatsAppReplies(db)
        if (oldVersion < 14) addSmsFailures(db)
        if (oldVersion < 15) addSmsRouting(db)
        if (oldVersion < 16) ContactPhotoStore.create(db)
    }

    private fun addSmsRouting(db: SQLiteDatabase) {
        // Existing and unclassified callbacks must never qualify for automatic retry.
        db.execSQL("ALTER TABLE chat_sms_sent_parts ADD COLUMN route_failed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE reply_sent_parts ADD COLUMN route_failed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE sms_replies ADD COLUMN subscription INTEGER")
    }

    private fun addSmsFailures(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE sms_replies ADD COLUMN send_error TEXT")
        db.execSQL("CREATE TABLE reply_sent_parts (call_id INTEGER NOT NULL, part INTEGER NOT NULL, PRIMARY KEY(call_id, part))")
        db.execSQL("CREATE TRIGGER clear_reply_parts AFTER DELETE ON sms_replies BEGIN DELETE FROM reply_sent_parts WHERE call_id=OLD.call_id; END")
    }

    private fun createWhatsAppReplies(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE whatsapp_reply_cooldowns (match_key TEXT PRIMARY KEY, last_reply INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE whatsapp_replies (id INTEGER PRIMARY KEY AUTOINCREMENT, call_id INTEGER UNIQUE, match_key TEXT NOT NULL, number TEXT NOT NULL, name TEXT, message TEXT NOT NULL, time INTEGER NOT NULL, source TEXT NOT NULL)")
        db.execSQL("CREATE INDEX WHATSAPP_REPLY_TIME ON whatsapp_replies(time)")
    }

    private fun createSmsReplies(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE sms_replies (
                session TEXT NOT NULL, match_key TEXT NOT NULL,
                call_id INTEGER PRIMARY KEY, status TEXT NOT NULL, message TEXT,
                parts_total INTEGER NOT NULL DEFAULT 1, parts_sent INTEGER NOT NULL DEFAULT 0,
                parts_finished INTEGER NOT NULL DEFAULT 0, requested_at INTEGER NOT NULL,
                sent_at INTEGER, cooldown_active INTEGER NOT NULL DEFAULT 1
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX SMS_COOLDOWN ON sms_replies(match_key, cooldown_active, status, requested_at)")
    }

    private fun createSmsEmergencies(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX CALLS_HANDLED ON calls(match_key, handled_at)")
        db.execSQL("CREATE TABLE sms_emergencies (match_key TEXT PRIMARY KEY, granted_at INTEGER NOT NULL, expires_at INTEGER NOT NULL)")
    }

    private fun createManualSms(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE manual_sms (
                id INTEGER PRIMARY KEY AUTOINCREMENT, match_key TEXT NOT NULL, requested_at INTEGER NOT NULL,
                status TEXT NOT NULL, parts_total INTEGER NOT NULL,
                parts_sent INTEGER NOT NULL DEFAULT 0, parts_finished INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX MANUAL_SMS_RECIPIENT ON manual_sms(match_key, id)")
    }

    fun allowEmergencyFromSms(key: String, now: Long, lookbackMinutes: Int, breakthroughMinutes: Int) {
        val db = writableDatabase
        db.delete("sms_emergencies", "expires_at <= ?", arrayOf(now.toString()))
        db.execSQL("""
            INSERT OR REPLACE INTO sms_emergencies (match_key, granted_at, expires_at)
            SELECT ?, ?, ? FROM calls
            WHERE match_key = ? AND handled_at BETWEEN ? AND ? AND action IN ('SILENCED', 'DECLINED')
            LIMIT 1
        """.trimIndent(), arrayOf<Any>(key, now, now + breakthroughMinutes * MINUTE,
            key, now - lookbackMinutes * MINUTE, now))
    }

    fun hasSmsEmergency(key: String, now: Long): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM sms_emergencies WHERE match_key = ? AND granted_at <= ? AND expires_at > ?",
        arrayOf(key, now.toString(), now.toString())
    ).use { it.moveToFirst() }

    fun clearSmsEmergencies() {
        writableDatabase.delete("sms_emergencies", null, null)
    }

    fun modes(): List<Mode> {
        val saved = prefs.objects("modes").mapNotNull { runCatching { it.toMode() }.getOrNull() }
        return availableModes(saved, prefs.getStringSet("removed_builtin_modes", emptySet()).orEmpty())
    }

    fun quickMode(): Mode? = modes().quickMode(options.quickMode)

    fun setModes(modes: List<Mode>, deletedId: String? = null) {
        val edit = prefs.edit()
            .putString("modes", JSONArray(modes.map { it.toJson() }).toString())
            .putStringSet("removed_builtin_modes", Mode.builtInIds - modes.map { it.id }.toSet())
            .putString("quick_mode", modes.quickMode(options.quickMode)?.id.orEmpty())
        if (deletedId != null) {
            val updated = contacts().map { it.copy(modes = it.modes - deletedId) }
            edit.remove("dismissed_schedule:$deletedId")
                .putString("contacts", JSONArray(contactObjects(updated)).toString())
        }
        edit.apply()
    }

    fun dismissedSchedule(modeId: String): String? = prefs.getString("dismissed_schedule:$modeId", null)

    fun dismissSchedules(windows: List<ScheduledWindow>) {
        if (windows.isEmpty()) return
        val edit = prefs.edit()
        windows.forEach { edit.putString("dismissed_schedule:${it.mode.id}", it.key) }
        edit.apply()
    }

    fun clearScheduleDismissal(modeId: String) {
        prefs.edit().remove("dismissed_schedule:$modeId").apply()
    }

    fun contacts(): List<PriorityContact> = prefs.objects("contacts").mapNotNull { value ->
        runCatching {
            PriorityContact(value.getString("id"), value.getString("name"), value.optString("label"),
                value.optJSONArray("numbers").strings(), value.optBoolean("always"),
                value.optBoolean("emergency"), value.optJSONArray("modes").strings().toSet())
        }.getOrNull()
    }

    fun setContacts(contacts: List<PriorityContact>) = prefs.putObjects("contacts", contactObjects(contacts))

    private fun contactObjects(contacts: List<PriorityContact>) = contacts.map {
        JSONObject().put("id", it.id).put("name", it.name).put("label", it.label)
            .put("numbers", JSONArray(it.numbers)).put("always", it.always).put("emergency", it.emergency)
            .put("modes", JSONArray(it.modes.toList()))
    }

    fun contactRule(): ContactRule? = prefs.getString("contact_rule", null)?.let { saved ->
        runCatching {
            val rule = JSONObject(saved)
            ContactRule(rule.getString("name"), rule.optJSONArray("numbers").strings(),
                CallPolicy.valueOf(rule.getString("calls")), rule.optBoolean("enabled"),
                rule.optBoolean("send_sms", true), rule.optString("reply_text", ContactRule.SMS_MESSAGE),
                rule.optInt("decline_seconds", DEFAULT_DECLINE_SECONDS).coerceIn(1, MAX_DECLINE_SECONDS))
        }.getOrNull()
    }

    fun saveContactRule(rule: ContactRule) {
        val previous = contactRule()
        if (previous?.enabled == true && (!rule.enabled || previous.numbers != rule.numbers)) {
            resetReplyCooldowns(SINGLE_CONTACT_SCOPE)
        }
        val data = JSONObject().put("name", rule.name).put("numbers", JSONArray(rule.numbers))
            .put("calls", rule.calls.name).put("enabled", rule.enabled)
            .put("send_sms", rule.sendSms).put("reply_text", rule.replyText).put("decline_seconds", rule.declineSeconds)
        prefs.edit().putString("contact_rule", data.toString()).apply()
    }

    var options: Options
        get() = Options(prefs.getBoolean("repeat_enabled", false), prefs.getInt("repeat_trigger", 2),
            prefs.getInt("repeat_minutes", 5), prefs.getBoolean("lock_screen", false),
            prefs.getString("quick_mode", Mode.STUDY) ?: Mode.STUDY, prefs.getBoolean("sms_replies", false),
            prefs.getBoolean("sms_emergency", false),
            prefs.getString("sms_keywords", null)?.let(::emergencyKeywords) ?: DEFAULT_EMERGENCY_KEYWORDS,
            ReplyCooldown.restore(prefs.getString("sms_cooldown", null), prefs.getInt("sms_cooldown_minutes", 0)),
            prefs.getInt("sms_lookback_minutes", DEFAULT_SMS_LOOKBACK_MINUTES).coerceAtLeast(1),
            prefs.getInt("sms_breakthrough_minutes", DEFAULT_SMS_BREAKTHROUGH_MINUTES).coerceAtLeast(1),
            prefs.getString("sms_default_template", null),
            prefs.getBoolean("unknown_protection", false),
            prefs.getInt("unknown_decline_seconds", DEFAULT_DECLINE_SECONDS).coerceIn(1, MAX_DECLINE_SECONDS),
            prefs.getBoolean("unknown_sms_enabled", false),
            prefs.getString("unknown_sms_template", null))
        set(value) {
            prefs.edit().putBoolean("repeat_enabled", value.repeatEnabled)
                .putInt("repeat_trigger", value.repeatTrigger).putInt("repeat_minutes", value.repeatMinutes)
                .putBoolean("lock_screen", value.lockScreen).putString("quick_mode", value.quickMode)
                .putBoolean("sms_replies", value.smsReplies)
                .putBoolean("sms_emergency", value.smsEmergency)
                .putString("sms_keywords", value.smsKeywords.joinToString(", "))
                .putString("sms_cooldown", if (value.smsCooldown.minutes == null) "SESSION" else "MINUTES")
                .putInt("sms_cooldown_minutes", value.smsCooldown.minutes ?: 0)
                .putInt("sms_lookback_minutes", value.smsLookbackMinutes)
                .putInt("sms_breakthrough_minutes", value.smsBreakthroughMinutes)
                .putString("sms_default_template", value.smsDefaultTemplate)
                .putBoolean("unknown_protection", value.unknownProtection)
                .putInt("unknown_decline_seconds", value.unknownDeclineSeconds)
                .putBoolean("unknown_sms_enabled", value.unknownSmsEnabled)
                .putString("unknown_sms_template", value.unknownSmsTemplate).apply()
        }

    var shortcuts: HardwareShortcuts
        get() = HardwareShortcuts(
            focusEnabled = prefs.getBoolean("gesture_focus_enabled", false),
            focusExit = readShortcutChoice("gesture_focus_exit", FocusExit.PAUSE),
            focusGesture = readShortcutChoice("gesture_focus_type", FocusGesture.VOLUME),
            sensitivity = readShortcutChoice("gesture_shake_sensitivity", ShakeSensitivity.MEDIUM),
            focusSequence = readVolumeSequence("gesture_focus_sequence"),
            unknownEnabled = prefs.getBoolean("gesture_unknown_enabled", false),
            unknownSequence = readVolumeSequence("gesture_unknown_sequence")
        )
        set(value) {
            prefs.edit().putBoolean("gesture_focus_enabled", value.focusEnabled)
                .putString("gesture_focus_exit", value.focusExit.name)
                .putString("gesture_focus_type", value.focusGesture.name)
                .putString("gesture_shake_sensitivity", value.sensitivity.name)
                .putString("gesture_focus_sequence", value.focusSequence.joinToString(",") { it.name })
                .putBoolean("gesture_unknown_enabled", value.unknownEnabled)
                .putString("gesture_unknown_sequence", value.unknownSequence.joinToString(",") { it.name })
                .apply()
        }

    private inline fun <reified T : Enum<T>> readShortcutChoice(key: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == prefs.getString(key, null) } ?: fallback

    private fun readVolumeSequence(key: String): List<VolumePress> =
        prefs.getString(key, "").orEmpty().split(',').mapNotNull { keyName ->
            VolumePress.entries.firstOrNull { it.name == keyName }
        }.takeIf { it.size in 2..MAX_VOLUME_SEQUENCE }.orEmpty()

    // Persist ownership across process death. An idle refresh must never clear user DND.
    var ownedFilter: Int?
        get() = prefs.getInt("owned_filter", -1).takeIf { it >= 0 }
        set(value) { prefs.edit().putInt("owned_filter", value ?: -1).commit() }

    var zenId: String?
        get() = prefs.getString("zen_id", null)
        set(value) { prefs.edit().putString("zen_id", value).apply() }

    fun active(): Session? = readableDatabase.query("active", arrayOf("data"), null, null,
        null, null, null).use { cursor ->
        if (cursor.moveToFirst()) runCatching { JSONObject(cursor.getString(0)).toSession() }.getOrNull()
        else null
    }

    fun transition(
        next: Session?, finished: Session? = null, time: Moment? = null, completed: Boolean = false,
        alarm: ModeAlarm? = null
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (finished != null && finished.kind != SessionKind.BREAK && time != null) {
                val record = finished.history(time, completed)
                val values = ContentValues().apply {
                    put("id", finished.id)
                    put("mode", record.modeId)
                    put("started", record.started)
                    put("ended", record.ended)
                    put("duration", record.duration)
                    put("completed", if (record.completed) 1 else 0)
                    put("spans", record.spans?.toSpanJson()?.toString())
                }
                db.insertWithOnConflict("sessions", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                if (finished.id != next?.id) removeOrphanedSmsReplies(db, next?.id)
            }
            if (next == null) db.delete("active", "slot = 1", null)
            else db.insertWithOnConflict("active", null, ContentValues().apply {
                put("slot", 1)
                put("data", next.toJson().toString())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            if (alarm != null) modeAlarms.add(db, alarm)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun sessions(from: Long = Long.MIN_VALUE): List<SessionRecord> =
        readableDatabase.rawQuery("SELECT mode, started, ended, duration, completed, spans FROM sessions WHERE ended >= ? ORDER BY ended",
            arrayOf(from.toString())).use { cursor ->
            cursor.collect {
                val spans = it.getString(5)?.let { json -> runCatching { JSONArray(json).toSpans() }.getOrNull() }
                SessionRecord(it.getString(0), it.getLong(1), it.getLong(2), it.getLong(3), it.getInt(4) != 0, spans)
            }
        }

    fun alarmActivityCounts(start: Long, end: Long): Pair<Int, Int> {
        val bounds = arrayOf(start.toString(), end.toString())
        val db = readableDatabase
        val calls = db.rawQuery("SELECT COUNT(*) FROM calls WHERE time BETWEEN ? AND ? AND action IN ('SILENCED','DECLINED')",
            bounds).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val media = db.rawQuery("SELECT COUNT(*) FROM chat_messages WHERE timestamp BETWEEN ? AND ? AND direction = 'IN'",
            bounds).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return calls to media
    }

    fun attempts(session: String, matchKey: String, since: Long): List<Attempt> =
        readableDatabase.rawQuery("SELECT time, reason FROM calls WHERE session = ? AND match_key = ? AND time >= ? AND reason <> 'SMS_EMERGENCY'",
            arrayOf(session, matchKey, since.toString())).use { cursor ->
            cursor.collect { Attempt(it.getLong(0), it.getString(1) == CallReason.REPEAT.name) }
        }

    fun recordCall(
        scopeId: String, scopeName: String, number: String, matchKey: String, name: String?, now: Long,
        decision: CallDecision, activeMode: String?, handledAt: Long
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow("calls", null, ContentValues().apply {
                put("session", scopeId)
                put("number", number)
                put("match_key", matchKey)
                put("name", name)
                put("time", now)
                put("mode", scopeName)
                put("active_mode", activeMode)
                put("action", decision.action.name)
                put("reason", decision.reason.name)
                put("repeated", if (decision.repeated) 1 else 0)
                if (decision.action != CallAction.ALLOWED) put("handled_at", handledAt)
            })
            if (decision.action != CallAction.ALLOWED) addCallTotal(db, decision.action, 1)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun promoteDecline(id: Long, handledAt: Long): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val changed = db.update("calls", ContentValues().apply {
                put("action", CallAction.DECLINED.name)
                put("handled_at", handledAt)
            },
                "id = ? AND action = ?", arrayOf(id.toString(), CallAction.SILENCED.name)) == 1
            if (changed) {
                addCallTotal(db, CallAction.SILENCED, -1)
                addCallTotal(db, CallAction.DECLINED, 1)
            }
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    private fun addCallTotal(db: SQLiteDatabase, action: CallAction, amount: Int) {
        db.execSQL("INSERT OR IGNORE INTO call_totals(action, total) VALUES (?, 0)", arrayOf(action.name))
        db.execSQL("UPDATE call_totals SET total = total + ? WHERE action = ?", arrayOf<Any>(amount, action.name))
    }

    fun callCounts(from: Long, until: Long): CallCounts =
        readableDatabase.rawQuery("""
            SELECT COUNT(CASE WHEN action = ? THEN 1 END), COUNT(CASE WHEN action = ? THEN 1 END)
            FROM calls WHERE time >= ? AND time < ?
        """.trimIndent(), arrayOf(CallAction.SILENCED.name, CallAction.DECLINED.name, from.toString(), until.toString())).use {
            if (it.moveToFirst()) CallCounts(it.getInt(0), it.getInt(1)) else CallCounts(0, 0)
        }

    fun reserveSmsReply(callId: Long, cooldown: ReplyCooldown, message: String, parts: Int, now: Long,
                        subscription: Int?): Boolean =
        writableDatabase.compileStatement("""
        INSERT OR IGNORE INTO sms_replies (session, match_key, call_id, status, message, parts_total, requested_at, subscription)
        SELECT c.session, c.match_key, c.id, 'QUEUED', ?, ?, ?, ? FROM calls c
        WHERE c.id = ? AND c.action IN ('SILENCED', 'DECLINED') AND NOT EXISTS (
            SELECT 1 FROM sms_replies r WHERE r.match_key = c.match_key AND r.cooldown_active = 1 AND (
                (r.status = 'QUEUED' AND r.requested_at BETWEEN ? AND ? AND
                    (NOT ? OR r.session = c.session))
                OR (? AND r.session = c.session AND (r.sent_at IS NOT NULL OR r.status = 'SENT'))
                OR (NOT ? AND r.sent_at > ? AND r.sent_at <= ?)
            )
        )
    """.trimIndent()).use { statement ->
        val once = if (cooldown == ReplyCooldown.SESSION) 1L else 0L
        statement.bindString(1, message)
        statement.bindLong(2, parts.toLong())
        statement.bindLong(3, now)
        if (subscription == null) statement.bindNull(4) else statement.bindLong(4, subscription.toLong())
        statement.bindLong(5, callId)
        statement.bindLong(6, now - 5 * MINUTE)
        statement.bindLong(7, now)
        statement.bindLong(8, once)
        statement.bindLong(9, once)
        statement.bindLong(10, once)
        statement.bindLong(11, now - (cooldown.duration ?: 0L))
        statement.bindLong(12, now)
        statement.executeInsert() != -1L
    }

    fun failSmsReply(callId: Long, reason: String) {
        writableDatabase.execSQL("UPDATE sms_replies SET status = 'FAILED', send_error = ? WHERE call_id = ? AND status = 'QUEUED'",
            arrayOf<Any>(reason, callId))
    }

    fun beginManualSms(key: String, parts: Int, now: Long): Long {
        val db = writableDatabase
        db.delete("manual_sms", "requested_at < ?", arrayOf((now - 7 * 24 * 60 * MINUTE).toString()))
        return db.insertOrThrow("manual_sms", null, ContentValues().apply {
            put("match_key", key)
            put("requested_at", now)
            put("status", SmsReplyStatus.QUEUED.name)
            put("parts_total", parts)
        })
    }

    fun finishManualSmsPart(id: Long, sent: Boolean) {
        val success = if (sent) 1 else 0
        writableDatabase.execSQL("""
            UPDATE manual_sms SET parts_finished = parts_finished + 1, parts_sent = parts_sent + ?,
                status = CASE WHEN parts_finished + 1 < parts_total THEN 'QUEUED'
                    WHEN parts_sent + ? = parts_total THEN 'SENT' ELSE 'FAILED' END
            WHERE id = ? AND status = 'QUEUED'
        """.trimIndent(), arrayOf<Any>(success, success, id))
    }

    fun failManualSms(id: Long) {
        writableDatabase.execSQL("UPDATE manual_sms SET status = 'FAILED' WHERE id = ? AND status = 'QUEUED'", arrayOf<Any>(id))
    }

    fun lastManualSms(key: String): ManualSmsResult? = readableDatabase.rawQuery(
        "SELECT id, status, parts_sent, parts_total FROM manual_sms WHERE match_key = ? ORDER BY id DESC LIMIT 1",
        arrayOf(key)
    ).use {
        if (it.moveToFirst()) ManualSmsResult(it.getLong(0), SmsReplyStatus.valueOf(it.getString(1)), it.getInt(2), it.getInt(3))
        else null
    }

    fun resetReplyCooldowns(sessionId: String? = null, modeId: String? = null) {
        val clauses = buildList {
            if (sessionId != null) add("session = ?")
            if (modeId != null) add("session IN (SELECT id FROM sessions WHERE mode = ?)")
        }
        writableDatabase.update("sms_replies", ContentValues().apply { put("cooldown_active", 0) },
            clauses.joinToString(" OR ").ifEmpty { null }, listOfNotNull(sessionId, modeId).toTypedArray())
    }

    fun callCount(id: Long): Int = readableDatabase.rawQuery("""
        SELECT COUNT(*) FROM calls subject JOIN calls related
        ON related.session = subject.session AND related.match_key = subject.match_key
        AND related.id <= subject.id WHERE subject.id = ?
    """.trimIndent(), arrayOf(id.toString())).use { cursor ->
        if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }

    fun reserveWhatsAppReply(number: String, now: Long): Boolean {
        val key = PhoneIdentity(appContext).key(number)
        if (key.isBlank()) return false
        val cooldown = WHATSAPP_COOLDOWN
        return writableDatabase.compileStatement("""
            INSERT OR REPLACE INTO whatsapp_reply_cooldowns(match_key, last_reply)
            SELECT ?, ? WHERE NOT EXISTS (
                SELECT 1 FROM whatsapp_reply_cooldowns WHERE match_key = ? AND last_reply > ?
            )
        """.trimIndent()).use { statement ->
            statement.bindString(1, key)
            statement.bindLong(2, now)
            statement.bindString(3, key)
            statement.bindLong(4, now - cooldown)
            statement.executeInsert() != -1L
        }
    }

    fun releaseWhatsAppReply(number: String, reservedAt: Long) {
        writableDatabase.delete("whatsapp_reply_cooldowns", "match_key = ? AND last_reply = ?",
            arrayOf(PhoneIdentity(appContext).key(number), reservedAt.toString()))
    }

    @Synchronized fun armWhatsApp(reply: PendingWhatsAppReply): Boolean {
        if (!autoReplyWhatsApp || pendingWhatsAppReply() != null) return false
        // Reserving at launch serializes the accessibility and inline paths.
        if (!reserveWhatsAppReply(reply.number, reply.createdAt)) return false
        dispatch = reply
        return true
    }

    @Synchronized fun pendingWhatsAppReply(): PendingWhatsAppReply? {
        val current = dispatch ?: return null
        if (System.currentTimeMillis() - current.createdAt !in 0 until WHATSAPP_DISPATCH_MS) {
            clearPendingWhatsAppReply(current)
            return null
        }
        return current
    }

    @Synchronized fun consumeWhatsApp(reply: PendingWhatsAppReply): Boolean {
        if (pendingWhatsAppReply() !== reply) return false
        dispatch = null
        return true
    }

    @Synchronized fun clearPendingWhatsAppReply(expected: PendingWhatsAppReply? = null) {
        val current = dispatch ?: return
        if (expected != null && expected !== current) return
        dispatch = null
        platformOr("Cannot release WhatsApp reservation", Unit) {
            releaseWhatsAppReply(current.number, current.createdAt)
        }
    }

    fun recordWhatsAppReply(number: String, name: String?, message: String, time: Long, callId: Long?, source: String) {
        val key = PhoneIdentity(appContext).key(number)
        if (key.isBlank()) return
        writableDatabase.insertWithOnConflict("whatsapp_replies", null, ContentValues().apply {
            if (callId != null) put("call_id", callId)
            put("match_key", key); put("number", number); put("name", name); put("message", message)
            put("time", time); put("source", source)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun recentWhatsAppReplies(limit: Int): List<WhatsAppReply> = readableDatabase.rawQuery(
        "SELECT id, number, name, message, time, source FROM whatsapp_replies WHERE call_id IS NULL ORDER BY time DESC LIMIT ?",
        arrayOf(limit.coerceIn(1, 100).toString())
    ).use { cursor -> cursor.collect { WhatsAppReply(it.getLong(0), it.getString(1),
        if (it.isNull(2)) null else it.getString(2), it.getString(3), it.getLong(4), it.getString(5)) } }

    fun inbox(limit: Int): List<CallEvent> =
        readInbox(null, limit)

    fun inboxForNumber(normalizedNumber: String): List<CallEvent> =
        readInbox(normalizedNumber, null)

    fun callEvent(id: Long): CallEvent? = readInbox(null, 1, id).firstOrNull()

    private fun readInbox(normalizedNumber: String?, limit: Int?, id: Long? = null): List<CallEvent> = readableDatabase.rawQuery(
        """
            SELECT c.id, c.number, c.name, c.time, c.mode, c.action, c.reason, c.repeated, c.seen,
                r.status, r.message, c.active_mode, r.delivered_at, w.time
            FROM calls c LEFT JOIN sms_replies r ON c.id = r.call_id
            LEFT JOIN whatsapp_replies w ON c.id = w.call_id
            ${when {
                id != null -> "WHERE c.id = ?"
                normalizedNumber != null -> "WHERE c.match_key = ?"
                else -> ""
            }}
            ORDER BY c.time DESC, c.id DESC ${if (limit == null) "" else "LIMIT ?"}
        """.trimIndent(),
        listOfNotNull(id?.toString() ?: normalizedNumber, limit?.toString()).toTypedArray()
    ).use { cursor ->
        cursor.collect {
            CallEvent(it.getLong(0), it.getString(1), if (it.isNull(2)) null else it.getString(2),
                it.getLong(3), it.getString(4), CallAction.valueOf(it.getString(5)),
                CallReason.valueOf(it.getString(6)), it.getInt(7) != 0, it.getInt(8) != 0,
                if (it.isNull(9)) null else SmsReplyStatus.valueOf(it.getString(9)), it.getString(10), it.getString(11),
                if (it.isNull(12)) null else it.getLong(12), if (it.isNull(13)) null else it.getLong(13))
        }
    }

    fun unread(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM calls WHERE seen = 0", null).use {
        it.moveToFirst()
        it.getInt(0)
    }
    fun handled(): Int = silenced() + declined()
    fun silenced(): Int = totalFor(CallAction.SILENCED)
    fun declined(): Int = totalFor(CallAction.DECLINED)

    private fun totalFor(action: CallAction): Int =
        readableDatabase.rawQuery("SELECT total FROM call_totals WHERE action = ?", arrayOf(action.name)).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun markRead(id: Long? = null) {
        writableDatabase.update("calls", ContentValues().apply { put("seen", 1) },
            id?.let { "id = ?" }, id?.let { arrayOf(it.toString()) })
    }

    fun updateCallerName(key: String, name: String) {
        writableDatabase.update("calls", ContentValues().apply { put("name", name) },
            "match_key = ?", arrayOf(key))
    }

    fun callRecordIds(): List<Long> = readableDatabase.rawQuery("SELECT id FROM calls", null).use { rows ->
        rows.collect { it.getLong(0) }
    }

    fun deleteCallRecords(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (batch in ids.distinct().chunked(200)) {
                val placeholders = batch.joinToString(",") { "?" }
                db.delete("calls", "id IN ($placeholders)", batch.map(Long::toString).toTypedArray())
            }
            removeOrphanedSmsReplies(db, active()?.id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearCalls(before: Long? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (before == null) resetReplyCooldowns()
            db.delete("calls", before?.let { "time < ?" }, before?.let { arrayOf(it.toString()) })
            removeOrphanedSmsReplies(db, active()?.id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun removeOrphanedSmsReplies(db: SQLiteDatabase, activeSessionId: String?) {
        // Visible automated replies belong to the SMS conversation after their call record is removed.
        db.execSQL("""
            DELETE FROM sms_replies WHERE session <> ?
            AND (chat_hidden = 1 OR message IS NULL)
            AND NOT EXISTS (SELECT 1 FROM calls WHERE calls.id = sms_replies.call_id)
        """.trimIndent(), arrayOf(activeSessionId.orEmpty()))
        db.execSQL("""
            DELETE FROM sms_delivery_parts WHERE source = 'REPLY'
            AND NOT EXISTS (SELECT 1 FROM sms_replies WHERE call_id = sms_delivery_parts.message_id)
        """.trimIndent())
    }

    private fun android.content.SharedPreferences.objects(key: String): List<JSONObject> {
        val array = runCatching { JSONArray(getString(key, "[]")) }.getOrElse { JSONArray() }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun android.content.SharedPreferences.putObjects(key: String, values: List<JSONObject>) {
        edit().putString(key, JSONArray(values).toString()).apply()
    }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }
}

private inline fun <T> Cursor.collect(value: (Cursor) -> T): List<T> = buildList {
    while (moveToNext()) add(value(this@collect))
}

private fun Mode.toJson(): JSONObject = JSONObject().put("id", id).put("name", name)
    .put("icon", icon.name).put("minutes", minutes).put("calls", calls.name).put("quiet", quiet)
    .put("starred", allowStarred).put("repeatOverride", repeatOverride)
    .put("trusted", allowTrusted).put("greeting", greeting).put("break", breakMinutes)
    .put("scheduled_activation", schedule?.toJson()).put("decline_seconds", declineSeconds)
    .put("sms_template", smsTemplate).put("wake_time", wakeTime?.toString())
    .put("alarm_enabled", alarm.enabled).put("alarm_tone", alarm.tone).put("alarm_tone_name", alarm.toneName)
    .put("alarm_ramp", alarm.gradual).put("alarm_vibrate", alarm.vibrate)

private fun JSONObject.toMode(): Mode = Mode(
    getString("id"), getString("name"), ModeIcon.valueOf(getString("icon")), getInt("minutes"),
    CallPolicy.valueOf(getString("calls")), getBoolean("quiet"), optBoolean("trusted", true),
    getString("greeting"), optInt("break"),
    optJSONObject("scheduled_activation")?.let { runCatching { it.toSchedule() }.getOrNull() },
    optInt("decline_seconds", DEFAULT_DECLINE_SECONDS).coerceIn(1, MAX_DECLINE_SECONDS),
    optString("sms_template").takeIf(String::isNotBlank),
    optString("wake_time").takeIf(String::isNotBlank)?.let { runCatching { LocalTime.parse(it) }.getOrNull() },
    ModeAlarmOptions(optBoolean("alarm_enabled", getString("id") == Mode.SLEEP),
        optString("alarm_tone").takeIf(String::isNotBlank), optString("alarm_tone_name").takeIf(String::isNotBlank),
        optBoolean("alarm_ramp", true), optBoolean("alarm_vibrate", true)),
    allowStarred = optBoolean("starred", false),
    repeatOverride = if (isNull("repeatOverride")) null else optBoolean("repeatOverride")
)

private fun ModeSchedule.toJson(): JSONObject = JSONObject().put("date", date?.toString())
    .put("days", JSONArray(days.sorted().map { it.name }))
    .put("start", start.toString()).put("end", end.toString())
    .put("priority", priority.name).put("enabled", enabled)

private fun JSONObject.toSchedule(): ModeSchedule {
    val dayNames = getJSONArray("days")
    return ModeSchedule(
        date = optString("date").takeIf(String::isNotBlank)?.let(LocalDate::parse),
        days = (0 until dayNames.length()).map { DayOfWeek.valueOf(dayNames.getString(it)) }.toSet(),
        start = LocalTime.parse(getString("start")),
        end = LocalTime.parse(getString("end")),
        priority = SchedulePriority.valueOf(getString("priority")),
        enabled = optBoolean("enabled", true)
    )
}

private fun Session.toJson(): JSONObject = JSONObject().put("id", id).put("mode", modeId)
    .put("name", modeName).put("kind", kind.name).put("start", startedAt).put("end", endsAt)
    .put("start_elapsed", startElapsed).put("end_elapsed", endElapsed).put("boot", boot)
    .put("paused_remaining", pausedRemaining).put("past_spans", pastSpans.toSpanJson())
    .put("schedule_key", scheduleKey).put("exact_end", exactEnd)

private fun JSONObject.toSession(): Session = Session(
    getString("id"), getString("mode"), getString("name"), SessionKind.valueOf(getString("kind")),
    getLong("start"), getLong("end"), getLong("start_elapsed"), getLong("end_elapsed"), getInt("boot"),
    if (isNull("paused_remaining")) null else getLong("paused_remaining"),
    optJSONArray("past_spans")?.toSpans().orEmpty(),
    optString("schedule_key").takeIf(String::isNotBlank), optBoolean("exact_end")
)

private fun List<ProtectionSpan>.toSpanJson(): JSONArray = JSONArray(map {
    JSONObject().put("start", it.started).put("end", it.ended).put("duration", it.duration)
})

private fun JSONArray.toSpans(): List<ProtectionSpan> = (0 until length()).map { index ->
    val span = getJSONObject(index)
    ProtectionSpan(span.getLong("start"), span.getLong("end"), span.getLong("duration"))
}
