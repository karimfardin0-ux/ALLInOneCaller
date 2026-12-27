package app.peacemode

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class AddCallAndScheduleTest {
    private val india = ZoneId.of("Asia/Kolkata")
    private fun presets(now: ZonedDateTime) = schedulePresets(now).map {
        it.title to Instant.ofEpochMilli(it.time).atZone(now.zone)
    }

    @Test fun addCallRequiresConfirmedHoldAndAcceptsOnlyItsOwnPicker() {
        val request = AddCallRequest("first", "picker")
        assertTrue(request.accepts("picker"))
        assertFalse(request.ready("picker"))
        request.held = true
        assertTrue(request.ready("picker"))
        assertFalse(request.ready("other"))
        request.submitted = true
        assertFalse(request.ready("picker"))
        assertFalse(request.accepts("picker"))
    }

    @Test fun cancellingBeforeHoldOrOpeningAnotherPickerRejectsStaleActions() {
        val old = AddCallRequest("line", "old")
        old.cancelled = true
        old.held = true
        assertFalse(old.ready("old"))
        val fresh = AddCallRequest("line", "current").apply { held = true }
        assertFalse(fresh.accepts("old"))
        assertTrue(fresh.ready("current"))
    }

    @Test fun formattedContactNumbersStayDialableWithoutChangingRecipients() {
        assertEquals("+12025550113", additionalNumber("\u200e+1 (202) 555\u20110113\u200f"))
        assertNull(additionalNumber("123;456"))
        assertNull(additionalNumber("123,456"))
        assertNull(additionalNumber("*123#"))
    }

    @Test fun presetsUseLocalMinutesAndRollOverAtNewYear() {
        val now = ZonedDateTime.of(2026, 12, 31, 14, 27, 53, 0, india)
        val result = presets(now)
        assertEquals(listOf("Later today", "Tonight", "Tomorrow morning"), result.map { it.first })
        assertEquals(now.plusHours(1).withSecond(0), result[0].second)
        assertEquals(now.withHour(20).withMinute(0).withSecond(0), result[1].second)
        assertEquals(ZonedDateTime.of(2027, 1, 1, 9, 0, 0, 0, india), result[2].second)
    }

    @Test fun noExpiredOrDuplicateOptionsAtAnyMinuteOfTheDay() {
        val midnight = ZonedDateTime.of(2026, 12, 31, 0, 0, 0, 0, india)
        for (minute in 0L until 24 * 60) {
            val now = midnight.plusMinutes(minute)
            val options = presets(now)
            assertTrue(options.all { it.second.isAfter(now) })
            assertTrue(options.zipWithNext().all { (a, b) -> a.second.isBefore(b.second) })
            assertTrue(options.dropLast(1).all { it.second.toLocalDate() == now.toLocalDate() })
            assertEquals("Tomorrow morning", options.last().first)
        }
        assertEquals(1, presets(midnight.plusHours(23)).size)
    }

    @Test fun tomorrowMorningUsesWallTimeAcrossDaylightSaving() {
        val zone = ZoneId.of("America/New_York")
        val now = ZonedDateTime.of(2026, 3, 7, 23, 40, 0, 0, zone)
        val next = presets(now).single().second
        assertEquals(9, next.hour)
        assertEquals(8, next.dayOfMonth)
        assertNotEquals(now.offset, next.offset)
    }

    @Test fun scheduleNeverMigratesToAnotherSubscriptionOrRetriesOnTheDefault() {
        assertTrue(scheduledSimMatches(46, 46))
        assertFalse(scheduledSimMatches(46, 12))
        assertFalse(scheduledSimMatches(null, 46))
        assertFalse(scheduledSimMatches(-1, -1))
        assertFalse(scheduledSimMatches(46, null))
        assertFalse(mayRetrySmsRoute(SCHEDULED_PREFIX + "attempt", 100, 200))
        assertTrue(mayRetrySmsRoute("manual", 100, 200))
        assertTrue(mayRetrySmsRoute(null, 100, 200))
    }

    @Test fun pinnedManagerCannotFollowTheDefaultWhenSimVisibilityChanges() {
        val dual = listOf(SmsAccount(11, "SIM 1", 0), SmsAccount(46, "SIM 2", 1))
        fun resolve(active: List<SmsAccount>?, scoped: Int?, legacy: Int?) =
            bindSmsRoute(active, 46, 11, 11, scoped = { scoped }, legacy = { legacy },
                readId = { it }, pinChosen = true)?.id
        assertEquals(46, resolve(dual, 46, null))
        assertEquals(46, resolve(null, 11, 46))
        assertNull(resolve(dual.take(1), 46, 46))
        assertNull(resolve(null, null, 11))
        assertNull(resolve(dual, null, null))
        assertNull(resolve(emptyList(), 46, 46))
    }

    @Test fun saveCompletionPreservesEditsAndAttachmentCaptions() {
        assertTrue(canClearScheduledDraft("hello", " hello ", false))
        assertFalse(canClearScheduledDraft("hello", "hello again", false))
        assertFalse(canClearScheduledDraft("hello", "hello", true))
        assertFalse(canClearScheduledDraft("", " ", false))
    }

    @Test fun composerOnlyOffersSmsForPlainText() {
        assertEquals(ComposerAction.MICROPHONE, composerAction("  ", false))
        assertEquals(ComposerAction.SMS, composerAction("hello", false))
        assertEquals(ComposerAction.MMS, composerAction("hello", true))
        assertEquals(ComposerAction.MMS, composerAction("", true))
    }
}
