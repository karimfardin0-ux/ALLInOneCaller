package app.peacemode

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import java.util.UUID
import android.widget.Toast

class PeaceInCallService : InCallService() {
    private val handler = Handler(Looper.getMainLooper())
    private val entries = linkedMapOf<Call, Entry>()
    private val rules by lazy { IncomingRules(this) }
    private val phone by lazy { PhoneIdentity(this) }
    private val notices by lazy { CallNotices(this) }
    private val ringer = IncomingRinger(this)
    private val waitingTone = WaitingTone(handler)
    private class AnswerRequest(val incoming: String, val first: String, val endFirst: Boolean) {
        var submitted = false
    }
    private var answerRequest: AnswerRequest? = null
    private val ringtoneStore by lazy { PeaceEngine.get(this).store }
    private val audio by lazy { TelecomAudio(this, handler, ::publish, ::feedback) }
    private var primaryNotice: CallNotice? = null
    private var foreground = false
    private var watchingRingSettings = false
    private val ringSettings = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            updateNotifications()
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        live = this
        watchingRingSettings = platformOr("Cannot observe phone ringing settings", false) {
            val filter = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION).apply {
                addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
                addAction(TelecomManager.ACTION_DEFAULT_DIALER_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(ringSettings, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(ringSettings, filter)
            true
        }
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        if (call in entries) return
        val entry = Entry(call)
        entry.waitingAtOffer = hasConnectedLine()
        entries[call] = entry
        call.registerCallback(entry.callback, handler)
        // Check the screening handoff before presenting the first ring. Calls
        // initially reported as NEW also enter evaluate() on transition to RINGING.
        sync(entry)
    }

    override fun onCallRemoved(call: Call) {
        entries.remove(call)?.let {
            finishDecline(it, removed = true)
            dispose(it)
        }
        reconcileWaiting()
        reconcileAdd()
        syncRecording()
        updateNotifications()
        publish()
        super.onCallRemoved(call)
    }

    private fun sync(entry: Entry) {
        if (entries[entry.call] !== entry) return
        val state = entry.call.telecomState
        entry.video.changed()
        when (state) {
            Call.STATE_RINGING -> {
                if (hasConnectedLine()) entry.waitingAtOffer = true
                if (!entry.evaluated) evaluate(entry)
            }
            Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> {
                cancelTimers(entry)
                finishDecline(entry)
            }
            else -> {
                cancelTimers(entry)
                cancelReply(entry)
                entry.answeringUntil = 0L
                entry.declining = null
                entry.rejecting = false
            }
        }
        if (state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING) {
            refreshContactName(entry)
        }
        if (state != Call.STATE_ACTIVE && entry.toneStep != null) stopDigits(entry)
        reconcileWaiting()
        reconcileAdd()
        syncRecording()
        updateNotifications()
        publish()
        showCallScreen(entry)
    }

    private fun showCallScreen(entry: Entry) {
        if (!entry.topLevel() || entry.isConference) return
        val state = entry.call.telecomState
        val connected = state == Call.STATE_ACTIVE || state == Call.STATE_HOLDING
        if (!entry.presentation.takeInitialPresentation(isOngoing(entry) || canPresentRinging(entry), connected)) return
        // Consume the first opportunity even if the UI is already up or the display is off.
        // Later ACTIVE/HOLDING transitions must never undo a user's choice to leave.
        val previewed = entry.call.details.callDirection == Call.Details.DIRECTION_OUTGOING &&
            InCallActivity.consumeOutgoingPreview(entry.number)
        if (previewed || InCallActivity.isVisible || !holdsDialerRole(this)) return
        if (getSystemService(PowerManager::class.java)?.isInteractive != true) return
        notices.openFromService(entry.id)
    }

    override fun onBringToForeground(showDialpad: Boolean) {
        // Only the notification or an explicit return action can bring a hidden UI back.
        if (showDialpad && InCallActivity.isVisible) {
            preferredVisibleCall()?.let { notices.openFromService(it.id, true) }
        }
    }

    private fun preferredVisibleCall(): Entry? = entries.values.firstOrNull(::canPresentRinging) ?: preferredOngoingCall()

    private fun preferredOngoingCall(): Entry? =
        entries.values.firstOrNull { it.topLevel() && it.call.telecomState == Call.STATE_ACTIVE }
            ?: entries.values.firstOrNull { it.topLevel() && isOngoing(it) && it.call.telecomState != Call.STATE_HOLDING }
            ?: entries.values.firstOrNull(::isOngoing)

    private fun isOngoing(entry: Entry): Boolean {
        val state = entry.call.telecomState
        if (!entry.topLevel()) return false
        return state in ONGOING_STATES ||
            (state == Call.STATE_NEW && entry.call.details.callDirection == Call.Details.DIRECTION_OUTGOING)
    }

    internal fun hasConnectedLine() = entries.values.any {
        it.topLevel() && (it.call.telecomState == Call.STATE_ACTIVE || it.call.telecomState == Call.STATE_HOLDING)
    }

    private fun waitingLine(entry: Entry): WaitingLine? {
        if (!isRinging(entry)) return null
        val first = entries.values.firstOrNull { it !== entry && it.topLevel() &&
            it.call.telecomState == Call.STATE_ACTIVE } ?: return null
        return WaitingLine(first.id, first.label, first.call.details.can(Call.Details.CAPABILITY_HOLD),
            answerRequest != null || entry.answeringUntil > SystemClock.uptimeMillis())
    }

    private fun canPresentRinging(entry: Entry) = isRinging(entry) && !entry.lookingUp && !entry.rejecting

    private fun updateNotifications() = platformOr("Cannot update the call presentation", Unit) {
        updateCallPresentation()
    }

    private fun updateCallPresentation() {
        val dialer = holdsDialerRole(this)
        val ringing = if (dialer) entries.values.filter(::canPresentRinging) else emptyList()
        val ringOwner = ringing.firstOrNull { !it.silent && it.id != answerRequest?.incoming }
        val mode = if (ringOwner != null) notices.ringerMode() else AudioManager.RINGER_MODE_SILENT
        val selection = ringtoneStore.incomingRingtone
        val normal = mode == AudioManager.RINGER_MODE_NORMAL
        val waiting = hasConnectedLine()
        val audible = normal && notices.directPlaybackAllowed()
        val direct = ringer.playFor(ringOwner?.id?.takeIf { !waiting && audible }, selection)
        waitingTone.update(ringOwner?.id?.takeIf { waiting && audible })
        val vibrationEnabled = ringtoneStore.buttonVibration
        val vibrate = normal && notices.vibratesWithRing()
        val ringChannel = if (normal && !waiting) notices.audibleChannel(selection, vibrationEnabled) else null
        val primary = if (dialer) preferredOngoingCall() ?: ringing.firstOrNull() else null
        fun incomingNotice(entry: Entry): IncomingNotice = IncomingNotice(
            incomingAlert(!entry.silent, entry === ringOwner, mode, direct || waiting, vibrate, vibrationEnabled),
            ringChannel, waitingLine(entry), entry.label
        )
        entries.values.forEach { entry ->
            val presentation = if (entry !== primary && entry in ringing) incomingNotice(entry) else null
            if (entry.secondaryNotice == presentation) return@forEach
            if (entry.secondaryNotice != null) notices.cancel(entry.notificationId)
            entry.secondaryNotice = presentation
            if (presentation != null) notices.publish(entry.notificationId, buildNotice(entry, presentation))
        }

        if (primary == null) {
            if (primaryNotice == null) return
            if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
            notices.cancel(CALL_NOTIFICATION_ID)
            primaryNotice = null
            foreground = false
            return
        }
        val incoming = if (isRinging(primary)) incomingNotice(primary) else null
        val next = CallNotice(primary.id, incoming, primary.label.takeIf { incoming == null }, primary.call.telecomState)
        if (primaryNotice == next) return
        val notice = buildNotice(primary, incoming)
        primaryNotice = next
        if (foreground) {
            notices.publish(CALL_NOTIFICATION_ID, notice)
            return
        }
        foreground = platformOr("Cannot start the call foreground service", false) {
            startForeground(CALL_NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            true
        }
        if (!foreground) notices.publish(CALL_NOTIFICATION_ID, notice)
    }

    private fun buildNotice(entry: Entry, incoming: IncomingNotice?): Notification {
        if (incoming == null) return notices.ongoing(entry.id, entry.label, entry.number)
        val fullScreen = !entry.fullScreenOffered
        entry.fullScreenOffered = true
        return notices.incoming(entry.id, entry.label, entry.number, incoming.alert, incoming.ringChannel, fullScreen, incoming.waiting)
    }

    private fun refreshContactName(entry: Entry) {
        val number = entry.number.takeIf { entry.call.details.handle?.scheme == "tel" }
        if (number == entry.contactFor) return
        entry.contactFor = number
        entry.savedName = null
        if (number == null || entry.platformContact != null ||
            checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        IncomingRules.worker.execute {
            val name = phone.name(number)?.takeIf(String::isNotBlank) ?: return@execute
            handler.post {
                if (entries[entry.call] !== entry || entry.number != number) return@post
                entry.savedName = name
                syncRecording()
                updateNotifications()
                publish()
            }
        }
    }

    private fun evaluate(entry: Entry) {
        val call = entry.call
        if (call.details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val waiting = entry.waitingAtOffer
        val creation = call.details.creationTimeMillis
        val account = call.details.accountHandle
        val handle = call.details.handle.takeIf { call.details.handlePresentation == TelecomManager.PRESENTATION_ALLOWED }
        val number = handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart ?: return
        if (call.details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) ||
            call.details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) ||
            call.details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) || !holdsDialerRole(this)) return
        entry.evaluated = true
        entry.lookingUp = true
        val started = SystemClock.uptimeMillis()
        val fallback = Runnable {
            entry.lookingUp = false
            entry.lookup = null
            if (isRinging(entry)) sync(entry)
        }
        entry.lookup = fallback
        handler.postDelayed(fallback, 2_500L)
        IncomingRules.evaluator.execute {
            val screened = platformOr("Cannot match a screened call", null) {
                IncomingRules.handoff.take(creation, phone.key(number), SystemClock.elapsedRealtime())
            }
            val rule = platformOr("Cannot evaluate incoming rule", null) {
                val prior = screened?.rule
                when {
                    waiting && PeaceEngine.get(this).callMode() == null -> null
                    prior == null -> rules.evaluate(number, inCall = true, waiting = waiting)?.copy(account = account)
                    prior.decision.action == CallAction.ALLOWED -> prior
                    !rules.stillApplies(prior) -> null
                    else -> prior.copy(number = number, account = account ?: prior.account)
                }
            }
            handler.post {
                if (!entry.lookingUp || !isRinging(entry)) return@post
                handler.removeCallbacks(fallback)
                entry.lookup = null
                entry.lookingUp = false
                if (entry.number != number) entry.evaluated = false
                val nowWaiting = entry.waitingAtOffer || hasConnectedLine()
                if (rule != null && canApply(entry, number) &&
                    (!nowWaiting || (rule.activeMode != null && rules.stillApplies(rule)))) {
                    entry.screened = screened
                    platformOr("Cannot apply call policy", Unit) { applyRule(entry, rule, started) }
                }
                sync(entry)
            }
        }
    }

    private fun canApply(entry: Entry, number: String): Boolean {
        if (!isRinging(entry) || entry.number != number || !holdsDialerRole(this)) return false
        val details = entry.call.details
        return details.callDirection == Call.Details.DIRECTION_INCOMING &&
            !details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) &&
            !details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) &&
            !details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)
    }

    private fun applyRule(entry: Entry, rule: IncomingRule, started: Long) {
        android.util.Log.d(PeacePlatform.TAG, "Call rule=${rule.decision.action} reason=${rule.decision.reason} delay=${rule.decision.declineAfterSeconds}")
        entry.ruleSilenced = rule.decision.action != CallAction.ALLOWED
        if (rule.decision.action == CallAction.DECLINED) {
            automaticDecline(entry, rule)
            return
        }
        val delay = rule.decision.declineAfterSeconds
        IncomingRules.worker.execute {
            entry.historyId = entry.screened?.historyId
                ?: platformOr("Cannot record the call", null) { rules.record(rule) }
        }
        if (delay != null) {
            entry.deadline = started + delay * 1_000L
            entry.cpu = platformOr("Cannot keep the decline timer awake", null) {
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PeaceMode:DeclineCountdown")
                    ?.apply { acquire(delay * 1_000L + 1_000L) }
            }
            val expiry = Runnable {
                if (!canApply(entry, rule.number)) {
                    cancelTimers(entry)
                    entry.ruleSilenced = false
                    updateNotifications()
                    publish()
                    return@Runnable
                }
                val deadline = entry.deadline
                val waiting = entry.waitingAtOffer || hasConnectedLine()
                IncomingRules.evaluator.execute {
                    val stillDecline = platformOr("Cannot confirm delayed rejection", false) {
                        rules.recheckDelayed(rule, waiting)
                    }
                    handler.post {
                        if (!isRinging(entry) || entry.deadline != deadline || entry.rejecting) return@post
                        cancelTimers(entry)
                        if (stillDecline && canApply(entry, rule.number) && rules.stillApplies(rule)) {
                            automaticDecline(entry, rule)
                        } else {
                            entry.ruleSilenced = false
                            updateNotifications()
                        }
                        publish()
                    }
                }
            }
            entry.expiry = expiry
            handler.postAtTime(expiry, requireNotNull(entry.deadline))
        }
    }

    private fun automaticDecline(entry: Entry, rule: IncomingRule) {
        if (!canApply(entry, rule.number) || entry.rejecting || answerRequest?.incoming == entry.id) return
        if ((entry.waitingAtOffer || hasConnectedLine()) &&
            (rule.activeMode == null || !rules.stillApplies(rule))) {
            entry.ruleSilenced = false
            return
        }
        entry.declining = rule
        decline(entry)
    }

    private fun replyTarget(id: String, number: String): Entry? {
        val entry = entries.values.firstOrNull { it.id == id } ?: return null
        if (live !== this || answerRequest?.incoming == id || entry.rejecting || entry.lookingUp || entry.answeringUntil > SystemClock.uptimeMillis() ||
            !canApply(entry, number) || entry.call.details.handle?.scheme != "tel" ||
            !CallerSms.canReplyTo(number) || !CallerSms.supported(this) || !CallerSms.hasPermission(this)) return null
        return entry
    }

    internal fun replyAccounts(id: String, number: String): Pair<List<SmsAccount>, Int?>? {
        val entry = replyTarget(id, number) ?: return null
        val preferred = CallerSms.preferredReplySim(PeaceEngine.get(this), entry.call.details.accountHandle)
        return CallerSms.picker(this, preferred)
    }

    // Recheck both the live call and the exact subscription shown on the sheet.
    // In particular a Focus timeout may already have rejected this call.
    internal fun declineWithReply(id: String, reply: CallReply) {
        val entry = replyTarget(id, reply.number)
        if (entry == null || CallerSms.scheduledSim(this, reply.sim) != reply.sim ||
            !entry.reply.stage(reply)) {
            feedback("SMS not sent. Check the incoming call and selected SIM.")
            return
        }
        decline(entry)
    }

    private fun cancelReply(entry: Entry) {
        if (entry.reply.clear()) feedback("SMS not sent. Call decline wasn’t confirmed.")
    }

    private fun decline(entry: Entry) {
        cancelTimers(entry)
        entry.rejecting = true
        val automatic = entry.declining
        // A screened rejection can still reach onCallAdded. Disconnect only while
        // that same incoming call is ringing. Manual declines keep Telecom's reject flow.
        fun disconnectRinging() = isRinging(entry) &&
            platformOr("Telecom could not disconnect the declined call", false) {
                entry.call.disconnect()
                true
            }
        var disconnected = automatic?.decision?.action == CallAction.DECLINED && disconnectRinging()
        val rejected = !disconnected && isRinging(entry) && platformOr("Telecom could not decline the call", false) {
            entry.call.reject(false, null)
            true
        }
        if (!rejected && !disconnected && automatic != null && canApply(entry, automatic.number)) {
            disconnected = disconnectRinging()
        }
        if (automatic != null) android.util.Log.d(PeacePlatform.TAG, "Auto-decline reject=$rejected disconnect=$disconnected")
        if (!rejected && !disconnected) {
            cancelReply(entry)
            entry.rejecting = false
            entry.declining = null
            sync(entry)
            return
        }
        if (automatic?.decision?.action == CallAction.DECLINED) {
            // Some dialers omit a LOCAL/REJECTED cause for disconnect(). The screening
            // worker already recorded this call if we received a handoff.
            entry.declining = null
            IncomingRules.worker.execute {
                if (entry.screened?.historyId == null) {
                    entry.historyId = platformOr("Cannot record automatic decline", null) { rules.record(automatic) }
                }
            }
        }
        updateNotifications()
        val retry = Runnable {
            entry.rejectTimeout = null
            if (isRinging(entry) && entry.rejecting) {
                cancelReply(entry)
                entry.rejecting = false
                entry.declining = null
                sync(entry)
            }
        }
        entry.rejectTimeout = retry
        if (automatic == null) {
            handler.postDelayed(retry, 3_000L)
        } else {
            // Telecom requests are asynchronous. Some OEMs accept a request yet
            // keep ringing. Use the other API once, never after answer or removal.
            val backup = Runnable {
                if (entry.rejecting && canApply(entry, automatic.number) && rules.stillApplies(automatic)) {
                    platformOr("Telecom declined the backup request", Unit) {
                        if (disconnected) entry.call.reject(false, null) else entry.call.disconnect()
                    }
                }
                if (entry.rejecting && isRinging(entry)) {
                    entry.rejectTimeout = retry
                    handler.postDelayed(retry, 2_250L)
                }
            }
            entry.rejectTimeout = backup
            handler.postDelayed(backup, 750L)
        }
        publish()
    }

    private fun finishDecline(entry: Entry, removed: Boolean = false) {
        val disconnected = entry.call.telecomState == Call.STATE_DISCONNECTED
        if (!disconnected && !removed) return
        val cause = entry.call.details.disconnectCause?.code
        if (removed || (cause != null && cause != DisconnectCause.UNKNOWN)) {
            entry.reply.finish(cause, entry.number) {
                feedback("SMS not sent. Call decline wasn’t confirmed.")
            }?.let { CallerSms.sendQuickReply(PeaceEngine.get(this), it) }
        }
        if (!disconnected) return
        val rule = entry.declining ?: return
        entry.declining = null
        android.util.Log.d(PeacePlatform.TAG, "Delayed decline disconnect cause=$cause")
        if (cause != DisconnectCause.REJECTED && cause != DisconnectCause.LOCAL) return
        val declinedAt = System.currentTimeMillis()
        IncomingRules.worker.execute {
            try {
                rules.declined(rule, entry.historyId, declinedAt)
            } catch (error: Exception) {
                android.util.Log.w(PeacePlatform.TAG, "Decline reply unavailable", error)
            }
        }
    }

    private fun isRinging(entry: Entry) = entries[entry.call] === entry && entry.call.telecomState == Call.STATE_RINGING

    override fun onSilenceRinger() {
        entries.values.filter(::isRinging).forEach { it.ringerSilenced = true }
        updateNotifications()
        publish()
    }

    internal fun answerWaiting(id: String, firstId: String, endFirst: Boolean) {
        val entry = entries.values.firstOrNull { it.id == id } ?: return
        val first = entries.values.firstOrNull { it.id == firstId } ?: return
        val line = waitingLine(entry) ?: return
        if (live !== this || !holdsDialerRole(this) || !canPresentRinging(entry) ||
            line.id != firstId || line.busy || (!endFirst && !line.canHold)) return
        val request = AnswerRequest(id, firstId, endFirst)
        answerRequest = request
        val submitted = platformOr("Cannot switch to the waiting call", false) {
            if (endFirst) first.call.disconnect() else first.call.hold()
            true
        }
        if (!submitted) {
            answerRequest = null
            feedback("Couldn’t switch calls.")
            return
        }
        cancelTimers(entry)
        waitingTone.update(null)
        publish()
        handler.postDelayed({
            if (answerRequest === request) {
                answerRequest = null
                if (isRinging(entry)) {
                    if (request.submitted) entry.ringerSilenced = false
                    feedback("Network didn’t confirm the switch. Check both calls.")
                }
                updateNotifications()
                publish()
            }
        }, 6_000L)
    }

    private fun reconcileWaiting() {
        val request = answerRequest ?: return
        val entry = entries.values.firstOrNull { it.id == request.incoming }
        val first = entries.values.firstOrNull { it.id == request.first }
        val anotherActive = entries.values.any { it !== first && it.topLevel() && it.call.telecomState == Call.STATE_ACTIVE }
        val held = first?.call?.telecomState == Call.STATE_HOLDING
        val step = waitingStep(request.endFirst, entry != null && canPresentRinging(entry),
            first == null || first.call.telecomState == Call.STATE_DISCONNECTED, held, anotherActive,
            submitted = request.submitted)
        when (step) {
            WaitingStep.WAIT -> Unit
            WaitingStep.CANCEL -> answerRequest = null
            WaitingStep.RESUME -> {
                answerRequest = null
                platformOr("Cannot resume the first call", Unit) { first?.call?.unhold(); Unit }
            }
            WaitingStep.ANSWER -> if (entry != null) {
                request.submitted = true
                if (!answerLine(entry)) {
                    answerRequest = null
                    if (!request.endFirst && held) {
                        platformOr("Cannot recover held call", Unit) { first?.call?.unhold(); Unit }
                    }
                }
            }
        }
    }

    private fun answerLine(entry: Entry): Boolean {
        if (!isRinging(entry) || entry.rejecting || entry.answeringUntil > SystemClock.uptimeMillis()) return false
        cancelTimers(entry)
        if (!platformOr("Telecom could not answer", false) {
                entry.call.answer(VideoProfile.STATE_AUDIO_ONLY)
                true
            }) {
            feedback("Couldn’t answer this call.")
            return false
        }
        entry.answeringUntil = SystemClock.uptimeMillis() + 2_500L
        entry.ringerSilenced = true
        handler.postDelayed({
            if (isRinging(entry) && entry.answeringUntil <= SystemClock.uptimeMillis()) {
                entry.ringerSilenced = false
                updateNotifications()
                publish()
            }
        }, 2_550L)
        updateNotifications()
        publish()
        return true
    }

    internal fun action(id: String, action: String) {
        val entry = entries.values.firstOrNull { it.id == id } ?: return
        if (answerRequest?.incoming == id) return
        if (action == ANSWER) {
            waitingLine(entry)?.let {
                answerWaiting(id, it.id, endFirst = false)
                return
            }
        }
        platformOr("Telecom could not complete the call action", Unit) {
            when (action) {
                ANSWER -> answerLine(entry)
                DECLINE -> if (isRinging(entry) && !entry.rejecting &&
                    entry.answeringUntil <= SystemClock.uptimeMillis()) decline(entry)
                END -> control(id, CallCommand.End)
            }
        }
    }

    internal fun requestVideo(id: String) {
        val entry = entries.values.firstOrNull { it.id == id && it.topLevel() } ?: return
        if (live !== this || !holdsDialerRole(this) || !unlocked() ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
            entries.values.any(::isRinging)) {
            feedback("Unlock your phone and allow camera access to upgrade.")
            return
        }
        entry.video.request(entry.call.telecomState == Call.STATE_ACTIVE, entry.isConference)
    }

    internal fun control(id: String, command: CallCommand): Boolean {
        val entry = entries.values.firstOrNull { it.id == id } ?: return false
        val call = entry.call
        val accepted = platformOr("Telecom could not complete the call action", false) {
            controls(call, audio.snapshot()).dispatch(command, object : CallControlPort {
                override fun mute(value: Boolean) = audio.mute(value)
                override fun output(id: String) = audio.select(id)
                override fun hold(value: Boolean) {
                    if (answerRequest?.first == id) answerRequest = null
                    val expected = if (value) Call.STATE_HOLDING else Call.STATE_ACTIVE
                    if (value) call.hold() else call.unhold()
                    entry.holdCheck?.let(handler::removeCallbacks)
                    val check = Runnable {
                        entry.holdCheck = null
                        if (entries[call] === entry && call.telecomState != expected &&
                            call.telecomState in listOf(Call.STATE_ACTIVE, Call.STATE_HOLDING)) {
                            feedback("The network hasn’t confirmed the hold change.")
                        }
                        publish()
                    }
                    entry.holdCheck = check
                    handler.postDelayed(check, 2_500L)
                }
                override fun key(digit: Char) {
                    if (entry.digits.size >= 32) error("DTMF queue is full")
                    entry.digits.addLast(digit)
                    if (entry.toneStep == null) playNextDigit(entry)
                }
                override fun end() = call.disconnect()
            })
        }
        if (!accepted && command != CallCommand.End) feedback("This control is unavailable for the current call.")
        return accepted
    }

    private fun playNextDigit(entry: Entry) {
        val call = entry.call
        if (entries[call] !== entry || call.telecomState != Call.STATE_ACTIVE) {
            stopDigits(entry)
            return
        }
        val digit = entry.digits.removeFirstOrNull() ?: return
        val started = platformOr("Cannot send the keypad digit", false) {
            call.playDtmfTone(digit)
            true
        }
        if (!started) {
            feedback("Android couldn’t send the keypad digit.")
            stopDigits(entry)
            return
        }
        entry.tonePlaying = true
        val stop = Runnable {
            stopTone(entry)
            val pause = Runnable {
                entry.toneStep = null
                playNextDigit(entry)
            }
            entry.toneStep = pause
            handler.postDelayed(pause, 80L)
        }
        entry.toneStep = stop
        handler.postDelayed(stop, 180L)
    }

    private fun stopTone(entry: Entry) {
        if (!entry.tonePlaying) return
        entry.tonePlaying = false
        platformOr("Cannot stop the keypad tone", Unit) { entry.call.stopDtmfTone() }
    }

    private fun stopDigits(entry: Entry) {
        entry.toneStep?.let(handler::removeCallbacks)
        entry.toneStep = null
        entry.digits.clear()
        stopTone(entry)
    }

    internal fun selectAccount(id: String, account: DialAccount) {
        val call = entries.values.firstOrNull { it.id == id }?.call ?: return
        if (call.telecomState == Call.STATE_SELECT_PHONE_ACCOUNT) {
            platformOr("Cannot select this SIM", Unit) { call.phoneAccountSelected(account.handle, false) }
        }
    }

    override fun onMuteStateChanged(isMuted: Boolean) = audio.onMuteChanged(isMuted)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) = audio.onEndpointChanged(callEndpoint)
    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) =
        audio.onEndpointsChanged(availableEndpoints)

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) = audio.onLegacyState(audioState)

    internal fun hasConnectedCall(): Boolean =
        entries.keys.any { it.telecomState !in listOf(Call.STATE_RINGING, Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING) }

    private fun feedback(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun Entry.topLevel() = call.parent == null && entries.keys.none { it !== call && call in it.children }

    private fun activeTarget() = entries.values.singleOrNull {
        it.topLevel() && it.call.telecomState == Call.STATE_ACTIVE &&
            !it.call.details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) &&
            !it.call.details.hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL) &&
            !it.call.details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)
    }

    internal fun isRecordingTarget(id: String) = activeTarget()?.id == id && holdsDialerRole(this)

    internal fun recorderIdle() {
        handler.post { if (live === this) syncRecording() }
    }

    internal fun recordSettingChanged() {
        VoiceRecorder.state.call?.takeIf { it.automatic }?.let { VoiceRecorder.finishCall(it.id) }
    }

    internal fun toggleRecording(id: String) {
        val entry = activeTarget()?.takeIf { it.id == id && holdsDialerRole(this) } ?: return
        val state = VoiceRecorder.state
        when {
            state.busy -> feedback("Recorder is busy.")
            state.began != null && state.call?.id == id -> {
                entry.plan.manualStop()
                VoiceRecorder.finishCall(id)
            }
            state.began != null || VoiceRecorder.chatMicInUse -> feedback("Another recording is in progress.")
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                feedback("Allow microphone access to record.")
            else -> {
                entry.plan.manualStop() // A manual decision takes precedence for this call.
                VoiceRecorder.start(this, CallCapture(id, entry.label, automatic = false))
            }
        }
    }

    // Stop before changing owners. A held line must never collect the next caller's audio.
    private fun syncRecording(): Unit = platformOr("Cannot update call recording", Unit) {
        val state = VoiceRecorder.state
        val owner = state.call
        val target = activeTarget()
        if (owner == null && target == null) return@platformOr
        val scope = ringtoneStore.autoRecordCalls
        if (owner != null) {
            val current = entries.values.firstOrNull { it.id == owner.id }
            val stillAllowed = !owner.automatic || scope == AutoRecordScope.ALL ||
                (scope == AutoRecordScope.UNKNOWN && current != null && !current.isConference &&
                    current.checkedNumber == current.number && current.saved == false &&
                    current.platformContact == null && current.savedName == null &&
                    checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
            if (current == null || current !== target || !stillAllowed || !holdsDialerRole(this)) {
                if (current != null && current.topLevel() && current.call.telecomState == Call.STATE_HOLDING &&
                    state.began != null && stillAllowed) current.plan.onHeld(owner.automatic)
                VoiceRecorder.finishCall(owner.id)
            }
            return@platformOr
        }
        val entry = target ?: return@platformOr
        val manual = entry.plan.manualPending
        val number = entry.number
        val known = entry.savedName != null || entry.platformContact != null
        if (!manual && scope == AutoRecordScope.UNKNOWN && !entry.isConference && !known) {
            if (number.isNullOrBlank() || entry.call.details.handle?.scheme != "tel" ||
                checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
                return@platformOr
            if (entry.checkedNumber != number) {
                entry.checkedNumber = number
                entry.saved = null
                IncomingRules.worker.execute {
                    val saved = platformOr("Cannot check recording scope", null) {
                        phone.key(number).takeIf { it.isNotBlank() }?.let(phone::isSaved)
                    }
                    handler.post {
                        if (entries[entry.call] === entry && entry.checkedNumber == number && entry.number == number) {
                            entry.saved = saved
                            syncRecording()
                        }
                    }
                }
                return@platformOr
            }
        }
        val busy = state.busy || state.began != null || VoiceRecorder.chatMicInUse
        if (entry.plan.onActive(scope, if (known) true else entry.saved, entry.isConference, busy) &&
            holdsDialerRole(this) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            VoiceRecorder.start(this, CallCapture(entry.id, entry.label, automatic = !manual))
        }
    }

    private fun otherLines(primary: Entry) = entries.values.filter {
        it !== primary && it.topLevel() && it.call.telecomState !in
            listOf(Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED)
    }

    private fun multi(entry: Entry): MultiCallControls {
        val primary = entry.call
        val details = primary.details
        val others = otherLines(entry)
        val held = others.singleOrNull()?.takeIf { it.call.telecomState == Call.STATE_HOLDING }
        return multiCallControls(
            active = primary.telecomState == Call.STATE_ACTIVE,
            canAdd = others.isEmpty() && canAddCall() && primary.details.accountHandle != null && pendingAdd == null,
            hold = details.can(Call.Details.CAPABILITY_HOLD), otherId = held?.id,
            conferenceable = held != null && (held.call in primary.conferenceableCalls || primary in held.call.conferenceableCalls),
            canMerge = details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE),
            canSwap = details.can(Call.Details.CAPABILITY_SWAP_CONFERENCE),
            conference = entry.isConference, participants = primary.children.count {
                it.telecomState != Call.STATE_DISCONNECTED && it.telecomState != Call.STATE_DISCONNECTING
            },
            canResume = held != null && (held.call.details.can(Call.Details.CAPABILITY_HOLD) ||
                held.call.details.can(Call.Details.CAPABILITY_SUPPORT_HOLD)) && details.can(Call.Details.CAPABILITY_HOLD)
        )
    }

    override fun onCanAddCallChanged(canAddCall: Boolean) = publish()

    internal fun pairAction(id: String, expected: MultiCallControls, merge: Boolean) {
        val primary = entries.values.firstOrNull { it.id == id && it.topLevel() } ?: return
        val current = multi(primary)
        if (current != expected) {
            feedback("Call state changed. Try again.")
            publish()
            return
        }
        val call = primary.call
        val other = entries.values.firstOrNull { it.id == current.otherId }?.call
        val requested = platformOr("Cannot update conference", false) {
            if (merge) when (current.merge) {
                MergeAction.JOIN_PAIR -> {
                    if (other == null) return@platformOr false
                    if (other in call.conferenceableCalls) call.conference(other)
                    else if (call in other.conferenceableCalls) other.conference(call)
                    else return@platformOr false
                }
                MergeAction.MERGE_CONFERENCE -> call.mergeConference()
                MergeAction.NONE -> return@platformOr false
            } else when (current.swap) {
                SwapAction.SWAP_CONFERENCE -> call.swapConference()
                // Telecom puts the current foreground call on hold when the other line resumes.
                SwapAction.RESUME_HELD -> if (other != null) other.unhold() else return@platformOr false
                SwapAction.NONE -> return@platformOr false
            }
            true
        }
        if (!requested) feedback("This call action is unavailable.")
    }

    private class PendingAdd(id: String, val account: android.telecom.PhoneAccountHandle) {
        val request = AddCallRequest(id)
    }
    private var pendingAdd: PendingAdd? = null

    private fun unlocked() = getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false

    internal fun beginAdd(id: String): String? {
        val entry = entries.values.firstOrNull { it.id == id && it.topLevel() } ?: return null
        if (!unlocked()) {
            feedback("Unlock your phone before adding a call.")
            return null
        }
        val handle = entry.call.details.accountHandle
        if (handle == null || !multi(entry).add || !holdsDialerRole(this) ||
            checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED ||
            dialAccounts(this).none { it.handle == handle }) {
            feedback("Add call is unavailable. Check Phone access and your calling SIM.")
            return null
        }
        val pending = PendingAdd(id, handle)
        pendingAdd = pending
        if (!control(id, CallCommand.Hold)) {
            pendingAdd = null
            return null
        }
        handler.postDelayed({
            if (pendingAdd === pending && !pending.request.held) {
                pendingAdd = null
                publish()
            }
        }, 5_000L)
        return pending.request.token
    }

    internal fun adding(token: String) = pendingAdd?.request?.accepts(token) == true

    internal fun additionalAccount(token: String): DialAccount? {
        val pending = pendingAdd?.takeIf { it.request.accepts(token) } ?: return null
        return dialAccounts(this).firstOrNull { it.handle == pending.account }
    }

    internal fun cancelAdd(token: String) {
        val request = pendingAdd?.request?.takeIf { it.accepts(token) } ?: return
        request.cancelled = true
        reconcileAdd()
    }

    private fun reconcileAdd() {
        val pending = pendingAdd?.request ?: return
        val entry = entries.values.firstOrNull { it.id == pending.id && it.topLevel() && isOngoing(it) }
        if (entry == null || otherLines(entry).isNotEmpty()) {
            pendingAdd = null
            return
        }
        if (entry.call.telecomState == Call.STATE_HOLDING) {
            pending.held = true
            if (pending.cancelled) {
                pendingAdd = null
                platformOr("Cannot resume original call", Unit) { entry.call.unhold() }
            }
        } else if (pending.held) pendingAdd = null
    }

    internal fun placeAdditional(token: String, input: String): Boolean {
        val pending = pendingAdd ?: return false
        val request = pending.request
        if (!request.ready(token)) {
            if (request.accepts(token)) feedback("Wait for the first call to go on hold.")
            return false
        }
        val entry = entries.values.firstOrNull { it.id == request.id && it.topLevel() } ?: return false
        val number = additionalNumber(input)
        if (number == null) {
            feedback("Enter a phone number without service codes.")
            return false
        }
        val placed = platformOr("Cannot place additional call", false) {
            if (entry.call.telecomState != Call.STATE_HOLDING || otherLines(entry).isNotEmpty() ||
                !canAddCall() || !unlocked() || !holdsDialerRole(this) ||
                checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
                return@platformOr false
            val phones = getSystemService(android.telephony.TelephonyManager::class.java)
            if (phones?.isEmergencyNumber(number) != false) return@platformOr false
            val telecom = getSystemService(TelecomManager::class.java) ?: return@platformOr false
            val handle = entry.call.details.accountHandle ?: return@platformOr false
            if (handle != pending.account || additionalAccount(token) == null) return@platformOr false
            telecom.placeCall(android.net.Uri.fromParts("tel", number, null), android.os.Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            })
            true
        }
        if (!placed) {
            feedback("Couldn’t add this call on the current SIM.")
            cancelAdd(token)
            return false
        }
        request.submitted = true
        handler.postDelayed({
            if (pendingAdd === pending) {
                request.cancelled = true
                reconcileAdd()
                publish()
            }
        }, 15_000L)
        return true
    }

    internal fun snapshot(): List<InCallItem> {
        val audioState = audio.snapshot()
        return entries.values.mapNotNull { entry ->
            val call = entry.call
            val state = call.telecomState
            if (!entry.topLevel() || state == Call.STATE_DISCONNECTED || state == Call.STATE_DISCONNECTING || entry.lookingUp) return@mapNotNull null
            InCallItem(entry.id, entry.label, entry.number, state, call.details.connectTimeMillis,
                entry.deadline, entry.silent, entry.rejecting, controls(call, audioState), multi(entry),
                waitingLine(entry), answerRequest?.incoming == entry.id ||
                    (state == Call.STATE_RINGING && entry.answeringUntil > SystemClock.uptimeMillis()),
                entry.video.snapshot(state == Call.STATE_ACTIVE, entry.isConference))
        }
    }

    private fun controls(call: Call, audio: CallAudio): CallControls {
        val state = call.telecomState
        val phase = when (state) {
            Call.STATE_ACTIVE -> CallPhase.ACTIVE
            Call.STATE_HOLDING -> CallPhase.HELD
            Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING, Call.STATE_DISCONNECTED,
            Call.STATE_DISCONNECTING -> CallPhase.OTHER
            else -> CallPhase.CONNECTING
        }
        val canHold = call.details.can(Call.Details.CAPABILITY_HOLD) ||
            (phase == CallPhase.HELD && call.details.can(Call.Details.CAPABILITY_SUPPORT_HOLD))
        return CallControls(phase, canHold, audio)
    }

    private fun cancelTimers(entry: Entry) {
        entry.lookup?.let(handler::removeCallbacks)
        entry.expiry?.let(handler::removeCallbacks)
        entry.rejectTimeout?.let(handler::removeCallbacks)
        entry.lookup = null
        entry.expiry = null
        entry.rejectTimeout = null
        entry.lookingUp = false
        entry.deadline = null
        entry.cpu?.let { lock ->
            platformOr("Cannot release the decline timer", Unit) { if (lock.isHeld) lock.release() }
        }
        entry.cpu = null
    }

    private fun dispose(entry: Entry) {
        cancelTimers(entry)
        stopDigits(entry)
        entry.holdCheck?.let(handler::removeCallbacks)
        entry.video.clearRequest()
        entry.call.unregisterCallback(entry.callback)
        notices.cancel(entry.notificationId)
    }

    override fun onDestroy() {
        if (live === this) VoiceRecorder.state.call?.let { VoiceRecorder.finishCall(it.id) }
        pendingAdd = null
        ringer.stop()
        waitingTone.update(null)
        answerRequest = null
        if (watchingRingSettings) unregisterReceiver(ringSettings)
        entries.values.forEach(::dispose)
        entries.clear()
        updateNotifications()
        handler.removeCallbacksAndMessages(null)
        if (live === this) live = null
        publish()
        super.onDestroy()
    }

    private data class IncomingNotice(val alert: IncomingAlert, val ringChannel: String?,
                                      val waiting: WaitingLine?, val label: String)
    private data class CallNotice(val callId: String, val incoming: IncomingNotice?, val ongoingLabel: String?, val state: Int)

    private inner class Entry(val call: Call) {
        val id: String = UUID.randomUUID().toString()
        val notificationId = nextNotificationId++
        val plan = CallRecordingPlan()
        val video = CarrierVideo(call, handler, { publish() }, ::feedback)
        var checkedNumber: String? = null
        var saved: Boolean? = null
        val isConference get() = call.details.hasProperty(Call.Details.PROPERTY_CONFERENCE) ||
            call.details.hasProperty(Call.Details.PROPERTY_GENERIC_CONFERENCE) || call.children.isNotEmpty()
        val number: String? get() = if (isConference) null else call.details.handle?.schemeSpecificPart
            ?.takeIf { call.details.handlePresentation == TelecomManager.PRESENTATION_ALLOWED && it.isNotBlank() }
        val platformContact: String? get() =
            if (Build.VERSION.SDK_INT >= 30 && number != null) call.details.contactDisplayName?.takeIf(String::isNotBlank)
            else null
        val label: String get() = if (isConference) "Conference call" else platformContact ?: savedName?.takeIf { number == contactFor }
            ?: call.details.callerDisplayName
            ?.takeIf { call.details.callerDisplayNamePresentation == TelecomManager.PRESENTATION_ALLOWED && it.isNotBlank() }
            ?: number ?: "Unknown caller"
        var contactFor: String? = null
        var savedName: String? = null
        var waitingAtOffer = false
        var evaluated = false
        var lookingUp = false
        val presentation = CallPresentation()
        var fullScreenOffered = false
        var ruleSilenced = false
        var ringerSilenced = false
        val silent get() = ruleSilenced || ringerSilenced
        var rejecting = false
        var answeringUntil = 0L
        val reply = PendingCallReply()
        var secondaryNotice: IncomingNotice? = null
        var deadline: Long? = null
        var lookup: Runnable? = null
        var expiry: Runnable? = null
        var rejectTimeout: Runnable? = null
        val digits = ArrayDeque<Char>()
        var toneStep: Runnable? = null
        var tonePlaying = false
        var holdCheck: Runnable? = null
        var cpu: PowerManager.WakeLock? = null
        var screened: ScreenedCall? = null
        var declining: IncomingRule? = null
        // Written and read only on IncomingRules.worker, which also orders the history promotion.
        var historyId: Long? = null
        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) = sync(this@Entry)
            override fun onDetailsChanged(call: Call, details: Call.Details) = sync(this@Entry)
            override fun onChildrenChanged(call: Call, children: MutableList<Call>) = sync(this@Entry)
            override fun onParentChanged(call: Call, parent: Call?) = sync(this@Entry)
            override fun onVideoCallChanged(call: Call, videoCall: InCallService.VideoCall?) = sync(this@Entry)
            override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) = publish()
        }
    }

    companion object {
        internal const val ANSWER = "app.peacemode.ANSWER"
        internal const val HOLD_ANSWER = "app.peacemode.HOLD_ANSWER"
        internal const val DECLINE = "app.peacemode.DECLINE"
        internal const val END = "app.peacemode.END"
        internal const val CALL_ID = "app.peacemode.CALL_ID"
        internal var live: PeaceInCallService? = null
            private set
        internal val observers = linkedSetOf<() -> Unit>()
        internal fun hasLiveCalls(): Boolean = visibleCallId() != null
        internal fun visibleCallId(): String? = live?.preferredVisibleCall()?.id
        internal fun vibrationChanged() { live?.updateNotifications() }
        internal fun ringtoneChanged() {
            live?.let {
                it.ringer.stop()
                it.updateNotifications()
            }
        }

        private val ONGOING_STATES = setOf(Call.STATE_CONNECTING, Call.STATE_DIALING, Call.STATE_SELECT_PHONE_ACCOUNT,
            Call.STATE_ACTIVE, Call.STATE_HOLDING, Call.STATE_PULLING_CALL)
        private const val CALL_NOTIFICATION_ID = 299
        private var nextNotificationId = 300
        private fun publish() = observers.toList().forEach { it() }
    }
}

/** One per Telecom call. A pending screening decision does not use up the first presentation. */
internal class CallPresentation {
    private var handled = false

    fun takeInitialPresentation(eligible: Boolean, alreadyConnected: Boolean): Boolean {
        if (!eligible || handled) return false
        handled = true
        // Telecom can rebind the service to an existing call after process recreation.
        return !alreadyConnected
    }
}

internal data class InCallItem(
    val id: String, val name: String, val number: String?, val state: Int, val connectedAt: Long,
    val deadline: Long?, val silent: Boolean, val rejecting: Boolean, val controls: CallControls,
    val multi: MultiCallControls = MultiCallControls(),
    val waiting: WaitingLine? = null, val switching: Boolean = false,
    val video: CarrierVideoState = CarrierVideoState()
)

@Suppress("DEPRECATION")
private val Call.telecomState: Int get() = if (Build.VERSION.SDK_INT >= 31) details.state else state
