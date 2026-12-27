package app.peacemode

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import java.io.File
import java.io.IOException

internal class GreetingAudio(private val context: Context, private val feedback: (String) -> Unit) {
    private var player: MediaPlayer? = null

    fun play(id: String) {
        val file = file(id)
        if (!file.isFile) return
        player?.release()
        player = null
        try {
            val preview = MediaPlayer()
            player = preview
            preview.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            preview.setDataSource(file.absolutePath)
            preview.setOnPreparedListener { it.start() }
            preview.setOnCompletionListener { finish(it) }
            preview.setOnErrorListener { media, _, _ ->
                finish(media)
                feedback("Android could not play this audio file.")
                true
            }
            preview.prepareAsync()
        } catch (_: Exception) {
            player?.let { finish(it) }
            feedback("Android could not open this audio file.")
        }
    }

    private fun finish(media: MediaPlayer) {
        if (player == media) player = null
        media.release()
    }

    fun hasFile(id: String): Boolean = file(id).isFile
    fun remove(id: String) {
        val target = file(id)
        if (target.exists() && !target.delete()) {
            feedback("Could not remove the saved greeting.")
            return
        }
        PeaceEngine.get(context).store.writableDatabase.delete(
            "recording_details", "id = ?", arrayOf("greeting:${target.name}")
        )
    }

    fun import(id: String, uri: Uri) {
        val target = file(id)
        val temp = File.createTempFile("greeting", ".audio", context.filesDir)
        try {
            val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Audio file unavailable")
            stream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(16_384)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > 15 * 1024 * 1024) throw IOException("Choose an audio file under 15 MB")
                        output.write(buffer, 0, read)
                    }
                    if (total == 0) throw IOException("This audio file is empty")
                }
            }
            if (!temp.renameTo(target)) throw IOException("Could not save audio on this device")
        } finally {
            temp.delete()
        }
    }

    fun pause() {
        player?.release()
        player = null
    }

    private fun file(id: String) = File(context.filesDir, "greeting-${id.filter { it.isLetterOrDigit() || it == '-' }}.audio")
}
