package app.peacemode

import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class RegressionTest {
    @Test fun vibrationOffKeepsVibrateOnlyCallsVisualAndNeverEnablesSound() {
        for (direct in listOf(true, false)) {
            for (vibrateWithRing in listOf(true, false)) {
                fun alert(enabled: Boolean) = incomingAlert(true, true, AudioManager.RINGER_MODE_VIBRATE,
                    direct, vibrateWithRing, enabled)
                assertEquals(IncomingAlert.VISUAL, alert(false))
                assertEquals(IncomingAlert.VIBRATE, alert(true))
            }
        }
    }

    @Test fun vibrationPreferencePreservesRingingScreeningAndSilentMode() {
        val normal = AudioManager.RINGER_MODE_NORMAL
        for (enabled in listOf(true, false)) {
            assertEquals(IncomingAlert.QUIET, incomingAlert(false, true, normal, true, true, enabled))
            assertEquals(IncomingAlert.QUIET, incomingAlert(true, false, normal, true, true, enabled))
            assertEquals(IncomingAlert.QUIET, incomingAlert(true, true, AudioManager.RINGER_MODE_SILENT, true, true, enabled))
            assertEquals(IncomingAlert.RING_CHANNEL, incomingAlert(true, true, normal, false, true, enabled))
            assertEquals(IncomingAlert.VISUAL, incomingAlert(true, true, normal, true, false, enabled))
            assertEquals(if (enabled) IncomingAlert.VIBRATE else IncomingAlert.VISUAL,
                incomingAlert(true, true, normal, true, true, enabled))
        }
    }

    @Test fun callWindowOpensOnceAfterScreeningAndStaysClosedAcrossStateChanges() {
        val call = CallPresentation()
        assertFalse(call.takeInitialPresentation(eligible = false, alreadyConnected = false))
        assertTrue(call.takeInitialPresentation(eligible = true, alreadyConnected = false))
        // Details, answer, hold, resume and disconnect cannot reclaim the foreground.
        assertFalse(call.takeInitialPresentation(true, false))
        repeat(3) { assertFalse(call.takeInitialPresentation(true, true)) }
        assertFalse(call.takeInitialPresentation(false, false))
        assertTrue(CallPresentation().takeInitialPresentation(true, false)) // A separate waiting call.
    }

    @Test fun reconnectingToAnExistingCallDoesNotStealFocus() {
        val rebound = CallPresentation()
        assertFalse(rebound.takeInitialPresentation(true, true))
        assertFalse(rebound.takeInitialPresentation(true, false))
    }

    @Test fun removingAPresetSurvivesReloadWithoutChangingOtherModes() {
        val edited = sleep.copy(minutes = 90)
        val custom = Mode.custom()
        val original = availableModes(listOf(edited, custom), emptySet())
        assertEquals(Mode.builtIns.size + 1, original.size)
        val remaining = original.filterNot { it.id == Mode.STUDY }
        val reloaded = availableModes(remaining, setOf(Mode.STUDY))
        assertEquals(remaining, reloaded)
        assertEquals(edited, reloaded.quickMode(Mode.STUDY))
        assertEquals(custom, reloaded.quickMode(custom.id))
        assertEquals(original, availableModes(reloaded, emptySet()))
    }

    @Test fun deletingTheLastModeAllowsAnEmptyListAndANewQuickMode() {
        val none = availableModes(emptyList(), Mode.builtInIds)
        assertTrue(none.isEmpty())
        assertNull(none.quickMode(Mode.STUDY))
        val custom = Mode.custom()
        assertEquals(custom, availableModes(listOf(custom), Mode.builtInIds).quickMode(""))
        assertEquals(listOf(sleep), availableModes(listOf(sleep), Mode.builtInIds - Mode.SLEEP))
    }

    private val sleep = Mode.builtIns.first { it.id == Mode.SLEEP }
    private val zone = ZoneId.of("Asia/Kolkata")
    private val date = LocalDate.of(2026, 12, 14)
    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    @Test fun builtInSleepCrossesMidnightOnce() {
        val routine = ModeSchedule(null, setOf(date.dayOfWeek), LocalTime.of(22, 0), LocalTime.of(6, 0))
        val modes = listOf(sleep.copy(schedule = routine))
        val next = date.plusDays(1)
        val evening = scheduleState(modes, at(date, 22), zone).active.single()
        val early = scheduleState(modes, at(next, 5), zone)
        assertEquals(evening, early.active.single())
        assertEquals(at(next, 6), evening.endsAt)
        assertTrue(scheduleState(modes, at(next, 6), zone).active.isEmpty())
        assertTrue(scheduleState(modes, at(next, 5), zone, setOf(evening.key)).active.isEmpty())
        assertEquals(at(date.plusWeeks(1), 22), early.nextStart)
    }

    @Test fun singleNightAndDisabledOccurrence() {
        val routine = ModeSchedule(date, emptySet(), LocalTime.of(23, 0), LocalTime.of(7, 0))
        val now = at(date.plusDays(1), 1)
        fun window(schedule: ModeSchedule) = scheduleState(listOf(sleep.copy(schedule = schedule)), now, zone)
        assertEquals(date, window(routine).active.single().day)
        assertTrue(window(routine.copy(enabled = false)).active.isEmpty())
        assertNull(window(routine).nextStart)
    }

    @Test(expected = IllegalArgumentException::class) fun equalTimesAreAmbiguous() {
        ModeSchedule(date, emptySet(), LocalTime.NOON, LocalTime.NOON)
    }

    @Test fun simSelectionRechecksActiveIds() {
        val sims = listOf(SmsAccount(7, "Work"), SmsAccount(9, "Home"))
        assertEquals(9, smsRouteIds(sims, 9, 7).first())
        assertEquals(7, smsRouteIds(sims, 123, 7).first())
        assertEquals(9, smsRouteIds(sims, -1, 9).first())
        assertEquals(7, smsRouteIds(sims.take(1), 9, null).single())
        assertEquals(7, smsRouteIds(null, 9, 7).single())
        assertTrue(smsRouteIds(sims, 123, null).isEmpty())
        assertTrue(smsRouteIds(emptyList(), -1, null).isEmpty())
    }

    @Test fun callerRepliesCanUseAnotherActiveLineWithoutChangingChatOrDefault() {
        val active = listOf(SmsAccount(3, "Personal", 0), SmsAccount(2, "Work", 1))
        fun route(saved: Int?, incoming: Int?, lines: List<SmsAccount> = active) =
            smsRouteIds(lines, callerReplyPreference(saved, incoming), 3).firstOrNull()
        assertEquals(2, route(2, 3))
        assertEquals(2, route(null, 2))
        assertEquals(3, route(null, null))
        assertEquals(2, route(-1, 2))
        assertEquals(3, route(2, 3, active.take(1)))
        assertNull(route(2, 3, emptyList()))
    }

    @Test fun busyDelaysFirstCallAndAllowsOnlyEligibleRedials() {
        val busy = Mode.builtIns.single { it.id == Mode.BUSY }.copy(
            calls = CallPolicy.DELAYED_REJECT, declineSeconds = 4, quiet = false, allowStarred = true)
        val options = Options(repeatEnabled = true, repeatTrigger = 2)
        val first = decideCall(busy, null, options, emptyList(), 1000L)
        assertEquals(CallAction.SILENCED, first.action)
        assertEquals(4, first.declineAfterSeconds)
        val prior = listOf(Attempt(1000L, false))
        val redial = decideCall(busy, null, options, prior, 14_234L)
        assertEquals(CallReason.REPEAT, redial.reason)
        assertEquals(CallAction.ALLOWED, redial.action)
        assertNull(redial.declineAfterSeconds)
        assertEquals(first, decideCall(busy, null, options, prior, 1001L + options.repeatMinutes * MINUTE))
        assertEquals(4, decideCall(busy.copy(repeatOverride = false), null, options, prior, 14_234L).declineAfterSeconds)
    }

    @Test fun diagnosticsPreserveRadioAndModemCodes() {
        val failed = smsSendFailure(1, 47, true)
        assertTrue(failed.contains("default SMS SIM"))
        assertTrue(failed.contains("RESULT_ERROR_GENERIC_FAILURE (1)"))
        assertTrue(failed.contains("modem code 47"))
        assertTrue(smsSendFailure(120, -1).contains("RESULT_RIL_SIM_ABSENT"))
        assertTrue(smsSendFailure(999, -1).contains("999"))
    }

    @Test fun notificationsRequireLiveUnpausedMatchingMode() {
        val now = Moment(1000000, 60000, 1)
        val manual = Session.create(sleep, SessionKind.MANUAL, now, MINUTE)
        val scheduled = manual.copy(kind = SessionKind.SCHEDULE, scheduleKey = "sleep/occurrence")
        fun valid(s: Session?, t: Moment = now, enabled: Boolean = true) =
            validWhatsAppSession(s, t, enabled, manual.id)
        assertTrue(valid(manual))
        assertTrue(valid(scheduled))
        assertFalse(valid(null))
        assertFalse(valid(manual, enabled = false))
        assertFalse(valid(manual.pause(now)))
        assertFalse(valid(manual.copy(id = "superseded")))
        assertFalse(valid(manual.copy(kind = SessionKind.BREAK)))
        assertFalse(valid(manual, now.copy(elapsed = manual.endElapsed)))
        assertFalse(valid(scheduled, now.copy(wall = scheduled.endsAt)))
        assertEquals(1800000L, WHATSAPP_COOLDOWN)
    }

    @Test fun timerResistsClockChangesAndRestoresAfterReboot() {
        assertEquals(500L, timerRemainingMs(1000, 2500, true, 30000, 2000))
        assertEquals(0L, timerRemainingMs(1000, 2500, true, 500, 2501))
        assertEquals(250L, timerRemainingMs(1000, 2500, false, 750, 10))
        assertEquals(50L, timerRemainingMs(1000, 0, true, 950, 10))
    }

    @Test fun mmsDoesNotTreatReceiptsOrTruncatedHeadersAsDownloads() {
        val location = "https://mms.example.invalid/id"
        val header = byteArrayOf(0x8c.toByte(), 0x82.toByte(), 0x83.toByte())
        val raw = header + location.toByteArray()
        assertNull(mmsNoticeLocation(byteArrayOf()))
        assertNull(mmsNoticeLocation(raw))
        assertEquals(location, mmsNoticeLocation(raw + 0.toByte()))
        assertNull(mmsNoticeLocation((raw + 0.toByte()).apply { this[1] = 0x86.toByte() }))
    }

    @Test fun swappedSlotsDoNotBecomeSubscriptionIds() {
        val first = SmsAccount(48, "Personal", 0)
        val second = SmsAccount(1, "Work", 1)
        val sims = listOf(second, first)
        assertEquals("SIM 1", first.shortLabel)
        assertEquals("SIM 2", second.shortLabel)
        assertEquals(listOf(48, 1), smsRouteIds(sims, first.id, second.id))
        assertEquals(listOf(1, 48), smsRouteIds(sims, second.id, first.id))
        assertEquals(listOf(48), smsRouteIds(sims, 0, 48))
        assertEquals(listOf(1), smsRouteIds(sims, -1, 1))
        assertTrue(smsRouteIds(sims, 12, 44).isEmpty())
    }

    @Test fun unknownInventoryAndNoActiveSimAreDifferent() {
        assertEquals(listOf(29), smsRouteIds(null, 12, 29))
        assertTrue(smsRouteIds(emptyList(), 12, 29).isEmpty())
        assertTrue(smsRouteIds(null, 1, Int.MAX_VALUE).isEmpty())
        assertTrue(smsRouteIds(null, null, 0).isEmpty())
        assertEquals(listOf(38), smsRouteIds(listOf(SmsAccount(38, "new", 1)), 17, -1))
    }

    @Test fun normalizeDestinationsWithoutJoiningMultipleRecipients() {
        val e164 = "+919876543210"
        assertEquals(e164, smsDestination("sms:+91 (98765)\u202f43210", "IN"))
        assertEquals(e164, smsDestination("\u200e0091‑98765-43210", "IN"))
        assertEquals(e164, smsDestination("０９８７６５４３２１０", "in"))
        assertEquals(e164, smsDestination("919876543210", "IN"))
        assertEquals(e164, smsDestination("＋91 98765 43210", "IN"))
        assertEquals("9876543210", smsDestination("9876543210", "US"))
        assertEquals("12345", smsDestination("smsto:12345", "IN"))
        listOf("", "  ", "+", "+0", "88+22", "98765;43210", "555,777",
            "#123#", "*21*42", "12x34", "1234567890123456").forEach {
            assertNull("Unexpected destination $it", smsDestination(it, "IN"))
        }
    }

    @Test fun perModeExceptionsAreIndependentOfNotificationSilencing() {
        val contact = PriorityContact(name = "P", label = "", numbers = listOf("1234567890"),
            always = false, emergency = false, modes = setOf(sleep.id))
        val quiet = sleep.copy(calls = CallPolicy.REJECT, quiet = true, allowTrusted = true)
        fun decision(mode: Mode, person: PriorityContact? = null, starred: Boolean = false) =
            decideCall(mode, person, Options(), emptyList(), 5000L, starred)
        assertEquals(CallAction.ALLOWED, decision(quiet.copy(calls = CallPolicy.RING)).action)
        assertEquals(CallAction.DECLINED, decision(quiet).action)
        assertEquals(CallAction.DECLINED, decision(quiet.copy(quiet = false)).action)
        assertEquals(CallAction.SILENCED, decision(quiet.copy(calls = CallPolicy.SILENCE)).action)
        assertEquals(CallReason.TRUSTED, decision(quiet, contact).reason)
        assertEquals(CallAction.DECLINED, decision(quiet.copy(allowTrusted = false), contact).action)
        assertEquals(CallAction.DECLINED, decision(quiet, starred = true).action)
        assertEquals(CallReason.STARRED, decision(quiet.copy(allowStarred = true), starred = true).reason)
        assertEquals(CallReason.EMERGENCY, decision(quiet.copy(allowTrusted = false),
            contact.copy(emergency = true)).reason)
    }

    @Test fun repeatOverrideInheritsGlobalUnlessExplicitlySet() {
        val recent = listOf(Attempt(1000L, false))
        fun decide(override: Boolean?, global: Boolean) =
            decideCall(sleep.copy(calls = CallPolicy.REJECT, repeatOverride = override), null,
                Options(repeatEnabled = global, repeatTrigger = 2), recent, 1500L)
        assertEquals(CallAction.DECLINED, decide(null, false).action)
        assertEquals(CallReason.REPEAT, decide(true, false).reason)
        assertEquals(CallAction.DECLINED, decide(false, true).action)
        assertEquals(CallReason.REPEAT, decide(null, true).reason)
    }

    @Test fun screeningHandoffCannotBeConsumedByARedial() {
        val handoff = ScreeningHandoff()
        val call = ScreenedCall(IncomingRule("session", "Focus", "5551234", "5551234", null, 100L,
            CallDecision(CallAction.DECLINED, CallReason.QUIET, false), "Focus", null))
        handoff.remember(900L, call, 100L)
        assertNull(handoff.take(901L, "5551234", 101L))
        assertNull(handoff.take(900L, "7771234", 101L))
        assertSame(call, handoff.take(900L, "5551234", 102L))
        assertNull(handoff.take(900L, "5551234", 103L))
        handoff.remember(950L, call, 200L)
        assertNull(handoff.take(950L, "5551234", 20_000L))
    }

    private data class Manager(val sim: Int, val label: String = "scoped")
    private val dual = listOf(SmsAccount(42, "Personal", 0), SmsAccount(7, "Work", 1))

    @Test fun staleManagerCannotOverrideTheActiveSim() {
        val attempts = mutableListOf<Int>()
        val result = bindSmsRoute(dual, 42, 7, Manager(7, "system"),
            scoped = { attempts.add(it); if (it == 42) Manager(0) else Manager(it) },
            legacy = { throw IllegalArgumentException("inactive") }, readId = Manager::sim)
        assertEquals(listOf(42, 7), attempts)
        assertEquals(7, result?.id)
        assertEquals("scoped", result?.manager?.label)
    }

    @Test fun managerResolutionSurvivesExceptionsAndWrongSubscription() {
        val route = bindSmsRoute(dual, 42, 7, Manager(7, "system"),
            scoped = { throw IllegalStateException() }, legacy = { Manager(123) }, readId = Manager::sim)
        assertEquals("system", route?.manager?.label)
        assertNull(bindSmsRoute(dual, 0, -1, Manager(-1), { null }, { null }, Manager::sim))
        assertNull(bindSmsRoute(emptyList(), 7, 7, Manager(7), { Manager(it) }, { null }, Manager::sim))
        assertEquals(7, bindSmsRoute(null, 42, 7, null,
            scoped = { Manager(it) }, legacy = { null }, readId = Manager::sim)?.id)
    }

    @Test fun defaultRetryDoesNotOverrideAnExplicitSelection() {
        fun select(chosen: Int?, base: Int) = bindSmsRoute(dual, chosen, 7, Manager(base, "system"),
            { Manager(it) }, { null }, Manager::sim, preferSystem = true)
        assertEquals(42, select(42, 7)?.id)
        assertEquals("system", select(null, 7)?.manager?.label)
        assertEquals(7, select(null, 42)?.id)
        assertEquals("scoped", select(null, 42)?.manager?.label)
    }

    @Test fun onlyConfirmedRouteFailuresAreRetried() {
        assertFalse(smsRoutingFailure(1, false, 42, dual))
        assertFalse(smsRoutingFailure(1, false, 42, null))
        assertTrue(smsRoutingFailure(1, true, 42, dual))
        assertTrue(smsRoutingFailure(1, false, 42, dual.drop(1)))
        listOf(120, 128, 130, 134).forEach { assertTrue(smsRoutingFailure(it, false, 42, dual)) }
        listOf(-1, 2, 4, 5, 6, 10, 16, 17, 32, 124).forEach {
            assertFalse(smsRoutingFailure(it, false, 42, dual))
        }
        assertTrue(mayRetrySmsRoute(null, 123, 600))
        assertFalse(mayRetrySmsRoute(FALLBACK_PREFIX + "1", 123, 600))
        assertFalse(mayRetrySmsRoute("first", 123, 60124))
        assertFalse(mayRetrySmsRoute("first", -1, 600))
        assertFalse(mayRetrySmsRoute(null, 999, 600))
    }

    @Test fun delayedRejectionMustStillBeApplicableAtExpiry() {
        val silence = CallDecision(CallAction.SILENCED, CallReason.QUIET, false, 12)
        val rule = IncomingRule("A", "Sleep", "9876543210", "+919876543210", null, 1L, silence, "Sleep", null)
        assertTrue(delayStillRequiresDecline(rule, rule))
        assertFalse(delayStillRequiresDecline(rule, rule.copy(scopeId = "B")))
        assertFalse(delayStillRequiresDecline(rule, rule.copy(key = "+447000000000")))
        assertFalse(delayStillRequiresDecline(rule, rule.copy(decision = silence.copy(declineAfterSeconds = 45))))
        assertFalse(delayStillRequiresDecline(rule, rule.copy(decision = silence.copy(declineAfterSeconds = null))))
        for (reason in listOf(CallReason.REPEAT, CallReason.STARRED, CallReason.TRUSTED, CallReason.NORMAL)) {
            val allowed = CallDecision(CallAction.ALLOWED, reason, false)
            assertFalse(delayStillRequiresDecline(rule, rule.copy(decision = allowed)))
        }
    }

    @Test fun onlyAnUnrestrictedCallPolicyCanQuietNotifications() {
        val calls = android.app.NotificationManager.Policy.PRIORITY_CATEGORY_CALLS
        val alarms = android.app.NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS
        val anyone = android.app.NotificationManager.Policy.PRIORITY_SENDERS_ANY
        assertTrue(policyAllowsCalls(calls or alarms, anyone))
        assertFalse(policyAllowsCalls(alarms, anyone))
        assertFalse(policyAllowsCalls(calls, android.app.NotificationManager.Policy.PRIORITY_SENDERS_CONTACTS))
        assertFalse(policyAllowsCalls(calls, android.app.NotificationManager.Policy.PRIORITY_SENDERS_STARRED))
    }
}
