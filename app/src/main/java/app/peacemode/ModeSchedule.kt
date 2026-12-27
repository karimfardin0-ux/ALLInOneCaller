package app.peacemode

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

internal enum class SchedulePriority(val label: String) {
    LOW("Low"), NORMAL("Normal"), HIGH("High")
}

internal data class ModeSchedule(
    val date: LocalDate?,
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime,
    val priority: SchedulePriority = SchedulePriority.NORMAL,
    val enabled: Boolean = true
) {
    init {
        require(end != start)
        require((date != null) == days.isEmpty())
    }

    fun endOn(day: LocalDate, zone: ZoneId): Long = end.atDate(if (end < start) day.plusDays(1) else day).atZone(zone).toInstant().toEpochMilli()

    fun windowLabel(): String {
        val locale = Locale.getDefault()
        val timeFormat = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
        val dayLabel = date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
            ?: days.sorted().joinToString(", ") { it.getDisplayName(TextStyle.SHORT, locale) }
        return "$dayLabel · ${start.format(timeFormat)}–${end.format(timeFormat)}"
    }
}

internal data class ScheduledWindow(val mode: Mode, val day: LocalDate, val startsAt: Long, val endsAt: Long) {
    val key: String get() = "${mode.id}/$day/${mode.schedule?.start}"
}

internal data class ScheduleState(val active: List<ScheduledWindow>, val nextStart: Long?)

internal fun ScheduleState.overlaps(occupied: Session?, time: Moment): List<ScheduledWindow> {
    if (occupied == null) return emptyList()
    val until = if (occupied.isPaused && !occupied.isScheduled) Long.MAX_VALUE else occupied.expectedEnd(time)
    return active.filter { it.key != occupied.scheduleKey && it.startsAt < until }
}

internal fun scheduleState(modes: List<Mode>, now: Long, zone: ZoneId, dismissed: Set<String> = emptySet()): ScheduleState {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val windows = modes.asSequence().flatMap { mode ->
        val schedule = mode.schedule?.takeIf { it.enabled } ?: return@flatMap emptySequence()
        val dates = schedule.date?.let { sequenceOf(it) }
            ?: (-1L..14L).asSequence().map(today::plusDays).filter { it.dayOfWeek in schedule.days }
        dates.map { day ->
            val start = schedule.start.atDate(day).atZone(zone).toInstant().toEpochMilli()
            ScheduledWindow(mode, day, start, schedule.endOn(day, zone))
        }
    }.filter { it.endsAt > maxOf(now, it.startsAt) && it.key !in dismissed }.toList()

    val active = windows.filter { it.startsAt <= now }.sortedWith(
        compareByDescending<ScheduledWindow> { it.mode.schedule?.priority }
            .thenBy { it.startsAt }.thenBy { it.mode.id }
    )
    return ScheduleState(active, windows.filter { it.startsAt > now }.minOfOrNull { it.startsAt })
}
