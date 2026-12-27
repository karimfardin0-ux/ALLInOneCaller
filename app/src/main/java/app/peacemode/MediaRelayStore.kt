package app.peacemode

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

internal data class MediaSend(val id: Long, val clientId: String, val attempt: String, val endpoint: String)
internal data class RelayUpload(
    val id: String, val route: String, val link: String?, val expires: Long, val deleteToken: String? = null
)
internal data class PendingMediaRecall(val id: Long, val endpoint: String, val relayId: String, val deleteToken: String?)
internal data class IncomingMedia(
    val id: String, val sender: String, val caption: String, val timestamp: Long,
    val name: String, val mime: String, val size: Long, val checksum: String, val expires: Long
)

internal class MediaRelayStore(private val store: PeaceStore) {
    fun begin(id: Long, key: String, caption: String, subscription: Int?, endpoint: String?): MediaSend? {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val state = db.rawQuery("""
                SELECT relay_client_id, relay_endpoint FROM chat_messages
                WHERE id = ? AND match_key = ? AND direction = 'OUT' AND attachment_path IS NOT NULL
                    AND status IN ('DRAFT','FAILED','DELIVERY_FAILED')
            """.trimIndent(), arrayOf(id.toString(), key)).use { rows ->
                if (!rows.moveToFirst()) return null
                rows.getString(0) to rows.getString(1)
            }
            // A retry with a new provider or account could deliver a second copy.
            val destination = state.second ?: endpoint.orEmpty()
            val send = MediaSend(id, state.first ?: UUID.randomUUID().toString(), UUID.randomUUID().toString(), destination)
            db.update("chat_messages", ContentValues().apply {
                put("body", caption)
                put("status", SmsReplyStatus.SENDING.name)
                put("timestamp", System.currentTimeMillis())
                put("subscription", subscription)
                put("relay_client_id", send.clientId)
                if (destination.isNotEmpty()) put("relay_endpoint", destination)
                put("send_attempt", send.attempt)
                put("parts_total", 0)
                put("parts_sent", 0)
                put("parts_finished", 0)
                put("parts_delivered", 0)
                putNull("delivered_at")
                putNull("mms_error")
            }, "id = ?", arrayOf(id.toString()))
            db.delete("chat_sms_sent_parts", "message_id = ?", arrayOf(id.toString()))
            db.delete("sms_delivery_parts", "source = 'CHAT' AND message_id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
            return send
        } finally {
            db.endTransaction()
        }
    }

    private fun update(send: MediaSend, values: ContentValues): Boolean =
        store.writableDatabase.update("chat_messages", values, ACTIVE, args(send)) == 1

    fun active(send: MediaSend): Boolean = store.readableDatabase.rawQuery(
        "SELECT 1 FROM chat_messages WHERE $ACTIVE", args(send)
    ).use { it.moveToFirst() }

    fun fail(send: MediaSend, reason: String) {
        update(send, ContentValues().apply {
            put("status", SmsReplyStatus.FAILED.name)
            put("mms_error", reason)
        })
        store.writableDatabase.execSQL("""
            UPDATE chat_messages SET parts_finished = parts_total WHERE id = ? AND send_attempt = ?
                AND status = 'FAILED' AND relay_route = 'LINK'
        """.trimIndent(), arrayOf<Any>(send.id, send.attempt))
    }

    fun uploaded(send: MediaSend, result: RelayUpload): Boolean = update(send, ContentValues().apply {
        put("relay_id", result.id)
        put("relay_route", result.route)
        put("relay_expiry", result.expires)
        put("relay_url", result.link)
        put("relay_delete_token", result.deleteToken)
        if (result.route == "DIRECT") {
            put("status", SmsReplyStatus.SENT.name)
            putNull("send_attempt")
        }
    })

    fun savedLink(send: MediaSend, now: Long): RelayUpload? = store.readableDatabase.rawQuery("""
        SELECT relay_id, relay_url, relay_expiry, relay_delete_token FROM chat_messages WHERE $ACTIVE
        AND relay_route = 'LINK' AND relay_url IS NOT NULL AND relay_expiry > ?
    """.trimIndent(), args(send) + now.toString()).use { rows ->
        if (rows.moveToFirst()) RelayUpload(rows.getString(0), "LINK", rows.getString(1), rows.getLong(2), rows.getString(3))
        else null
    }

