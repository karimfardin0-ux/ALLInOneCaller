package app.peacemode

import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

internal const val MINUTE = 60_000L
internal const val MAX_DURATION = 24 * 60
internal const val DEFAULT_DECLINE_SECONDS = 12
internal const val MAX_DECLINE_SECONDS = 120

internal enum class ModeIcon(val label: String) {
    MOON("Moon"), BOOK("Book"), BRIEFCASE("Briefcase"), LEAF("Leaf"), BOLT("Bolt"),
    STAR("Star"), FITNESS("Fitness"), TRAVEL("Travel")
}

internal enum class CallPolicy(val label: String) {
    RING("Ring normally"), SILENCE("Silence eligible calls"), REJECT("Decline immediately"),
    DELAYED_REJECT("Silence, then decline");

    val declines get() = this == REJECT || this == DELAYED_REJECT
    fun display(seconds: Int) = if (this == DELAYED_REJECT) "Silence for ${seconds}s, then decline" else label
}

private val CallPolicy.action: CallAction
    get() = when (this) {
        CallPolicy.RING -> CallAction.ALLOWED
        CallPolicy.SILENCE, CallPolicy.DELAYED_REJECT -> CallAction.SILENCED
        CallPolicy.REJECT -> CallAction.DECLINED
    }

internal data class Mode(
    val id: String,
    val name: String,
    val icon: ModeIcon,
    val minutes: Int,
    val calls: CallPolicy = CallPolicy.SILENCE,
    val quiet: Boolean = true,
    val allowTrusted: Boolean = true,
    val greeting: String = "I’m unavailable for {remaining}. Please leave a message if it’s important.",
    val breakMinutes: Int = 0,
    val schedule: ModeSchedule? = null,
    val declineSeconds: Int = DEFAULT_DECLINE_SECONDS,
    val smsTemplate: String? = null,
    val wakeTime: java.time.LocalTime? = null,
    val alarm: ModeAlarmOptions = ModeAlarmOptions(enabled = id == SLEEP),
    val allowStarred: Boolean = false,
    val repeatOverride: Boolean? = null
) {
    val custom get() = id !in builtInIds

    companion object {
        const val SLEEP = "sleep"
        const val STUDY = "study"
        const val WORK = "work"
        const val PERSONAL = "personal"
        const val BUSY = "busy"
        val builtIns = listOf(
            Mode(SLEEP, "Sleep", ModeIcon.MOON, 480,
                greeting = "Sir is sleeping right now and will not be available for {remaining}. If it’s important, please leave your voicemail."),
            Mode(STUDY, "Study", ModeIcon.BOOK, 25,
                greeting = "I’m studying and will be available at {return}. Please leave a message if it’s important."),
            Mode(WORK, "Work / Meeting", ModeIcon.BRIEFCASE, 60),
            Mode(PERSONAL, "Personal Time", ModeIcon.LEAF, 60),
            Mode(BUSY, "Busy", ModeIcon.BOLT, 30,
                greeting = "Sir is busy right now and will not be available for {remaining}. Please try again later or leave a message if it’s important.")
        )
        val builtInIds = builtIns.map { it.id }.toSet()
        fun custom() = Mode(UUID.randomUUID().toString(), "Custom Mode", ModeIcon.STAR, 30)
    }
}

// Older installs only saved edited presets. Missing entries alone aren't deletions.
internal fun availableModes(saved: List<Mode>, removed: Set<String>): List<Mode> {
    val byId = saved.associateBy { it.id }
    return Mode.builtIns.filterNot { it.id in removed }.map { byId[it.id] ?: it } + saved.filter { it.custom }
}

internal fun List<Mode>.quickMode(preferred: String): Mode? =
    firstOrNull { it.id == preferred } ?: firstOrNull { it.id == Mode.STUDY } ?: firstOrNull()

internal data class PriorityContact(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val label: String,
    val numbers: List<String>,
    val always: Boolean,
    val emergency: Boolean,
    val modes: Set<String>
)

