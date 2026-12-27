package app.peacemode

internal const val VOLUME_WINDOW_MS = 2_000L
internal const val MAX_VOLUME_SEQUENCE = 4

internal enum class VolumePress(val label: String) { UP("VOL+"), DOWN("VOL-") }
internal enum class FocusExit(val label: String) { PAUSE("Pause mode"), END("Turn off mode completely") }
internal enum class FocusGesture(val label: String) { VOLUME("Volume buttons"), SHAKE("Firm phone shake") }
internal enum class ShakeSensitivity(val threshold: Float) { LOW(17f), MEDIUM(13f), HIGH(10f) }
internal enum class ShortcutSlot { FOCUS, UNKNOWN }

internal data class HardwareShortcuts(
    val focusEnabled: Boolean = false,
    val focusExit: FocusExit = FocusExit.PAUSE,
    val focusGesture: FocusGesture = FocusGesture.VOLUME,
    val sensitivity: ShakeSensitivity = ShakeSensitivity.MEDIUM,
    val focusSequence: List<VolumePress> = emptyList(),
    val unknownEnabled: Boolean = false,
    val unknownSequence: List<VolumePress> = emptyList()
)

internal fun volumeSequencesConflict(a: List<VolumePress>, b: List<VolumePress>): Boolean =
    a.isNotEmpty() && b.isNotEmpty() &&
        (a.windowed(b.size).any { it == b } || b.windowed(a.size).any { it == a })

internal class VolumeMatcher {
    private val recent = ArrayDeque<Pair<VolumePress, Long>>()

    fun reset() = recent.clear()

    fun press(key: VolumePress, at: Long, focus: List<VolumePress>, unknown: List<VolumePress>): ShortcutSlot? {
        while (recent.isNotEmpty() && (at - recent.first().second !in 0L..VOLUME_WINDOW_MS ||
                recent.size == MAX_VOLUME_SEQUENCE)) recent.removeFirst()
        recent.addLast(key to at)
        fun matches(sequence: List<VolumePress>) =
            sequence.size in 2..recent.size && recent.takeLast(sequence.size).map { it.first } == sequence
        val match = when {
            matches(focus) -> ShortcutSlot.FOCUS
            matches(unknown) -> ShortcutSlot.UNKNOWN
            else -> null
        }
        if (match != null) reset()
        return match
    }
}

// Require two strong accelerations in opposite directions, not a single bump.
internal class ShakeDetector(private val sensitivity: ShakeSensitivity) {
    private var gravity: FloatArray? = null
    private var peak: FloatArray? = null
    private var peakAt = 0L

    fun sample(values: FloatArray, at: Long): Boolean {
        val baseline = gravity ?: values.copyOf(3).also { gravity = it; return false }
        val motion = FloatArray(3) { axis ->
            baseline[axis] = .88f * baseline[axis] + .12f * values[axis]
            values[axis] - baseline[axis]
        }
        if (motion.sumOf { (it * it).toDouble() } < sensitivity.threshold * sensitivity.threshold) return false
        val previous = peak
        val gap = at - peakAt
        if (previous == null || gap > 600L) {
            peak = motion
            peakAt = at
        } else if (gap >= 90L && motion.indices.sumOf { (motion[it] * previous[it]).toDouble() } < 0) {
            peak = null
            return true
        }
        return false
    }
}