    fun enqueueRecall(key: String, id: Long, deviceId: Long?): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val item = db.rawQuery("""
                SELECT relay_endpoint, relay_id, relay_delete_token FROM chat_messages
                WHERE id = ? AND match_key = ? AND direction = 'OUT' AND relay_id IS NOT NULL
                    AND relay_endpoint IS NOT NULL AND status != 'DELETED_FOR_EVERYONE'
            """.trimIndent(), arrayOf(id.toString(), key)).use { rows ->
                if (!rows.moveToFirst()) return false
                PendingMediaRecall(id, rows.getString(0), rows.getString(1), rows.getString(2))
            }
            if (item.endpoint == PublicMediaHost.ORIGIN && item.deleteToken == null) return false
            db.insertOrThrow("media_recalls", null, ContentValues().apply {
                put("local_id", id)
                put("endpoint", item.endpoint)
                put("relay_id", item.relayId)
                put("delete_token", item.deleteToken)
            })
            check(store.chat.redactRelayMessage(db, id, deviceId, pending = true))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun pendingRecalls(): List<PendingMediaRecall> = store.readableDatabase.rawQuery(
        "SELECT local_id, endpoint, relay_id, delete_token FROM media_recalls ORDER BY local_id LIMIT 20", null
    ).use { rows ->
        buildList { while (rows.moveToNext()) add(PendingMediaRecall(rows.getLong(0), rows.getString(1),
            rows.getString(2), rows.getString(3))) }
    }

