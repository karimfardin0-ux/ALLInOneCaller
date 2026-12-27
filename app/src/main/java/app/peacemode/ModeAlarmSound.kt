package app.peacemode

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.UUID

internal object ModeAlarmSounds {
    val attributes: AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val fileToken = Regex("[0-9a-f-]{36}\\.[a-zA-Z0-9]{1,10}")
    fun defaultUri(): Uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

    fun picker(sound: String?) = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, defaultUri())
        .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
            sound?.let(Uri::parse)?.takeIf { it.scheme == "content" } ?: defaultUri())

    fun deviceSelection(context: Context, uri: Uri): Pair<String?, String?> {
        if (uri == defaultUri()) return null to null
        require(uri.scheme == "content") { "Choose an Android alarm sound." }
        val title = platformOr("Cannot read the alarm sound name", null) {
            val tone = RingtoneManager.getRingtone(context, uri)
            try { tone?.getTitle(context) } finally { tone?.stop() }
        }
        return uri.toString() to (title ?: "Device alarm sound")
    }

    fun import(context: Context, uri: Uri): Pair<String, String> {
        val attachment = AttachmentFiles.import(context, uri)
        val source = AttachmentFiles.file(context, attachment)
        val directory = File(context.filesDir, "alarm_tones").apply { mkdirs() }
        val key = "${UUID.randomUUID()}.${source.extension.ifEmpty { "audio" }}"
        val target = File(directory, key)
        try {
            require(audioDuration(source) != null) { "Choose a playable audio file." }
            if (!source.renameTo(target)) throw IOException("Couldn’t save the custom alarm sound.")
            return key to attachment.name
        } finally {
            source.delete()
        }
    }

    fun sources(context: Context, selected: String?): List<Uri> = buildList {
        if (selected != null) {
            if (fileToken.matches(selected)) {
                File(File(context.filesDir, "alarm_tones"), selected).takeIf(File::isFile)?.let { add(Uri.fromFile(it)) }
            } else Uri.parse(selected).takeIf { it.scheme == "content" }?.let(::add)
        }
        add(defaultUri())
        add(Uri.parse("android.resource://${context.packageName}/${R.raw.mode_alarm}"))
    }.distinct()
}

internal class ModeAlarmTone(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var media: MediaPlayer? = null
    private var fadeStart = 0L
    private val fade = object : Runnable {
        override fun run() {
            val current = media ?: return
            val elapsed = (SystemClock.elapsedRealtime() - fadeStart).coerceIn(0, 30_000)
            val gain = .10f + .90f * elapsed / 30_000
            platformOr("Cannot adjust the alarm fade", Unit) { current.setVolume(gain, gain) }
            if (elapsed < 30_000) handler.postDelayed(this, 500L)
        }
    }

    fun start(chosen: String?, looping: Boolean, gradual: Boolean, onFailure: () -> Unit = {}) {
        close()
        trySource(ModeAlarmSounds.sources(context, chosen).iterator(), looping, gradual, onFailure)
    }

    private fun trySource(sources: Iterator<Uri>, looping: Boolean, gradual: Boolean, onFailure: () -> Unit) {
        if (!sources.hasNext()) { onFailure(); return }
        val source = sources.next()
        val next = platformOr("Cannot create alarm player", null) { MediaPlayer() }
            ?: return onFailure()
        media = next
        fun retry() {
            if (media !== next) return
            close()
            trySource(sources, looping, gradual, onFailure)
        }
        val began = attachmentOr("Cannot open alarm audio", false) {
            next.setAudioAttributes(ModeAlarmSounds.attributes)
            if (looping) next.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            next.isLooping = looping
            if (source.scheme == "file") next.setDataSource(requireNotNull(source.path)) else next.setDataSource(context, source)
            next.setOnErrorListener { _, _, _ -> retry(); true }
            next.setOnPreparedListener { ready ->
                if (media === ready) {
                    val played = platformOr("Cannot play alarm audio", false) {
                        if (gradual) ready.setVolume(.10f, .10f)
                        ready.start()
                        true
                    }
                    if (!played) retry() else if (gradual) {
                        fadeStart = SystemClock.elapsedRealtime()
                        handler.post(fade)
                    }
                }
            }
            if (!looping) next.setOnCompletionListener { if (media === it) close() }
            next.prepareAsync()
            true
        }
        if (!began) retry()
    }

    fun close() {
        handler.removeCallbacks(fade)
        val prior = media
        media = null
        platformOr("Cannot release alarm player", Unit) { prior?.release() }
    }
}
