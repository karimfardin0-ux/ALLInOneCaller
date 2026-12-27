package app.peacemode

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal data class SavedRecording(
    val key: String, val title: String, val detail: String, val created: Long, val duration: Long?,
    val file: File?, val message: ChatMessage? = null, val note: LocalNote? = null
) {
    val attachment get() = message?.attachment ?: note?.attachment
    val mime get() = attachment?.mime ?: recordedAudioMime(file)
}

internal data class AudioSource(val file: File, val uri: Uri)

internal fun audioDuration(file: File): Long? = attachmentOr("Cannot read recording duration", null) {
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(file.absolutePath)
        if (reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != "yes") null
        else reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
    } finally { reader.release() }
}

private fun recordedAudioMime(file: File?): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(file?.extension?.lowercase(Locale.ROOT))
        ?.takeIf { it.startsWith("audio/") } ?: "audio/*"

internal class RecordingCatalog(private val context: Context, private val store: PeaceStore) {
    private data class Metadata(val title: String?, val duration: Long?, val modified: Long)

    fun list(): List<SavedRecording> {
        val metadata = store.readableDatabase.rawQuery("SELECT id, title, duration, modified FROM recording_details", null)
            .use { rows -> buildMap {
                while (rows.moveToNext()) put(rows.getString(0), Metadata(rows.getString(1),
                    if (rows.isNull(2)) null else rows.getLong(2), rows.getLong(3)))
            } }
        val modes = store.modes().associateBy { it.id }
        val identity = PhoneIdentity(context)
        val names = mutableMapOf<String, String>()
        fun entry(key: String, title: String, detail: String, date: Long, file: File?,
            message: ChatMessage? = null, note: LocalNote? = null): SavedRecording {
            val stored = metadata[key]
            val modified = file?.lastModified() ?: 0
            val duration = if (stored?.modified == modified) stored.duration else if (file != null) audioDuration(file)
                else note?.let { legacyDuration(it) }
            if (stored?.modified != modified) saveDetails(key, stored?.title, duration, modified)
            return SavedRecording(key, stored?.title ?: title, detail, date, duration, file, message, note)
        }
        return buildList {
            directory(context).listFiles()?.filter { it.isFile && validRecording(it.name) }?.forEach { file ->
                val call = isCallRecording(file.name)
                add(entry("recording:${file.name}", if (call) file.nameWithoutExtension else "Voice note",
                    if (call) CALL_RECORDINGS else "On this device", file.lastModified(), file))
            }
            context.filesDir.listFiles()?.filter { it.isFile && greeting.matches(it.name) }?.forEach { file ->
                val modeId = file.name.removePrefix("greeting-").removeSuffix(".audio")
                add(entry("greeting:${file.name}", "${modes[modeId]?.name ?: "Mode"} greeting", "Saved greeting",
                    file.lastModified(), file))
            }
            store.chat.audioMessages().forEach { message ->
                val attachment = message.attachment ?: return@forEach
                val file = AttachmentFiles.file(context, attachment).takeIf(File::isFile) ?: return@forEach
                val contact = names.getOrPut(message.address) { identity.name(message.address) ?: message.address }
                add(entry("chat:${message.id}", attachment.name, "Chat · $contact", message.time, file, message = message))
            }
            store.chat.notes(audioOnly = true).forEach { note ->
                val attachment = note.attachment ?: return@forEach
                val file = if (attachment.inChat) AttachmentFiles.file(context, attachment).takeIf(File::isFile) else null
                if (attachment.inChat && file == null) return@forEach
                add(entry("note:${note.id}", note.text.trim().take(80).ifBlank { attachment.name }, "My Notes",
                    note.time, file, note = note))
            }
        }.sortedByDescending { it.created }
    }

    fun rename(recording: SavedRecording, name: String) {
        require(name.isNotBlank())
        if (recording.file?.isFile == false) throw FileNotFoundException("Recording was removed.")
        saveDetails(recording.key, name.trim().take(100), recording.duration, recording.file?.lastModified() ?: 0)
    }

    fun deleteSelected(recordings: List<SavedRecording>): Set<String> {
        val failed = linkedSetOf<String>()
        for (clip in recordings.distinctBy { it.key }) {
            val deleted = attachmentOr("Cannot remove selected recording", false) {
                // A greeting can have been replaced under the same filename.
                if (clip.key.startsWith("greeting:") && clip.file?.lastModified() != clip.created)
                    return@attachmentOr false
                delete(clip)
                true
            }
            if (!deleted) failed.add(clip.key)
        }
        return failed
    }

