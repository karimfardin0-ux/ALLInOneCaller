package app.peacemode

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

internal enum class Page(val title: String, val tab: String, val icon: String) {
    HOME("PeaceMode", "Focus", "SHIELD"),
    CIRCLE("Priority Circle", "Circle", "CIRCLE"),
    INBOX("Inbox", "Inbox", "INBOX"),
    CALLS("Calls", "Calls", "PHONE"),
    CLOCK("Clock", "Clock", "CLOCK"),
    CONTACT_RULE("Single-contact calls", "", "CIRCLE"),
    SETTINGS("Settings", "", "SETTINGS")
}

class MainActivity : Activity() {
    internal lateinit var ui: PeaceUi
        private set
    internal lateinit var engine: PeaceEngine
        private set
    internal lateinit var audio: GreetingAudio
        private set
    internal val tasks = Executors.newSingleThreadExecutor()
    private lateinit var forms: PeaceForms
    private lateinit var callsPage: CallsPage
    private lateinit var inboxMessages: InboxMessages
    // An add-call picker is a separate MainActivity instance in the in-call task.
    // It can never fall through to ordinary dialing, even if the held line disappears.
    internal var addCallToken: String? = null
        private set
    private var page = Page.HOME
    private val pageHost by lazy { FrameLayout(this) }
    private var pageRoot: View? = null
    private var smsScreen: View? = null
    private var smsThread: View? = null
    private var restoreSmsScreen = false
    private var active: Session? = null
    private var screenScroll: ScrollView? = null
    private val warmTabs = mutableMapOf<Page, WarmTab>()
    private var statisticsPanel: LinearLayout? = null
    private var unreadCalls = 0
    private var clockLabel: TextView? = null
    private var ring: TimerRing? = null
    private var heartbeat = 0
    private var statisticsDays = 7
    private var customDates: Pair<LocalDate, LocalDate>? = null
    private var inboxLimit = 50
    private var audioMode: String? = null
    private var contactAccessRequest: (() -> Unit)? = null
    private var callHistoryAccessRequest: (() -> Unit)? = null
    private var smsComposer: SmsComposer? = null
    private var mediaPreview: Dialog? = null
    private var previewAttachment: Attachment? = null
    internal val notes by lazy { ChatNotes(this) }
    private var attachmentResult: ((Attachment) -> Unit)? = null
    private var cameraFile: Attachment? = null
    private var locationResult: (() -> Unit)? = null
    private var microphoneResult: (() -> Unit)? = null
    private val inboxSmsObserver: () -> Unit = {
        previewAttachment?.takeIf { it.inChat }?.let {
            val exists = attachmentOr("Cannot check the chat preview", false) { AttachmentFiles.file(this, it).isFile }
            if (!exists) {
                mediaPreview?.dismiss()
                mediaPreview = null
                previewAttachment = null
            }
        }
        inboxMessages.refreshThreads()
        if (page == Page.INBOX && currentFocus !is EditText && !isFinishing && !isDestroyed) {
            warmTabs.remove(Page.INBOX)
            render(keepScroll = true)
        } else if (page != Page.INBOX) warmTabs.remove(Page.INBOX)
    }
    private var restoredSmsDraft: SmsDraft? = null
    private var contactReplyDraft: Pair<List<String>, String>? = null
    private var launchFailed = false
    private var initialLaunch = true
    private var displayedUnknownProtection: Boolean? = null
    private var settingsQuery = ""
    private val ringtoneSettings by lazy { RingtoneSettings(this) }
    internal val recordingsSettings by lazy { RecordingsSettings(this) }
    internal val clockRecorderPage by lazy { ClockRecorderPage(this) }
    private var whatsappSetupContinuation = false
    internal val alarmPreview by lazy { ModeAlarmTone(this) }
    private var alarmSoundResult: ((String?, String?) -> Unit)? = null
    private var callReturnBar: View? = null
    private val callObserver: () -> Unit = {
        if (validAddCall()) updateCallBar()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val mediaSyncTick = object : Runnable {
        override fun run() {
            MediaRelay.sync(this@MainActivity)
            handler.postDelayed(this, 5_000L)
        }
    }
    private val mediaSettingsObserver: () -> Unit = {
        if (page == Page.SETTINGS && !isFinishing && !isDestroyed) render(keepScroll = true)
        smsComposer?.refreshAccess()
    }
    private val tick = object : Runnable {
        override fun run() {
            val now = engine.now()
            if (heartbeat++ % 6 == 0 || active?.let { it.remaining(now) <= 0L } == true) {
                val latest = engine.refresh()
                if (latest != active) {
                    active = latest
                    if (page == Page.HOME || page == Page.CLOCK || page == Page.SETTINGS) render(keepScroll = true)
                } else if (page == Page.SETTINGS && displayedUnknownProtection != engine.store.options.unknownProtection) {
                    render(keepScroll = true)
                }
            }
            updateClock()
            handler.postDelayed(this, 500L)
        }
    }

    private val palette get() = ui.palette

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.apply(this)
        super.onCreate(savedInstanceState)
        launchStep {
            ui = PeaceUi(this)
            engine = PeaceEngine.get(this)
            audio = GreetingAudio(this) { message -> runOnUiThread { toast(message) } }
            forms = PeaceForms(this)
            callsPage = CallsPage(this, forms)
            inboxMessages = InboxMessages(this)
            addCallToken = intent.getStringExtra(InCallActivity.EXTRA_ADD_CALL_MODE)
            page = if (addCallToken != null) Page.CALLS else savedInstanceState?.getString("page")?.let { runCatching { Page.valueOf(it) }.getOrNull() } ?: Page.HOME
            restoreSmsScreen = savedInstanceState?.getBoolean("sms_screen") == true
            settingsQuery = savedInstanceState?.getString("settings_query").orEmpty()
            audioMode = savedInstanceState?.getString("audio_mode")
            inboxMessages.query = savedInstanceState?.getString("inbox_message_search").orEmpty()
            callsPage.browsingContacts = savedInstanceState?.getBoolean("browsing_contacts") == true
            restoredSmsDraft = savedInstanceState?.getString("sms_draft_number")?.let { number ->
                val sim = savedInstanceState.getInt("sms_draft_sim", -1).takeIf(::usableSmsId)
                val file = savedInstanceState.getBundle("sms_draft_file")?.let { saved ->
                    val token = saved.getString("token") ?: return@let null
                    val size = saved.getLong("size")
                    val name = saved.getString("name") ?: return@let null
                    val mime = saved.getString("mime") ?: return@let null
                    val available = platformOr("Cannot reopen the message attachment", false) {
                        val path = AttachmentFiles.file(this, token)
                        size > 0 && path.length() == size
                    }
                    Attachment(token, name, mime, size).takeIf { available }
                }
                SmsDraft(number, savedInstanceState.getString("sms_draft_name"),
                    savedInstanceState.getString("sms_draft_text").orEmpty(), sim, file)
            }
            statisticsDays = savedInstanceState?.getInt("statistics_days", 7) ?: 7
            val first = savedInstanceState?.getString("statistics_from")?.let(LocalDate::parse)
            val last = savedInstanceState?.getString("statistics_to")?.let(LocalDate::parse)
            if (first != null && last != null) customDates = first to last
            platformOr("Cannot configure system bars", Unit) { configureWindow() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (launchFailed || !validAddCall()) return
        PeaceInCallService.observers.add(callObserver)
        launchStep {
            active = engine.refresh(force = true)
            unreadCalls = engine.store.unread()
            inboxMessages.invalidateContacts()
            warmTabs.clear()
            render(keepScroll = true)
            if (page == Page.CLOCK) clockRecorderPage.onHostResume()
            if (whatsappSetupContinuation) continueWhatsAppSetup()
            if (initialLaunch) {
                initialLaunch = false
                if (addCallToken == null) handleLaunch(intent)
            }
            if (page == Page.CALLS) refreshCalls()
            if (restoreSmsScreen) {
                restoreSmsScreen = false
                if (page == Page.INBOX) inboxMessages.showThreads()
            }
            val restored = restoredSmsDraft
            if (restored != null) {
                restoredSmsDraft = null
                openSms(restored.number, restored.name, restored.text, restored.sim, restored.attachment)
            } else smsComposer?.refreshAccess()
            inboxMessages.refreshThreads()
            recordingsSettings.onHostResume()
            CallerSms.observers.add(inboxSmsObserver)
            MediaRelay.settingsObservers.add(mediaSettingsObserver)
            MediaRelay.schedule(this)
            MediaRecall.resume(this)
            handler.post(mediaSyncTick)
            tasks.execute {
                platformOr("Cannot refresh scheduled SMS alarm", Unit) { ScheduledSms.rearm(engine) }
                platformOr("Cannot clean deleted attachments", false) { engine.store.chat.cleanDeletedMedia(this) }
                platformOr("Cannot recover interrupted media uploads", Unit) { MediaRelay.recover(this) }
            }
            handler.post(tick)
        }
    }

    override fun onPause() {
        PeaceInCallService.observers.remove(callObserver)
        ringtoneSettings.stopPreview()
        alarmPreview.close()
        clockRecorderPage.onHostPause()
        recordingsSettings.onHostPause()
        handler.removeCallbacks(tick)
        handler.removeCallbacks(mediaSyncTick)
        MediaRelay.settingsObservers.remove(mediaSettingsObserver)
        smsComposer?.pauseVoiceInput()
        mediaPreview?.dismiss()
        mediaPreview = null
        previewAttachment = null
        CallerSms.observers.remove(inboxSmsObserver)
        if (::audio.isInitialized) audio.pause()
        super.onPause()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) addCallToken?.let { PeaceInCallService.live?.cancelAdd(it) }
        ringtoneSettings.close()
        alarmPreview.close()
        recordingsSettings.close()
        clockRecorderPage.close()
        smsComposer?.close()
        if (::inboxMessages.isInitialized) inboxMessages.closeThreads()
        if (::audio.isInitialized) audio.pause()
        if (::callsPage.isInitialized) callsPage.closeDialPad()
        tasks.shutdown()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page.name)
        outState.putBoolean("sms_screen", smsScreen != null)
        outState.putString("settings_query", settingsQuery)
        outState.putString("audio_mode", audioMode)
        if (::callsPage.isInitialized) outState.putBoolean("browsing_contacts", callsPage.browsingContacts)
        if (::inboxMessages.isInitialized) outState.putString("inbox_message_search", inboxMessages.query)
        smsComposer?.snapshot()?.let { sms ->
            outState.putString("sms_draft_number", sms.number)
            outState.putString("sms_draft_name", sms.name)
            outState.putString("sms_draft_text", sms.text)
            outState.putInt("sms_draft_sim", sms.sim ?: -1)
        }
        outState.putInt("statistics_days", statisticsDays)
        customDates?.let { (first, last) ->
            outState.putString("statistics_from", first.toString())
            outState.putString("statistics_to", last.toString())
        }
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (addCallToken != null) return
        setIntent(intent)
        if (!initialLaunch && !launchFailed) handleLaunch(intent)
    }

    @Deprecated("Used for the platform back action on Android 10 and later.")
    override fun onBackPressed() {
        smsComposer?.let { it.back(); return }
        if (::inboxMessages.isInitialized && inboxMessages.handleThreadsBack()) return
        if (page == Page.CALLS && ::callsPage.isInitialized &&
            (callsPage.cancelSelection() || callsPage.clearSearch())) return
        if (page == Page.CLOCK && recordingsSettings.cancelSelection()) return
        if (addCallToken != null) returnFromAddCall()
        else if (page == Page.HOME || launchFailed) super.onBackPressed() else navigate(Page.HOME)
    }

    private inline fun launchStep(action: () -> Unit) {
        try {
            action()
        } catch (error: RuntimeException) {
            showLaunchError(error)
        } catch (error: LinkageError) {
            showLaunchError(error)
        }
    }