internal data class Options(
    val repeatEnabled: Boolean = false,
    val repeatTrigger: Int = 2,
    val repeatMinutes: Int = 5,
    val lockScreen: Boolean = false,
    val quickMode: String = Mode.STUDY,
    val smsReplies: Boolean = false,
    val smsEmergency: Boolean = false,
    val smsKeywords: List<String> = DEFAULT_EMERGENCY_KEYWORDS,
    val smsCooldown: ReplyCooldown = ReplyCooldown.THIRTY,
    val smsLookbackMinutes: Int = DEFAULT_SMS_LOOKBACK_MINUTES,
    val smsBreakthroughMinutes: Int = DEFAULT_SMS_BREAKTHROUGH_MINUTES,
    val smsDefaultTemplate: String? = null,
    val unknownProtection: Boolean = false,
    val unknownDeclineSeconds: Int = DEFAULT_DECLINE_SECONDS,
    val unknownSmsEnabled: Boolean = false,
    val unknownSmsTemplate: String? = null
) {
    val canReplyToUnknown get() = unknownProtection && unknownSmsEnabled
}

internal data class ContactRule(
    val name: String,
    val numbers: List<String>,
    val calls: CallPolicy = CallPolicy.RING,
    val enabled: Boolean = false,
    val sendSms: Boolean = true,
    val replyText: String = SMS_MESSAGE,
    val declineSeconds: Int = DEFAULT_DECLINE_SECONDS
) {
    fun decision(callerKey: String, normalize: (String) -> String): CallDecision? {
        if (!enabled || callerKey.isBlank() || numbers.none { normalize(it) == callerKey }) return null
        return CallDecision(calls.action, CallReason.SINGLE_CONTACT, repeated = false,
            declineAfterSeconds = calls.delay(declineSeconds))
    }

    fun smsMessage(decision: CallDecision): String? =
        replyText.trim().takeIf { it.isNotEmpty() && enabled && sendSms && calls.declines &&
            decision.reason == CallReason.SINGLE_CONTACT && decision.action == CallAction.DECLINED }

    companion object {
        const val SMS_MESSAGE = "I can't take your call right now. Please try again later."
        const val SMS_LIMIT = 160
    }
}

internal enum class SessionKind { MANUAL, SCHEDULE, BREAK }

internal data class Moment(val wall: Long, val elapsed: Long, val boot: Int)

internal data class Session(
    val id: String = UUID.randomUUID().toString(),
    val modeId: String,
    val modeName: String,
    val kind: SessionKind,
    val startedAt: Long,
    val endsAt: Long,
    val startElapsed: Long,
    val endElapsed: Long,
    val boot: Int,
    val pausedRemaining: Long? = null,
    val pastSpans: List<ProtectionSpan> = emptyList(),
    val scheduleKey: String? = null,
    val exactEnd: Boolean = false
) {
    val isPaused: Boolean get() = pausedRemaining != null
    val isScheduled: Boolean get() = kind == SessionKind.SCHEDULE && scheduleKey != null
    val isWallTimed: Boolean get() = isScheduled || exactEnd
    val isProtecting: Boolean get() = !isPaused && (kind == SessionKind.MANUAL || isScheduled)

    fun remaining(time: Moment): Long = if (isWallTimed) endsAt - time.wall else pausedRemaining ?: run {
        if (kind != SessionKind.SCHEDULE && sameBoot(time))
            endElapsed - time.elapsed else endsAt - time.wall
    }

    fun expectedEnd(time: Moment): Long = time.wall + remaining(time)

    fun currentElapsed(time: Moment): Long {
        if (isPaused) return 0L
        val duration = if (!isWallTimed && kind != SessionKind.SCHEDULE && sameBoot(time)) {
            time.elapsed - startElapsed
        } else {
            time.wall - startedAt
        }
        return duration.coerceIn(0L, plannedDuration().coerceAtLeast(0L))
    }

    private fun plannedDuration(): Long = if (isWallTimed || kind == SessionKind.SCHEDULE)
        endsAt - startedAt else endElapsed - startElapsed

    fun totalDuration(): Long = pastSpans.sumOf { it.duration } + (pausedRemaining ?: plannedDuration())

    fun pause(time: Moment): Session {
        val left = remaining(time)
        if (isPaused || left <= 0L) return this
        return copy(pausedRemaining = left, pastSpans = spans(time))
    }

    fun resume(time: Moment): Session {
        val left = pausedRemaining ?: return this
        if (isWallTimed) return copy(startedAt = time.wall, pausedRemaining = null)
        return copy(startedAt = time.wall, endsAt = time.wall + left, startElapsed = time.elapsed,
            endElapsed = time.elapsed + left, boot = time.boot, pausedRemaining = null)
    }

    fun extend(time: Moment, extra: Long): Session {
        val left = (remaining(time) + extra).coerceAtMost(MAX_DURATION * MINUTE)
        return if (isPaused) {
            if (exactEnd) copy(endsAt = time.wall + left, pausedRemaining = left) else copy(pausedRemaining = left)
        }
        else copy(endsAt = time.wall + left, endElapsed = time.elapsed + left)
    }

    fun history(time: Moment, completed: Boolean): SessionRecord {
        val spans = spans(time)
        val end = spans.lastOrNull()?.ended ?: time.wall
        return SessionRecord(modeId, spans.firstOrNull()?.started ?: end, end,
            spans.sumOf { it.duration }, completed, spans)
    }

    private fun spans(time: Moment): List<ProtectionSpan> {
        val elapsed = currentElapsed(time)
        if (elapsed == 0L) return pastSpans
        val end = minOf(time.wall, expectedEnd(time))
        return pastSpans + ProtectionSpan(end - elapsed, end, elapsed)
    }

    private fun sameBoot(time: Moment) = boot >= 0 && boot == time.boot && time.elapsed >= startElapsed

    companion object {
        fun create(mode: Mode, kind: SessionKind, time: Moment, length: Long) =
            Session(modeId = mode.id, modeName = mode.name, kind = kind, startedAt = time.wall,
                endsAt = time.wall + length, startElapsed = time.elapsed, endElapsed = time.elapsed + length,
                boot = time.boot)
    }
}

