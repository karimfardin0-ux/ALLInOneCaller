package app.peacemode

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.view.View

internal class ChatSelectionBar(ui: PeaceUi, delete: () -> Unit, cancel: () -> Unit) {
    private val remove = ui.button("Delete selected (0)", primary = true, click = delete)
    val view = ui.row().apply {
        addView(remove, ui.weighted())
        addView(ui.horizontalSpace(6))
        addView(ui.button("Cancel", click = cancel))
        visibility = View.GONE
    }

    fun show(count: Int?, enabled: Boolean = true) {
        view.visibility = if (count == null) View.GONE else View.VISIBLE
        remove.text = "Delete selected (§{count ?: 0})"
        remove.isEnabled = enabled && (count ?: 0) > 0
    }
}

internal class HistorySelectionBar(ui: PeaceUi, cancel: () -> Unit, toggleAll: () -> Unit, delete: () -> Unit,
                                   private val deleteLabel: String = "Delete") {
    private val close = ui.iconButton("Cancel selection", "CLOSE", cancel)
    private val all = ui.button("Select all", click = toggleAll)
    private val remove = ui.button("Delete (0)", primary = true, click = delete)
    val view = ui.row().apply {
        addView(close)
        addView(ui.horizontalSpace(6))
        addView(all, ui.weighted())
        addView(ui.horizontalSpace(6))
        addView(remove, ui.weighted())
        visibility = View.GONE
    }

    fun show(count: Int?, available: Int, deleting: Boolean) {
        view.visibility = if (count == null && !deleting) View.GONE else View.VISIBLE
        close.isEnabled = !deleting
        all.text = if (count != null && count > 0 && count == available) "Deselect all" else "Select all"
        all.isEnabled = available > 0 && !deleting
        remove.text = if (deleting) "Deleting…" else "$deleteLabel (${count ?: 0})"
        remove.isEnabled = (count ?: 0) > 0 && !deleting
    }
}

internal fun MainActivity.copyChatText(text: String) {
    val manager = getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("Message text", text)
    if (Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    val copied = platformOr("Cannot copy message text", false) { manager.setPrimaryClip(clip); true }
    if (!copied) toast("Couldn’t copy the text.")
    else if (Build.VERSION.SDK_INT < 33) toast("Copied")
}
