package app.peacemode

import android.Manifest
import android.app.AlarmManager
import android.app.AutomaticZenRule
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.service.notification.Condition
import android.service.notification.ZenPolicy
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

internal data class PlatformStatus(
    val notificationAccess: Boolean,
    val dndAccess: Boolean,
    val dndRuleEnabled: Boolean,
    val dndRuleRunning: Boolean?,
    val screeningAvailable: Boolean,
    val screeningEnabled: Boolean,
    val contacts: Boolean,
    val exact: Boolean
)

internal inline fun <T> platformOr(description: String, fallback: T, action: () -> T): T =
    try {
        action()
    } catch (error: RuntimeException) {
        Log.w(PeacePlatform.TAG, description, error)
        fallback
    }

internal class PeacePlatform(private val context: Context, private val store: PeaceStore) {
    private val alarms: AlarmManager? =
        platformOr("Alarm service unavailable", null) { context.getSystemService(AlarmManager::class.java) }
    private val notifications: NotificationManager? =
        platformOr("Notification service unavailable", null) { context.getSystemService(NotificationManager::class.java) }
    private val roleManager: RoleManager? by lazy {
        platformOr("Role service unavailable", null) { context.getSystemService(RoleManager::class.java) }
    }
    private val conditionId = Uri.parse("condition://${context.packageName}/protection")
    private data class DndState(val session: String?, val ruleId: String?)
    private var lastDnd: DndState? = null
    private val dndHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastAlarm: Pair<Long?, Boolean>? = null
    private var lastNotification: StatusNotification? = null
    fun status(): PlatformStatus {
        val access = platformOr("Cannot read Do Not Disturb access", false) {
            notifications?.isNotificationPolicyAccessGranted == true
        }
        val id = store.zenId
        val rule = if (access && id != null) {
            platformOr("Cannot read PeaceMode DND rule", null) { notifications?.getAutomaticZenRule(id) }
        } else null
        val running = if (id != null && rule != null && Build.VERSION.SDK_INT >= 35) {
            platformOr<Boolean?>("Cannot read PeaceMode DND state", null) {
                notifications?.getAutomaticZenRuleState(id) == Condition.STATE_TRUE
            }
        } else null
        val canScreen = platformOr("Cannot read call screening availability", false) {
            roleManager?.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) == true
        }
        val screeningEnabled = canScreen && platformOr("Cannot read call screening role", false) {
            roleManager?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        }
        val canNotify = platformOr("Cannot read notification access", false) {
            notifications?.let { manager ->
                manager.areNotificationsEnabled() &&
                    manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
            } == true
        }
        return PlatformStatus(
            canNotify, access, rule?.isEnabled ?: true, running, canScreen, screeningEnabled,
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED,
            alarms?.let(::canUseExactAlarm) == true
        )
    }

    fun sync(session: Session?, mode: Mode?, sessionEnd: Long?, wakeAt: Long?, force: Boolean) {
        platformOr("Cannot update mode alarm", false) { updateAlarm(wakeAt, force) }
        val quietSession = session?.takeIf { it.isProtecting && mode?.quiet == true && mode.id == it.modeId }
        updateDnd(quietSession?.id, force)
        platformOr("Cannot update session notification", Unit) { updateNotification(session, sessionEnd, force) }
    }

    private fun canUseExactAlarm(manager: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < 31 || platformOr("Cannot read exact alarm access", false) { manager.canScheduleExactAlarms() }

    private fun updateAlarm(at: Long?, force: Boolean): Boolean {
        val manager = alarms ?: return false
        val exact = canUseExactAlarm(manager)
        if (!force && lastAlarm == (at to exact)) return true
        lastAlarm = null
        val primary = action(ACTION_WAKE, 10)
        val backup = action(ACTION_WAKE, 11)
        manager.cancel(primary)
        manager.cancel(backup)
        if (at != null) {
            // The independent inexact alarm survives exact-alarm access revocation.
            val trigger = at.coerceAtLeast(System.currentTimeMillis() + 100L)
            var precise = false
            if (exact) {
                try {
                    manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, primary)
                    precise = true
                } catch (_: RuntimeException) {
                    Log.w(TAG, "Exact alarm access changed")
                }
            }
            val backupReady = platformOr("Cannot set backup session alarm", false) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger + if (precise) 2 * MINUTE else 0L, backup)
                true
            }
            if (!precise && !backupReady) return false
        }
        lastAlarm = at to exact
        return true
    }

    @Synchronized
    private fun updateDnd(sessionId: String?, force: Boolean) {
        val manager = notifications ?: return
        try {
            if (!manager.isNotificationPolicyAccessGranted) {
                lastDnd = null
                return
            }
            if (!force && lastDnd != null && lastDnd?.session == sessionId) return
            lastDnd = null
            val saved = store.zenId
            if (sessionId == null) {
                val cleared = platformOr("Cannot clear PeaceMode rule", false) {
                    // Also recover a rule whose ID was not persisted before process death.
                    val ids = platformOr("Cannot enumerate DND rules", emptySet<String>()) {
                        manager.automaticZenRules.filterValues { it.conditionId == conditionId }.keys
                    }.toMutableSet()
                    if (saved != null && saved !in ids && manager.getAutomaticZenRule(saved)?.conditionId == conditionId) {
                        ids.add(saved)
                    }
                    for (id in ids) manager.setAutomaticZenRuleState(id,
                        Condition(conditionId, "PeaceMode", Condition.STATE_FALSE))
                    true
                }
                releaseFilter(manager)
                if (cleared) lastDnd = DndState(null, null)
                return
            }

            // Use a single scoped policy on API 29–35. Only notification sounds
            // belong to DND. Telecom decides which individual calls may ring.
            releaseFilter(manager) // also clears an implicit rule left by an older build
            val wasOpen = manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL
            val activeId = platformOr<String?>("Cannot apply PeaceMode rule", null) {
                val id = saved?.takeIf { manager.getAutomaticZenRule(it)?.conditionId == conditionId }
                    ?: manager.automaticZenRules.entries.firstOrNull { it.value.conditionId == conditionId }?.key
                    ?: manager.addAutomaticZenRule(makeRule())
                store.zenId = id
                val rule = manager.getAutomaticZenRule(id) ?: return@platformOr null
                if (!rule.isEnabled) return
                if (!allowsTelecomCalls(rule)) {
                    rule.zenPolicy = callFriendlyPolicy(rule.zenPolicy)
                    rule.interruptionFilter = NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    if (!manager.updateAutomaticZenRule(id, rule) ||
                        !allowsTelecomCalls(manager.getAutomaticZenRule(id))) {
                        manager.setAutomaticZenRuleState(id, Condition(conditionId, "PeaceMode", Condition.STATE_FALSE))
                        return@platformOr null
                    }
                }
                manager.setAutomaticZenRuleState(id, Condition(conditionId, "PeaceMode", Condition.STATE_TRUE))
                id
            }
            if (activeId == null && !enableCallFriendlyFallback(manager)) return
            val state = DndState(sessionId, activeId)
            lastDnd = state
            // Some phones accept the requested policy but apply their own, more
            // restrictive call filter. Check the effective result after propagation.
            if (wasOpen) dndHandler.postDelayed({ verifyCalls(manager, state) }, 600L)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Unable to update PeaceMode DND rule", error)
            lastDnd = null
        }
    }

    @Synchronized
    private fun verifyCalls(manager: NotificationManager, state: DndState) {
        if (lastDnd !== state) return
        platformOr("Cannot check the active notification policy", Unit) {
            if (!manager.isNotificationPolicyAccessGranted ||
                manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) return@platformOr
            val effective = manager.consolidatedNotificationPolicy
            if (manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_PRIORITY &&
                policyAllowsCalls(effective.priorityCategories, effective.priorityCallSenders)) return@platformOr

            // Remove only our contribution. Leave any independent user rule alone.
            val id = state.ruleId
            if (id != null && manager.getAutomaticZenRule(id)?.conditionId == conditionId) {
                manager.setAutomaticZenRuleState(id, Condition(conditionId, "PeaceMode", Condition.STATE_FALSE))
            } else if (id == null) releaseFilter(manager)
            Log.w(TAG, "Notification quieting suspended because Android also muted calls")
        }
    }

    private fun allowsTelecomCalls(rule: AutomaticZenRule?): Boolean {
        val policy = rule?.zenPolicy ?: return false
        return rule.interruptionFilter == NotificationManager.INTERRUPTION_FILTER_PRIORITY &&
            policy.priorityCategoryCalls == ZenPolicy.STATE_ALLOW &&
            policy.priorityCallSenders == ZenPolicy.PEOPLE_TYPE_ANYONE
    }

    private fun enableCallFriendlyFallback(manager: NotificationManager): Boolean {
        val before = manager.currentInterruptionFilter
        if (before != NotificationManager.INTERRUPTION_FILTER_ALL) return false
        if (Build.VERSION.SDK_INT >= 35) {
            // On target 35 this policy belongs to PeaceMode's implicit rule.
            val categories = NotificationManager.Policy.PRIORITY_CATEGORY_CALLS or
                NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS or NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA
            manager.setNotificationPolicy(NotificationManager.Policy(categories,
                NotificationManager.Policy.PRIORITY_SENDERS_ANY, NotificationManager.Policy.PRIORITY_SENDERS_ANY))
        }
        // Older phones use the global priority policy. Never turn it on if it
        // would silence an exception, and never rewrite the user's policy.
        val policy = manager.notificationPolicy
        if (!policyAllowsCalls(policy.priorityCategories, policy.priorityCallSenders)) return false
        store.ownedFilter = before
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        return true
    }

    private fun releaseFilter(manager: NotificationManager) {
        val previous = store.ownedFilter ?: return
        if (Build.VERSION.SDK_INT >= 35 ||
            manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_PRIORITY) {
            manager.setInterruptionFilter(previous)
        }
        store.ownedFilter = null
    }

    private fun makeRule(): AutomaticZenRule {
        val config = ComponentName(context, MainActivity::class.java)
        val policy = callFriendlyPolicy()
        return if (Build.VERSION.SDK_INT >= 35) {
            AutomaticZenRule.Builder("PeaceMode", conditionId).setConfigurationActivity(config)
                .setType(AutomaticZenRule.TYPE_OTHER).setIconResId(R.drawable.ic_status)
                .setZenPolicy(policy).setEnabled(true)
                .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY).build()
        } else {
            @Suppress("DEPRECATION")
            AutomaticZenRule("PeaceMode", null, config, conditionId, policy,
                NotificationManager.INTERRUPTION_FILTER_PRIORITY, true)
        }
    }

    private fun callFriendlyPolicy(current: ZenPolicy? = null): ZenPolicy {
        val builder = ZenPolicy.Builder().allowCalls(ZenPolicy.PEOPLE_TYPE_ANYONE)
        if (current == null) {
            return builder.disallowAllSounds().allowCalls(ZenPolicy.PEOPLE_TYPE_ANYONE)
                .allowAlarms(true).allowMedia(true).showAllVisualEffects().build()
        }
        fun preserve(state: Int, apply: (Boolean) -> ZenPolicy.Builder) {
            if (state != ZenPolicy.STATE_UNSET) apply(state == ZenPolicy.STATE_ALLOW)
        }
        builder.allowMessages(current.priorityMessageSenders)
        preserve(current.priorityCategoryAlarms, builder::allowAlarms)
        preserve(current.priorityCategoryMedia, builder::allowMedia)
        preserve(current.priorityCategorySystem, builder::allowSystem)
        preserve(current.priorityCategoryReminders, builder::allowReminders)
        preserve(current.priorityCategoryEvents, builder::allowEvents)
        preserve(current.priorityCategoryRepeatCallers, builder::allowRepeatCallers)
        preserve(current.visualEffectFullScreenIntent, builder::showFullScreenIntent)
        preserve(current.visualEffectLights, builder::showLights)
        preserve(current.visualEffectPeek, builder::showPeeking)
        preserve(current.visualEffectStatusBar, builder::showStatusBarIcons)
        preserve(current.visualEffectBadge, builder::showBadges)
        preserve(current.visualEffectAmbient, builder::showInAmbientDisplay)
        preserve(current.visualEffectNotificationList, builder::showInNotificationList)
        if (Build.VERSION.SDK_INT >= 30) builder.allowConversations(current.priorityConversationSenders)
        if (Build.VERSION.SDK_INT >= 35) preserve(current.priorityChannelsAllowed, builder::allowPriorityChannels)
        return builder.build()
    }

    private fun updateNotification(session: Session?, end: Long?, force: Boolean) {
        val manager = notifications ?: return
        val lock = store.options.lockScreen
        val next = session?.let { StatusNotification(it.id, it.modeName, it.kind, end, it.pausedRemaining, lock) }
        if (!force && next == lastNotification) return
        if (next == null) {
            manager.cancel(STATUS_ID)
            lastNotification = null
            return
        }
        val channel = NotificationChannel(CHANNEL, "Active protection", NotificationManager.IMPORTANCE_LOW)
        channel.description = "Countdown and controls for the active PeaceMode session"
        channel.setSound(null, null)
        manager.createNotificationChannel(channel)
        if (!manager.areNotificationsEnabled()) {
            lastNotification = next
            return
        }
        val name = if (session.kind == SessionKind.BREAK) "Study break" else session.modeName
        val title = if (session.isPaused) "$name paused" else "$name is active"
        val content = next.pausedRemaining?.let { "${durationText(it)} remaining" } ?: "Time remaining"
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle(title)
            .setContentText(content)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(next.end != null)
            .setVisibility(if (lock) Notification.VISIBILITY_PUBLIC else Notification.VISIBILITY_SECRET)
            .setContentIntent(activityIntent(context, 20))
            .addAction(Notification.Action.Builder(null, "End", action(ACTION_END, 21, session.id)).build())
        if (next.end != null) {
            builder.setWhen(next.end).setUsesChronometer(true).setChronometerCountDown(true)
            if (!session.isScheduled) {
                builder.addAction(Notification.Action.Builder(null, "+10 min", action(ACTION_EXTEND, 22, session.id)).build())
            }
        } else {
            builder.addAction(Notification.Action.Builder(null, "Resume", action(ACTION_RESUME, 24, session.id)).build())
        }
        builder.addAction(Notification.Action.Builder(null, "Switch", activityIntent(context, 23, choose = true)).build())
        manager.notify(STATUS_ID, builder.build())
        lastNotification = next
    }

    private fun action(action: String, request: Int, session: String? = null): PendingIntent {
        val intent = Intent(context, ActionReceiver::class.java).setAction(action)
        if (session != null) intent.setData(Uri.parse("peace-session:$session")).putExtra(EXTRA_SESSION, session)
        return PendingIntent.getBroadcast(context, request, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private data class StatusNotification(
        val session: String, val name: String, val kind: SessionKind, val end: Long?,
        val pausedRemaining: Long?, val lock: Boolean
    )

    companion object {
        const val TAG = "PeaceMode"
        const val ACTION_WAKE = "app.peacemode.WAKE"
        const val ACTION_END = "app.peacemode.END"
        const val ACTION_EXTEND = "app.peacemode.EXTEND"
        const val ACTION_RESUME = "app.peacemode.RESUME"
        const val EXTRA_SESSION = "session"
        const val EXTRA_CHOOSE = "choose_mode"
        const val CHANNEL = "protection"
        const val STATUS_ID = 100

        fun activityIntent(context: Context, request: Int, choose: Boolean = false): PendingIntent =
            PendingIntent.getActivity(context, request,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(EXTRA_CHOOSE, choose),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val engine = PeaceEngine.get(context)
        val id = intent.getStringExtra(PeacePlatform.EXTRA_SESSION)
        when (intent.action) {
            PeacePlatform.ACTION_WAKE -> engine.refresh(force = true)
            PeacePlatform.ACTION_END -> if (id != null) engine.stop(id)
            PeacePlatform.ACTION_EXTEND -> if (id != null) engine.extend(id)
            PeacePlatform.ACTION_RESUME -> if (id != null) engine.setPaused(id, false)
        }
    }
}

class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val engine = PeaceEngine.get(context)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED)
            platformOr("Cannot restore mode-end alarms", Unit) { engine.store.modeAlarms.restoreAfterBoot() }
        engine.refresh(force = true)
        platformOr("Cannot restore Clock timer", Unit) { ClockTimerAlarm.restore(context) }
        platformOr("Cannot restore scheduled SMS", Unit) { ScheduledSms.rearm(engine) }
    }
}

class PeaceTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        val engine = PeaceEngine.get(this)
        val session = engine.refresh()
        if (session?.isPaused == true) {
            engine.setPaused(session.id, false)
        } else if (session != null) {
            engine.stop(session.id)
        } else {
            engine.store.quickMode()?.let { mode ->
                engine.start(mode.id, mode.minutes, wakeTime = mode.wakeTime)
            }
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val engine = PeaceEngine.get(this)
        val active = engine.refresh()
        val quick = engine.store.quickMode()
        tile.state = when {
            active == null && quick == null -> Tile.STATE_UNAVAILABLE
            active == null || active.isPaused -> Tile.STATE_INACTIVE
            else -> Tile.STATE_ACTIVE
        }
        tile.subtitle = when {
            active == null -> quick?.let { "Start ${it.name}" } ?: "Create a mode in Focus"
            active.isPaused -> "Resume ${if (active.kind == SessionKind.BREAK) "study break" else active.modeName}"
            active.kind == SessionKind.BREAK -> "Study break"
            else -> active.modeName
        }
        tile.updateTile()
    }
}

internal fun policyAllowsCalls(categories: Int, senders: Int): Boolean =
    categories and NotificationManager.Policy.PRIORITY_CATEGORY_CALLS != 0 &&
        senders == NotificationManager.Policy.PRIORITY_SENDERS_ANY
