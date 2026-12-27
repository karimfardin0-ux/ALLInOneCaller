package app.peacemode

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.time.LocalTime
import java.time.ZoneId

internal class PeaceEngine private constructor(val context: Context) {
    val store = PeaceStore(context)
    private val platform = PeacePlatform(context, store)
    private val modeEndScheduler = ModeEndScheduler(context, store.modeAlarms)
    private val bootCount = platformOr("Cannot read boot count", -1) {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }

    fun now() = Moment(System.currentTimeMillis(), SystemClock.elapsedRealtime(), bootCount)
    fun status() = platform.status()
    fun active() = store.active()

    // Read a manual or scheduled session together with its own current preferences.
    @Synchronized
    fun callMode(): Pair<Session, Mode>? {
        val session = refresh()?.takeIf { it.isProtecting && it.remaining(now()) > 0L } ?: return null
        val mode = store.modes().firstOrNull { it.id == session.modeId } ?: return null
        return session to mode
    }

    @Synchronized
    fun statisticsInput(range: StatisticsRange): StatisticsInput {
        val time = now()
        val history = store.sessions(range.from)
        val current = store.active()?.takeIf { it.kind == SessionKind.MANUAL || it.isScheduled }
            ?.history(time, completed = false)
            ?.takeIf { it.duration > 0 }
        return StatisticsInput(history, current, time.wall,
            store.callCounts(range.from, minOf(range.until, time.wall)))
    }

    @Synchronized
    fun refresh(force: Boolean = false): Session? {
        val time = now()
        val previous = store.active()
        val current = reconcile(time)
        val schedules = schedulesAt(time)
        val overlaps = schedules.overlaps(current ?: previous, time)
        store.dismissSchedules(overlaps)
        val available = schedules.active - overlaps.toSet()
        val session = when {
            current?.isScheduled == true -> available.firstOrNull { it.key == current.scheduleKey }
                ?.let { current.copy(endsAt = it.endsAt) }
            current != null -> current
            else -> available.firstOrNull()?.let {
                store.dismissSchedules(available.drop(1))
                Session.create(it.mode, SessionKind.SCHEDULE, time, it.endsAt - time.wall).copy(scheduleKey = it.key)
            }
        }
        if (session != current) {
            if (session?.id == current?.id) store.transition(session)
            else store.transition(session, current, time)
        }
        sync(session, time, force, schedules.nextStart)
        return session
    }

    @Synchronized
    fun start(modeId: String, minutes: Int, asBreak: Boolean = false, wakeTime: LocalTime? = null): Session? {
        val mode = store.modes().firstOrNull { it.id == modeId } ?: return null
        val time = now()
        val old = reconcile(time)
        // Session cooldowns use the session ID. Timed cooldowns survive mode changes.
        val schedules = schedulesAt(time)
        store.dismissSchedules(schedules.active)
        val fixedEnd = if (asBreak) null else wakeTime?.let { nextModeEnd(it, time.wall, ZoneId.systemDefault()) }
        val length = fixedEnd?.minus(time.wall) ?: (minutes.coerceIn(1, MAX_DURATION) * MINUTE)
        val next = Session.create(mode, if (asBreak) SessionKind.BREAK else SessionKind.MANUAL, time, length)
            .copy(exactEnd = fixedEnd != null)
        store.transition(next, old, time)
        sync(next, time, nextStart = schedules.nextStart)
        return next
    }

    @Synchronized
    fun stop(expected: String? = null) {
        val time = now()
        val old = reconcile(time)
        if (old != null && (expected == null || expected == old.id)) {
            endSession(old, time)
        }
        refresh()
    }

    private fun endSession(current: Session, time: Moment) {
        store.dismissSchedules(schedulesAt(time).active)
        store.transition(null, current, time)
    }

    @Synchronized
    fun setPaused(expected: String, paused: Boolean) {
        val time = now()
        val current = reconcile(time)
        val next = current?.takeIf { it.id == expected }?.let {
            if (paused) it.pause(time) else it.resume(time)
        } ?: current
        if (next != current) store.transition(next)
        refresh()
    }

    @Synchronized
    fun extend(expected: String, minutes: Int = 10) {
        val time = now()
        val current = reconcile(time)
        val next = current?.takeIf { it.id == expected && !it.isScheduled }?.extend(time, minutes * MINUTE) ?: current
        if (next != current) store.transition(next)
        refresh()
    }

    @Synchronized
    fun saveMode(mode: Mode) {
        val modes = store.modes()
        val previous = modes.firstOrNull { it.id == mode.id }?.schedule
        if (mode.schedule == null || (mode.schedule.enabled && previous?.enabled != true)) {
            store.clearScheduleDismissal(mode.id)
        }
        store.setModes(modes.filterNot { it.id == mode.id } + mode)
        val current = store.active()
        if (current?.modeId == mode.id && current.modeName != mode.name) {
            store.transition(current.copy(modeName = mode.name))
        }
        refresh(force = current?.modeId == mode.id)
    }

