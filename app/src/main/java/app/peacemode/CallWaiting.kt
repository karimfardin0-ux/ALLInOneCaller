package app.peacemode

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler

internal data class WaitingLine(val id: String, val name: String, val canHold: Boolean, val busy: Boolean)
internal enum class WaitingStep { WAIT, ANSWER, CANCEL, RESUME }

// A second call is answered only after Telecom confirms the requested transition.
internal fun waitingStep(endFirst: Boolean, stillRinging: Boolean, firstGone: Boolean,
                         firstHeld: Boolean, anotherActive: Boolean, submitted: Boolean = false): WaitingStep = when {
    anotherActive -> WaitingStep.CANCEL
    !stillRinging && (endFirst || firstGone) -> WaitingStep.CANCEL
    // The remote caller can disappear before our hold request completes.
    !stillRinging && firstHeld -> WaitingStep.RESUME
    !stillRinging || submitted -> WaitingStep.WAIT
    firstGone || (!endFirst && firstHeld) -> WaitingStep.ANSWER
    else -> WaitingStep.WAIT
}

internal class WaitingTone(private val handler: Handler) {
    private var owner: String? = null
    private var tone: ToneGenerator? = null
    private val repeat = object : Runnable {
        override fun run() {
            if (owner == null) return
            platformOr("Call waiting tone unavailable", Unit) {
                val source = tone ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, 18).also { tone = it }
                source.startTone(ToneGenerator.TONE_SUP_CALL_WAITING, 350)
                Unit
            }
            handler.postDelayed(this, 9_000L)
        }
    }
    fun update(id: String?) {
        if (id == owner) return
        handler.removeCallbacks(repeat)
        owner = id
        if (id == null) {
            platformOr("Cannot release waiting tone", Unit) { tone?.release(); Unit }
            tone = null
        } else repeat.run()
    }
}
