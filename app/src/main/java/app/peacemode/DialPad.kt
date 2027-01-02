package app.peacemode

import android.app.Dialog
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.content.ClipboardManager
import android.widget.FrameLayout
import kotlin.math.roundToInt

// Scale the portrait keypad from the stock 932 px wide layout. The readout and
// contact results have their own viewport, so text cannot move any of these rows.
internal data class DialPadSize(val grip: Int, val key: Int, val control: Int, val footer: Int) {
    val height get() = grip + 4 * key + control + footer
}

internal fun dialReadoutHeight(upper: Int, dp: (Int) -> Int): Int =
    minOf(dp(112), maxOf(dp(64), upper / 3), upper - minOf(dp(48), upper / 2))

internal fun dialPadSize(width: Int, available: Int, dp: (Int) -> Int): DialPadSize {
    val room = (available - minOf(dp(106), available * 2 / 7)).coerceAtLeast(0)
    val target = minOf((minOf(width, dp(420)) * 1010f / 932f).roundToInt(), room)
    val touch = dp(48)
    if (target < 6 * touch + dp(14)) {
        // On short windows the tabs are already available behind the sheet.
        val key = minOf(dp(58), room / 5)
        return DialPadSize(0, key, key, 0)
    }
    val grip = minOf((target * 76f / 1010).roundToInt(), target - 6 * touch)
    val control = maxOf(touch, (target * 122f / 1010).roundToInt())
    val key = maxOf(touch, (target * 151f / 1010).roundToInt())
    return DialPadSize(grip, key, control, (target - grip - control - 4 * key).coerceAtLeast(0))
}

internal fun dialDeleteFrom(length: Int, clearAll: Boolean) =
    if (clearAll) 0 else (length - 1).coerceAtLeast(0)

private const val MAX_MATCHES = 4
private const val MAX_DIGITS = 40

/** Accept one formatted number, never silently join lines, truncate, or dial pasted content. */
internal fun pastedDialNumber(raw: CharSequence?): String? {
    if (raw == null || raw.length > 256) return null
    val text = raw.toString().trim()
    val value = if (text.startsWith("tel:", ignoreCase = true)) text.drop(4) else text
    val digits = StringBuilder()
    for (c in value) {
        when {
            c.isDigit() -> digits.append(c.digitToInt())
            (c == '+' || c == '＋') && digits.isEmpty() -> digits.append('+')
            c == '*' || c == '#' -> digits.append(c)
            c in " ().-\u00a0\u2007\u2009\u202f\u2010\u2011\u2012\u2013\u2014\u2212\u200e\u200f\u200b" -> Unit
            else -> return null
        }
        if (digits.length > MAX_DIGITS) return null
    }
    return digits.toString().takeIf { it.any(Char::isDigit) }
}

internal fun dialPadMatches(contacts: List<PhoneContact>, query: String): List<Pair<String, String>> {
    if (query.isBlank()) return emptyList()
    val matches = mutableListOf<Pair<String, String>>()
    for (person in contacts) {
        if (Thread.currentThread().isInterrupted) return emptyList()
        val value = person.numbers.firstOrNull { phoneSearchMatches(query, person.name, it) } ?: continue
        matches.add(person.name to value)
        if (matches.size == MAX_MATCHES) break
    }
    return matches
}

internal fun dialSuggestionNumber(
    matches: List<Pair<String, String>>, index: Int, shown: Int, current: Int
): String? = if (shown == current) matches.getOrNull(index)?.second else null

