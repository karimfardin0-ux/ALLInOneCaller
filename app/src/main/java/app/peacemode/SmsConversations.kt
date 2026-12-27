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

    fun show(newMessage: () -> Unit): Boolean {
        val opened = platformOr("Cannot mount the SMS conversation list", false) {
            close()
            val view = ConversationScreen(newMessage)
            screen = view
            if (!activity.attachSmsScreen(view.panel)) return@platformOr false
            load()
            true
        }
        if (!opened) close()
        return opened
    }

    fun refresh() {
        if (screen == null) return
        main.removeCallbacks(reload)
        main.post(reload)
    }

    private fun load() {
        val view = screen?.takeIf { it.panel.parent != null && !it.deleting } ?: return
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
                val names = contactNames(threads.mapTo(mutableSetOf()) { it.key }, normalize)
                val rows = threads.map { Conversation(it, names[it.key], preview(it.latest)) }
                ConversationLoad(rows, read && provider == null, local == null)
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

    private fun contactNames(keys: Set<String>, normalize: (String) -> String): Map<String, String> {
        if (keys.isEmpty() || !activity.hasAccess(Manifest.permission.READ_CONTACTS)) return emptyMap()
        return platformOr("Cannot find SMS contact names", emptyMap()) {
            buildMap {
                for (person in readPhoneContacts(activity.contentResolver)) {
                    for (number in person.numbers) {
                        val key = normalize(number)
                        if (key in keys) putIfAbsent(key, person.name)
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
        val previous = screen
        screen = null
        stopObserver()
        if (previous != null) activity.detachSmsScreen(previous.panel)
    }

    fun handleBack(): Boolean {
        val view = screen ?: return false
        if (!view.cancelSelection()) close()
        return true
    }

    private inner class ConversationScreen(private val newMessage: () -> Unit) {
        var deleting = false
            private set
        private var selected: MutableSet<String>? = null
        private val adapter = ConversationRows(ui)
        private val header = ui.row().apply {
            addView(ui.iconButton("Back to Inbox", "BACK") { close() })
            addView(ui.horizontalSpace(9))
            addView(ui.headline("SMS", 24), ui.weighted())
            addView(ui.iconButton("SMS options", "MORE", ::showOptions))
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
                if (!deleting && item != null) {
                    if (selected == null) selected = linkedSetOf()
                    toggle(item.thread.key)
                }
                true
            }
        }

        val panel = ui.fullScreenPanel(ui.col().apply {
            accessibilityPaneTitle = "SMS conversations"
            setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
            addView(header)
            addView(selectionBar.view)
            addView(ui.space(7))
            addView(notes)
            addView(access)
            addView(ui.space(7))
            addView(empty)
            addView(ui.attachFastScroller(list, label = "Fast scroll SMS conversations"), LinearLayout.LayoutParams(-1, 0, 1f))
        })

        fun replace(result: ConversationLoad, read: Boolean) {
            val rows = result.rows
            var restorePosition = -1
            var offset = 0
            if (adapter.rows != rows) {
                val first = list.firstVisiblePosition
                val anchor = adapter.rows.getOrNull(first)?.thread?.key
                offset = list.getChildAt(0)?.top ?: 0
                adapter.rows = rows
                selected?.retainAll(rows.mapTo(mutableSetOf()) { it.thread.key })
                restorePosition = rows.indexOfFirst { it.thread.key == anchor }
            }
            access.removeAllViews()
            if (!read) access.addView(ui.button("Allow message history") { activity.askMessageHistory() })
            if (result.deviceFailed) access.addView(ui.note("Android couldn’t load device SMS."))
            if (result.localFailed) access.addView(ui.note("PeaceMode couldn’t load its saved messages."))
            if (result.deviceFailed || result.localFailed) access.addView(ui.button("Retry loading messages") { refresh() })
            updateEmpty()
            renderSelection()
            if (restorePosition >= 0) list.setSelectionFromTop(restorePosition, offset)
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

        private fun showOptions() {
            ui.sheet("SMS options", ui.form(), actions = listOf(
                SheetAction("New message") { menu ->
                    menu.dismiss()
                    close()
                    newMessage()
                },
                SheetAction("Select conversations") { menu ->
                    menu.dismiss()
                    if (adapter.rows.isNotEmpty()) {
                        selected = linkedSetOf()
                        renderSelection()
                    }
                },
                SheetAction("Cancel")
            ))
        }

        private fun openOrSelect(row: Conversation) {
            if (deleting) return
            if (selected == null) activity.openSms(row.thread.number, row.name)
            else toggle(row.thread.key)
        }

        private fun toggle(key: String) {
            val keys = selected ?: return
            if (!keys.add(key)) keys.remove(key)
            renderSelection()
        }

        private fun toggleAll() {
            val keys = selected ?: return
            if (keys.size == adapter.rows.size) keys.clear()
            else for (row in adapter.rows) keys.add(row.thread.key)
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
            header.visibility = if (selecting) View.GONE else View.VISIBLE
            notes.visibility = header.visibility
            access.visibility = header.visibility
            selectionBar.show(keys?.size, adapter.rows.size, deleting)
            adapter.selected = keys
            adapter.notifyDataSetChanged()
        }

        private fun updateEmpty() {
            empty.text = "No SMS conversations yet."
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
                            adapter.rows = adapter.rows.filterNot { it.thread.key in keys }
                            updateEmpty()
                            endSelection()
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

private data class ConversationLoad(val rows: List<Conversation>, val deviceFailed: Boolean, val localFailed: Boolean)

private data class Conversation(val thread: RecentSmsThread, val name: String?, val preview: String)

private class ConversationRows(private val ui: PeaceUi) : BaseAdapter() {
    var rows = emptyList<Conversation>()
    var selected: Set<String>? = null

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val entry = getItem(position)
        val row = convertView as? ConversationRow ?: ConversationRow(ui)
        row.bind(entry, selected?.contains(entry.thread.key))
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
        val name = row.name ?: row.thread.number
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
