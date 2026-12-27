package app.peacemode

import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

internal fun PeaceUi.smsPlaceholderChips(input: EditText, limit: Int): HorizontalScrollView =
    HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled = false
        addView(row().apply {
            SMS_PLACEHOLDERS.forEachIndexed { index, token ->
                if (index > 0) addView(horizontalSpace(6))
                addView(pill(token).apply {
                    minimumHeight = dp(44)
            background = ripple(palette.accentSurface, 22, palette.line)
                    contentDescription = "Insert ${token.removeSurrounding("{", "}").replace('_', ' ')}"
                    makeButton {
                        val first = input.selectionStart.takeIf { it >= 0 } ?: input.length()
                        val last = input.selectionEnd.takeIf { it >= 0 } ?: first
                        val start = minOf(first, last)
                        val end = maxOf(first, last)
                        if (input.length() - (end - start) + token.length > limit) {
                            input.error = "Make room for the whole placeholder"
                        } else {
                            input.requestFocus()
                            input.text.replace(start, end, token)
                            input.setSelection(start + token.length)
                            input.error = null
                        }
                    }
                }, LinearLayout.LayoutParams(-2, -2))
            }
        })
    }
