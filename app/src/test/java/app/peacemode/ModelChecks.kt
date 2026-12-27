package app.peacemode

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

private class ModelChecks {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val mondayNight = Instant.parse("2026-11-30T17:00:00Z").toEpochMilli()
    private val sleep = Mode.builtIns.first { it.id == Mode.SLEEP }
    private val study = Mode.builtIns.first { it.id == Mode.STUDY }

    fun idleRefreshCannotStartAMode() {
        val now = Moment(mondayNight, MINUTE, 2)
        assertEquals(SessionTransition(null), advanceSession(null, modeExists = true, time = now))
    }

    fun manualTimerUsesMonotonicClockDuringWallClockChange() {
        val start = Moment(120 * MINUTE, 3 * MINUTE, 2)
        val session = Session.create(study, SessionKind.MANUAL, start, 25 * MINUTE)
        val jump = Moment(start.wall + 50 * MINUTE, start.elapsed + 10 * MINUTE, 2)
        assertEquals(15 * MINUTE, session.remaining(jump))
        assertEquals(10 * MINUTE, session.currentElapsed(jump))
        assertEquals(jump.wall + 15 * MINUTE, session.expectedEnd(jump))
    }

    fun rebootRecoversDeadlineFromWallClock() {
        val start = Moment(120 * MINUTE, 30 * MINUTE, 2)
        val session = Session.create(sleep, SessionKind.MANUAL, start, 60 * MINUTE)
        val restart = Moment(start.wall + 10 * MINUTE, 2 * MINUTE, 3)
        assertEquals(50 * MINUTE, session.remaining(restart))
        assertEquals(10 * MINUTE, session.currentElapsed(restart))
    }

