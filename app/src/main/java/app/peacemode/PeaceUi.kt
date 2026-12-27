package app.peacemode

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

// Read the live preference at the gesture, including for cached tabs and a separate call task.
internal fun View.tapFeedback() {
    if (!isEnabled || !isAttachedToWindow) return
    isHapticFeedbackEnabled = PeaceEngine.get(context).store.buttonVibration
    if (isHapticFeedbackEnabled) {
        // Respect Android's touch-feedback settings and hardware support.
        platformOr("Cannot play touch feedback", false) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }
}

internal fun View.onPeaceClick(action: () -> Unit) {
    setOnClickListener { view ->
        view.tapFeedback()
        action()
    }
}

internal fun View.onPeaceLongClick(listener: View.OnLongClickListener) {
    setOnLongClickListener { view ->
        // Android supplies LONG_PRESS after a consumed long click. Never add a second pulse.
        view.isHapticFeedbackEnabled = PeaceEngine.get(view.context).store.buttonVibration
        listener.onLongClick(view)
    }
}

internal class PeaceUi(internal val activity: Activity) {
    val appearance = Appearance.settings(activity)
    val dark = appearance.dark
    val textStyle = appearance.textStyle
    val palette = Appearance.colors(activity, appearance)

    fun dp(value: Int): Int = (activity.resources.displayMetrics.density * value + .5f).toInt()

    fun col(): LinearLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    fun row(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun text(value: String, size: Int, color: Int = palette.text, medium: Boolean = false): TextView =
        TextView(activity).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
            setTextColor(color)
            typeface = if (medium) textStyle.mediumTypeface else textStyle.bodyTypeface
            includeFontPadding = false
            if (size < 20) setLineSpacing(dp(2).toFloat(), 1f)
        }

    fun headline(value: String, size: Int = 31): TextView = text(value, size, medium = true).apply {
        typeface = textStyle.headlineTypeface
        if (textStyle == AppTextStyle.EDITORIAL_SERIF) letterSpacing = -.026f
        isAccessibilityHeading = true
    }

    fun section(value: String): TextView = text(value, 19, medium = true).apply {
        isAccessibilityHeading = true
        setPadding(0, dp(20), 0, dp(10))
    }

    fun note(value: String): TextView = text(value, 14, palette.muted).apply {
        setPadding(0, dp(3), 0, dp(10))
    }

