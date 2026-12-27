package app.peacemode

import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.AbsListView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import kotlin.math.roundToInt

private data class ScrollPosition(val page: Int = 0, val range: Int = 0, val offset: Int = 0)

internal class FastScroller(private val ui: PeaceUi, private val scroll: View, label: String) : View(ui.activity) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val inset = ui.dp(4).toFloat()
    private val density = resources.displayMetrics.density
    private var position = ScrollPosition()
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var grab = 0f
    private var dragFraction = 0f
    private val dragging get() = pointer != MotionEvent.INVALID_POINTER_ID
    private val track get() = (height - 2 * inset).coerceAtLeast(0f)
    private val length get() = callScrollThumbLength(track, position.page, position.range, ui.dp(34))
    private val travel get() = track - length
    private val top get() = inset + travel * when {
        position.range <= 0 -> 0f
        dragging -> dragFraction
        else -> position.offset.toFloat() / position.range
    }
    private var observed: ViewTreeObserver? = null
    private val layout = ViewTreeObserver.OnGlobalLayoutListener { update() }
    private val scrolled = ViewTreeObserver.OnScrollChangedListener { update() }
    private val fade = Runnable {
        if (!dragging && !isFocused) animate().alpha(.40f).setDuration(240).withEndAction { invalidate() }.start()
    }

    init {
        contentDescription = label
        tooltipText = "Drag to scroll"
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        alpha = .40f
        visibility = INVISIBLE
        scroll.isVerticalScrollBarEnabled = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        observed = viewTreeObserver.also {
            it.addOnGlobalLayoutListener(layout)
            it.addOnScrollChangedListener(scrolled)
        }
        (scroll as? ListView)?.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, state: Int) {
                if (state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) highlight()
            }

            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = update()
        })
        update()
    }

    override fun onDetachedFromWindow() {
        observed?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layout)
            it.removeOnScrollChangedListener(scrolled)
        }
        observed = null
        (scroll as? ListView)?.setOnScrollListener(null)
        pointer = MotionEvent.INVALID_POINTER_ID
        removeCallbacks(fade)
        animate().cancel()
        super.onDetachedFromWindow()
    }

    private fun update() {
        val next = when (scroll) {
            is ScrollView -> {
                val viewport = (scroll.height - scroll.paddingTop - scroll.paddingBottom).coerceAtLeast(0)
                val range = ((scroll.getChildAt(0)?.height ?: 0) - viewport).coerceAtLeast(0)
                ScrollPosition(viewport, range, scroll.scrollY.coerceIn(0, range))
            }
            is ListView -> measureList(scroll)
            else -> ScrollPosition()
        }
        if (next != position) {
            if (next.offset != position.offset) highlight()
            position = next
            invalidate()
        }
        visibility = if (next.page > 0 && next.range > 0) VISIBLE else INVISIBLE
    }

    private fun measureList(list: ListView): ScrollPosition {
        val first = list.getChildAt(0) ?: return ScrollPosition()
        val last = list.getChildAt(list.childCount - 1) ?: return ScrollPosition()
        val clippedTop = ((list.paddingTop - first.top) * 100f /
            first.height.coerceAtLeast(1)).coerceIn(0f, 100f)
        val clippedBottom = ((last.bottom - list.height + list.paddingBottom) * 100f /
            last.height.coerceAtLeast(1)).coerceIn(0f, 100f)
        val page = (list.childCount * 100f - clippedTop - clippedBottom).roundToInt().coerceAtLeast(1)
        val range = (list.count * 100 - page).coerceAtLeast(0)
        if (!list.canScrollVertically(-1) && !list.canScrollVertically(1)) return ScrollPosition(page)
        val offset = if (!list.canScrollVertically(1)) range
            else (list.firstVisiblePosition * 100 + clippedTop.roundToInt()).coerceIn(0, range)
        return ScrollPosition(page, range, offset)
    }

    private fun highlight() {
        removeCallbacks(fade)
        if (alpha != 1f) {
            animate().cancel()
            alpha = 1f
            invalidate()
        }
        postDelayed(fade, 650)
    }

    override fun onDraw(canvas: Canvas) {
        if (travel <= 0 || position.range <= 0) return
        val thickness = (if (dragging) 5f else 3.5f) * density
        val onLeft = layoutDirection == LAYOUT_DIRECTION_RTL
        val left = if (onLeft) inset else width - inset - thickness
        paint.color = if (alpha >= .99f || dragging || isFocused) ui.palette.accent else ui.palette.mutedOnBackground
        canvas.drawRoundRect(left, top, left + thickness, top + length, thickness / 2, thickness / 2, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Keep the rest of the right-edge strip available to its underlying row.
                if (travel <= 0 || event.y !in (top - ui.dp(6))..(top + length + ui.dp(6))) return false
                grab = (event.y - top).coerceIn(0f, length)
                dragFraction = position.offset.toFloat() / position.range.coerceAtLeast(1)
                pointer = event.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                if (scroll is ScrollView) scroll.fling(0)
                if (scroll is ListView) scroll.smoothScrollBy(0, 0)
                highlight()
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index >= 0) dragTo(event.getY(index))
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) stopDrag()
            MotionEvent.ACTION_UP -> if (dragging) {
                dragTo(event.y)
                stopDrag()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> stopDrag()
        }
        return true
    }

    private fun dragTo(y: Float) {
        if (travel <= 0) return
        dragFraction = ((y - inset - grab) / travel).coerceIn(0f, 1f)
        seek(callScrollPosition(y - inset - grab, travel, position.range))
        invalidate()
    }

    private fun seek(offset: Int) {
        val target = offset.coerceIn(0, position.range)
        when (scroll) {
            is ScrollView -> scroll.scrollTo(0, target)
            is ListView -> {
                val rowHeight = scroll.getChildAt(0)?.height ?: 0
                val row = if (target > 0 && target == position.range) scroll.count - 1 else target / 100
                if (row >= 0) scroll.setSelectionFromTop(row, -((target % 100) * rowHeight / 100))
            }
        }
    }

    private fun stopDrag() {
        pointer = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)
        highlight()
        invalidate()
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        highlight()
    }

    @Suppress("DEPRECATION")
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, 100f,
            if (position.range == 0) 0f else position.offset * 100f / position.range)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        if (position.offset < position.range) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (position.offset > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
            val requested = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
            if (requested == null || !requested.isFinite() || position.range == 0) false else {
                seek((requested.coerceIn(0f, 100f) * position.range / 100f).roundToInt())
                true
            }
        }
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step(1)
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> step(-1)
        else -> super.performAccessibilityAction(action, arguments)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_DOWN -> step(1)
        KeyEvent.KEYCODE_DPAD_UP -> step(-1)
        else -> super.onKeyDown(keyCode, event)
    }

    private fun step(direction: Int): Boolean {
        if (!scroll.canScrollVertically(direction)) return false
        seek(position.offset + direction * position.page)
        return true
    }
}

internal fun callScrollThumbLength(track: Float, viewport: Int, range: Int, minimum: Int): Float {
    if (track <= 0f) return 0f
    if (range <= 0) return track
    return (track * viewport / (viewport + range)).coerceIn(minimum.toFloat().coerceAtMost(track), track)
}

internal fun callScrollPosition(thumb: Float, travel: Float, range: Int): Int =
    if (travel <= 0f || range <= 0) 0 else ((thumb / travel).coerceIn(0f, 1f) * range).roundToInt()
