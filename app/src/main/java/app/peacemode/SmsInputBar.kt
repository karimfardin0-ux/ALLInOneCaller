package app.peacemode

import android.animation.LayoutTransition
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout

internal enum class ComposerAction(val label: String) {
    MICROPHONE("Voice input"), SMS("Send SMS"), MMS("Send MMS")
}

internal fun composerAction(text: CharSequence, hasAttachment: Boolean): ComposerAction = when {
    hasAttachment -> ComposerAction.MMS
    text.isNotBlank() -> ComposerAction.SMS
    else -> ComposerAction.MICROPHONE
}

internal class SmsInputBar(
    private val ui: PeaceUi, draft: String, showAttachments: () -> Unit, showEmoji: () -> Unit,
    pickPhoto: () -> Unit, schedule: () -> Unit, action: (ComposerAction) -> Unit
) {
    val editor = ui.input(draft, "Message", multiline = true).apply {
        background = null
        minLines = 1
        maxLines = 4
        minimumHeight = ui.dp(44)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        includeFontPadding = false
        setPaddingRelative(ui.dp(2), ui.dp(11), ui.dp(2), ui.dp(11))
        filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
    }
    private val mic = ui.glyph("MIC", ui.palette.onAccent)
    private val send = ui.glyph("SEND", ui.palette.onAccent).apply { alpha = 0f }
    private var selectedAction = ComposerAction.MICROPHONE

    private val circle = FrameLayout(ui.activity).apply {
        background = ui.ripple(ui.palette.accent, 26)
        addView(mic, FrameLayout.LayoutParams(ui.dp(23), ui.dp(23), Gravity.CENTER))
        addView(send, FrameLayout.LayoutParams(ui.dp(23), ui.dp(23), Gravity.CENTER))
        contentDescription = selectedAction.label
        tooltipText = selectedAction.label
        with(ui) { makeButton { action(selectedAction) } }
        onPeaceLongClick {
            if (!isEnabled || selectedAction == ComposerAction.MICROPHONE) false
            else {
                // Consume the gesture, including unsupported attachments, so release never sends.
                schedule()
                true
            }
        }
    }

    val view = ui.row().apply {
        gravity = Gravity.BOTTOM
        addView(ui.row().apply {
            background = ui.shape(ui.palette.raised, 24, ui.palette.line)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(50)
            layoutTransition = LayoutTransition().apply {
                enableTransitionType(LayoutTransition.CHANGING)
                setDuration(140L)
                setAnimateParentHierarchy(false)
            }
            addView(insideIcon("Attachments and message actions", "PLUS", showAttachments))
            addView(editor, ui.weighted())
            addView(insideIcon("Emoji picker", "EMOJI", showEmoji))
            addView(insideIcon("Choose a photo", "GALLERY", pickPhoto))
        }, ui.weighted())
        addView(ui.horizontalSpace(7))
        addView(circle, LinearLayout.LayoutParams(ui.dp(50), ui.dp(50)))
    }

    fun render(next: ComposerAction, enabled: Boolean) {
        if (next != selectedAction) {
            val changedIcon = (next == ComposerAction.MICROPHONE) != (selectedAction == ComposerAction.MICROPHONE)
            selectedAction = next
            circle.contentDescription = if (next == ComposerAction.SMS) "Send SMS, hold to schedule" else next.label
            circle.tooltipText = null
            if (changedIcon) {
                val showMic = next == ComposerAction.MICROPHONE
                fade(mic, if (showMic) 1f else 0f)
                fade(send, if (showMic) 0f else 1f)
            }
        }
        circle.isEnabled = enabled
        circle.alpha = if (enabled) 1f else .45f
    }

    private fun fade(icon: View, opacity: Float) {
        icon.animate().cancel()
        icon.animate().alpha(opacity).setDuration(140L).start()
    }

    private fun insideIcon(label: String, glyph: String, click: () -> Unit) = FrameLayout(ui.activity).apply {
        layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(48))
        clipToOutline = true
        background = ui.ripple(ui.palette.raised, 22)
        contentDescription = label
        tooltipText = label
        addView(ui.glyph(glyph, ui.palette.text), FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER))
        with(ui) { makeButton(click) }
    }
}
