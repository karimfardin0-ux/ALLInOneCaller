package app.peacemode

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout

internal data class SheetAction(
    val label: String,
    val primary: Boolean = false,
    val danger: Boolean = false,
    val run: (Dialog) -> Unit = { it.dismiss() }
)

// This is the actual activity page. Keep the header, weighted history and
// composer in one vertical layout so IME insets are applied exactly once.
internal fun PeaceUi.fullScreenPanel(body: LinearLayout): LinearLayout = body.apply {
    layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
    setBackgroundColor(palette.background)
    isFocusableInTouchMode = true
    isClickable = true
    if (Build.VERSION.SDK_INT >= 30) {
        val leftPadding = paddingLeft
        val topPadding = paddingTop
        val rightPadding = paddingRight
        val bottomPadding = paddingBottom
        setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(leftPadding + safe.left, topPadding + safe.top, rightPadding + safe.right,
                bottomPadding + maxOf(safe.bottom, keyboard.bottom))
            insets
        }
    }
}

internal fun PeaceUi.sheet(
    title: String,
    body: LinearLayout,
    subtitle: String? = null,
    actions: List<SheetAction> = listOf(SheetAction("Done")),
    scrollBody: Boolean = true,
    onDismiss: (() -> Unit)? = null
): Dialog {
    val height = activity.window.decorView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
    val panel = object : LinearLayout(activity) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val maxHeight = (height * .88f).toInt()
            val heightLimit = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                else minOf(maxHeight, MeasureSpec.getSize(heightSpec))
            super.onMeasure(widthSpec,
                MeasureSpec.makeMeasureSpec(heightLimit, if (scrollBody) MeasureSpec.AT_MOST else MeasureSpec.EXACTLY))
        }
    }
    return showBottomSheet(panel, 30, onDismiss) { dialog ->
        panel.addView(headline(title, 27).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrBlank()) panel.addView(text(subtitle, 15, palette.muted).apply {
            setPadding(0, dp(4), 0, 0)
        })
        panel.addView(space(13))
        panel.addView(if (scrollBody) scroll(body) else body,
            LinearLayout.LayoutParams(MATCH_PARENT, if (scrollBody) WRAP_CONTENT else 0, 1f))
        if (actions.isNotEmpty()) {
            panel.addView(space(12))
            panel.addView(rule())
            panel.addView(space(6))
            actions.forEachIndexed { index, action ->
                if (index > 0) panel.addView(space(5))
                panel.addView(button(action.label, action.primary, action.danger) { action.run(dialog) },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }
    }
}

// The transparent window hosts two siblings. Only the lower one has the
// sheet surface. The weighted upper viewport can never resize the keypad.
internal fun PeaceUi.dialPadSheet(body: DialPad, display: View, onDismiss: () -> Unit): Dialog {
    val dialog = sheetDialog()
    val overlay = col().apply {
        gravity = Gravity.BOTTOM
        accessibilityPaneTitle = "Dial pad"
        isFocusableInTouchMode = true
    }
    val upper = FrameLayout(activity).apply {
        setOnClickListener { dialog.dismiss() }
        contentDescription = "Close dial pad"
        addView(display, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }
    val panel = FrameLayout(activity).apply {
        background = sheetBackground()
        addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        // Keep swipe-down dismissal from the panel edge without a visible handle.
        var down = 0f
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> down = event.rawY
                MotionEvent.ACTION_UP -> if (event.rawY - down > dp(72)) dialog.dismiss()
            }
            true
        }
    }
    val host = activity as? MainActivity
    if (host?.addCallToken != null) {
        overlay.addView(button("Active call · Tap to return", primary = true) {
            dialog.dismiss()
            host.returnFromAddCall()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(dp(12), dp(4), dp(12), 0)
        })
    }
    overlay.addView(upper, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    overlay.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    return presentSheet(dialog, overlay, MATCH_PARENT, onDismiss)
}

private fun PeaceUi.sheetDialog() =
    Dialog(activity, if (dark) R.style.Theme_PeaceMode_Dark_Sheet else R.style.Theme_PeaceMode_Sheet)
        .also { Appearance.applyTextTheme(it.context, textStyle) }

private fun PeaceUi.sheetBackground() = GradientDrawable().apply {
    setColor(palette.surface)
    setStroke(dp(1), palette.line)
    val radius = dp(24).toFloat()
    cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
}

private fun PeaceUi.showBottomSheet(
    panel: LinearLayout, handleHeight: Int, onDismiss: (() -> Unit)?, populate: (Dialog) -> Unit
): Dialog {
    val dialog = sheetDialog()
    panel.apply {
        orientation = LinearLayout.VERTICAL
        background = sheetBackground()
        setPadding(dp(20), 0, dp(20), dp(15))
        isFocusableInTouchMode = true
    }

    val handle = FrameLayout(activity).apply {
        addView(View(activity).apply {
            background = shape(palette.mutedOnBackground, 3)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(38), dp(4), Gravity.CENTER))
        contentDescription = "Close bottom sheet"
        makeButton { dialog.dismiss() }
    }
    var startY = 0f
    handle.setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startY = event.rawY; true }
            MotionEvent.ACTION_MOVE -> { panel.translationY = (event.rawY - startY).coerceAtLeast(0f); true }
            MotionEvent.ACTION_UP -> {
                val travel = panel.translationY
                if (travel > dp(72)) dialog.dismiss()
                else if (kotlin.math.abs(event.rawY - startY) < dp(8)) view.performClick()
                else panel.animate().translationY(0f).setDuration(150).start()
                true
            }
            MotionEvent.ACTION_CANCEL -> { panel.animate().translationY(0f).setDuration(150).start(); true }
            else -> false
        }
    }
    panel.addView(handle, LinearLayout.LayoutParams(MATCH_PARENT, dp(handleHeight)))
    populate(dialog)
    return presentSheet(dialog, panel, WRAP_CONTENT, onDismiss)
}

private fun presentSheet(dialog: Dialog, panel: View, height: Int, onDismiss: (() -> Unit)?): Dialog {
    dialog.setContentView(panel)
    dialog.setCanceledOnTouchOutside(true)
    if (onDismiss != null) dialog.setOnDismissListener { onDismiss() }
    val window = requireNotNull(dialog.window)
    window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.setDimAmount(.38f)
    window.setGravity(Gravity.BOTTOM)
    window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    dialog.show()
    window.setGravity(Gravity.BOTTOM)
    window.setLayout(MATCH_PARENT, height)
    panel.requestFocus()
    return dialog
}
