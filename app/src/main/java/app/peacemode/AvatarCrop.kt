package app.peacemode

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.io.ByteArrayOutputStream
import kotlin.math.min

internal data class AvatarCrop(val x: Float, val y: Float, val side: Float) {
    companion object {
        fun fit(width: Int, height: Int, x: Float, y: Float, zoom: Float): AvatarCrop {
            require(width > 0 && height > 0)
            val side = min(width, height) / zoom.coerceIn(1f, 4f)
            val half = side / 2
            return AvatarCrop(x.coerceIn(half, width - half), y.coerceIn(half, height - half), side)
        }
    }
}

internal class AvatarCropView(context: Context, private val image: Bitmap) : View(context) {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = resources.displayMetrics.density * 1.5f
    }
    var zoom = 1f
        private set
    var crop = AvatarCrop.fit(image.width, image.height, image.width / 2f, image.height / 2f, zoom)
        private set
    var zoomChanged: ((Float) -> Unit)? = null
    private var lastX = 0f
    private var lastY = 0f
    private val diameter get() = (min(width, height) - ring.strokeWidth * 2).coerceAtLeast(1f)
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            adjust(zoom * detector.scaleFactor)
            zoomChanged?.invoke(zoom)
            return true
        }
    })

    init { contentDescription = "Circular photo crop. Drag to reposition or pinch to zoom." }

    fun adjust(scale: Float, x: Float = crop.x, y: Float = crop.y) {
        zoom = scale.coerceIn(1f, 4f)
        crop = AvatarCrop.fit(image.width, image.height, x, y, zoom)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        pinch.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1 && !pinch.isInProgress) {
            val ratio = crop.side / diameter
            adjust(zoom, crop.x - (event.x - lastX) * ratio, crop.y - (event.y - lastY) * ratio)
        }
        val finger = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0) 1 else 0
        lastX = event.getX(finger)
        lastY = event.getY(finger)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        render(canvas, crop, cx, cy, diameter)
        canvas.drawCircle(cx, cy, diameter / 2, ring)
    }

    private fun render(canvas: Canvas, frame: AvatarCrop, cx: Float, cy: Float, size: Float) {
        val r = size / 2
        val h = frame.side / 2
        val transform = Matrix().apply {
            setRectToRect(RectF(frame.x - h, frame.y - h, frame.x + h, frame.y + h),
                RectF(cx - r, cy - r, cx + r, cy + r), Matrix.ScaleToFit.FILL)
        }
        canvas.save()
        canvas.clipPath(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) })
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(image, transform, brush)
        canvas.restore()
    }

    // Render only the visible circle. Re-encoding also strips source EXIF and location metadata.
    fun jpeg(frame: AvatarCrop): ByteArray {
        val result = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        try {
            render(Canvas(result), frame, 256f, 256f, 512f)
            return ByteArrayOutputStream().use { stream ->
                check(result.compress(Bitmap.CompressFormat.JPEG, 90, stream))
                stream.toByteArray()
            }
        } finally { result.recycle() }
    }
}
