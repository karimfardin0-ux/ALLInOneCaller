package app.peacemode

import android.content.Context
import android.telephony.TelephonyManager
import java.util.concurrent.Executors

internal class IncomingRules(private val context: Context) {
    private val engine by lazy { PeaceEngine.get(context) }
    private val phone = PhoneIdentity(context)

    fun evaluate(number: String, inCall: Boolean = false, prior: IncomingRule? = null,
                 waiting: Boolean = false): IncomingRule? {
        val protection = engine.callMode()
        // Waiting is a new incoming line, not a busy signal or a reason to decline.
        if (allowWaitingWithoutMode(waiting, protection != null)) return null
        @Suppress("DEPRECATION")
        val emergency = try {
            context.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number)
                ?: android.telephony.PhoneNumberUtils.isEmergencyNumber(number)
        } catch (_: RuntimeException) {
            platformOr("Cannot verify emergency number", true) {
                android.telephony.PhoneNumberUtils.isEmergencyNumber(number)
            }
        }
        if (emergency) return null
        val key = phone.key(number)
        if (key.isBlank()) return null
        val session = protection?.first
        val mode = protection?.second
        val now = engine.now()
        val contactRule = engine.store.contactRule()?.takeIf { it.enabled }
        val contactDecision = contactRule?.decision(key, phone::key)
        val options = engine.store.options
        if (options.smsEmergency && canReceiveEmergencySms(context) && engine.store.hasSmsEmergency(key, now.wall)) {
            return IncomingRule(session?.id ?: "sms-emergency", session?.modeName ?: "SMS emergency",
                number, key, contactRule?.name?.takeIf { contactDecision != null }, now.wall,
                CallDecision(CallAction.ALLOWED, CallReason.SMS_EMERGENCY, false), session?.modeName, null)
        }
        fun attempts(scope: String): List<Attempt> {
            // The current call may already be in history when Telecom hands it
            // to the dialer or when a delayed reject timer expires.
            val cutoff = prior?.takeIf { it.scopeId == scope && it.key == key }?.time
            return engine.store.attempts(scope, key, now.wall - options.repeatMinutes * MINUTE)
                .filter { cutoff == null || it.at < cutoff }
        }

