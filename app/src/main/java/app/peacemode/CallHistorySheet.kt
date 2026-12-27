package app.peacemode

import android.Manifest
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun showNumberHistory(
    activity: MainActivity, forms: PeaceForms, contact: PhoneContact, number: String, identity: PhoneIdentity,
    call: () -> Unit, details: (DeviceCall, Int, () -> Unit) -> Unit
) {
    val ui = activity.ui
    val body = ui.col()
    lateinit var dialog: android.app.Dialog
    body.addView(ui.contactPhotoControl(contact))
    body.addView(ui.row().apply {
        addView(ui.button("Call back", primary = true) { dialog.dismiss(); call() }, ui.weighted())
        addView(ui.horizontalSpace(8))
        addView(ui.button("Send SMS") { dialog.dismiss(); activity.openSms(number, contact.name) }, ui.weighted())
    })
    body.addView(contactActions(activity, forms, number, contact) { dialog.dismiss() })
    body.addView(ui.space(10))
    val results = ui.col()
    body.addView(results)
    results.addView(ui.note("Loading call history…"))
    // Keep all actions and history usable on short displays and with large text.
    val list = ListView(activity).apply {
        divider = null
        dividerHeight = 0
        addHeaderView(body, null, false)
        adapter = CallHistoryRows(activity, emptyList())
    }
    val viewport = ui.col().apply {
        addView(ui.attachFastScroller(list, label = "Fast scroll this call history"),
            LinearLayout.LayoutParams(-1, 0, 1f))
    }
    dialog = ui.sheet(contact.name, viewport, subtitle = if (contact.name == number) "Call history" else number,
        scrollBody = false)

    activity.tasks.execute {
        val store = activity.engine.store
        val key = identity.key(number)
        val inbox = platformOr("Cannot read per-number PeaceMode history", emptyList()) { store.inboxForNumber(key) }
        val allowed = activity.hasAccess(Manifest.permission.READ_CALL_LOG)
        val device = if (allowed) platformOr("Cannot read per-number call log", null) {
            readDeviceCallHistory(activity.contentResolver, activity.packageName, number, identity::key)
        } else null
        val entries = if (device != null) mergeScreenedCalls(device, inbox, identity::key)
            else inbox.map(CallEvent::deviceCall)
        activity.runOnUiThread {
            if (activity.isDestroyed || activity.isFinishing || !dialog.isShowing) return@runOnUiThread
            results.removeAllViews()
            results.addView(ui.pill(if (device == null) "PeaceMode history" else "Device call history"))
            results.addView(ui.space(8))
            if (!allowed) {
                results.addView(ui.button("Allow call history") {
                    dialog.dismiss()
                    activity.askCallsAccess(Manifest.permission.READ_CALL_LOG)
                })
                results.addView(ui.space(8))
            }
            if (entries.isEmpty()) results.addView(ui.note("No calls recorded for this number."))
            else {
                list.adapter = CallHistoryRows(activity, entries)
                list.setOnItemClickListener { _, _, position, _ ->
                    entries.getOrNull(position - list.headerViewsCount)?.let { details(it, entries.size, dialog::dismiss) }
                }
            }
        }
    }
}

private class CallHistoryRows(private val activity: MainActivity, private val calls: List<DeviceCall>) : BaseAdapter() {
    private val ui = activity.ui
    private val palette = ui.palette
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val shortDate = DateTimeFormatter.ofPattern("dd MMM", Locale.getDefault())
    private val longDate = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.getDefault())

    override fun getCount() = calls.size
    override fun getItem(position: Int) = calls[position]
    override fun getItemId(position: Int) = calls[position].recordId ?: position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val card = (convertView as? LinearLayout) ?: createRow()
        val row = card.tag as Row
        val call = getItem(position)
        val localDate = Instant.ofEpochMilli(call.time).atZone(zone).toLocalDate()
        val date = when {
            localDate == today -> "Today"
            localDate.year == today.year -> localDate.format(shortDate)
            else -> localDate.format(longDate)
        }
        row.title.text = call.historyStatus
        row.date.text = "$date, ${activity.formatClock(call.time)}"
        row.duration.text = call.historyDuration
        val quiet = call.type in listOf(PhoneCallType.MISSED, PhoneCallType.BLOCKED, PhoneCallType.REJECTED)
        row.icon.removeAllViews()
        row.icon.addView(ui.iconTile(call.glyph, if (quiet) palette.onAccent else palette.accent,
            if (quiet) palette.accent else palette.accentSurface, 40))
        return card
    }

    private fun createRow(): LinearLayout = ui.col().apply {
        val icon = FrameLayout(activity)
        val title = ui.text("", 16, medium = true)
        val date = ui.text("", 14, palette.muted)
        val duration = ui.text("", 14)
        addView(ui.row().apply {
            background = ui.shape(palette.raised, 12)
            setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9))
            addView(icon, LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)))
            addView(ui.horizontalSpace(10))
            addView(ui.col().apply {
                addView(title)
                addView(ui.space(3))
                addView(date)
                addView(ui.space(3))
                addView(duration)
            }, ui.weighted())
        })
        addView(ui.space(6))
        tag = Row(icon, title, date, duration)
    }

    private data class Row(val icon: FrameLayout, val title: TextView, val date: TextView, val duration: TextView)
}
