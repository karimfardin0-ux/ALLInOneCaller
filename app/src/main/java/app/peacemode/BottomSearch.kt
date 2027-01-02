package app.peacemode

import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** Only the result list waits. Editing, clearing and focus changes stay synchronous. */
internal class SearchLookup {
    private var pending: Job? = null

    fun cancel() {
        pending?.cancel()
        pending = null
    }

    fun <T> submit(find: () -> T, show: (T) -> Unit) {
        cancel()
        pending = CoroutineScope(Dispatchers.Main.immediate).launch {
            delay(130L)
            val result = runInterruptible(Dispatchers.Default) { find() }
            show(result)
        }
    }
}

/** A sibling of the scrolling list. MainActivity applies the IME inset once to the page. */
internal class BottomSearch(
    ui: PeaceUi, initial: String, hint: String, changed: (String) -> Unit
) {
    private val keyboard = ui.activity.getSystemService(InputMethodManager::class.java)
    val field: EditText = object : EditText(ui.activity) {
        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && hasFocus()) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) this@BottomSearch.clear()
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }
    }
    private val reset = ui.iconButton("Clear search", "CLOSE") { clear() }.apply {
        background = ui.ripple(ui.palette.raised, 24)
    }
    val view = FrameLayout(ui.activity).apply {
        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8))
        ui.input(initial, hint, field = field).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = ui.shape(ui.palette.raised, 26, ui.palette.line)
            setPaddingRelative(ui.dp(18), 0, ui.dp(52), 0)
            setSelection(length())
            showSoftInputOnFocus = true
            setOnClickListener { focus() }
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard()
                    true
                } else false
            }
            onFocusChangeListener = View.OnFocusChangeListener { _, _ -> updateReset() }
            watchText {
                updateReset()
                changed(it)
            }
        }
        addView(field, FrameLayout.LayoutParams(-1, ui.dp(52)))
        addView(reset, FrameLayout.LayoutParams(ui.dp(48), ui.dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { marginEnd = ui.dp(2) })
        updateReset()
    }

    private fun updateReset() {
        reset.visibility = if (field.hasFocus() || field.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    fun focus() {
        field.requestFocus()
        field.post {
            if (field.isAttachedToWindow && field.hasFocus()) {
                keyboard?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    fun hideKeyboard() {
        field.clearFocus()
        keyboard?.hideSoftInputFromWindow(field.windowToken, 0)
    }

    fun clear(onlyFocused: Boolean = false): Boolean {
        if (!field.isAttachedToWindow || !field.isEnabled ||
            !field.hasFocus() && (onlyFocused || field.text.isEmpty())) return false
        if (field.text.isNotEmpty()) field.text.clear()
        hideKeyboard()
        return true
    }
}
