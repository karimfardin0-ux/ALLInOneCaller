package app.peacemode

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal const val RELAY_MAX_BYTES = 25L * 1024 * 1024
internal val relayNumber = Regex("\\+[1-9][0-9]{6,14}")
private val mediaId = Regex("[0-9a-f-]{36}")
private val sessionToken = Regex("[A-Za-z0-9_-]{32,80}")
private val linkPath = Regex("/m/[A-Za-z0-9_-]{32,80}")
private val mimePattern = Regex("[a-z0-9.+_-]{1,60}/[a-z0-9.+_-]{1,60}")

internal data class RelaySession(val origin: String, val number: String, val token: String, val node: Boolean = false) {
    val endpoint: String get() = "$origin|$number" + if (node) "|node" else ""
}

internal class RelayProblem(val text: String, val unauthorized: Boolean = false, val httpStatus: Int? = null) : IOException(text)

internal fun mediaRelayOrigin(value: String): String? = try {
    val uri = URI(value.trim())
    val path = uri.rawPath.orEmpty().trimEnd('/')
    if (uri.scheme?.lowercase(Locale.ROOT) != "https" || uri.host.isNullOrBlank() ||
        uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        !path.matches(Regex("[/A-Za-z0-9._~-]*")) || path.split('/').any { it == "." || it == ".." } ||
        uri.port !in -1..65535 || uri.port == 0) null
    else URI("https", null, uri.host.lowercase(Locale.ROOT), if (uri.port == 443) -1 else uri.port,
        path.ifBlank { null }, null, null).toASCIIString()
} catch (_: java.net.URISyntaxException) {
    null
}

internal class MediaRelayApi(private val origin: String, private val token: String? = null) {
    fun requestCode(number: String) {
        post("/v1/verify/start", JSONObject().put("phone", number))
    }

    fun verifyCode(number: String, code: String): RelaySession {
        val value = post("/v1/verify/check", JSONObject().put("phone", number).put("code", code)).getString("token")
        require(sessionToken.matches(value))
        return RelaySession(origin, number, value)
    }

    fun pause() { post("/v1/pause", JSONObject()) }
    fun signOut() { post("/v1/signout", JSONObject()) }

    fun sync(ids: List<String>): JSONObject = post("/v1/sync", JSONObject().put("sent", JSONArray(ids)))
    fun acknowledge(ids: List<String>) { post("/v1/ack", JSONObject().put("ids", JSONArray(ids))) }
    fun recall(id: String) { post("/v1/recall", JSONObject().put("id", id)) }
    fun acknowledgeRecalls(ids: List<String>) { post("/v1/recall-ack", JSONObject().put("ids", JSONArray(ids))) }

    fun incoming(value: JSONObject): IncomingMedia {
        val mime = value.getString("mime")
        return IncomingMedia(
            value.getString("id").also { require(mediaId.matches(it)) },
            value.getString("sender").also { require(relayNumber.matches(it)) },
            value.getString("caption").take(500), value.getLong("timestamp"),
            value.getString("name").take(160).ifBlank { "Attachment" },
            mime.takeIf(mimePattern::matches) ?: "application/octet-stream",
            value.getLong("size").also { require(it in 1..RELAY_MAX_BYTES) },
            value.getString("checksum").also { require(Regex("[0-9a-f]{64}").matches(it)) },
            value.getLong("expires")
        )
    }

