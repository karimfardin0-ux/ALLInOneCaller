package app.peacemode

import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView

internal data class Conversation(
    val number: String, val key: String, val name: String?, val preview: String,
    val existing: Boolean = true
)

internal data class ConversationIndex(
    val rows: List<Conversation> = emptyList(),
    val contacts: List<Conversation> = emptyList()
) {
    fun search(term: String, normalize: (String) -> String): List<Conversation> {
        if (term.isBlank()) return rows
        val number = smsPhoneNumber(term)?.takeIf { it.removePrefix("+").length <= 15 }
        val exact = number?.let(normalize)?.takeIf(String::isNotBlank)
        val matches = ArrayList<Conversation>()
        var exactRow: Conversation? = null
        for (row in rows) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            if (row.key == exact) exactRow = row
            else if (phoneSearchMatches(term, row.name, row.number) ||
                row.number.contains(term, ignoreCase = true) || row.preview.contains(term, ignoreCase = true)) {
                matches.add(row)
            }
        }
        for (person in contacts) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            if (person.key == exact) exactRow = person
            else if (phoneSearchMatches(term, person.name, person.number)) matches.add(person)
        }
        if (exact != null) {
            matches.add(0, exactRow ?: Conversation(number, exact, null, "New message", existing = false))
        }
        return matches
    }
}

/** Non-dialable SMS senders can be read, but must never turn into a send destination. */
internal fun MainActivity.showSenderHistory(sender: String, key: String) {
    val status = ui.note("Loading messages…")
    val body = ui.col().apply { addView(status) }
    val dialog = ui.sheet(sender, body, subtitle = "Read-only messages", scrollBody = false)
    tasks.execute {
        val messages = platformOr("Cannot load sender history", null) {
            readRecentSms(contentResolver, key, PhoneIdentity(this)::key, System.currentTimeMillis(),
                engine.store.chat)
        }
        runOnUiThread {
            if (!dialog.isShowing || isDestroyed || isFinishing) return@runOnUiThread
            if (messages.isNullOrEmpty()) {
                status.text = if (messages == null) "Unable to read messages." else "No messages."
                return@runOnUiThread
            }
            body.removeAllViews()
            val list = ListView(this).apply {
                divider = null
                dividerHeight = ui.dp(8)
                adapter = object : BaseAdapter() {
                    override fun getCount() = messages.size
                    override fun getItem(position: Int) = messages[position]
                    override fun getItemId(position: Int) = position.toLong()
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val sms = getItem(position)
                        return ui.card(12).apply {
                            addView(ui.note(formatDate(sms.timestamp)))
                            addView(ui.text(sms.body, 16).apply { setTextIsSelectable(true) })
                        }
                    }
                }
                setSelection(messages.lastIndex)
            }
            body.addView(list, LinearLayout.LayoutParams(-1, -1))
        }
    }
}
