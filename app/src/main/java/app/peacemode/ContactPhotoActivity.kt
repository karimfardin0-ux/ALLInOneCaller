package app.peacemode

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ContactPhotoActivity : ComponentActivity() {
    private lateinit var ui: PeaceUi
    private lateinit var person: PhoneContact
    private val photos by lazy { PeaceEngine.get(this).store.photos }
    private val folder by lazy { File(cacheDir, "contact-camera") }
    private var temporary: File? = null
    private var source: Uri? = null
    private var cropView: AvatarCropView? = null
    private var busy = false
    private val gallery = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) load(uri)
    }
    private val camera = registerForActivityResult(object : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri): Intent =
            super.createIntent(context, input).apply {
                clipData = ClipData.newRawUri("Photo", input)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
    }) { success ->
        val file = temporary
        if (!success || file == null || file.length() == 0L) {
            if (success) message("The camera did not return a photo.")
            discardCapture()
        } else load(Uri.fromFile(file))
    }

    override fun onCreate(state: Bundle?) {
        Appearance.apply(this)
        super.onCreate(state)
        ui = PeaceUi(this)
        Appearance.styleSystemBars(window, ui.dark, ui.palette.background)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        val numbers = intent.getStringArrayListExtra(NUMBERS).orEmpty()
        val lookup = intent.getStringExtra(LOOKUP)
        person = PhoneContact(intent.getStringExtra(NAME).orEmpty(), numbers,
            lookup?.let { ContactReference(0L, it) })
        if (numbers.isEmpty() && lookup.isNullOrBlank()) { finish(); return }
        temporary = state?.getString("capture")?.takeIf { it.matches(Regex("[a-f0-9-]+\\.jpg")) }?.let { File(folder, it) }
        val prior = state?.getString("source")?.let(Uri::parse)
        if (prior == null) choices() else load(prior, state)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("capture", temporary?.name)
        outState.putString("source", source?.toString())
        cropView?.let {
            outState.putFloat("x", it.crop.x)
            outState.putFloat("y", it.crop.y)
            outState.putFloat("scale", it.zoom)
        }
    }

    private fun show(content: LinearLayout, heading: String = "Contact photo") {
        val root = ui.fullScreenPanel(ui.col())
        root.addView(ui.row().apply {
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
            addView(ui.iconButton("Back", "BACK") { if (!busy) finish() })
            addView(ui.horizontalSpace(14))
            addView(ui.headline(heading, 23), ui.weighted())
        })
        content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24))
        root.addView(ui.scroll(content), LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.requestApplyInsets()
    }

    private fun choices() {
        busy = false
        source = null
        cropView = null
        discardCapture()
        val remove = ui.button("Remove photo", danger = true) {
            ui.sheet("Remove photo?", ui.col().apply {
                addView(ui.note("PeaceMode will show initials for this contact. Your gallery will stay unchanged."))
            }, actions = listOf(SheetAction("Remove", danger = true) { it.dismiss(); save(null) }, SheetAction("Cancel")))
        }.apply { visibility = View.GONE }
        val body = ui.col().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ContactAvatar(ui, 116) { remove.visibility = if (it) View.VISIBLE else View.GONE }.apply { bind(person) })
            addView(ui.space(16))
            addView(ui.text(person.name, 22, medium = true).apply { gravity = Gravity.CENTER })
            addView(ui.space(6))
            addView(ui.note("Saved on this device in PeaceMode.").apply { gravity = Gravity.CENTER })
            addView(ui.space(24))
            addView(ui.button("Choose from gallery", primary = true) {
                try {
                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (_: RuntimeException) {
                    message("Could not open the photo picker. Try the camera instead.")
                }
            })
            addView(ui.space(10))
            addView(ui.button("Take a photo") { capture() })
            addView(ui.space(10))
            addView(remove)
        }
        show(body)
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) capture() else message("Camera access is off. You can still choose a photo.")
    }

    private fun capture() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(android.Manifest.permission.CAMERA)
            return
        }
        try {
            discardCapture()
            check(folder.isDirectory || folder.mkdirs())
            val file = File(folder, "${UUID.randomUUID()}.jpg")
            check(file.createNewFile())
            temporary = file
            camera.launch(FileProvider.getUriForFile(this, "$packageName.contactphotos", file))
        } catch (_: Exception) {
            discardCapture()
            message("Camera unavailable. Choose a photo from your gallery.")
        }
    }

    private fun discardCapture() {
        val file = temporary ?: return
        temporary = null
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.contactphotos", file)
            revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        file.delete()
    }

    private fun load(uri: Uri, restored: Bundle? = null) {
        source = uri
        show(ui.col().apply { addView(ui.note("Opening photo…")) })
        lifecycleScope.launch {
            val image = try {
                withContext(Dispatchers.IO) {
                    val input = when {
                        uri.scheme == "content" -> ImageDecoder.createSource(contentResolver, uri)
                        uri.scheme == "file" && temporary?.let { Uri.fromFile(it) == uri } == true ->
                            ImageDecoder.createSource(requireNotNull(temporary))
                        else -> error("Unsupported photo")
                    }
                    ImageDecoder.decodeBitmap(input) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val longest = maxOf(info.size.width, info.size.height)
                        if (longest > 2048) decoder.setTargetSampleSize((longest + 2047) / 2048)
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            catch (_: OutOfMemoryError) { null }
            if (isFinishing || isDestroyed) return@launch
            if (image == null) {
                message("Could not read this photo. Choose a different image.")
                choices()
            } else crop(image, restored)
        }
    }

    private fun crop(bitmap: Bitmap, state: Bundle?) {
        val preview = AvatarCropView(this, bitmap)
        cropView = preview
        if (state?.containsKey("scale") == true)
            preview.adjust(state.getFloat("scale"), state.getFloat("x"), state.getFloat("y"))
        val slider = SeekBar(this).apply {
            max = 300
            progress = ((preview.zoom - 1) * 100).toInt()
            contentDescription = "Zoom"
            minimumHeight = ui.dp(48)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    if (user) preview.adjust(1f + value / 100f)
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        preview.zoomChanged = { slider.progress = ((it - 1) * 100).toInt() }
        val body = ui.col().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            val side = minOf(ui.dp(318), (resources.displayMetrics.widthPixels - ui.dp(40)).coerceAtLeast(ui.dp(90)))
            addView(preview, LinearLayout.LayoutParams(-1, side))
            addView(ui.space(12))
            addView(ui.note("Drag to position the photo. Pinch or use the slider to zoom."))
            addView(slider)
            addView(ui.space(12))
            addView(ui.button("Save photo", primary = true) { save(preview) })
            addView(ui.space(10))
            addView(ui.button("Choose another photo") { choices() })
        }
        show(body, "Adjust photo")
    }

    private fun save(preview: AvatarCropView?) {
        if (busy) return
        busy = true
        val frame = preview?.crop
        show(ui.col().apply { addView(ui.note("Saving…")) })
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val bytes = if (preview == null) null else preview.jpeg(requireNotNull(frame))
                    photos.save(person, bytes)
                }
                message(if (preview == null) "Photo removed" else "Photo saved")
                finish()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                message("Could not save the photo. Please try again.")
                choices()
            }
        }
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        if (isFinishing) discardCapture()
        super.onDestroy()
    }

    companion object {
        private const val NUMBERS = "numbers"
        private const val NAME = "name"
        private const val LOOKUP = "lookup"
        internal fun open(activity: Activity, contact: PhoneContact) {
            activity.startActivity(Intent(activity, ContactPhotoActivity::class.java)
                .putExtra(NAME, contact.name).putExtra(LOOKUP, contact.reference?.lookupKey)
                .putStringArrayListExtra(NUMBERS, ArrayList(contact.numbers)))
        }
    }
}
