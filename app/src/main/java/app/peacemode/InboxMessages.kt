package app.peacemode

import android.Manifest
import android.text.InputType
import android.text.TextUtils
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout

internal class InboxMessages(private val activity: MainActivity) {
    private val ui get() = activity.ui
    private val identity = PhoneIdentity(activity)
    private val conversations = SmsConversations(activity)
    private var searchView: SearchView? = null
    private var contacts: List<Recipient>? = null
    private var contactsRequest = 0
    private var loadingContacts = false

    var query = ""

    fun showSearch(body: LinearLayout): EditText {
        val input = ui.input(query, "Search contacts or enter number").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine()
        }
        val results = ui.col()
        searchView = SearchView(input, results)
        body.addView(input)
        body.addView(results)
        input.watchText {
            query = it
            showMatches()
        }
        showMatches()
        return input
    }

    fun invalidateContacts() {
        contacts = null
        contactsRequest++
        loadingContacts = false
    }

    fun whatsappReplies(limit: Int): List<WhatsAppReply> = activity.engine.store.recentWhatsAppReplies(limit)

    private fun showMatches() {
        val search = searchView ?: return
        search.results.removeAllViews()
        if (query.isBlank()) return
        val canRead = activity.hasAccess(Manifest.permission.READ_CONTACTS)
        val directory = contacts.takeIf { canRead }
        val number = smsPhoneNumber(query)
        val exactKey = number?.let(identity::key)
        if (canRead && directory == null) loadContacts()
        val known = exactKey?.let { key -> directory?.firstOrNull { it.key == key } }
        if (number != null && known == null && (!canRead || directory != null)) {
            search.results.addView(ui.space(6))
            search.results.addView(ui.button("Message $number") { openChat(search.input, number, null) })
        }
        val matches = directory.orEmpty().asSequence().filter {
            it.key == exactKey || phoneSearchMatches(query, it.name, it.number)
        }.take(13).toList()
        matches.take(12).forEach { recipient ->
            search.results.addView(ui.space(6))
            search.results.addView(messageRow(recipient.name, recipient.number) {
                openChat(search.input, recipient.number, recipient.name)
            })
        }
        when {
            matches.size > 12 -> search.results.addView(ui.note("Keep typing to narrow the contact results."))
            !canRead && number == null -> search.results.addView(ui.button("Allow contacts to search") { activity.askContacts() })
            canRead && directory == null -> search.results.addView(ui.note("Looking up contacts…"))
            number == null && matches.isEmpty() -> search.results.addView(ui.note("No matching contacts."))
        }
    }

    private fun loadContacts() {
        if (loadingContacts) return
        loadingContacts = true
        val request = ++contactsRequest
        activity.tasks.execute {
            val directory = platformOr("Cannot search SMS contacts", emptyList()) {
                readPhoneContacts(activity.contentResolver).flatMap { person ->
                    person.numbers.mapNotNull { number ->
                        val key = identity.key(number).takeIf(String::isNotBlank) ?: return@mapNotNull null
                        Recipient(person.name, number, key)
                    }
                }.distinctBy { it.name to it.key }
            }
            activity.runOnUiThread {
                if (request != contactsRequest || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                loadingContacts = false
                contacts = directory
                showMatches()
            }
        }
    }

    fun focusSearch(input: EditText) {
        input.requestFocus()
        input.selectAll()
        input.post {
            if (input.isAttachedToWindow && input.hasFocus()) {
                activity.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideSearchKeyboard(input: EditText) {
        val token = input.windowToken ?: return
        platformOr("Cannot close the SMS search keyboard", Unit) {
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
            input.clearFocus()
        }
    }

    private fun openChat(input: EditText, number: String, name: String?) {
        hideSearchKeyboard(input)
        query = ""
        input.setText("")
        activity.openSms(number, name)
    }

    fun showThreads(input: EditText? = searchView?.input): Boolean {
        input?.let(::hideSearchKeyboard)
        return conversations.show { searchView?.input?.let(::focusSearch) }
    }

    fun refreshThreads() = conversations.refresh()
    fun closeThreads() = conversations.close()
    fun handleThreadsBack() = conversations.handleBack()

    private fun messageRow(title: String, detail: String, select: () -> Unit) = ui.row().apply {
        background = ui.ripple(ui.palette.surface, 14, ui.palette.line)
        setPadding(ui.dp(11), ui.dp(9), ui.dp(11), ui.dp(9))
        addView(ui.glyph("MESSAGE", ui.palette.accent), LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)))
        addView(ui.horizontalSpace(9))
        addView(ui.col().apply {
            addView(ui.text(title, 15, medium = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(ui.space(3))
            addView(ui.text(detail, 13, ui.palette.muted).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }, ui.weighted())
        with(ui) { makeButton(select) }
    }

    private data class Recipient(val name: String, val number: String, val key: String)
    private data class SearchView(val input: EditText, val results: LinearLayout)
}
