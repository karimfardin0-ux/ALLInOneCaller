package app.peacemode

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.VideoView
import java.io.File
import java.util.concurrent.Executors

internal fun attachmentDetails(context: Context, file: Attachment): String =
    Formatter.formatShortFileSize(context, file.size)

internal object MediaThumbnails {
    private val threads = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun forget(token: String) { cache.remove(token) }

    fun load(image: ImageView, attachment: Attachment) {
        image.tag = attachment.token
        image.setImageDrawable(null)
        cache.get(attachment.token)?.let { image.setImageBitmap(it); return }
        val context = image.context.applicationContext
        threads.execute {
            val path = AttachmentFiles.file(context, attachment)
            val bitmap = attachmentOr("Cannot load a message attachment thumbnail", null) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(path)) { decoder, info, _ ->
                    fitImage(decoder, info, 384)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }
            if (bitmap != null && path.isFile) {
                cache.put(attachment.token, bitmap)
                main.post { if (image.tag == attachment.token && path.isFile) image.setImageBitmap(bitmap) }
            }
        }
    }
}

private fun fitImage(decoder: ImageDecoder, info: ImageDecoder.ImageInfo, maxEdge: Int) {
    val size = info.size
    val scale = minOf(1f, maxEdge.toFloat() / maxOf(size.width, size.height))
    decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
}

internal fun previewAttachment(activity: MainActivity, attachment: Attachment, deleteOnClose: Boolean = false): Dialog? {
    val file = attachmentOr("Cannot locate the attachment", null) {
        AttachmentFiles.file(activity, attachment).takeIf { it.isFile && it.length() == attachment.size }
    }
    if (file == null || activity.isFinishing || activity.isDestroyed) {
        activity.toast("This attachment is unavailable.")
        if (deleteOnClose) file?.delete()
        return null
    }
    return AttachmentPreview(activity, attachment, file, deleteOnClose).show()
}

