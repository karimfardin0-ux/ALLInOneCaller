package app.peacemode

import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal data class StatisticsRange(val first: LocalDate, val last: LocalDate, val zone: ZoneId) {
    val from get() = dayStart(first, zone)
    val until get() = dayStart(last.plusDays(1), zone)

    fun duration(record: SessionRecord) = record.within(from, until)
    fun includesEnd(record: SessionRecord) = record.ended >= from && record.ended < until

    fun buckets(): List<StatisticsRange> {
        val count = ChronoUnit.DAYS.between(first, last) + 1L
        val step = ((count + 29L) / 30L).coerceAtLeast(1L)
        return (0L until count step step).map { offset ->
            StatisticsRange(first.plusDays(offset), minOf(last, first.plusDays(offset + step - 1)), zone)
        }
    }

    fun summarize(history: List<SessionRecord>, now: Long, active: SessionRecord? = null): ProtectionStatistics {
        val firstInstant = from
        val cutoff = minOf(until, now)
        val spans = (history + listOfNotNull(active)).flatMap { record ->
            val recorded = record.spans ?: listOf(ProtectionSpan(record.started, record.ended, record.duration))
            recorded.mapNotNull { span ->
                val length = minOf(span.duration, span.ended - span.started)
                if (length <= 0) return@mapNotNull null
                val end = minOf(cutoff, span.ended)
                val start = maxOf(firstInstant, span.ended - length)
                if (start >= end) null else MeasuredInterval(record.modeId, start, end)
            }
        }.sortedBy { it.start }
        var coveredUntil = firstInstant
        val distinct = buildList {
            spans.forEach { span ->
                val start = maxOf(span.start, coveredUntil)
                if (span.end > start) {
                    add(span.copy(start = start))
                    coveredUntil = span.end
                }
            }
        }
        val byMode = distinct.groupBy { it.mode }.mapValues { (_, intervals) -> intervals.sumOf { it.end - it.start } }
        val chart = buckets().map { bucket ->
            val start = bucket.from
            val end = bucket.until
            ProtectedBucket(bucket.first, distinct.sumOf {
                (minOf(end, it.end) - maxOf(start, it.start)).coerceAtLeast(0L)
            })
        }
        return ProtectionStatistics(byMode.values.sum(), byMode, chart,
            history.count { it.modeId == Mode.STUDY && it.completed && includesEnd(it) && it.ended <= now },
            history.count { it.modeId == Mode.BUSY && includesEnd(it) && it.ended <= now })
    }
}

private data class MeasuredInterval(val mode: String, val start: Long, val end: Long)
internal data class ProtectedBucket(val first: LocalDate, val duration: Long)
internal data class ProtectionStatistics(
    val total: Long, val byMode: Map<String, Long>, val chart: List<ProtectedBucket>,
    val completedStudy: Int, val endedBusy: Int
)
internal data class StatisticsInput(
    val history: List<SessionRecord>, val active: SessionRecord?, val now: Long, val calls: CallCounts
)
internal data class CallCounts(val silenced: Int, val declined: Int)
