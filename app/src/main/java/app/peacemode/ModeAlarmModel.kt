package app.peacemode

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal const val SNOOZE_TIME = 5 * MINUTE
internal const val ALARM_GRACE = 10 * MINUTE
internal const val ALARM_RING_LIMIT = 10 * MINUTE

internal data class ModeAlarmOptions(
    val enabled: Boolean, val tone: String? = null, val toneName: String? = null,
    val gradual: Boolean = true, val vibrate: Boolean = true
)

internal data class ModeAlarm(
    val id: String, val name: String, val startedAt: Long, val endedAt: Long,
    val triggerAt: Long, val options: ModeAlarmOptions, val ringingSince: Long? = null
)

internal fun nextModeEnd(time: LocalTime, now: Long, zone: ZoneId): Long {
    val instant = Instant.ofEpochMilli(now)
    val today = instant.atZone(zone).toLocalDate()
    fun occurrences(date: LocalDate): List<Instant> {
        val local = date.atTime(time)
        val offsets = zone.rules.getValidOffsets(local)
        return if (offsets.isEmpty()) listOf(local.atZone(zone).toInstant())
        else offsets.map { local.toInstant(it) }.sorted()
    }
    return (occurrences(today) + occurrences(today.plusDays(1))).first { it > instant }.toEpochMilli()
}

internal fun modeAlarmAtEnd(session: Session?, options: ModeAlarmOptions?, now: Moment): ModeAlarm? {
    if (session == null || options?.enabled != true || session.kind == SessionKind.BREAK ||
        (session.kind == SessionKind.SCHEDULE && !session.isScheduled) || session.remaining(now) > 0) return null
    val end = session.expectedEnd(now)
    if (now.wall - end > ALARM_GRACE) return null
    val start = session.pastSpans.firstOrNull()?.started ?: session.startedAt
    return ModeAlarm(session.id, session.modeName, minOf(start, end), end, end, options)
}