    @Synchronized
    fun deleteMode(id: String) {
        val modes = store.modes()
        if (modes.none { it.id == id }) return
        store.active()?.takeIf { it.modeId == id }?.let { current ->
            val time = now()
            endSession(current, time)
            // Release our interruption policy while the mode still exists.
            sync(null, time, force = true)
        }
        store.setModes(modes.filterNot { it.id == id }, deletedId = id)
        store.modeAlarms.idsForMode(id).forEach { alarmId ->
            finishModeAlarm(context, alarmId, snooze = false)
        }
        refresh()
    }

    @Synchronized
    fun saveOptions(options: Options) {
        val previous = store.options
        if (previous.smsEmergency && !options.smsEmergency) store.clearSmsEmergencies()
        if (previous.unknownProtection && !options.unknownProtection && options.smsCooldown == ReplyCooldown.SESSION) {
            store.resetReplyCooldowns(IncomingRules.UNKNOWN_SCOPE)
        }
        store.options = options
        refresh(force = true)
    }

    @Synchronized
    fun saveContactRule(rule: ContactRule) = store.saveContactRule(rule)

    @Synchronized
    fun saveShortcuts(configuration: HardwareShortcuts) {
        store.shortcuts = configuration
        refresh(force = true)
    }

    @Synchronized
    fun runFocusShortcut(expected: String, gesture: FocusGesture) {
        val configuration = store.shortcuts
        if (!configuration.focusEnabled || configuration.focusGesture != gesture) return
        val current = active()?.takeIf { it.id == expected && it.isProtecting && it.remaining(now()) > 0L } ?: return
        when (configuration.focusExit) {
            FocusExit.PAUSE -> setPaused(current.id, true)
            FocusExit.END -> stop(current.id)
        }
    }

    @Synchronized
    fun toggleUnknownProtection(requireShortcut: Boolean = false): Boolean? {
        if (requireShortcut && !store.shortcuts.unknownEnabled) return null
        val options = store.options
        val enabled = !options.unknownProtection
        saveOptions(options.copy(unknownProtection = enabled))
        return enabled
    }

    private fun reconcile(time: Moment): Session? {
        val current = store.active() ?: return null
        val mode = store.modes().firstOrNull { it.id == current.modeId }
        val transition = advanceSession(current, mode != null, time)
        if (transition.active != current || transition.finished != null) {
            val alarm = if (transition.completed) modeAlarmAtEnd(transition.finished, mode?.alarm, time) else null
            store.transition(transition.active, transition.finished, time, transition.completed, alarm)
        }
        return transition.active
    }

    private fun schedulesAt(time: Moment): ScheduleState {
        val modes = store.modes().filter { it.schedule?.enabled == true }
        val dismissed = modes.mapNotNull { store.dismissedSchedule(it.id) }.toSet()
        return scheduleState(modes, time.wall, ZoneId.systemDefault(), dismissed)
    }

    private fun sync(session: Session?, time: Moment, force: Boolean = false, nextStart: Long? = null) {
        val mode = session?.let { current ->
            store.modes().firstOrNull { it.id == current.modeId }
        }
        val end = session?.takeUnless { it.isPaused && !it.isWallTimed }?.expectedEnd(time)
        val wakeAt = listOfNotNull(end, nextStart).minOrNull()
        platformOr("Cannot sync protection", Unit) { platform.sync(session, mode, end, wakeAt, force) }
        platformOr("Cannot sync wake alarm", Unit) { modeEndScheduler.sync(session, mode, time, force) }
        val runningId = session?.takeIf { it.isProtecting && it.remaining(time) > 0L }?.id
        platformOr("Cannot clear expired WhatsApp dispatch", Unit) {
            store.pendingWhatsAppReply()?.takeIf { it.sessionId != runningId }?.let(store::clearPendingWhatsAppReply)
        }
        platformOr("Cannot sync shortcuts", Unit) {
            val hardware = store.shortcuts
            HardwareKeyService.update(hardware, runningId)
            ShakeShortcutService.sync(context, hardware, runningId, force)
        }
    }

    @Synchronized
    fun claimModeAlarm(): ModeAlarm? {
        val session = refresh()
        val time = now()
        val alarm = store.modeAlarms.claim(time.wall)
        val mode = store.modes().firstOrNull { it.id == session?.modeId }
        modeEndScheduler.sync(session, mode, time, force = true)
        return alarm
    }

    @Synchronized
    fun finishModeAlarm(id: String, snooze: Boolean): Boolean {
        val changed = store.modeAlarms.finish(id, if (snooze) now().wall + SNOOZE_TIME else null)
        if (changed) refresh(force = true)
        return changed
    }

    companion object {
        @Volatile private var instance: PeaceEngine? = null
        fun get(context: Context): PeaceEngine = instance ?: synchronized(this) {
            instance ?: PeaceEngine(context.applicationContext).also { instance = it }
        }

    }
}