    fun finishRecall(id: Long, error: String?) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val args = arrayOf(id.toString())
            db.update("chat_messages", ContentValues().apply { put("mms_error", error) },
                "id = ? AND status = 'DELETED_FOR_EVERYONE'", args)
            if (error == null) db.delete("media_recalls", "local_id = ?", args)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun applyRecall(endpoint: String, relayId: String, expires: Long): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val rows = db.rawQuery("""
                SELECT id FROM chat_messages WHERE relay_endpoint = ? AND relay_id = ? AND direction = 'IN'
                    AND status != 'DELETED_FOR_EVERYONE'
            """.trimIndent(), arrayOf(endpoint, relayId)).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
            }
            db.insertWithOnConflict("relay_received", null, ContentValues().apply {
                put("endpoint", endpoint)
                put("relay_id", relayId)
                put("expires", expires)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            for (id in rows) store.chat.redactRelayMessage(db, id, null, pending = false)
            db.setTransactionSuccessful()
            return rows.isNotEmpty()
        } finally {
            db.endTransaction()
        }
    }

    fun stageLink(send: MediaSend, body: String, subscription: Int, parts: Int): Boolean =
        store.writableDatabase.update("chat_messages", ContentValues().apply {
            put("relay_sms_body", body)
            put("subscription", subscription)
            put("timestamp", System.currentTimeMillis())
            put("parts_total", parts)
        }, "$ACTIVE AND relay_route = 'LINK' AND parts_total = 0", args(send)) == 1

    fun pendingReceipts(endpoint: String, now: Long): List<String> = store.readableDatabase.rawQuery("""
        SELECT relay_id FROM chat_messages WHERE relay_endpoint = ? AND relay_route = 'DIRECT'
        AND relay_expiry > ? AND direction = 'OUT' AND status = 'SENT'
        ORDER BY COALESCE(relay_checked_at, 0), timestamp LIMIT 100
    """.trimIndent(), arrayOf(endpoint, now.toString())).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    fun saveReceipts(endpoint: String, checked: List<String>, delivered: Map<String, Long>): Boolean {
        if (checked.isEmpty()) return false
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            var changed = false
            val now = System.currentTimeMillis()
            for (id in checked) {
                val receipt = delivered[id]
                val count = db.update("chat_messages", ContentValues().apply {
                    put("relay_checked_at", now)
                    if (receipt != null) {
                        put("status", SmsReplyStatus.DELIVERED.name)
                        put("delivered_at", receipt)
                    }
                }, "relay_endpoint = ? AND relay_id = ? AND relay_route = 'DIRECT' AND direction = 'OUT' AND status = 'SENT'",
                    arrayOf(endpoint, id))
                changed = (count > 0 && receipt != null) || changed
            }
            db.setTransactionSuccessful()
            return changed
        } finally {
            db.endTransaction()
        }
    }

    fun alreadyReceived(endpoint: String, id: String): Boolean = store.readableDatabase.rawQuery(
        "SELECT 1 FROM relay_received WHERE endpoint = ? AND relay_id = ?", arrayOf(endpoint, id)
    ).use { it.moveToFirst() }

    // Keep a receipt even if the user clears a thread before the server sees the acknowledgment.
    fun receive(endpoint: String, message: IncomingMedia, file: Attachment): Boolean {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val inserted = db.insertWithOnConflict("relay_received", null, ContentValues().apply {
                put("endpoint", endpoint)
                put("relay_id", message.id)
                put("expires", message.expires)
            }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            val visible = inserted && db.rawQuery(
                "SELECT 1 FROM cleared_sms_threads WHERE match_key = ? AND cleared_at >= ?",
                arrayOf(message.sender, message.timestamp.toString())
            ).use { !it.moveToFirst() }
            if (visible) {
                db.insertOrThrow("chat_messages", null, ContentValues().apply {
                    put("match_key", message.sender)
                    put("address", message.sender)
                    put("body", message.caption)
                    put("direction", "IN")
                    put("status", SmsReplyStatus.DELIVERED.name)
                    put("timestamp", message.timestamp)
                    put("relay_endpoint", endpoint)
                    put("relay_id", message.id)
                    put("relay_route", "DIRECT")
                    put("relay_expiry", message.expires)
                    put("attachment_uri", AttachmentFiles.uri(file).toString())
                    put("attachment_path", AttachmentFiles.chatPath(file))
                    put("attachment_mime", file.mime)
                    put("attachment_name", file.name)
                    put("attachment_size", file.size)
                })
            }
            db.setTransactionSuccessful()
            return visible
        } finally {
            db.endTransaction()
        }
    }

    fun prune(now: Long) {
        store.writableDatabase.delete("relay_received", "expires <= ?", arrayOf(now.toString()))
    }

    fun recoverUploads(processStarted: Long) {
        // SMS already handed to Android must keep waiting for its carrier callback.
        store.writableDatabase.execSQL("""
            UPDATE chat_messages SET status = 'FAILED', mms_error = 'Upload interrupted. Tap Resend.'
            WHERE direction = 'OUT' AND status = 'SENDING' AND relay_client_id IS NOT NULL
            AND parts_total = 0 AND timestamp < ?
        """.trimIndent(), arrayOf(processStarted))
    }

    private fun args(send: MediaSend) = arrayOf(send.id.toString(), send.attempt)

    companion object {
        private const val ACTIVE = "id = ? AND send_attempt = ? AND relay_client_id IS NOT NULL AND status = 'SENDING'"

        fun create(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_client_id TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_id TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_endpoint TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_route TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_expiry INTEGER")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_checked_at INTEGER")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_sms_body TEXT")
            db.execSQL("ALTER TABLE my_notes ADD COLUMN attachment_path TEXT")
            db.execSQL("""
                CREATE TABLE relay_received (
                    endpoint TEXT NOT NULL, relay_id TEXT NOT NULL, expires INTEGER NOT NULL,
                    PRIMARY KEY(endpoint, relay_id)
                )
            """.trimIndent())
        }

        fun addRecalls(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_url TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN relay_delete_token TEXT")
            db.execSQL("""
                CREATE TABLE media_recalls (
                    local_id INTEGER PRIMARY KEY, endpoint TEXT NOT NULL, relay_id TEXT NOT NULL, delete_token TEXT
                )
            """.trimIndent())
        }
    }
}