private class AttachmentPreview(
    private val activity: MainActivity, private val attachment: Attachment,
    private val file: File, private val deleteOnClose: Boolean
) {
    private val ui = activity.ui
    private val dialog = Dialog(activity, if (ui.dark) R.style.Theme_PeaceMode_Dark_Sheet else R.style.Theme_PeaceMode_Sheet)
    private val content = FrameLayout(activity)
    private val footer = ui.col()
    private var release: (() -> Unit)? = null

    fun show(): Dialog {
        val root = ui.col().apply {
            setBackgroundColor(ui.palette.background)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
            addView(ui.row().apply {
                addView(ui.col().apply {
                    addView(ui.headline(attachment.name, 21).apply { maxLines = 2 })
                    addView(ui.note(attachmentDetails(activity, attachment)))
                }, ui.weighted())
                addView(ui.horizontalSpace(8))
                addView(ui.button("Close") { dialog.dismiss() })
            })
            addView(ui.rule())
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(footer)
        }
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            release?.invoke()
            if (deleteOnClose) file.delete()
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(ui.palette.background))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            Appearance.styleSystemBars(this, ui.dark, ui.palette.background)
        }
        when {
            attachment.mime.startsWith("image/") -> image()
            attachment.mime == "application/pdf" -> pdf()
            attachment.mime.startsWith("audio/") -> audio()
            attachment.mime.startsWith("video/") -> video()
            attachment.mime.startsWith("text/") || attachment.mime in listOf("application/json", "application/xml") -> text()
            else -> note("Preview is unavailable for this file type. The original file is saved in PeaceMode.")
        }
        return dialog
    }

    private fun setContent(view: View) {
        content.removeAllViews()
        content.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun note(message: String) = setContent(ui.note(message).apply { gravity = Gravity.CENTER })

    private fun image() {
        note("Opening image…")
        worker.execute {
            val drawable = attachmentOr("Cannot decode the attachment image", null) {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    fitImage(decoder, info, 1920)
                }
            }
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                if (drawable == null) {
                    note("Android couldn’t preview this image.")
                } else {
                    setContent(ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setImageDrawable(drawable)
                        contentDescription = attachment.name
                    })
                    (drawable as? Animatable)?.let { animation ->
                        animation.start()
                        release = { animation.stop() }
                    }
                }
            }
        }
    }

    private fun pdf() {
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = attachment.name
            adjustViewBounds = true
        }
        var index = 0
        var busy = false
        val status = ui.note("")
        val controls = ui.row()
        lateinit var previous: android.widget.Button
        lateinit var next: android.widget.Button
        fun open(page: Int) {
            if (busy) return
            busy = true
            previous.isEnabled = false
            next.isEnabled = false
            status.text = "Opening page…"
            worker.execute {
                val pageImage = attachmentOr("Cannot render the attachment PDF", null) {
                    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = try { PdfRenderer(descriptor) } catch (error: Exception) {
                        descriptor.close()
                        throw error
                    }
                    renderer.use {
                        it.openPage(page).use { source ->
                            val scale = minOf(1440f / source.width, 1920f / source.height)
                            val bitmap = Bitmap.createBitmap((source.width * scale).toInt().coerceAtLeast(1),
                                (source.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            source.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bitmap to it.pageCount
                        }
                    }
                }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    busy = false
                    if (pageImage == null) {
                        status.text = "Android couldn’t preview this PDF page."
                    } else {
                        index = page
                        image.setImageBitmap(pageImage.first)
                        status.text = "Page ${page + 1} of ${pageImage.second}"
                        previous.isEnabled = page > 0
                        next.isEnabled = page + 1 < pageImage.second
                    }
                }
            }
        }
        previous = ui.button("Previous page") { open(index - 1) }
        next = ui.button("Next page") { open(index + 1) }
        controls.addView(previous, ui.weighted())
        controls.addView(ui.horizontalSpace(8))
        controls.addView(next, ui.weighted())
        footer.addView(status)
        footer.addView(controls)
        setContent(image)
        open(0)
    }

    private fun audio() {
        val player = MediaPlayer()
        release = { player.release() }
        val controls = ui.col().apply {
            gravity = Gravity.CENTER
            addView(ui.note("Opening audio…"))
        }
        setContent(controls)
        if (!attachmentOr("Cannot play the attachment audio", false) {
                player.setOnErrorListener { _, _, _ ->
                    note("Android couldn’t play this audio file.")
                    true
                }
                player.setOnPreparedListener {
                    if (!dialog.isShowing) return@setOnPreparedListener
                    controls.removeAllViews()
                    val play = ui.button("Play", primary = true) {}
                    play.onPeaceClick {
                        if (player.isPlaying) player.pause() else player.start()
                        play.text = if (player.isPlaying) "Pause" else "Play"
                    }
                    player.setOnCompletionListener { play.text = "Play" }
                    controls.addView(play, LinearLayout.LayoutParams(-2, -2))
                }
                player.setDataSource(file.absolutePath)
                player.prepareAsync()
                true
            }) note("Android couldn’t play this audio file.")
    }

    private fun video() {
        val video = VideoView(activity).apply {
            setMediaController(MediaController(activity).also { it.setAnchorView(this) })
            setOnErrorListener { _, _, _ -> note("Android couldn’t play this video."); true }
        }
        content.removeAllViews()
        content.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        release = { video.stopPlayback() }
        video.setVideoPath(file.absolutePath)
    }

    private fun text() {
        note("Opening file…")
        worker.execute {
            val preview = attachmentOr("Cannot read the attachment text", null) {
                file.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
                    val buffer = CharArray(8192)
                    val result = StringBuilder()
                    while (result.length < 65536) {
                        val count = reader.read(buffer, 0, minOf(buffer.size, 65536 - result.length))
                        if (count <= 0) break
                        result.append(buffer, 0, count)
                    }
                    if (reader.read() != -1) result.append("\n\n…")
                    result.toString()
                }
            }
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                if (preview == null) note("Android couldn’t read this text file.")
                else setContent(ui.scroll(ui.col().apply {
                    addView(ui.text(preview, 15).apply { setTextIsSelectable(true) })
                }))
            }
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