    fun upload(
        id: String, recipient: String, caption: String, name: String, mime: String, file: File,
        allowed: () -> Boolean, progress: (Int) -> Unit
    ): RelayUpload {
        val size = file.length()
        require(size in 1..RELAY_MAX_BYTES)
        val metadata = JSONObject().put("recipient", recipient).put("caption", caption.take(500))
            .put("name", name.take(160)).put("mime", mime.take(121))
        val header = Base64.encodeToString(metadata.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP or Base64.URL_SAFE)
        val connection = connection("/v1/media/$id")
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(size)
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("X-Peace-Metadata", header)
            connection.outputStream.use { output ->
                file.inputStream().use { input -> copyRelayUpload(input, output, size, allowed, progress) }
            }
            val result = response(connection)
            val route = result.getString("route")
            val link = if (route == "LINK") {
                val path = result.getString("link")
                require(linkPath.matches(path))
                origin + path
            } else null
            require(route == "DIRECT" || route == "LINK")
            return RelayUpload(result.getString("id").also { require(mediaId.matches(it)) }, route, link,
                result.getLong("expires"))
        } finally {
            connection.disconnect()
        }
    }

    fun download(context: Context, message: IncomingMedia, allowed: () -> Boolean): Attachment {
        val attachment = Attachment("${UUID.randomUUID()}.bin", message.name, message.mime, message.size, inChat = true)
        val file = AttachmentFiles.file(context, attachment)
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = connection("/v1/media/${message.id}")
        var complete = false
        try {
            verifyResponse(connection)
            file.parentFile?.mkdirs()
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var copied = 0L
                    while (true) {
                        if (!allowed()) throw RelayProblem("Internet media delivery stopped.")
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > message.size) throw IOException("Invalid attachment length")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    if (copied != message.size) throw IOException("Incomplete attachment")
                    output.fd.sync()
                }
            }
            if (digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != message.checksum) {
                throw IOException("Invalid attachment checksum")
            }
            complete = true
            return attachment
        } finally {
            connection.disconnect()
            if (!complete) file.delete()
        }
    }

    private fun post(path: String, payload: JSONObject): JSONObject {
        val connection = connection(path)
        try {
            val body = payload.toString().toByteArray(Charsets.UTF_8)
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(body.size)
            connection.doOutput = true
            connection.outputStream.use { it.write(body) }
            return response(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun connection(path: String) = (URI(origin + path).toURL().openConnection() as HttpsURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 12_000
        readTimeout = 25_000
        useCaches = false
        setRequestProperty("User-Agent", "PeaceMode/1.4.25 (Android media sharing)")
        token?.let { setRequestProperty("Authorization", "Bearer $it") }
    }

    private fun response(connection: HttpsURLConnection): JSONObject {
        verifyResponse(connection)
        return connection.inputStream.use { JSONObject(it.mediaResponse()) }
    }

    private fun verifyResponse(connection: HttpsURLConnection) {
        val status = connection.responseCode
        if (status == 200) return
        val error = try {
            connection.errorStream?.use { JSONObject(it.mediaResponse()).optString("error") }
        } catch (_: Exception) { null }
        val text = when (error) {
            "invalid_code" -> "The verification code is invalid or expired."
            "verify_again" -> "Verify your number again in Internet media setup."
            "try_again_later" -> "Too many requests. Try again later."
            "verification_unavailable" -> "The relay couldn’t send or check a verification code."
            "storage_limit", "relay_busy" -> "The media relay is full or busy. Try again later."
            "expired_or_changed_recipient", "media_unavailable" -> "This relay copy has expired. Attach the original again to send a new copy."
            "use_local_notes" -> "Use My Notes to keep attachments for yourself."
            "recall_unavailable" -> "The relay has no message available to recall."
            else -> error?.let(::safeMediaError)?.ifBlank { null } ?: connection.responseMessage.orEmpty()
        }
        throw RelayProblem("Relay HTTP $status · $text", unauthorized = status == 401 && token != null, httpStatus = status)
    }
}

internal fun safeMediaError(value: String): String =
    value.replace(Regex("(?i)https?://[^\\s]+"), "[URL]")
        .replace(Regex("(?i)(token|authorization)[=:]\\s*[^\\s,;]+"), "$1=[hidden]")
        .replace(Regex("\\s+"), " ").trim().take(220)

internal fun InputStream.mediaResponse(): String {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (output.size() + count > 160_000) throw IOException("Invalid relay response size")
        output.write(buffer, 0, count)
    }
    return output.toString(Charsets.UTF_8.name())
}

internal fun copyRelayUpload(
    input: InputStream, output: OutputStream, size: Long, allowed: () -> Boolean, progress: (Int) -> Unit
) {
    val buffer = ByteArray(32 * 1024)
    var written = 0L
    var reported = 0
    while (true) {
        if (!allowed()) throw RelayProblem("Internet media delivery stopped.")
        val count = input.read(buffer)
        if (count < 0) break
        output.write(buffer, 0, count)
        written += count
        val current = (written * 100 / size).toInt().coerceAtMost(99)
        if (current >= reported + 5) {
            reported = current
            progress(current)
        }
    }
    if (written != size) throw RelayProblem("The saved attachment could not be read.")
}

// Preserve animated images and original file types. Re-encode large JPEG photos only.
internal fun optimizedRelayPhoto(context: Context, attachment: Attachment, source: File): File? {
    if (attachment.mime != "image/jpeg" || source.length() < 256 * 1024) return null
    val copy = File.createTempFile("relay-photo-", ".jpg", context.cacheDir)
    var useCopy = false
    try {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            val size = info.size
            val scale = minOf(1f, 1600f / maxOf(size.width, size.height))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
        }
        try {
            useCopy = copy.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) } &&
                copy.length() in 1 until source.length()
        } finally {
            bitmap.recycle()
        }
        return copy.takeIf { useCopy }
    } catch (_: IOException) {
        return null
    } finally {
        if (!useCopy) copy.delete()
    }
}
