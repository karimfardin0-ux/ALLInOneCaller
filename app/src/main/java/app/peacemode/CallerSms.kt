package app.peacemode

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.SmsManager
import android.telephony.SmsMessage as PlatformSmsMessage
import android.telephony.SubscriptionManager
import java.util.UUID

internal object CallerSms {
    private val destinationNumber = Regex("\\+?[0-9]{7,15}")
    private val manualNumber = Regex("\\+?[0-9]{1,15}")
    internal const val MANUAL_RESULT = "manual-sms-sent"
    internal const val CHAT_MESSAGE_ID = "chat_message_id"
    val observers = linkedSetOf<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun changed() {
        main.post { observers.toList().forEach { it() } }
    }

    fun canSendTo(number: String) = smsPhoneNumber(number)?.let(manualNumber::matches) == true

    fun sendMms(engine: PeaceEngine, key: String, message: SmsMessage, caption: String, subscription: Int?): Boolean =
        CarrierMms.submit(engine, key, message, caption, subscription)

    fun mediaLinkAccess(context: Context, subscription: Int?): String? = when {
        !supported(context) -> "Carrier SMS is unavailable on this device."
        !hasPermission(context) -> "Android SMS sending permission is off. Allow SMS sending and tap Resend."
        resolveSim(context, subscription) == null ->
            "No active SMS SIM is selected. Choose one and tap Resend."
        else -> null
    }

    fun sendMediaLink(
        engine: PeaceEngine, send: MediaSend, number: String, text: String, subscription: Int?,
        allowed: () -> Boolean
    ): String? {
        val context = engine.context
        mediaLinkAccess(context, subscription)?.let { return it }
        val route = route(context, subscription) ?: return "Android couldn’t open an active SMS SIM."
        val (sim, manager) = route
        val parts = platformOr("Cannot split the media link SMS", null) { manager.divideMessage(text) }
            ?.takeIf { it.isNotEmpty() } ?: return "Android couldn’t prepare the media link SMS."
        if (!allowed() || !engine.store.media.stageLink(send, text, sim, parts.size)) return "Media link sending stopped."
        var reason = "Android couldn’t start the media link SMS."
        return if (allowed() && submit(context, manager, number, parts, SmsSendSource.CHAT, send.id, send.attempt) {
                reason = "SMS · ${mediaFailure(it)}"
            }) null else reason
    }

    fun supported(context: Context): Boolean = context.packageManager.hasSystemFeature(
        if (Build.VERSION.SDK_INT >= 33) PackageManager.FEATURE_TELEPHONY_MESSAGING
        else PackageManager.FEATURE_TELEPHONY
    )

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    fun smsSubscription(context: Context): Int? = resolveSim(context, null)

    fun resolveSim(context: Context, preferred: Int?): Int? = route(context, preferred)?.id

    fun scheduledSim(context: Context, selected: Int): Int? =
        route(context, selected, pinChosen = true)?.id

    fun smsManager(context: Context, subscription: Int): SmsManager? = route(context, subscription)?.manager

