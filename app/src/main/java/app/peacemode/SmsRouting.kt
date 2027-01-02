package app.peacemode

internal data class SmsRoute<T>(val id: Int, val manager: T)

// A user-selected reply line takes precedence over the incoming call's SIM.
// Unknown/stale IDs still pass through smsRouteIds and manager verification.
internal fun callerReplyPreference(saved: Int?, incoming: Int?): Int? =
    saved?.takeIf(::usableSmsId) ?: incoming?.takeIf(::usableSmsId)

// A slot label never enters this function. Every candidate is a subscription ID.
// Each factory is checked independently because a vendor may throw, return null,
// or hand back a manager bound to a different SIM.
internal fun <T : Any> bindSmsRoute(
    active: List<SmsAccount>?, chosen: Int?, default: Int?, system: T?,
    scoped: (Int) -> T?, legacy: (Int) -> T?, readId: (T) -> Int?,
    preferSystem: Boolean = false, pinChosen: Boolean = false
): SmsRoute<T>? {
    fun verified(expected: Int?, obtain: () -> T?): SmsRoute<T>? {
        return try {
            val manager = obtain() ?: return null
            val id = readId(manager)?.takeIf(::usableSmsId) ?: return null
            if (expected != null && id != expected) return null
            if (active != null && active.none { it.id == id }) return null
            SmsRoute(id, manager)
        } catch (_: RuntimeException) {
            null
        }
    }
    if (pinChosen) {
        // The system-default manager can change underneath a scheduled send.
        // Use a subscription-bound manager even when Android hides the SIM list.
        val id = chosen?.takeIf(::usableSmsId) ?: return null
        if (active != null && active.none { it.id == id }) return null
        return verified(id) { scoped(id) } ?: verified(id) { legacy(id) }
    }
    val choices = smsRouteIds(active, chosen, default)
    for (id in choices) {
        if (preferSystem && id == default) verified(id) { system }?.let { return it }
        verified(id) { scoped(id) }?.let { return it }
        verified(id) { legacy(id) }?.let { return it }
    }
    return verified(null) { system }?.takeIf { choices.isEmpty() || it.id in choices }
}

// An explicit choice belongs to this conversation. Never replace it with a different default.
internal fun chatSimId(active: List<SmsAccount>, chosen: Int?, resolved: Int?): Int? =
    if (chosen == null) resolved?.takeIf(::usableSmsId)
    else chosen.takeIf { id -> usableSmsId(id) && (active.isEmpty() || active.any { it.id == id }) && resolved == id }

internal const val CHAT_SIM_PREFIX = "chat-sim-"

internal const val FALLBACK_PREFIX = "sim-retry-"
internal const val SCHEDULED_PREFIX = "scheduled-"
internal const val QUICK_REPLY_PREFIX = "quick-reply-"

internal fun pinnedSmsAttempt(attempt: String?) =
    attempt?.startsWith(SCHEDULED_PREFIX) == true || attempt?.startsWith(QUICK_REPLY_PREFIX) == true ||
        attempt?.startsWith(CHAT_SIM_PREFIX) == true

internal fun scheduledSimMatches(requested: Int?, resolved: Int?) =
    requested != null && usableSmsId(requested) && requested == resolved

// 120, 128, 130 and 134 are SIM_ABSENT, SUBSCRIPTION_NOT_AVAILABLE,
// INVALID_SIM_STATE and NO_SUBSCRIPTION. A bare generic error on an active
// subscription can be a carrier failure. Do not replay it on another SIM.
internal fun smsRoutingFailure(result: Int, noDefault: Boolean, sim: Int, active: List<SmsAccount>?): Boolean =
    when (result) {
        1 -> noDefault || (usableSmsId(sim) && active != null && active.none { it.id == sim })
        120, 128, 130, 134 -> true
        else -> false
    }

internal fun mayRetrySmsRoute(attempt: String?, started: Long, now: Long): Boolean =
    attempt?.startsWith(FALLBACK_PREFIX) != true && !pinnedSmsAttempt(attempt) &&
        started >= 0L && now - started in 0L..60_000L
