package app.peacemode

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal data class Attachment(
    val token: String, val name: String, val mime: String, val size: Long, val inChat: Boolean = false
)

internal inline fun <T> attachmentOr(description: String, fallback: T, action: () -> T): T =
    try {
        platformOr(description, fallback, action)
    } catch (error: IOException) {
        Log.w(PeacePlatform.TAG, description, error)
        fallback
    }

internal enum class AttachmentKind(val label: String, val mime: String) {
    GALLERY("Gallery", "image/*"), CAMERA("Camera", "image/jpeg"), GIF("GIFs", "image/gif"),
    STICKER("Stickers", "image/*"), FILE("Files", "*/*")
}

internal object AttachmentFiles {
    private const val AUTHORITY = "app.peacemode.attachments"
    private const val MAX_BYTES = 25L * 1024 * 1024
    private const val CHAT_MEDIA = "chat_media"
    private val tokenPattern = Regex("[0-9a-f-]{36}\\.[A-Za-z0-9]{1,10}")
    private val mmsToken = Regex("[0-9a-f-]{36}")

    private fun providerUri() = Uri.Builder().scheme("content").authority(AUTHORITY)

    fun uri(file: Attachment): Uri = providerUri().apply { if (file.inChat) appendPath("chat") }
        .appendPath(file.token).appendPath(file.name).build()

    fun mmsUri(token: String): Uri = providerUri().appendPath("mms").appendPath(token).build()

    fun ringtoneUri(): Uri = providerUri().appendPath("ringtone").appendPath(IncomingRingtones.PRIVATE_FILE).build()

    fun recordingUri(kind: String, file: String, title: String, extension: String): Uri {
        val name = title.replace(Regex("[\\p{Cntrl}/\\\\]"), "_").take(100).ifBlank { "Recording" }
        val display = if (name.endsWith(".$extension", ignoreCase = true)) name else "$name.$extension"
        return providerUri().appendPath(kind).appendPath(file).appendPath(display).build()
    }

    fun chatToken(path: String): String? = path.removePrefix("$CHAT_MEDIA/")
        .takeIf { path.startsWith("$CHAT_MEDIA/") && tokenPattern.matches(it) }

    fun chatPath(file: Attachment): String {
        require(file.inChat && tokenPattern.matches(file.token))
        return "$CHAT_MEDIA/${file.token}"
    }

    fun file(context: Context, attachment: Attachment): File = file(context, attachment.token, attachment.inChat)

    fun file(context: Context, token: String, inChat: Boolean = false): File {
        if (!tokenPattern.matches(token)) throw FileNotFoundException()
        val directory = if (inChat) File(context.filesDir, CHAT_MEDIA) else File(context.cacheDir, "chat-attachments")
        return File(directory, token)
    }

    fun mmsFile(context: Context, token: String): File {
        if (!mmsToken.matches(token)) throw FileNotFoundException()
        return File(File(context.filesDir, "mms_outbox"), "$token.pdu")
    }

    fun saveInChat(context: Context, source: Attachment): Attachment {
        if (source.inChat) return source
        return copyIntoChat(context, source)
    }

