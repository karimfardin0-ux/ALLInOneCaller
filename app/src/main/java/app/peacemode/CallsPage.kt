package app.peacemode

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView

internal class CallsPage(private val activity: MainActivity, private val forms: PeaceForms) {
    private val ui get() = activity.ui
    private val palette get() = ui.palette
    private val store get() = activity.engine.store
    private val identity by lazy { PhoneIdentity(activity) }
    private var resultArea: LinearLayout? = null
    private var openPad: DialPad? = null
    private var numberChooser: android.app.Dialog? = null
    private var snapshot: CallsSnapshot? = null
    private var query = ""
    private var generation = 0
    private var limit = 60
    private var loading = false
    private var loadedAt = Long.MIN_VALUE
    private var refresh: Button? = null
    private var recentSearch: EditText? = null
    private var searchField: EditText? = null

    fun clearSearch(onlyFocused: Boolean = false): Boolean {
        val field = searchField ?: return false
        if (selection != null || deleting || !field.isAttachedToWindow ||
            !field.hasFocus() && (onlyFocused || field.text.isEmpty())) return false
        field.clearFocus()
        if (field.text.isNotEmpty()) field.text.clear()
        activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(field.windowToken, 0)
        return true
    }

    private fun searchBox(): View {
        val edit = object : EditText(activity) {
            override fun onKeyPreIme(keyCode: Int, event: android.view.KeyEvent): Boolean {
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && hasFocus()) {
                    if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled) clearSearch()
                    return true
                }
                return super.onKeyPreIme(keyCode, event)
            }
        }
        ui.input(query, "Search name or number", field = edit)
        searchField = edit
        recentSearch = edit.takeUnless { browsingContacts }
        val clear = ui.iconButton("Clear search", "CLOSE") { clearSearch() }.apply {
            background = ui.ripple(palette.raised, 24)
        }
        fun update() {
            val visible = edit.hasFocus() || edit.text.isNotEmpty()
            clear.visibility = if (visible) View.VISIBLE else View.GONE
            edit.setPaddingRelative(ui.dp(13), ui.dp(13), ui.dp(if (visible) 51 else 13), ui.dp(13))
        }
        edit.onFocusChangeListener = View.OnFocusChangeListener { _, _ -> update() }
        edit.watchText {
            if (searchField === edit) {
                query = it
                update()
                showResults()
            }
        }
        update()
        return FrameLayout(activity).apply {
            isFocusableInTouchMode = true
            addView(edit, FrameLayout.LayoutParams(-1, -2))
            addView(clear, FrameLayout.LayoutParams(ui.dp(48), ui.dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { marginEnd = ui.dp(2) })
        }
    }
    private var selectionBar: HistorySelectionBar? = null
    private var selection: MutableSet<CallHistoryKey>? = null
    private var deleting = false
    internal var browsingContacts = false
    private val adding get() = activity.addCallToken != null

    fun load(skipRecent: Boolean = false) {
        if (deleting) return
        if (skipRecent && (loading || (loadedAt != Long.MIN_VALUE && SystemClock.uptimeMillis() - loadedAt < 3_000L))) return
        val loadId = ++generation
        val readLog = activity.hasAccess(Manifest.permission.READ_CALL_LOG)
        val readContacts = activity.hasAccess(Manifest.permission.READ_CONTACTS)
        val requested = limit + 1
        val old = snapshot
        if (!readLog || !readContacts) {
            snapshot = snapshot?.let {
                val calls = if (!readLog && it.deviceHistory) emptyList() else it.calls
                it.copy(calls = calls, deviceHistory = it.deviceHistory && readLog,
                    contacts = if (readContacts) it.contacts else emptyList(),
                    contactNames = if (readContacts) it.contactNames else emptyMap())
            }
        }
        loading = true
        if (!readContacts) openPad?.updateContacts(emptyList())
        if (old != snapshot) showResults() else updateRefresh()
        activity.tasks.execute {
            val inbox = platformOr("Cannot read PeaceMode call history", emptyList()) { store.inbox(requested) }
            val recents = if (readLog) platformOr("Cannot read device call history", null) {
                readDeviceCalls(activity.contentResolver, activity.packageName, requested)
            } else null
            val contacts = if (readContacts) platformOr("Cannot read dialer contacts", emptyList()) {
                contactsByAlphabet(readPhoneContacts(activity.contentResolver))
            } else emptyList()
            val calls = recents?.let {
                platformOr("Cannot link screened calls", it) { mergeScreenedCalls(it, inbox, identity::key) }
            } ?: inbox.map(CallEvent::deviceCall)
            val contactNames = buildMap {
                contacts.forEach { person ->
                    person.numbers.forEach { number ->
                        val key = identity.key(number)
                        if (key.isNotBlank()) putIfAbsent(key, person.name)
                    }
                }
            }
            val named = calls.map { call ->
                val currentName = call.number?.let(identity::key)?.let(contactNames::get)
                if (currentName == null || currentName == call.name) call else call.copy(name = currentName)
            }
            activity.runOnUiThread {
                if (loadId != generation || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                val loaded = CallsSnapshot(named.take(limit), recents != null, named.size > limit, contacts, contactNames)
                val different = loaded != snapshot
                snapshot = loaded
                openPad?.updateContacts(contacts)
                loading = false
                loadedAt = SystemClock.uptimeMillis()
                if (different) showResults() else updateRefresh()
            }
        }
    }

    fun show(body: LinearLayout) {
        activity.addCallToken?.let { token ->
            val sim = PeaceInCallService.live?.additionalAccount(token)?.label ?: "current SIM"
            body.addView(ui.note("Tap a name or number to call using $sim."))
            body.addView(ui.space(6))
        }
        body.addView(ui.row().apply {
            addView(ui.button("Recents", primary = !browsingContacts) { selectContacts(false) }, ui.weighted())
            addView(ui.horizontalSpace(8))
            addView(ui.button("Contacts", primary = browsingContacts) { selectContacts(true) }, ui.weighted())
        })
        body.addView(ui.space(8))
        if (browsingContacts) {
            showContacts(body)
            return
        }
        if (!holdsDialerRole(activity)) {
            body.addView(ui.card().apply {
                addView(ui.pill("Needs access"))
                addView(ui.note("Set PeaceMode as your default Phone app to place and answer calls here."))
                addView(ui.button("Set as default Phone", primary = true) { activity.askDialerRole() })
            })
            body.addView(ui.space(9))
        } else if (!adding && (!activity.status().notificationAccess || !fullScreenCallsAllowed(activity))) {
            body.addView(ui.button("Set up incoming-call alerts") { activity.navigate(Page.SETTINGS) })
            body.addView(ui.space(8))
        }
        body.addView(searchBox())
        body.addView(ui.space(10))
        if (!activity.hasAccess(Manifest.permission.READ_CONTACTS)) {
            body.addView(ui.button("Allow contacts for search") { activity.askContacts() })
            body.addView(ui.space(7))
        }
        if (!activity.hasAccess(Manifest.permission.READ_CALL_LOG)) {
            body.addView(ui.card(12).apply {
                addView(ui.note("Allow call history to see incoming, outgoing, and missed calls here."))
                addView(ui.button("Allow call history") { activity.askCallsAccess(Manifest.permission.READ_CALL_LOG) })
            })
            body.addView(ui.space(7))
        }
        if (!activity.hasAccess(Manifest.permission.CALL_PHONE)) {
            body.addView(ui.button("Allow direct calling") { activity.askCallsAccess(Manifest.permission.CALL_PHONE) })
            body.addView(ui.space(7))
        }
        if (holdsDialerRole(activity) && !activity.hasAccess(Manifest.permission.READ_PHONE_STATE)) {
            body.addView(ui.button("Allow SIM selection") { activity.askCallsAccess(Manifest.permission.READ_PHONE_STATE) })
            body.addView(ui.space(7))
        }
        val results = ui.col()
        body.addView(results)
        resultArea = results
        showResults()
    }

    private fun selectContacts(contacts: Boolean) {
        if (contacts == browsingContacts || deleting) return
        cancelSelection()
        browsingContacts = contacts
        activity.reload()
        load(skipRecent = true)
    }

    private fun showContacts(body: LinearLayout) {
        recentSearch = null
        selectionBar = null
        body.addView(ui.row().apply {
            addView(searchBox(), ui.weighted())
            addView(ui.horizontalSpace(8))
            addView(ui.iconButton("Open dial pad", "KEYPAD") { dialPad() })
        })
        body.addView(ui.space(8))
        if (!activity.hasAccess(Manifest.permission.READ_CONTACTS)) {
            body.addView(ui.button("Allow Contacts access") { activity.askContacts() })
            body.addView(ui.space(8))
        }
        body.addView(ui.col().also { resultArea = it }, LinearLayout.LayoutParams(-1, 0, 1f))
        showResults()
    }

    fun recentsViewport(scroll: ScrollView) = ui.col().apply {
        val actions = HistorySelectionBar(ui, { cancelSelection() }, ::toggleAll, ::confirmSelectedDeletion)
        selectionBar = actions
        actions.view.setPadding(ui.dp(20), ui.dp(5), ui.dp(20), ui.dp(5))
        addView(actions.view)
        updateSelection()
        addView(FrameLayout(activity).apply {
            addView(ui.attachFastScroller(scroll, bottomInset = 84, label = "Fast scroll call history"),
                FrameLayout.LayoutParams(-1, -1))
            addView(dialButton(), FrameLayout.LayoutParams(ui.dp(58), ui.dp(58), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = ui.dp(20)
                bottomMargin = ui.dp(16)
            })
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun dialButton() = ui.row().apply {
        gravity = Gravity.CENTER
        background = ui.ripple(palette.accent, 18)
        elevation = ui.dp(6).toFloat()
        contentDescription = "Open dial pad"
        addView(ui.glyph("KEYPAD", palette.onAccent), LinearLayout.LayoutParams(ui.dp(26), ui.dp(26)))
        with(ui) { makeButton { dialPad() } }
    }

    private fun showResults() {
        val area = resultArea ?: return
        refresh = null
        area.removeAllViews()
        val data = snapshot
        updateSelection()
        if (data == null) {
            area.addView(ui.note("Loading calls…"))
            return
        }
        if (browsingContacts) {
            val people = data.contacts.filter { contact -> contact.numbers.any { phoneSearchMatches(query, contact.name, it) } }
            if (people.isEmpty()) {
                area.addView(ui.note(if (query.isBlank()) "No contacts with phone numbers." else "No contacts match this search."))
            } else {
                area.addView(contactBrowser(ui, people, history = { person ->
                    chooseNumber(person) { if (adding) placeCall(it, person.name) else openHistory(person, it) }
                }, call = { person -> chooseNumber(person) { placeCall(it, person.name) } }), LinearLayout.LayoutParams(-1, -1))
            }
            return
        }
        if (selection == null && query.isNotBlank()) {
            val contacts = data.contacts.asSequence().flatMap { contact ->
                contact.numbers.asSequence().filter { phoneSearchMatches(query, contact.name, it) }
                    .map { contact to it }
            }.take(13).toList()
            if (contacts.isNotEmpty()) {
                area.addView(ui.section("Contacts"))
                contacts.take(12).forEach { (contact, number) ->
                    area.addView(callRow(contact.name, number, "CIRCLE", person = contact,
                        detail = { if (adding) placeCall(number, contact.name) else openHistory(contact, number) },
                        call = { placeCall(number, contact.name) }))
                    area.addView(ui.space(7))
                }
                if (contacts.size > 12) area.addView(ui.note("Keep typing to narrow the contact results."))
            }
        }
        area.addView(ui.row().apply {
            addView(ui.section(if (data.deviceHistory) "Recent calls" else "PeaceMode history"), ui.weighted())
            val reload = ui.button("Refresh") { load() }
            refresh = reload
            updateRefresh()
            addView(reload)
        })
        if (!data.deviceHistory && activity.hasAccess(Manifest.permission.READ_CALL_LOG)) {
            area.addView(ui.note("Android did not provide the device call log. Showing your screened calls."))
        }
        val recents = visibleRecents()
        if (recents.isEmpty()) {
            area.addView(ui.card(12).apply {
                addView(ui.note(if (query.isBlank()) "Your recent calls will appear here." else "No calls match this search."))
            })
        }
        recents.forEach { entry ->
            val key = entry.historyKey
            val checked = selection?.let { key in it }
            val highlighted = entry.type == PhoneCallType.MISSED || entry.type == PhoneCallType.BLOCKED
            val number = entry.number
            val subtitle = listOfNotNull(number?.takeUnless { it == entry.name }, entry.direction,
                activity.formatDate(entry.time)).joinToString(" · ")
            area.addView(callRow(entry.name ?: number ?: "Unknown caller", subtitle, entry.glyph, highlighted,
                person = PhoneContact(entry.name ?: number ?: "Unknown caller", listOfNotNull(number)),
                detail = {
                    if (!deleting) {
                        if (adding) {
                            if (number == null) activity.toast("This call has no dialable number.")
                            else placeCall(number, entry.name)
                        } else if (selection == null) openCall(entry, data)
                        else if (key != null) toggleSelection(key)
                    }
                },
                call = number?.takeIf { selection == null && !deleting }?.let { { placeCall(it, entry.name) } },
                checked = checked, longPress = key?.takeUnless { adding }?.let { { toggleSelection(it) } }))
            area.addView(ui.space(7))
        }
        if (data.hasMore) {
            area.addView(ui.button("Load older calls") { limit += 60; load() }.apply { isEnabled = !loading && !deleting })
        }
    }

    private fun updateRefresh() {
        refresh?.apply {
            text = if (loading) "Loading…" else "Refresh"
            isEnabled = !loading && !deleting
        }
    }

    private fun callRow(
        name: String, subtitle: String, glyph: String, highlighted: Boolean = false,
        person: PhoneContact,
        detail: () -> Unit, call: (() -> Unit)?, checked: Boolean? = null, longPress: (() -> Unit)? = null
    ) = ui.row().apply {
        setPadding(ui.dp(10), ui.dp(8), ui.dp(8), ui.dp(8))
        background = if (checked == true) ui.shape(palette.accentSurface, 16, palette.accent)
            else ui.shape(palette.surface, 16, palette.line)
        val hold = longPress?.let { action -> View.OnLongClickListener { action(); true } }
        with(ui) { makeButton(detail) }
        if (hold != null) onPeaceLongClick(hold)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(ui.row().apply {
            background = ui.ripple(if (checked == true) palette.accentSurface else palette.surface, 12)
            setPadding(ui.dp(2), ui.dp(2), ui.dp(2), ui.dp(2))
            if (checked == null) {
                addView(FrameLayout(activity).apply {
                    addView(ContactAvatar(ui, 40).apply { bind(person) }, FrameLayout.LayoutParams(ui.dp(40), ui.dp(40)))
                    if (glyph != "CIRCLE") {
                        val marker = ui.iconTile(glyph, if (highlighted) palette.onAccent else palette.accent,
                            if (highlighted) palette.accent else palette.surface, 18)
                        marker.getChildAt(0).layoutParams = LinearLayout.LayoutParams(ui.dp(14), ui.dp(14))
                        addView(marker, FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.BOTTOM or Gravity.END))
                    }
                }, LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)))
            } else {
                addView(CheckBox(activity).apply {
                    isChecked = checked
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    buttonTintList = ColorStateList.valueOf(palette.accent)
                    background = null
                }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
                if (Build.VERSION.SDK_INT >= 30) stateDescription = if (checked) "Selected" else "Not selected"
            }
            addView(ui.horizontalSpace(10))
            addView(ui.col().apply {
                addView(ui.text(name, 16, medium = true))
                addView(ui.space(3))
                addView(ui.text(subtitle, 13, palette.muted))
            }, ui.weighted())
            with(ui) { makeButton(detail) }
            if (hold != null) onPeaceLongClick(hold)
        }, ui.weighted())
        if (call != null) {
            addView(ui.horizontalSpace(5))
            addView(ui.iconButton("Call $name", "PHONE", call).apply { if (hold != null) onPeaceLongClick(hold) })
        }
    }

    private fun visibleRecents(): List<DeviceCall> =
        snapshot?.calls.orEmpty().filter { phoneSearchMatches(query, it.name, it.number) }

    private fun updateSelection() {
        val visible = visibleRecents().mapNotNull(DeviceCall::historyKey).toSet()
        selection?.retainAll(visible)
        recentSearch?.isEnabled = selection == null && !deleting
        selectionBar?.show(selection?.size, visible.size, deleting)
    }

    private fun toggleSelection(key: CallHistoryKey) {
        if (deleting) return
        val keys = selection ?: linkedSetOf<CallHistoryKey>().also { selection = it }
        if (!keys.add(key)) keys.remove(key)
        showResults()
    }

    private fun toggleAll() {
        if (deleting) return
        val keys = selection ?: return
        val visible = visibleRecents().mapNotNull(DeviceCall::historyKey).toSet()
        if (keys == visible) keys.clear() else keys.addAll(visible)
        showResults()
    }

    fun cancelSelection(): Boolean {
        if (selection == null) return false
        if (!deleting) {
            selection = null
            showResults()
        }
        return true
    }

    fun showHistoryMenu() {
        if (deleting) return
        ui.sheet("Call history", ui.form(), actions = listOf(
            SheetAction("Clear call history", danger = true) { menu ->
                menu.dismiss()
                activity.withCallHistoryWrite {
                    confirmRemoval("Clear call history?",
                        "Delete all entries from Android’s call log and PeaceMode’s call history, including older calls.") {
                        clearCallHistory(activity.engine)
                    }
                }
            },
            SheetAction("Cancel")
        ))
    }

    private fun confirmSelectedDeletion() {
        if (deleting) return
        val keys = selection ?: return
        val records = visibleRecents().filter { it.historyKey in keys }
        if (records.isEmpty()) return
        val device = records.any { it.recordId != null }
        val detail = if (device) "Remove ${records.size} selected calls from Android’s call log and any linked PeaceMode records."
            else "Remove ${records.size} selected calls from PeaceMode’s call history."
        val confirm = {
            confirmRemoval("Delete selected calls?", detail) { deleteSelectedCalls(activity.engine, records) }
        }
        if (device) activity.withCallHistoryWrite(confirm) else confirm()
    }

    private fun confirmRemoval(title: String, detail: String, remove: () -> CallDeletionResult) {
        if (deleting) return
        val body = ui.form().apply { addView(ui.note(detail)) }
        ui.sheet(title, body, actions = listOf(
            SheetAction("Delete", danger = true) { dialog ->
                dialog.dismiss()
                runRemoval(remove)
            },
            SheetAction("Cancel")
        ))
    }

    private fun runRemoval(remove: () -> CallDeletionResult) {
        if (deleting || activity.isFinishing || activity.isDestroyed) return
        deleting = true
        generation++
        loading = false
        showResults()
        activity.tasks.execute {
            val result = platformOr("Cannot remove call history", CallDeletionResult("Couldn’t delete the call records."), remove)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                deleting = false
                if (result.clearedAll) {
                    snapshot = snapshot?.copy(calls = emptyList(), hasMore = false)
                    selection = null
                } else {
                    snapshot = snapshot?.let { it.copy(calls = it.calls.filterNot { call -> call.historyKey in result.removed }) }
                    selection?.removeAll(result.removed)
                    if (selection?.isEmpty() == true) selection = null
                }
                activity.toast(result.message)
                activity.reload(keepScroll = true)
                load()
            }
        }
    }

    private fun openCall(entry: DeviceCall, data: CallsSnapshot) {
        val number = entry.number
        if (number == null) {
            forms.showRecentCall(entry, 1, null)
            return
        }
        val key = identity.key(number)
        // When a number belongs to several contacts, let the details sheet ask which one.
        val contact = data.contacts.singleOrNull { person -> person.numbers.any { identity.key(it) == key } }
            ?: PhoneContact(entry.name ?: number, listOf(number))
        openHistory(contact, number)
    }

    private fun openHistory(contact: PhoneContact, number: String) {
        showNumberHistory(activity, forms, contact, number, identity, call = { placeCall(number, contact.name) }) { call, count, closeHistory ->
            forms.showRecentCall(call, count, contact, closeHistory)
        }
    }

    private fun chooseNumber(contact: PhoneContact, use: (String) -> Unit) {
        if (contact.numbers.size == 1) {
            use(contact.numbers.single())
            return
        }
        val body = ui.col()
        lateinit var chooser: android.app.Dialog
        contact.numbers.forEach { number ->
            body.addView(ui.button(number) { chooser.dismiss(); use(number) })
            body.addView(ui.space(6))
        }
        chooser = ui.sheet("Choose a number", body, subtitle = contact.name, actions = listOf(SheetAction("Cancel")),
            onDismiss = { if (numberChooser === chooser) numberChooser = null })
        numberChooser = chooser
    }

    fun dialPad(prefill: String = "") {
        openPad?.dismiss()
        val token = activity.addCallToken
        val accounts = if (token == null) dialAccounts(activity) else {
            val current = PeaceInCallService.live?.additionalAccount(token)
            if (current == null) {
                activity.toast("The current calling SIM is unavailable.")
                return
            }
            listOf(current)
        }
        val pad = DialPad(ui, activity.tasks, prefill, activity.hasAccess(Manifest.permission.READ_CONTACTS),
            accounts, browsingContacts, ::selectContacts, adding) { number, account ->
            placeCall(number, selected = account, preferDefault = account == null)
        }
        openPad = pad
        pad.show(snapshot?.contacts.orEmpty()) {
            if (openPad === pad) openPad = null
        }
    }

    fun closeDialPad() {
        numberChooser?.dismiss()
        numberChooser = null
        openPad?.dismiss()
        openPad = null
    }

    private fun placeCall(
        number: String, name: String? = null, selected: DialAccount? = null, preferDefault: Boolean = false
    ) {
        if (adding) {
            activity.placeAdditional(number)
            return
        }
        if (!holdsDialerRole(activity)) {
            activity.askDialerRole()
            return
        }
        if (!activity.hasAccess(Manifest.permission.CALL_PHONE)) {
            activity.askCallsAccess(Manifest.permission.CALL_PHONE)
            return
        }
        val emergency = platformOr("Cannot classify the number", true) {
            val networkNumber = android.telephony.PhoneNumberUtils.extractNetworkPortion(number)
            activity.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(networkNumber) != false
        }
        val label = name ?: snapshot?.contactNames?.get(identity.key(number))
        val simChoices = if (emergency) emptyList() else dialAccounts(activity)
        if (!emergency && selected != null) {
            val current = simChoices.firstOrNull { it.handle == selected.handle &&
                (selected.subscription == null || it.subscription == selected.subscription) }
            if (current == null) {
                activity.toast("That SIM is no longer available. Choose a SIM again.")
                dialPad(number)
            } else submitCall(number, label, current, emergency = false)
            return
        }
        if (simChoices.size < 2) {
            submitCall(number, label, simChoices.singleOrNull(), emergency)
            return
        }
        if (preferDefault) {
            val preferred = platformOr("Cannot read default calling SIM", null) {
                activity.getSystemService(TelecomManager::class.java)?.getDefaultOutgoingPhoneAccount("tel")
            }
            simChoices.firstOrNull { it.handle == preferred }?.let {
                submitCall(number, label, it, emergency = false)
                return
            }
        }
        val body = ui.col()
        lateinit var sheet: android.app.Dialog
        simChoices.forEach { account ->
            body.addView(ui.button(account.label) { sheet.dismiss(); submitCall(number, label, account, emergency = false) })
            body.addView(ui.space(6))
        }
        sheet = ui.sheet("Choose a SIM", body, subtitle = number, actions = listOf(SheetAction("Cancel")))
    }

    private fun submitCall(number: String, label: String?, account: DialAccount?, emergency: Boolean) {
        val placed = platformOr("Cannot place outgoing call", false) {
            val telecom = activity.getSystemService(TelecomManager::class.java) ?: return@platformOr false
            val extras = Bundle()
            account?.let { extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it.handle) }
            telecom.placeCall(Uri.fromParts("tel", number, null), extras)
            true
        }
        if (!placed) {
            activity.toast("Android could not place the call.")
        } else if (!emergency && number.none { it == '*' || it == '#' } && !activity.openInCall(number, label)) {
            activity.toast("Call placed. Tap the call notification to open the controls.")
        }
    }

    private data class CallsSnapshot(
        val calls: List<DeviceCall>, val deviceHistory: Boolean, val hasMore: Boolean,
        val contacts: List<PhoneContact>, val contactNames: Map<String, String>
    )
}
