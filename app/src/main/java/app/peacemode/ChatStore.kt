package app.peacemode

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File

internal data class ChatMessage(
    val id: Long?, val key: String, val address: String, val body: String, val time: Long,
    val status: SmsReplyStatus, val deliveredAt: Long?, val subscription: Int? = null,
    val attachment: Attachment? = null, val mmsError: String? = null, val partsSent: Int = 0,
    val replyId: Long? = null, val sent: Boolean = true, val relayClientId: String? = null,
    val relaySmsBody: String? = null, val canRecall: Boolean = false,
    val recallPending: Boolean = false, val directRelay: Boolean = false
) {
    val mirroredSmsBody: String? get() = if (!sent) null else if (attachment == null) body else relaySmsBody
}

internal enum class SmsSendSource(val authority: String, val table: String, val idColumn: String) {
    REPLY("sms-sent", "sms_replies", "call_id"),
    CHAT("chat-sms-sent", "chat_messages", "id")
}

internal data class LocalNote(val id: Long, val text: String, val time: Long, val attachment: Attachment?)

internal class ChatStore(private val store: PeaceStore) {
    fun deleteMessages(key: String, messages: List<SmsMessage>) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            for (message in messages) {
                message.deviceId?.let { hideDeviceSms(db, it) }
                val id = message.localId
                val reply = message.replyId
                if (id == null && reply == null) continue
                val column = if (id != null) "id" else "reply_id"
                val args = arrayOf(key, (id ?: reply).toString())
                val row = query("$HISTORY WHERE match_key = ? AND $column = ?", args, db).firstOrNull() ?: continue
                if (message.deviceId == null) rememberMirror(db, row)
                if (id != null) {
                    row.attachment?.let { queueMediaRemoval(db, AttachmentFiles.chatPath(it)) }
                    db.delete("sms_delivery_parts", "source = 'CHAT' AND message_id = ?", arrayOf(id.toString()))
                    db.delete("chat_sms_sent_parts", "message_id = ?", arrayOf(id.toString()))
                    db.delete("chat_messages", "match_key = ? AND id = ?", args)
                } else {
                    db.execSQL("UPDATE sms_replies SET chat_hidden = 1 WHERE match_key = ? AND call_id = ?", args)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteThreads(keys: Set<String>, deviceIds: Set<Long>, cutoff: Long) {
        if (keys.isEmpty()) return
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            for (id in deviceIds) hideDeviceSms(db, id)
            for (key in keys) clearThread(db, key, cutoff)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun clearThread(db: SQLiteDatabase, key: String, cutoff: Long) {
        val args = arrayOf(key)
        db.execSQL("INSERT OR IGNORE INTO cleared_sms_threads (match_key, cleared_at) VALUES (?, ?)",
            arrayOf<Any>(key, cutoff))
        db.execSQL("UPDATE cleared_sms_threads SET cleared_at = MAX(cleared_at, ?) WHERE match_key = ?",
            arrayOf<Any>(cutoff, key))
        // A send already handed to Android can be mirrored to the provider after the clear.
        query("$HISTORY WHERE match_key = ? AND status IN ('QUEUED','SENDING') AND timestamp BETWEEN ? AND ?",
            arrayOf(key, (cutoff - SMS_MIRROR_WINDOW).toString(), cutoff.toString()), db)
            .forEach { rememberMirror(db, it) }
        db.rawQuery("SELECT attachment_path FROM chat_messages WHERE match_key = ? AND attachment_path IS NOT NULL", args)
            .use { rows -> while (rows.moveToNext()) queueMediaRemoval(db, rows.getString(0)) }
        db.execSQL("""
            DELETE FROM sms_delivery_parts
            WHERE source = 'CHAT' AND message_id IN (SELECT id FROM chat_messages WHERE match_key = ?)
        """.trimIndent(), args)
        db.execSQL("DELETE FROM chat_sms_sent_parts WHERE message_id IN (SELECT id FROM chat_messages WHERE match_key = ?)", args)
        db.delete("chat_messages", "match_key = ?", args)
        db.execSQL("UPDATE sms_replies SET chat_hidden = 1 WHERE match_key = ?", args)
    }

    private fun rememberMirror(db: SQLiteDatabase, row: ChatMessage) {
        val text = row.mirroredSmsBody ?: return
        if (text.isEmpty() || row.status in listOf(SmsReplyStatus.DRAFT, SmsReplyStatus.SCHEDULED) ||
            (row.status == SmsReplyStatus.FAILED && row.partsSent == 0)) return
        db.insertOrThrow("deleted_sms_mirrors", null, ContentValues().apply {
            put("match_key", row.key)
            put("body_hash", smsBodyHash(text))
            put("sent_at", row.time)
        })
    }

    private fun hideDeviceSms(db: SQLiteDatabase, id: Long) {
        db.execSQL("INSERT OR IGNORE INTO deleted_sms_ids (sms_id) VALUES (?)", arrayOf(id))
    }

    fun smsVisibility(key: String?, now: Long): SmsVisibility {
        val db = store.readableDatabase
        val ids = db.rawQuery("SELECT sms_id FROM deleted_sms_ids", null).use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getLong(0)) }
        }
        val cutoff = db.rawQuery("SELECT match_key, cleared_at FROM cleared_sms_threads" +
            if (key == null) "" else " WHERE match_key = ?", key?.let { arrayOf(it) }).use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getLong(1)) }
        }
        val since = (now - 90 * 24 * 60 * MINUTE - SMS_MIRROR_WINDOW).toString()
        val pending = db.rawQuery("SELECT id, match_key, body_hash, sent_at FROM deleted_sms_mirrors WHERE sent_at >= ?" +
            if (key == null) "" else " AND match_key = ?", if (key == null) arrayOf(since) else arrayOf(since, key)).use { rows ->
            buildList {
                while (rows.moveToNext()) add(DeletedSmsMirror(rows.getLong(0), rows.getString(1), rows.getString(2), rows.getLong(3)))
            }
        }
        return SmsVisibility(ids, cutoff, pending)
    }

    fun rememberDeviceMirrors(matches: Map<Long, Long>) {
        if (matches.isEmpty()) return
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            for ((mirror, id) in matches) {
                if (db.delete("deleted_sms_mirrors", "id = ?", arrayOf(mirror.toString())) != 0) hideDeviceSms(db, id)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun queueMediaRemoval(db: SQLiteDatabase, path: String) {
        if (AttachmentFiles.chatToken(path) != null) {
            db.execSQL("INSERT OR IGNORE INTO deleted_chat_media (attachment_path) VALUES (?)", arrayOf(path))
        }
    }

    // Called in the same transaction that records the remote recall or its local outbox entry.
    fun redactRelayMessage(db: SQLiteDatabase, id: Long, deviceId: Long?, pending: Boolean): Boolean {
        val args = arrayOf(id.toString())
        val row = query("$ROWS WHERE id = ?", args, db).firstOrNull() ?: return false
        if (row.status == SmsReplyStatus.DELETED_FOR_EVERYONE) return false
        if (deviceId != null) hideDeviceSms(db, deviceId) else rememberMirror(db, row)
        row.attachment?.let { queueMediaRemoval(db, AttachmentFiles.chatPath(it)) }
        db.delete("sms_delivery_parts", "source = 'CHAT' AND message_id = ?", args)
        db.delete("chat_sms_sent_parts", "message_id = ?", args)
        return db.update("chat_messages", ContentValues().apply {
            put("status", SmsReplyStatus.DELETED_FOR_EVERYONE.name)
            put("body", "")
            put("mms_error", if (pending) "Revoking attachment…" else null)
            putNull("send_attempt")
            putNull("relay_sms_body")
            putNull("relay_url")
            putNull("relay_delete_token")
            putNull("attachment_uri")
            putNull("attachment_path")
            putNull("attachment_mime")
            putNull("attachment_name")
            putNull("attachment_size")
        }, "id = ?", args) == 1
    }

    fun cleanDeletedMedia(context: Context): Boolean {
        val db = store.writableDatabase
        val paths = db.rawQuery("""
            SELECT attachment_path FROM deleted_chat_media
            EXCEPT SELECT attachment_path FROM chat_messages WHERE attachment_path IS NOT NULL
            EXCEPT SELECT attachment_path FROM my_notes WHERE attachment_path IS NOT NULL
        """.trimIndent(), null).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        var complete = true
        for (path in paths) {
            val token = AttachmentFiles.chatToken(path)
            val removed = token == null || attachmentOr("Could not remove deleted chat media", false) {
                val file = AttachmentFiles.file(context, token, inChat = true)
                if (file.isFile) file.delete() else !file.exists()
            }
            if (removed) {
                token?.let(MediaThumbnails::forget)
                db.delete("deleted_chat_media", "attachment_path = ?", arrayOf(path))
            }
            else complete = false
        }
        return complete
    }

    fun add(
        key: String, address: String, body: String, time: Long, subscription: Int?, scheduled: Boolean,
        parts: Int = 0, attempt: String? = null
    ): Long =
        store.writableDatabase.insertOrThrow("chat_messages", null, ContentValues().apply {
            put("match_key", key)
            put("address", address)
            put("body", body)
            put("direction", "OUT")
            put("timestamp", time)
            put("subscription", subscription)
            put("status", if (scheduled) "SCHEDULED" else "SENDING")
            put("parts_total", parts)
            put("send_attempt", attempt)
        })

    fun mediaDraft(key: String, db: SQLiteDatabase = store.readableDatabase): ChatMessage? =
        query("$ROWS WHERE match_key = ? AND status = 'DRAFT'", arrayOf(key), db).firstOrNull()

    fun attachments(): List<ChatMessage> = query(
        "$ROWS WHERE attachment_path IS NOT NULL AND status != 'DRAFT' ORDER BY timestamp DESC, id DESC LIMIT 60",
        emptyArray()
    )

    fun stageAttachment(key: String, address: String, body: String, file: Attachment): Attachment? {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val previous = mediaDraft(key, db)
            db.delete("chat_messages", "match_key = ? AND status = 'DRAFT'", arrayOf(key))
            db.insertOrThrow("chat_messages", null, ContentValues().apply {
                put("match_key", key)
                put("address", address)
                put("body", body)
                put("timestamp", System.currentTimeMillis())
                put("direction", "OUT")
                put("status", SmsReplyStatus.DRAFT.name)
                put("attachment_uri", AttachmentFiles.uri(file).toString())
                put("attachment_path", AttachmentFiles.chatPath(file))
                put("attachment_mime", file.mime)
                put("attachment_name", file.name)
                put("attachment_size", file.size)
            })
            db.setTransactionSuccessful()
            return previous?.attachment
        } finally {
            db.endTransaction()
        }
    }

    fun discardAttachment(id: Long, key: String): Boolean = store.writableDatabase.delete(
        "chat_messages", "id = ? AND match_key = ? AND status = 'DRAFT'", arrayOf(id.toString(), key)
    ) == 1

    fun saveAttachmentCaption(id: Long, caption: String) {
        store.writableDatabase.update("chat_messages", ContentValues().apply { put("body", caption) },
            "id = ? AND status = 'DRAFT'", arrayOf(id.toString()))
    }

    fun beginMms(id: Long, key: String, body: String, subscription: Int?, attempt: String): Boolean =
        store.writableDatabase.update("chat_messages", ContentValues().apply {
            put("body", body)
            put("status", SmsReplyStatus.SENDING.name)
            put("timestamp", System.currentTimeMillis())
            put("subscription", subscription)
            put("send_attempt", attempt)
            put("parts_total", 1)
            put("parts_sent", 0)
            put("parts_delivered", 0)
            putNull("mms_error")
        }, "id = ? AND match_key = ? AND attachment_path IS NOT NULL AND relay_client_id IS NULL AND status IN ('DRAFT','FAILED')",
            arrayOf(id.toString(), key)) == 1

    fun finishMms(id: Long, attempt: String, error: String?) {
        store.writableDatabase.update("chat_messages", ContentValues().apply {
            put("status", if (error == null) SmsReplyStatus.SENT.name else SmsReplyStatus.FAILED.name)
            put("mms_error", error)
            put("parts_sent", if (error == null) 1 else 0)
            putNull("send_attempt")
        }, "id = ? AND send_attempt = ? AND attachment_path IS NOT NULL AND status = 'SENDING'",
            arrayOf(id.toString(), attempt))
    }

    fun setParts(id: Long, total: Int, attempt: String, sim: Int?): Boolean = store.writableDatabase.update(
        "chat_messages", ContentValues().apply {
            put("parts_total", total)
            put("subscription", sim)
            put("send_attempt", attempt)
        }, "id = ? AND status = 'SENDING' AND attachment_path IS NULL AND send_attempt IS NULL", arrayOf(id.toString())
    ) == 1

    fun retrySms(id: Long, key: String, total: Int, subscription: Int?, attempt: String): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val changed = db.update("chat_messages", ContentValues().apply {
                put("status", SmsReplyStatus.SENDING.name)
                put("timestamp", System.currentTimeMillis())
                put("subscription", subscription)
                put("send_attempt", attempt)
                put("parts_total", total)
                put("parts_sent", 0)
                putNull("mms_error")
                put("parts_finished", 0)
                put("parts_delivered", 0)
                putNull("delivered_at")
            }, "id = ? AND match_key = ? AND attachment_path IS NULL AND status IN ('FAILED','DELIVERY_FAILED')",
                arrayOf(id.toString(), key)) == 1
            if (changed) {
                db.delete("chat_sms_sent_parts", "message_id = ?", arrayOf(id.toString()))
                db.delete("sms_delivery_parts", "source = 'CHAT' AND message_id = ?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    fun retryReply(id: Long, key: String, parts: Int, attempt: String, now: Long, subscription: Int?): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val changed = db.update("sms_replies", ContentValues().apply {
                put("status", SmsReplyStatus.QUEUED.name)
                put("attempt", attempt)
                put("subscription", subscription)
                putNull("send_error")
                put("requested_at", now)
                put("parts_total", parts)
                put("parts_finished", 0)
                put("parts_sent", 0)
                putNull("sent_at")
                putNull("delivered_at")
            }, "call_id = ? AND match_key = ? AND chat_hidden = 0 AND status IN ('FAILED','DELIVERY_FAILED')",
                arrayOf(id.toString(), key)) == 1
            if (changed) db.delete("reply_sent_parts", "call_id = ?", arrayOf(id.toString()))
            if (changed) db.delete("sms_delivery_parts", "source = 'REPLY' AND message_id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    fun fail(id: Long, reason: String = "SMS could not be submitted") {
        store.writableDatabase.execSQL("UPDATE chat_messages SET status = 'FAILED', mms_error = ? WHERE id = ? AND status = 'SENDING'",
            arrayOf<Any>(reason, id))
    }

    fun finishPart(source: SmsSendSource, id: Long, part: Int, attempt: String?, success: Boolean, now: Long,
                   error: String? = null, routeFailed: Boolean = false): Boolean {
        if (part < 0) return false
        if (source == SmsSendSource.CHAT) {
            return finishChatSmsPart(id, part, attempt, success, error, routeFailed)
        }
        val db = store.writableDatabase
        val sent = if (success) 1 else 0
        db.beginTransaction()
        try {
            val current = db.rawQuery("SELECT attempt FROM sms_replies WHERE call_id = ? AND status = 'QUEUED' AND parts_total > ?",
                arrayOf(id.toString(), part.toString())).use { it.moveToFirst() && it.getString(0) == attempt }
            if (!current || db.insertWithOnConflict("reply_sent_parts", null, ContentValues().apply {
                    put("call_id", id)
                    put("part", part)
                put("route_failed", if (!success && routeFailed) 1 else 0)
                }, SQLiteDatabase.CONFLICT_IGNORE) == -1L) return false
            db.execSQL("""
                UPDATE sms_replies SET send_error = COALESCE(send_error, ?), parts_finished = parts_finished + 1, parts_sent = parts_sent + ?,
                    status = CASE WHEN parts_finished + 1 < parts_total THEN 'QUEUED'
                        WHEN parts_sent + ? = parts_total THEN 'SENT' ELSE 'FAILED' END,
                    sent_at = CASE WHEN ? THEN ? ELSE sent_at END
                WHERE call_id = ? AND status = 'QUEUED' AND parts_total > 0 AND attempt IS ?
            """.trimIndent(), arrayOf<Any?>(error, sent, sent, sent, now, id, attempt))
            resolveDelivery(db, source, id)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun finishChatSmsPart(id: Long, part: Int, attempt: String?, success: Boolean, error: String?,
                                  routeFailed: Boolean): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            if (!isCurrentSmsPart(db, id, part, attempt)) return false
            val recorded = db.insertWithOnConflict("chat_sms_sent_parts", null, ContentValues().apply {
                put("message_id", id)
                put("part", part)
                put("route_failed", if (!success && routeFailed) 1 else 0)
            }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            if (recorded) {
                val sent = if (success) 1 else 0
                db.execSQL("""
                    UPDATE chat_messages SET parts_finished = MIN(parts_total, parts_finished + 1),
                        parts_sent = MIN(parts_total, parts_sent + ?),
                        status = CASE WHEN status = 'DELIVERED' THEN status
                            WHEN ? = 0 THEN 'FAILED'
                            WHEN status = 'SENDING' AND parts_sent + ? = parts_total THEN 'SENT'
                            ELSE status END,
                        mms_error = CASE WHEN ? = 0 AND status != 'DELIVERED'
                            THEN COALESCE(mms_error, ?) ELSE mms_error END
                    WHERE id = ?
                """.trimIndent(), arrayOf<Any?>(sent, sent, sent, sent, error, id))
                resolveChatDelivery(db, id)
            }
            db.setTransactionSuccessful()
            return recorded
        } finally {
            db.endTransaction()
        }
    }

    // Re-read the original text locally. A callback never carries the recipient or body.
    data class RouteFailure(val key: String, val address: String, val body: String, val scope: String?)

    private fun failedRoute(db: SQLiteDatabase, source: SmsSendSource, id: Long, attempt: String?): RouteFailure? {
        val chat = source == SmsSendSource.CHAT
        val fields = if (chat) "address, body, NULL, send_attempt" else "match_key, message, session, attempt"
        val available = if (chat) "attachment_path IS NULL AND direction = 'OUT'" else "chat_hidden = 0 AND message IS NOT NULL"
        val parts = if (chat) "chat_sms_sent_parts WHERE message_id" else "reply_sent_parts WHERE call_id"
        return db.rawQuery("""
            SELECT match_key, $fields FROM ${source.table}
            WHERE ${source.idColumn} = ? AND $available AND status = 'FAILED'
              AND parts_total > 0 AND parts_finished = parts_total AND parts_sent = 0
              AND parts_total = (SELECT COUNT(*) FROM $parts = ? AND route_failed = 1)
              AND NOT EXISTS (SELECT 1 FROM sms_delivery_parts WHERE source = ? AND message_id = ?)
        """.trimIndent(), arrayOf(id.toString(), id.toString(), source.name, id.toString())).use { row ->
            if (!row.moveToFirst() || row.getString(4) != attempt) null
            else RouteFailure(row.getString(0), row.getString(1), row.getString(2), row.getString(3))
        }
    }

    fun failedRoute(source: SmsSendSource, id: Long, attempt: String?) =
        failedRoute(store.readableDatabase, source, id, attempt)

    // Compare and claim in the same transaction. Deletion, delivery or a user resend
    // between the callback and the manager lookup cancels the automatic retry.
    fun claimFallback(source: SmsSendSource, id: Long, original: String?, request: RouteFailure,
                      next: String, sim: Int, parts: Int): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            if (failedRoute(db, source, id, original) != request) return false
            val chat = source == SmsSendSource.CHAT
            val changed = db.update(source.table, ContentValues().apply {
                put("subscription", sim)
                put(if (chat) "send_attempt" else "attempt", next)
                put("status", if (chat) "SENDING" else "QUEUED")
                putNull(if (chat) "mms_error" else "send_error")
                put("parts_finished", 0)
                put("parts_total", parts)
            }, "${source.idColumn} = ?", arrayOf(id.toString()))
            if (changed != 1) return false
            if (chat) db.delete("chat_sms_sent_parts", "message_id = ?", arrayOf(id.toString()))
            else db.delete("reply_sent_parts", "call_id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    // Only called for a newly accepted sent callback. Mirror one complete message
    // when we own the SMS provider. Android does this itself for non-default apps.
    fun sentMessage(source: SmsSendSource, id: Long): ChatMessage? {
        val column = if (source == SmsSendSource.CHAT) "id" else "reply_id"
        return query("$HISTORY WHERE $column = ? AND status IN ('SENT','DELIVERED','DELIVERY_FAILED')",
            arrayOf(id.toString())).singleOrNull()
    }

    private fun isCurrentSmsPart(db: SQLiteDatabase, id: Long, part: Int, attempt: String?): Boolean =
        part >= 0 && db.rawQuery("""
            SELECT send_attempt FROM chat_messages WHERE id = ? AND (attachment_path IS NULL OR relay_route = 'LINK')
                AND parts_total > ? AND status IN ('SENDING','SENT','DELIVERED','DELIVERY_FAILED','FAILED')
        """.trimIndent(), arrayOf(id.toString(), part.toString())).use { it.moveToFirst() && it.getString(0) == attempt }

    fun recordDelivery(source: SmsSendSource, id: Long, part: Int, attempt: String?, delivered: Boolean, now: Long) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val isCurrent = if (source == SmsSendSource.CHAT) isCurrentSmsPart(db, id, part, attempt)
            else db.rawQuery("SELECT attempt FROM sms_replies WHERE call_id = ?", arrayOf(id.toString()))
                .use { it.moveToFirst() && it.getString(0) == attempt }
            if (!isCurrent) return
            db.execSQL("""
                INSERT OR IGNORE INTO sms_delivery_parts (source, message_id, part, delivered, reported_at)
                SELECT ?, ?, ?, ?, ? FROM ${source.table}
                WHERE ${source.idColumn} = ? AND ? >= 0 AND ? < parts_total
            """.trimIndent(), arrayOf<Any>(source.name, id, part, if (delivered) 1 else 0, now, id, part, part))
            if (source == SmsSendSource.CHAT) resolveChatDelivery(db, id) else resolveDelivery(db, source, id)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun resolveChatDelivery(db: SQLiteDatabase, id: Long) {
        val reports = "sms_delivery_parts WHERE source = 'CHAT' AND message_id = ?"
        val delivered = "(SELECT COUNT(*) FROM $reports AND delivered = 1)"
        db.execSQL("""
            UPDATE chat_messages SET parts_delivered = $delivered,
                status = CASE WHEN parts_total = $delivered THEN 'DELIVERED'
                    WHEN status = 'SENT' AND EXISTS (SELECT 1 FROM $reports AND delivered = 0) THEN 'DELIVERY_FAILED'
                    ELSE status END,
                delivered_at = CASE WHEN parts_total = $delivered
                    THEN (SELECT MAX(reported_at) FROM $reports AND delivered = 1) ELSE delivered_at END
            WHERE id = ? AND parts_total > 0
        """.trimIndent(), arrayOf(id, id, id, id, id, id))
    }

    private fun resolveDelivery(db: SQLiteDatabase, source: SmsSendSource, id: Long) {
        val reports = "sms_delivery_parts WHERE source = ? AND message_id = ?"
        db.execSQL("""
            UPDATE ${source.table} SET
                status = CASE WHEN EXISTS (SELECT 1 FROM $reports AND delivered = 0) THEN 'DELIVERY_FAILED'
                    WHEN parts_total = (SELECT COUNT(*) FROM $reports AND delivered = 1) THEN 'DELIVERED' ELSE status END,
                delivered_at = CASE WHEN parts_total = (SELECT COUNT(*) FROM $reports AND delivered = 1)
                    THEN (SELECT MAX(reported_at) FROM $reports AND delivered = 1) ELSE NULL END
            WHERE ${source.idColumn} = ? AND status = 'SENT'
        """.trimIndent(), arrayOf<Any>(source.name, id, source.name, id, source.name, id, source.name, id, id))
    }

    fun history(key: String): List<ChatMessage> = query(
        "$HISTORY WHERE match_key = ? ORDER BY status IN ('DRAFT','SCHEDULED') DESC, timestamp DESC, id DESC LIMIT 120",
        arrayOf(key)
    )

    fun conversations(): List<ChatMessage> = query(
        """
        SELECT id, match_key, address, body, MAX(timestamp), status, delivered_at, subscription,
            attachment_path, attachment_mime, attachment_name, attachment_size, mms_error, parts_sent, reply_id,
            direction, relay_client_id, relay_sms_body, can_recall, recall_pending, relay_route
        FROM ($HISTORY)
        GROUP BY match_key ORDER BY MAX(timestamp) DESC, match_key
        """.trimIndent(), emptyArray()
    )

    fun nextSchedule(): Long? = store.readableDatabase.rawQuery(
        "SELECT MIN(timestamp) FROM chat_messages WHERE status = 'SCHEDULED'", null
    ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    fun updateSchedule(id: Long, body: String, time: Long, subscription: Int): Boolean =
        store.writableDatabase.update("chat_messages", ContentValues().apply {
            put("body", body)
            put("timestamp", time)
            put("subscription", subscription)
        }, "id = ? AND status = 'SCHEDULED'", arrayOf(id.toString())) == 1

    fun cancelSchedule(id: Long): Boolean = store.writableDatabase.delete(
        "chat_messages", "id = ? AND status = 'SCHEDULED'", arrayOf(id.toString())
    ) == 1

    fun claimDue(now: Long): List<ChatMessage> {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val due = query("$ROWS WHERE status = 'SCHEDULED' AND timestamp <= ? ORDER BY timestamp, id LIMIT 20",
                arrayOf(now.toString()), db)
            for (message in due) db.execSQL(
                "UPDATE chat_messages SET status = 'SENDING', timestamp = ? WHERE id = ?",
                arrayOf(now, requireNotNull(message.id)))
            db.setTransactionSuccessful()
            return due
        } finally {
            db.endTransaction()
        }
    }

    fun audioMessages(): List<ChatMessage> = query(
        "$ROWS WHERE attachment_mime LIKE 'audio/%' AND attachment_path IS NOT NULL ORDER BY timestamp DESC",
        emptyArray()
    )

    fun notes(audioOnly: Boolean = false): List<LocalNote> = store.readableDatabase.rawQuery(
        "SELECT id, body, timestamp, file_token, file_name, mime, file_size, attachment_path FROM my_notes " +
            if (audioOnly) "WHERE mime LIKE 'audio/%' ORDER BY id DESC" else "ORDER BY id DESC LIMIT 100", null
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val file = if (rows.isNull(3)) null else Attachment(rows.getString(3), rows.getString(4),
                    rows.getString(5), rows.getLong(6), inChat = !rows.isNull(7))
                add(LocalNote(rows.getLong(0), rows.getString(1), rows.getLong(2), file))
            }
        }
    }

    fun addNote(context: Context, text: String, attachment: Attachment? = null) {
        val copy = attachment?.let { AttachmentFiles.copyIntoChat(context, it) }
        try {
            store.writableDatabase.insertOrThrow("my_notes", null, ContentValues().apply {
                put("body", text)
                put("timestamp", System.currentTimeMillis())
                copy?.let {
                    put("file_token", it.token)
                    put("file_name", it.name)
                    put("mime", it.mime)
                    put("file_size", it.size)
                    put("attachment_path", AttachmentFiles.chatPath(it))
                }
            })
        } catch (failure: Exception) {
            copy?.let { AttachmentFiles.file(context, it).delete() }
            throw failure
        }
    }

    fun deleteNotes(ids: Collection<Long>) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) {
                val args = arrayOf(id.toString())
                db.rawQuery("SELECT attachment_path FROM my_notes WHERE id = ? AND attachment_path IS NOT NULL", args)
                    .use { if (it.moveToFirst()) queueMediaRemoval(db, it.getString(0)) }
                db.delete("note_file_parts", "note_id = ?", args)
                db.delete("my_notes", "id = ?", args)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun exportNoteFile(note: LocalNote, to: File) {
        val attachment = requireNotNull(note.attachment)
        store.readableDatabase.rawQuery(
            "SELECT contents FROM note_file_parts WHERE note_id = ? ORDER BY part", arrayOf(note.id.toString())
        ).use { rows ->
            to.outputStream().use { output ->
                while (rows.moveToNext()) output.write(rows.getBlob(0))
            }
        }
        check(to.length() == attachment.size)
    }

    private fun query(sql: String, args: Array<String>, db: SQLiteDatabase = store.readableDatabase): List<ChatMessage> =
        db.rawQuery(sql, args).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.message()) }
        }

    private fun Cursor.message() = ChatMessage(
        if (isNull(0)) null else getLong(0), getString(1), getString(2), getString(3), getLong(4),
        SmsReplyStatus.valueOf(getString(5)), if (isNull(6)) null else getLong(6),
        if (isNull(7)) null else getInt(7),
        getString(8)?.let(AttachmentFiles::chatToken)?.let { token ->
            Attachment(token, getString(10), getString(9), getLong(11), inChat = true)
        }, getString(12), getInt(13), if (isNull(14)) null else getLong(14),
        getString(15) != "IN", getString(16), getString(17), getInt(18) != 0, getInt(19) != 0,
        getString(20) == "DIRECT"
    )

    companion object {
        private const val ROWS = """
            SELECT id, match_key, address, body, timestamp, status, delivered_at, subscription,
                attachment_path, attachment_mime, attachment_name, attachment_size, mms_error, parts_sent, NULL AS reply_id,
                direction, relay_client_id, relay_sms_body,
                CASE WHEN direction = 'OUT' AND relay_id IS NOT NULL AND relay_endpoint IS NOT NULL
                    AND status != 'DELETED_FOR_EVERYONE'
                    AND (relay_endpoint != '${PublicMediaHost.ORIGIN}' OR relay_delete_token IS NOT NULL)
                    THEN 1 ELSE 0 END AS can_recall,
                EXISTS (SELECT 1 FROM media_recalls WHERE local_id = chat_messages.id) AS recall_pending, relay_route
            FROM chat_messages
        """
        private const val HISTORY = """
            SELECT * FROM (
                $ROWS
                UNION ALL
                SELECT NULL, r.match_key, COALESCE(c.number, r.match_key), r.message, r.requested_at,
                    r.status, r.delivered_at, r.subscription, NULL, NULL, NULL, NULL, r.send_error, r.parts_sent, r.call_id, 'OUT', NULL, NULL,
                    0, 0, NULL
                FROM sms_replies r LEFT JOIN calls c ON c.id = r.call_id WHERE r.message IS NOT NULL AND r.chat_hidden = 0
            )
        """

        fun addMessageDeletion(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE sms_replies ADD COLUMN chat_hidden INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sms_replies ADD COLUMN attempt TEXT")
            db.execSQL("CREATE TABLE deleted_sms_ids (sms_id INTEGER PRIMARY KEY)")
            db.execSQL("CREATE TABLE cleared_sms_threads (match_key TEXT PRIMARY KEY, cleared_at INTEGER NOT NULL)")
            db.execSQL("""
                CREATE TABLE deleted_sms_mirrors (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, match_key TEXT NOT NULL,
                    body_hash TEXT NOT NULL, sent_at INTEGER NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX deleted_mirrors_thread ON deleted_sms_mirrors(match_key, sent_at)")
            db.execSQL("CREATE TABLE deleted_chat_media (attachment_path TEXT PRIMARY KEY)")
        }

        fun addAttachments(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachment_uri TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachment_path TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachment_mime TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachment_name TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachment_size INTEGER")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN send_attempt TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN mms_error TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN parts_delivered INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE chat_messages SET status = 'SENDING' WHERE status = 'QUEUED'")
            db.execSQL("""
                UPDATE chat_messages SET parts_delivered = (
                    SELECT COUNT(*) FROM sms_delivery_parts
                    WHERE source = 'CHAT' AND message_id = chat_messages.id AND delivered = 1
                )
            """.trimIndent())
            db.execSQL("""
                CREATE TABLE chat_sms_sent_parts (
                    message_id INTEGER NOT NULL, part INTEGER NOT NULL, PRIMARY KEY(message_id, part)
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX CHAT_ATTACHMENT_DRAFT ON chat_messages(match_key) WHERE status = 'DRAFT'")
        }

        fun create(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE sms_replies ADD COLUMN delivered_at INTEGER")
            db.execSQL("""
                CREATE TABLE chat_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, match_key TEXT NOT NULL, address TEXT NOT NULL,
                    body TEXT NOT NULL, direction TEXT NOT NULL CHECK(direction IN ('IN', 'OUT')),
                    timestamp INTEGER NOT NULL, status TEXT NOT NULL, subscription INTEGER,
                    parts_total INTEGER NOT NULL DEFAULT 0, parts_sent INTEGER NOT NULL DEFAULT 0,
                    parts_finished INTEGER NOT NULL DEFAULT 0, delivered_at INTEGER
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX CHAT_THREAD ON chat_messages(match_key, timestamp)")
            db.execSQL("CREATE INDEX CHAT_SCHEDULE ON chat_messages(status, timestamp)")
            db.execSQL("""
                CREATE TABLE sms_delivery_parts (
                    source TEXT NOT NULL, message_id INTEGER NOT NULL, part INTEGER NOT NULL,
                    delivered INTEGER NOT NULL, reported_at INTEGER NOT NULL,
                    PRIMARY KEY(source, message_id, part)
                )
            """.trimIndent())
            db.execSQL("""
                CREATE TABLE my_notes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL, timestamp INTEGER NOT NULL,
                    file_token TEXT, file_name TEXT, mime TEXT, file_size INTEGER
                )
            """.trimIndent())
            db.execSQL("""
                CREATE TABLE note_file_parts (
                    note_id INTEGER NOT NULL, part INTEGER NOT NULL, contents BLOB NOT NULL,
                    PRIMARY KEY(note_id, part)
                )
            """.trimIndent())
        }
    }
}
