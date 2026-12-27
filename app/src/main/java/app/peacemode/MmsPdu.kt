package app.peacemode

import java.io.ByteArrayOutputStream
import java.io.OutputStream

internal data class MmsPayload(val size: Int, val writeTo: (OutputStream) -> Unit) {
    constructor(bytes: ByteArray) : this(bytes.size, { it.write(bytes) })
}

/** WAP MMS 1.2 M-Send.req with a SMIL presentation for photos and multipart/mixed for other files. */
internal class MmsPdu private constructor(
    private val headers: ByteArray, private val parts: List<Pair<ByteArray, MmsPayload>>
) {
    val size = headers.size + parts.sumOf { (prefix, payload) -> prefix.size + payload.size }

    fun writeTo(output: OutputStream) {
        output.write(headers)
        for ((prefix, payload) in parts) {
            output.write(prefix)
            payload.writeTo(output)
        }
    }

    companion object {
        private const val TEXT = "text/plain"
        private const val SMIL = "application/smil"
        private const val SMIL_ID = "presentation"
        private const val CAPTION_FILE = "caption.txt"
        private val addressPattern = Regex("\\+?[0-9]{1,15}")
        private val mimePattern = Regex("[a-zA-Z0-9!#$&^_.+\\-]+/[a-zA-Z0-9!#$&^_.+\\-]+")

        fun sendRequest(
            address: String, transaction: String, caption: String, name: String, mime: String, media: MmsPayload
        ): MmsPdu {
            require(addressPattern.matches(address))
            require(transaction.isNotEmpty() && transaction.all { it.isLetterOrDigit() && it.code < 128 })
            val mediaType = mime.takeIf(mimePattern::matches) ?: "application/octet-stream"
            val related = mediaType == "image/jpeg"
            val safeName = name.map { char ->
                if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "._-") char else '_'
            }.joinToString("").trim('.', '_').ifBlank { "attachment" }
            val extension = safeName.substringAfterLast('.', "")
            val filename = when {
                safeName.length <= 80 -> safeName
                extension.length in 1..12 -> safeName.substringBeforeLast('.').take(79 - extension.length) + ".$extension"
                else -> safeName.take(80)
            }
            val parts = buildList {
                if (related) add(part(SMIL, "presentation.smil", SMIL_ID,
                    MmsPayload(presentation(filename, caption.isNotEmpty()).toByteArray(Charsets.UTF_8))))
                if (caption.isNotEmpty()) add(part(TEXT, CAPTION_FILE, "caption",
                    MmsPayload(caption.toByteArray(Charsets.UTF_8)), utf8 = true))
                add(part(mediaType, filename, "media", media, asAttachment = !related))
            }
            val headers = encode {
                write(0x8c) // X-Mms-Message-Type
                write(0x80) // m-send-req
                write(0x98) // X-Mms-Transaction-ID
                wspText(transaction)
                write(0x8d) // X-Mms-MMS-Version
                write(0x92) // 1.2 as a WSP short integer
                write(0x89) // From
                write(1)    // Value-length
                write(0x81) // Insert-address-token
                write(0x97) // To
                wspText("$address/TYPE=PLMN")
                write(0x8a) // X-Mms-Message-Class
                write(0x80) // Personal
                write(0x84) // Content-Type, last field before the body
                if (related) {
                    val contentType = encode {
                        write(0xb3) // application/vnd.wap.multipart.related
                        write(0x8a) // Start
                        wspText("<$SMIL_ID>")
                        write(0x89) // Type
                        wspText(SMIL)
                    }
                    valueLength(contentType.size)
                    write(contentType)
                } else {
                    write(0xa3) // application/vnd.wap.multipart.mixed
                }
                uintvar(parts.size)
            }
            return MmsPdu(headers, parts)
        }

        private fun part(
            mime: String, filename: String, id: String, payload: MmsPayload,
            utf8: Boolean = false, asAttachment: Boolean = false
        ): Pair<ByteArray, MmsPayload> {
            val type = encode {
                when (mime) {
                    TEXT -> write(0x83)
                    "image/jpeg" -> write(0x9e)
                    else -> wspText(mime)
                }
                write(0x85) // Name
                wspText(filename)
                if (utf8) {
                    write(0x81) // Charset
                    write(0xea) // UTF-8
                }
            }
            val headers = encode {
                valueLength(type.size)
                write(type)
                write(0xc0) // Content-ID
                write('"'.code)
                wspText("<$id>")
                write(0x8e) // Content-Location
                wspText(filename)
                if (asAttachment) {
                    write(0xae) // Content-Disposition (WSP 1.2)
                    write(1)    // Value-length
                    write(0x81) // Attachment
                }
            }
            return encode {
                uintvar(headers.size)
                uintvar(payload.size)
                write(headers)
            } to payload
        }

        private fun presentation(filename: String, hasCaption: Boolean): String {
            val textHeight = if (hasCaption) "80%" else "100%"
            val caption = if (hasCaption) "<text src=\"$CAPTION_FILE\" region=\"Text\"/>" else ""
            return "<smil><head><layout><root-layout width=\"320\" height=\"480\"/>" +
                "<region id=\"Image\" width=\"100%\" height=\"$textHeight\" fit=\"meet\"/>" +
                "<region id=\"Text\" top=\"80%\" width=\"100%\" height=\"20%\"/>" +
                "</layout></head><body><par dur=\"5000ms\"><img src=\"$filename\" region=\"Image\"/>" +
                "$caption</par></body></smil>"
        }

        private fun encode(block: ByteArrayOutputStream.() -> Unit): ByteArray =
            ByteArrayOutputStream().apply(block).toByteArray()

        private fun OutputStream.wspText(value: String) {
            write(value.toByteArray(Charsets.US_ASCII))
            write(0)
        }

        private fun OutputStream.valueLength(length: Int) {
            if (length < 31) write(length)
            else {
                write(31)
                uintvar(length)
            }
        }

        private fun OutputStream.uintvar(value: Int) {
            require(value >= 0)
            var shift = 0
            while (value ushr shift > 0x7f) shift += 7
            while (shift > 0) {
                write((value ushr shift and 0x7f) or 0x80)
                shift -= 7
            }
            write(value and 0x7f)
        }
    }
}