    private fun showLaunchError(error: Throwable) {
        launchFailed = true
        handler.removeCallbacks(tick)
        Log.e(PeacePlatform.TAG, "Failed to open PeaceMode", error)
        val details = buildString {
            appendLine("PeaceMode startup error · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            generateSequence(error) { it.cause }.take(4).forEach { cause ->
                appendLine(cause.toString().take(500))
                val frames = cause.stackTrace
                val appFrames = frames.filter { it.className.startsWith("app.peacemode.") }
                (frames.take(5) + appFrames.take(8)).distinct().forEach { appendLine("  $it") }
            }
        }
        val padding = (24 * resources.displayMetrics.density).toInt()
        setContentView(ScrollView(this).apply {
            addView(TextView(this@MainActivity).apply {
                setPadding(padding, padding * 3, padding, padding)
                textSize = 16f
                setTextIsSelectable(true)
                text = "PeaceMode couldn’t open. Copy these details or take a screenshot.\n\n$details"
            })
        })
    }

    private fun configureWindow() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        Appearance.styleSystemBars(window, ui.dark, palette.background)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    private fun handleLaunch(intent: Intent) {
        if (intent.getBooleanExtra("open_sms_inbox", false)) {
            intent.removeExtra("open_sms_inbox")
            navigate(Page.INBOX)
            return
        }
        if (intent.action == Intent.ACTION_SENDTO || intent.action == Intent.ACTION_SEND) {
            val request = platformOr("Cannot read message request", null) { smsRequest(intent) }
            intent.action = Intent.ACTION_MAIN
            intent.data = null
            if (request == null) toast("Enter a single SMS number.")
            else if (request.first.isEmpty()) {
                val recipient = ui.input("", "Recipient").apply { inputType = android.text.InputType.TYPE_CLASS_PHONE }
                val form = ui.form().apply { addView(recipient) }
                ui.sheet("New message", form, actions = listOf(SheetAction("Continue", primary = true) {
                    val number = recipient.text.toString()
                    if (CallerSms.canSendTo(number)) { it.dismiss(); openSms(number, draft = request.second) }
                    else recipient.error = "Enter a valid number"
                }, SheetAction("Cancel")))
            } else openSms(request.first, draft = request.second)
            return
        }
        if (intent.getBooleanExtra("open_recordings", false)) {
            intent.removeExtra("open_recordings")
            clockRecorderPage.openRecorder()
            navigate(Page.CLOCK)
            return
        }
        if (intent.action == Intent.ACTION_DIAL || intent.action == Intent.ACTION_CALL) {
            openDialPad(intent.data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart.orEmpty())
            intent.action = Intent.ACTION_MAIN
            return
        }
        if (intent.action == android.app.NotificationManager.ACTION_AUTOMATIC_ZEN_RULE) navigate(Page.SETTINGS)
        if (intent.getBooleanExtra(PeacePlatform.EXTRA_CHOOSE, false)) {
            intent.removeExtra(PeacePlatform.EXTRA_CHOOSE)
            navigate(Page.HOME)
            forms.chooseMode()
        }
    }

    internal fun openDialPad(number: String = "") {
        navigate(Page.CALLS)
        callsPage.dialPad(number)
    }

    private fun validAddCall(): Boolean {
        val token = addCallToken ?: return true
        if (PeaceInCallService.live?.adding(token) == true) return !isFinishing
        if (!isFinishing) finish()
        return false
    }

    internal fun returnFromAddCall() {
        val token = addCallToken ?: return
        PeaceInCallService.live?.cancelAdd(token)
        if (!isFinishing) finish()
    }

    internal fun placeAdditional(number: String) {
        val token = addCallToken ?: return
        if (!validAddCall()) return
        val service = PeaceInCallService.live ?: return
        if (service.placeAdditional(token, number) || !service.adding(token)) {
            // The in-call activity is directly below us. Its Telecom observer
            // follows the new dialing line and the held peer once connected.
            finish()
        }
    }

    private fun updateCallBar() {
        callReturnBar?.visibility = if (PeaceInCallService.hasLiveCalls()) View.VISIBLE else View.GONE
    }

    internal fun openInCall(number: String? = null, label: String? = null,
        callId: String? = PeaceInCallService.visibleCallId()): Boolean = platformOr("Cannot open the call screen", false) {
        startActivity(inCallIntent(this, callId)
            .putExtra(InCallActivity.DIALED_NUMBER, number)
            .putExtra(InCallActivity.DIALED_LABEL, label))
        if (number != null) InCallActivity.recordOutgoingPreview(number)
        true
    }

    internal fun navigate(destination: Page) = navigate(destination, null)

    private fun navigate(destination: Page, draggedTab: WarmTab?) {
        if (addCallToken != null && destination != Page.CALLS) return
        val oldPage = page
        val changed = oldPage != destination
        if (changed || destination == Page.INBOX) smsComposer?.close()
        if (changed && oldPage == Page.CLOCK) clockRecorderPage.onPageHidden()
        if (changed && oldPage == Page.INBOX) inboxMessages.closeThreads()
        if (changed && oldPage == Page.CALLS) callsPage.cancelSelection()
        if (destination == Page.INBOX && changed) inboxLimit = 50
        if (oldPage == Page.CONTACT_RULE && changed) contactReplyDraft = null
        page = destination
        val from = mainTabs.indexOf(oldPage)
        val to = mainTabs.indexOf(destination)
        if (changed && from >= 0 && to >= 0) {
            render(reuseTab = true, direction = if (draggedTab != null) 0 else if (to > from) 1 else -1,
                draggedTab = draggedTab)
        } else reload()
        if (destination == Page.CLOCK && changed) clockRecorderPage.onHostResume()
        if (destination == Page.CALLS && changed) refreshCalls(skipRecent = true)
    }

    private fun nearbyTab(direction: Int): Page? {
        val current = mainTabs.indexOf(page)
        if (current < 0) return null
        return mainTabs.getOrNull(current + direction)
    }

    internal fun reload(keepScroll: Boolean = false) {
        active = engine.refresh()
        unreadCalls = engine.store.unread()
        warmTabs.clear()
        if (!isFinishing && !isDestroyed) render(keepScroll = keepScroll)
    }

    internal fun start(mode: Mode, minutes: Int, asBreak: Boolean = false, wakeTime: java.time.LocalTime? = mode.wakeTime) {
        active = engine.start(mode.id, minutes, asBreak, wakeTime)
        navigate(Page.HOME)
        val status = engine.status()
        if (!asBreak && mode.alarm.enabled && !status.exact) toast("Timer started. Allow Alarms & reminders for an exact wake-up alarm.")
        else if (!asBreak && mode.quiet && !status.dndAccess) toast("Timer started. Enable Do Not Disturb access to silence notifications.")
    }

