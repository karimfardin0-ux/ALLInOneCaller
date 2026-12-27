package app.peacemode

import android.app.Activity
import android.graphics.Color
import android.view.View
import android.app.Dialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.text.Layout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class InCallActivity : Activity() {
    private lateinit var ui: PeaceUi
    private var clock: TextView? = null
    private var shown: InCallItem? = null
    private var selected: String? = null
    private var requestedKeypad = false
    private var pendingNumber: String? = null
    private var pendingLabel: String? = null
    private var connectingSince = 0L
    private var displayedService: PeaceInCallService? = null
    private var waitingView: TextView? = null
    private var displayed: CallPanel? = null
    private var controls: ControlButtons? = null
    private var callSheet: Dialog? = null
    private var permissionCall: String? = null
    private var replyPermissionCall: String? = null
    private var videoPermissionCall: String? = null
    private var digitCall: String? = null
    private var digits = ""
    private val handler = Handler(Looper.getMainLooper())
    private val observer: () -> Unit = { render() }
    private val bindingCheck = Runnable { render() }
    private val tick = object : Runnable {
        override fun run() {
            if (connectingSince > 0L && SystemClock.elapsedRealtime() - connectingSince >= 15_000L)
                waitingView?.text = "Waiting for Android…"
            updateClock()
            handler.postDelayed(this, 250L)
        }
    }

    private val palette get() = ui.palette

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.apply(this)
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { minimizeCall() }
        }
        val previous = current
        current = this
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        ui = PeaceUi(this)
        Appearance.styleSystemBars(window, ui.dark, palette.background)
        selected = savedInstanceState?.getString("selected") ?: intent.getStringExtra(PeaceInCallService.CALL_ID)
        if (savedInstanceState == null) readOutgoingPreview(intent)
        else {
            pendingNumber = savedInstanceState.getString(DIALED_NUMBER)
            pendingLabel = savedInstanceState.getString(DIALED_LABEL)
            connectingSince = savedInstanceState.getLong("connecting_since")
        }
        requestedKeypad = intent.getBooleanExtra(SHOW_DIALPAD, false)
        permissionCall = savedInstanceState?.getString("permission_call")
        replyPermissionCall = savedInstanceState?.getString("reply_permission_call")
        digitCall = savedInstanceState?.getString("digit_call")
        digits = savedInstanceState?.getString("digits").orEmpty()
        if (pendingNumber == null && previous?.pendingNumber != null && !previous.isFinishing) {
            pendingNumber = previous.pendingNumber
            pendingLabel = previous.pendingLabel
            connectingSince = previous.connectingSince
        }
        if (pendingNumber != null) showConnecting()
        previous?.closeCallWindow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = intent.getStringExtra(PeaceInCallService.CALL_ID)
        if (target != null) selected = target
        if (intent.getBooleanExtra(SHOW_DIALPAD, false)) requestedKeypad = true
        readOutgoingPreview(intent)
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selected", selected)
        outState.putString("permission_call", permissionCall)
        outState.putString("reply_permission_call", replyPermissionCall)
        outState.putString(DIALED_NUMBER, pendingNumber)
        outState.putString(DIALED_LABEL, pendingLabel)
        outState.putLong("connecting_since", connectingSince)
        outState.putString("digit_call", digitCall)
        outState.putString("digits", digits)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (ui.appearance != Appearance.settings(this)) {
            recreate()
            return
        }
        visible = this
        PeaceInCallService.observers.add(observer)
        render()
        handler.post(tick)
    }

    override fun onStop() {
        if (visible === this) visible = null
        PeaceInCallService.observers.remove(observer)
        handler.removeCallbacks(tick)
        handler.removeCallbacks(bindingCheck)
        super.onStop()
    }

    override fun onDestroy() {
        if (current === this) current = null
        callSheet?.dismiss()
        super.onDestroy()
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        handler.removeCallbacks(bindingCheck)
        val service = PeaceInCallService.live
        val all = service?.snapshot().orEmpty()
        if (service == null || all.isEmpty()) {
            callSheet?.dismiss()
            shown = null
            displayed = null
            controls = null
            if (pendingNumber != null) showConnecting()
            else if ((service == null || service !== displayedService) && holdsDialerRole(this) && telecomHasManagedCall(this)) {
                showConnecting()
                handler.postDelayed(bindingCheck, 1_000L)
            } else closeCallWindow()
            return
        }
        displayedService = service
        pendingNumber = null
        pendingLabel = null
        connectingSince = 0L
        waitingView = null
        // Follow the foreground line on swaps, while allowing inspection of a held line.
        val previous = displayed
        if (previous != null && (all.any { it.state == Call.STATE_ACTIVE && it.id != previous.id &&
                previous.otherCalls.none { old -> old.id == it.id && old.state == Call.STATE_ACTIVE } } ||
                all.any { it.id == previous.id && previous.state == Call.STATE_ACTIVE && it.state == Call.STATE_HOLDING }))
            selected = null
        val call = all.firstOrNull { it.state == Call.STATE_RINGING && !it.rejecting }
            ?: all.firstOrNull { it.state == Call.STATE_DIALING || it.state == Call.STATE_SELECT_PHONE_ACCOUNT ||
                it.state == Call.STATE_CONNECTING || it.state == Call.STATE_NEW }
            ?: all.firstOrNull { it.id == selected }
            ?: all.firstOrNull { it.state == Call.STATE_ACTIVE }
            ?: all.first()
        val ringing = call.state == Call.STATE_RINGING
        if (digitCall != call.id) {
            digitCall = call.id
            digits = ""
        }
        if (shown?.let { it.id != call.id || it.state != call.state || it.number != call.number ||
                call.rejecting } == true) callSheet?.dismiss()
        shown = call
        val panel = CallPanel(call.id, call.name, call.number, call.state, call.rejecting, call.multi,
            call.waiting, call.switching, call.video,
            all.filterNot { it.id == call.id }.map { OtherCall(it.id, it.name, it.state) })
        if (panel == displayed) {
            updateControls(call)
            updateClock()
            showRequestedKeypad(service, call)
            return
        }
        displayed = panel
        controls = null
        val config = resources.configuration
        val compact = config.screenHeightDp < 680 || config.fontScale > 1.25f
        val wide = config.screenHeightDp < 540 && config.screenWidthDp >= 560
        val surface = if (ringing) palette.background else Color.rgb(64, 61, 61)
        Appearance.styleSystemBars(window, !ringing || ui.dark, surface)
        val root = if (wide) ui.row() else ui.col()
        root.setBackgroundColor(surface)
        val ink = if (ringing) palette.text else Color.WHITE
        val secondary = if (ringing) palette.muted else Color.rgb(221, 215, 212)
        val side = ui.dp(if (compact) 12 else 18)
        val caller = ui.col().apply {
            val pad = if (ringing) ui.dp(12) else 0
            setPadding(pad, ui.dp(if (compact) 8 else 14), pad, pad)
            if (ringing) background = ui.shape(palette.surface, 28)
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            addView(ui.text(stateLabel(call, all.size), 14, secondary, true).apply { gravity = Gravity.CENTER })
            addView(ui.space(if (compact) 8 else 16))
            if (call.video.provider != null) {
                addView(CallVideoPanel(ui, call.video), LinearLayout.LayoutParams(-1, ui.dp(if (compact) 140 else 205)))
            } else {
                addView(ContactAvatar(ui, if (compact) 76 else 98).apply {
                    bind(PhoneContact(call.name, listOfNotNull(call.number)))
                })
            }
            addView(ui.space(if (compact) 8 else 12))
            val nameSize = if (compact) 25 else 29
            addView(ui.headline(call.name, nameSize).apply {
                gravity = Gravity.CENTER
                setTextColor(ink)
                maxLines = if (call.name.any { it.isWhitespace() }) 2 else 1
                breakStrategy = Layout.BREAK_STRATEGY_BALANCED
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                ellipsize = TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(17, nameSize, 1, TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val subtitle = if (call.multi.conference) {
                when (val count = call.multi.participants) {
                    0 -> "Participant count unavailable"
                    1 -> "1 participant"
                    else -> "$count participants"
                }
            } else call.number?.takeUnless { it == call.name }
            if (subtitle != null) addView(ui.text(subtitle, 15, secondary).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(12, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            })
            addView(ui.space(4))
            clock = ui.text("", 17, secondary, true).apply { gravity = Gravity.CENTER }
            addView(clock)
        }
        val actions = ui.col().apply { gravity = Gravity.CENTER }
        val dock = ui.col().apply { gravity = Gravity.CENTER_HORIZONTAL }
        when {
            ringing && call.switching -> dock.addView(ui.note("Switching calls…").apply { gravity = Gravity.CENTER })
            ringing && !call.rejecting && call.waiting != null -> {
                val first = call.waiting
                caller.addView(ui.text("On the line · ${first.name}", 15, secondary).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                })
                dock.addView(ui.button("Hold & Answer", primary = true) {
                    service.answerWaiting(call.id, first.id, endFirst = false)
                }.apply { isEnabled = first.canHold && !first.busy })
                dock.addView(ui.space(8))
                dock.addView(ui.row().apply {
                    addView(ui.button("Decline") {
                        service.action(call.id, PeaceInCallService.DECLINE)
                    }.apply { isEnabled = !first.busy }, ui.weighted())
                    addView(ui.horizontalSpace(8))
                    addView(ui.button("End & Answer", danger = true) {
                        service.answerWaiting(call.id, first.id, endFirst = true)
                    }.apply { isEnabled = !first.busy }, ui.weighted())
                })
                if (!first.canHold) dock.addView(ui.note("The current line can’t be put on hold."))
                dock.addView(ui.space(8))
                dock.addView(ui.button("SMS reply") { requestReply(call.id) }.apply {
                    isEnabled = !first.busy
                }, LinearLayout.LayoutParams(-2, -2))
            }
            ringing && !call.rejecting -> dock.addView(ui.incomingActions(
                decline = { service.action(call.id, PeaceInCallService.DECLINE) },
                answer = { service.action(call.id, PeaceInCallService.ANSWER) },
                reply = { requestReply(call.id) }
            ))
            ringing -> Unit
            call.state == Call.STATE_SELECT_PHONE_ACCOUNT -> {
                val accounts = dialAccounts(this)
                if (accounts.isEmpty()) actions.addView(ui.text("SIM selection is unavailable. Check Phone access.", 14, secondary))
                accounts.forEach { account ->
                    actions.addView(ui.button(account.label) { service.selectAccount(call.id, account) })
                    actions.addView(ui.space(6))
                }
                dock.addView(endButton(service, call), endLayout())
            }
            else -> addControls(actions, dock, service, call, compact)
        }
        if (!ringing) all.filter { it.id != call.id && !it.rejecting }.forEach { other ->
            actions.addView(ui.space(9))
            actions.addView(ui.button("${other.name} · ${stateLabel(other, all.size)}") {
                selected = other.id
                render()
            })
        }
        // In short landscape windows give the caller a separate column so the
        // avatar does not push the controls below the fold.
        val column = if (wide) {
            root.addView(ui.scroll(caller).apply {
                setPadding(side, ui.dp(8), 0, ui.dp(8))
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 2f))
            ui.col().also { root.addView(it, LinearLayout.LayoutParams(0, MATCH_PARENT, 3f)) }
        } else root
        val content = ui.col().apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setPadding(side, ui.dp(if (compact) 6 else 10), side, 0)
            if (!wide) addView(caller, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            // Only the actions absorb surplus height. WRAP_CONTENT keeps their
            // full measured height when a video or extra lines require scrolling.
            if (actions.childCount > 0) {
                addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
            }
        }
        column.addView(ui.scroll(content).apply { isFillViewport = true },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        if (dock.childCount > 0) {
            dock.setPadding(side, ui.dp(8), side, ui.dp(if (compact) 10 else 18))
            // Very short windows may not have room for even the incoming sliders.
            if (ringing && (config.screenHeightDp < 320 || compact && config.fontScale > 1.55f)) {
                dock.setPadding(0, dock.paddingTop, 0, dock.paddingBottom)
                dock.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                content.addView(dock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
            } else column.addView(dock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = ringing && !ui.dark
            isAppearanceLightNavigationBars = ringing && !ui.dark
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root, android.view.ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.requestApplyInsets()
        updateControls(call)
        updateClock()
        showRequestedKeypad(service, call)
    }

    private fun readOutgoingPreview(intent: Intent) {
        val number = intent.getStringExtra(DIALED_NUMBER)?.takeIf(String::isNotBlank) ?: return
        pendingNumber = number
        pendingLabel = intent.getStringExtra(DIALED_LABEL)?.takeIf(String::isNotBlank)
        connectingSince = SystemClock.elapsedRealtime()
        waitingView = null
    }

    private fun showConnecting() {
        if (waitingView != null) return
        if (connectingSince == 0L) connectingSince = SystemClock.elapsedRealtime()
        setContentView(ui.col().apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(24), ui.dp(20), ui.dp(24), ui.dp(20))
            setBackgroundColor(palette.background)
            pendingNumber?.let { number ->
                addView(ContactAvatar(ui, 96).apply { bind(PhoneContact(pendingLabel ?: number, listOf(number))) })
                addView(ui.space(14))
            }
            addView(ui.headline("Connecting…", 31).also { waitingView = it })
            pendingLabel?.let { addView(ui.text(it, 18, medium = true)) }
            pendingNumber?.takeUnless { it == pendingLabel }?.let { addView(ui.note(it)) }
            addView(ui.space(15))
            addView(ui.button("Back") { minimizeCall() })
        })
    }

    @Deprecated("Legacy Back on Android 12 and earlier")
    override fun onBackPressed() = minimizeCall()

    private fun minimizeCall() {
        // Telecom owns the call. Closing this window must never run a call action.
        if (!isFinishing && !isDestroyed) finish()
    }

    private fun closeCallWindow() {
        if (isFinishing || isDestroyed) return
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    private fun showRequestedKeypad(service: PeaceInCallService, call: InCallItem) {
        if (!requestedKeypad || !call.controls.canKey) return
        requestedKeypad = false
        intent.removeExtra(SHOW_DIALPAD)
        if (callSheet == null) openKeypad(service, call)
    }

    private fun addControls(
        content: LinearLayout, dock: LinearLayout, service: PeaceInCallService, call: InCallItem, compact: Boolean
    ) {
        val rowHeight = ui.dp(when {
            resources.configuration.screenHeightDp < 460 -> 68
            compact -> 76
            else -> 88
        })
        fun control(label: String, icon: Int, click: () -> Unit) = ui.button(label, click = click).apply {
            setTextColor(Color.WHITE)
            setPadding(ui.dp(3), ui.dp(4), ui.dp(3), ui.dp(4))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            gravity = Gravity.CENTER
            setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
            compoundDrawablePadding = ui.dp(5)
            setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            background = ui.ripple(Color.rgb(83, 80, 80), 19)
        }
        // Give both the row and its children a real height before distributing
        // width. MATCH_PARENT children cannot size a wrapping row in a ScrollView.
        fun actionRow(heightPx: Int, vararg buttons: Button) {
            val row = ui.row().apply {
                isBaselineAligned = false
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                buttons.forEachIndexed { index, button ->
                    if (index > 0) addView(ui.horizontalSpace(8))
                    addView(button, LinearLayout.LayoutParams(0, heightPx, 1f))
                }
            }
            content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, heightPx))
        }
        val multi = call.multi
        val mute = control("Mute", R.drawable.ic_live_mute) { service.control(call.id, CallCommand.Mute) }
        val speaker = control("Speaker", R.drawable.ic_live_speaker) { service.control(call.id, CallCommand.Speaker) }
        val output = control("Audio output", R.drawable.ic_live_output) { chooseAudio(service, call.id) }
        val hold = control("Hold", R.drawable.ic_live_hold) { service.control(call.id, CallCommand.Hold) }
        val record = control("Record", R.drawable.ic_live_record) { requestRecording(service, call.id) }
        val add = control("Add call", R.drawable.ic_live_add) { openAdditional(service, call.id) }
        add.isEnabled = multi.add
        add.alpha = if (multi.add) 1f else .48f
        val video = control(if (call.video.requesting) "Requesting…" else "Video call",
            R.drawable.ic_live_video) { requestVideo(service, call) }
        video.isEnabled = call.video.available
        video.alpha = if (video.isEnabled) 1f else .48f
        val keypad = ui.row().apply {
            gravity = Gravity.CENTER
            contentDescription = "Keypad"
            background = ui.ripple(Color.rgb(83, 80, 80), 32)
            addView(ui.glyph("KEYPAD", Color.WHITE), LinearLayout.LayoutParams(ui.dp(31), ui.dp(31)))
            with(ui) { makeButton { openKeypad(service, call) } }
        }
        content.addView(ui.space(if (compact) 6 else 16))
        actionRow(rowHeight, video, add, mute)
        content.addView(ui.space(8))
        actionRow(rowHeight, output, hold, record)
        if (multi.showPair) {
            val swap = ui.button("Swap") { service.pairAction(call.id, multi, merge = false) }
            val merge = ui.button("Merge") { service.pairAction(call.id, multi, merge = true) }
            swap.isEnabled = multi.swap != SwapAction.NONE
            merge.isEnabled = multi.merge != MergeAction.NONE
            content.addView(ui.space(9))
            actionRow(WRAP_CONTENT, swap, merge)
        }
        fun caption() = ui.text("", 13, Color.rgb(223, 218, 215)).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(8), 0, 0)
        }
        val recordStatus = caption()
        val status = caption()
        content.addView(recordStatus)
        content.addView(status)
        speaker.background = ui.ripple(Color.TRANSPARENT, 28)
        dock.addView(ui.row().apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isBaselineAligned = false
            addView(speaker, LinearLayout.LayoutParams(0, ui.dp(76), 1f))
            addView(endButton(service, call), endLayout())
            addView(android.widget.FrameLayout(this@InCallActivity).apply {
                addView(keypad, android.widget.FrameLayout.LayoutParams(ui.dp(60), ui.dp(60), Gravity.CENTER))
            }, ui.weighted())
        })
        controls = ControlButtons(mute, speaker, output, hold, keypad, status, record, recordStatus)
    }

    private fun requestVideo(service: PeaceInCallService, call: InCallItem) {
        if (!call.video.available) return
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            videoPermissionCall = call.id
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), VIDEO_PERMISSION)
        } else service.requestVideo(call.id)
    }

    private fun updateControls(call: InCallItem) {
        val state = call.controls
        controls?.apply {
            mute.text = if (state.audio.muted) "Unmute" else "Mute"
            mute.isEnabled = state.canAdjustAudio
            speaker.text = if (state.audio.speakerOn) "Speaker on" else "Speaker"
            speaker.isEnabled = state.canAdjustAudio && state.audio.speakerTarget != null
            output.isEnabled = state.canAdjustAudio
            hold.text = if (call.state == Call.STATE_HOLDING) "Resume call" else "Hold"
            hold.isEnabled = state.canHold
            keypad.isEnabled = state.canKey
            listOf(mute, speaker, output, hold, keypad).forEach { it.alpha = if (it.isEnabled) 1f else .45f }
            val route = state.audio.outputs.firstOrNull { it.id == state.audio.selected }?.label
            status.text = listOfNotNull(
                route?.let { "Audio · $it" },
                "Hold unavailable for this call".takeIf { call.state == Call.STATE_ACTIVE && !state.canHold }
            ).joinToString("  ·  ")
            status.visibility = if (status.text.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
        }
    }

    private fun replyNotice(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun requestReply(id: String) {
        if (isFinishing || isDestroyed || callSheet?.isShowing == true) return
        val service = PeaceInCallService.live ?: return
        val call = shown?.takeIf { it.id == id && it.state == Call.STATE_RINGING && !it.rejecting } ?: return
        val number = call.number
        if (number == null || !CallerSms.canReplyTo(number) || !CallerSms.supported(this)) {
            replyNotice("SMS reply isn’t available for this caller.")
            return
        }
        val lock = getSystemService(android.app.KeyguardManager::class.java)
        if (lock?.isDeviceLocked == true) {
            lock.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    if (!lock.isDeviceLocked) requestReply(id)
                }
                override fun onDismissError() = replyNotice("Unlock your phone to reply.")
            })
            return
        }
        if (!CallerSms.hasPermission(this)) {
            replyPermissionCall = id
            requestPermissions(arrayOf(android.Manifest.permission.SEND_SMS), REPLY_PERMISSION)
            return
        }
        val accounts = service.replyAccounts(id, number)
        if (accounts == null || (accounts.first.isEmpty() && accounts.second == null)) {
            replyNotice("SMS reply unavailable. Check your SIM and phone access.")
            return
        }
        lateinit var sheet: Dialog
        sheet = ui.incomingReplySheet(number, accounts.first, accounts.second,
            onSend = { reply ->
                if (sheet.isShowing) {
                    sheet.dismiss()
                    service.declineWithReply(id, reply)
                }
            },
            onDismiss = { if (callSheet === sheet) callSheet = null })
        callSheet = sheet
    }

    private fun requestRecording(service: PeaceInCallService, id: String) {
        if (VoiceRecorder.state.call?.id == id || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            service.toggleRecording(id)
            updateClock()
            return
        }
        permissionCall = id
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), RECORD_PERMISSION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == VIDEO_PERMISSION) {
            val id = videoPermissionCall ?: return
            videoPermissionCall = null
            if (grantResults.firstOrNull() != android.content.pm.PackageManager.PERMISSION_GRANTED)
                replyNotice("Camera permission is needed for video.")
            else if (shown?.id == id) PeaceInCallService.live?.requestVideo(id)
            return
        }
        if (requestCode == REPLY_PERMISSION) {
            val id = replyPermissionCall ?: return
            replyPermissionCall = null
            if (CallerSms.hasPermission(this)) requestReply(id)
            else replyNotice("Allow SMS access to reply. No message sent.")
            return
        }
        if (requestCode != RECORD_PERMISSION) return
        val id = permissionCall ?: return
        permissionCall = null
        val service = PeaceInCallService.live
        if (grantResults.firstOrNull() != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            android.widget.Toast.makeText(this, "Allow microphone access to record calls.",
                android.widget.Toast.LENGTH_SHORT).show()
        } else if (service?.isRecordingTarget(id) == true && !VoiceRecorder.state.busy &&
            VoiceRecorder.state.began == null) {
            service.toggleRecording(id)
        }
    }

    private fun updateRecordButton(call: InCallItem) {
        val buttons = controls ?: return
        val state = VoiceRecorder.state
        val owner = state.call?.id == call.id
        val running = owner && state.began != null
        val label = when {
            running -> "Stop · ${recordingDuration(state.elapsedMs)}"
            state.busy && owner -> state.message ?: "One moment…"
            else -> "Record"
        }
        if (buttons.record.text.toString() != label) buttons.record.text = label
        buttons.record.isEnabled = call.state == Call.STATE_ACTIVE && !state.busy &&
            (running || state.began == null)
        buttons.record.alpha = if (buttons.record.isEnabled) 1f else .45f
        val detail = when {
            running && state.micOnly -> "Recording · Mic only. Speakerphone may help."
            running -> "Recording call"
            !owner && state.began != null && state.call == null -> "Voice recorder in use"
            else -> ""
        }
        if (buttons.recordStatus.text.toString() != detail) buttons.recordStatus.text = detail
        buttons.recordStatus.visibility = if (detail.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun openAdditional(service: PeaceInCallService, id: String) {
        val request = service.beginAdd(id) ?: return
        // Open the actual Calls page above this screen in the call task. The launcher
        // task (including an open SMS draft) stays intact. Back simply reveals this call.
        val opened = platformOr("Cannot open the second-call picker", false) {
            startActivity(Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_ADD_CALL_MODE, request))
            true
        }
        if (!opened) {
            service.cancelAdd(request)
            android.widget.Toast.makeText(this, "Couldn’t open Calls.", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun openKeypad(service: PeaceInCallService, call: InCallItem) {
        val content = ui.col()
        val readout = ui.text(digits.ifEmpty { "Enter digits" }, 18, palette.muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(10), 0, ui.dp(6))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.START
        }
        val clear = ui.iconButton("Erase displayed digit. Hold to clear display.", "DELETE") {
            digits = clearDtmfDisplay(digits, all = false)
            readout.text = digits.ifEmpty { "Enter digits" }
        }.apply {
            onPeaceLongClick {
                digits = clearDtmfDisplay(digits, all = true)
                readout.text = "Enter digits"
                true
            }
        }
        content.addView(ui.row().apply {
            addView(readout, ui.weighted())
            addView(clear)
            addView(ui.horizontalSpace(6))
            addView(ui.iconButton("Close keypad", "CLOSE") { callSheet?.dismiss() })
        })
        content.addView(ui.note("Deleting digits only clears the display."))
        "123456789*0#".chunked(3).forEach { keys ->
            content.addView(ui.space(6))
            content.addView(ui.row().apply {
                keys.forEachIndexed { index, digit ->
                    if (index != 0) addView(ui.horizontalSpace(7))
                    addView(ui.button(digit.toString()) {
                        if (service.control(call.id, CallCommand.Key(digit))) {
                            digits = (digits + digit).takeLast(40)
                            readout.text = digits
                        }
                    }, ui.weighted())
                }
            })
        }
        callSheet = ui.sheet("Keypad", content, onDismiss = { callSheet = null })
    }

    private fun endLayout() = LinearLayout.LayoutParams(ui.dp(76), ui.dp(76)).apply {
        gravity = Gravity.CENTER
        marginStart = ui.dp(6)
        marginEnd = ui.dp(6)
    }

    private fun endButton(service: PeaceInCallService, call: InCallItem) = ui.row().apply {
        contentDescription = "End call"
        gravity = Gravity.CENTER
        background = ui.ripple(Color.rgb(224, 53, 66), 38)
        addView(android.widget.ImageView(this@InCallActivity).apply {
            setImageResource(R.drawable.ic_call_end)
        }, LinearLayout.LayoutParams(ui.dp(37), ui.dp(37)))
        with(ui) { makeButton { service.control(call.id, CallCommand.End) } }
    }

    private fun chooseAudio(service: PeaceInCallService, id: String) {
        val audio = service.snapshot().firstOrNull { it.id == id }?.controls?.audio ?: return
        val sheet = ui.col()
        lateinit var dialog: android.app.Dialog
        if (audio.outputs.isEmpty()) sheet.addView(ui.note("Android hasn’t reported an audio output for this call yet."))
        audio.outputs.forEach { route ->
            sheet.addView(ui.button(route.label, primary = route.id == audio.selected) {
                dialog.dismiss()
                service.control(id, CallCommand.Output(route.id))
            })
            sheet.addView(ui.space(6))
        }
        dialog = ui.sheet("Audio output", sheet, onDismiss = { callSheet = null })
        callSheet = dialog
    }

    private data class OtherCall(val id: String, val name: String, val state: Int)
    private data class CallPanel(
        val id: String, val name: String, val number: String?, val state: Int,
        val rejecting: Boolean, val multi: MultiCallControls, val waiting: WaitingLine?,
        val switching: Boolean, val video: CarrierVideoState, val otherCalls: List<OtherCall>
    )
    private data class ControlButtons(
        val mute: Button, val speaker: Button, val output: Button,
        val hold: Button, val keypad: View, val status: TextView,
        val record: Button, val recordStatus: TextView
    )

    private fun updateClock() {
        val call = shown ?: return
        updateRecordButton(call)
        val value = when {
            call.switching -> "Connecting…"
            call.deadline != null -> "Declines in ${countdown(call.deadline - SystemClock.uptimeMillis())}"
            call.state == Call.STATE_RINGING && call.silent && !call.rejecting -> "Ringing silently"
            call.connectedAt > 0L -> countdown(System.currentTimeMillis() - call.connectedAt)
            else -> ""
        }
        clock?.text = value
    }

    private fun stateLabel(call: InCallItem, total: Int): String = when {
        call.rejecting -> "Declining"
        call.state == Call.STATE_RINGING -> if (total > 1) "Call waiting" else "Incoming call"
        call.state == Call.STATE_ACTIVE && call.video.provider != null -> "Carrier video"
        call.state == Call.STATE_ACTIVE -> "Connected"
        call.state == Call.STATE_HOLDING -> "On hold"
        call.state == Call.STATE_SELECT_PHONE_ACCOUNT -> "Choose a SIM"
        else -> "Calling"
    }

    companion object {
        internal const val EXTRA_ADD_CALL_MODE = "app.peacemode.extra_add_call_mode"
        private const val RECORD_PERMISSION = 904
        private const val REPLY_PERMISSION = 905
        private const val VIDEO_PERMISSION = 906
        private var current: InCallActivity? = null
        private var visible: InCallActivity? = null
        private var preview: Pair<String, Long>? = null
        internal val isVisible: Boolean get() = visible?.isFinishing == false

        internal fun recordOutgoingPreview(number: String) {
            preview = number.filter(Char::isDigit) to SystemClock.elapsedRealtime()
        }

        // A user can leave the dialing preview before Telecom adds its call.
        internal fun consumeOutgoingPreview(number: String?): Boolean {
            val (digits, started) = preview ?: return false
            preview = null
            return SystemClock.elapsedRealtime() - started < 15_000L &&
                (number.isNullOrBlank() || number.filter(Char::isDigit) == digits)
        }

        internal const val DIALED_NUMBER = "app.peacemode.DIALED_NUMBER"
        internal const val DIALED_LABEL = "app.peacemode.DIALED_LABEL"
        internal const val SHOW_DIALPAD = "app.peacemode.SHOW_DIALPAD"
    }
}