internal data class SessionTransition(
    val active: Session?, val finished: Session? = null, val completed: Boolean = false
)

internal fun advanceSession(current: Session?, modeExists: Boolean, time: Moment): SessionTransition {
    if (current == null) return SessionTransition(null)
    val remaining = current.remaining(time)
    val expired = remaining <= 0L
    // Old scheduled sessions have no occurrence key. Finish them without restoring their rules.
    if (!modeExists || expired || (current.kind == SessionKind.SCHEDULE && !current.isScheduled)) {
        return SessionTransition(null, current, expired)
    }
    if (current.isPaused || current.isWallTimed) return SessionTransition(current)

    val projectedWallEnd = current.expectedEnd(time)
    if (current.boot != time.boot || kotlin.math.abs(current.endsAt - projectedWallEnd) > 1_000L) {
        val elapsed = current.currentElapsed(time)
        return SessionTransition(current.copy(startedAt = time.wall - elapsed,
            endsAt = projectedWallEnd, boot = time.boot, startElapsed = time.elapsed - elapsed,
            endElapsed = time.elapsed + remaining))
    }
    return SessionTransition(current)
}

internal enum class CallAction(val label: String) {
    ALLOWED("Allowed"), SILENCED("Silenced"), DECLINED("Declined")
}

internal enum class CallReason(val label: String) {
    NORMAL("Mode policy"), TRUSTED("Priority contact"), STARRED("Starred contact"), EMERGENCY("Emergency contact"),
    REPEAT("Urgent repeat"), QUIET("Mode policy"), SINGLE_CONTACT("Single-contact rule"),
    SMS_EMERGENCY("Emergency SMS override"), UNKNOWN_NUMBER("Unknown number protection")
}

internal data class CallDecision(
    val action: CallAction, val reason: CallReason, val repeated: Boolean, val declineAfterSeconds: Int? = null
)
private fun CallPolicy.delay(seconds: Int) =
    seconds.coerceIn(1, MAX_DECLINE_SECONDS).takeIf { this == CallPolicy.DELAYED_REJECT }
internal data class Attempt(val at: Long, val urgentPass: Boolean)

internal fun repeatBreakthrough(options: Options, attempts: List<Attempt>, now: Long): CallDecision? {
    val recent = attempts.filter { it.at in (now - options.repeatMinutes * MINUTE)..now }
    return if (options.repeatEnabled && recent.size + 1 >= options.repeatTrigger && recent.none { it.urgentPass })
        CallDecision(CallAction.ALLOWED, CallReason.REPEAT, recent.isNotEmpty()) else null
}

internal fun unknownNumberDecision(options: Options, savedContact: Boolean?): CallDecision? =
    if (options.unknownProtection && savedContact == false)
        CallDecision(CallAction.SILENCED, CallReason.UNKNOWN_NUMBER, false,
            CallPolicy.DELAYED_REJECT.delay(options.unknownDeclineSeconds))
    else null