    internal fun status() = engine.status()
    internal fun toast(message: String) {
        if (!isFinishing && !isDestroyed) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun render(
        keepScroll: Boolean = false, reuseTab: Boolean = false, direction: Int = 0, draggedTab: WarmTab? = null
    ) {
        val oldScroll = if (keepScroll) screenScroll?.scrollY ?: 0 else 0
        val root = ui.col().apply { setBackgroundColor(palette.background) }
        if (Build.VERSION.SDK_INT >= 30) {
            var searchKeyboardVisible = false
            root.setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                val keyboardVisible = insets.isVisible(WindowInsets.Type.ime())
                // Some gesture keyboards consume Back without sending a key event.
                if (searchKeyboardVisible && !keyboardVisible && page == Page.CALLS && view.hasWindowFocus()) {
                    view.post {
                        if (page == Page.CALLS && view.isAttachedToWindow && view.hasWindowFocus())
                            callsPage.clearSearch(onlyFocused = true)
                    }
                }
                searchKeyboardVisible = keyboardVisible && page == Page.CALLS
                view.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, keyboard.bottom))
                insets
            }
        }
        val returnBar = ui.button("Active call · Tap to return", primary = true) {
            if (addCallToken != null) {
                returnFromAddCall()
                return@button
            }
            val id = PeaceInCallService.visibleCallId()
            if (id == null) updateCallBar()
            else if (!openInCall(callId = id)) toast("Could not reopen the call.")
        }
        callReturnBar = returnBar
        updateCallBar()
        root.addView(returnBar, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(ui.dp(12), ui.dp(4), ui.dp(12), 0)
        })
        root.addView(header())
        val tab = draggedTab ?: tabFor(page, reuseTab)
        clockLabel = tab.clock
        ring = tab.ring
        val content = tab.content
        (content.parent as? android.view.ViewGroup)?.removeView(content)
        content.animate().cancel()
        content.translationX = 0f
        content.alpha = 1f
        screenScroll = tab.scroll

        val index = if (addCallToken == null) mainTabs.indexOf(page) else -1
        val indicator = SectionIndicator(this, palette.accent, mainTabs.size).apply { pagePosition = index.toFloat() }
        val previews = mutableMapOf<Int, WarmTab>()
        fun preview(step: Int): WarmTab? {
            val target = mainTabs.getOrNull(index + step) ?: return null
            return previews.getOrPut(step) {
                tabFor(target, reuseTab = true).also {
                    if (target == Page.CALLS) callsPage.load(skipRecent = true)
                }
            }
        }
        val section = if (index < 0) FrameLayout(this).apply {
            addView(content, FrameLayout.LayoutParams(-1, -1))
        } else SectionPager(this, content,
            hasPage = { nearbyTab(it) != null },
            pageAt = { preview(it)?.content },
            onProgress = { indicator.pagePosition = index + it },
            onPageSelected = { step ->
                val destination = nearbyTab(step)
                if (destination != null) {
                    root.tapFeedback()
                    navigate(destination, previews[step])
                }
            }
        )
        root.addView(section, LinearLayout.LayoutParams(-1, 0, 1f))
        if (addCallToken == null) {
            root.addView(ui.rule())
            root.addView(FrameLayout(this).apply {
                addView(bottomBar(), FrameLayout.LayoutParams(-1, -2))
                addView(indicator, FrameLayout.LayoutParams(-1, ui.dp(3), Gravity.TOP))
            })
        }
        if (pageHost.parent == null) setContentView(pageHost)
        pageRoot?.let(pageHost::removeView)
        pageRoot = root
        root.visibility = if (smsScreen == null && smsThread == null) View.VISIBLE else View.GONE
        pageHost.addView(root, 0, FrameLayout.LayoutParams(-1, -1))
        root.requestApplyInsets()
        if (oldScroll > 0) tab.scroll?.let { scroll -> scroll.post { scroll.scrollTo(0, oldScroll) } }
        if (direction != 0) {
            val logical = if (root.layoutDirection == View.LAYOUT_DIRECTION_RTL) -direction else direction
            content.translationX = ui.dp(35) * logical.toFloat()
            content.alpha = .86f
            content.animate().translationX(0f).alpha(1f).setDuration(150L)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        updateClock()
        if (index >= 0) root.postDelayed({
            if (root.isAttachedToWindow && !isFinishing && !isDestroyed) {
                if (index > 0) preview(-1)
                if (index < mainTabs.lastIndex) preview(1)
            }
        }, 180L)
    }

    private fun tabFor(destination: Page, reuseTab: Boolean): WarmTab {
        if (reuseTab) warmTabs[destination]?.takeIf {
            destination != Page.CLOCK || SystemClock.uptimeMillis() - it.createdAt < 4_000L
        }?.let { return it }
        return buildTab(destination).also {
            if (destination == Page.CALLS || destination == Page.CLOCK) warmTabs[destination] = it
        }
    }

    private fun buildTab(destination: Page): WarmTab {
        val previousClock = clockLabel
        val previousRing = ring
        clockLabel = null
        ring = null
        val contactsBrowser = destination == Page.CALLS && callsPage.browsingContacts
        val bottomPadding = when {
            contactsBrowser || destination == Page.CLOCK -> 0
            destination == Page.INBOX -> INBOX_ACTION_SIZE + INBOX_ACTION_MARGIN + 12
            destination == Page.CALLS -> 90
            else -> 24
        }
        val recents = destination == Page.CALLS && !contactsBrowser
        val body = ui.col().apply {
            setPaddingRelative(ui.dp(20), ui.dp(8), ui.dp(if (recents) 26 else 20), ui.dp(bottomPadding))
        }
        var inboxSearch: EditText? = null
        when (destination) {
            Page.HOME -> home(body)
            Page.CIRCLE -> contacts(body)
            Page.INBOX -> inboxSearch = inbox(body, if (page == Page.INBOX) inboxLimit else 50)
            Page.CALLS -> callsPage.show(body)
            Page.CLOCK -> clockRecorderPage.install(body)
            Page.CONTACT_RULE -> contactRule(body)
            Page.SETTINGS -> settings(body)
        }
        val scroll = if (contactsBrowser || destination == Page.CLOCK) null else ui.scroll(body)
        val content = when (destination) {
            Page.CALLS -> if (contactsBrowser) body else callsPage.recentsViewport(requireNotNull(scroll))
            Page.INBOX -> inboxViewport(requireNotNull(scroll), requireNotNull(inboxSearch))
            Page.CLOCK -> body
            else -> ui.attachFastScroller(requireNotNull(scroll))
        }
        updateClock()
        val tab = WarmTab(content, scroll, SystemClock.uptimeMillis(), clockLabel, ring)
        clockLabel = previousClock
        ring = previousRing
        return tab
    }

    private data class WarmTab(
        val content: View, val scroll: ScrollView?, val createdAt: Long, val clock: TextView?, val ring: TimerRing?
    )

    private fun header(): LinearLayout = ui.row().apply {
        setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(5))
        if (page == Page.HOME) {
            addView(brandMark(40))
            addView(ui.horizontalSpace(10))
        } else if (page == Page.SETTINGS || page == Page.CONTACT_RULE) {
            addView(ui.iconButton("Back to focus", "BACK") { navigate(Page.HOME) })
            addView(ui.horizontalSpace(10))
        }
        val request = addCallToken
        if (request != null) {
            addView(ui.headline("Add call", 24), ui.weighted())
            addView(ui.button("Cancel") { returnFromAddCall() })
            return@apply
        }
        addView(ui.headline(page.title, if (page == Page.HOME) 24 else 25), ui.weighted())
        if (page == Page.CALLS && !callsPage.browsingContacts) {
            addView(ui.iconButton("Call history options", "MORE") { callsPage.showHistoryMenu() })
            addView(ui.horizontalSpace(6))
        }
        if (page != Page.SETTINGS) addView(ui.iconButton("Settings", "SETTINGS") { navigate(Page.SETTINGS) })
    }

    private fun bottomBar(): LinearLayout = ui.row().apply {
        setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(6))
        setBackgroundColor(palette.background)
        val unread = unreadCalls
        mainTabs.forEach { destination ->
            val selected = destination == page
            val color = if (selected) palette.accent else palette.mutedOnBackground
            val item = ui.col().apply {
                gravity = Gravity.CENTER
                isSelected = selected
                background = ui.ripple(if (selected) palette.accentSurface else palette.background, 13)
                minimumHeight = ui.dp(52)
                contentDescription = if (destination == Page.INBOX && unread > 0) "Inbox, $unread unread" else destination.tab
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                with(ui) { makeButton { if (page != destination) navigate(destination) } }
                addView(ui.glyph(destination.icon, color), LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)))
                addView(ui.space(4))
                addView(ui.text(destination.tab, 12, color, true).apply {
                    if (selected) typeface = ui.textStyle.boldTypeface
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            addView(item, ui.weighted().apply { marginStart = ui.dp(2); marginEnd = ui.dp(2) })
        }
    }

    private fun home(body: LinearLayout) {
        val live = active
        body.addView(if (live == null) standbyCard() else activeCard(live))
        val now = System.currentTimeMillis()
        engine.store.modeAlarms.ringing(now)?.let { alarm ->
            body.addView(ui.space(8))
            body.addView(ui.button("Open ${alarm.name} alarm") { startActivity(modeAlarmScreen(this, alarm.id)) })
        }
        engine.store.modeAlarms.snoozed(now)?.let { alarm ->
            body.addView(ui.space(8))
            body.addView(ui.card().apply {
                addView(ui.note("${alarm.name} alarm snoozed until ${formatClock(alarm.triggerAt)}"))
                addView(ui.button("Cancel snooze") {
                    finishModeAlarm(this@MainActivity, alarm.id, snooze = false)
                    reload()
                })
            })
        }
        if (live?.isProtecting == true) {
            val status = status()
            val mode = engine.store.modes().firstOrNull { it.id == live.modeId }
            val issue = when {
                mode?.quiet == true && (!status.dndAccess || !status.dndRuleEnabled) -> "Notification silencing needs Do Not Disturb access."
                mode?.quiet == true && status.dndRuleRunning == false -> "Check the PeaceMode rule in Android’s Do Not Disturb settings."
                mode?.calls == CallPolicy.DELAYED_REJECT && !holdsDialerRole(this@MainActivity) ->
                    "Set PeaceMode as default Phone for delayed decline."
                mode?.calls != CallPolicy.RING && !status.screeningEnabled && !holdsDialerRole(this@MainActivity) ->
                    "Enable the default Phone or call-screening role."
                mode?.calls != CallPolicy.RING && !status.contacts && !holdsDialerRole(this@MainActivity) ->
                    "Grant Contacts access to screen saved callers."
                !status.exact -> "Expiry may be delayed while the phone is idle."
                else -> null
            }
            if (issue != null) {
                body.addView(ui.space(9))
                body.addView(ui.button(issue) { navigate(Page.SETTINGS) })
            }
        }
        body.addView(ui.space(12))
        val tools = ui.row()
        tools.addView(ui.button("Priority Circle") { navigate(Page.CIRCLE) }, ui.weighted())
        tools.addView(ui.horizontalSpace(8))
        tools.addView(ui.button("Single contact") { navigate(Page.CONTACT_RULE) }, ui.weighted())
        body.addView(tools)

        val modes = engine.store.modes()
        val (scheduled, manual) = modes.partition { it.schedule != null }
        body.addView(ui.section("Scheduled modes"))
        scheduled.forEach { mode ->
            body.addView(modeRow(mode))
            body.addView(ui.space(6))
        }
        body.addView(ui.button("Create scheduled mode") { forms.editMode(Mode.custom(), creating = true, createScheduled = true) })
        if (scheduled.any { it.schedule?.enabled == true } && !status().exact) {
            body.addView(ui.space(8))
            body.addView(ui.button("Allow exact schedule timing") { askExact() })
        }

        body.addView(ui.section("Your modes"))
        manual.forEach { mode ->
            body.addView(modeRow(mode))
            body.addView(ui.space(6))
        }
        body.addView(ui.button("Create custom mode") { forms.editMode(Mode.custom(), creating = true) })
        if (modes.count { !it.custom } < Mode.builtIns.size) {
            body.addView(ui.space(6))
            body.addView(ui.button("Restore built-in mode") { forms.restoreBuiltIn() })
        }
    }

    private fun standbyCard(): LinearLayout = hero().apply {
        addView(brandMark(48))
        addView(ui.space(12))
        addView(ui.headline("Protect My Time", 37))
        addView(ui.space(8))
        addView(ui.text("Choose when you’re available and who can reach you.", 15, palette.muted))
        addView(ui.space(14))
        addView(ui.button("Choose a mode", primary = true) { forms.chooseMode() })
    }

    private fun activeCard(session: Session): LinearLayout = hero().apply {
        engine.store.modes().firstOrNull { it.id == session.modeId }?.let { mode ->
            onPeaceLongClick { forms.confirmDeleteMode(mode); true }
        }
        val isBreak = session.kind == SessionKind.BREAK
        addView(ui.headline(if (isBreak) "Study break" else session.modeName, 29))
        val summary = when {
            session.isPaused -> "Paused"
            isBreak -> "Study break in progress"
            session.isScheduled -> "Scheduled protection"
            else -> "Protection in progress"
        }
        addView(ui.space(5))
        addView(ui.text(summary, 14, palette.muted))
        val clock = FrameLayout(this@MainActivity)
        val wheel = TimerRing(this@MainActivity)
        ring = wheel
        val diameter = ui.dp(140)
        clock.addView(wheel, FrameLayout.LayoutParams(diameter, diameter, Gravity.CENTER))
        val label = ui.text("", 38, palette.text, true).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        }
        clockLabel = label
        clock.addView(label, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        addView(ui.space(7))
        addView(clock, LinearLayout.LayoutParams(-1, diameter))
        addView(ui.space(6))
        val timeNote = when {
            session.isPaused && session.isWallTimed -> "Protection paused · Ends at ${formatClock(session.endsAt)}"
            session.isPaused -> "Countdown resumes when you tap Resume"
            else -> "Ends at ${formatClock(session.expectedEnd(engine.now()))}"
        }
        addView(ui.text(timeNote, 14, palette.muted).apply {
            gravity = Gravity.CENTER
        })
        addView(ui.space(11))
        addView(ui.button(if (session.isPaused) "Resume" else "Pause", primary = true) {
            engine.setPaused(session.id, !session.isPaused)
            reload()
        })
        addView(ui.space(7))
        val controls = ui.row()
        controls.addView(ui.button("End") {
            engine.stop(session.id)
            reload()
        }, ui.weighted())
        if (!session.isScheduled) {
            controls.addView(ui.horizontalSpace(7))
            controls.addView(ui.button("+10 min") { engine.extend(session.id); reload() }, ui.weighted())
        }
        controls.addView(ui.horizontalSpace(7))
        controls.addView(ui.button("Switch") { forms.chooseMode() }, ui.weighted())
        addView(controls)
    }

    private fun brandMark(size: Int) = ImageView(this).apply {
        setImageResource(R.mipmap.ic_launcher)
        layoutParams = LinearLayout.LayoutParams(ui.dp(size), ui.dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun hero(): LinearLayout = ui.card(19).apply {
        setPadding(ui.dp(19), ui.dp(15), ui.dp(19), ui.dp(15))
    }

    private fun modeRow(mode: Mode): LinearLayout = ui.row().apply {
        val delete = View.OnLongClickListener { forms.confirmDeleteMode(mode); true }
        onPeaceLongClick(delete)
        setPadding(ui.dp(10), ui.dp(3), ui.dp(8), ui.dp(3))
        background = ui.shape(palette.surface, 16, palette.line)
        val timing = mode.schedule?.let { schedule ->
            val label = schedule.windowLabel()
            if (schedule.enabled) label else "Schedule off · $label"
        } ?: mode.wakeTime?.let { "Ends at ${formatWakeTime(it)}" } ?: durationText(mode.minutes * MINUTE)
        val detail = ui.row().apply {
            contentDescription = "Edit ${mode.name}, $timing"
            background = ui.ripple(palette.surface, 13)
            with(ui) { makeButton { forms.editMode(mode) } }
            onPeaceLongClick(delete)
            addView(ui.iconTile(mode.icon.name, fill = palette.raised, size = 45))
            addView(ui.horizontalSpace(11))
            val text = ui.col().apply {
                addView(ui.text(mode.name, 17, medium = true))
                addView(ui.space(4))
                addView(ui.text(timing, 13, palette.muted))
            }
            addView(text, ui.weighted())
        }
        addView(detail, ui.weighted())
        addView(ui.horizontalSpace(8))
        val startLabel = if (mode.schedule == null) "Start" else "Start now"
        addView(ui.button(startLabel) { forms.startWithDuration(mode) }.apply {
            contentDescription = "Start ${mode.name}"
            onPeaceLongClick(delete)
        })
    }

    private fun updateClock() {
        val label = clockLabel ?: return
        val session = active ?: return
        val now = engine.now()
        val remaining = session.remaining(now).coerceAtLeast(0L)
        val total = session.totalDuration().coerceAtLeast(1L)
        val clock = countdown(remaining)
        if (label.text != clock) label.text = clock
        ring?.progress = remaining.toFloat() / total
    }

    private fun contacts(body: LinearLayout) {
        body.addView(ui.note("Choose who can reach you during protected time. Your selection stays on this device."))
        val state = status()
        if (!state.contacts) body.addView(ui.button("Allow Contacts access") { askContacts() })
        body.addView(ui.button("Add from Contacts", primary = true) { forms.chooseContact() })
        body.addView(ui.space(8))
        val people = engine.store.contacts().sortedBy { it.name.lowercase(Locale.getDefault()) }
        if (people.isEmpty()) body.addView(empty("CIRCLE", "Your circle is empty", "Add a contact and choose Always Allowed, Emergency, or specific modes."))
        people.forEach { person ->
            val settings = buildList {
                if (person.always) add("Always allowed")
                if (person.emergency) add("Emergency")
                addAll(engine.store.modes().filter { it.id in person.modes }.map { it.name })
            }.joinToString(" · ").ifBlank { "No bypass configured" }
            val detail = listOf(person.label, settings, "${person.numbers.size} phone number(s)").filter { it.isNotBlank() }.joinToString(" · ")
            body.addView(listCard(person.name, detail, "CIRCLE") { forms.editContact(person) })
            body.addView(ui.space(7))
        }
        body.addView(ui.section("Emergency override"))
        body.addView(repeatPanel())
    }

    private fun repeatPanel(): LinearLayout = ui.card().apply {
        val options = engine.store.options
        addView(ui.text(if (options.repeatEnabled) "Repeat calls may ring" else "Repeat override is off", 17, medium = true))
        addView(ui.space(5))
        addView(ui.note(if (options.repeatEnabled)
            "Call ${options.repeatTrigger} within ${options.repeatMinutes} min can ring once per caller in that window."
            else "An eligible caller can ring on their second or third attempt within the window you set."))
        addView(ui.button("Edit repeat rule") { forms.editEmergency() })
    }

    private fun contactRule(body: LinearLayout) {
        val rule = engine.store.contactRule()
        val access = status()
        body.addView(ui.note("Handle one contact’s calls independently of your modes. The rule stays active until you switch it off."))
        body.addView(ui.card().apply {
            if (rule == null) {
                addView(ui.button("Choose a contact", primary = true) { forms.chooseRuleContact() })
                return@apply
            }
            addView(ui.headline(rule.name, 23))
            addView(ui.button("Change contact") { forms.chooseRuleContact() })
            addView(ui.space(10))
            addView(ui.button(rule.calls.display(rule.declineSeconds)) { forms.chooseContactPolicy(rule) })
            addView(ui.toggle("Use single-contact rule", rule.enabled) { enabled ->
                engine.store.contactRule()?.let { engine.saveContactRule(it.copy(enabled = enabled)) }
            })
            addView(ui.note("This rule takes priority over mode policies and Priority Circle for this contact."))
            if (!holdsDialerRole(this@MainActivity) && rule.calls == CallPolicy.DELAYED_REJECT) {
                addView(ui.button("Set default Phone for delayed decline") { askDialerRole() })
            } else if (!holdsDialerRole(this@MainActivity) && !access.screeningEnabled) {
                addView(ui.note("Call screening or default Phone access is required for this rule."))
                if (access.screeningAvailable) addView(ui.button("Set up call screening") { askCallRole() })
            }
            if (!access.contacts) addView(ui.button("Allow Contacts access") { askContacts() })
            addView(ui.rule())
            addContactReplyEditor(this, rule)
        })
    }

    private fun addContactReplyEditor(card: LinearLayout, rule: ContactRule) = with(card) {
        addView(ui.section("Auto-Reply SMS Message"))
        addView(ui.note("This message uses your SIM’s SMS plan when the rule declines a call."))
        val setup = ui.col()
        fun showSetup(enabled: Boolean) {
            setup.removeAllViews()
            if (enabled && rule.calls.declines) smsAccessNote(setup, requestForModes = false)
        }
        addView(ui.toggle("Send auto-reply SMS on decline", rule.sendSms) { enabled ->
            engine.store.contactRule()?.let { engine.saveContactRule(it.copy(sendSms = enabled)) }
            showSetup(enabled)
        })
        showSetup(rule.sendSms)
        addView(setup)

        val draft = contactReplyDraft?.takeIf { it.first == rule.numbers }?.second
            ?: rule.replyText.takeUnless { it == ContactRule.SMS_MESSAGE }.orEmpty()
        val inherited = engine.store.options.smsDefaultTemplate ?: ContactRule.SMS_MESSAGE
        val input = ui.input(draft, inherited, multiline = true).apply {
            filters = arrayOf(InputFilter.LengthFilter(ContactRule.SMS_LIMIT))
        }
        val counter = ui.text("", 13, palette.muted).apply { gravity = Gravity.END }
        fun updateCounter(length: Int) {
            counter.text = "${length}/${ContactRule.SMS_LIMIT}"
        }
        updateCounter(input.length())
        addView(input)
        addView(ui.space(6))
        addView(ui.smsPlaceholderChips(input, ContactRule.SMS_LIMIT))
        addView(ui.space(6))
        addView(counter)
        addView(ui.space(9))
        val presets = listOf("In an exam, will call back", "Busy right now, text if urgent", "Driving, talk soon")
        presets.forEach { preset ->
            addView(ui.pill(preset).apply {
                minimumHeight = ui.dp(44)
                background = ui.ripple(palette.accentSurface, 22, palette.line)
                with(ui) { makeButton { input.setText(preset); input.setSelection(input.length()) } }
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = ui.dp(5) }
            })
        }
        val save = ui.button("Save message", primary = true) {
            val value = input.text.toString().trim()
            engine.store.contactRule()?.takeIf { it.numbers == rule.numbers }?.let {
                engine.saveContactRule(it.copy(replyText = value.ifEmpty { ContactRule.SMS_MESSAGE }))
                input.setText(value)
                contactReplyDraft = null
                toast(if (value.isEmpty()) "Using the default reply." else "Reply message saved.")
            }
        }
        input.watchText { value ->
            updateCounter(value.length)
            contactReplyDraft = rule.numbers to value
        }
        addView(save)
    }

    private fun inboxViewport(scroll: ScrollView, search: EditText) = FrameLayout(this).apply {
        addView(ui.attachFastScroller(scroll, bottomInset = INBOX_ACTION_SIZE + INBOX_ACTION_MARGIN + 6),
            FrameLayout.LayoutParams(-1, -1))
        fun position(edge: Int) = FrameLayout.LayoutParams(ui.dp(INBOX_ACTION_SIZE), ui.dp(INBOX_ACTION_SIZE),
            Gravity.BOTTOM or edge).apply {
            marginStart = ui.dp(20)
            marginEnd = ui.dp(20)
            bottomMargin = ui.dp(INBOX_ACTION_MARGIN)
        }
        val smsError = ui.note("Couldn’t open SMS conversations. Tap SMS to retry.").apply {
            background = ui.shape(palette.surface, 12, palette.line)
            setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        addView(smsError, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            marginStart = ui.dp(20)
            marginEnd = ui.dp(20)
            bottomMargin = ui.dp(INBOX_ACTION_SIZE + INBOX_ACTION_MARGIN + 6)
        })
        addView(ui.floatingButton("SMS", "MESSAGE", showLabel = true) {
            val opened = platformOr("Cannot open the SMS conversations view", false) { inboxMessages.showThreads(search) }
            if (!opened) inboxMessages.closeThreads()
            smsError.visibility = if (opened) View.GONE else View.VISIBLE
        },
            position(Gravity.START))
        addView(ui.floatingButton("New message", "PLUS") {
            scroll.smoothScrollTo(0, 0)
            inboxMessages.focusSearch(search)
        }, position(Gravity.END))
    }

    internal fun attachSmsThread(view: View) {
        check(pageRoot?.parent === pageHost && !isFinishing && !isDestroyed)
        val previous = smsThread
        pageHost.addView(view, FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        previous?.let(pageHost::removeView)
        smsThread = view
        pageRoot?.visibility = View.GONE
        // Retain the list and its scroll position, but take its toolbar out
        // of the activity hierarchy while a person's conversation is open.
        smsScreen?.takeIf { it.parent === pageHost }?.let(pageHost::removeView)
        view.requestFocus()
        view.requestApplyInsets()
    }

    internal fun detachSmsThread(view: View) {
        if (smsThread !== view) return
        pageHost.removeView(view)
        smsThread = null
        smsScreen?.takeIf { it.parent == null }?.let { pageHost.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        (smsScreen ?: pageRoot)?.apply {
            visibility = View.VISIBLE
            requestApplyInsets()
        }
        if (smsScreen != null && !isFinishing && !isDestroyed) inboxMessages.refreshThreads()
    }

    internal fun attachSmsScreen(view: View): Boolean {
        if (smsThread != null || page != Page.INBOX || isFinishing || isDestroyed ||
            pageRoot?.parent !== pageHost) return false
        pageHost.addView(view, FrameLayout.LayoutParams(-1, -1))
        smsScreen = view
        pageRoot?.visibility = View.GONE
        view.requestFocus()
        view.requestApplyInsets()
        return true
    }

    internal fun detachSmsScreen(view: View) {
        if (smsScreen !== view) return
        pageHost.removeView(view)
        smsScreen = null
        if (smsThread == null) pageRoot?.visibility = View.VISIBLE
    }

    private fun inbox(body: LinearLayout, limit: Int): EditText {
        val search = inboxMessages.showSearch(body)
        body.addView(ui.space(8))
        body.addView(ui.row().apply {
            addView(ui.text("Screened calls", 19, medium = true).apply { isAccessibilityHeading = true }, ui.weighted())
            addView(ui.iconButton("Manage inbox", "MORE") { forms.manageInbox() })
        })
        if (!status().screeningEnabled) {
            body.addView(ui.button("Enable call screening") { askCallRole() })
            body.addView(ui.space(8))
        }
        val entries = engine.store.inbox(limit + 1)
        val whatsappReplies = inboxMessages.whatsappReplies(limit)
        if (whatsappReplies.isNotEmpty()) {
            body.addView(ui.section("WhatsApp auto-replies"))
            whatsappReplies.forEach { reply ->
                body.addView(ui.card(13).apply {
                    addView(ui.row().apply {
                        addView(ui.text(reply.name ?: reply.number, 16, medium = true), ui.weighted())
                        addView(ui.pill(if (reply.source == "call") "WA + SMS" else "WhatsApp"))
                    })
                    addView(ui.note("Sent · ${formatDate(reply.time)}"))
                    addView(ui.text(reply.message, 14, palette.text))
                })
                body.addView(ui.space(7))
            }
        }
        if (entries.isEmpty() && whatsappReplies.isEmpty()) body.addView(empty("INBOX", "No screened calls", "Calls appear as Android delivers them to PeaceMode."))
        entries.take(limit).forEach { event ->
            val status = buildList {
                add(event.action.label)
                if (event.reason !in listOf(CallReason.NORMAL, CallReason.QUIET)) add(event.reason.label)
                if (event.repeated && event.reason != CallReason.REPEAT) add("Repeated")
                event.smsReply?.let { sms ->
                    add(event.smsDeliveredAt?.let { "Delivered ${formatDate(it)}" } ?: sms.label)
                }
                event.whatsappSentAt?.let {
                    add(if (event.smsReply == SmsReplyStatus.SENT || event.smsReply == SmsReplyStatus.DELIVERED) "WA + SMS" else "WhatsApp sent")
                }
                if (!event.isRead) add("Unread")
            }.joinToString(" · ")
            val line = "${event.mode} · ${formatDate(event.time)}\n$status"
            body.addView(listCard(event.name ?: event.number, line, "INBOX") { forms.showCall(event) }.apply {
                addView(ui.horizontalSpace(8))
                addView(ui.iconButton("Send SMS to ${event.name ?: event.number}", "MESSAGE") { openSms(event.number, event.name) })
            })
            body.addView(ui.space(7))
        }
        if (entries.size > limit) body.addView(ui.button("Show more calls") { inboxLimit += 50; render(keepScroll = true) })
        return search
    }

    private fun statistics(body: LinearLayout) {
        val now = engine.now()
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now.wall).atZone(zone).toLocalDate()
        val (first, last) = customDates ?: (today.minusDays(statisticsDays - 1L) to today)
        val range = StatisticsRange(first, last, zone)
        val filters = listOf("1 Day" to 1, "7 Days" to 7, "30 Days" to 30, "Custom Days" to 0)
        filters.chunked(2).forEach { pair ->
            body.addView(ui.row().apply {
                pair.forEachIndexed { index, (label, days) ->
                    if (index > 0) addView(ui.horizontalSpace(8))
                    val selected = if (days == 0) customDates != null else customDates == null && statisticsDays == days
                    addView(ui.button(label, primary = selected) {
                        if (days == 0) chooseStatisticsDates(today, first, last)
                        else {
                            statisticsDays = days
                            customDates = null
                            render(keepScroll = true)
                        }
                    }, ui.weighted())
                }
            })
            body.addView(ui.space(7))
        }
        val format = DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
        body.addView(ui.note(if (first == last) first.format(format) else "${first.format(format)} – ${last.format(format)}"))

        body.addView(ui.note("Counts time while a mode was protecting, including time in the background."))
        val panel = ui.col().apply { addView(ui.note("Loading stats…")) }
        statisticsPanel = panel
        body.addView(panel)
        tasks.execute {
            val result = platformOr("Cannot read protection statistics", null) {
                val input = engine.statisticsInput(range)
                range.summarize(input.history, input.now, input.active) to input.calls
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || statisticsPanel !== panel) return@runOnUiThread
                panel.removeAllViews()
                if (result == null) panel.addView(ui.note("Stats are unavailable. Open this section again to retry."))
                else showStatistics(panel, result.first, result.second)
            }
        }
    }

    private fun showStatistics(body: LinearLayout, totals: ProtectionStatistics, calls: CallCounts) {
        body.addView(ui.card().apply {
            addView(ui.text("Time protected", 15, palette.muted, true))
            addView(ui.space(7))
            addView(ui.headline(measured(totals.total), 40))
            addView(ui.space(6))
            val sleep = totals.byMode[Mode.SLEEP] ?: 0L
            val study = totals.byMode[Mode.STUDY] ?: 0L
            addView(ui.text("Sleep ${measured(sleep)} · Study ${measured(study)}", 14, palette.muted))
        })
        body.addView(ui.section("Protected time"))
        val dates = totals.chart
        val stride = ((dates.size + 5) / 6).coerceAtLeast(1)
        val format = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
        val marks = dates.mapIndexedNotNull { index, bucket ->
            if (index % stride == 0) index to bucket.first.format(format) else null
        }.toMap()
        body.addView(ui.card().apply {
            addView(ui.text("Minutes", 13, palette.muted))
            addView(TrendChart(this@MainActivity, dates.map { it.duration }, marks),
                LinearLayout.LayoutParams(-1, ui.dp(137)))
        })
        body.addView(ui.section("Study & busy sessions"))
        body.addView(details(listOf(
            "Study completed" to totals.completedStudy.toString(),
            "Study focus time" to measured(totals.byMode[Mode.STUDY] ?: 0L),
            "Busy sessions ended" to totals.endedBusy.toString()
        )))
        body.addView(ui.section("Recorded call handling"))
        body.addView(details(listOf("Interruptions handled" to (calls.silenced + calls.declined).toString(),
            "Calls silenced" to calls.silenced.toString(), "Calls declined" to calls.declined.toString())))
    }

    private fun chooseStatisticsDates(today: LocalDate, initialFirst: LocalDate, initialLast: LocalDate) {
        var first = initialFirst
        var last = initialLast
        val body = ui.form()
        val from = ui.button("From · $first") {}
        val to = ui.button("Through · $last") {}
        fun pick(title: String, date: LocalDate, onChosen: (LocalDate) -> Unit) {
            android.app.DatePickerDialog(this, { _, year, month, day -> onChosen(LocalDate.of(year, month + 1, day)) },
                date.year, date.monthValue - 1, date.dayOfMonth).apply {
                setTitle(title)
                datePicker.maxDate = System.currentTimeMillis()
            }.show()
        }
        from.onPeaceClick { pick("Start date", first) { first = it; from.text = "From · $first" } }
        to.onPeaceClick { pick("End date", last) { last = it; to.text = "Through · $last" } }
        body.addView(from)
        body.addView(ui.space(7))
        body.addView(to)
        ui.sheet("Custom days", body, actions = listOf(
            SheetAction("Apply", primary = true) { dialog ->
                if (first > last || last > today) {
                    toast("Choose a valid start and end date through today.")
                } else {
                    customDates = first to last
                    dialog.dismiss()
                    render(keepScroll = true)
                }
            },
            SheetAction("Cancel")
        ))
    }

    private fun settings(body: LinearLayout) {
        val search = ui.input(settingsQuery, "Search settings").apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        val clear = ui.iconButton("Clear settings search", "CLOSE") { search.text.clear() }
        body.addView(ui.row().apply {
            addView(search, ui.weighted())
            addView(clear, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)).apply { marginStart = ui.dp(6) })
        })
        val content = ui.col()
        val empty = ui.note("No settings match your search.")
        body.addView(content)
        body.addView(empty)
        settingsCards(content)
        fun filter(query: String) {
            settingsQuery = query
            clear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
            empty.visibility = if (filterSettings(content, query)) View.GONE else View.VISIBLE
        }
        search.watchText(::filter)
        filter(settingsQuery)
    }

    private fun settingsCards(body: LinearLayout) {
        val permissions = status()
        val dialer = holdsDialerRole(this)
        val dialerAvailable = dialerRoleAvailable(this)
        val needsAndroidSelection = !dialer && dialerRoleAssigned(this)
        body.addView(ui.section("Android access"))
        val phoneDetail = if (needsAndroidSelection) "Android is using another Phone app. Re-select PeaceMode in Default apps."
            else "Use PeaceMode for dialing, incoming calls, and active calls."
        permission(body, "Default Phone app", phoneDetail,
            dialer, available = dialerAvailable,
            actionLabel = if (dialer || needsAndroidSelection || !dialerAvailable) "Open Android default apps" else "Set as default Phone",
            searchTerms = "dialer ROLE_DIALER default apps call screen in-call") { askDialerRole() }
        body.addView(ui.section("Appearance"))
        body.addView(ui.card().apply {
            addView(ui.toggle("Dark mode", ui.dark) { enabled ->
                Appearance.setDark(this@MainActivity, enabled)
                recreate()
            })
            addView(ui.rule())
            addView(appearancePicker("Text style", ui.textStyle.label) { forms.chooseTextStyle() }
                .apply { tag = "font family typeface" })
            addView(ui.rule())
            val background = ui.appearance.darkBackground
            addView(appearancePicker("Dark background", rgbHex(background), background) { forms.chooseDarkBackground() }
                .apply { tag = "theme custom color colour shade" })
        })
        body.addView(ui.section("Permissions & alerts"))
        if (dialer) {
            permission(body, "Phone calls", "Place calls from the PeaceMode dial pad.",
                hasAccess(Manifest.permission.CALL_PHONE)) { askCallsAccess(Manifest.permission.CALL_PHONE) }
            permission(body, "Call history", "Read device call history in Calls.",
                hasAccess(Manifest.permission.READ_CALL_LOG)) { askCallsAccess(Manifest.permission.READ_CALL_LOG) }
            permission(body, "SIM selection", "Discover available calling SIMs.",
                hasAccess(Manifest.permission.READ_PHONE_STATE)) { askCallsAccess(Manifest.permission.READ_PHONE_STATE) }
            if (Build.VERSION.SDK_INT >= 34) {
                permission(body, "Full-screen calls", "Let Android open the call screen from the lock screen.",
                    fullScreenCallsAllowed(this)) {
                    launch(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
                }
            }
            if (Build.MANUFACTURER.equals("realme", ignoreCase = true) ||
                Build.BRAND.equals("realme", ignoreCase = true)) {
                body.addView(ui.card(12).apply {
                    addView(ui.text("Realme call pop-ups", 16, medium = true))
                    addView(ui.note("Allow call notifications. If Realme UI lists Background pop-ups for PeaceMode, allow them in App info or Special app access."))
                    addView(ui.button("Call notification settings") {
                        launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                    })
                    addView(ui.button("Open PeaceMode app info") { appSettings() })
                })
            }
            permission(body, "SMS replies", "Send enabled caller replies using your SMS SIM.",
                CallerSms.hasPermission(this), available = CallerSms.supported(this)) { askCallerSms(false) }
        }
        val soundSettings = !permissions.dndRuleEnabled || permissions.dndRuleRunning == false
        permission(body, "Do Not Disturb",
            if (soundSettings) "Find the PeaceMode rule under Do Not Disturb or Modes in Android’s sound settings."
            else "Silence notification sounds during quiet modes. Phone calls and alarms follow their own settings.",
            permissions.dndAccess && permissions.dndRuleEnabled) {
            launch(Intent(if (soundSettings) Settings.ACTION_SOUND_SETTINGS else Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        permission(body, "Call screening",
            if (permissions.screeningAvailable) "Select PeaceMode as the Caller ID & spam app to apply call policies."
            else "This device does not offer the call-screening role.",
            permissions.screeningEnabled, available = permissions.screeningAvailable) { askCallRole() }
        permission(body, "Contacts", "Choose contacts and apply screening to known numbers.", permissions.contacts) { askContacts() }
        permission(body, "Modify contacts", "Save, edit and delete contacts inside PeaceMode.", hasAccess(Manifest.permission.WRITE_CONTACTS)) {
            val permission = Manifest.permission.WRITE_CONTACTS
            if (hasAccess(permission)) appSettings() else withNativeContactAccess(permission) {}
        }
        permission(body, "Notifications", "Show incoming calls, countdowns, and quick controls.", permissions.notificationAccess) { askNotifications() }
        permission(body, "Alarms & reminders", "Start schedules and end timed modes while Android is idle.", permissions.exact) { askExact() }

        val options = engine.store.options
        body.addView(ui.section("Call automation"))
        displayedUnknownProtection = options.unknownProtection
        body.addView(ui.card().apply {
            addView(ui.toggle("Unknown Number First-Ring Protection", options.unknownProtection) { enabled ->
                engine.saveOptions(engine.store.options.copy(unknownProtection = enabled))
                displayedUnknownProtection = enabled
            })
            addView(ui.note("Silences unsaved callers, then declines. Emergency overrides, single-contact rules and active Focus modes take priority."))
            addView(ui.button("Silence duration · ${options.unknownDeclineSeconds}s") { forms.editUnknownDuration() })
            val smsSetup = ui.col()
            fun showUnknownSmsSetup(enabled: Boolean) {
                smsSetup.removeAllViews()
                if (enabled || !CallerSms.supported(this@MainActivity)) smsAccessNote(smsSetup, requestForModes = false)
            }
            addView(ui.space(8))
            addView(ui.toggle("Automatic SMS for unknown callers", options.unknownSmsEnabled) { enabled ->
                engine.saveOptions(engine.store.options.copy(unknownSmsEnabled = enabled))
                showUnknownSmsSetup(enabled)
                if (enabled && !CallerSms.hasPermission(this@MainActivity)) askCallerSms(requestForModes = false)
            }.apply { isEnabled = CallerSms.supported(this@MainActivity) })
            addView(ui.note("Replies only after this rule declines a call. Uses your reply cooldown."))
            addView(ui.button("Edit unknown-number SMS") { forms.editUnknownSms() })
            addView(smsSetup)
            showUnknownSmsSetup(options.unknownSmsEnabled)
            if (!dialer) addView(ui.button("Set PeaceMode as default Phone") { askDialerRole() })
            if (!hasAccess(Manifest.permission.READ_CONTACTS)) {
                addView(ui.note("Allow Contacts so PeaceMode can identify unsaved numbers."))
                addView(ui.button("Allow Contacts") { askContacts() })
            }
        })
        callerReplies(body, options, permissions.screeningEnabled || dialer)
        forms.hardwareShortcuts(body)
        body.addView(ui.section("Quick controls"))
        body.addView(ui.card().apply {
            addView(ui.toggle("Keypad / Button Vibration", engine.store.buttonVibration) { enabled ->
                engine.store.buttonVibration = enabled
                if (enabled) tapFeedback() else stopAppVibration(this@MainActivity)
                PeaceInCallService.vibrationChanged()
                warmTabs.clear()
            }.apply {
                isHapticFeedbackEnabled = false
                tag = "haptic feedback vibrate keypad buttons tap dial pad"
            })
            addView(ui.note("Light feedback on taps and tab switches. Turning this off also silences vibration for calls, mode alarms and shortcuts."))
            addView(ui.rule())
            addView(ui.toggle("Show status on lock screen", options.lockScreen) { enabled ->
                engine.saveOptions(engine.store.options.copy(lockScreen = enabled))
            })
            addView(ui.note("The Quick Settings tile starts your quick mode, resumes a paused mode, or ends a running mode."))
            val quick = engine.store.quickMode()
            addView(ui.button(quick?.let { "Tile starts ${it.name}" } ?: "Create a mode for the tile") {
                forms.chooseQuickMode()
            })
        })
        body.addView(ui.section("Phone & voicemail"))
        val ringtoneName = IncomingRingtones.displayName(this, engine.store.incomingRingtone)
        body.addView(listCard("Incoming call ringtone", ringtoneName, "PHONE") {
            ringtoneSettings.show()
        })
        body.addView(ui.space(7))
        body.addView(ui.card().apply {
            addView(ui.note("Greetings can be previewed on this device. For callers to hear a recorded greeting and leave a message, use your carrier’s voicemail settings in Phone. Availability varies by carrier."))
            addView(ui.note("Other Do Not Disturb rules, silent ringer settings, hidden numbers, and separate internet calling apps can affect which calls ring."))
            addView(ui.button("Open dial pad") { openDialPad() })
        })
        body.addView(ui.section("Privacy & Messaging"))
        body.addView(ui.card().apply {
            val roles = getSystemService(RoleManager::class.java)
            if (roles?.isRoleAvailable(RoleManager.ROLE_SMS) == true) {
                if (roles.isRoleHeld(RoleManager.ROLE_SMS)) addView(ui.note("PeaceMode is your default SMS app."))
                else addView(ui.button("Set as default SMS app") {
                    launch(roles.createRequestRoleIntent(RoleManager.ROLE_SMS))
                })
                addView(ui.note("Incoming MMS notices are saved. Carrier MMS attachment downloads are unavailable."))
            }
            addView(ui.toggle("Auto-reply on WhatsApp too", engine.store.autoReplyWhatsApp) { enabled ->
                engine.store.autoReplyWhatsApp = enabled
                render(keepScroll = true)
            })
            addView(ui.note("During a protecting mode, PeaceMode can use the same mode reply for WhatsApp messages and declined SIM calls. Inline replies use notification access. Declined-call replies need accessibility and a verified chat. Android may block opening WhatsApp in the background."))
            if (!whatsAppAccessibilityEnabled() || !whatsAppNotificationAccessEnabled()) {
                addView(ui.button("Set up WhatsApp access", primary = true) { setupWhatsAppAccess() })
            } else {
                addView(ui.note("WhatsApp notification and accessibility access are enabled."))
                addView(ui.button("Manage WhatsApp access") { setupWhatsAppAccess() })
            }
            addView(ui.rule())
            addView(ui.toggle("Internet Media Delivery (Photos & Files)", MediaRelay.enabled(this@MainActivity)) {
                MediaRelay.setEnabled(this@MainActivity, it)
            })
            addView(ui.note("Sends photos & files over mobile data/Wi-Fi. Public links are hosted by tmp0.cc and can be opened by anyone with the link."))
            val verified = MediaRelay.session(this@MainActivity)
            addView(ui.button("Internet media setup") {
                showMediaRelaySettings(this@MainActivity)
            })
            val transport = MediaRelay.transportLabel(this@MainActivity)
            addView(ui.note(if (!MediaRelay.usesVerifiedRelay(this@MainActivity)) "$transport · No account needed."
                else verified?.let { "$transport · Verified as ${it.number}" } ?: "$transport · Verification needed."))
            addView(ui.note("Focus settings, call records, contacts and My Notes stay on this device. Carrier SMS still handles regular texts and reply automation."))
        })
        recordingsSettings.addToSettings(body)
        body.addView(ui.section("Wake-up alarms"))
        body.addView(ui.card().apply {
            addView(ui.note(wakeAlarmAccessIssue() ?: "Set Android’s Alarm volume to the level you want to wake up to."))
            addView(ui.button("Open alarm access") { askWakeAlarmAccess() })
        })
    }

    private fun appearancePicker(title: String, value: String, color: Int? = null, action: () -> Unit) = ui.row().apply {
        background = ui.ripple(palette.surface, 12)
        minimumHeight = ui.dp(52)
        setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8))
        contentDescription = "$title. $value"
        addView(ui.text(title, 15, medium = true), ui.weighted())
        addView(ui.horizontalSpace(8))
        if (color != null) {
            addView(ui.colorSwatch(color))
            addView(ui.horizontalSpace(8))
        }
        addView(ui.text(value, 13, palette.muted))
        with(ui) { makeButton(action) }
    }

    private fun callerReplies(body: LinearLayout, options: Options, screeningEnabled: Boolean) {
        body.addView(ui.section("Caller replies"))
        body.addView(ui.card().apply {
            val supported = CallerSms.supported(this@MainActivity)
            val setup = ui.col()
            fun showSetup(enabled: Boolean) {
                setup.removeAllViews()
                if (enabled || !supported) smsAccessNote(setup, requestForModes = true)
                if (enabled && !screeningEnabled) setup.addView(ui.note("Enable call screening or set PeaceMode as the default Phone app to send replies."))
            }
            addView(ui.toggle("Automatic SMS", options.smsReplies) { enabled ->
                if (enabled && !CallerSms.hasPermission(this@MainActivity)) {
                    askCallerSms(requestForModes = true)
                } else {
                    setSmsReplies(enabled)
                    showSetup(enabled)
                }
            }.apply { isEnabled = supported })
            addView(ui.note("Send your availability when a mode silences or declines a call. The cooldown applies to mode, single-contact and unknown-number replies."))
            addView(setup)
            showSetup(options.smsReplies)
            if (supported) {
                val selected = engine.store.callerReplySim
                val line = activeSmsAccounts(this@MainActivity)?.firstOrNull { it.id == selected }
                val label = line?.label ?: if (selected == null) "Automatic" else "Unavailable"
                addView(ui.space(8))
                addView(ui.button("Reply SIM · $label") { chooseCallerReplySim() })
                addView(ui.note(when {
                    selected == null -> "Use the incoming SIM when available, otherwise Android’s SMS default. The chat SIM is separate."
                    line == null -> "The saved line is unavailable. Android’s SMS default may be used."
                    else -> "Use this SIM for automatic caller replies. If inactive, Android’s SMS default may be used."
                }))
            }
        })
        body.addView(ui.space(7))
        body.addView(ui.card().apply {
            addView(ui.text("Reply cooldown", 16, medium = true))
            addView(ui.space(6))
            addView(ui.button(options.smsCooldown.label) { forms.chooseReplyCooldown() })
            addView(ui.button("Reset reply cooldowns") {
                synchronized(engine) { engine.store.resetReplyCooldowns() }
                toast("Reply cooldowns cleared.")
            })
            addView(ui.space(5))
            addView(ui.button("Edit default SMS template") { forms.editDefaultSmsTemplate() })
        })
        body.addView(ui.section("Emergency SMS"))
        body.addView(ui.card().apply {
            addView(ui.toggle("Allow emergency SMS override", options.smsEmergency) { enabled ->
                engine.saveOptions(engine.store.options.copy(smsEmergency = enabled))
                if (enabled && !canReceiveEmergencySms(this@MainActivity)) askReceiveSms()
                else render(keepScroll = true)
            }.apply { isEnabled = CallerSms.supported(this@MainActivity) })
            addView(ui.note("A matching SMS within ${options.smsLookbackMinutes} min of a silenced or declined call lets that number ring for ${options.smsBreakthroughMinutes} min."))
            addView(ui.text(options.smsKeywords.joinToString(" · ").ifEmpty { "No keywords set" }, 14, palette.accent, true))
            addView(ui.space(5))
            addView(ui.button("Edit keywords and timing") { forms.editEmergencySms() })
            if (options.smsEmergency && !canReceiveEmergencySms(this@MainActivity)) {
                addView(ui.note("Needs access to incoming SMS. Availability depends on Android and the installer."))
                addView(ui.button("Allow incoming SMS") { askReceiveSms() })
            }
        })
    }

    private fun chooseCallerReplySim() {
        val accounts = activeSmsAccounts(this).orEmpty()
        val selected = engine.store.callerReplySim
        val body = ui.col()
        lateinit var dialog: android.app.Dialog
        fun option(title: String, subscription: Int?) {
            body.addView(ui.button(title, primary = selected == subscription) {
                if (subscription != null && CallerSms.resolveSim(this, subscription) != subscription) {
                    toast("That SIM is no longer available. Choose another line.")
                } else {
                    engine.store.callerReplySim = subscription
                }
                dialog.dismiss()
                render(keepScroll = true)
            })
            body.addView(ui.space(6))
        }
        option("Automatic · incoming SIM or default", null)
        for (account in accounts) option(account.label, account.id)
        if (!hasAccess(Manifest.permission.READ_PHONE_STATE)) {
            body.addView(ui.button("Allow Phone access to list SIMs") {
                dialog.dismiss()
                askCallsAccess(Manifest.permission.READ_PHONE_STATE)
            })
        } else if (accounts.isEmpty()) {
            body.addView(ui.note("Android did not report an active SIM."))
        }
        body.addView(ui.note("Choose a line with SMS service. Automatic replies use this number and may incur charges."))
        dialog = ui.sheet("Reply SIM", body, actions = listOf(SheetAction("Cancel")))
    }

    private fun smsAccessNote(card: LinearLayout, requestForModes: Boolean) {
        when {
            !CallerSms.supported(this) -> card.addView(ui.note("SMS sending is unavailable on this device."))
            !CallerSms.hasPermission(this) -> card.addView(ui.button("Allow SMS access") { askCallerSms(requestForModes) })
            CallerSms.resolveSim(this, engine.store.callerReplySim) == null ->
                card.addView(ui.note("Select a Reply SIM under Caller replies or choose Android’s default SMS SIM."))
        }
    }

    private fun permission(
        body: LinearLayout, title: String, detail: String, ready: Boolean,
        available: Boolean = true, actionLabel: String? = null, searchTerms: String? = null, action: () -> Unit
    ) {
        body.addView(ui.card(13).apply {
            tag = "android access permission ${searchTerms.orEmpty()}"
            val line = ui.row()
            line.addView(ui.text(title, 16, medium = true), ui.weighted())
            line.addView(ui.text(if (ready) "Allowed" else if (available) "Needs access" else "Unavailable", 14,
                if (ready) palette.onAccent else palette.text, true).apply {
                background = if (ready) ui.shape(palette.accent, 14) else ui.shape(palette.raised, 14, palette.line)
                setPadding(ui.dp(10), ui.dp(7), ui.dp(10), ui.dp(7))
            })
            addView(line)
            addView(ui.note(detail))
            if (available || actionLabel != null) addView(ui.button(actionLabel ?: if (ready) "Manage" else "Enable") { action() }.apply {
                if (actionLabel == null) contentDescription = "${if (ready) "Manage" else "Enable"} $title"
            })
        })
        body.addView(ui.space(7))
    }

    private fun listCard(title: String, detail: String, glyph: String, action: () -> Unit) =
        ui.row().apply {
            setPadding(ui.dp(13), ui.dp(14), ui.dp(13), ui.dp(14))
            background = ui.ripple(palette.surface, 16, palette.line)
            with(ui) { makeButton(action) }
            addView(ui.glyph(glyph, palette.accent), LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)))
            addView(ui.horizontalSpace(12))
            addView(ui.col().apply {
                addView(ui.text(title, 17, medium = true))
                addView(ui.space(5))
                addView(ui.text(detail, 13, palette.muted))
            }, ui.weighted())
        }

    private fun empty(glyph: String, title: String, detail: String) = ui.card().apply {
        addView(ui.glyph(glyph, palette.accent), LinearLayout.LayoutParams(ui.dp(25), ui.dp(25)))
        addView(ui.space(9))
        addView(ui.text(title, 18, medium = true))
        addView(ui.space(4))
        addView(ui.note(detail))
    }

    private fun details(rows: List<Pair<String, String>>) = ui.card(12).apply {
        rows.forEachIndexed { index, (label, value) ->
            if (index > 0) addView(ui.rule())
            addView(ui.row().apply {
                minimumHeight = ui.dp(44)
                addView(ui.text(label, 15, palette.muted), ui.weighted())
                addView(ui.text(value, 16, medium = true))
            })
        }
    }

    internal fun askCallRole() {
        val state = status()
        if (!state.screeningAvailable) {
            toast("Call screening is unavailable on this device.")
        } else if (state.screeningEnabled) {
            launch(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } else {
            val opened = platformOr("Cannot request call screening role", false) {
                val manager = getSystemService(RoleManager::class.java)
                val request = manager?.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
                    ?: return@platformOr false
                startActivityForResult(request, REQUEST_ROLE)
                true
            }
            if (!opened) toast("Android could not open call screening settings.")
        }
    }

    internal fun askContacts() {
        val permission = Manifest.permission.READ_CONTACTS
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED || needsAppSettings(permission)) {
            appSettings()
        } else requestPermissions(arrayOf(permission), REQUEST_CONTACTS)
    }

    internal fun askDialerRole() {
        if (!dialerRoleAvailable(this) || holdsDialerRole(this) || dialerRoleAssigned(this)) {
            launch(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } else if (!platformOr("Cannot request default Phone", false) {
                val manager = getSystemService(RoleManager::class.java) ?: return@platformOr false
                startActivityForResult(manager.createRequestRoleIntent(RoleManager.ROLE_DIALER), REQUEST_DIALER)
                true
            }) {
            launch(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
    }

    internal fun hasAccess(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    internal fun askCallsAccess(permission: String) {
        if (hasAccess(permission) || needsAppSettings(permission)) appSettings()
        else requestPermissions(arrayOf(permission), REQUEST_CALLS_ACCESS)
    }

    internal fun withCallHistoryWrite(action: () -> Unit) {
        val missing = callHistoryPermissions.filterNot(::hasAccess)
        if (missing.isEmpty()) {
            action()
        } else if (missing.any(::needsAppSettings)) {
            appSettings()
            toast("Allow Call logs in Android, then retry the deletion.")
        } else if (callHistoryAccessRequest == null) {
            callHistoryAccessRequest = action
            val requested = platformOr("Cannot request call history write access", false) {
                requestPermissions(missing.toTypedArray(), REQUEST_WRITE_CALL_HISTORY)
                true
            }
            if (!requested) {
                callHistoryAccessRequest = null
                toast("Android couldn’t open the call log permission request.")
            }
        }
    }

    private fun refreshCalls(skipRecent: Boolean = false) {
        callsPage.load(skipRecent)
        if (!holdsDialerRole(this)) return
        val preferences = getPreferences(MODE_PRIVATE)
        if (preferences.getBoolean("calls_access_prompted", false)) return
        preferences.edit().putBoolean("calls_access_prompted", true).apply()
        val missing = listOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_CALL_LOG)
            .filterNot(::hasAccess)
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_CALLS_ACCESS)
    }

    private fun appSettings() = launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    private fun askCallerSms(requestForModes: Boolean) {
        val permission = Manifest.permission.SEND_SMS
        when {
            CallerSms.hasPermission(this) -> {
                if (requestForModes) setSmsReplies(true)
                render(keepScroll = true)
            }
            needsAppSettings(permission) -> appSettings()
            else -> requestPermissions(arrayOf(permission), if (requestForModes) REQUEST_CALLER_SMS else REQUEST_CONTACT_SMS)
        }
    }

    private fun askReceiveSms() {
        val permission = Manifest.permission.RECEIVE_SMS
        when {
            hasAccess(permission) -> render(keepScroll = true)
            needsAppSettings(permission) -> appSettings()
            else -> requestPermissions(arrayOf(permission), REQUEST_RECEIVE_SMS)
        }
    }

    private fun setSmsReplies(enabled: Boolean) {
        engine.saveOptions(engine.store.options.copy(smsReplies = enabled))
    }

    private fun whatsAppServiceEnabled(setting: String, service: Class<*>): Boolean {
        val expected = ComponentName(this, service)
        return Settings.Secure.getString(contentResolver, setting).orEmpty().split(":")
            .mapNotNull(ComponentName::unflattenFromString).any { it == expected }
    }

    private fun whatsAppAccessibilityEnabled() = whatsAppServiceEnabled(
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, PeaceAccessibilityService::class.java)

    private fun whatsAppNotificationAccessEnabled() = whatsAppServiceEnabled(
        "enabled_notification_listeners", PeaceNotificationListener::class.java)

    private fun setupWhatsAppAccess() {
        when {
            !whatsAppAccessibilityEnabled() -> {
                whatsappSetupContinuation = true
                launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            !whatsAppNotificationAccessEnabled() -> launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            else -> launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun continueWhatsAppSetup() {
        if (!whatsappSetupContinuation) return
        whatsappSetupContinuation = false
        if (whatsAppAccessibilityEnabled() && !whatsAppNotificationAccessEnabled()) {
            launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun askNotifications() {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED &&
            !needsAppSettings(permission)) {
            requestPermissions(arrayOf(permission), REQUEST_NOTIFICATIONS)
        } else launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun needsAppSettings(permission: String): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean(permission, false) && !shouldShowRequestPermissionRationale(permission)

    private fun askExact() {
        if (Build.VERSION.SDK_INT >= 31) {
            launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        }
    }

    internal fun formatWakeTime(time: java.time.LocalTime): String =
        formatClock(nextModeEnd(time, System.currentTimeMillis(), java.time.ZoneId.systemDefault()))

    internal fun wakeAlarmAccessIssue(): String? {
        val permissions = status()
        val notices = getSystemService(android.app.NotificationManager::class.java)
        return when {
            !permissions.exact -> "Allow Alarms & reminders to ring on time while the phone is idle."
            notices?.areNotificationsEnabled() != true -> "Allow notifications for the alarm screen and controls."
            Build.VERSION.SDK_INT >= 34 && !notices.canUseFullScreenIntent() ->
                "Allow full-screen notifications to open the alarm over your lock screen."
            else -> null
        }
    }

    internal fun askWakeAlarmAccess() {
        val notices = getSystemService(android.app.NotificationManager::class.java)
        when {
            !status().exact -> askExact()
            notices?.areNotificationsEnabled() != true -> askNotifications()
            Build.VERSION.SDK_INT >= 34 && !notices.canUseFullScreenIntent() ->
                launch(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
            else -> launch(Intent(Settings.ACTION_SOUND_SETTINGS))
        }
    }

    internal fun pickModeAlarmSound(sound: String?, fromFile: Boolean, chosen: (String?, String?) -> Unit) {
        alarmSoundResult = chosen
        val intent = if (fromFile) IncomingRingtones.filePicker() else ModeAlarmSounds.picker(sound)
        if (!platformOr("Cannot open the alarm sound picker", false) {
                startActivityForResult(intent, if (fromFile) REQUEST_ALARM_FILE else REQUEST_ALARM_TONE); true
            }) {
            alarmSoundResult = null
            toast("Android’s alarm sound picker is unavailable.")
        }
    }

    internal fun pickRecordingImport() {
        if (!platformOr("Cannot open the recordings file picker", false) {
                startActivityForResult(IncomingRingtones.filePicker(), REQUEST_RECORDING_IMPORT); true
            }) toast("Android’s audio file picker is unavailable.")
    }

    internal fun importAudio(mode: Mode) {
        audioMode = mode.id
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"), REQUEST_AUDIO)
        } catch (_: ActivityNotFoundException) {
            toast("Android’s audio file picker is unavailable.")
        }
    }

    internal fun launch(intent: Intent, message: String = "Android could not open this setting.") {
        try { startActivity(intent) } catch (_: ActivityNotFoundException) { toast(message) }
    }

    internal fun pickIncomingRingtone(fromFile: Boolean) {
        val intent = if (fromFile) IncomingRingtones.filePicker()
            else IncomingRingtones.devicePicker(engine.store.incomingRingtone)
        val opened = platformOr("Cannot open the ringtone picker", false) {
            startActivityForResult(intent, if (fromFile) REQUEST_RINGTONE_FILE else REQUEST_DEVICE_RINGTONE)
            true
        }
        if (!opened) toast("Android couldn’t open that picker.")
    }

    internal fun withNativeContactAccess(permission: String, granted: () -> Unit) {
        when {
            hasAccess(permission) -> granted()
            needsAppSettings(permission) -> appSettings()
            contactAccessRequest == null -> {
                contactAccessRequest = granted
                requestPermissions(arrayOf(permission), REQUEST_NATIVE_CONTACT_ACCESS)
            }
        }
    }

    internal fun cacheContactChange(change: ContactChange) {
        platformOr("Cannot update the contact photo links", Unit) {
            engine.store.photos.relink(change.originalNumbers, change.numbers)
        }
        platformOr("Cannot refresh the saved contact name", Unit) {
            val identity = PhoneIdentity(this)
            val names = buildMap {
                for (number in change.numbers) {
                    val key = identity.key(number)
                    if (key.isBlank() || key in this) continue
                    val name = identity.name(number)?.takeIf(String::isNotBlank) ?: change.displayName
                    if (name.isNotBlank()) put(key, name)
                }
            }
            synchronized(engine) {
                for ((key, name) in names) engine.store.updateCallerName(key, name)
                val circle = engine.store.contacts()
                val originalKeys = change.originalNumbers.map(identity::key).filter(String::isNotBlank).toSet()
                val updated = circle.map { contact ->
                    val keys = contact.numbers.map(identity::key)
                    val name = keys.firstNotNullOfOrNull { names[it] }
                    if (name != null || keys.any { it in originalKeys }) {
                        contact.copy(name = name ?: contact.name,
                            label = change.tagChange?.let { it.tag?.label.orEmpty() } ?: contact.label)
                    } else contact
                }
                if (updated != circle) engine.store.setContacts(updated)
            }
        }
    }

    internal fun refreshContactViews() {
        if (isFinishing || isDestroyed) return
        inboxMessages.invalidateContacts()
        inboxMessages.refreshThreads()
        warmTabs.clear()
        if (page in listOf(Page.INBOX, Page.CIRCLE, Page.CALLS)) render(keepScroll = true)
        callsPage.load()
    }

    internal fun openSms(
        number: String, name: String? = null, draft: String = "", sim: Int? = null, attachment: Attachment? = null
    ) {
        if (isFinishing || isDestroyed) return
        var opening: SmsComposer? = null
        try {
            val destination = smsPhoneNumber(number)?.takeIf(CallerSms::canSendTo)
            val key = destination?.let { PhoneIdentity(this).key(it) }
            if (destination == null || key.isNullOrBlank()) {
                toast("No SMS number is available for this caller.")
                return
            }
            smsComposer?.close()
            val thread = SmsComposer(this, destination, key, name, draft, sim, attachment)
            opening = thread
            thread.show()
            smsComposer = thread
        } catch (error: RuntimeException) {
            reportSmsOpenFailure(opening, error)
        } catch (error: LinkageError) {
            reportSmsOpenFailure(opening, error)
        }
    }

    private fun reportSmsOpenFailure(opening: SmsComposer?, error: Throwable) {
        Log.w(PeacePlatform.TAG, "Couldn’t open the SMS conversation", error)
        platformOr("Cannot clean up the SMS conversation", Unit) { opening?.close() }
        toast("Couldn’t open this SMS conversation. Tap to try again.")
    }

    internal fun smsComposerClosed(thread: SmsComposer) {
        if (smsComposer === thread) smsComposer = null
    }

    internal fun askManualSmsSending() = askCallerSms(requestForModes = false)

    internal fun openChatMedia(attachment: Attachment, deleteOnClose: Boolean = false) {
        mediaPreview?.dismiss()
        mediaPreview = previewAttachment(this, attachment, deleteOnClose)
        previewAttachment = attachment.takeIf { mediaPreview != null }
    }

    internal fun pickSavedChatAttachment(chosen: (Attachment) -> Unit) = forms.pickSavedChatAttachment(chosen)

    internal fun chooseChatContact(chosen: (PhoneContact) -> Unit) =
        withNativeContactAccess(Manifest.permission.READ_CONTACTS) { forms.pickPhoneContact("Share contact", selected = chosen) }

    internal fun confirmCaptionSms(recipient: String, caption: String, send: (String) -> Unit) =
        forms.confirmCaptionSms(recipient, caption, send)

    internal fun withChatMicrophone(action: () -> Unit) {
        val permission = Manifest.permission.RECORD_AUDIO
        when {
            hasAccess(permission) -> action()
            needsAppSettings(permission) -> appSettings()
            microphoneResult == null -> {
                microphoneResult = action
                requestPermissions(arrayOf(permission), REQUEST_CHAT_MICROPHONE)
            }
        }
    }

    internal fun withChatLocation(action: () -> Unit) {
        if (hasLocationAccess(this)) {
            action()
        } else if (needsAppSettings(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            appSettings()
        } else if (locationResult == null) {
            locationResult = action
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION), REQUEST_CHAT_LOCATION)
        }
    }

    @Suppress("DEPRECATION")
    internal fun pickChatAttachment(kind: AttachmentKind, result: (Attachment) -> Unit) {
        if (attachmentResult != null) return
        attachmentResult = result
        if (kind == AttachmentKind.CAMERA && !hasAccess(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CHAT_CAMERA)
            return
        }
        val opened = platformOr("Cannot start the attachment picker", false) {
            val intent = if (kind == AttachmentKind.CAMERA) {
                val photo = AttachmentFiles.newFile(this, "image/jpeg", "Camera photo.jpg")
                cameraFile = photo
                AttachmentFiles.camera(this, photo)
            } else if (kind == AttachmentKind.GALLERY && Build.VERSION.SDK_INT >= 33) {
                AttachmentFiles.photoPicker()
            } else AttachmentFiles.picker(kind)
            try {
                startActivityForResult(intent, REQUEST_CHAT_ATTACHMENT)
            } catch (error: ActivityNotFoundException) {
                if (kind != AttachmentKind.GALLERY || Build.VERSION.SDK_INT < 33) throw error
                startActivityForResult(AttachmentFiles.picker(kind), REQUEST_CHAT_ATTACHMENT)
            }
            true
        }
        if (!opened) {
            attachmentResult = null
            cameraFile?.let { AttachmentFiles.file(this, it.token).delete() }
            cameraFile = null
            toast("No app is available to open this picker.")
        }
    }

    private fun handleChatAttachment(resultCode: Int, data: Intent?) {
        val result = attachmentResult
        val camera = cameraFile
        attachmentResult = null
        cameraFile = null
        if (resultCode != RESULT_OK || result == null) {
            camera?.let { AttachmentFiles.file(this, it.token).delete() }
            return
        }
        tasks.execute {
            val picked = runCatching {
                if (camera != null) AttachmentFiles.captured(this, camera)
                else AttachmentFiles.import(this, requireNotNull(data?.data) { "The picker didn’t return a file." })
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) picked.fold(result) {
                    toast(if (it is IllegalArgumentException) it.message ?: "Can’t attach this file."
                        else "Android couldn’t read the selected file.")
                }
            }
        }
    }

    internal fun askMessageHistory() {
        val permission = Manifest.permission.READ_SMS
        when {
            hasAccess(permission) -> {
                smsComposer?.refreshAccess()
                inboxMessages.refreshThreads()
            }
            needsAppSettings(permission) -> appSettings()
            else -> requestPermissions(arrayOf(permission), REQUEST_MESSAGE_HISTORY)
        }
    }

    @Deprecated("Uses platform activity results to keep the app free of extra runtime dependencies.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (launchFailed) return
        if (requestCode == REQUEST_RECORDING_IMPORT) {
            if (resultCode == RESULT_OK) data?.data?.let(recordingsSettings::import)
            return
        }
        if (requestCode == REQUEST_ALARM_FILE || requestCode == REQUEST_ALARM_TONE) {
            val chosen = alarmSoundResult
            alarmSoundResult = null
            if (resultCode != RESULT_OK || chosen == null) return
            val file = requestCode == REQUEST_ALARM_FILE
            val uri = when {
                file -> data?.data
                Build.VERSION.SDK_INT >= 33 -> data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
                else -> data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            } ?: return
            tasks.execute {
                val result = runCatching {
                    if (file) ModeAlarmSounds.import(this, uri) else ModeAlarmSounds.deviceSelection(this, uri)
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val sound = result.getOrNull()
                        if (sound == null) toast(result.exceptionOrNull()?.message ?: "Couldn’t open that alarm sound.")
                        else chosen(sound.first, sound.second)
                    }
                }
            }
            return
        }
        if (requestCode == REQUEST_DEVICE_RINGTONE || requestCode == REQUEST_RINGTONE_FILE) {
            if (resultCode == RESULT_OK) {
                val fromFile = requestCode == REQUEST_RINGTONE_FILE
                val uri = when {
                    fromFile -> data?.data
                    Build.VERSION.SDK_INT >= 33 -> data?.getParcelableExtra(
                        RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
                    else -> data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
                }
                if (uri != null) ringtoneSettings.select(uri, fromFile)
            }
            return
        }
        if (requestCode == REQUEST_CHAT_ATTACHMENT) {
            handleChatAttachment(resultCode, data)
            return
        }
        if (requestCode == REQUEST_AUDIO) {
            val id = audioMode
            audioMode = null
            val uri = data?.data
            if (resultCode == RESULT_OK && id != null && uri != null) {
                tasks.execute {
                    val result = runCatching { audio.import(id, uri) }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            toast(result.exceptionOrNull()?.message ?: "Voice clip saved.")
                            forms.onAudioChanged(id)
                        }
                    }
                }
            }
        }
        if (requestCode == REQUEST_ROLE || requestCode == REQUEST_DIALER) {
            reload()
            if (requestCode == REQUEST_DIALER && resultCode == RESULT_OK) {
                if (page == Page.CALLS) refreshCalls()
                if (Build.VERSION.SDK_INT >= 33 && !status().notificationAccess && page != Page.CALLS) askNotifications()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grants)
        if (launchFailed) return
        if (requestCode == REQUEST_CHAT_CAMERA) {
            val callback = attachmentResult ?: return
            attachmentResult = null
            if (hasAccess(Manifest.permission.CAMERA)) pickChatAttachment(AttachmentKind.CAMERA, callback)
            else toast("Camera access is off. You can still choose a photo.")
            return
        }
        if (requestCode == REQUEST_WRITE_CALL_HISTORY) {
            val action = callHistoryAccessRequest
            callHistoryAccessRequest = null
            if (callHistoryPermissions.all(::hasAccess)) {
                if (page == Page.CALLS && !isFinishing && !isDestroyed) action?.invoke()
            } else if (grants.isNotEmpty()) {
                val denied = permissions.filterNot(::hasAccess)
                val editor = getPreferences(MODE_PRIVATE).edit()
                denied.forEach { editor.putBoolean(it, true) }
                editor.apply()
                toast("Android must grant Call logs access to delete device entries.")
            }
            return
        }
        if (requestCode == REQUEST_CHAT_MICROPHONE) {
            val action = microphoneResult
            microphoneResult = null
            if (hasAccess(Manifest.permission.RECORD_AUDIO)) action?.invoke()
            else if (grants.isNotEmpty()) {
                getPreferences(MODE_PRIVATE).edit().putBoolean(Manifest.permission.RECORD_AUDIO, true).apply()
                toast("Microphone access is needed for dictation, voice notes and call recording.")
            }
            return
        }
        if (requestCode == REQUEST_CHAT_LOCATION) {
            val action = locationResult
            locationResult = null
            if (hasLocationAccess(this)) action?.invoke()
            else {
                getPreferences(MODE_PRIVATE).edit().putBoolean(Manifest.permission.ACCESS_COARSE_LOCATION, true).apply()
                toast("Allow location to insert or share your coordinates.")
            }
            return
        }
        if (requestCode == REQUEST_NATIVE_CONTACT_ACCESS) {
            val action = contactAccessRequest
            contactAccessRequest = null
            val granted = grants.firstOrNull() == PackageManager.PERMISSION_GRANTED
            if (granted) action?.invoke()
            else if (grants.firstOrNull() == PackageManager.PERMISSION_DENIED) {
                permissions.firstOrNull()?.let { getPreferences(MODE_PRIVATE).edit().putBoolean(it, true).apply() }
                toast("Contacts access is needed for this change.")
            }
            if (page == Page.SETTINGS) render(keepScroll = true)
            return
        }
        if (requestCode == REQUEST_MESSAGE_HISTORY) {
            if (grants.firstOrNull() == PackageManager.PERMISSION_DENIED) {
                getPreferences(MODE_PRIVATE).edit().putBoolean(Manifest.permission.READ_SMS, true).apply()
                toast("Android didn’t grant message history access.")
            }
            smsComposer?.refreshAccess()
            inboxMessages.refreshThreads()
            return
        }
        if (requestCode == REQUEST_RECEIVE_SMS) {
            if (grants.firstOrNull() == PackageManager.PERMISSION_DENIED) {
                getPreferences(MODE_PRIVATE).edit().putBoolean(Manifest.permission.RECEIVE_SMS, true).apply()
                toast("Android did not grant incoming SMS access.")
            }
            render(keepScroll = true)
            return
        }
        if (requestCode == REQUEST_CALLS_ACCESS) {
            val denied = permissions.filterIndexed { index, _ -> grants.getOrNull(index) == PackageManager.PERMISSION_DENIED }
            if (denied.isNotEmpty()) {
                val editor = getPreferences(MODE_PRIVATE).edit()
                denied.forEach { editor.putBoolean(it, true) }
                editor.apply()
            }
            render(keepScroll = true)
            if (page == Page.CALLS) callsPage.load()
            smsComposer?.refreshAccess()
            return
        }
        if (requestCode == REQUEST_CALLER_SMS || requestCode == REQUEST_CONTACT_SMS) {
            val granted = grants.firstOrNull() == PackageManager.PERMISSION_GRANTED
            if (granted && requestCode == REQUEST_CALLER_SMS) {
                setSmsReplies(true)
            } else {
                if (grants.firstOrNull() == PackageManager.PERMISSION_DENIED) {
                    getPreferences(MODE_PRIVATE).edit().putBoolean(Manifest.permission.SEND_SMS, true).apply()
                    toast("Android did not grant SMS access.")
                }
            }
            render(keepScroll = true)
            smsComposer?.refreshAccess()
            return
        }
        engine.refresh(force = true)
        reload()
        if (page == Page.CALLS && requestCode == REQUEST_CONTACTS) callsPage.load()
        if (requestCode == REQUEST_CONTACTS && grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (page == Page.CIRCLE) forms.chooseContact()
            if (page == Page.CONTACT_RULE) forms.chooseRuleContact()
        } else if (grants.firstOrNull() == PackageManager.PERMISSION_DENIED) {
            permissions.firstOrNull()?.let { getPreferences(MODE_PRIVATE).edit().putBoolean(it, true).apply() }
            toast("You can enable this access in Android’s app settings any time.")
        }
    }

    internal fun formatClock(millis: Long): String =
        android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(millis))

    internal fun formatDate(millis: Long): String =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("d MMM · HH:mm", Locale.getDefault()))

    private fun measured(ms: Long): String = if (ms in 1L until MINUTE) "<1m" else durationText(ms / MINUTE * MINUTE)

    companion object {
        private val mainTabs = mainSectionOrder
        private val callHistoryPermissions = listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        private const val INBOX_ACTION_SIZE = 62
        private const val INBOX_ACTION_MARGIN = 16
        private const val REQUEST_ROLE = 110
        private const val REQUEST_CONTACTS = 111
        private const val REQUEST_NOTIFICATIONS = 112
        private const val REQUEST_AUDIO = 113
        private const val REQUEST_CALLER_SMS = 114
        private const val REQUEST_CONTACT_SMS = 115
        private const val REQUEST_CALLS_ACCESS = 116
        private const val REQUEST_DIALER = 117
        private const val REQUEST_RECEIVE_SMS = 118
        private const val REQUEST_NATIVE_CONTACT_ACCESS = 119
        private const val REQUEST_MESSAGE_HISTORY = 120
        private const val REQUEST_CHAT_CAMERA = 906
        private const val REQUEST_CHAT_ATTACHMENT = 121
        private const val REQUEST_CHAT_LOCATION = 122
        private const val REQUEST_CHAT_MICROPHONE = 123
        private const val REQUEST_DEVICE_RINGTONE = 124
        private const val REQUEST_RINGTONE_FILE = 125
        private const val REQUEST_WRITE_CALL_HISTORY = 126
        private const val REQUEST_ALARM_TONE = 127
        private const val REQUEST_ALARM_FILE = 128
        private const val REQUEST_RECORDING_IMPORT = 129
    }
}
