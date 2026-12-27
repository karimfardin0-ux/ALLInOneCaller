package app.peacemode

/** Keys survive list view recycling. Select all snapshots the current filter. */
internal class RecordingSelection {
    private val ids = linkedSetOf<String>()
    val size get() = ids.size
    operator fun contains(key: String) = key in ids
    fun toggle(key: String) { if (!ids.add(key)) ids.remove(key) }
    fun retain(visible: List<String>) { ids.retainAll(visible.toSet()) }
    fun toggleAll(visible: List<String>) {
        val all = visible.toSet()
        val clear = ids == all
        ids.clear()
        if (!clear) ids.addAll(all)
    }
}