    fun exactWakeTimeUsesTheNextOccurrence() {
        val evening = Instant.parse("2026-12-05T16:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-12-06T01:30:00Z").toEpochMilli(), nextModeEnd(LocalTime.of(7, 0), evening, zone))
        val betweenRepeatedHours = Instant.parse("2026-11-01T05:45:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-11-01T06:30:00Z").toEpochMilli(),
            nextModeEnd(LocalTime.of(1, 30), betweenRepeatedHours, ZoneId.of("America/New_York")))
    }

    fun exactWakeTimeKeepsRingingDeadlineWhenPaused() {
        val begin = Moment(120 * MINUTE, 60 * MINUTE, 1)
        val exact = Session.create(sleep, SessionKind.MANUAL, begin, 20 * MINUTE).copy(exactEnd = true)
        val paused = exact.pause(Moment(begin.wall + MINUTE, begin.elapsed + MINUTE, 1))
        val midway = Moment(begin.wall + 12 * MINUTE, begin.elapsed + 2 * MINUTE, 1)
        assertEquals(8 * MINUTE, paused.remaining(midway))
        assertEquals(exact.endsAt, paused.resume(midway).endsAt)
        val expiry = midway.copy(wall = exact.endsAt)
        assertTrue(advanceSession(paused, modeExists = true, time = expiry).completed)
        assertEquals(exact.id, modeAlarmAtEnd(paused, sleep.alarm, expiry)?.id)
    }

    fun alarmOnlyQueuesForAnEnabledRecentModeEnd() {
        val begin = Moment(120 * MINUTE, 60 * MINUTE, 1)
        val sleepMode = Session.create(sleep, SessionKind.MANUAL, begin, 20 * MINUTE)
        val end = Moment(sleepMode.endsAt, sleepMode.endElapsed, 1)
        assertTrue(sleep.alarm.enabled)
        assertFalse(study.alarm.enabled)
        assertNull(modeAlarmAtEnd(sleepMode, sleep.alarm, begin))
        assertNull(modeAlarmAtEnd(sleepMode, study.alarm, end))
        assertNull(modeAlarmAtEnd(sleepMode.copy(kind = SessionKind.BREAK), sleep.alarm, end))
        assertNull(modeAlarmAtEnd(sleepMode, sleep.alarm, end.copy(wall = end.wall + ALARM_GRACE + 1,
            elapsed = end.elapsed + ALARM_GRACE + 1)))
        assertEquals(sleepMode.endsAt, modeAlarmAtEnd(sleepMode, sleep.alarm, end)?.triggerAt)
    }

    fun elapsedMeasurementIsClampedAtPlannedExpiry() {
        val start = Moment(120 * MINUTE, 3 * MINUTE, 2)
        val session = Session.create(study, SessionKind.MANUAL, start, 25 * MINUTE)
        val late = Moment(start.wall + 35 * MINUTE, start.elapsed + 35 * MINUTE, 2)
        assertEquals(-10 * MINUTE, session.remaining(late))
        assertEquals(25 * MINUTE, session.currentElapsed(late))
        assertEquals(session.endsAt, session.history(late, completed = true).ended)
    }

    fun studyExpiryNeverStartsAnotherModeOrBreak() {
        val start = Moment(120 * MINUTE, 3 * MINUTE, 2)
        val manual = Session.create(study.copy(breakMinutes = 5), SessionKind.MANUAL, start, 25 * MINUTE)
        val expiry = Moment(manual.endsAt, manual.endElapsed, manual.boot)
        assertEquals(manual, advanceSession(manual, modeExists = true, time = start).active)
        assertEquals(SessionTransition(null, manual, completed = true),
            advanceSession(manual, modeExists = true, time = expiry))
    }

    fun upgradeEndsLegacyScheduledModeWithoutReplacement() {
        val start = Moment(120 * MINUTE, 3 * MINUTE, 2)
        val scheduled = Session.create(sleep, SessionKind.SCHEDULE, start, 60 * MINUTE)
        val later = Moment(start.wall + 15 * MINUTE, start.elapsed + 15 * MINUTE, start.boot)
        assertEquals(SessionTransition(null, scheduled, completed = false),
            advanceSession(scheduled, modeExists = true, time = later))
    }

    fun examRunsOnlyWithinItsSelectedDateAndTime() {
        val date = LocalDate.of(2026, 12, 3)
        val exam = Mode.custom().copy(name = "Exam Time", schedule = ModeSchedule(
            date, emptySet(), LocalTime.of(9, 30), LocalTime.of(13, 0)
        ))
        val start = Instant.parse("2026-12-03T04:00:00Z").toEpochMilli()
        val end = Instant.parse("2026-12-03T07:30:00Z").toEpochMilli()
        assertEquals(ScheduleState(emptyList(), start), scheduleState(listOf(exam), start - 1, zone))
        assertEquals(exam, scheduleState(listOf(exam), start, zone).active.single().mode)
        assertEquals(ScheduleState(emptyList(), null), scheduleState(listOf(exam), end, zone))
    }

    fun weeklyClassesSkipUnselectedDays() {
        val classes = Mode.custom().copy(name = "College Classes", schedule = ModeSchedule(
            null, DayOfWeek.values().take(5).toSet(), LocalTime.of(9, 0), LocalTime.of(15, 0)
        ))
        val friday = Instant.parse("2026-12-04T04:30:00Z").toEpochMilli()
        val saturday = Instant.parse("2026-12-05T04:30:00Z").toEpochMilli()
        val mondayStart = Instant.parse("2026-12-07T03:30:00Z").toEpochMilli()
        assertEquals(classes, scheduleState(listOf(classes), friday, zone).active.single().mode)
        assertEquals(ScheduleState(emptyList(), mondayStart), scheduleState(listOf(classes), saturday, zone))
    }

    fun activeWindowsUsePriorityAndRespectDismissal() {
        val date = LocalDate.of(2026, 12, 3)
        val schedule = ModeSchedule(date, emptySet(), LocalTime.of(9, 0), LocalTime.of(13, 0))
        val classes = Mode.custom().copy(schedule = schedule)
        val exam = Mode.custom().copy(schedule = schedule.copy(priority = SchedulePriority.HIGH))
        val now = Instant.parse("2026-12-03T04:00:00Z").toEpochMilli()
        val state = scheduleState(listOf(classes, exam, sleep.copy(schedule = schedule)), now, zone)
        assertEquals(exam, state.active.first().mode)
        assertEquals(setOf(exam, classes, sleep.copy(schedule = schedule)), state.active.map { it.mode }.toSet())
        val dismissed = state.active.map { it.key }.toSet()
        assertEquals(emptyList<ScheduledWindow>(), scheduleState(listOf(classes, exam), now, zone, dismissed).active)
        assertEquals(emptyList<ScheduledWindow>(),
            scheduleState(listOf(exam.copy(schedule = schedule.copy(enabled = false))), now, zone).active)
    }

    fun scheduledSessionProtectsAndEndsAtItsWallClockDeadline() {
        val start = Moment(120 * MINUTE, 3 * MINUTE, 2)
        val scheduled = Session.create(Mode.custom(), SessionKind.SCHEDULE, start, 60 * MINUTE)
            .copy(scheduleKey = "exam occurrence")
        val beforeEnd = start.copy(wall = scheduled.endsAt - 1)
        val end = start.copy(wall = scheduled.endsAt)
        assertTrue(scheduled.isProtecting)
        assertEquals(scheduled, advanceSession(scheduled, modeExists = true, time = beforeEnd).active)
        assertEquals(SessionTransition(null, scheduled, completed = true),
            advanceSession(scheduled, modeExists = true, time = end))
    }

    fun delayedDeclineStartsSilentAndRespectsPriority() {
        val delayed = study.copy(calls = CallPolicy.DELAYED_REJECT, declineSeconds = 18)
        val decision = decideCall(delayed, null, Options(), emptyList(), 0L)
        assertEquals(CallAction.SILENCED, decision.action)
        assertEquals(18, decision.declineAfterSeconds)
        val contact = PriorityContact(name = "Priority", label = "", numbers = emptyList(),
            always = true, emergency = false, modes = emptySet())
        assertNull(decideCall(delayed, contact, Options(), emptyList(), 0L).declineAfterSeconds)
        val rule = ContactRule("Caller", listOf("7000000000"), CallPolicy.DELAYED_REJECT, enabled = true)
        val incoming = checkNotNull(rule.decision("7000000000") { it })
        assertEquals(DEFAULT_DECLINE_SECONDS, incoming.declineAfterSeconds)
        assertNull(rule.smsMessage(incoming))
        assertEquals(ContactRule.SMS_MESSAGE, rule.smsMessage(incoming.copy(action = CallAction.DECLINED)))
    }

    fun scheduledPauseKeepsItsWallClockEnd() {
        val start = Moment(30 * MINUTE, MINUTE, 1)
        val session = Session.create(Mode.custom(), SessionKind.SCHEDULE, start, 10 * MINUTE)
            .copy(scheduleKey = "exam")
        val paused = session.pause(start.copy(wall = 32 * MINUTE))
        assertFalse(paused.isProtecting)
        val later = start.copy(wall = 37 * MINUTE)
        assertEquals(3 * MINUTE, paused.remaining(later))
        val resumed = paused.resume(later)
        assertEquals(session.endsAt, resumed.endsAt)
        assertTrue(resumed.isProtecting)
        assertNull(advanceSession(paused, true, start.copy(wall = session.endsAt)).active)
    }

    fun overlappingScheduleCannotTakeOverAnOccupiedWindow() {
        val time = Moment(10 * MINUTE, 10 * MINUTE, 1)
        val earlier = ScheduledWindow(Mode.custom(), LocalDate.of(2026, 12, 3), 2 * MINUTE, 20 * MINUTE)
        val atExpiry = earlier.copy(mode = Mode.custom(), startsAt = 10 * MINUTE)
        val occupied = Session.create(study, SessionKind.MANUAL, Moment(0, 0, 1), 10 * MINUTE)
        assertEquals(listOf(earlier), ScheduleState(listOf(earlier, atExpiry), null).overlaps(occupied, time))
    }

    fun statisticsSplitsMidnightAndGroupsLongRanges() {
        val date = LocalDate.of(2026, 12, 3)
        val from = dayStart(date, zone)
        val day = StatisticsRange(date, date, zone)
        val across = SessionRecord(Mode.STUDY, from - 5 * MINUTE, from + 5 * MINUTE, 10 * MINUTE, true)
        assertEquals(5 * MINUTE, day.duration(across))
        assertTrue(day.includesEnd(across))
        val longer = StatisticsRange(date, date.plusYears(1), zone)
        val buckets = longer.buckets()
        assertTrue(buckets.size <= 30)
        assertEquals(longer.until, buckets.last().until)
        assertEquals(longer.until - longer.from, buckets.sumOf { it.until - it.from })
    }

    fun callControlsWorkWithEndpointAndLegacyOutputIds() {
        for ((phone, speaker, headset) in listOf(
            listOf("endpoint-1", "endpoint-2", "endpoint-3"),
            listOf("route:1", "route:8", "route:2")
        )) {
            val outputs = listOf(CallOutput(phone, "Phone", false), CallOutput(speaker, "Speaker", true),
                CallOutput(headset, "Headset", false))
            var state = CallControls(CallPhase.ACTIVE, true, CallAudio(outputs = outputs, selected = phone))
            val requests = mutableListOf<String>()
            val telecom = object : CallControlPort {
                override fun mute(value: Boolean) {
                    requests += "mute:$value"
                    state = state.copy(audio = state.audio.copy(muted = value))
                }

                override fun output(id: String) {
                    requests += "output:$id"
                    state = state.copy(audio = state.audio.copy(selected = id,
                        previousPrivate = state.audio.previousPrivate.takeIf { id == speaker } ?: id))
                }

                override fun hold(value: Boolean) {
                    requests += "hold:$value"
                    state = state.copy(phase = if (value) CallPhase.HELD else CallPhase.ACTIVE)
                }

                override fun key(digit: Char) { requests += "key:$digit" }
                override fun end() { requests += "end"; state = state.copy(phase = CallPhase.OTHER) }
            }
            assertTrue(state.dispatch(CallCommand.Mute, telecom))
            assertTrue(state.audio.muted)
            assertTrue(state.dispatch(CallCommand.Mute, telecom))
            assertFalse(state.audio.muted)
            assertTrue(state.dispatch(CallCommand.Output(headset), telecom))
            assertTrue(state.dispatch(CallCommand.Speaker, telecom))
            assertTrue(state.audio.speakerOn)
            assertTrue(state.dispatch(CallCommand.Speaker, telecom))
            assertEquals(headset, state.audio.selected)
            assertTrue(state.dispatch(CallCommand.Output(phone), telecom))
            assertFalse(state.dispatch(CallCommand.Output("disconnected"), telecom))
            assertTrue(state.dispatch(CallCommand.Hold, telecom))
            assertFalse(state.dispatch(CallCommand.Key('4'), telecom))
            assertTrue(state.dispatch(CallCommand.Hold, telecom))
            assertTrue(state.dispatch(CallCommand.Key('4'), telecom))
            assertTrue(state.dispatch(CallCommand.Key('#'), telecom))
            assertTrue(state.dispatch(CallCommand.End, telecom))
            assertFalse(state.dispatch(CallCommand.Mute, telecom))
            assertEquals(listOf("mute:true", "mute:false", "output:$headset", "output:$speaker", "output:$headset",
                "output:$phone", "hold:true", "hold:false", "key:4", "key:#", "end"), requests)
        }
    }

    fun statisticsCountsADuplicateBackgroundSessionOnce() {
        val startDate = LocalDate.of(2026, 12, 3)
        val range = StatisticsRange(startDate.minusDays(29), startDate, zone)
        val start = dayStart(startDate, zone)
        val duration = (12 * 60 + 56) * MINUTE
        val record = SessionRecord(Mode.SLEEP, start, start + duration, duration, true)
        val stale = record.copy(completed = false)
        val totals = range.summarize(listOf(record), start + duration, stale)
        assertEquals(duration, totals.total)
        assertEquals(duration, totals.byMode[Mode.SLEEP])
        assertEquals(duration, totals.chart.sumOf { it.duration })
    }

    fun statisticsClipsOverlapsFutureTimeAndPausedGaps() {
        val date = LocalDate.of(2026, 12, 4)
        val start = dayStart(date, zone)
        val range = StatisticsRange(date.minusDays(1), date, zone)
        val ten = 10 * MINUTE
        val segments = listOf(ProtectionSpan(start - ten, start + ten, ten * 2),
            ProtectionSpan(start + ten * 2, start + ten * 4, ten * 2))
        val study = SessionRecord(Mode.STUDY, start - ten, start + ten * 4, ten * 4, true, segments)
        val duplicate = SessionRecord(Mode.SLEEP, start, start + ten, ten * 3, true)
        val live = SessionRecord(Mode.BUSY, start + ten * 2, start + ten * 5, ten * 3, false)
        val totals = range.summarize(listOf(study, duplicate), start + ten * 3, live)
        assertEquals(ten * 3, totals.total)
        assertEquals(listOf(ten, ten * 2), totals.chart.map { it.duration })
        assertEquals(totals.total, totals.byMode.values.sum())
        assertEquals(0, totals.endedBusy)
        assertEquals(0, totals.completedStudy)
    }

    fun aLocalDayWithAClockChangeUsesItsActualLength() {
        val dst = StatisticsRange(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 3, 8), ZoneId.of("America/New_York"))
        val record = SessionRecord(Mode.SLEEP, dst.from, dst.until, 24 * 60 * MINUTE, true)
        val totals = dst.summarize(listOf(record), dst.until)
        assertEquals(23 * 60 * MINUTE, totals.total)
        assertEquals(totals.total, totals.chart.sumOf { it.duration })
    }

    fun statisticsMatchesAnIndependentCoverageCount() {
        val day = LocalDate.of(2026, 12, 3)
        val range = StatisticsRange(day, day, zone)
        val from = range.from
        val random = kotlin.random.Random(141)
        repeat(250) {
            val intervals = List(16) {
                val start = random.nextInt(-30, 70)
                val end = start + random.nextInt(1, 25)
                start to end
            }
            val records = intervals.mapIndexed { index, (start, end) ->
                SessionRecord(if (index % 2 == 0) Mode.STUDY else Mode.SLEEP,
                    from + start * MINUTE, from + end * MINUTE, (end - start) * MINUTE, true)
            }
            val expected = (0 until 60).count { minute -> intervals.any { (a, b) -> minute in a until b } } * MINUTE
            val totals = range.summarize(records, from + 60 * MINUTE)
            assertEquals(expected, totals.total)
            assertEquals(expected, totals.byMode.values.sum())
            assertEquals(expected, totals.chart.sumOf { it.duration })
        }
    }

    fun sectionSwipesRequireAnIntentionalHorizontalDrag() {
        assertEquals(1, horizontalSectionDirection(-75f, 9f, 62f))
        assertEquals(-1, horizontalSectionDirection(78f, -12f, 62f))
        assertEquals(0, horizontalSectionDirection(58f, 3f, 62f))
        assertEquals(0, horizontalSectionDirection(74f, 61f, 62f))
        assertEquals(0, horizontalSectionDirection(5f, 115f, 62f))
    }

    fun aManuallyStartedBreakEndsWithoutStartingStudy() {
        val start = Moment(120 * MINUTE, 10 * MINUTE, 2)
        val session = Session.create(study, SessionKind.BREAK, start, 5 * MINUTE)
        assertFalse(session.isProtecting)
        val expiry = Moment(session.endsAt, session.endElapsed, session.boot)
        assertNull(advanceSession(session, modeExists = true, time = expiry).active)
    }

    fun pauseFreezesTheCountdownAcrossAnAppRestartAndReboot() {
        val start = Moment(0, 10 * MINUTE, 2)
        val running = Session.create(sleep, SessionKind.MANUAL, start, 30 * MINUTE)
        val pauseAt = Moment(8 * MINUTE, 18 * MINUTE, 2)
        val paused = running.pause(pauseAt)
        val restarted = Moment(400 * MINUTE, MINUTE, 3)
        assertEquals(paused, advanceSession(paused, modeExists = true, time = restarted).active)
        assertEquals(22 * MINUTE, paused.remaining(restarted))
        assertEquals(8 * MINUTE, paused.history(restarted, completed = false).duration)
        assertFalse(paused.isProtecting)
        assertNull(modeSmsReply(sleep, paused, CallDecision(CallAction.DECLINED, CallReason.QUIET, false), restarted, null))
    }

    fun resumeKeepsTheSameSessionAndExcludesThePausedGap() {
        val running = Session.create(study, SessionKind.MANUAL, Moment(0, 10 * MINUTE, 2), 30 * MINUTE)
        val paused = running.pause(Moment(8 * MINUTE, 18 * MINUTE, 2))
        val resumeAt = Moment(60 * MINUTE, MINUTE, 3)
        val resumed = paused.resume(resumeAt)
        assertEquals(running.id, resumed.id)
        assertEquals(22 * MINUTE, resumed.remaining(resumeAt))
        assertEquals(30 * MINUTE, resumed.totalDuration())
        assertTrue(resumed.isProtecting)
        val end = Moment(82 * MINUTE, 23 * MINUTE, 3)
        val history = resumed.history(end, completed = true)
        assertEquals(30 * MINUTE, history.duration)
        assertEquals(8 * MINUTE, history.within(0, 10 * MINUTE))
        assertEquals(0L, history.within(10 * MINUTE, 60 * MINUTE))
        assertEquals(22 * MINUTE, history.within(60 * MINUTE, 90 * MINUTE))
        assertNull(advanceSession(resumed, modeExists = true, time = end).active)
    }

    fun extendingAPausedModeLeavesItPausedAndKeepsElapsedHistory() {
        val running = Session.create(study, SessionKind.MANUAL, Moment(0, 0, 2), 30 * MINUTE)
        val paused = running.pause(Moment(5 * MINUTE, 5 * MINUTE, 2))
        val later = Moment(300 * MINUTE, 300 * MINUTE, 2)
        val extended = paused.extend(later, 10 * MINUTE)
        assertTrue(extended.isPaused)
        assertEquals(35 * MINUTE, extended.remaining(later))
        assertEquals(5 * MINUTE, extended.history(later, completed = false).duration)
    }

    fun singleContactRuleMatchesAllSavedNumbersAndLeavesOtherContactsAlone() {
        val rule = ContactRule("Test contact", listOf("+91 90000 00001", "+91 90000 00002"), enabled = true)
        val key: (String) -> String = { value -> value.filter(Char::isDigit) }
        assertEquals(CallAction.ALLOWED, rule.decision("919000000001", key)?.action)
        assertEquals(CallAction.SILENCED,
            rule.copy(calls = CallPolicy.SILENCE).decision("919000000002", key)?.action)
        assertNull(rule.decision("919000000003", key))
        assertNull(rule.decision("", key))
        assertNull(rule.copy(enabled = false).decision("919000000001", key))
    }

    fun singleContactDeclineSuppliesTheDefaultSms() {
        val rule = ContactRule("Test contact", listOf("7000000000"), CallPolicy.REJECT, enabled = true)
        val decision = checkNotNull(rule.decision("7000000000") { it })
        assertEquals(CallAction.DECLINED, decision.action)
        assertEquals(CallReason.SINGLE_CONTACT, decision.reason)
        assertEquals(ContactRule.SMS_MESSAGE, rule.smsMessage(decision))
        assertNull(rule.copy(enabled = false).smsMessage(decision))
        assertNull(rule.copy(calls = CallPolicy.SILENCE).smsMessage(decision))
        assertNull(rule.smsMessage(decision.copy(reason = CallReason.QUIET)))
    }

    fun singleContactReplyUsesSavedTextAndItsOwnSwitch() {
        val rule = ContactRule("Test contact", listOf("7000000000"), CallPolicy.REJECT,
            enabled = true, replyText = "  परीक्षा में हूँ।\nI’ll call you back.  ")
        val decision = checkNotNull(rule.decision("7000000000") { it })
        assertEquals("परीक्षा में हूँ।\nI’ll call you back.", rule.smsMessage(decision))
        assertNull(rule.copy(sendSms = false).smsMessage(decision))
        assertNull(rule.copy(replyText = "  ").smsMessage(decision))
        assertEquals(decision, rule.copy(sendSms = false).decision("7000000000") { it })
    }

    fun phoneSearchAcceptsNamesFormattedNumbersAndT9() {
        val name = "Émile Rao"
        val number = "+91 70000-01234"
        assertTrue(phoneSearchMatches("rao", name, number))
        assertTrue(phoneSearchMatches("(70000) 01", name, number))
        assertTrue(phoneSearchMatches("36453", name, number))
        assertFalse(phoneSearchMatches("0009", name, number))
        assertFalse(phoneSearchMatches("no match", name, number))
    }

    fun callHistoryLinksOnlyCompatibleScreenedEvents() {
        val event = CallEvent(1, "+91 70000 01234", "Test caller", mondayNight, "Single contact",
            CallAction.DECLINED, CallReason.SINGLE_CONTACT, false, false, SmsReplyStatus.SENT, "Text me")
        val blocked = DeviceCall(null, "+917000001234", mondayNight + 2_000, PhoneCallType.BLOCKED, screened = true)
        val rejected = blocked.copy(type = PhoneCallType.REJECTED, screened = false)
        val outgoing = blocked.copy(type = PhoneCallType.OUTGOING, screened = false)
        val otherBlock = blocked.copy(screened = false)
        val older = blocked.copy(time = mondayNight - 6_000)
        val calls = listOf(outgoing, otherBlock, older, blocked, rejected)
        val merged = mergeScreenedCalls(calls, listOf(event)) { it.filter(Char::isDigit) }
        assertEquals(listOf(outgoing, otherBlock, older), merged.take(3))
        assertEquals(event, merged[3].event)
        assertEquals("Test caller", merged[3].name)
        assertEquals(rejected, merged[4])
        assertEquals(event, mergeScreenedCalls(listOf(rejected), listOf(event)) { it.filter(Char::isDigit) }.single().event)
        val ambiguous = mergeScreenedCalls(listOf(blocked), listOf(event, event.copy(id = 2))) { it.filter(Char::isDigit) }
        assertNull(ambiguous.single().event)
    }

    fun timerReanchorsAfterRestartWithRemainingTimeAndElapsedHistory() {
        val start = Moment(120 * MINUTE, 16 * MINUTE, 2)
        val session = Session.create(study, SessionKind.MANUAL, start, 25 * MINUTE)
        val restart = Moment(start.wall + 10 * MINUTE, 3 * MINUTE, 3)
        val result = advanceSession(session, modeExists = true, time = restart).active!!
        assertEquals(session.id, result.id)
        assertEquals(15 * MINUTE, result.remaining(restart))
        val fourMinutesLater = Moment(restart.wall + 4 * MINUTE, restart.elapsed + 4 * MINUTE, 3)
        assertEquals(14 * MINUTE, result.currentElapsed(fourMinutesLater))
    }

    fun contactExceptionsRespectSelectedModeAndPerModeSwitch() {
        val person = PriorityContact(name = "Test", label = "Mom", numbers = emptyList(),
            always = false, emergency = false, modes = setOf(study.id))
        assertEquals(CallReason.TRUSTED, decideCall(study, person, Options(), emptyList(), 0).reason)
        assertEquals(CallAction.SILENCED, decideCall(sleep, person, Options(), emptyList(), 0).action)
        assertEquals(CallAction.SILENCED, decideCall(study.copy(allowTrusted = false), person, Options(), emptyList(), 0).action)
        assertEquals(CallReason.TRUSTED, decideCall(study.copy(allowTrusted = false),
            person.copy(always = true), Options(), emptyList(), 0).reason)
        assertEquals(CallReason.EMERGENCY, decideCall(sleep, person.copy(emergency = true), Options(), emptyList(), 0).reason)
    }

    fun repeatOverridePassesOnlyOncePerWindow() {
        val time = 10 * MINUTE
        val rule = Options(repeatEnabled = true, repeatTrigger = 2, repeatMinutes = 5)
        val prior = Attempt(time - MINUTE, false)
        assertEquals(CallAction.SILENCED, decideCall(sleep, null, rule, emptyList(), time).action)
        assertEquals(CallReason.REPEAT, decideCall(sleep, null, rule, listOf(prior), time).reason)
        val passed = Attempt(time, true)
        val cooldown = decideCall(sleep, null, rule, listOf(prior, passed), time + MINUTE)
        assertEquals(CallAction.SILENCED, cooldown.action)
        assertTrue(cooldown.repeated)
        val reset = decideCall(sleep, null, rule, listOf(passed, Attempt(time + 6 * MINUTE, false)), time + 7 * MINUTE)
        assertEquals(CallReason.REPEAT, reset.reason)
    }

    fun thirdCallThresholdAndDeclineAndRingPoliciesApply() {
        val time = 20 * MINUTE
        val opts = Options(repeatEnabled = true, repeatTrigger = 3, repeatMinutes = 5)
        val reject = sleep.copy(calls = CallPolicy.REJECT)
        val first = Attempt(time - MINUTE, false)
        val second = Attempt(time - 2 * MINUTE, false)
        assertEquals(CallAction.DECLINED, decideCall(reject, null, opts, listOf(first), time).action)
        assertEquals(CallReason.REPEAT, decideCall(reject, null, opts, listOf(first, second), time).reason)
        assertEquals(CallAction.DECLINED, decideCall(reject, null, opts.copy(repeatEnabled = false),
            listOf(first, second), time).action)
        assertEquals(CallAction.ALLOWED, decideCall(reject.copy(calls = CallPolicy.RING),
            null, opts, emptyList(), time).action)
    }

    fun reportAllocatesOnlyTimeWithinEachDay() {
        val record = SessionRecord(Mode.STUDY, 10 * MINUTE, 70 * MINUTE, 60 * MINUTE, true)
        assertEquals(20 * MINUTE, record.within(0, 30 * MINUTE))
        assertEquals(40 * MINUTE, record.within(30 * MINUTE, 80 * MINUTE))
        assertEquals(0L, record.within(80 * MINUTE, 90 * MINUTE))
    }

    fun templatesAndTimersUseUserSelectedDuration() {
        val sample = sleep.copy(smsTemplate = "Back in {remaining}.")
        val now = Moment(mondayNight, MINUTE, 1)
        val duration = 61 * MINUTE
        val session = Session.create(sample, SessionKind.MANUAL, now, duration)
        val preview = renderModeSms(sample, sample.name, now.wall + duration, null, duration, "Default reply.")
        assertEquals("Back in 1 hour and 1 minute.", preview)
        val decline = CallDecision(CallAction.DECLINED, CallReason.QUIET, false)
        assertEquals(preview, modeSmsReply(sample, session, decline, now, null, "Default reply."))
        assertEquals("1:01:00", countdown(61 * MINUTE))
        assertEquals("00:01", countdown(1))
        assertEquals("00:00", countdown(-1000))
        assertEquals("1h 1m", durationText(61 * MINUTE))
    }

    fun sleepReplyUsesTheRemainingTimeAtEachCall() {
        val start = Moment(mondayNight, 10 * MINUTE, 2)
        val session = Session.create(sleep, SessionKind.MANUAL, start, 180 * MINUTE)
        val decision = CallDecision(CallAction.DECLINED, CallReason.QUIET, false)
        val first = start.copy(wall = start.wall + 60 * MINUTE, elapsed = start.elapsed + 60 * MINUTE)
        val later = start.copy(wall = start.wall + 100 * MINUTE, elapsed = start.elapsed + 100 * MINUTE)
        assertEquals("I'm sleeping right now. Please try again in 2 hours.", modeSmsReply(sleep, session, decision, first, null))
        assertEquals("I'm sleeping right now. Please try again in 1 hour and 20 minutes.",
            modeSmsReply(sleep, session, decision, later, null))
    }

    fun busyReplyStopsAtManualExpiry() {
        val start = Moment(mondayNight, 10 * MINUTE, 2)
        val busy = Mode.builtIns.first { it.id == Mode.BUSY }
        val session = Session.create(busy, SessionKind.MANUAL, start, 30 * MINUTE)
        val decision = CallDecision(CallAction.DECLINED, CallReason.QUIET, false)
        val almostDone = start.copy(wall = session.endsAt - 1, elapsed = session.endElapsed - 1)
        assertEquals("I'm busy right now. Please try again in 1 minute.", modeSmsReply(busy, session, decision, almostDone, null))
        assertNull(modeSmsReply(busy, session, decision, almostDone.copy(wall = session.endsAt, elapsed = session.endElapsed), null))
    }

    fun modeRepliesFollowSilenceOrDecline() {
        val start = Moment(mondayNight, 10 * MINUTE, 2)
        val sleeping = Session.create(sleep, SessionKind.MANUAL, start, 180 * MINUTE)
        val studying = Session.create(study, SessionKind.MANUAL, start, 30 * MINUTE)
        val allowed = CallDecision(CallAction.ALLOWED, CallReason.REPEAT, true)
        val silenced = CallDecision(CallAction.SILENCED, CallReason.QUIET, false)
        assertFalse(Options().smsReplies)
        val declined = silenced.copy(action = CallAction.DECLINED)
        assertNull(modeSmsReply(sleep, sleeping, allowed, start, null))
        assertTrue(modeSmsReply(sleep, sleeping, silenced, start, null).orEmpty().isNotBlank())
        assertTrue(modeSmsReply(study, studying, silenced, start, null).orEmpty().isNotBlank())
        assertNull(modeSmsReply(sleep, sleeping.copy(kind = SessionKind.BREAK), declined, start, null))
        assertTrue(modeSmsReply(study, studying, declined, start, null).orEmpty().isNotBlank())
    }

    fun smsKeywordsMatchWholeWordsRegardlessOfCase() {
        assertEquals(ReplyCooldown.THIRTY, Options().smsCooldown)
        assertEquals(listOf("URGENT", "EMERGENCY"), Options().smsKeywords)
        assertTrue(containsEmergencyKeyword("Please answer. It’s uRgEnT!", DEFAULT_EMERGENCY_KEYWORDS))
        assertTrue(containsEmergencyKeyword("eMeRgEnCy?", DEFAULT_EMERGENCY_KEYWORDS))
        assertFalse(containsEmergencyKeyword("nonurgent status", DEFAULT_EMERGENCY_KEYWORDS))
        assertFalse(containsEmergencyKeyword("helpful announcement", listOf("HELP")))
        assertEquals(listOf("IMPORTANT", "HELP"), emergencyKeywords(" IMPORTANT, help\nHelp ".uppercase()))
        assertTrue(containsEmergencyKeyword("iMpOrTaNt!", listOf("IMPORTANT")))
        assertTrue(containsEmergencyKeyword("hElP!", listOf("HELP")))
    }

    fun smsTemplatesResolveScheduledTimeAndStandaloneFallbacks() {
        val template = "Hi {caller_name}, I'm in {mode_name}. Please call {end_time}."
        val end = Instant.parse("2026-12-03T13:00:00Z").toEpochMilli()
        assertEquals("Hi Priya, I'm in Study Mode. Please call 6:30 PM.",
            expandSmsTemplate(template, "Study Mode", end, "Priya", zone = zone, locale = java.util.Locale.US))
        assertEquals("Hi, I'm in Focus Mode. Please call later.", expandSmsTemplate(template))
        assertEquals("Please text instead.", expandSmsTemplate("{caller_name}, Please text instead."))
        assertEquals("", expandSmsTemplate("{caller_name}"))
        assertEquals("Hello {end_time}.", expandSmsTemplate("Hello {caller_name}.", callerName = "{end_time}"))
        val mode = study.copy(smsTemplate = "{mode_name} · {caller_name}")
        val now = Moment(mondayNight, MINUTE, 1)
        val session = Session.create(mode, SessionKind.SCHEDULE, now, 30 * MINUTE).copy(scheduleKey = "study")
        val declined = CallDecision(CallAction.DECLINED, CallReason.QUIET, false)
        assertEquals("Study · Priya", modeSmsReply(mode, session, declined, now, "Priya"))
    }

    fun smsTemplateStartupAndLiteralBracesAreSafe() {
        val options = Options()
        assertEquals(DEFAULT_EMERGENCY_KEYWORDS, options.smsKeywords)
        assertEquals(5, options.smsLookbackMinutes)
        assertEquals(10, options.smsBreakthroughMinutes)
        assertEquals(30, options.smsCooldown.minutes)
        assertEquals("Literal { braces } and {unknown} · Focus Mode",
            expandSmsTemplate("Literal { braces } and {unknown} · {mode_name}"))
        assertEquals("Open {caller_name", expandSmsTemplate("Open {caller_name"))
    }

    fun smsSettingsAcceptPhrasesAndExactCustomMinutes() {
        assertEquals(emptyList<String>(), emergencyKeywords(" , \n"))
        assertEquals(listOf("CALL ME", "HELP"), emergencyKeywords("CALL ME, HELP\ncall me"))
        assertTrue(containsEmergencyKeyword("Please cAlL mE!", listOf("CALL ME")))
        assertFalse(containsEmergencyKeyword("recall me when free", listOf("CALL ME")))
        assertFalse(containsEmergencyKeyword("call me", emptyList()))
        assertEquals(ReplyCooldown.SESSION, ReplyCooldown.restore("SESSION", null))
        assertEquals(ReplyCooldown.FIFTEEN, ReplyCooldown.restore("FIFTEEN", null))
        assertEquals(ReplyCooldown.HOUR, ReplyCooldown.restore("HOUR", null))
        assertEquals(37 * MINUTE, ReplyCooldown.restore("MINUTES", 37).duration)
        assertEquals(Int.MAX_VALUE.toLong() * MINUTE, ReplyCooldown.restore("MINUTES", Int.MAX_VALUE).duration)
    }

    fun sharedDefaultTemplateYieldsToAnExplicitModeReply() {
        val now = Moment(mondayNight, MINUTE, 1)
        val session = Session.create(study, SessionKind.MANUAL, now, 30 * MINUTE)
        val decline = CallDecision(CallAction.DECLINED, CallReason.QUIET, false)
        val default = "Default for {mode_name}, {caller_name}."
        assertEquals("Default for Study, Priya.", modeSmsReply(study, session, decline, now, "Priya", default))
        assertEquals("Custom reply.", modeSmsReply(study.copy(smsTemplate = "Custom reply."),
            session, decline, now, "Priya", default))
    }

    fun pagerUsesDistanceOrAnIntentionalFling() {
        assertFalse(shouldSettleToNext(-108f, 360, -330f, 30f, 800f))
        assertTrue(shouldSettleToNext(-128f, 360, 0f, 30f, 800f))
        assertTrue(shouldSettleToNext(45f, 360, 850f, 30f, 800f))
        assertFalse(shouldSettleToNext(45f, 360, -850f, 30f, 800f))
        assertFalse(shouldSettleToNext(-12f, 360, -950f, 30f, 800f))
        assertFalse(shouldSettleToNext(0f, 0, 0f, 0f, 0f))
    }

    fun perNumberHistoryDistinguishesCallStatusesAndExactDurations() {
        val outgoing = DeviceCall(null, "7000000001", mondayNight, PhoneCallType.OUTGOING, durationSeconds = 272L)
        assertEquals("Outgoing", outgoing.historyStatus)
        assertEquals("4m 32s", outgoing.historyDuration)
        assertEquals("1h 1m 2s", callLength(3662L))
        assertEquals("0s", outgoing.copy(durationSeconds = 0L).historyDuration)
        assertEquals("0s · Not connected", outgoing.copy(type = PhoneCallType.MISSED, durationSeconds = 0L).historyDuration)
        assertEquals("Declined by PeaceMode", outgoing.copy(type = PhoneCallType.BLOCKED, screened = true).historyStatus)
        assertEquals("Rejected", outgoing.copy(type = PhoneCallType.REJECTED).historyStatus)
        assertEquals("Duration unavailable", outgoing.copy(type = PhoneCallType.INCOMING, durationSeconds = null).historyDuration)
    }
}