internal fun decideCall(
    mode: Mode,
    contact: PriorityContact?,
    options: Options,
    attempts: List<Attempt>,
    now: Long,
    starred: Boolean = false
): CallDecision {
    val window = now - options.repeatMinutes * MINUTE
    val recent = attempts.filter { it.at in window..now }
    val repeated = recent.isNotEmpty()
    if (contact?.emergency == true) return CallDecision(CallAction.ALLOWED, CallReason.EMERGENCY, repeated)
    if (contact != null && (contact.always || mode.allowTrusted && mode.id in contact.modes)) {
        return CallDecision(CallAction.ALLOWED, CallReason.TRUSTED, repeated)
    }
    if (mode.calls == CallPolicy.RING) return CallDecision(CallAction.ALLOWED, CallReason.NORMAL, repeated)
    if (mode.allowStarred && starred) return CallDecision(CallAction.ALLOWED, CallReason.STARRED, repeated)
    val repeatOptions = mode.repeatOverride?.let { options.copy(repeatEnabled = it) } ?: options
    repeatBreakthrough(repeatOptions, recent, now)?.let { return it }
    return CallDecision(mode.calls.action, CallReason.QUIET, repeated, mode.calls.delay(mode.declineSeconds))
}

internal data class SessionRecord(
    val modeId: String, val started: Long, val ended: Long, val duration: Long, val completed: Boolean,
    val spans: List<ProtectionSpan>? = null
)

internal data class ProtectionSpan(
    val started: Long, val ended: Long, val duration: Long
)

internal enum class SmsReplyStatus(val label: String) {
    QUEUED("SMS requested"), SENT("Sent"), DELIVERED("Delivered"), DELIVERY_FAILED("Delivery failed"),
    FAILED("SMS could not be sent"), SCHEDULED("Scheduled"), DRAFT("Draft"), SENDING("Sending"),
    DELETED_FOR_EVERYONE("Deleted")
}

internal data class CallEvent(
    val id: Long,
    val number: String,
    val name: String?,
    val time: Long,
    val mode: String,
    val action: CallAction,
    val reason: CallReason,
    val repeated: Boolean,
    val isRead: Boolean,
    val smsReply: SmsReplyStatus?,
    val smsMessage: String? = null,
    val activeMode: String? = null,
    val smsDeliveredAt: Long? = null,
    val whatsappSentAt: Long? = null
)

internal fun durationText(millis: Long): String {
    val total = ((millis.coerceAtLeast(0L) + MINUTE - 1) / MINUTE).toInt()
    val hours = total / 60
    val minutes = total % 60
    return when {
        hours > 0 && minutes > 0 -> "${hours}h ${minutes}m"
        hours > 0 -> "${hours}h"
        total > 0 -> "${total}m"
        else -> "0m"
    }
}

internal fun countdown(millis: Long): String {
    val seconds = (millis.coerceAtLeast(0L) + 999) / 1000
    return if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        else String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

internal fun spokenDuration(millis: Long): String {
    val minutes = (millis.coerceAtLeast(0) + MINUTE - 1) / MINUTE
    val hours = minutes / 60
    val remainder = minutes % 60
    val parts = listOf(hours to "hour", remainder to "minute").filter { it.first != 0L }
    return parts.joinToString(" and ") { (count, unit) -> "$count $unit${if (count == 1L) "" else "s"}" }
        .ifEmpty { "a moment" }
}

internal fun SessionRecord.within(from: Long, to: Long): Long =
    spans?.sumOf { it.within(from, to) } ?: ProtectionSpan(started, ended, duration).within(from, to)

private fun ProtectionSpan.within(from: Long, to: Long): Long {
    val overlap = (minOf(ended, to) - maxOf(started, from)).coerceAtLeast(0L)
    val wallDuration = (ended - started).coerceAtLeast(1L)
    return (overlap.toDouble() / wallDuration * duration).toLong().coerceIn(0L, duration)
}

internal fun dayStart(date: LocalDate, zone: ZoneId): Long =
    date.atStartOfDay(zone).toInstant().toEpochMilli()

internal fun daysOfWeek(date: LocalDate) =
    date.minus((date.dayOfWeek.value - 1).toLong(), ChronoUnit.DAYS)
