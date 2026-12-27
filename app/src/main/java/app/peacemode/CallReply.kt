package app.peacemode

import android.telecom.DisconnectCause

internal data class CallReply(val number: String, val message: String, val sim: Int)

// One per Telecom call. Both DISCONNECTED and onCallRemoved can report the same
// rejection. A remote hangup, timeout or answer must never send the draft.
internal class PendingCallReply {
    private var pending: CallReply? = null

    fun stage(reply: CallReply): Boolean {
        if (pending != null || reply.message.isBlank() || reply.message.length > MODE_SMS_LIMIT ||
            !usableSmsId(reply.sim)) return false
        pending = reply
        return true
    }

    fun clear(): Boolean {
        val existed = pending != null
        pending = null
        return existed
    }

    fun finish(cause: Int?, currentNumber: String?, skipped: () -> Unit): CallReply? {
        val reply = pending ?: return null
        clear()
        if ((cause == DisconnectCause.REJECTED || cause == DisconnectCause.LOCAL) &&
            (currentNumber == null || currentNumber == reply.number)) return reply
        skipped()
        return null
    }
}