internal class DialPad(
    private val ui: PeaceUi,
    prefill: String,
    private val contactsEnabled: Boolean,
    private val accounts: List<DialAccount>,
    private val browsingContacts: Boolean,
    private val selectContacts: (Boolean) -> Unit,
    private val adding: Boolean,
    private val call: (String, DialAccount?) -> Unit
) : LinearLayout(ui.activity) {
    private var dialog: Dialog? = null
    private var submitted = false
    private var contacts = emptyList<PhoneContact>()
    private val lookup = SearchLookup()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener { updatePaste() }
    private var generation = 0
    private var shownGeneration = 0
    private var displayed = emptyList<Pair<String, String>>()
    private val number = ui.input(prefill.take(MAX_DIGITS), "").apply {
        inputType = InputType.TYPE_CLASS_PHONE
        setSingleLine()
        setHorizontallyScrolling(true)
        showSoftInputOnFocus = false
        filters = arrayOf(InputFilter.LengthFilter(MAX_DIGITS))
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        textDirection = View.TEXT_DIRECTION_LTR
        typeface = ui.textStyle.mediumTypeface
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        background = null
        isCursorVisible = false
        includeFontPadding = false
        setSelection(length())
        isFocusableInTouchMode = false
        isFocusable = false
        onPeaceClick { dial(text.toString()) }
        onPeaceLongClick {
            val value = text.toString().trim()
            val menu = android.widget.PopupMenu(context, this)
            if (!adding && value.any(Char::isDigit) && '*' !in value && '#' !in value) {
                menu.menu.add("Edit contact photo").setOnMenuItemClickListener { editContactPhoto(value); true }
            }
            if (value.isNotEmpty()) {
                menu.menu.add("Copy").setOnMenuItemClickListener {
                    clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Number", value))
                    true
                }
            }
            if (clipboardNumber() != null) {
                menu.menu.add("Paste").setOnMenuItemClickListener { pasteNumber(); true }
            }
            if (menu.menu.size() != 0) menu.show()
            else Toast.makeText(context, "Copy a phone number to paste it here", Toast.LENGTH_SHORT).show()
            true
        }
    }

    private val paste = ui.button("Paste") { pasteNumber() }.apply {
        visibility = GONE
        background = ui.ripple(ui.palette.raised, 24, ui.palette.line)
        setPadding(ui.dp(4), 0, ui.dp(4), 0)
        fitLabel(14)
    }

    private fun clipboardNumber(): String? = try {
        val clip = clipboard?.primaryClip
        if (clip == null || clip.itemCount != 1) null else pastedDialNumber(clip.getItemAt(0).text)
    } catch (_: RuntimeException) {
        null
    }

    private fun pasteNumber() {
        val value = clipboardNumber() ?: run { updatePaste(); return }
        number.setText(value)
        number.setSelection(number.length())
    }

    private fun updatePaste() {
        if (!hasWindowFocus() || dialog?.isShowing != true) return
        val visible = clipboardNumber() != null
        paste.visibility = if (visible) VISIBLE else GONE
        val inset = ui.dp(if (visible) 82 else 16)
        number.setPadding(inset, 0, inset, 0)
        updateDisplay()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) updatePaste()
    }

    private val backspace = ui.iconButton("Delete last digit, hold to clear number", "DELETE") {
        deleteDigits(clearAll = false)
    }.apply {
        background = ui.ripple(ui.palette.surface, 24)
        onPeaceLongClick {
            deleteDigits(clearAll = true)
            true
        }
    }

    private val suggestions = ui.col()
    private fun editContactPhoto(value: String) {
        val identity = PhoneIdentity(ui.activity)
        val match = displayed.firstOrNull { identity.matches(value, it.second) }
        val person = match?.let { (name, phone) ->
            contacts.firstOrNull { it.name == name && phone in it.numbers }
        } ?: PhoneContact(value, listOf(value))
        ContactPhotoActivity.open(ui.activity, person)
    }

    private fun dial(raw: String, account: DialAccount? = null) {
        if (submitted || dialog?.isShowing != true) return
        val value = raw.trim()
        if (value.none(Char::isDigit)) {
            Toast.makeText(ui.activity, "Enter a phone number", Toast.LENGTH_SHORT).show()
            return
        }
        submitted = true
        dismiss()
        call(value, account)
    }

    private val results = ui.scroll(suggestions).apply {
        isVerticalScrollBarEnabled = true
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        visibility = GONE
    }

    private val readoutPane = object : LinearLayout(ui.activity) {
        init {
            orientation = VERTICAL
            addView(FrameLayout(ui.activity).apply {
                addView(number, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(paste, FrameLayout.LayoutParams(ui.dp(66), ui.dp(48), Gravity.CENTER_VERTICAL or Gravity.END)
                    .apply { marginEnd = ui.dp(10) })
            }, LayoutParams(MATCH_PARENT, 0))
            addView(results, LayoutParams(MATCH_PARENT, 0, 1f))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val top = dialReadoutHeight(MeasureSpec.getSize(heightMeasureSpec), ui::dp)
            getChildAt(0).layoutParams.height = top
            fitNumber(MeasureSpec.getSize(widthMeasureSpec), top)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    // Fit ordinary numbers across the full screen. Longer pasted strings keep
    // a readable minimum size and scroll horizontally to the newest digit.
    private fun fitNumber(width: Int, height: Int) {
        val available = width - number.paddingLeft - number.paddingRight
        if (available <= 0 || height <= 0) return
        val preferred = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 32f, resources.displayMetrics)
        val max = minOf(preferred, ui.dp(36).toFloat(), height * .68f)
        val measured = number.paint.measureText(number.text.toString())
        val fit = if (measured > 0f) number.textSize * available / measured else max
        val size = minOf(max, fit.coerceAtLeast(ui.dp(18).toFloat()))
        if (kotlin.math.abs(number.textSize - size) > .5f) {
            number.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        }
    }

    private fun updateDisplay() {
        val filled = number.length() > 0
        readoutPane.setBackgroundColor(if (filled || paste.visibility == VISIBLE) ui.palette.background else Color.TRANSPARENT)
        number.contentDescription = if (filled) "Call ${number.text}" else "Dial a number"
        backspace.isEnabled = filled
        backspace.alpha = if (filled) 1f else .35f
        fitNumber(number.width, number.height)
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.BOTTOM
        // Reuse rows and ignore taps on stale results during an asynchronous search.
        repeat(MAX_MATCHES) { index ->
            suggestions.addView(ui.col().apply {
                background = ui.ripple(ui.palette.background, 0)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(18), ui.dp(9), ui.dp(18), ui.dp(9))
                minimumHeight = ui.dp(62)
                addView(ui.text("", 17, medium = true).apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(ui.text("", 14, ui.palette.mutedOnBackground).apply {
                    setSingleLine()
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, ui.dp(3), 0, 0)
                })
                with(ui) {
                    makeButton {
                        dialSuggestionNumber(displayed, index, shownGeneration, generation)?.let { dial(it) }
                    }
                }
            })
        }
        suggestions.setBackgroundColor(ui.palette.line)
        for (i in 1 until MAX_MATCHES) {
            (suggestions.getChildAt(i).layoutParams as LayoutParams).topMargin = ui.dp(1)
        }
        addView(ui.col().apply {
            gravity = Gravity.CENTER
            addView(View(context).apply { background = ui.shape(ui.palette.line, 3) },
                LayoutParams(ui.dp(36), ui.dp(4)))
        })
        val labels = listOf("1\n ", "2\nABC", "3\nDEF", "4\nGHI", "5\nJKL", "6\nMNO",
            "7\nPQRS", "8\nTUV", "9\nWXYZ", "*\n ", "0\n+", "#\n ")
        labels.chunked(3).forEach { keys ->
            addView(ui.row().apply {
                setPadding(ui.dp(17), 0, ui.dp(17), 0)
                keys.forEach { label ->
                    addView(keyButton(label), ui.weighted().apply {
                        height = MATCH_PARENT
                    })
                }
            })
        }
        addView(ui.row().apply {
            setPadding(ui.dp(18), 0, ui.dp(18), 0)
            addView(ui.iconButton("Hide keypad", "KEYPAD") { dismiss() }.apply {
                background = ui.ripple(ui.palette.surface, 24)
            }, LayoutParams(ui.dp(48), MATCH_PARENT))
            val choices = if (accounts.size == 2 || adding) accounts else listOf(null)
            choices.forEach { account ->
                addView(callButton(account), ui.weighted().apply {
                    height = MATCH_PARENT
                    marginStart = ui.dp(5)
                    marginEnd = ui.dp(5)
                })
            }
            addView(backspace, LayoutParams(ui.dp(48), MATCH_PARENT))
        })
        addView(ui.row().apply {
            addView(shortcut("Calls", "PHONE", false), ui.weighted().apply { height = MATCH_PARENT })
            addView(shortcut("Contacts", "CIRCLE", true), ui.weighted().apply { height = MATCH_PARENT })
        })
        number.watchText {
            updateDisplay()
            refreshMatches()
        }
        updateDisplay()
    }

    private fun callButton(account: DialAccount?) = ui.row().apply {
        gravity = Gravity.CENTER
        contentDescription = account?.let { "Call using ${it.label}" } ?: "Call"
        val pill = ui.row().apply {
            gravity = Gravity.CENTER
            background = ui.ripple(ui.palette.accent, 32)
            setPadding(ui.dp(7), 0, ui.dp(7), 0)
            addView(ui.glyph("PHONE", ui.palette.onAccent), LayoutParams(ui.dp(18), ui.dp(18)))
            addView(ui.horizontalSpace(4))
            val title = account?.label?.replace(" · ", " ") ?: "Call"
            addView(ui.text(title, 15, ui.palette.onAccent, true).apply {
                gravity = Gravity.CENTER
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                fitLabel(if (account == null) 16 else 13)
                setHorizontallyScrolling(false)
            }, LayoutParams(LayoutParams.WRAP_CONTENT, MATCH_PARENT))
        }
        addView(pill, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        with(ui) {
            makeButton { dial(number.text.toString(), account) }
        }
    }

    private fun shortcut(title: String, icon: String, contacts: Boolean) = ui.col().apply {
        gravity = Gravity.CENTER
        val ink = if (contacts == browsingContacts) ui.palette.text else ui.palette.muted
        isSelected = contacts == browsingContacts
        contentDescription = title
        background = ui.ripple(ui.palette.surface, 16)
        addView(ui.glyph(icon, ink), LayoutParams(ui.dp(23), ui.dp(23)))
        addView(ui.space(4))
        addView(ui.text(title, 12, ink, true).apply { gravity = Gravity.CENTER; setSingleLine() })
        with(ui) { makeButton { dismiss(); selectContacts(contacts) } }
    }

    private fun deleteDigits(clearAll: Boolean) {
        val end = number.length()
        if (end == 0) return
        number.text.delete(dialDeleteFrom(end, clearAll), end)
        number.setSelection(number.length())
    }

    private fun TextView.fitLabel(maxSp: Int) {
        includeFontPadding = false
        val maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxSp.toFloat(), resources.displayMetrics)
        setAutoSizeTextTypeUniformWithConfiguration(ui.dp(11), maxOf(ui.dp(12), maxPx.toInt()),
            maxOf(1, ui.dp(1)), TypedValue.COMPLEX_UNIT_PX)
    }

    private fun keyButton(label: String) = ui.button(label) {
        number.append(label.take(1))
        number.setSelection(number.length())
    }.apply {
        gravity = Gravity.CENTER
        background = ui.ripple(ui.palette.surface, 32)
        maxLines = 2
        setPadding(ui.dp(3), ui.dp(2), ui.dp(3), ui.dp(2))
        if (label.length > 1) {
            text = SpannableString(label).apply {
                setSpan(RelativeSizeSpan(.37f), 2, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(ui.palette.muted), 2, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        fitLabel(29)
        if (label.startsWith("0")) {
            contentDescription = "0, long press for plus"
            onPeaceLongClick {
                if (number.length() == 0) number.append("+")
                true
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED)
            resources.displayMetrics.heightPixels else MeasureSpec.getSize(heightMeasureSpec)
        val size = dialPadSize(MeasureSpec.getSize(widthMeasureSpec), available, ui::dp)
        val heights = intArrayOf(size.grip, size.key, size.key, size.key, size.key, size.control, size.footer)
        for (i in heights.indices) {
            val child = getChildAt(i)
            child.visibility = if (heights[i] == 0) GONE else VISIBLE
            child.layoutParams.width = MATCH_PARENT
            child.layoutParams.height = heights[i]
        }
        // Keep the whole row touchable while matching the slightly inset SIM pills.
        val actions = getChildAt(5) as LinearLayout
        val inset = size.control * 9 / 122
        for (i in 1 until actions.childCount - 1) {
            actions.getChildAt(i).setPadding(0, inset, 0, inset)
        }
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(size.height, MeasureSpec.EXACTLY))
    }

    fun show(initial: List<PhoneContact>, onDismiss: () -> Unit) {
        submitted = false
        dialog = ui.dialPadSheet(this, readoutPane) {
            generation++
            lookup.cancel()
            clipboard?.removePrimaryClipChangedListener(clipboardListener)
            dialog = null
            onDismiss()
        }
        clipboard?.addPrimaryClipChangedListener(clipboardListener)
        updatePaste()
        updateContacts(initial)
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    fun updateContacts(updated: List<PhoneContact>) {
        contacts = if (contactsEnabled) updated else emptyList()
        refreshMatches()
    }

    private fun refreshMatches() {
        val request = ++generation
        lookup.cancel()
        val query = number.text.toString()
        if (dialog?.isShowing != true) return
        results.visibility = GONE
        displayed = emptyList()
        val current = contacts
        if (query.isBlank() || current.isEmpty()) return
        lookup.submit({ dialPadMatches(current, query) }) { matches ->
            if (request == generation && dialog?.isShowing == true) showMatches(matches)
        }
    }

    private fun showMatches(matches: List<Pair<String, String>>) {
        shownGeneration = generation
        results.scrollTo(0, 0)
        results.visibility = if (matches.isNotEmpty()) VISIBLE else GONE
        displayed = matches
        repeat(MAX_MATCHES) { index ->
            val row = suggestions.getChildAt(index) as LinearLayout
            val match = matches.getOrNull(index)
            (row.getChildAt(0) as TextView).text = match?.first.orEmpty()
            (row.getChildAt(1) as TextView).text = match?.second.orEmpty()
            row.contentDescription = match?.let { (name, value) -> "$name, $value" }
            row.visibility = if (match == null) GONE else VISIBLE
        }
    }
}
