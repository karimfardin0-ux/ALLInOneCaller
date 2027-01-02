package app.peacemode

import android.Manifest
import android.app.Dialog
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

internal class SmsComposer(
    private val activity: MainActivity, private val number: String, private val key: String,
    nameHint: String?, restoredDraft: String = "", restoredSim: Int? = null, private val restoredAttachment: Attachment? = null
) {
    private val ui = activity.ui
    private val main = Handler(Looper.getMainLooper())
    private val identity = PhoneIdentity(activity)
    private val tools = SmsComposerActions(activity, number, key, ::startScheduling, ::finishScheduling)
    private var scrollToSchedule: Long? = null
    private var panel: LinearLayout? = null
    private var modeRead = false
    private var observingThread = false
    private var generation = 0
    private val simPreferences = activity.getSharedPreferences("sms_chat_sim", android.content.Context.MODE_PRIVATE)
    private var chosenSim = restoredSim?.takeIf(::usableSmsId)
        ?: simPreferences.getInt(key, -1).takeIf(::usableSmsId)
    private var accounts = emptyList<SmsAccount>()
    private var effectiveSim: Int? = null
    private var contactName = nameHint?.takeIf { it.isNotBlank() && it != number && it != key }
    private var draft = restoredDraft
    private var submitting = false
    private var changingAttachment = false
    private var mediaDraft: SmsMessage? = null
    private val chat get() = activity.engine.store.chat
    private var lastThread = emptyList<SmsMessage>()
    private var renderedThread = false
    private var deleting = false
    private var selected: MutableSet<SmsMessageId>? = null
    private var emojiCategory = -1
    private var voicePanel: VoiceInputPanel? = null
    private lateinit var inputBar: SmsInputBar
    private lateinit var input: EditText
    private lateinit var header: TextView
    private lateinit var simArea: LinearLayout
    private lateinit var historyArea: LinearLayout
    private var historyList: ListView? = null
    private lateinit var sendStatus: TextView
    private lateinit var sendingAccess: LinearLayout
    private lateinit var historyAccess: LinearLayout
    private lateinit var attachmentArea: LinearLayout
    private lateinit var emojiArea: LinearLayout
    private lateinit var voiceArea: LinearLayout
    private lateinit var liveArea: LinearLayout
    private lateinit var selectionBar: ChatSelectionBar

    private val reload = Runnable { load() }
    private val saveCaption = Runnable { persistCaption() }
    private val threadObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(reload)
            main.postDelayed(reload, 250L)
        }
    }
    private val resultObserver: () -> Unit = { if (isOpen()) { renderLiveShare(); load() } }
    private val progressObserver: () -> Unit = {
        if (isOpen()) (historyList?.adapter as? SmsBubbleRows)?.notifyDataSetChanged()
    }

    fun show() {
        buildPage(activity.hasAccess(Manifest.permission.READ_SMS))
        CallerSms.observers.add(resultObserver)
        MediaRelay.progressObservers.add(progressObserver)
        refreshAccess()
        restoredAttachment?.let(::stageAttachment)
    }

    fun snapshot() = SmsDraft(number, contactName, input.text.toString(), chosenSim)

    fun back() {
        when {
            voicePanel != null -> pauseVoiceInput()
            emojiCategory >= 0 -> closeEmoji()
            selected != null -> {
                selected = null
                renderSelection()
            }
            else -> close()
        }
    }

    fun close() {
        val current = panel
        panel = null
        CallerSms.observers.remove(resultObserver)
        MediaRelay.progressObservers.remove(progressObserver)
        main.removeCallbacksAndMessages(null)
        if (current != null) platformOr("Cannot save the chat attachment caption", Unit, ::persistCaption)
        platformOr("Cannot close chat voice input", Unit, ::pauseVoiceInput)
        tools.close()
        updateThreadObserver(false)
        if (current != null) {
            hideKeyboard()
            activity.detachSmsThread(current)
        }
        activity.smsComposerClosed(this)
    }

    fun refreshAccess() {
        if (!isOpen()) return
        val canRead = activity.hasAccess(Manifest.permission.READ_SMS)
        if (canRead != modeRead) {
            draft = input.text.toString()
            buildPage(canRead)
        }
        updateThreadObserver(canRead)
        updateSendAccess()
        load()
    }

    private fun buildPage(readHistory: Boolean) {
        pauseVoiceInput()
        renderedThread = false
        historyList = null
        emojiCategory = -1
        modeRead = readHistory
        val body = ui.col().apply {
            accessibilityPaneTitle = contactName ?: number
            setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
        }
        header = ui.headline(contactName ?: "Unknown caller", 18).apply {
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        simArea = ui.row()
        body.addView(ui.row().apply {
            addView(ui.iconButton("Back", "BACK", ::back))
            addView(ui.horizontalSpace(8))
            addView(ui.col().apply {
                addView(header)
                addView(ui.text(number, 13, ui.palette.muted).apply {
                    setSingleLine()
                    textDirection = View.TEXT_DIRECTION_LTR
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                })
            }, ui.weighted())
            addView(ui.horizontalSpace(4))
            addView(simArea, LinearLayout.LayoutParams(-2, -2))
            addView(ui.horizontalSpace(6))
            addView(ui.iconButton("Chat options", "MORE", ::showChatOptions))
        })
        body.addView(ui.space(6))
        body.addView(ui.rule())
        selectionBar = ChatSelectionBar(ui, ::deleteSelected) {
            selected = null
            renderSelection()
        }
        body.addView(selectionBar.view)
        historyAccess = ui.col()
        body.addView(historyAccess)
        liveArea = ui.col()
        body.addView(liveArea)
        historyArea = ui.col()
        body.addView(historyArea, LinearLayout.LayoutParams(-1, 0, 1f))
        historyArea.addView(ui.note("Loading messages…"))
        body.addView(ui.space(8))
        sendingAccess = ui.col()
        body.addView(sendingAccess)
        sendStatus = ui.note("").apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        body.addView(sendStatus)
        attachmentArea = ui.col()
        body.addView(attachmentArea)
        inputBar = SmsInputBar(ui, draft, ::showActions, ::toggleEmoji, ::pickGalleryPhoto, ::scheduleDraft) { action ->
            if (action == ComposerAction.MICROPHONE) toggleVoiceInput() else submit()
        }
        input = inputBar.editor
        input.imeOptions = input.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        body.addView(inputBar.view, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        emojiArea = ui.col()
        body.addView(emojiArea)
        voiceArea = ui.col()
        body.addView(voiceArea)
        input.watchText {
            updateSendButton()
            main.removeCallbacks(saveCaption)
            if (mediaDraft != null) main.postDelayed(saveCaption, 400L)
        }
        input.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                closeEmoji()
                pauseVoiceInput()
            }
            false
        }
        val page = ui.fullScreenPanel(body)
        activity.attachSmsThread(page)
        panel = page
        showSim()
        renderDraftControls()
        renderLiveShare()
        renderSelection()
        updateSendButton()
    }

    private fun updateThreadObserver(enable: Boolean) {
        if (enable == observingThread) return
        val resolver = activity.contentResolver
        if (enable) {
            observingThread = platformOr("Cannot observe SMS conversation", false) {
                resolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, threadObserver)
                true
            }
        } else {
            platformOr("Cannot stop observing SMS conversation", Unit) { resolver.unregisterContentObserver(threadObserver) }
            observingThread = false
        }
    }

    private fun updateSendAccess() {
        sendingAccess.removeAllViews()
        if (!CallerSms.supported(activity) && mediaDraft == null) {
            sendingAccess.addView(ui.note("SMS sending is unavailable on this device."))
        }
        else if (!CallerSms.hasPermission(activity)) {
            sendingAccess.addView(ui.button("Allow SMS sending") { activity.askManualSmsSending() })
        }
        updateSendButton()
    }

    private fun load() {
        if (!isOpen()) return
        val loadId = ++generation
        val read = modeRead
        val selectedId = chosenSim
        activity.tasks.execute {
            val name = identity.name(number)?.takeIf(String::isNotBlank)
            val (visibleSims, resolvedSim) = CallerSms.picker(activity, selectedId)
            val now = System.currentTimeMillis()
            val thread = if (read) platformOr("Cannot read SMS conversation", null) {
                readRecentSms(activity.contentResolver, key, identity::key, now, chat)
            } else null
            val local = platformOr("Cannot read PeaceMode SMS conversation", emptyList()) {
                chat.history(key)
            }
            val messages = mergeSmsHistory(thread.orEmpty(), local)
            activity.runOnUiThread {
                if (!isOpen() || generation != loadId) return@runOnUiThread
                if (activity.hasAccess(Manifest.permission.READ_CONTACTS) && name != null) contactName = name
                header.text = contactName ?: "Unknown caller"
                panel?.accessibilityPaneTitle = contactName ?: number
                if (selectedId == chosenSim) {
                    val next = chatSimId(visibleSims, selectedId, resolvedSim)
                    if (accounts != visibleSims || effectiveSim != next) {
                        accounts = visibleSims
                        effectiveSim = next
                        showSim()
                    }
                }
                historyAccess.removeAllViews()
                if (!read) {
                    historyAccess.addView(ui.button("Allow message history") { activity.askMessageHistory() })
                } else if (thread == null) {
                    historyAccess.addView(ui.note("Android couldn’t load device SMS history."))
                }
                if (!changingAttachment && !submitting && !deleting) {
                    setMediaDraft(messages.firstOrNull { it.status == SmsReplyStatus.DRAFT && it.attachment != null },
                        restoreCaption = true)
                }
                showThread(messages)
                scrollToSchedule?.let { id ->
                    val index = messages.indexOfFirst { it.localId == id }
                    if (index >= 0) historyList?.setSelection(index)
                    scrollToSchedule = null
                }
                updateSendButton()
            }
        }
    }

    private fun showSim() {
        simArea.removeAllViews()
        if (!CallerSms.supported(activity)) return
        if (accounts.size == 2) {
            accounts.forEachIndexed { index, account ->
                if (index > 0) simArea.addView(ui.horizontalSpace(4))
                val selected = account.id == effectiveSim
                val control = ui.button(account.shortLabel, primary = selected) {
                    if (selected) openSimPicker() else selectSim(account)
                }.apply {
                    isSelected = selected
                    setPadding(ui.dp(2), 0, ui.dp(2), 0)
                    setSingleLine()
                    setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    contentDescription = "Choose SMS SIM · ${account.label}"
                }
                simArea.addView(control, LinearLayout.LayoutParams(ui.dp(54), ui.dp(48)))
            }
            return
        }
        val selected = accounts.firstOrNull { it.id == effectiveSim }
        simArea.addView(ui.button("${selected?.shortLabel ?: "SIM"} ▾", click = ::openSimPicker).apply {
            setPadding(ui.dp(8), 0, ui.dp(8), 0)
            setSingleLine()
            contentDescription = "Choose SMS SIM" + (selected?.let { " · ${it.label}" } ?: "")
        }, LinearLayout.LayoutParams(-2, ui.dp(48)))
    }

    private fun openSimPicker() {
        if (!activity.hasAccess(Manifest.permission.READ_PHONE_STATE)) {
            activity.askCallsAccess(Manifest.permission.READ_PHONE_STATE)
            return
        }
        val available = activeSmsAccounts(activity).orEmpty()
        if (available != accounts) {
            accounts = available
            showSim()
        }
        if (available.isEmpty()) activity.toast("Android did not report any active SIMs. Check SIM settings.")
        else chooseSim()
    }

    private fun selectSim(account: SmsAccount) {
        if (!isOpen()) return
        if (CallerSms.scheduledSim(activity, account.id) != account.id) {
            activity.toast("This SIM is unavailable for SMS. Check SIM settings.")
            load()
            return
        }
        chosenSim = account.id
        effectiveSim = account.id
        simPreferences.edit().putInt(key, account.id).apply()
        showSim()
        updateSendButton()
    }

    private fun chooseSim() {
        val options = ui.col()
        lateinit var picker: Dialog
        accounts.forEach { account ->
            options.addView(ui.button(account.label, primary = account.id == effectiveSim) {
                picker.dismiss()
                selectSim(account)
            })
            options.addView(ui.space(6))
        }
        options.addView(ui.button("Use Android default") {
            picker.dismiss()
            chosenSim = null
            simPreferences.edit().remove(key).apply()
            effectiveSim = CallerSms.picker(activity, null).second
            showSim()
            updateSendButton()
        })
        picker = ui.sheet("Choose SMS SIM", options, subtitle = "Saved for this chat only",
            actions = listOf(SheetAction("Cancel")))
    }

    private fun showThread(messages: List<SmsMessage>, jumpToLatest: Boolean = false) {
        if (renderedThread && lastThread == messages) return
        val previous = historyList
        val savedScroll = if (!jumpToLatest && previous != null && previous.lastVisiblePosition < lastThread.lastIndex) {
            previous.firstVisiblePosition to (previous.getChildAt(0)?.top ?: 0)
        } else null
        renderedThread = true
        lastThread = messages
        selected?.retainAll(messages.mapNotNull { it.identity }.toSet())
        if (messages.isEmpty()) {
            historyList = null
            historyArea.removeAllViews()
            historyArea.addView(ui.note("No recent SMS with this number."))
            renderSelection()
            return
        }
        val list = previous ?: ListView(activity).apply {
            divider = null
            dividerHeight = 0
            isVerticalScrollBarEnabled = false
            adapter = SmsBubbleRows(activity, ::messageActions, ::viewAttachment,
                resend = ::resendMessage, sendCaption = ::offerCaptionSms,
                menu = ::showMessageMenu, selectMessage = ::toggleSelection)
            historyArea.removeAllViews()
            historyArea.addView(ui.attachFastScroller(this, label = "Fast scroll messages"), LinearLayout.LayoutParams(-1, -1))
            historyList = this
        }
        (list.adapter as SmsBubbleRows).replace(messages)
        renderSelection()
        if (savedScroll == null) list.setSelection(messages.lastIndex)
        else list.setSelectionFromTop(savedScroll.first, savedScroll.second)
    }

    private fun scheduleDraft() {
        if (!isOpen() || submitting || changingAttachment || deleting) return
        closeInputPanels()
        val sim = chosenSim ?: effectiveSim
        if (sim == null && accounts.size > 1) {
            chooseSim()
            return
        }
        tools.schedule(input.text.toString().trim(), sim, mediaDraft != null)
    }

    private fun startScheduling(): Boolean {
        if (!isOpen() || submitting || changingAttachment || deleting || mediaDraft != null) return false
        submitting = true
        setStatus("Saving schedule…")
        updateSendButton()
        return true
    }

    private fun finishScheduling(original: String, id: Long?) {
        if (!isOpen()) return
        submitting = false
        if (id != null) {
            if (canClearScheduledDraft(original, input.text.toString(), mediaDraft != null)) input.text.clear()
            scrollToSchedule = id
            load()
        }
        setStatus("")
        updateSendButton()
    }

    private fun submit() {
        if (submitting || changingAttachment || deleting) return
        val message = input.text.toString().trim()
        val file = mediaDraft
        if (file != null) {
            sendAttachment(file, message)
            return
        }
        if (message.isNotEmpty()) sendText(message)
    }

    private fun sendText(message: String, retry: SmsMessage? = null, clearEditor: Boolean = retry == null) {
        if (submitting || deleting) return
        if (!CallerSms.hasPermission(activity)) {
            activity.askManualSmsSending()
            return
        }
        val explicit = chosenSim ?: effectiveSim ?: retry?.subscription
        if (explicit == null && accounts.size > 1) {
            chooseSim()
            return
        }
        val pinChatSim = chosenSim != null
        submitting = true
        setStatus("Requesting SMS send…")
        updateSendButton()
        if (retry != null) replaceBubble(retry.copy(timestamp = System.currentTimeMillis(), status = SmsReplyStatus.SENDING,
            deliveredAt = null, partsSent = 0, mmsError = null))
        activity.tasks.execute {
            val id = platformOr("Cannot send SMS from the composer", null) {
                CallerSms.sendManual(activity.engine, number, message, explicit, retryId = retry?.localId,
                    retryReplyId = retry?.replyId, pinChatSim = pinChatSim)
            }
            activity.runOnUiThread {
                if (!isOpen()) return@runOnUiThread
                submitting = false
                if (id == null) {
                    setStatus(if (pinChatSim) "Couldn’t send with the selected SIM. Check SMS access or choose another SIM."
                        else "Could not start sending. Check SMS access, the number and your SMS SIM.")
                } else {
                    if (clearEditor && input.text.toString().trim() == message) input.text.clear()
                    setStatus("")
                    if (retry == null && lastThread.none { it.localId == id }) {
                        showThread((lastThread + SmsMessage(message, System.currentTimeMillis(), true,
                            SmsReplyStatus.SENDING, id)).sortedBy { it.timestamp }, jumpToLatest = true)
                    }
                }
                load()
                updateSendButton()
            }
        }
    }

    private fun sendAttachment(message: SmsMessage, caption: String) {
        if (submitting || changingAttachment || deleting || message.attachment == null) return
        val internet = MediaRelay.enabled(activity) || message.relayClientId != null
        if (!internet && CallerSms.supported(activity) && !CallerSms.hasPermission(activity)) {
            activity.askManualSmsSending()
            return
        }
        closeInputPanels()
        val fromDraft = message.status == SmsReplyStatus.DRAFT
        val selected = effectiveSim
        val explicit = chosenSim
        val context = activity.applicationContext
        submitting = true
        updateSendButton()
        replaceBubble(message.copy(body = caption, timestamp = System.currentTimeMillis(),
            status = SmsReplyStatus.SENDING, mmsError = null))
        activity.tasks.execute {
            val started = platformOr("Cannot send the attachment", false) {
                fun checkedSim(): Int? {
                    return CallerSms.resolveSim(context, explicit)
                }
                if (internet) MediaRelay.send(activity.engine, key, message, caption, selected, ::checkedSim)
                else CallerSms.sendMms(activity.engine, key, message, caption, checkedSim())
            }
            activity.runOnUiThread {
                if (!isOpen()) return@runOnUiThread
                submitting = false
                if (started && fromDraft && mediaDraft?.localId == message.localId) {
                    setMediaDraft(null)
                    if (input.text.toString().trim() == caption) input.text.clear()
                }
                if (!started) activity.toast("Couldn’t start sending. The attachment is saved in this chat.")
                load()
                updateSendButton()
            }
        }
    }

    private fun resendMessage(message: SmsMessage) {
        if (!canResend(message)) return
        if (message.attachment == null) sendText(message.body, retry = message)
        else sendAttachment(message, message.body)
    }

    private fun offerCaptionSms(message: SmsMessage) {
        if (submitting) return
        if (!CallerSms.hasPermission(activity)) {
            activity.askManualSmsSending()
            return
        }
        closeInputPanels()
        activity.confirmCaptionSms(contactName ?: number, message.body) { caption ->
            if (isOpen()) sendText(caption, clearEditor = false)
        }
    }

    private fun messageActions(message: SmsMessage) {
        if (message.status == SmsReplyStatus.SCHEDULED) {
            closeInputPanels()
            tools.manageSchedule(message, effectiveSim)
        } else {
            showMessageMenu(message)
        }
    }

    private fun showMessageMenu(message: SmsMessage) {
        closeInputPanels()
        val actions = ui.form()
        lateinit var menu: Dialog
        fun option(label: String, danger: Boolean = false, run: () -> Unit) {
            actions.addView(ui.button(label, danger = danger) { menu.dismiss(); run() })
            actions.addView(ui.space(5))
        }
        message.mmsError?.let { actions.addView(ui.note(it)) }
        if (message.relayClientId != null && message.status == SmsReplyStatus.FAILED)
            option("Internet media setup") { showMediaRelaySettings(activity) }
        if (message.recallPending) option("Retry remote deletion") { MediaRecall.resume(activity) }
        if (canResend(message)) option("↻ Resend") { resendMessage(message) }
        if (message.identity != null) option("Delete", danger = true) { confirmMessageDeletion(message) }
        val caption = if (message.localId != null && message.localId == mediaDraft?.localId)
            input.text.toString().trim() else message.body
        if (caption.isNotBlank()) option("Copy text") { activity.copyChatText(caption) }
        message.identity?.let { id ->
            option("Select more") {
                selected = mutableSetOf(id)
                renderSelection()
            }
        }
        message.attachment?.let { file -> option("Open attachment") { viewAttachment(file) } }
        if (caption.isNotBlank() || message.attachment != null) {
            option("Save to My Notes") { activity.notes.saveMessage(caption, message.attachment) }
        }
        menu = ui.sheet("Message actions", actions, actions = listOf(SheetAction("Cancel")))
    }

    private fun confirmMessageDeletion(message: SmsMessage) {
        val body = ui.form()
        if (message.canRecall) body.addView(ui.note(if (message.directRelay) {
            "The receiving PeaceMode chat removes the attachment when it syncs."
        } else {
            "The hosted file becomes unavailable. The SMS and any copies already downloaded are outside PeaceMode’s control."
        }))
        ui.sheet("Delete message", body, actions = buildList {
            if (message.canRecall) add(SheetAction("Delete for everyone", danger = true) {
                it.dismiss()
                recallMessage(message)
            })
            add(SheetAction("Delete for me", danger = true) {
                it.dismiss()
                deleteMessages(listOf(message))
            })
            add(SheetAction("Cancel"))
        })
    }

    private fun recallMessage(message: SmsMessage) {
        val id = message.localId ?: return
        if (deleting) return
        deleting = true
        updateSendButton()
        activity.tasks.execute {
            val recalled = platformOr("Cannot delete the attachment", false) {
                activity.engine.store.media.enqueueRecall(key, id, message.deviceId)
            }
            if (recalled) {
                platformOr("Cannot remove the deleted attachment", false) { chat.cleanDeletedMedia(activity) }
                CallerSms.changed()
                MediaRecall.resume(activity)
            }
            activity.runOnUiThread {
                if (!isOpen()) return@runOnUiThread
                deleting = false
                if (recalled) replaceBubble(message.copy(body = "", attachment = null, canRecall = false, recallPending = true,
                    status = SmsReplyStatus.DELETED_FOR_EVERYONE, mmsError = "Revoking attachment…"))
                else activity.toast("This message couldn’t be recalled.")
                load()
                updateSendButton()
            }
        }
    }

    private fun showChatOptions() {
        closeInputPanels()
        ui.sheet("Chat options", ui.form(), actions = listOf(
            SheetAction("Choose SMS SIM") { menu ->
                menu.dismiss()
                openSimPicker()
            },
            SheetAction("Select messages") { menu ->
                menu.dismiss()
                selected = mutableSetOf()
                renderSelection()
            },
            SheetAction("Clear entire chat", danger = true) { menu ->
                menu.dismiss()
                val details = ui.form().apply { addView(ui.note("Delete this conversation from PeaceMode?")) }
                ui.sheet("Clear entire chat", details, actions = listOf(
                    SheetAction("Clear chat", danger = true) { confirm ->
                        confirm.dismiss()
                        deleteMessages(lastThread, clear = true)
                    },
                    SheetAction("Cancel")
                ))
            },
            SheetAction("Cancel")
        ))
    }

    private fun toggleSelection(message: SmsMessage) {
        val id = message.identity ?: return
        val current = selected ?: return
        if (!current.add(id)) current.remove(id)
        renderSelection()
    }

    private fun renderSelection() {
        selectionBar.show(selected?.size, enabled = !deleting)
        val composing = if (selected == null) View.VISIBLE else View.GONE
        inputBar.view.visibility = composing
        attachmentArea.visibility = composing
        (historyList?.adapter as? SmsBubbleRows)?.select(selected)
    }

    private fun deleteSelected() {
        val ids = selected ?: return
        deleteMessages(lastThread.filter { it.identity in ids })
    }

    private fun deleteMessages(messages: List<SmsMessage>, clear: Boolean = false) {
        if (deleting || (messages.isEmpty() && !clear)) return
        deleting = true
        updateSendButton()
        renderSelection()
        val ids = messages.mapNotNull { it.identity }.toSet()
        val cutoff = System.currentTimeMillis()
        activity.tasks.execute {
            val deleted = platformOr("Cannot delete chat messages", false) {
                if (clear) deleteSmsConversations(activity.engine, setOf(key), cutoff)
                else chat.deleteMessages(key, messages)
                true
            }
            val removedFiles = !deleted || platformOr("Cannot clean deleted attachments", false) { chat.cleanDeletedMedia(activity) }
            if (deleted) {
                platformOr("Cannot refresh scheduled SMS", Unit) { ScheduledSms.rearm(activity.engine) }
                CallerSms.changed()
            }
            activity.runOnUiThread {
                if (!isOpen()) return@runOnUiThread
                deleting = false
                if (deleted) {
                    selected = null
                    if (clear || mediaDraft?.identity in ids) setMediaDraft(null)
                    showThread(if (clear) emptyList() else lastThread.filterNot { it.identity in ids })
                    if (!removedFiles) activity.toast("Attachment cleanup will retry.")
                } else activity.toast("Couldn’t delete the messages.")
                renderSelection()
                updateSendButton()
                load()
            }
        }
    }

    private fun viewAttachment(file: Attachment) {
        closeInputPanels()
        activity.openChatMedia(file)
    }

    private fun showActions() {
        closeInputPanels()
        tools.show(
            draft = input.text.toString().trim(), sim = chosenSim ?: effectiveSim, withAttachment = mediaDraft != null,
            attach = ::stageAttachment,
            insert = { text -> if (isOpen()) insert(if (input.text.isBlank()) text else "\n$text") }
        )
    }

    private fun pickGalleryPhoto() {
        if (changingAttachment || submitting) return
        closeInputPanels()
        activity.pickChatAttachment(AttachmentKind.GALLERY, ::stageAttachment)
    }

    private fun stageAttachment(file: Attachment) {
        if (!isOpen() || changingAttachment || submitting || deleting) return
        changingAttachment = true
        val caption = input.text.toString().trim()
        updateSendButton()
        setStatus("Saving attachment…")
        activity.tasks.execute {
            val staged = attachmentOr("Cannot save the chat attachment", null) {
                val saved = AttachmentFiles.saveInChat(activity, file)
                val previous = try {
                    chat.stageAttachment(key, number, caption, saved)
                } catch (error: Exception) {
                    AttachmentFiles.file(activity, saved).delete()
                    throw error
                }
                if (previous != null && previous.token != saved.token) AttachmentFiles.file(activity, previous).delete()
                if (!file.inChat) AttachmentFiles.file(activity, file).delete()
                chat.mediaDraft(key)?.toBubble()
            }
            activity.runOnUiThread {
                if (!isOpen()) return@runOnUiThread
                changingAttachment = false
                setStatus(if (staged == null) "Couldn’t save the attachment." else "")
                if (staged != null) {
                    setMediaDraft(staged)
                    replaceBubble(staged.copy(body = input.text.toString().trim()), replaceDraft = true)
                    CallerSms.changed()
                }
                updateSendButton()
                load()
            }
        }
    }

    private fun setMediaDraft(message: SmsMessage?, restoreCaption: Boolean = false) {
        val changed = mediaDraft?.localId != message?.localId
        mediaDraft = message
        if (changed) {
            if (restoreCaption && message != null && input.text.isBlank()) input.setText(message.body)
            renderDraftControls()
        }
    }

    private fun persistCaption() {
        val id = mediaDraft?.localId ?: return
        val caption = input.text.toString().trim()
        activity.tasks.execute {
            platformOr("Cannot save the attachment caption", Unit) { chat.saveAttachmentCaption(id, caption) }
        }
    }

    private fun replaceBubble(message: SmsMessage, replaceDraft: Boolean = false) {
        val updated = lastThread.filterNot {
            (message.identity != null && it.identity == message.identity) ||
                (replaceDraft && it.status == SmsReplyStatus.DRAFT)
        } + message
        showThread(updated.sortedBy { it.timestamp }, jumpToLatest = true)
    }

    private fun discardDraft() {
        val message = mediaDraft ?: return
        val id = message.localId ?: return
        val file = message.attachment ?: return
        if (changingAttachment || submitting) return
        changingAttachment = true
        updateSendButton()
        activity.tasks.execute {
            val removed = platformOr("Cannot remove the attachment draft", false) { chat.discardAttachment(id, key) }
            if (removed) AttachmentFiles.file(activity, file).delete()
            activity.runOnUiThread {
                if (!isOpen()) return@runOnUiThread
                changingAttachment = false
                if (removed) {
                    setMediaDraft(null)
                    showThread(lastThread.filterNot { it.localId == id })
                    CallerSms.changed()
                } else activity.toast("Couldn’t remove the attachment.")
                load()
                updateSendButton()
            }
        }
    }

    private fun renderDraftControls() {
        attachmentArea.removeAllViews()
        mediaDraft?.attachment?.let { file ->
            attachmentArea.addView(ui.row().apply {
                val transport = if (MediaRelay.enabled(activity)) MediaRelay.transportLabel(activity) else "MMS"
                addView(ui.text("$transport · ${file.name}", 13, ui.palette.muted).apply { maxLines = 2 }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.button("Remove") { discardDraft() })
            })
        }
        input.hint = if (mediaDraft == null) "Message" else "Caption (optional)"
        updateSendAccess()
    }

    private fun renderLiveShare() {
        liveArea.removeAllViews()
        if (LocationShareService.activeNumber?.let(identity::key) == key) {
            liveArea.addView(ui.button("Stop live SMS location") { LocationShareService.stop(activity) })
        }
    }

    private fun insert(value: String) {
        val start = input.selectionStart.coerceAtLeast(0)
        val end = input.selectionEnd.coerceAtLeast(0)
        val oldLength = input.length()
        val from = minOf(start, end)
        val to = maxOf(start, end)
        input.text.replace(from, to, value)
        input.setSelection((from + input.length() - (oldLength - (to - from))).coerceIn(0, input.length()))
    }

    private fun toggleEmoji() {
        if (emojiCategory >= 0) {
            closeEmoji()
            input.requestFocus()
            activity.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        } else {
            pauseVoiceInput()
            hideKeyboard()
            showEmoji(0)
        }
    }

    private fun showEmoji(category: Int) {
        emojiCategory = category
        emojiArea.removeAllViews()
        emojiArea.addView(emojiPicker(ui, category, ::showEmoji, ::insert))
    }

    private fun closeEmoji() {
        if (emojiCategory < 0) return
        emojiCategory = -1
        emojiArea.removeAllViews()
    }

    private fun toggleVoiceInput() {
        if (voicePanel != null) {
            pauseVoiceInput()
            return
        }
        closeEmoji()
        hideKeyboard()
        input.clearFocus()
        activity.withChatMicrophone {
            if (!isOpen() || composerAction(input.text, mediaDraft != null) != ComposerAction.MICROPHONE) return@withChatMicrophone
            val panel = VoiceInputPanel(activity, insert = { fillFromVoice(it, send = false) },
                send = { fillFromVoice(it, send = true) }, attach = {
                    pauseVoiceInput()
                    stageAttachment(it)
                }, close = ::pauseVoiceInput)
            voicePanel = panel
            voiceArea.addView(ui.space(7))
            voiceArea.addView(panel.view)
            panel.start()
        }
    }

    fun pauseVoiceInput() {
        val panel = voicePanel ?: return
        voicePanel = null
        panel.close()
        voiceArea.removeAllViews()
    }

    private fun fillFromVoice(text: String, send: Boolean) {
        pauseVoiceInput()
        if (!isOpen()) return
        if (input.text.isBlank()) {
            input.setText(text)
            input.setSelection(input.length())
        } else insert(" $text")
        if (send) submit() else {
            input.requestFocus()
            activity.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeInputPanels() {
        pauseVoiceInput()
        closeEmoji()
        hideKeyboard()
    }

    private fun hideKeyboard() {
        activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun setStatus(value: String) {
        sendStatus.text = value
        sendStatus.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateSendButton() {
        val action = composerAction(input.text, mediaDraft != null)
        val enabled = !submitting && !changingAttachment && !deleting &&
            (action != ComposerAction.SMS || CallerSms.supported(activity))
        inputBar.render(action, enabled)
    }

    private fun isOpen() = panel?.parent != null && !activity.isDestroyed && !activity.isFinishing
}

internal data class SmsDraft(
    val number: String, val name: String?, val text: String, val sim: Int?, val attachment: Attachment? = null
)
