package app.peacemode

import android.media.MediaRecorder
import org.junit.Assert.*
import org.junit.Test

class CallingFeaturesTest {
    private fun controls(active: Boolean = true, canAdd: Boolean = true, hold: Boolean = true,
        peer: String? = null, join: Boolean = false, merge: Boolean = false, swap: Boolean = false,
        conference: Boolean = false, count: Int = 0, resume: Boolean = true) =
        multiCallControls(active, canAdd, hold, peer, join, merge, swap, conference, count, resume)

    @Test fun scopeIsConservativeAboutMissingContactData() {
        for (saved in listOf(null, false, true)) {
            for (conference in listOf(false, true)) {
                assertFalse(AutoRecordScope.OFF.allows(saved, conference))
                assertTrue(AutoRecordScope.ALL.allows(saved, conference))
                assertEquals(saved == false && !conference, AutoRecordScope.UNKNOWN.allows(saved, conference))
            }
        }
    }

    @Test fun asynchronousLookupAndRepeatedDetailsStartAtMostOnce() {
        val plan = CallRecordingPlan()
        val scope = AutoRecordScope.UNKNOWN
        assertFalse(plan.onActive(scope, null, false, false))
        assertTrue(plan.onActive(scope, false, false, false))
        assertFalse(plan.onActive(scope, false, false, false))
        plan.manualStop()
        assertFalse(plan.onActive(AutoRecordScope.ALL, false, false, false))
    }

    @Test fun aVoiceNoteHasPriorityAndIsNotInterrupted() {
        val plan = CallRecordingPlan()
        assertFalse(plan.onActive(AutoRecordScope.ALL, false, false, true))
        assertFalse(plan.onActive(AutoRecordScope.ALL, false, false, false))
    }

    @Test fun holdDoesNotTransferManualRecordingToTheNextLine() {
        val first = CallRecordingPlan()
        first.manualStop()
        first.onHeld(automatic = false)
        assertTrue(first.manualPending)
        assertFalse(CallRecordingPlan().onActive(AutoRecordScope.OFF, null, false, false))
        assertTrue(first.onActive(AutoRecordScope.OFF, null, false, false))
        assertFalse(first.manualPending)
        assertFalse(first.onActive(AutoRecordScope.OFF, null, false, false))
    }

    @Test fun automaticResumeHonorsDisabledSettingAndUnknownScope() {
        val plan = CallRecordingPlan()
        assertTrue(plan.onActive(AutoRecordScope.ALL, true, false, false))
        plan.onHeld(automatic = true)
        assertFalse(plan.onActive(AutoRecordScope.OFF, true, false, false))
        plan.onHeld(automatic = true)
        assertFalse(plan.onActive(AutoRecordScope.UNKNOWN, false, true, false))
    }

    @Test fun voiceNotesKeepTheirOriginalSourceAndCallsUseOrderedFallbacks() {
        assertEquals(listOf(MediaRecorder.AudioSource.MIC), recorderSources(false))
        assertEquals(listOf(MediaRecorder.AudioSource.VOICE_CALL, MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC), recorderSources(true))
    }

    @Test fun callNamesStayInsideTheRecordingDirectoryAndMatchTheShareAllowlist() {
        for (label in listOf("../A/B", " +1 202 555 0110 ", "Dr. Roy", "", "M".repeat(110),
            "Conference call", "Example 🥇", "éclair", "山田 太郎")) {
            val title = RecordingCatalog.callRecordingTitle(label, 1760000000123L)
            assertTrue(title.startsWith("Call_"))
            assertTrue(RecordingCatalog.isCallRecording("$title.m4a"))
            assertFalse(RecordingCatalog.isCallRecording("../$title.m4a"))
            assertFalse(RecordingCatalog.isCallRecording("$title.mp3"))
        }
        assertFalse(RecordingCatalog.isCallRecording("Call_../bad_20260101_000000_000.m4a"))
        assertFalse(RecordingCatalog.isCallRecording("Call_Test.m4a"))
    }

    @Test fun secondLineRequiresHoldAndTelecomApproval() {
        assertTrue(controls().add)
        assertFalse(controls(active = false).add)
        assertFalse(controls(canAdd = false).add)
        assertFalse(controls(hold = false).add)
        assertFalse(controls(peer = "held").add)
    }

    @Test fun pairSupportRequiresTheCorrectPeerAndConferenceableState() {
        val pair = controls(peer = "held", join = true)
        assertEquals("held", pair.otherId)
        assertTrue(pair.showPair)
        assertEquals(MergeAction.JOIN_PAIR, pair.merge)
        assertEquals(SwapAction.RESUME_HELD, pair.swap)
        assertNotEquals(pair, controls(peer = "replacement", join = true))
        assertEquals(MergeAction.NONE, controls(peer = "held").merge)
        assertEquals(SwapAction.NONE, controls(peer = "held", resume = false).swap)
        assertEquals(MergeAction.NONE, controls(join = true).merge)
        assertFalse(controls(active = false, peer = "held", join = true, merge = true, swap = true).showPair)
    }

    @Test fun genericConferenceUsesItsOwnTelecomActions() {
        val conference = controls(merge = true, swap = true, conference = true, count = 3)
        assertTrue(conference.conference)
        assertEquals(3, conference.participants)
        assertEquals(MergeAction.MERGE_CONFERENCE, conference.merge)
        assertEquals(SwapAction.SWAP_CONFERENCE, conference.swap)
        assertFalse(controls(conference = true).showPair)
    }

    @Test fun additionalNumbersRejectServiceCodesAndPostDialSequences() {
        assertEquals("+12025550110", additionalNumber(" +1 (202) 555-0110 "))
        for (value in listOf("", "#31#", "*123#", "9,222", "111;22", "tel:555", "++123", "1".repeat(16)))
            assertNull(additionalNumber(value))
    }
}