    fun space(height: Int) = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun horizontalSpace(width: Int) = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(dp(width), 1)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun rule() = View(activity).apply {
        setBackgroundColor(palette.line)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun shape(color: Int, radius: Int = 18, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    fun card(padding: Int = 16): LinearLayout = col().apply {
        background = shape(palette.surface, 16, palette.line)
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }

    fun button(
        value: String, primary: Boolean = false, danger: Boolean = false, click: () -> Unit
    ): Button = Button(activity).apply {
        text = value
        isAllCaps = false
        typeface = textStyle.mediumTypeface
        val ink = if (primary) palette.onAccent else palette.text
        val fill = if (primary) palette.accent else palette.raised
        val stroke = if (primary) null else if (danger) palette.accent else palette.line
        val radius = if (primary || danger) 24 else 12
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(palette.muted, ink)))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(14), dp(9), dp(14), dp(9))
        stateListAnimator = null
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(palette.raised, radius, palette.line))
            addState(intArrayOf(), ripple(fill, radius, stroke))
        }
        onPeaceClick(click)
    }

    fun iconButton(name: String, glyph: String, click: () -> Unit): View = row().apply {
        gravity = Gravity.CENTER
        background = ripple(palette.raised, 14, palette.line)
        contentDescription = name
        makeButton(click)
        val icon = Glyph(activity, glyph, palette.text)
        addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    }

    fun compactButton(value: String, primary: Boolean = false, danger: Boolean = false, click: () -> Unit) =
        button(value, primary, danger, click).apply {
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

    fun floatingButton(name: String, icon: String, showLabel: Boolean = false, click: () -> Unit): View = col().apply {
        gravity = Gravity.CENTER
        background = ripple(palette.accent, 50)
        elevation = dp(6).toFloat()
        contentDescription = name
        tooltipText = name
        val size = dp(if (showLabel) 21 else 27)
        addView(glyph(icon, palette.onAccent), LinearLayout.LayoutParams(size, size))
        if (showLabel) {
            addView(space(3))
            addView(text(name, 10, palette.onAccent, true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        makeButton(click)
    }

    fun colorSwatch(color: Int, size: Int = 22) = View(activity).apply {
        background = shape(color, size / 2, palette.line)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun glyph(name: String, color: Int) = Glyph(activity, name, color)

    fun iconTile(name: String, ink: Int = palette.accent, fill: Int = palette.accentSurface, size: Int = 42) =
        row().apply {
            gravity = Gravity.CENTER
            background = shape(fill, 12)
            addView(glyph(name, ink), LinearLayout.LayoutParams(dp(22), dp(22)))
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }

    fun pill(label: String, filled: Boolean = false): TextView =
        text(label, 12, if (filled) palette.onAccent else palette.text, medium = true).apply {
            background = if (filled) shape(palette.accent, 14) else shape(palette.accentSurface, 14, palette.line)
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(5), dp(9), dp(5))
        }

    fun ripple(color: Int, radius: Int = 14, stroke: Int? = null): RippleDrawable {
        val overlay = if (color == palette.accent) palette.rippleOnAccent else palette.ripple
        return RippleDrawable(ColorStateList.valueOf(overlay), shape(color, radius, stroke), shape(Color.WHITE, radius))
    }

    fun View.makeButton(click: () -> Unit) {
        isFocusable = true
        onPeaceClick(click)
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }

    fun weighted() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    fun input(value: String, hint: String, numeric: Boolean = false, multiline: Boolean = false,
              field: EditText = EditText(activity)): EditText =
        field.apply {
            isHapticFeedbackEnabled = PeaceEngine.get(activity).store.buttonVibration
            setText(value)
            this.hint = hint
            setTextColor(palette.text)
            setHintTextColor(palette.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = when {
                numeric -> InputType.TYPE_CLASS_NUMBER
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            }
            if (multiline) {
                minLines = 3
                gravity = Gravity.TOP
            } else setSingleLine()
            typeface = textStyle.bodyTypeface
            setPadding(dp(13), dp(13), dp(13), dp(13))
            background = shape(palette.raised, 10, palette.line)
            minimumHeight = dp(49)
        }

    fun toggle(value: String, current: Boolean, change: ((Boolean) -> Unit)? = null): Switch =
        Switch(activity).apply {
            isHapticFeedbackEnabled = PeaceEngine.get(activity).store.buttonVibration
            text = value
            showText = false
            splitTrack = false
            switchMinWidth = dp(62)
            switchPadding = dp(16)
            trackDrawable = shape(Color.WHITE, 17).apply { setSize(dp(62), dp(34)) }
            thumbDrawable = InsetDrawable(shape(Color.WHITE, 13).apply { setSize(dp(26), dp(26)) }, dp(4))
            trackTintList = switchColors(palette.accent, palette.inactiveTrack, palette.line)
            thumbTintList = switchColors(palette.onAccent, palette.inactiveThumb, palette.mutedOnBackground)
            isChecked = current
            typeface = textStyle.bodyTypeface
            setTextColor(palette.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minimumHeight = dp(52)
            setPaddingRelative(dp(4), dp(4), dp(4), dp(4))
            if (change != null) setOnCheckedChangeListener { _, checked -> change(checked) }
        }

    private fun switchColors(checked: Int, unchecked: Int, disabled: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(disabled, checked, unchecked)
    )

    fun form(): LinearLayout = col().apply {
        isFocusableInTouchMode = true
        requestFocus()
    }

    fun scroll(content: LinearLayout) = ScrollView(activity).apply {
        isFillViewport = false
        isVerticalScrollBarEnabled = false
        addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun attachFastScroller(scrollView: View, bottomInset: Int = 0, label: String = "Fast scroll") =
        FrameLayout(activity).apply {
            addView(scrollView, FrameLayout.LayoutParams(-1, -1))
            addView(FastScroller(this@PeaceUi, scrollView, label), FrameLayout.LayoutParams(dp(24), -1, Gravity.END).apply {
                bottomMargin = dp(bottomInset)
            })
        }
}

internal fun EditText.watchText(change: (String) -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = change(s?.toString().orEmpty())
        override fun afterTextChanged(s: Editable?) = Unit
    })
}

internal class Glyph(context: Context, private val icon: String, tint: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeWidth = 1.7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val length = minOf(width, height).toFloat()
        canvas.save()
        canvas.translate((width - length) / 2, (height - length) / 2)
        canvas.scale(length / 24, length / 24)

        fun shape(vararg points: Float) {
            val path = Path()
            path.moveTo(points[0], points[1])
            for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
            canvas.drawPath(path, paint)
        }
        fun circle(x: Float, y: Float, radius: Float) = canvas.drawCircle(x, y, radius, paint)
        fun line(x: Float, y: Float, x2: Float, y2: Float) = canvas.drawLine(x, y, x2, y2, paint)
        fun box(left: Float, top: Float, right: Float, bottom: Float, r: Float) =
            canvas.drawRoundRect(left, top, right, bottom, r, r, paint)

        when (icon) {
            "MOON" -> {
                val moon = Path().apply {
                    moveTo(19f, 15f)
                    cubicTo(12f, 16f, 8f, 11f, 10f, 4f)
                    cubicTo(4f, 5f, 2f, 12f, 6f, 17f)
                    cubicTo(10f, 22f, 17f, 20f, 19f, 15f)
                }
                canvas.drawPath(moon, paint)
                line(17f, 4f, 17f, 9f)
                line(14.5f, 6.5f, 19.5f, 6.5f)
            }
            "BOOK" -> {
                shape(3f, 5f, 9f, 5f, 12f, 7f, 15f, 5f, 21f, 5f, 21f, 18f, 15f, 18f, 12f, 20f, 9f, 18f, 3f, 18f, 3f, 5f)
                line(12f, 7f, 12f, 20f)
            }
            "BRIEFCASE" -> {
                box(3f, 8f, 21f, 20f, 2f)
                shape(8f, 8f, 8f, 4f, 16f, 4f, 16f, 8f)
                line(4f, 13f, 20f, 13f)
            }
            "LEAF" -> {
                val leaf = Path().apply {
                    moveTo(6f, 17f)
                    cubicTo(3f, 7f, 10f, 5f, 20f, 4f)
                    cubicTo(19f, 16f, 15f, 21f, 6f, 17f)
                }
                canvas.drawPath(leaf, paint)
                line(4f, 21f, 15f, 10f)
            }
            "BOLT" -> shape(13f, 3f, 5f, 13f, 11f, 13f, 10f, 21f, 19f, 10f, 13f, 10f, 13f, 3f)
            "FITNESS" -> {
                line(3f, 12f, 21f, 12f)
                line(6f, 7f, 6f, 17f)
                line(9f, 6f, 9f, 18f)
                line(15f, 6f, 15f, 18f)
                line(18f, 7f, 18f, 17f)
            }
            "TRAVEL" -> shape(3f, 11f, 21f, 4f, 14f, 21f, 11f, 13f, 3f, 11f, 11f, 13f, 21f, 4f)
            "CIRCLE" -> {
                circle(10f, 8f, 3.5f)
                shape(3f, 20f, 3f, 17.5f, 6f, 14f, 14f, 14f, 17f, 17.5f, 17f, 20f)
                canvas.drawArc(13f, 4f, 20f, 11f, -80f, 155f, false, paint)
                shape(19f, 14f, 21f, 17f, 21f, 19f)
            }
            "INBOX" -> {
                shape(3f, 12f, 6f, 5f, 18f, 5f, 21f, 12f, 21f, 20f, 3f, 20f, 3f, 12f, 8f, 12f, 10f, 15f, 14f, 15f, 16f, 12f, 21f, 12f)
            }
            "MESSAGE" -> {
                shape(4f, 4f, 20f, 4f, 20f, 16f, 10f, 16f, 5f, 20f, 5f, 16f, 4f, 16f, 4f, 4f)
                line(8f, 8f, 16f, 8f)
                line(8f, 12f, 14f, 12f)
            }
            "STATS" -> {
                shape(4f, 4f, 4f, 20f, 21f, 20f)
                line(9f, 16f, 9f, 11f)
                line(14f, 16f, 14f, 6f)
                line(19f, 16f, 19f, 9f)
            }
            "CLOCK" -> {
                canvas.drawCircle(12f, 12f, 8.5f, paint)
                line(12f, 7f, 12f, 12f)
                line(12f, 12f, 16f, 14f)
            }
            "SETTINGS" -> {
                circle(12f, 12f, 3f)
                shape(10f, 3f, 14f, 3f, 15f, 6f, 18f, 6f, 21f, 10f, 19f, 12f, 21f, 14f, 18f, 18f, 15f, 18f, 14f, 21f,
                    10f, 21f, 9f, 18f, 6f, 18f, 3f, 14f, 5f, 12f, 3f, 10f, 6f, 6f, 9f, 6f, 10f, 3f)
            }
            "MORE" -> {
                paint.style = Paint.Style.FILL
                for (y in 5..19 step 7) canvas.drawCircle(12f, y.toFloat(), 1.65f, paint)
                paint.style = Paint.Style.STROKE
            }
            "BACK" -> shape(14f, 5f, 7f, 12f, 14f, 19f)
            "CLOSE" -> {
                shape(6f, 6f, 18f, 18f)
                shape(18f, 6f, 6f, 18f)
            }
            "PLUS" -> {
                line(12f, 5f, 12f, 19f)
                line(5f, 12f, 19f, 12f)
            }
            "EMOJI" -> {
                circle(12f, 12f, 8.5f)
                circle(9f, 10f, .4f)
                circle(15f, 10f, .4f)
                canvas.drawArc(8.5f, 11f, 15.5f, 17.5f, 15f, 150f, false, paint)
            }
            "GALLERY" -> {
                box(3.5f, 4.5f, 20.5f, 19.5f, 2.5f)
                circle(9f, 9.5f, 1.1f)
                shape(4f, 16.5f, 8.5f, 13.5f, 11.5f, 16f, 16f, 11.5f, 20f, 15.5f)
            }
            "MIC" -> {
                box(9f, 3f, 15f, 14f, 3f)
                canvas.drawArc(5.5f, 6f, 18.5f, 18.5f, 0f, 180f, false, paint)
                line(12f, 18.5f, 12f, 21f)
                line(9f, 21f, 15f, 21f)
            }
            "SEND" -> {
                paint.style = Paint.Style.FILL
                val arrow = Path().apply {
                    moveTo(4f, 4.5f)
                    lineTo(21f, 12f)
                    lineTo(4f, 19.5f)
                    lineTo(6.5f, 13.4f)
                    lineTo(14f, 12f)
                    lineTo(6.5f, 10.6f)
                    close()
                }
                canvas.drawPath(arrow, paint)
                paint.style = Paint.Style.STROKE
            }
            "SHIELD" -> {
                val shield = Path().apply {
                    moveTo(12f, 2.5f)
                    lineTo(20.5f, 6f)
                    lineTo(20.5f, 11f)
                    cubicTo(20.5f, 16f, 17f, 20f, 12f, 22f)
                    cubicTo(7f, 20f, 3.5f, 16f, 3.5f, 11f)
                    lineTo(3.5f, 6f)
                    close()
                }
                canvas.drawPath(shield, paint)
                shape(8f, 12f, 11f, 15f, 16f, 9f)
            }
            "PHONE" -> {
                val receiver = Path().apply {
                    moveTo(7f, 3f)
                    lineTo(10f, 7f)
                    lineTo(8f, 10f)
                    cubicTo(9f, 13f, 11f, 15f, 14f, 16f)
                    lineTo(17f, 14f)
                    lineTo(21f, 17f)
                    lineTo(20f, 20f)
                    cubicTo(19f, 22f, 12f, 21f, 7f, 16f)
                    cubicTo(2f, 11f, 2f, 5f, 4f, 4f)
                    close()
                }
                canvas.drawPath(receiver, paint)
            }
            "KEYPAD" -> {
                for (y in listOf(5f, 10f, 15f)) for (x in listOf(7f, 12f, 17f)) circle(x, y, .75f)
                circle(12f, 20f, .75f)
            }
            "INCOMING" -> {
                line(18f, 6f, 7f, 17f)
                shape(7f, 9f, 7f, 17f, 15f, 17f)
            }
            "OUTGOING" -> {
                line(6f, 18f, 17f, 7f)
                shape(9f, 7f, 17f, 7f, 17f, 15f)
            }
            "MISSED" -> {
                shape(4f, 9f, 10f, 15f, 20f, 6f)
                shape(13f, 6f, 20f, 6f, 20f, 13f)
                line(5f, 19f, 4f, 9f)
            }
            "SCREENED" -> {
                shape(12f, 3f, 20f, 6f, 20f, 13f, 17f, 17f, 12f, 21f, 7f, 17f, 4f, 13f, 4f, 6f, 12f, 3f)
                line(8f, 12f, 16f, 12f)
            }
            "DELETE" -> {
                shape(3f, 12f, 9f, 6f, 21f, 6f, 21f, 18f, 9f, 18f, 3f, 12f)
                line(12f, 9f, 17f, 15f)
                line(17f, 9f, 12f, 15f)
            }
            else -> shape(12f, 3f, 14.3f, 9.7f, 21f, 12f, 14.3f, 14.3f, 12f, 21f, 9.7f, 14.3f, 3f, 12f, 9.7f, 9.7f, 12f, 3f)
        }
        canvas.restore()
    }
}

internal class TimerRing(context: Context) : View(context) {
    private val palette = Appearance.colors(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = RectF()
    var progress: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val size = minOf(width, height).toFloat()
        val x = width / 2f
        val y = height / 2f
        val radius = size * .44f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * density
        paint.color = palette.line
        canvas.drawCircle(x, y, size * .492f, paint)
        canvas.drawCircle(x, y, size * .399f, paint)
        paint.strokeWidth = 5 * density
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = palette.inactiveTrack
        canvas.drawCircle(x, y, radius, paint)
        bounds.set(x - radius, y - radius, x + radius, y + radius)
        paint.color = palette.accent
        canvas.drawArc(bounds, -90f, 360f * progress, false, paint)
    }
}

internal class TrendChart(
    context: Context, private val series: List<Long>, private val marks: Map<Int, String>
) : View(context) {
    private val palette = Appearance.colors(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scale = resources.displayMetrics.density

    init {
        contentDescription = "Focus time by day in minutes. " +
            series.joinToString(", ") { "%.1f".format(java.util.Locale.ROOT, it / MINUTE.toDouble()) }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onDraw(canvas: Canvas) {
        val bottom = height - 24 * scale
        val top = 18 * scale
        val left = 26 * scale
        val right = width - 5 * scale
        val widthPerDay = (right - left) / series.size
        val maximum = maxOf(30L * MINUTE, series.maxOrNull() ?: 0L)
        paint.strokeWidth = scale
        paint.textSize = 9 * scale
        paint.textAlign = Paint.Align.RIGHT
        for (mark in 0..2) {
            val y = bottom - (bottom - top) * mark / 2
            paint.color = palette.line
            canvas.drawLine(left, y, right, y, paint)
            paint.color = palette.muted
            canvas.drawText((maximum * mark / 2 / MINUTE).toString(), left - 5 * scale, y + 3 * scale, paint)
        }
        series.forEachIndexed { index, duration ->
            val center = left + widthPerDay * (index + .5f)
            val barHeight = ((bottom - top) * duration / maximum).coerceAtLeast(scale)
            val barWidth = minOf(widthPerDay * .62f, 22 * scale)
            paint.color = when {
                duration == 0L -> palette.line
                index == series.lastIndex -> palette.accent
                else -> palette.mutedOnBackground
            }
            canvas.drawRoundRect(center - barWidth / 2, bottom - barHeight, center + barWidth / 2, bottom,
                3 * scale, 3 * scale, paint)
            marks[index]?.let {
                paint.color = palette.muted
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText(it, center, height - 6 * scale, paint)
            }
        }
    }
}