    fun copyIntoChat(context: Context, source: Attachment): Attachment {
        val original = file(context, source)
        val saved = source.copy(token = "${UUID.randomUUID()}.${original.extension}", inChat = true)
        val target = file(context, saved)
        try {
            if (original.length() != source.size || source.size <= 0) throw IOException("The attachment is unavailable.")
            target.parentFile?.mkdirs()
            original.copyTo(target)
            if (target.length() != source.size) throw IOException("The attachment could not be copied.")
            return saved
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    fun newFile(context: Context, mime: String, name: String): Attachment {
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?.takeIf { it.length in 1..10 && it.all { char -> char in 'a'..'z' || char in '0'..'9' } } ?: "bin"
        val token = "${UUID.randomUUID()}.$extension"
        val path = file(context, token)
        path.parentFile?.mkdirs()
        // Import and note-preview files can be discarded once they age out of the cache.
        val cutoff = System.currentTimeMillis() - 2 * 24 * 60 * MINUTE
        path.parentFile?.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        return Attachment(token, name.take(160).ifBlank { "Attachment" }, mime, 0)
    }

    fun import(context: Context, source: Uri): Attachment {
        val resolver = context.contentResolver
        val info = platformOr("Cannot read attachment metadata", null) {
            resolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null }
        }
        require((info?.second ?: 0L) <= MAX_BYTES) { "Choose a file of 25 MB or less." }
        val name = info?.first ?: "Attachment"
        val mime = resolver.getType(source)?.lowercase(Locale.ROOT)?.takeUnless { it == "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
            ?: "application/octet-stream"
        val attachment = newFile(context, mime, name)
        val target = file(context, attachment.token)
        try {
            val length = requireNotNull(resolver.openInputStream(source)) { "Android couldn’t open this file." }.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_BYTES) { "Choose a file of 25 MB or less." }
                        output.write(buffer, 0, read)
                    }
                    total
                }
            }
            require(length > 0) { "This file is empty." }
            return attachment.copy(size = length)
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    fun picker(kind: AttachmentKind) = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = kind.mime
        if (kind == AttachmentKind.STICKER) putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/webp", "image/png"))
    }

    fun photoPicker(): Intent = Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")

    fun camera(context: Context, attachment: Attachment): Intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
        val uri = uri(attachment)
        file(context, attachment.token).createNewFile()
        clipData = ClipData.newRawUri(attachment.name, uri)
        putExtra(MediaStore.EXTRA_OUTPUT, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    fun captured(context: Context, image: Attachment): Attachment {
        val file = file(context, image.token)
        val size = file.length()
        if (size !in 1..MAX_BYTES) {
            file.delete()
            throw IllegalArgumentException("The camera didn’t return a photo of 25 MB or less.")
        }
        return image.copy(size = size)
    }

}

class AttachmentProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String {
        if (uri.pathSegments.firstOrNull() == "mms") return "application/vnd.wap.mms-message"
        if (uri == AttachmentFiles.ringtoneUri()) return "audio/*"
        if (uri.pathSegments.firstOrNull() in listOf("recording", "greeting")) {
            val extension = resolve(uri).extension.lowercase(Locale.ROOT)
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "audio/*"
        }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(resolve(uri).extension)
            ?: "application/octet-stream"
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val file = resolve(uri)
        val columns = projection?.toList()?.toTypedArray() ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> uri.pathSegments.getOrNull(
                        if (uri.pathSegments.first() in setOf("chat", "recording", "greeting")) 2 else 1)
                        ?.takeUnless { uri.pathSegments.first() == "mms" } ?: file.name
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" && uri.pathSegments.firstOrNull() in setOf("mms", "chat", "ringtone", "recording", "greeting"))
            throw FileNotFoundException()
        return ParcelFileDescriptor.open(resolve(uri), when (mode) {
            "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            "w", "wt" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE
            "rw", "rwt" -> ParcelFileDescriptor.MODE_READ_WRITE or
                if (mode == "rwt") ParcelFileDescriptor.MODE_TRUNCATE else 0
            else -> throw FileNotFoundException()
        })
    }

    private fun resolve(uri: Uri): File {
        val context = requireNotNull(context)
        val parts = uri.pathSegments
        return when (val kind = parts.firstOrNull()) {
            null -> throw FileNotFoundException()
            "mms" -> {
                if (parts.size != 2) throw FileNotFoundException()
                AttachmentFiles.mmsFile(context, parts[1])
            }
            "chat" -> AttachmentFiles.file(context, parts.getOrNull(1) ?: throw FileNotFoundException(), inChat = true)
            "ringtone" -> {
                if (uri != AttachmentFiles.ringtoneUri()) throw FileNotFoundException()
                File(context.filesDir, IncomingRingtones.PRIVATE_FILE)
            }
            "recording", "greeting" -> {
                if (parts.size != 3) throw FileNotFoundException()
                RecordingCatalog.shareFile(context, kind, parts[1])
            }
            else -> AttachmentFiles.file(context, kind)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
