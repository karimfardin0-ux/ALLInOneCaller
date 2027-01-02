package app.peacemode

import android.Manifest
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView

internal class SmsConversations(private val activity: MainActivity) {
    private val ui get() = activity.ui
    private val chat get() = activity.engine.store.chat
    private val identity = PhoneIdentity(activity)
    private val main = Handler(Looper.getMainLooper())
    private var screen: ConversationScreen? = null
    private var loadId = 0
    private var watching = false
    private val reload = Runnable { load() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(reload)
            main.postDelayed(reload, 200L)
        }
    }

    var query = ""

    fun panel(): View = screen?.panel ?: ConversationScreen().also { screen = it }.panel

    fun showOptions() {
        screen?.showOptions()
    }

    fun refresh() {
        if (screen == null) return
        main.removeCallbacks(reload)
        main.post(reload)
    }

    private fun load() {
        val view = screen?.takeIf { it.panel.isAttachedToWindow && !it.deleting } ?: return
        val scheduled = platformOr("Cannot start loading SMS conversations", false) {
            loadThreads(view)
            true
        }
        if (!scheduled) view.showLoadFailure()
    }

    private fun loadThreads(view: ConversationScreen) {
        val request = ++loadId
        val read = activity.hasAccess(Manifest.permission.READ_SMS)
        if (!read) stopObserver()
        if (read && !watching) watching = platformOr("Cannot observe SMS conversations", false) {
            activity.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
            true
        }
        activity.tasks.execute {
            val result = platformOr("Cannot prepare SMS conversations", null) {
                val now = System.currentTimeMillis()
                val normalized = mutableMapOf<String, String>()
                val normalize: (String) -> String = { number -> normalized.getOrPut(number) { identity.key(number) } }
                val provider = if (read) platformOr("Cannot read device SMS conversations", null) {
                    readSmsConversations(activity.contentResolver, normalize, now, chat)
                } else null
                val local = platformOr("Cannot read PeaceMode SMS conversations", null) {
                    chat.conversations().map { RecentSmsThread(it.address, it.key, it.toBubble()) }
                }
                val threads = (local.orEmpty() + provider.orEmpty()).sortedByDescending { it.latest.timestamp }
                    .distinctBy { it.key }
                val directory = contacts(normalize)
                val rows = threads.map { Conversation(it.number, it.key, directory[it.key]?.name, preview(it.latest)) }
                val existing = rows.mapTo(hashSetOf()) { it.key }
                val index = ConversationIndex(rows, directory.values.filterNot { it.key in existing })
                ConversationLoad(index, read && provider == null, local == null)
            }
            activity.runOnUiThread {
                if (screen !== view || request != loadId || view.panel.parent == null || view.deleting ||
                    activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                if (read != activity.hasAccess(Manifest.permission.READ_SMS)) {
                    refresh()
                    return@runOnUiThread
                }
                val shown = result != null && platformOr("Cannot display SMS conversations", false) {
                    view.replace(result, read)
                    true
                }
                if (!shown) view.showLoadFailure()
            }
        }
    }

    private fun contacts(normalize: (String) -> String): Map<String, Conversation> {
        if (!activity.hasAccess(Manifest.permission.READ_CONTACTS)) return emptyMap()
        return platformOr("Cannot find SMS contact names", emptyMap()) {
            buildMap {
                for (person in readPhoneContacts(activity.contentResolver)) {
                    for (number in person.numbers) {
                        val destination = smsPhoneNumber(number)?.takeIf(CallerSms::canSendTo) ?: continue
                        val key = normalize(destination)
                        if (key.isNotBlank()) putIfAbsent(key,
                            Conversation(destination, key, person.name, "New message · $number", existing = false))
                    }
                }
            }
        }
    }

    private fun preview(message: SmsMessage): String {
        val time = activity.formatDate(message.timestamp)
        val content = message.deletedMessageText() ?: message.body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: message.attachment?.name.orEmpty()
        val prefix = when {
            message.status == SmsReplyStatus.SCHEDULED -> "Scheduled: "
            message.status == SmsReplyStatus.DRAFT -> "Draft: "
            message.sent -> "You: "
            else -> ""
        }
        return if (content.isBlank()) time else "$time · $prefix${content.take(100)}"
    }

    private fun stopObserver() {
        main.removeCallbacks(reload)
        if (watching) {
            platformOr("Cannot stop observing SMS conversations", Unit) {
                activity.contentResolver.unregisterContentObserver(observer)
            }
            watching = false
        }
    }

    fun close() {
        loadId++
        screen?.dispose()
        screen = null
        stopObserver()
    }

    fun handleBack(): Boolean {
        val view = screen ?: return false
        return view.cancelSelection() || view.search.clear()
    }

    private inner class ConversationScreen {
        var deleting = false
            private set
        private var selected: MutableSet<String>? = null
        private val adapter = ConversationRows(ui)
        private val lookup = SearchLookup()
        private var index = ConversationIndex()
        private var matched = emptyList<Conversation>()
        private var matchCount = 0
        private var displayedTerm = ""
        val search = BottomSearch(ui, query, "Search messages, contacts or number") {
            query = it
            filter(keepPosition = false)
        }
        private val selectionBar = HistorySelectionBar(ui, ::endSelection, ::toggleAll, ::confirmDelete)
        private val notes = ui.button("My Notes · Note to Self") { activity.notes.show() }
        private val access = ui.col()
        private val empty = ui.note("Loading conversations…")
        private val list = ListView(activity).apply {
            adapter = this@ConversationScreen.adapter
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = ui.dp(6)
            isVerticalScrollBarEnabled = false
            setOnItemClickListener { _, _, position, _ ->
                this@ConversationScreen.adapter.rows.getOrNull(position)?.let(::openOrSelect)
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val item = this@ConversationScreen.adapter.rows.getOrNull(position)
                if (!deleting && item != null && item.existing && displayedTerm == query.trim()) {
                    if (selected == null) selected = linkedSetOf()
                    toggle(item.key)
                }
                true
            }
        }

        val panel = ui.col().apply {
            accessibilityPaneTitle = "SMS conversations"
            addView(ui.col().apply {
                setPadding(ui.dp(16), ui.dp(6), ui.dp(16), 0)
                addView(selectionBar.view)
                addView(notes)
                addView(access)
                addView(ui.space(7))
                addView(empty)
                addView(ui.attachFastScroller(list, label = "Fast scroll SMS conversations"),
                    LinearLayout.LayoutParams(-1, 0, 1f))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(search.view)
        }

        fun dispose() {
            lookup.cancel()
            if (search.field.hasFocus()) search.hideKeyboard()
        }

        private fun filter(keepPosition: Boolean) {
            lookup.cancel()
            val current = index
            val term = query.trim()
            if (term.isEmpty()) {
                display(current.rows, term, keepPosition)
                return
            }
            lookup.submit({ current.search(term, identity::key) }) { rows ->
                if (screen === this && current === index && query.trim() == term && !deleting) {
                    display(rows, term, keepPosition)
                }
            }
        }

        private fun display(rows: List<Conversation>, term: String, keepPosition: Boolean) {
            val first = list.firstVisiblePosition
            val anchor = if (keepPosition) adapter.rows.getOrNull(first)?.key else null
            val offset = list.getChildAt(0)?.top ?: 0
            displayedTerm = term
            matched = rows
            matchCount = if (term.isEmpty()) rows.size else rows.count { it.existing }
            selected?.retainAll(rows.filter { it.existing }.mapTo(mutableSetOf()) { it.key })
            renderSelection()
            val position = if (anchor == null) -1 else adapter.rows.indexOfFirst { it.key == anchor }
            if (position >= 0) list.setSelectionFromTop(position, offset) else list.setSelection(0)
        }

        fun replace(result: ConversationLoad, read: Boolean) {
            index = result.index
            access.removeAllViews()
            if (!read) access.addView(ui.button("Allow message history") { activity.askMessageHistory() })
            if (!activity.hasAccess(Manifest.permission.READ_CONTACTS)) {
                access.addView(ui.button("Allow contacts for search") { activity.askContacts() })
            }
            if (result.deviceFailed) access.addView(ui.note("Android couldn’t load device SMS."))
            if (result.localFailed) access.addView(ui.note("PeaceMode couldn’t load its saved messages."))
            if (result.deviceFailed || result.localFailed) access.addView(ui.button("Retry loading messages") { refresh() })
            filter(keepPosition = true)
        }

        fun showLoadFailure() {
            access.removeAllViews()
            access.addView(ui.note("Couldn’t load SMS conversations."))
            if (!activity.hasAccess(Manifest.permission.READ_SMS)) {
                access.addView(ui.button("Allow message history") { activity.askMessageHistory() })
            }
            access.addView(ui.button("Retry loading messages") { refresh() })
            updateEmpty()
            renderSelection()
        }

        fun showOptions() {
            if (selected != null || deleting) return
            ui.sheet("SMS options", ui.form(), actions = listOf(
                SheetAction("New message") { menu ->
                    menu.dismiss()
                    search.clear()
                    search.focus()
                },
                SheetAction("Select conversations") { menu ->
                    menu.dismiss()
                    if (matchCount > 0 && displayedTerm == query.trim()) {
                        selected = linkedSetOf()
                        renderSelection()
                    }
                },
                SheetAction("Cancel")
            ))
        }

        private fun openOrSelect(row: Conversation) {
            if (deleting || displayedTerm != query.trim()) return
            if (selected != null) {
                if (row.existing) toggle(row.key)
                return
            }
            search.hideKeyboard()
            if (row.existing && !CallerSms.canSendTo(row.number)) activity.showSenderHistory(row.number, row.key)
            else activity.openSms(row.number, row.name)
        }

        private fun toggle(key: String) {
            val keys = selected ?: return
            if (!keys.add(key)) keys.remove(key)
            renderSelection()
        }

        private fun toggleAll() {
            val keys = selected ?: return
            if (keys.size == adapter.rows.size) keys.clear()
            else for (row in adapter.rows) keys.add(row.key)
            renderSelection()
        }

        private fun endSelection() {
            if (deleting) return
            selected = null
            renderSelection()
        }

        fun cancelSelection(): Boolean {
            if (selected == null) return false
            endSelection()
            return true
        }

        private fun renderSelection() {
            val keys = selected
            val selecting = keys != null
            notes.visibility = if (selecting) View.GONE else View.VISIBLE
            access.visibility = notes.visibility
            if (selecting && search.field.hasFocus()) search.hideKeyboard()
            search.field.isEnabled = !selecting
            selectionBar.show(keys?.size, matchCount, deleting)
            adapter.selected = keys
            // New recipients are suggestions, never deletion targets.
            adapter.rows = if (selecting && matchCount != matched.size) matched.filter { it.existing } else matched
            adapter.notifyDataSetChanged()
            updateEmpty()
        }

        private fun updateEmpty() {
            empty.text = if (query.isBlank()) "No SMS conversations yet." else "No matching messages or contacts."
            empty.visibility = if (adapter.rows.isEmpty()) View.VISIBLE else View.GONE
        }

        private fun confirmDelete() {
            val keys = selected?.toSet()?.takeIf { it.isNotEmpty() } ?: return
            val subject = if (keys.size == 1) "1 conversation" else "${keys.size} conversations"
            val body = ui.form().apply {
                addView(ui.note("Remove $subject from PeaceMode, including attached files and scheduled messages."))
            }
            ui.sheet("Delete selected conversations?", body, actions = listOf(
                SheetAction("Delete", danger = true) { confirm ->
                    confirm.dismiss()
                    delete(keys)
                },
                SheetAction("Cancel")
            ))
        }

        private fun delete(keys: Set<String>) {
            if (deleting) return
            lookup.cancel()
            deleting = true
            loadId++
            renderSelection()
            val cutoff = System.currentTimeMillis()
            activity.tasks.execute {
                val deleted = platformOr("Cannot delete the selected SMS conversations", false) {
                    deleteSmsConversations(activity.engine, keys, cutoff)
                    true
                }
                val removedFiles = !deleted || platformOr("Cannot clean deleted chat attachments", false) {
                    chat.cleanDeletedMedia(activity)
                }
                if (deleted) platformOr("Cannot refresh scheduled SMS", Unit) { ScheduledSms.rearm(activity.engine) }
                activity.runOnUiThread {
                    if (screen === this && panel.parent != null) {
                        deleting = false
                        if (deleted) {
                            index = index.copy(rows = index.rows.filterNot { it.key in keys })
                            selected = null
                            display(matched.filterNot { it.key in keys }, displayedTerm, keepPosition = true)
                            refresh()
                            if (!removedFiles) activity.toast("Attachment cleanup will retry.")
                        } else {
                            renderSelection()
                            activity.toast("Couldn’t delete the conversations.")
                            refresh()
                        }
                    }
                    if (deleted) CallerSms.changed()
                }
            }
        }
    }
}

private data class ConversationLoad(val index: ConversationIndex, val deviceFailed: Boolean, val localFailed: Boolean)

private class ConversationRows(private val ui: PeaceUi) : BaseAdapter() {
    var rows = emptyList<Conversation>()
    var selected: Set<String>? = null

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val entry = getItem(position)
        val row = convertView as? ConversationRow ?: ConversationRow(ui)
        row.bind(entry, selected?.contains(entry.key))
        return row
    }
}

private class ConversationRow(private val ui: PeaceUi) : LinearLayout(ui.activity) {
    private val checkbox = CheckBox(ui.activity).apply {
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        buttonTintList = ColorStateList.valueOf(ui.palette.accent)
        background = null
    }
    private val icon = ui.iconTile("MESSAGE", size = 38)
    private val title = ui.text("", 16, medium = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val detail = ui.text("", 13, ui.palette.muted).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        minimumHeight = ui.dp(60)
        setPadding(ui.dp(9), ui.dp(8), ui.dp(12), ui.dp(8))
        addView(checkbox, LayoutParams(ui.dp(38), ui.dp(38)))
        addView(icon)
        addView(ui.horizontalSpace(7))
        addView(ui.col().apply {
            addView(title)
            addView(ui.space(3))
            addView(detail)
        }, ui.weighted())
    }

    fun bind(row: Conversation, checked: Boolean?) {
        val name = row.name ?: row.number
        title.text = name
        detail.text = row.preview
        checkbox.visibility = if (checked == null) View.GONE else View.VISIBLE
        icon.visibility = if (checked == null) View.VISIBLE else View.GONE
        checkbox.isChecked = checked == true
        background = if (checked == true) ui.ripple(ui.palette.accentSurface, 14, ui.palette.accent)
            else ui.ripple(ui.palette.surface, 14, ui.palette.line)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            stateDescription = when (checked) {
                true -> "Selected"
                false -> "Not selected"
                null -> null
            }
        }
    }
}
