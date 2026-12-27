package app.peacemode

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

internal fun KeyEvent.volumePress(): VolumePress? = when (keyCode) {
    KeyEvent.KEYCODE_VOLUME_UP -> VolumePress.UP
    KeyEvent.KEYCODE_VOLUME_DOWN -> VolumePress.DOWN
    else -> null
}

class HardwareKeyService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val matcher = VolumeMatcher()
    private var plan = Plan()

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
        PeaceEngine.get(this).refresh()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (recording || event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        val key = event.volumePress()
        if (key == null) {
            matcher.reset()
            return false
        }
        val current = plan
        val match = matcher.press(key, event.eventTime, current.focus, current.unknown)
        if (match != null) main.post {
            if (connected !== this || recording || plan != current) return@post
            val engine = PeaceEngine.get(this)
            when (match) {
                ShortcutSlot.FOCUS -> current.session?.let { engine.runFocusShortcut(it, FocusGesture.VOLUME) }
                ShortcutSlot.UNKNOWN -> engine.toggleUnknownProtection(requireShortcut = true)?.let {
                    showUnknownProtectionFeedback(this, it)
                }
            }
        }
        return false
    }

    private fun applyPlan(next: Plan) {
        if (next != plan) {
            plan = next
            matcher.reset()
        }
        platformOr("Cannot update Android's key filter", Unit) {
            val info = serviceInfo ?: return@platformOr
            val flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            val listen = !recording && (plan.focus.isNotEmpty() || plan.unknown.isNotEmpty())
            val flags = if (listen) info.flags or flag else info.flags and flag.inv()
            if (flags != info.flags) {
                info.flags = flags
                serviceInfo = info
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() { matcher.reset() }
    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) connected = null
        matcher.reset()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private data class Plan(
        val session: String? = null, val focus: List<VolumePress> = emptyList(), val unknown: List<VolumePress> = emptyList()
    )

    companion object {
        @Volatile private var connected: HardwareKeyService? = null
        internal var recording = false
            private set

        internal fun allowed(context: Context): Boolean {
            val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
            val component = ComponentName(context, HardwareKeyService::class.java)
            return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                val service = it.resolveInfo.serviceInfo
                ComponentName(service.packageName, service.name) == component
            }
        }

        internal fun setRecording(active: Boolean) {
            recording = active
            connected?.let {
                it.matcher.reset()
                it.applyPlan(it.plan)
            }
        }

        internal fun update(settings: HardwareShortcuts, session: String?) {
            val service = connected ?: return
            val focus = settings.focusSequence.takeIf {
                session != null && settings.focusEnabled && settings.focusGesture == FocusGesture.VOLUME
            }.orEmpty()
            val unknown = settings.unknownSequence.takeIf { settings.unknownEnabled }.orEmpty()
            val plan = Plan(session.takeIf { focus.isNotEmpty() }, focus, unknown)
            service.main.post { if (connected === service) service.applyPlan(plan) }
        }
    }
}

class UnknownProtectionTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    private fun updateTile() {
        val enabled = PeaceEngine.get(this).store.options.unknownProtection
        qsTile?.apply {
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = if (enabled) "On" else "Off"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val enabled = PeaceEngine.get(this).toggleUnknownProtection() ?: return
        showUnknownProtectionFeedback(this, enabled)
        updateTile()
    }
}
