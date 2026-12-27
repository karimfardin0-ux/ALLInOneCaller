package app.peacemode

import org.junit.Assert.*
import org.junit.Test

class WaitingAndHistoryTest {
    @Test fun waitingWithoutAProtectingModeBypassesBackgroundDecline() {
        assertTrue(allowWaitingWithoutMode(waiting = true, protecting = false))
        assertFalse(allowWaitingWithoutMode(waiting = false, protecting = false))
        assertFalse(allowWaitingWithoutMode(waiting = true, protecting = true))
        assertFalse(allowWaitingWithoutMode(waiting = false, protecting = true))
    }

    @Test fun holdAndAnswerRequiresTelecomConfirmation() {
        assertEquals(WaitingStep.WAIT, waitingStep(false, true, false, false, false))
        assertEquals(WaitingStep.ANSWER, waitingStep(false, true, false, true, false))
        assertEquals(WaitingStep.ANSWER, waitingStep(false, true, true, false, false))
    }

    @Test fun endAndAnswerWaitsForTheFirstCallToLeave() {
        assertEquals(WaitingStep.WAIT, waitingStep(true, true, false, false, false))
        assertEquals(WaitingStep.WAIT, waitingStep(true, true, false, true, false))
        assertEquals(WaitingStep.ANSWER, waitingStep(true, true, true, false, false))
    }

    @Test fun vanishedWaiterOrNewActiveLineCancelsBothActions() {
        for (end in listOf(true, false)) {
            assertEquals(WaitingStep.CANCEL, waitingStep(end, false, true, false, false))
            assertEquals(WaitingStep.CANCEL, waitingStep(end, true, true, false, true))
            assertEquals(WaitingStep.CANCEL, waitingStep(end, true, false, true, true))
        }
    }

    @Test fun lateHoldAfterCallerHangupResumesOnlyTheOriginalLine() {
        assertEquals(WaitingStep.WAIT, waitingStep(false, false, false, false, false))
        assertEquals(WaitingStep.RESUME, waitingStep(false, false, false, true, false))
        assertEquals(WaitingStep.CANCEL, waitingStep(false, false, false, true, true))
        assertEquals(WaitingStep.CANCEL, waitingStep(true, false, false, true, false))
        assertEquals(WaitingStep.WAIT, waitingStep(false, true, false, true, false, submitted = true))
        assertEquals(WaitingStep.RESUME, waitingStep(false, false, false, true, false, submitted = true))
    }

    @Test fun videoNeedsLocalAndRemoteCapabilitiesOnAnActiveVoiceLine() {
        for (mask in 0..63) {
            fun bit(n: Int) = mask and (1 shl n) != 0
            assertEquals(mask == 31, canUpgradeVideo(bit(0), bit(1), bit(2), bit(3), bit(4), bit(5)))
        }
    }

    @Test fun dtmfBackspaceIsLocalAndHandlesEmptyInput() {
        assertEquals("", clearDtmfDisplay("", false))
        assertEquals("1*2", clearDtmfDisplay("1*2#", false))
        assertEquals("", clearDtmfDisplay("1*2#", true))
    }

    @Test fun toggleAndSelectAllKeepDistinctStableKeys() {
        val selected = RecordingSelection()
        selected.toggle("recording:a")
        selected.toggle("chat:4")
        assertEquals(2, selected.size)
        selected.toggle("chat:4")
        assertFalse("chat:4" in selected)
        assertTrue("recording:a" in selected)
        val visible = listOf("recording:a", "recording:b", "recording:a")
        selected.toggleAll(visible)
        assertEquals(2, selected.size)
        selected.toggleAll(visible.reversed())
        assertEquals(0, selected.size)
    }

    @Test fun filteringRefreshingAndPartialFailureNeverExpandTheDeleteSet() {
        val selected = RecordingSelection()
        selected.toggleAll(listOf("recording:a", "recording:b", "note:1"))
        selected.retain(listOf("recording:b", "recording:a", "recording:c"))
        assertFalse("recording:c" in selected)
        assertFalse("note:1" in selected)
        assertEquals(2, selected.size)
        selected.retain(listOf("recording:b"))
        assertEquals(1, selected.size)
        assertTrue("recording:b" in selected)
    }
}
