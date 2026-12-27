package app.peacemode

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import kotlin.math.abs

internal class SectionPager(
    context: Context,
    private val current: View,
    private val hasPage: (Int) -> Boolean,
    private val pageAt: (Int) -> View?,
    private val onProgress: (Float) -> Unit,
    private val onPageSelected: (Int) -> Unit
) : FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val gestureEdge = 22 * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop * 1.5f
    private val rtlSign get() = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1
    private var tracking = false
    private var dragging = false
    private var startX = 0f
    private var startY = 0f
    private var rawX = 0
    private var rawY = 0
    private var velocity: VelocityTracker? = null
    private var adjacent: View? = null
    private var accessible = IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var step = 0
    private var offset = 0f
    private var settlement: ValueAnimator? = null

    init {
        addView(current, LayoutParams(-1, -1))
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (settlement != null) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> rememberDown(event)
            MotionEvent.ACTION_MOVE -> if (tracking && event.pointerCount == 1) {
                velocity?.addMovement(event)
                if (startDrag(event)) return true
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopTracking()
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (settlement != null) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> rememberDown(event)
            MotionEvent.ACTION_MOVE -> if (tracking && event.pointerCount == 1) {
                velocity?.addMovement(event)
                if (dragging) drag(event.x - startX) else startDrag(event)
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    velocity?.addMovement(event)
                    velocity?.computeCurrentVelocity(1_000)
                    val speed = velocity?.xVelocity ?: 0f
                    drag(event.x - startX)
                    settle(shouldSettleToNext(offset, width, speed, touchSlop * 2, 550 * density))
                }
                stopTracking()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                if (dragging) settle(false)
                stopTracking()
            }
        }
        return true
    }

    private fun rememberDown(event: MotionEvent) {
        stopTracking()
        startX = event.x
        startY = event.y
        val root = IntArray(2)
        rootView.getLocationOnScreen(root)
        rawX = event.rawX.toInt() - root[0]
        rawY = event.rawY.toInt() - root[1]
        tracking = event.pointerCount == 1 && startX >= gestureEdge && startX <= width - gestureEdge
        if (tracking) velocity = VelocityTracker.obtain().apply { addMovement(event) }
    }

    private fun startDrag(event: MotionEvent): Boolean {
        val dx = event.x - startX
        val dy = event.y - startY
        if (abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
            stopTracking()
            return false
        }
        val direction = horizontalSectionDirection(dx, dy, touchSlop) * rtlSign
        if (direction == 0 || !hasPage(direction)) return false
        if (touchesTextInput(current, rawX, rawY, Rect())) {
            stopTracking()
            return false
        }
        dragging = true
        drag(dx)
        return true
    }

    private fun drag(dx: Float) {
        val direction = if (dx < 0f) rtlSign else -rtlSign
        if (!hasPage(direction)) {
            updateOffset(0f)
            return
        }
        if (direction != step) {
            removeAdjacent()
            val target = pageAt(direction) ?: return
            (target.parent as? ViewGroup)?.removeView(target)
            accessible = target.importantForAccessibility
            target.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            target.animate().cancel()
            target.alpha = 1f
            adjacent = target
            step = direction
            addView(target, LayoutParams(-1, -1))
        }
        updateOffset(dx.coerceIn(-width.toFloat(), width.toFloat()))
    }

    private fun updateOffset(value: Float) {
        offset = value
        current.translationX = value
        adjacent?.translationX = step * rtlSign * width + value
        if (width > 0) onProgress(-value * rtlSign / width)
    }

    private fun settle(requested: Boolean) {
        val advance = requested && adjacent != null && offset != 0f
        val destination = step
        val target = if (advance) -step * rtlSign * width.toFloat() else 0f
        if (target == offset) {
            finishSettle(advance, destination)
            return
        }
        val animation = ValueAnimator.ofFloat(offset, target).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener { updateOffset(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    settlement = null
                    finishSettle(advance, destination)
                }
            })
        }
        settlement = animation
        animation.start()
    }

    private fun finishSettle(advance: Boolean, destination: Int) {
        removeAdjacent()
        updateOffset(0f)
        if (advance) onPageSelected(destination)
    }

    private fun stopTracking() {
        tracking = false
        dragging = false
        velocity?.recycle()
        velocity = null
    }

    private fun removeAdjacent() {
        adjacent?.let {
            it.importantForAccessibility = accessible
            it.translationX = 0f
            removeView(it)
        }
        adjacent = null
        step = 0
    }

    override fun onDetachedFromWindow() {
        settlement?.removeAllListeners()
        settlement?.cancel()
        settlement = null
        stopTracking()
        removeAdjacent()
        current.translationX = 0f
        super.onDetachedFromWindow()
    }

    private fun touchesTextInput(view: View, x: Int, y: Int, bounds: Rect): Boolean {
        if (!view.getGlobalVisibleRect(bounds) || !bounds.contains(x, y)) return false
        return view is EditText || view is ViewGroup &&
            (0 until view.childCount).any { touchesTextInput(view.getChildAt(it), x, y, bounds) }
    }
}

internal class SectionIndicator(context: Context, color: Int, private val tabs: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val density = context.resources.displayMetrics.density
    var pagePosition: Float = -1f
        set(value) {
            field = value
            invalidate()
        }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        if (pagePosition < 0f || tabs <= 0) return
        val padding = 10 * density
        val slot = (width - padding * 2) / tabs
        val position = if (layoutDirection == LAYOUT_DIRECTION_RTL) tabs - 1 - pagePosition else pagePosition
        val center = padding + slot * (position + .5f)
        val half = (slot * .26f).coerceAtMost(16 * density)
        canvas.drawRoundRect(center - half, 0f, center + half, height.toFloat(), density * 2, density * 2, paint)
    }
}
