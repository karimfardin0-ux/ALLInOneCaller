package app.peacemode

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class PeaceAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var connected = false
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!connected || event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return
        platformOr("Cannot inspect prepared WhatsApp draft", Unit) {
            val engine = PeaceEngine.get(this)
            val store = engine.store
            val request = store.pendingWhatsAppReply() ?: return@platformOr
            if (request.targetPackage != pkg) return@platformOr
            val root = rootInActiveWindow ?: return@platformOr
            if (root.packageName?.toString() != pkg || root.windowId != event.windowId) return@platformOr
            fun visible(id: String) = root.findAccessibilityNodeInfosByViewId("$pkg:id/$id")
                .singleOrNull { it.isVisibleToUser && it.packageName?.toString() == pkg && it.windowId == root.windowId }
            val draft = visible("entry") ?: return@platformOr
            if (!draft.isEditable || draft.text?.toString() != request.message) return@platformOr
            val title = visible("conversation_contact_name")?.text?.toString() ?: return@platformOr
            val verified = smsPhoneNumber(title)?.let { PhoneIdentity(this).matches(it, request.number) }
                ?: (request.name?.isNotBlank() == true && request.name == title)
            if (!verified) return@platformOr
            val send = visible("send")?.takeIf { it.isEnabled && it.isClickable } ?: return@platformOr
            val live = engine.active()
            if (!validWhatsAppSession(live, engine.now(), store.autoReplyWhatsApp, request.sessionId) ||
                live?.modeId != request.modeId) {
                store.clearPendingWhatsAppReply(request)
                return@platformOr
            }
            // Consume before clicking. A reentrant content event cannot trigger a second tap.
            if (!store.consumeWhatsApp(request)) return@platformOr
            val clicked = platformOr("Cannot send WhatsApp draft", false) {
                send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            if (clicked) store.recordWhatsAppReply(request.number, request.name, request.message,
                System.currentTimeMillis(), request.callId, "call")
            else store.releaseWhatsAppReply(request.number, request.createdAt)
        }
    }

    override fun onInterrupt() {
        platformOr("Cannot cancel WhatsApp dispatch", Unit) { PeaceEngine.get(this).store.clearPendingWhatsAppReply() }
    }

    override fun onDestroy() {
        connected = false
        onInterrupt()
        super.onDestroy()
    }
}
