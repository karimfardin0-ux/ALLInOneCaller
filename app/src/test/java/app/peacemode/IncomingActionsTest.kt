package app.peacemode

import android.telecom.DisconnectCause
import org.junit.Assert.*
import org.junit.Test

class IncomingActionsTest {
    private val draft = CallReply("+12025550146", "I'll call you back soon.", 31)

    @Test fun suggestionsUseTheFullMatchedLineAndIgnoreOutdatedRows() {
        val matches = dialPadMatches(listOf(
            PhoneContact("Alex", listOf("300123", "700204")),
            PhoneContact("Bela", listOf("700205"))), "7002")
        assertEquals("700204", dialSuggestionNumber(matches, 0, 3, 3))
        assertEquals("700205", dialSuggestionNumber(matches, 1, 3, 3))
        assertNull(dialSuggestionNumber(matches, 0, 3, 4))
        assertNull(dialSuggestionNumber(matches, 2, 3, 3))
        assertNull(dialSuggestionNumber(emptyList(), 0, 3, 3))
    }

    @Test fun slideRequiresUpwardTravelOnReleaseAcrossDensities() {
        for (h in listOf(110, 154, 286, 400, 462)) {
            assertFalse(acceptsIncomingSlide(0f, 0f, h))
            assertFalse(acceptsIncomingSlide(-h.toFloat(), 0f, h))
            assertFalse(acceptsIncomingSlide(h * .379f, 0f, h))
            assertTrue(acceptsIncomingSlide(h * .38f, h * .08f, h))
            assertTrue(acceptsIncomingSlide(h * .7f, -h * .15f, h))
            assertFalse(acceptsIncomingSlide(h * .6f, h * .4f, h))
        }
        assertFalse(acceptsIncomingSlide(1f, 0f, 0))
    }

    @Test fun rejectionConsumesOneReplyEvenIfTelecomReportsTwice() {
        for (cause in listOf(DisconnectCause.REJECTED, DisconnectCause.LOCAL)) {
            val pending = PendingCallReply()
            assertTrue(pending.stage(draft))
            assertFalse(pending.stage(draft.copy(sim = 15)))
            assertEquals(draft, pending.finish(cause, draft.number) { fail() })
            assertNull(pending.finish(cause, draft.number) { fail() })
        }
    }

    @Test fun remoteHangupUncertainCauseOrChangedNumberNeverSends() {
        for (cause in listOf(null, DisconnectCause.UNKNOWN, DisconnectCause.REMOTE,
            DisconnectCause.MISSED, DisconnectCause.ANSWERED_ELSEWHERE, DisconnectCause.ERROR,
            DisconnectCause.REJECTED)) {
            val pending = PendingCallReply()
            pending.stage(draft)
            var skipped = false
            val number = if (cause == DisconnectCause.REJECTED) "+12025550149" else draft.number
            assertNull(pending.finish(cause, number) { skipped = true })
            assertTrue(skipped)
            assertNull(pending.finish(DisconnectCause.LOCAL, draft.number) { fail() })
        }
    }

    @Test fun competingCallsTimeoutAndInvalidDraftsCannotLeakReplies() {
        val first = PendingCallReply()
        val second = PendingCallReply()
        assertFalse(first.stage(draft.copy(sim = -1)))
        assertFalse(first.stage(draft.copy(message = "  ")))
        assertFalse(first.stage(draft.copy(message = "x".repeat(MODE_SMS_LIMIT + 1))))
        assertTrue(first.stage(draft))
        assertNull(second.finish(DisconnectCause.LOCAL, draft.number) { fail() })
        assertTrue(first.clear())
        assertNull(first.finish(DisconnectCause.REJECTED, draft.number) { fail() })
    }

    @Test fun quickReplyKeepsTheDisplayedSubscriptionEvenIfTheSystemDefaultChanges() {
        val attempt = QUICK_REPLY_PREFIX + "abc"
        assertTrue(pinnedSmsAttempt(attempt))
        assertFalse(mayRetrySmsRoute(attempt, 1L, 2L))
        assertTrue(mayRetrySmsRoute("normal", 1L, 2L))
        val sims = listOf(SmsAccount(15, "SIM 1", 0), SmsAccount(31, "SIM 2", 1))
        fun resolve(active: List<SmsAccount>) = bindSmsRoute(active, 31, 15, 15,
            scoped = { it }, legacy = { it }, readId = { it }, pinChosen = pinnedSmsAttempt(attempt))
        assertEquals(31, resolve(sims)?.id)
        assertNull(resolve(sims.take(1)))
    }
}
