package app.peacemode

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal object PublicMediaHost {
    const val ORIGIN = "https://tmp0.cc"
    const val NAME = "tmp0.cc"
    private const val RETENTION = 7 * 24 * 60 * MINUTE
    private val fileId = Regex("[A-Za-z0-9]{12}")
    private val tokenFormat = Regex("[A-Za-z0-9_-]{16,128}")

    fun upload(file: File, name: String, mime: String, allowed: () -> Boolean, progress: (Int) -> Unit): RelayUpload {
        val connection = open("/api/v1/upload")
        try {
            uploadMultipart(connection, file, name, mime, "7d", allowed, progress)
            val result = response(connection)
            val id = result.optString("fileId")
            if (!fileId.matches(id)) throw RelayProblem("$NAME returned an invalid file ID (HTTP 200).")
            val delete = result.optString("deleteToken").takeIf(tokenFormat::matches)
            // The API's direct download endpoint needs POST. Its share page works from an ordinary SMS link.
            return RelayUpload(id, "LINK", "$ORIGIN/d/$id", System.currentTimeMillis() + RETENTION, delete)
        } finally {
            connection.disconnect()
        }
    }

    fun revoke(id: String, token: String) {
        if (!fileId.matches(id) || !tokenFormat.matches(token)) throw RelayProblem("The saved deletion token is invalid.")
        val connection = open("/api/file/$id?token=$token")
        try {
            connection.requestMethod = "DELETE"
            if (connection.responseCode !in setOf(404, 410)) response(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(path: String) = (URI(ORIGIN + path).toURL().openConnection() as HttpsURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 45_000
        useCaches = false
        setRequestProperty("User-Agent", "PeaceMode/1.4.25 (Android media sharing)")
        setRequestProperty("Accept", "application/json")
    }

    private fun response(connection: HttpsURLConnection): JSONObject {
        val status = connection.responseCode
        val ok = status in 200..299
        val text = (if (ok) connection.inputStream else connection.errorStream)?.use(InputStream::mediaResponse).orEmpty()
        val json = try { JSONObject(text) } catch (_: JSONException) { null }
        if (ok && json?.optBoolean("success") == true) return json
        val detail = json?.optString("error")?.ifBlank { json.optString("message") }
            ?.ifBlank { null } ?: if (json == null && !text.trimStart().startsWith("<")) text else null
        val reason = safeMediaError(detail.orEmpty()).ifBlank {
            if (ok) "The media host returned an invalid response." else connection.responseMessage.orEmpty()
        }
        throw RelayProblem("$NAME HTTP $status · $reason", httpStatus = status)
    }
}

private val mimeFormat = Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")

internal fun uploadMultipart(
    connection: HttpsURLConnection, file: File, name: String, mime: String, expiry: String?,
    allowed: () -> Boolean, progress: (Int) -> Unit
) {
    val size = file.length()
    if (size !in 1..RELAY_MAX_BYTES) throw RelayProblem("Attachment must be between 1 byte and 25 MiB.")
    val boundary = "PeaceMode-${UUID.randomUUID()}"
    val filename = name.take(160).map { if (it.isISOControl() || it in "\"/\\") '_' else it }
        .joinToString("").ifBlank { "Attachment" }
    val type = mime.takeIf { it.length <= 120 && mimeFormat.matches(it) } ?: "application/octet-stream"
    val header = buildString {
        if (expiry != null) append("--$boundary\r\nContent-Disposition: form-data; name=\"expires\"\r\n\r\n$expiry\r\n")
        append("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n")
        append("Content-Type: $type\r\n\r\n")
    }.toByteArray(Charsets.UTF_8)
    val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
    connection.requestMethod = "POST"
    connection.doOutput = true
    connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
    connection.setFixedLengthStreamingMode(header.size + size + tail.size)
    connection.outputStream.use { output ->
        output.write(header)
        file.inputStream().use { input -> copyRelayUpload(input, output, size, allowed, progress) }
        output.write(tail)
    }
}
