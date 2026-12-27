package app.peacemode

internal enum class AutoRecordScope(val title: String) {
    OFF("Off"), ALL("All calls"), UNKNOWN("Unknown numbers only");

    // A denied or failed contact lookup is not evidence of an unsaved number.
    fun allows(saved: Boolean?, conference: Boolean) =
        this == ALL || (this == UNKNOWN && !conference && saved == false)
}

/** Per Telecom ID. Repeated details callbacks must not undo a user's Stop. */
internal class CallRecordingPlan {
    private var attempted = false
    private var resumeManual = false

    fun manualStop() {
        attempted = true
        resumeManual = false
    }

    fun onHeld(automatic: Boolean) {
        attempted = false
        resumeManual = !automatic
    }

    fun onActive(scope: AutoRecordScope, saved: Boolean?, conference: Boolean, voiceNoteBusy: Boolean): Boolean {
        if (attempted) return false
        if (!resumeManual && scope == AutoRecordScope.UNKNOWN && saved == null && !conference) return false
        attempted = true
        val start = resumeManual || scope.allows(saved, conference)
        resumeManual = false
        return start && !voiceNoteBusy
    }

    val manualPending get() = resumeManual
}

internal enum class MergeAction { NONE, JOIN_PAIR, MERGE_CONFERENCE }
internal enum class SwapAction { NONE, RESUME_HELD, SWAP_CONFERENCE }

internal data class MultiCallControls(
    val add: Boolean = false, val merge: MergeAction = MergeAction.NONE,
    val swap: SwapAction = SwapAction.NONE, val otherId: String? = null,
    val conference: Boolean = false, val participants: Int = 0
) {
    val showPair get() = otherId != null || merge != MergeAction.NONE || swap != SwapAction.NONE
}

internal fun multiCallControls(
    active: Boolean, canAdd: Boolean, hold: Boolean, otherId: String?,
    conferenceable: Boolean, canMerge: Boolean, canSwap: Boolean,
    conference: Boolean, participants: Int, canResume: Boolean = true
): MultiCallControls {
    val pair = active && otherId != null
    val merge = when {
        pair && conferenceable -> MergeAction.JOIN_PAIR
        active && canMerge -> MergeAction.MERGE_CONFERENCE
        else -> MergeAction.NONE
    }
    val swap = when {
        active && canSwap -> SwapAction.SWAP_CONFERENCE
        pair && canResume -> SwapAction.RESUME_HELD
        else -> SwapAction.NONE
    }
    return MultiCallControls(active && canAdd && hold && !pair, merge, swap,
        otherId.takeIf { pair }, conference, participants)
}

/** A new request on the same line must not accept actions from an older picker. */
internal class AddCallRequest(val id: String, val token: String = java.util.UUID.randomUUID().toString()) {
    var cancelled = false
    var submitted = false
    var held = false
    fun accepts(request: String) = token == request && !cancelled && !submitted
    fun ready(request: String) = accepts(request) && held
}

internal fun additionalNumber(input: String): String? {
    val number = buildString {
        for (char in input) when {
            char.isDigit() -> append(char.digitToInt())
            char.isWhitespace() || char in "().-\u2010\u2011\u2013\u200e\u200f" -> Unit
            else -> append(char)
        }
    }
    return number.takeIf { it.matches(Regex("""\+?[0-9]{3,15}""")) }
}

internal fun canUpgradeVideo(active: Boolean, local: Boolean, remote: Boolean,
                             provider: Boolean, audioOnly: Boolean, conference: Boolean): Boolean =
    active && local && remote && provider && audioOnly && !conference

internal fun clearDtmfDisplay(digits: String, all: Boolean) = if (all) "" else digits.dropLast(1)

internal enum class CallPhase { CONNECTING, ACTIVE, HELD, OTHER }

internal data class CallOutput(val id: String, val label: String, val speaker: Boolean)

internal data class CallAudio(
    val muted: Boolean = false,
    val outputs: List<CallOutput> = emptyList(),
    val selected: String? = null,
    val previousPrivate: String? = null
) {
    val speakerOn get() = outputs.any { it.id == selected && it.speaker }
    val speakerTarget: CallOutput?
        get() = if (speakerOn) {
            outputs.firstOrNull { it.id == previousPrivate && !it.speaker } ?: outputs.firstOrNull { !it.speaker }
        } else outputs.firstOrNull { it.speaker }
}

internal sealed interface CallCommand {
    data object Mute : CallCommand
    data object Speaker : CallCommand
    data class Output(val id: String) : CallCommand
    data object Hold : CallCommand
    data class Key(val digit: Char) : CallCommand
    data object End : CallCommand
}

internal interface CallControlPort {
    fun mute(value: Boolean)
    fun output(id: String)
    fun hold(value: Boolean)
    fun key(digit: Char)
    fun end()
}

internal data class CallControls(val phase: CallPhase, val holdSupported: Boolean, val audio: CallAudio) {
    val canAdjustAudio get() = phase == CallPhase.ACTIVE || phase == CallPhase.CONNECTING
    val canHold get() = holdSupported && (phase == CallPhase.ACTIVE || phase == CallPhase.HELD)
    val canKey get() = phase == CallPhase.ACTIVE

    fun dispatch(command: CallCommand, port: CallControlPort): Boolean {
        when (command) {
            CallCommand.Mute -> if (canAdjustAudio) port.mute(!audio.muted) else return false
            CallCommand.Speaker -> {
                val target = audio.speakerTarget?.takeIf { canAdjustAudio } ?: return false
                port.output(target.id)
            }
            is CallCommand.Output -> {
                if (!canAdjustAudio || audio.outputs.none { it.id == command.id }) return false
                if (audio.selected != command.id) port.output(command.id)
            }
            CallCommand.Hold -> if (canHold) port.hold(phase == CallPhase.ACTIVE) else return false
            is CallCommand.Key -> if (canKey && command.digit in "0123456789*#") port.key(command.digit) else return false
            CallCommand.End -> if (phase != CallPhase.OTHER) port.end() else return false
        }
        return true
    }
}