internal fun runModelChecks(onPassed: (String) -> Unit = {}) {
    val checks = ModelChecks()
    listOf(
        checks::idleRefreshCannotStartAMode,
        checks::manualTimerUsesMonotonicClockDuringWallClockChange,
        checks::rebootRecoversDeadlineFromWallClock,
        checks::elapsedMeasurementIsClampedAtPlannedExpiry,
        checks::studyExpiryNeverStartsAnotherModeOrBreak,
        checks::upgradeEndsLegacyScheduledModeWithoutReplacement,
        checks::examRunsOnlyWithinItsSelectedDateAndTime,
        checks::weeklyClassesSkipUnselectedDays,
        checks::activeWindowsUsePriorityAndRespectDismissal,
        checks::scheduledSessionProtectsAndEndsAtItsWallClockDeadline,
        checks::delayedDeclineStartsSilentAndRespectsPriority,
        checks::scheduledPauseKeepsItsWallClockEnd,
        checks::overlappingScheduleCannotTakeOverAnOccupiedWindow,
        checks::statisticsSplitsMidnightAndGroupsLongRanges,
        checks::callControlsWorkWithEndpointAndLegacyOutputIds,
        checks::statisticsCountsADuplicateBackgroundSessionOnce,
        checks::statisticsClipsOverlapsFutureTimeAndPausedGaps,
        checks::aLocalDayWithAClockChangeUsesItsActualLength,
        checks::statisticsMatchesAnIndependentCoverageCount,
        checks::sectionSwipesRequireAnIntentionalHorizontalDrag,
        checks::aManuallyStartedBreakEndsWithoutStartingStudy,
        checks::pauseFreezesTheCountdownAcrossAnAppRestartAndReboot,
        checks::resumeKeepsTheSameSessionAndExcludesThePausedGap,
        checks::extendingAPausedModeLeavesItPausedAndKeepsElapsedHistory,
        checks::singleContactRuleMatchesAllSavedNumbersAndLeavesOtherContactsAlone,
        checks::singleContactDeclineSuppliesTheDefaultSms,
        checks::singleContactReplyUsesSavedTextAndItsOwnSwitch,
        checks::phoneSearchAcceptsNamesFormattedNumbersAndT9,
        checks::callHistoryLinksOnlyCompatibleScreenedEvents,
        checks::timerReanchorsAfterRestartWithRemainingTimeAndElapsedHistory,
        checks::contactExceptionsRespectSelectedModeAndPerModeSwitch,
        checks::repeatOverridePassesOnlyOncePerWindow,
        checks::thirdCallThresholdAndDeclineAndRingPoliciesApply,
        checks::reportAllocatesOnlyTimeWithinEachDay,
        checks::templatesAndTimersUseUserSelectedDuration,
        checks::sleepReplyUsesTheRemainingTimeAtEachCall,
        checks::busyReplyStopsAtManualExpiry,
        checks::modeRepliesFollowSilenceOrDecline,
        checks::smsKeywordsMatchWholeWordsRegardlessOfCase,
        checks::smsTemplatesResolveScheduledTimeAndStandaloneFallbacks,
        checks::smsTemplateStartupAndLiteralBracesAreSafe,
        checks::smsSettingsAcceptPhrasesAndExactCustomMinutes,
        checks::sharedDefaultTemplateYieldsToAnExplicitModeReply,
        checks::pagerUsesDistanceOrAnIntentionalFling,
        checks::perNumberHistoryDistinguishesCallStatusesAndExactDurations,
        checks::exactWakeTimeUsesTheNextOccurrence,
        checks::exactWakeTimeKeepsRingingDeadlineWhenPaused,
        checks::alarmOnlyQueuesForAnEnabledRecentModeEnd
    ).forEach { check ->
        check()
        onPassed(check.name)
    }
}

fun main() {
    var total = 0
    runModelChecks {
        println("PASS $it")
        total++
    }
    println("$total checks passed")
}

private fun assertEquals(expected: Any?, actual: Any?) {
    check(expected == actual) { "Expected $expected, got $actual" }
}
private fun assertTrue(value: Boolean) = check(value) { "Expected true" }
private fun assertFalse(value: Boolean) = check(!value) { "Expected false" }
private fun assertNull(value: Any?) = check(value == null) { "Expected null, got $value" }
