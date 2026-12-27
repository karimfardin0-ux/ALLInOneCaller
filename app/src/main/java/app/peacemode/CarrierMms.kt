package app.peacemode

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.telephony.SmsManager
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

internal object CarrierMms {
    private const val PDU_LIMIT = 300_000
    private const val PHOTO_PDU_LIMIT = 249_999
    private const val PHOTO_MAX_EDGE = 1024
    private const val UNSUPPORTED = "Carrier MMS unsupported on this SIM"
    internal const val RESULT = "mms-sent"
    private val systemMmsPackages = listOf("com.android.mms.service", "com.android.phone")

    fun payloadLimit(image: Boolean, carrierLimit: Int): Int =
        if (image) minOf(PHOTO_PDU_LIMIT, carrierLimit) else carrierLimit

    fun photoEdge(carrierLimit: Int?): Int = minOf(PHOTO_MAX_EDGE, carrierLimit?.takeIf { it > 0 } ?: PHOTO_MAX_EDGE)

    fun submit(engine: PeaceEngine, key: String, message: SmsMessage, caption: String, subscription: Int?): Boolean {
        val id = message.localId ?: return false
        val attachment = message.attachment ?: return false
        val context = engine.context
        val store = engine.store.chat
        val attempt = UUID.randomUUID().toString()
        if (!store.beginMms(id, key, caption, subscription, attempt)) return false
        CallerSms.changed()
        val pduFile = AttachmentFiles.mmsFile(context, attempt)
        var pending: PendingIntent? = null
        val error = try {
            if (!CallerSms.supported(context)) throw MmsIssue(UNSUPPORTED)
            if (!CallerSms.hasPermission(context)) throw MmsIssue("SMS permission is required")
            val sim = subscription ?: throw MmsIssue("Choose an active MMS SIM")
            val manager = CallerSms.smsManager(context, sim) ?: throw MmsIssue(UNSUPPORTED)
            val number = smsPhoneNumber(key)?.takeIf(CallerSms::canSendTo) ?: throw MmsIssue("Invalid recipient")
            val config = platformOr("Could not read the MMS carrier settings", null) { manager.carrierConfigValues }
            if (config != null && !config.getBoolean(SmsManager.MMS_CONFIG_MMS_ENABLED, true)) {
                throw MmsIssue("$UNSUPPORTED\nCarrier configuration: enabledMMS=false")
            }
            val carrierLimit = config?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE)?.takeIf { it > 0 } ?: PDU_LIMIT
            val original = AttachmentFiles.file(context, attachment)
            if (original.length() != attachment.size || attachment.size <= 0) throw MmsIssue("Attachment unavailable")
            val transaction = attempt.replace("-", "")
            val image = attachment.mime.startsWith("image/")
            val maxSize = payloadLimit(image, carrierLimit)
            val pdu = if (image) {
                val name = attachment.name.substringBeforeLast(".").take(60).ifBlank { "image" } + ".jpg"
                val overhead = MmsPdu.sendRequest(number, transaction, caption, name, "image/jpeg", MmsPayload(ByteArray(0))).size
                val maxWidth = photoEdge(config?.getInt(SmsManager.MMS_CONFIG_MAX_IMAGE_WIDTH))
                val maxHeight = photoEdge(config?.getInt(SmsManager.MMS_CONFIG_MAX_IMAGE_HEIGHT))
                val jpeg = compress(original, maxSize - overhead - 4, maxWidth, maxHeight)
                MmsPdu.sendRequest(number, transaction, caption, name, "image/jpeg", MmsPayload(jpeg))
            } else {
                if (attachment.size >= maxSize) throw MmsIssue("File exceeds this SIM’s MMS size limit")
                val media = MmsPayload(attachment.size.toInt()) { output ->
                    original.inputStream().use { input ->
                        if (input.copyTo(output) != attachment.size) throw IOException("Attachment changed")
                    }
                }
                MmsPdu.sendRequest(number, transaction, caption, attachment.name, attachment.mime, media)
            }
            if (pdu.size > maxSize) throw MmsIssue("Attachment exceeds this SIM’s MMS size limit")
            pduFile.parentFile?.mkdirs()
            pduFile.parentFile?.listFiles()?.filter {
                it.extension == "pdu" && it.lastModified() < System.currentTimeMillis() - 7 * 24 * 60 * MINUTE
            }?.forEach { discardPdu(context, it.nameWithoutExtension) }
            pduFile.outputStream().buffered().use(pdu::writeTo)
            if (pduFile.length() != pdu.size.toLong()) throw IOException("MMS request is incomplete")
            val pduUri = AttachmentFiles.mmsUri(attempt)
            grantPduRead(context, pduUri)
            val data = Uri.Builder().scheme("peacemode").authority(RESULT)
                .appendPath(id.toString()).appendPath(attempt).build()
            pending = PendingIntent.getBroadcast(context, 0, Intent(context, CallerMmsResult::class.java).setData(data),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            // Android's MMS service acquires the cellular MMS network for this SmsManager's subscription.
            manager.sendMultimediaMessage(context, pduUri, null, null, pending)
            null
        } catch (issue: MmsIssue) {
            issue.message
        } catch (_: UnsupportedOperationException) {
            UNSUPPORTED
        } catch (error: SecurityException) {
            Log.w(PeacePlatform.TAG, "Android denied MMS submission", error)
            "Android denied MMS access · SecurityException"
        } catch (_: IOException) {
            "Couldn’t read or prepare the attachment"
        } catch (_: RuntimeException) {
            "Android couldn’t submit this MMS"
        }
        if (error != null) {
            pending?.cancel()
            discardPdu(context, attempt)
            store.finishMms(id, attempt, error)
            CallerSms.changed()
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun grantPduRead(context: Context, uri: Uri) {
        for (name in systemMmsPackages) {
            val info = try {
                context.packageManager.getApplicationInfo(name, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                continue
            }
            val trustedFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            if (info.flags and trustedFlags != 0) {
                platformOr("Cannot explicitly grant PDU access to $name", Unit) {
                    context.grantUriPermission(name, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }
    }

    fun discardPdu(context: Context, attempt: String) {
        attachmentOr("Cannot clean up the MMS request", Unit) {
            val file = AttachmentFiles.mmsFile(context, attempt)
            try {
                context.revokeUriPermission(AttachmentFiles.mmsUri(attempt), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } finally {
                file.delete()
            }
        }
    }

    private fun compress(file: File, limit: Int, maxWidth: Int, maxHeight: Int): ByteArray {
        if (limit <= 0) throw MmsIssue("Image exceeds this SIM’s MMS size limit")
        var bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                val scale = minOf(1f, maxWidth.toFloat() / info.size.width, maxHeight.toFloat() / info.size.height)
                decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (_: IOException) {
            throw MmsIssue("This image couldn’t be converted for MMS")
        }
        try {
            if (bitmap.hasAlpha()) {
                val opaque = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(opaque)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(bitmap, 0f, 0f, null)
                bitmap.recycle()
                bitmap = opaque
            }
            val buffer = ByteArrayOutputStream()
            repeat(7) {
                for (quality in listOf(86, 75, 64, 52, 40)) {
                    buffer.reset()
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer) && buffer.size() <= limit) {
                        return buffer.toByteArray()
                    }
                }
                val width = (bitmap.width * .72f).toInt().coerceAtLeast(1)
                val height = (bitmap.height * .72f).toInt().coerceAtLeast(1)
                if (width == bitmap.width && height == bitmap.height) throw MmsIssue("Image exceeds this SIM’s MMS size limit")
                val smaller = Bitmap.createScaledBitmap(bitmap, width, height, true)
                bitmap.recycle()
                bitmap = smaller
            }
            throw MmsIssue("Image exceeds this SIM’s MMS size limit")
        } finally {
            bitmap.recycle()
        }
    }

    fun failure(result: Int): String? = when (result) {
        Activity.RESULT_OK -> null
        SmsManager.MMS_ERROR_MMS_DISABLED_BY_CARRIER -> UNSUPPORTED
        SmsManager.MMS_ERROR_INACTIVE_SUBSCRIPTION, SmsManager.MMS_ERROR_INVALID_SUBSCRIPTION_ID,
        SmsManager.RESULT_NO_DEFAULT_SMS_APP -> "Choose an active MMS SIM"
        SmsManager.MMS_ERROR_DATA_DISABLED, SmsManager.MMS_ERROR_NO_DATA_NETWORK -> "Carrier mobile data unavailable"
        SmsManager.MMS_ERROR_INVALID_APN -> "Carrier MMS access point unavailable"
        SmsManager.MMS_ERROR_CONFIGURATION_ERROR -> "Carrier MMS settings unavailable"
        SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS -> "Couldn’t connect to carrier MMS"
        SmsManager.MMS_ERROR_RETRY -> "Carrier MMS service asked to retry"
        SmsManager.MMS_ERROR_HTTP_FAILURE -> "Carrier MMS request failed"
        else -> "MMS not sent"
    }

    fun failureDetails(result: Int): String? {
        val description = failure(result) ?: return null
        val code = when (result) {
            SmsManager.MMS_ERROR_UNSPECIFIED -> "MMS_ERROR_UNSPECIFIED"
            SmsManager.MMS_ERROR_INVALID_APN -> "MMS_ERROR_INVALID_APN"
            SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS -> "MMS_ERROR_UNABLE_CONNECT_MMS"
            SmsManager.MMS_ERROR_HTTP_FAILURE -> "MMS_ERROR_HTTP_FAILURE"
            SmsManager.MMS_ERROR_IO_ERROR -> "MMS_ERROR_IO_ERROR"
            SmsManager.MMS_ERROR_RETRY -> "MMS_ERROR_RETRY"
            SmsManager.MMS_ERROR_CONFIGURATION_ERROR -> "MMS_ERROR_CONFIGURATION_ERROR"
            SmsManager.MMS_ERROR_NO_DATA_NETWORK -> "MMS_ERROR_NO_DATA_NETWORK"
            SmsManager.MMS_ERROR_INVALID_SUBSCRIPTION_ID -> "MMS_ERROR_INVALID_SUBSCRIPTION_ID"
            SmsManager.MMS_ERROR_INACTIVE_SUBSCRIPTION -> "MMS_ERROR_INACTIVE_SUBSCRIPTION"
            SmsManager.MMS_ERROR_DATA_DISABLED -> "MMS_ERROR_DATA_DISABLED"
            SmsManager.MMS_ERROR_MMS_DISABLED_BY_CARRIER -> "MMS_ERROR_MMS_DISABLED_BY_CARRIER"
            SmsManager.RESULT_NO_DEFAULT_SMS_APP -> "RESULT_NO_DEFAULT_SMS_APP"
            else -> "MMS result"
        }
        return "$description\n$code ($result)"
    }
}

private class MmsIssue(override val message: String) : IOException(message)

class CallerMmsResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data?.takeIf { it.authority == CarrierMms.RESULT } ?: return
        val id = data.pathSegments.getOrNull(0)?.toLongOrNull() ?: return
        val attempt = data.pathSegments.getOrNull(1) ?: return
        platformOr("Cannot record the carrier MMS result", Unit) {
            val error = CarrierMms.failureDetails(resultCode)
            if (error != null) Log.w(PeacePlatform.TAG, error)
            try {
                PeaceEngine.get(context).store.chat.finishMms(id, attempt, error)
                CallerSms.changed()
            } finally {
                CarrierMms.discardPdu(context, attempt)
            }
        }
    }
}
