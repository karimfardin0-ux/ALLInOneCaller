package app.peacemode

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.Locale

internal data class CallRingtone(val uri: Uri, val name: String)

internal object IncomingRingtones {
    const val PRIVATE_FILE = "custom_ringtone.audio"
    val attributes: AudioAttributes get() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun systemDefault() = CallRingtone(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
        "System Default Ringtone")

    fun displayName(context: Context, ringtone: CallRingtone): String {
        if (ringtone.uri != systemDefault().uri) return ringtone.name
        return platformOr("Cannot check the system ringtone", ringtone.name) {
            val actual = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                ?: return@platformOr "System default · Silent"
            val title = context.contentResolver.query(actual, arrayOf(MediaStore.MediaColumns.TITLE), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null }
            if (title == null) ringtone.name else "System default · $title"
        }
    }

    fun devicePicker(current: CallRingtone) = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
            current.uri.takeUnless { it == AttachmentFiles.ringtoneUri() })

    fun filePicker() = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*")

    fun deviceSelection(context: Context, uri: Uri): CallRingtone {
        if (uri == systemDefault().uri) return systemDefault()
        require(uri.scheme == "content") { "Android didn’t return a device ringtone." }
        val title = platformOr("Cannot read the ringtone name", null) {
            val tone = RingtoneManager.getRingtone(context, uri)
            try {
                tone?.getTitle(context)?.takeIf(String::isNotBlank)
            } finally {
                tone?.stop()
            }
        }
        return CallRingtone(uri, title ?: "Device ringtone")
    }

    fun importFile(context: Context, source: Uri): CallRingtone {
        require(source.scheme == "content") { "Select an audio file from storage." }
        val resolver = context.contentResolver
        val displayName = resolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        val extension = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        val mime = resolver.getType(source)?.lowercase(Locale.ROOT)
        require(extension in setOf("mp3", "m4a", "ogg") || mime in supportedMimeTypes) {
            "Choose an MP3, M4A or OGG audio file."
        }
        val temp = File.createTempFile("ringtone-", ".audio", context.filesDir)
        try {
            val input = resolver.openInputStream(source) ?: throw IOException("The audio file is unavailable.")
            input.use { stream -> temp.outputStream().use { stream.copyTo(it) } }
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(temp.absolutePath)
                require((0 until extractor.trackCount).any { index ->
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }) { "The selected file does not contain playable audio." }
            } finally {
                extractor.release()
            }
            if (!temp.renameTo(File(context.filesDir, PRIVATE_FILE))) {
                throw IOException("PeaceMode couldn’t save the ringtone.")
            }
            val name = displayName?.substringBeforeLast('.')?.trim()?.takeIf(String::isNotBlank)?.take(100)
                ?: "Custom ringtone"
            return CallRingtone(AttachmentFiles.ringtoneUri(), name)
        } finally {
            temp.delete()
        }
    }

    fun start(context: Context, uri: Uri, loop: Boolean): Ringtone? {
        val tone = platformOr("Cannot prepare call ringtone", null) { RingtoneManager.getRingtone(context, uri) }
            ?: return null
        val playing = platformOr("Cannot start call ringtone", false) {
            tone.audioAttributes = attributes
            tone.setLooping(loop)
            tone.play()
            tone.isPlaying
        }
        if (playing) return tone
        stop(tone)
        return null
    }

    fun stop(tone: Ringtone?) {
        if (tone != null) platformOr("Cannot stop call ringtone", Unit) { tone.stop() }
    }

    private val supportedMimeTypes = setOf("audio/mpeg", "audio/mp3", "audio/mp4", "audio/m4a",
        "audio/x-m4a", "audio/ogg", "application/ogg")
}

internal class IncomingRinger(private val context: Context) {
    private var target: Pair<String, Uri>? = null
    private var tone: Ringtone? = null

    fun playFor(callId: String?, selection: CallRingtone): Boolean {
        val next = callId?.let { it to selection.uri }
        if (target == next) return tone != null
        stop()
        if (next == null) return false
        target = next
        val default = IncomingRingtones.systemDefault().uri
        tone = IncomingRingtones.start(context, selection.uri, loop = true)
            ?: default.takeIf { it != selection.uri }?.let { IncomingRingtones.start(context, it, loop = true) }
        return tone != null
    }

    fun stop() {
        IncomingRingtones.stop(tone)
        tone = null
        target = null
    }
}

internal class RingtoneSettings(private val activity: MainActivity) {
    private val store get() = activity.engine.store
    private val handler = Handler(Looper.getMainLooper())
    private var sheet: Dialog? = null
    private var preview: Ringtone? = null
    private var updateSheet: (() -> Unit)? = null
    private var saving = false
    private val endPreview = Runnable { stopPreview() }

    fun show() {
        val ui = activity.ui
        val body = ui.form()
        val current = ui.note("")
        val play = ui.button("Play preview") {
            if (preview != null) stopPreview()
            else {
                preview = IncomingRingtones.start(activity, store.incomingRingtone.uri, loop = false)
                if (preview == null) activity.toast("Couldn’t play the ringtone. Check ring volume or choose another sound.")
                else handler.postDelayed(endPreview, 8_000L)
                updateSheet?.invoke()
            }
        }
        val reset = ui.button("System Default Ringtone") {
            stopPreview()
            store.incomingRingtone = IncomingRingtones.systemDefault()
            changed()
        }
        val device = ui.button("Choose from Device Ringtones") {
            stopPreview()
            activity.pickIncomingRingtone(fromFile = false)
        }
        val file = ui.button("Pick Audio File from Storage") {
            stopPreview()
            activity.pickIncomingRingtone(fromFile = true)
        }
        body.addView(current)
        body.addView(reset)
        body.addView(ui.space(6))
        body.addView(device)
        body.addView(ui.space(6))
        body.addView(file)
        body.addView(ui.space(6))
        body.addView(play)
        updateSheet = {
            current.text = if (saving) "Saving ringtone…" else IncomingRingtones.displayName(activity, store.incomingRingtone)
            listOf(reset, device, file, play).forEach { it.isEnabled = !saving }
            play.text = if (preview == null) "Play preview" else "Stop preview"
        }
        sheet = ui.sheet("Incoming call ringtone", body, onDismiss = {
            updateSheet = null
            stopPreview()
            sheet = null
        })
        updateSheet?.invoke()
    }

    fun select(uri: Uri, fromFile: Boolean) {
        if (saving) return
        saving = true
        updateSheet?.invoke()
        activity.tasks.execute {
            val context = activity.applicationContext
            val selected = attachmentOr("Cannot save the incoming ringtone", null) {
                if (fromFile) IncomingRingtones.importFile(context, uri) else IncomingRingtones.deviceSelection(context, uri)
            }
            if (selected != null) store.incomingRingtone = selected
            activity.runOnUiThread {
                saving = false
                if (selected != null) changed()
                else {
                    updateSheet?.invoke()
                    activity.toast(if (fromFile) "Couldn’t save the ringtone. Choose a readable MP3, M4A or OGG file."
                        else "Android couldn’t load that ringtone.")
                }
            }
        }
    }

    private fun changed() {
        PeaceInCallService.ringtoneChanged()
        updateSheet?.invoke()
        if (!activity.isFinishing && !activity.isDestroyed) activity.reload(keepScroll = true)
    }

    fun stopPreview() {
        handler.removeCallbacks(endPreview)
        IncomingRingtones.stop(preview)
        preview = null
        updateSheet?.invoke()
    }

    fun close() {
        stopPreview()
        sheet?.dismiss()
    }
}
