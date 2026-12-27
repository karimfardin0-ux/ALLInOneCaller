package app.peacemode

import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

internal fun contactBrowser(
    ui: PeaceUi, people: List<PhoneContact>, history: (PhoneContact) -> Unit, call: (PhoneContact) -> Unit
): View {
    val context = ui.activity
    val starts = contactSectionStarts(people)
    val list = ListView(context).apply {
        divider = null
        dividerHeight = 0
        isVerticalScrollBarEnabled = false
        adapter = object : BaseAdapter() {
            override fun getCount() = people.size
            override fun getItem(position: Int) = people[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? ContactBrowserRow) ?: ContactBrowserRow(ui, history, call)
                row.bind(getItem(position))
                return row
            }
        }
    }
    val badge = ui.text("", 30, ui.palette.onAccent, medium = true).apply {
        gravity = Gravity.CENTER
        background = ui.shape(ui.palette.accent, 32)
        elevation = ui.dp(6).toFloat()
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    val rail = AlphabetRail(ui, starts.keys) { letter, dragging ->
        if (letter != null) {
            starts[letter]?.let { list.setSelectionFromTop(it, 0) }
            badge.text = letter.toString()
        }
        badge.visibility = if (dragging && letter != null) View.VISIBLE else View.GONE
    }
    return FrameLayout(context).apply {
        addView(ui.attachFastScroller(list, label = "Fast scroll contacts"),
            FrameLayout.LayoutParams(-1, -1).apply { marginEnd = ui.dp(37) })
        addView(rail, FrameLayout.LayoutParams(ui.dp(29), -1, Gravity.END))
        addView(badge, FrameLayout.LayoutParams(ui.dp(62), ui.dp(62), Gravity.END or Gravity.CENTER_VERTICAL)
            .apply { marginEnd = ui.dp(51) })
    }
}

private class AlphabetRail(
    private val ui: PeaceUi, available: Set<Char>, private val select: (Char?, Boolean) -> Unit
) : LinearLayout(ui.activity) {
    private var touched: Char? = null

    init {
        orientation = VERTICAL
        background = ui.shape(ui.palette.surface, 15, ui.palette.line)
        setPadding(0, ui.dp(4), 0, ui.dp(4))
        CONTACT_ALPHABET.forEach { letter ->
            val hasSection = letter in available
            val label = ui.text(letter.toString(), 10, if (hasSection) ui.palette.accent else ui.palette.muted, true).apply {
                gravity = Gravity.CENTER
                if (hasSection) {
                    contentDescription = if (letter == '#') "Jump to other contacts" else "Jump to contacts starting with $letter"
                    setOnClickListener { select(letter, false) }
                } else importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(label, LayoutParams(-1, 0, 1f))
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = true

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val y = event.y.toInt()
                val index = (0 until childCount).firstOrNull { y < getChildAt(it).bottom } ?: childCount - 1
                val letter = CONTACT_ALPHABET[index]
                if (letter != touched) {
                    touched = letter
                    select(letter, true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                touched = null
                select(null, false)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}

private class ContactBrowserRow(
    ui: PeaceUi, history: (PhoneContact) -> Unit, call: (PhoneContact) -> Unit
) : LinearLayout(ui.activity) {
    private val name = ui.text("", 16, medium = true)
    private val avatar = ContactAvatar(ui, 40)
    private val number = ui.text("", 13, ui.palette.muted)
    private var contact: PhoneContact? = null
    private val callButton = ui.iconButton("Call", "PHONE") { contact?.let(call) }

    init {
        orientation = VERTICAL
        addView(ui.row().apply {
            background = ui.shape(ui.palette.surface, 16, ui.palette.line)
            setPadding(ui.dp(9), ui.dp(7), ui.dp(7), ui.dp(7))
            addView(ui.row().apply {
                addView(avatar)
                addView(ui.horizontalSpace(9))
                addView(ui.col().apply {
                    addView(name)
                    addView(ui.space(3))
                    addView(number)
                }, ui.weighted())
                with(ui) { makeButton { contact?.let(history) } }
            }, ui.weighted())
            addView(ui.horizontalSpace(5))
            addView(callButton)
        })
        addView(ui.space(6))
    }

    fun bind(person: PhoneContact) {
        contact = person
        avatar.bind(person)
        name.text = person.name
        val extra = person.numbers.size - 1
        number.text = person.numbers.first() + if (extra > 0) " · +$extra" else ""
        callButton.contentDescription = "Call ${person.name}"
    }
}
