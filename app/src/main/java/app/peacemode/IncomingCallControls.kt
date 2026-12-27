package app.peacemode

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.min

// Measure from the finger's starting position, never from the moving drawable.
internal fun acceptsIncomingSlide(up: Float, sideways: Float, height: Int): Boolean =
    height > 0 && up >= height * .38f && abs(sideways) <= height * .30f

internal fun PeaceUi.incomingActions(
    decline: () -> Unit, answer: () -> Unit, reply: () -> Unit
): LinearLayout {
    val compact = activity.resources.configuration.screenHeightDp < 540
    val track = dp(if (compact) 110 else 154)
    fun side(label: String, accept: Boolean, action: () -> Unit) = col().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(SlideTarget(this@incomingActions, accept, label, action), LinearLayout.LayoutParams(-1, track))
        addView(text(label, 15, medium = true).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
    }
    return col().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        isMotionEventSplittingEnabled = false
        addView(row().apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isMotionEventSplittingEnabled = false
            addView(side("Decline", false, decline), weighted())
            addView(side("Answer", true, answer), weighted())
        })
        addView(space(if (compact) 6 else 18))
        addView(button("SMS reply", click = reply).apply {
            background = ripple(palette.raised, 26, palette.line)
            setPadding(dp(30), dp(8), dp(30), dp(8))
        }, LinearLayout.LayoutParams(-2, -2))
    }
}

private class SlideTarget(
    private val ui: PeaceUi, accept: Boolean, label: String, action: () -> Unit
) : View(ui.activity) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrows = Path()
    private val color = if (accept) Color.rgb(18, 161, 91) else Color.rgb(220, 52, 69)
    private val phone = context.getDrawable(if (accept) R.drawable.ic_call_answer else R.drawable.ic_call_end)
        ?.mutate()?.apply { setTint(Color.WHITE) }
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var startX = 0f
    private var startY = 0f
    private var lift = 0f
    private var ready = false
    private var snap: ValueAnimator? = null
    private val radius get() = min(ui.dp(34).toFloat(), min(width * .36f, height * .235f))
    private val centerY get() = height - radius - ui.dp(7)
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1300L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
    }

    init {
        contentDescription = "Slide up to ${label.lowercase()}"
        // TalkBack / keyboard activation remains possible. Raw touch never invokes
        // View.onTouchEvent's tap recognizer, only the completed gesture below.
        with(ui) { makeButton(action) }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && ValueAnimator.areAnimatorsEnabled()) {
            if (!pulse.isStarted) pulse.start()
        } else {
            pulse.cancel()
            reset(false)
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) reset(false)
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        reset(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val r = radius
        val cy = centerY - lift
        val phase = pulse.animatedFraction
        val unit = min(ui.dp(10).toFloat(), height * .067f)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = ui.dp(2).toFloat()
        ink.strokeCap = Paint.Cap.ROUND
        ink.strokeJoin = Paint.Join.ROUND
        ink.color = ui.palette.text
        for (i in 0..2) {
            val y = centerY - r - unit * (1.7f + i + phase * .85f)
            if (y + unit > cy - r) continue
            ink.alpha = (55 + 150 * (1f - abs(phase * 2f - i) * .55f)).toInt().coerceIn(35, 210)
            arrows.rewind()
            arrows.moveTo(cx - unit, y + unit * .65f)
            arrows.lineTo(cx, y)
            arrows.lineTo(cx + unit, y + unit * .65f)
            canvas.drawPath(arrows, ink)
        }
        ink.style = Paint.Style.FILL
        ink.color = color
        if (ready || isFocused) {
            ink.alpha = 68
            canvas.drawCircle(cx, cy, r + ui.dp(5), ink)
            ink.alpha = 255
        }
        canvas.drawCircle(cx, cy, r, ink)
        val half = (r * .51f).toInt()
        canvas.save()
        canvas.translate(cx, cy)
        phone?.setBounds(-half, -half, half, half)
        phone?.draw(canvas)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val dx = event.x - width / 2f
            val dy = event.y - (centerY - lift)
            if (dx * dx + dy * dy > radius * radius) return false
            snap?.cancel()
            pointer = event.getPointerId(0)
            startX = event.x
            startY = event.y
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        if (pointer == MotionEvent.INVALID_POINTER_ID) return false
        if (event.pointerCount != 1 || event.getPointerId(0) != pointer ||
            event.actionMasked !in intArrayOf(MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
            reset(true)
            return true
        }
        val up = startY - event.y
        val side = event.x - startX
        lift = up.coerceIn(0f, (centerY - radius - ui.dp(5)).coerceAtLeast(0f))
        ready = acceptsIncomingSlide(up, side, height)
        invalidate()
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val commit = ready
            reset(true)
            if (commit) performClick()
        }
        return true
    }

    private fun reset(animate: Boolean) {
        if (pointer != MotionEvent.INVALID_POINTER_ID) parent?.requestDisallowInterceptTouchEvent(false)
        pointer = MotionEvent.INVALID_POINTER_ID
        ready = false
        snap?.cancel()
        if (animate && lift > 0f) {
            snap = ValueAnimator.ofFloat(lift, 0f).apply {
                duration = 175L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    lift = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            lift = 0f
            invalidate()
        }
    }
}