    @Suppress("DEPRECATION")
    private fun route(context: Context, preferred: Int?, preferSystem: Boolean = false,
                      active: List<SmsAccount>? = activeSmsAccounts(context),
                      pinChosen: Boolean = false): SmsRoute<SmsManager>? {
        val default = platformOr("Cannot read the SMS default", null) {
            SubscriptionManager.getDefaultSmsSubscriptionId()
        }
        val base = platformOr("Cannot open Android SMS", null) {
            if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java)
            else SmsManager.getDefault()
        }
        return bindSmsRoute(active, preferred, default, base,
            scoped = { id -> if (Build.VERSION.SDK_INT >= 31) base?.createForSubscriptionId(id) else null },
            legacy = { id -> SmsManager.getSmsManagerForSubscriptionId(id) },
            readId = { manager ->
                val id = manager.subscriptionId
                val inactive = active == null && context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
                    PackageManager.PERMISSION_GRANTED && platformOr("Cannot verify the current SIM", false) {
                        context.getSystemService(SubscriptionManager::class.java)?.isActiveSubscriptionId(id) == false
                    }
                if (inactive) null else id
            }, preferSystem = preferSystem, pinChosen = pinChosen)
    }

    fun picker(context: Context, chosen: Int?): Pair<List<SmsAccount>, Int?> {
        val active = activeSmsAccounts(context)
        return active.orEmpty() to route(context, chosen, active = active)?.id
    }

    fun replyForMode(
        engine: PeaceEngine, expectedSessionId: String, decision: CallDecision, number: String, callId: Long, name: String?,
        account: android.telecom.PhoneAccountHandle?
    ) {
        if (decision.action == CallAction.ALLOWED) return
        val session = engine.active()?.takeIf { it.id == expectedSessionId && it.isProtecting } ?: return
        val mode = engine.store.modes().firstOrNull { it.id == session.modeId } ?: return
        val message = modeSmsReply(mode, session, decision, engine.now(), name,
            engine.store.options.smsDefaultTemplate) ?: return
        try {
            if (engine.store.options.smsReplies) send(engine, number, callId, message, account) {
                val live = engine.active()
                engine.store.options.smsReplies && live?.id == expectedSessionId &&
                    live.isProtecting && live.remaining(engine.now()) > 0L
            }
        } catch (error: Exception) {
            android.util.Log.w(PeacePlatform.TAG, "Carrier reply failed", error)
        }
        if (decision.action != CallAction.DECLINED) return
        // Never put WhatsApp work on the screening, call history or SMS executor.
        whatsAppWorker.execute {
            try {
                launchWhatsAppReply(engine, session, number, callId, name, message)
            } catch (error: Exception) {
                android.util.Log.w(PeacePlatform.TAG, "WhatsApp reply unavailable", error)
            }
        }
    }

    private val whatsAppWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun activeModeReply(engine: PeaceEngine, name: String?): Pair<Session, String>? {
        val session = engine.refresh()?.takeIf { it.isProtecting && it.remaining(engine.now()) > 0L } ?: return null
        val mode = engine.store.modes().firstOrNull { it.id == session.modeId } ?: return null
        val decision = CallDecision(CallAction.DECLINED, CallReason.QUIET, false)
        val message = modeSmsReply(mode, session, decision, engine.now(), name,
            engine.store.options.smsDefaultTemplate) ?: return null
        return session to message
    }

    fun whatsappE164(context: Context, number: String): String? {
        val clean = number.trim()
        val digits = clean.filter(Char::isDigit)
        val e164 = if (!clean.startsWith("+") && digits.length == 10) "+91$digits"
            else PhoneIdentity(context).key(clean)
        return e164.takeIf { it.startsWith("+") && it.drop(1).matches(Regex("[1-9][0-9]{6,14}")) }
    }

    private fun launchWhatsAppReply(
        engine: PeaceEngine, session: Session, number: String, callId: Long, name: String?, message: String
    ) {
        val store = engine.store
        if (!store.autoReplyWhatsApp || message.isBlank()) return
        val e164 = whatsappE164(engine.context, number) ?: return
        val packageName = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { candidate ->
            platformOr("Cannot find WhatsApp", false) {
                engine.context.packageManager.getPackageInfo(candidate, 0)
                true
            }
        } ?: return
        val now = System.currentTimeMillis()
        if (!PeaceAccessibilityService.connected) return
        val confirmedName = name?.takeIf { uniqueWhatsAppNumber(engine.context, it) == e164 }
        val pending = PendingWhatsAppReply(e164, confirmedName, message, callId, session.id, session.modeId, now, packageName)
        val armed = synchronized(engine) {
            val live = engine.active()
            validWhatsAppSession(live, engine.now(), store.autoReplyWhatsApp, session.id) && store.armWhatsApp(pending)
        }
        if (!armed) return
        main.postDelayed({ store.clearPendingWhatsAppReply(pending) }, WHATSAPP_DISPATCH_MS)
        val uri = Uri.parse("https://api.whatsapp.com/send").buildUpon()
            .appendQueryParameter("phone", e164.drop(1)).appendQueryParameter("text", message).build()
        val opened = platformOr("Cannot open WhatsApp auto-reply", false) {
            engine.context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
            true
        }
        if (!opened) store.clearPendingWhatsAppReply(pending)
    }

    fun replyForContact(
        engine: PeaceEngine, rule: ContactRule, decision: CallDecision, number: String, callId: Long, name: String?,
        account: android.telecom.PhoneAccountHandle?
    ) {
        if (engine.store.contactRule() != rule) return
        val template = rule.smsMessage(decision) ?: return
        val inherited = engine.store.options.smsDefaultTemplate
        val message = expandSmsTemplate(if (template == ContactRule.SMS_MESSAGE) inherited ?: template else template,
            callerName = name).take(MODE_SMS_LIMIT)
        send(engine, number, callId, message, account) { engine.store.contactRule() == rule }
    }

    fun replyForUnknown(engine: PeaceEngine, decision: CallDecision, number: String, callId: Long,
                        account: android.telecom.PhoneAccountHandle?) {
        val options = engine.store.options
        if (decision.action != CallAction.DECLINED || !options.canReplyToUnknown) return
        val message = renderUnknownSms(options.unknownSmsTemplate) ?: return
        send(engine, number, callId, message, account) { engine.store.options.canReplyToUnknown }
    }

    fun preferredReplySim(engine: PeaceEngine, account: android.telecom.PhoneAccountHandle?): Int? {
        // Phone account IDs and SIM slots are not subscription IDs.
        val incoming = if (account != null && Build.VERSION.SDK_INT >= 30) {
            platformOr("Cannot match the incoming SIM", null) {
                engine.context.getSystemService(android.telephony.TelephonyManager::class.java)
                    ?.createForPhoneAccountHandle(account)?.subscriptionId
            }
        } else null
        return callerReplyPreference(engine.store.callerReplySim, incoming)
    }

    fun canReplyTo(number: String) = smsPhoneNumber(number)?.let(destinationNumber::matches) == true

    fun sendQuickReply(engine: PeaceEngine, reply: CallReply) {
        ScheduledSms.worker.execute {
            val submitted = platformOr("Cannot submit the call reply", false) {
                sendManual(engine, reply.number, reply.message, reply.sim, quickReply = true) != null
            }
            if (!submitted) main.post {
                android.widget.Toast.makeText(engine.context, "SMS not sent. Check your SIM and SMS access.",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun send(
        engine: PeaceEngine, number: String, callId: Long, message: String,
        account: android.telecom.PhoneAccountHandle? = null, stillCurrent: () -> Boolean
    ) {
        val destination = smsPhoneNumber(number)?.takeIf(destinationNumber::matches) ?: return
        if (message.isBlank()) return
        val preferred = preferredReplySim(engine, account)
        val plan = prepare(engine.context, message, preferred)
        val reserved = synchronized(engine) {
            stillCurrent() && engine.store.reserveSmsReply(callId, engine.store.options.smsCooldown,
                message, plan.parts.size, engine.now().wall, plan.sim)
        }
        if (!reserved) {
            android.util.Log.d(PeacePlatform.TAG, "Caller SMS skipped, existing reservation, cooldown or mode ended")
            return
        }
        val error = dispatch(engine.context, plan, destination, SmsSendSource.REPLY, callId, null)
        android.util.Log.d(PeacePlatform.TAG, "Caller SMS subId=${plan.sim} parts=${plan.parts.size} submitted=${error == null}")
        if (error != null) engine.store.failSmsReply(callId, error)
        changed()
    }

    private data class Plan(val sim: Int?, val manager: SmsManager? = null,
        val parts: ArrayList<String> = arrayListOf(), val error: String? = null)

    private fun prepare(context: Context, message: String, preferred: Int?, preferSystem: Boolean = false,
                        pinChosen: Boolean = false): Plan {
        if (!supported(context)) return Plan(null, error = "Carrier SMS unavailable on this device")
        if (!hasPermission(context)) return Plan(null, error = "SEND_SMS permission denied")
        val (sim, manager) = route(context, preferred, preferSystem, pinChosen = pinChosen)
            ?: return Plan(null, error = if (pinChosen) "Selected SIM unavailable. Choose a SIM to retry."
                else "Choose an active SMS SIM in the chat or in Android settings")
        return try {
            val parts = manager.divideMessage(message)
            if (parts.isNullOrEmpty()) Plan(sim, error = "Cannot encode SMS") else Plan(sim, manager, parts)
        } catch (e: RuntimeException) {
            Plan(sim, error = dispatchError(e))
        }
    }

    private fun dispatchError(e: RuntimeException) =
        e.javaClass.simpleName + (e.message?.take(160)?.let { " · $it" } ?: "")

    private fun dispatch(context: Context, plan: Plan, number: String, source: SmsSendSource,
                         id: Long, attempt: String?, locationToken: String? = null): String? {
        val manager = plan.manager ?: return plan.error ?: "SMS service unavailable"
        var reason = "Android could not start the SMS"
        return if (submit(context, manager, number, plan.parts, source, id, attempt, locationToken, plan.sim) {
            reason = dispatchError(it)
        }) null else reason
    }

    fun sendManual(
        engine: PeaceEngine, address: String, message: String, subscription: Int?, scheduledId: Long? = null,
        retryId: Long? = null, retryReplyId: Long? = null, locationToken: String? = null,
        quickReply: Boolean = false, pinChatSim: Boolean = false
    ): Long? {
        val context = engine.context
        val store = engine.store.chat
        val number = smsPhoneNumber(address)?.takeIf(manualNumber::matches) ?: return null
        if (message.isBlank()) return null
        val plan = prepare(context, message, subscription, preferSystem = retryId != null || retryReplyId != null,
            pinChosen = scheduledId != null || quickReply || pinChatSim)
        if ((quickReply || pinChatSim) && (!scheduledSimMatches(subscription, plan.sim) || plan.manager == null)) return null
        // A scheduled message is authorized for the saved subscription only.
        // A manual resend is a new, explicit choice by the user.
        if (scheduledId != null && !scheduledSimMatches(subscription, plan.sim)) {
            store.fail(scheduledId, plan.error ?: "Scheduled SIM unavailable. Choose a SIM to retry.")
            changed()
            return scheduledId
        }
        val count = plan.parts.size
        val prefix = when {
            quickReply -> QUICK_REPLY_PREFIX
            scheduledId != null -> SCHEDULED_PREFIX
            pinChatSim -> CHAT_SIM_PREFIX
            else -> ""
        }
        val attempt = prefix + UUID.randomUUID().toString()
        val key = PhoneIdentity(context).key(number)
        val source = if (retryReplyId == null) SmsSendSource.CHAT else SmsSendSource.REPLY
        val id = when {
            retryReplyId != null -> retryReplyId.takeIf { store.retryReply(it, key, count, attempt, System.currentTimeMillis(), plan.sim) }
            retryId != null -> retryId.takeIf { store.retrySms(it, key, count, plan.sim, attempt) }
            scheduledId != null -> scheduledId.takeIf { store.setParts(it, count, attempt, plan.sim) }
            else -> store.add(key, number, message, System.currentTimeMillis(), plan.sim,
                scheduled = false, parts = count, attempt = attempt)
        } ?: return null
        changed()
        val error = dispatch(context, plan, number, source, id, attempt, locationToken)
        if (error != null) {
            if (source == SmsSendSource.CHAT) store.fail(id, error) else engine.store.failSmsReply(id, error)
            changed()
            if (quickReply) return null
        }
        return id
    }

    fun retryFailedRoute(engine: PeaceEngine, source: SmsSendSource, id: Long, attempt: String?,
                         started: Long, locationToken: String?, noDefault: Boolean, originalSim: Int) {
        val store = engine.store
        val request = store.chat.failedRoute(source, id, attempt) ?: return
        fun current(): Boolean {
            if (!mayRetrySmsRoute(attempt, started, android.os.SystemClock.elapsedRealtime())) return false
            if (locationToken != null && !LocationShareService.isCurrent(locationToken)) return false
            if (source != SmsSendSource.REPLY || attempt != null) return true
            return when (request.scope) {
                IncomingRules.UNKNOWN_SCOPE -> store.options.canReplyToUnknown
                SINGLE_CONTACT_SCOPE -> store.contactRule()?.let { rule ->
                    rule.enabled && rule.sendSms && rule.calls.declines && rule.numbers.any {
                        PhoneIdentity(engine.context).matches(it, request.address)
                    }
                } == true
                else -> store.options.smsReplies && engine.active()?.let {
                    it.id == request.scope && it.isProtecting && it.remaining(engine.now()) > 0L
                } == true
            }
        }
        if (!current() || !canSendTo(request.address)) return
        // A noDefault result needs an explicitly bound manager. Other confirmed
        // subscription failures try Android's verified default manager first.
        val fallback = prepare(engine.context, request.body, null, preferSystem = !noDefault)
        val plan = if (noDefault && fallback.manager == null && usableSmsId(originalSim)) {
            // "Ask every time" can leave two valid SIMs and no system default.
            // Rebind the original choice only if the active inventory confirms it.
            prepare(engine.context, request.body, originalSim)
        } else fallback
        val sim = plan.sim ?: return
        if (plan.manager == null || plan.parts.isEmpty()) return
        val next = FALLBACK_PREFIX + UUID.randomUUID()
        if (!current() || !store.chat.claimFallback(source, id, attempt, request, next, sim, plan.parts.size)) return
        val error = if (!current()) "SMS retry cancelled because the original request ended"
            else dispatch(engine.context, plan, request.address, source, id, next, locationToken)
        if (error != null) {
            if (source == SmsSendSource.CHAT) store.chat.fail(id, error) else store.failSmsReply(id, error)
        }
    }

    private fun submit(
        context: Context, manager: SmsManager, number: String, parts: ArrayList<String>, source: SmsSendSource, id: Long,
        attempt: String? = null, locationToken: String? = null, expectedSim: Int? = null,
        failure: ((RuntimeException) -> Unit)? = null
    ): Boolean {
        val sim = platformOr("Cannot confirm SMS SIM", null) { manager.subscriptionId }?.takeIf(::usableSmsId)
        if (sim == null || (pinnedSmsAttempt(attempt) && sim != expectedSim)) {
            failure?.invoke(IllegalStateException("Select an active SMS SIM"))
            return false
        }
        val country = platformOr("Cannot determine SMS country", null) {
            context.getSystemService(android.telephony.TelephonyManager::class.java)
                ?.createForSubscriptionId(sim)?.simCountryIso
        }
        val destination = smsDestination(number, country) ?: run {
            failure?.invoke(IllegalArgumentException("Invalid SMS destination"))
            return false
        }
        val sent = ArrayList<PendingIntent>(parts.size)
        val delivery = ArrayList<PendingIntent>(parts.size)
        // Each URI identifies the attempt and segment. Mutable explicit callbacks
        // are required for modem details and delivery PDUs on Android 12+.
        val mutableFlag = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val started = android.os.SystemClock.elapsedRealtime()
        val requested = try {
            parts.indices.forEach { index ->
                val result = Uri.Builder().scheme("peacemode").authority(source.authority)
                    .appendPath(id.toString()).appendPath(index.toString()).apply {
                        if (attempt != null) appendPath(attempt)
                    }.build()
                // Explicit private receiver and immutable routing data. Telephony fills
                // errorCode/noDefault into the mutable one-shot callback.
                val sentIntent = Intent(context, CallerSmsResult::class.java).setData(result)
                    .setAction("app.peacemode.SMS_SENT").putExtra("sim", sim)
                    .putExtra("started", started).putExtra("locationToken", locationToken)
                val deliveryIntent = Intent(context, CallerSmsDeliveryReceiver::class.java).setData(result)
                if (source == SmsSendSource.CHAT) {
                    sentIntent.putExtra(CHAT_MESSAGE_ID, id)
                    deliveryIntent.putExtra(CHAT_MESSAGE_ID, id)
                }
                sent.add(PendingIntent.getBroadcast(context, 0,
                    sentIntent, PendingIntent.FLAG_ONE_SHOT or mutableFlag))
                delivery.add(PendingIntent.getBroadcast(context, 0,
                    deliveryIntent, mutableFlag))
            }
            if (parts.size == 1) {
                manager.sendTextMessage(destination, null, parts.single(), sent.single(), delivery.single())
            } else {
                manager.sendMultipartTextMessage(destination, null, parts, sent, delivery)
            }
            true
        } catch (error: RuntimeException) {
            if (failure == null) android.util.Log.w(PeacePlatform.TAG, "Cannot send the SMS", error) else failure(error)
            false
        }
        if (!requested) (sent + delivery).forEach(PendingIntent::cancel)
        return requested
    }

}

class CallerSmsResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data?.takeIf { it.scheme == "peacemode" } ?: return
        val id = data.pathSegments.firstOrNull()?.toLongOrNull() ?: return
        val code = resultCode
        val pending = goAsync()
        ScheduledSms.worker.execute {
            try {
                record(context, intent, data, id, code)
            } finally {
                pending.finish()
            }
        }
    }

    private fun record(context: Context, intent: Intent, data: Uri, id: Long, code: Int) {
        platformOr("Cannot record the caller SMS result", Unit) {
            val store = PeaceEngine.get(context).store
            val sent = code == Activity.RESULT_OK
            if (data.authority == CallerSms.MANUAL_RESULT) {
                store.finishManualSmsPart(id, sent)
            } else {
                val source = SmsSendSource.entries.firstOrNull { it.authority == data.authority }
                    ?: return@platformOr
                if (source == SmsSendSource.CHAT && intent.getLongExtra(CallerSms.CHAT_MESSAGE_ID, id) != id) return@platformOr
                val part = data.pathSegments.getOrNull(1)?.toIntOrNull() ?: return@platformOr
                val attempt = data.pathSegments.getOrNull(2)
                val sim = intent.getIntExtra("sim", -1)
                val noDefault = intent.getBooleanExtra("noDefault", false)
                if (source == SmsSendSource.REPLY) {
                    android.util.Log.d(PeacePlatform.TAG, "Caller SMS result=$code subId=$sim part=$part noDefault=$noDefault")
                }
                val started = intent.getLongExtra("started", -1L)
                val active = if (code == 1 && !noDefault) activeSmsAccounts(context) else null
                val routeFailure = !sent && mayRetrySmsRoute(attempt, started, android.os.SystemClock.elapsedRealtime()) &&
                    smsRoutingFailure(code, noDefault, sim, active)
                val failure = if (sent) null else {
                    val message = smsSendFailure(code, intent.getIntExtra("errorCode", -1), noDefault)
                    val label = active?.firstOrNull { it.id == sim }?.shortLabel
                    listOfNotNull(message, label, if (usableSmsId(sim)) "subscription $sim" else null,
                        if (attempt?.startsWith(FALLBACK_PREFIX) == true) "Default SIM retry failed" else null)
                        .joinToString(" · ")
                }
                val accepted = store.chat.finishPart(source, id, part, attempt, sent,
                    System.currentTimeMillis(), failure, routeFailure)
                if (accepted && routeFailure) platformOr("SMS fallback unavailable", Unit) {
                    CallerSms.retryFailedRoute(PeaceEngine.get(context), source, id, attempt, started,
                        intent.getStringExtra("locationToken"), noDefault, sim)
                }
                if (accepted && sent) platformOr("Cannot write the Android sent folder", Unit) {
                    if (context.isSmsOwner()) {
                        store.chat.sentMessage(source, id)?.let { message ->
                            val values = android.content.ContentValues().apply {
                                put("address", message.address)
                                put("body", message.mirroredSmsBody ?: return@let)
                                put("date", message.time)
                                intent.getIntExtra("sim", message.subscription ?: -1).takeIf(::usableSmsId)
                                ?.let { put("sub_id", it) }
                                put("read", 1)
                                put("seen", 1)
                            }
                            context.contentResolver.insert(android.provider.Telephony.Sms.Sent.CONTENT_URI, values)
                        }
                    }
                }
            }
            CallerSms.changed()
        }
    }
}

// Numeric mapping keeps newer Android/RIL result names available on API 29.
internal fun smsSendFailure(result: Int, carrier: Int, noDefault: Boolean = false): String {
    val code = when (result) {
        1 -> "RESULT_ERROR_GENERIC_FAILURE"
        2 -> "RESULT_ERROR_RADIO_OFF"
        3 -> "RESULT_ERROR_NULL_PDU"
        4 -> "RESULT_ERROR_NO_SERVICE"
        5 -> "RESULT_ERROR_LIMIT_EXCEEDED"
        6 -> "RESULT_ERROR_FDN_CHECK_FAILURE"
        7 -> "RESULT_ERROR_SHORT_CODE_NOT_ALLOWED"
        8 -> "RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED"
        9 -> "RESULT_RADIO_NOT_AVAILABLE"
        10 -> "RESULT_NETWORK_REJECT"
        11 -> "RESULT_INVALID_ARGUMENTS"
        12 -> "RESULT_INVALID_STATE"
        13 -> "RESULT_NO_MEMORY"
        14 -> "RESULT_INVALID_SMS_FORMAT"
        15 -> "RESULT_SYSTEM_ERROR"
        16 -> "RESULT_MODEM_ERROR"
        17 -> "RESULT_NETWORK_ERROR"
        18 -> "RESULT_ENCODING_ERROR"
        19 -> "RESULT_INVALID_SMSC_ADDRESS"
        20 -> "RESULT_OPERATION_NOT_ALLOWED"
        21 -> "RESULT_INTERNAL_ERROR"
        22 -> "RESULT_NO_RESOURCES"
        23 -> "RESULT_CANCELLED"
        24 -> "RESULT_REQUEST_NOT_SUPPORTED"
        25 -> "RESULT_NO_BLUETOOTH_SERVICE"
        26 -> "RESULT_INVALID_BLUETOOTH_ADDRESS"
        27 -> "RESULT_BLUETOOTH_DISCONNECTED"
        28 -> "RESULT_UNEXPECTED_EVENT_STOP_SENDING"
        29 -> "RESULT_SMS_BLOCKED_DURING_EMERGENCY"
        30 -> "RESULT_SMS_SEND_RETRY_FAILED"
        31 -> "RESULT_REMOTE_EXCEPTION"
        32 -> "RESULT_NO_DEFAULT_SMS_APP"
        33 -> "RESULT_USER_NOT_ALLOWED"
        100 -> "RESULT_RIL_RADIO_NOT_AVAILABLE"
        101 -> "RESULT_RIL_SMS_SEND_FAIL_RETRY"
        102 -> "RESULT_RIL_NETWORK_REJECT"
        103 -> "RESULT_RIL_INVALID_STATE"
        104 -> "RESULT_RIL_INVALID_ARGUMENTS"
        105 -> "RESULT_RIL_NO_MEMORY"
        106 -> "RESULT_RIL_REQUEST_RATE_LIMITED"
        107 -> "RESULT_RIL_INVALID_SMS_FORMAT"
        108 -> "RESULT_RIL_SYSTEM_ERR"
        109 -> "RESULT_RIL_ENCODING_ERR"
        110 -> "RESULT_RIL_INVALID_SMSC_ADDRESS"
        111 -> "RESULT_RIL_MODEM_ERR"
        112 -> "RESULT_RIL_NETWORK_ERR"
        113 -> "RESULT_RIL_INTERNAL_ERR"
        114 -> "RESULT_RIL_REQUEST_NOT_SUPPORTED"
        115 -> "RESULT_RIL_INVALID_MODEM_STATE"
        116 -> "RESULT_RIL_NETWORK_NOT_READY"
        117 -> "RESULT_RIL_OPERATION_NOT_ALLOWED"
        118 -> "RESULT_RIL_NO_RESOURCES"
        119 -> "RESULT_RIL_CANCELLED"
        120 -> "RESULT_RIL_SIM_ABSENT"
        121 -> "RESULT_RIL_SIMULTANEOUS_SMS_AND_CALL_NOT_ALLOWED"
        122 -> "RESULT_RIL_ACCESS_BARRED"
        123 -> "RESULT_RIL_BLOCKED_DUE_TO_CALL"
        124 -> "RESULT_RIL_GENERIC_ERROR"
        125 -> "RESULT_RIL_INVALID_RESPONSE"
        126 -> "RESULT_RIL_SIM_PIN2"
        127 -> "RESULT_RIL_SIM_PUK2"
        128 -> "RESULT_RIL_SUBSCRIPTION_NOT_AVAILABLE"
        129 -> "RESULT_RIL_SIM_ERROR"
        130 -> "RESULT_RIL_INVALID_SIM_STATE"
        131 -> "RESULT_RIL_NO_SMS_TO_ACK"
        132 -> "RESULT_RIL_SIM_BUSY"
        133 -> "RESULT_RIL_SIM_FULL"
        134 -> "RESULT_RIL_NO_SUBSCRIPTION"
        135 -> "RESULT_RIL_NO_NETWORK_FOUND"
        136 -> "RESULT_RIL_DEVICE_IN_USE"
        137 -> "RESULT_RIL_ABORTED"
        138 -> "RESULT_SMS_SEND_FAILED_AFTER_MAX_RETRY"
        else -> "Unknown SMS result"
    }
    val hint = when {
        noDefault -> "Choose a default SMS SIM"
        result == 2 -> "Cellular radio is off"
        result == 4 -> "No cellular service"
        result == 5 -> "SMS rate limit reached"
        result == 6 -> "Blocked by SIM fixed dialing"
        else -> null
    }
    return listOfNotNull(hint, "$code ($result)", if (carrier >= 0) "modem code $carrier" else null)
        .joinToString(" · ")
}

class CallerSmsDeliveryReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (resultCode != Activity.RESULT_OK) return
        val data = intent.data ?: return
        val source = SmsSendSource.entries.firstOrNull { it.authority == data.authority } ?: return
        val id = data.pathSegments.getOrNull(0)?.toLongOrNull() ?: return
        if (source == SmsSendSource.CHAT && intent.getLongExtra(CallerSms.CHAT_MESSAGE_ID, id) != id) return
        val part = data.pathSegments.getOrNull(1)?.toIntOrNull() ?: return
        platformOr("Cannot record SMS delivery", Unit) {
            val pdu = intent.getByteArrayExtra("pdu")
            val format = intent.getStringExtra("format")
            val delivered = if (pdu == null) true else {
                val report = if (format == "3gpp" || format == "3gpp2") PlatformSmsMessage.createFromPdu(pdu, format)
                    else PlatformSmsMessage.createFromPdu(pdu)
                if (report?.isStatusReportMessage != true) return@platformOr
                confirmedDelivery(report.status, format == "3gpp2" || report.status > 0xff) ?: return@platformOr
            }
            PeaceEngine.get(context).store.chat.recordDelivery(
                source, id, part, data.pathSegments.getOrNull(2), delivered, System.currentTimeMillis())
            PendingIntent.getBroadcast(context, 0, Intent(context, CallerSmsDeliveryReceiver::class.java).setData(data),
                PendingIntent.FLAG_NO_CREATE or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)?.cancel()
            CallerSms.changed()
        }
    }
}

internal fun confirmedDelivery(status: Int, cdma: Boolean): Boolean? = when {
    cdma && status == 2 shl 16 -> true
    cdma && (status ushr 24 and 3) == 3 -> false
    cdma -> null
    status == 0 -> true
    status >= 0x40 -> false
    else -> null
}