    fun delete(recording: SavedRecording) {
        when {
            recording.message != null -> store.chat.deleteMessages(recording.message.key, listOf(recording.message.toBubble()))
            recording.note != null -> store.chat.deleteNotes(setOf(recording.note.id))
            recording.file != null && recording.file.exists() -> {
                if (!recording.file.delete()) throw IOException("Couldn’t delete the recording.")
            }
        }
        if (recording.attachment != null) {
            store.chat.cleanDeletedMedia(context)
            CallerSms.changed()
        }
        store.writableDatabase.delete("recording_details", "id = ?", arrayOf(recording.key))
    }

    fun source(recording: SavedRecording): AudioSource {
        val file = recording.file
        if (file != null) {
            if (!file.isFile) throw FileNotFoundException("This recording is unavailable.")
            val uri = recording.attachment?.let(AttachmentFiles::uri) ?: AttachmentFiles.recordingUri(
                recording.key.substringBefore(':'), file.name, recording.title, file.extension)
            return AudioSource(file, uri)
        }
        val note = requireNotNull(recording.note)
        val attachment = requireNotNull(note.attachment)
        val temporary = AttachmentFiles.newFile(context, attachment.mime, attachment.name)
        val exported = AttachmentFiles.file(context, temporary)
        try {
            store.chat.exportNoteFile(note, exported)
            val duration = audioDuration(exported)
            saveDetails(recording.key, recording.title, duration, 0)
            return AudioSource(exported, AttachmentFiles.uri(temporary))
        } catch (error: Exception) {
            exported.delete()
            throw error
        }
    }

    fun import(uri: Uri) {
        val audio = AttachmentFiles.import(context, uri)
        val source = AttachmentFiles.file(context, audio)
        try { save(source, audio.name, System.currentTimeMillis()) }
        finally { source.delete() }
    }

    private fun legacyDuration(note: LocalNote): Long? = attachmentOr("Cannot read older note duration", null) {
        val file = File.createTempFile("note-recording-", ".audio", context.cacheDir)
        try {
            store.chat.exportNoteFile(note, file)
            audioDuration(file)
        } finally {
            file.delete()
        }
    }

    fun save(source: File, title: String, created: Long, call: Boolean = false): File {
        val duration = audioDuration(source) ?: throw IOException("The audio is empty or Android couldn’t play it.")
        val extension = source.extension.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) } ?: "audio"
        val name = if (call) "${title}.$extension".also { require(isCallRecording(it)) }
            else "${UUID.randomUUID()}.$extension"
        val file = File(directory(context), name)
        if (file.exists()) throw IOException("A recording already exists with this name.")
        if (!source.renameTo(file)) throw IOException("Couldn’t save the recording.")
        file.setLastModified(created)
        platformOr("Cannot save the recording title", Unit) {
            saveDetails("recording:${file.name}", title.take(100), duration, file.lastModified())
        }
        return file
    }

    private fun saveDetails(key: String, title: String?, duration: Long?, modified: Long) {
        val result = store.writableDatabase.insertWithOnConflict("recording_details", null, ContentValues().apply {
            put("id", key); put("title", title); put("duration", duration); put("modified", modified)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        if (result == -1L) throw IOException("Recording details could not be saved.")
    }

    companion object {
        const val CALL_RECORDINGS = "Call Recordings"
        private val callName = Regex("""Call_[\p{L}\p{N}_+-]{1,40}_[0-9]{8}_[0-9]{6}_[0-9]{3}\.m4a""")
        fun isCallRecording(name: String) = callName.matches(name)
        private fun validRecording(name: String) = token.matches(name) || isCallRecording(name)

        fun callRecordingTitle(label: String, timestamp: Long): String {
            val safe = label.trim().replace(Regex("""[^\p{L}\p{N}+-]+"""), "_").take(40)
                .trim('_').trimEnd { it.isHighSurrogate() }.ifBlank { "Unknown" }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(java.util.Date(timestamp))
            return "Call_${safe}_$stamp"
        }

        private val token = Regex("[0-9a-f-]{36}\\.[a-zA-Z0-9]{1,10}")
        private val greeting = Regex("greeting-[\\p{L}\\p{N}-]+\\.audio")
        fun directory(context: Context) = File(context.filesDir, "recordings").apply { mkdirs() }

        fun shareFile(context: Context, kind: String, name: String): File = when {
            kind == "recording" && validRecording(name) -> File(directory(context), name)
            kind == "greeting" && greeting.matches(name) -> File(context.filesDir, name)
            else -> throw FileNotFoundException()
        }

        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE recording_details (id TEXT PRIMARY KEY, title TEXT, duration INTEGER, modified INTEGER NOT NULL)")
        }
    }
}
