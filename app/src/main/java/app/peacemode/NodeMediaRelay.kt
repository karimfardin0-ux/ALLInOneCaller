package app.peacemode

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

internal class NodeMediaRelay(private val baseUrl: String, private val token: String? = null) {
    fun requestCode(number: String) {
        post("/auth/send-code", JSONObject().put("phone", number))
    }

    fun verifyCode(number: String, code: String): RelaySession {
        val body = post("/auth/verify", JSONObject().put("phone", number).put("code", code))
        val key = (body.opt("token") as? String)?.takeIf(::relayHeaderValue)
            ?: throw RelayProblem("The Node relay did not return a usable verification token.")
        return RelaySession(baseUrl, number, key, node = true)
    }

    fun upload(file: File, name: String, mime: String, allowed: () -> Boolean, progress: (Int) -> Unit): RelayUpload {
        val connection = open("/upload")
        try {
            uploadMultipart(connection, file, name, mime, null, allowed, progress)
            val body = response(connection)
            val id = (body.opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 200 && it != "." && it != ".." }
            val delete = (body.opt("deleteToken") as? String)?.takeIf(::relayHeaderValue)
            val link = (body.opt("url") as? String)?.let { value ->
                try {
                    URI("$baseUrl/").resolve(value).takeIf { it.scheme.equals("https", true) &&
                        it.host != null && it.rawUserInfo == null && it.toASCIIString().length <= 1000 }?.toASCIIString()
                } catch (_: IllegalArgumentException) { null }
            }
            if (!body.optBoolean("ok") || id == null || delete == null || link == null) {
                throw RelayProblem("Node relay HTTP ${connection.responseCode} · Upload response needs an ID, HTTPS URL and deletion token.")
            }
            return RelayUpload(id, "LINK", link, Long.MAX_VALUE, delete)
        } finally {
            connection.disconnect()
        }
    }

    fun revoke(id: String, deleteToken: String) {
        require(id.isNotBlank() && id.length <= 200 && id != "." && id != ".." && relayHeaderValue(deleteToken))
        val segment = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        val connection = open("/media/$segment")
        try {
            connection.requestMethod = "DELETE"
            connection.setRequestProperty("X-Delete-Token", deleteToken)
            if (connection.responseCode != 410) response(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val connection = open(path)
        try {
            val payload = body.toString().toByteArray(Charsets.UTF_8)
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            return response(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(path: String) = (URI(baseUrl + path).toURL().openConnection() as HttpsURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 45_000
        useCaches = false
        setRequestProperty("User-Agent", "PeaceMode/1.4.25 (Android media sharing)")
        setRequestProperty("Accept", "application/json")
        token?.let { setRequestProperty("Authorization", "Bearer $it") }
    }

    private fun response(connection: HttpsURLConnection): JSONObject {
        val status = connection.responseCode
        val success = status in 200..299
        val text = (if (success) connection.inputStream else connection.errorStream)?.use { it.mediaResponse() }.orEmpty()
        val json = try { if (text.isBlank()) JSONObject() else JSONObject(text) } catch (_: JSONException) { null }
        if (success && json?.optBoolean("ok", true) == true) return json
        val reason = json?.optString("error")?.ifBlank { json.optString("message") }.orEmpty().ifBlank {
            if (success) "The server returned an invalid response." else connection.responseMessage.orEmpty()
        }
        throw RelayProblem("Node relay HTTP $status · ${safeMediaError(reason)}", unauthorized = status == 401 && token != null,
            httpStatus = status)
    }
}

private fun relayHeaderValue(value: String) = value.length in 1..4096 && value.all { it in '!'..'~' }