        if (contactDecision != null) {
            val repeat = if (contactDecision.action != CallAction.ALLOWED)
                repeatBreakthrough(options, attempts(SINGLE_CONTACT_SCOPE), now.wall) else null
            return IncomingRule(SINGLE_CONTACT_SCOPE, "Single contact", number, key, contactRule.name,
                now.wall, repeat ?: contactDecision, session?.modeName, contactRule)
        }
        if (mode == null && (!inCall || !options.unknownProtection)) return null
        val priority = engine.store.contacts().filter { contact -> contact.numbers.any { phone.matches(number, it) } }
            .maxByOrNull { contact ->
                when {
                    contact.emergency -> 3
                    contact.always -> 2
                    mode?.id in contact.modes -> 1
                    else -> 0
                }
            }
        if (mode == null || session == null) {
            if (priority != null && (priority.emergency || priority.always)) return null
            val decision = unknownNumberDecision(options, phone.isSaved(key)) ?: return null
            val recent = attempts(UNKNOWN_SCOPE)
            return IncomingRule(UNKNOWN_SCOPE, "Unknown number protection", number, key, null, now.wall,
                repeatBreakthrough(options, recent, now.wall) ?: decision.copy(repeated = recent.isNotEmpty()), null, null)
        }
        val attempts = attempts(session.id)
        val starred = mode.allowStarred && mode.calls != CallPolicy.RING && phone.isStarred(key)
        val decision = decideCall(mode, priority, options, attempts, now.wall, starred)
        return IncomingRule(session.id, session.modeName, number, key, priority?.name, now.wall,
            decision, session.modeName, null)
    }

    fun recheckDelayed(rule: IncomingRule, waiting: Boolean = false): Boolean {
        val updated = evaluate(rule.number, inCall = true, prior = rule, waiting = waiting) ?: return false
        return delayStillRequiresDecline(rule, updated)
    }

    fun stillApplies(rule: IncomingRule): Boolean = platformOr("Cannot check delayed call policy", false) {
        when {
            rule.contact != null -> engine.store.contactRule() == rule.contact
            rule.scopeId == UNKNOWN_SCOPE -> engine.store.options.unknownProtection
            else -> engine.active()?.let { it.id == rule.scopeId && it.isProtecting && it.remaining(engine.now()) > 0L } == true
        }
    }

    fun record(rule: IncomingRule, handledAt: Long = rule.time): Long {
        val name = rule.name ?: phone.name(rule.number)
        val id = engine.store.recordCall(rule.scopeId, rule.scopeName, rule.number, rule.key,
            name, rule.time, rule.decision, rule.activeMode, handledAt)
        if (rule.decision.action != CallAction.ALLOWED) reply(rule, rule.decision, id, name)
        return id
    }

    fun declined(rule: IncomingRule, id: Long?, handledAt: Long) {
        val decision = rule.decision.copy(action = CallAction.DECLINED)
        if (id == null) {
            record(rule.copy(decision = decision), handledAt)
        } else if (engine.store.promoteDecline(id, handledAt)) {
            reply(rule, decision, id, phone.name(rule.number))
        }
    }

    private fun reply(rule: IncomingRule, decision: CallDecision, id: Long, name: String?) {
        try {
            when {
                rule.scopeId == UNKNOWN_SCOPE -> CallerSms.replyForUnknown(engine, decision, rule.key, id, rule.account)
                rule.contact != null -> CallerSms.replyForContact(engine, rule.contact, decision, rule.key, id, name, rule.account)
                else -> CallerSms.replyForMode(engine, rule.scopeId, decision, rule.key, id, name, rule.account)
            }
        } catch (error: Exception) {
            android.util.Log.w(PeacePlatform.TAG, "Caller reply failed after call handling", error)
        }
    }

    companion object {
        const val UNKNOWN_SCOPE = "global-unknown-number"
        val handoff = ScreeningHandoff()
        val evaluator = Executors.newSingleThreadExecutor()
        val worker = Executors.newSingleThreadExecutor()
    }
}

internal data class IncomingRule(
    val scopeId: String, val scopeName: String, val number: String, val key: String, val name: String?,
    val time: Long, val decision: CallDecision, val activeMode: String?, val contact: ContactRule?,
    val account: android.telecom.PhoneAccountHandle? = null
)

internal class ScreenedCall(val rule: IncomingRule) {
    // Only accessed on IncomingRules.worker, including promotion after a delayed decline.
    var historyId: Long? = null
}

// Confined to IncomingRules.evaluator. A phone number alone would swallow a real redial.
internal class ScreeningHandoff {
    private data class Key(val creation: Long, val number: String)
    private val calls = linkedMapOf<Key, Pair<Long, ScreenedCall>>()

    fun remember(creation: Long, call: ScreenedCall, now: Long) {
        if (creation <= 0) return
        calls.entries.removeAll { now - it.value.first > 15_000L }
        if (calls.size >= 16) calls.remove(calls.keys.first())
        calls[Key(creation, call.rule.key)] = now to call
    }

    fun take(creation: Long, key: String, now: Long): ScreenedCall? {
        val (whenSeen, call) = calls.remove(Key(creation, key)) ?: return null
        return call.takeIf { now - whenSeen in 0L..15_000L }
    }
}

internal fun allowWaitingWithoutMode(waiting: Boolean, protecting: Boolean) = waiting && !protecting

internal fun delayStillRequiresDecline(before: IncomingRule, current: IncomingRule): Boolean =
    before.scopeId == current.scopeId && before.key == current.key &&
        before.decision.declineAfterSeconds != null && current.decision.action != CallAction.ALLOWED &&
        (current.decision.action == CallAction.DECLINED ||
            current.decision.declineAfterSeconds == before.decision.declineAfterSeconds)
