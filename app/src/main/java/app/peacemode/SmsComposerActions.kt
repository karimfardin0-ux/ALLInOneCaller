package app.peacemode

import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.os.Build
import android.text.InputFilter
import android.text.format.DateFormat
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

internal class SmsComposerActions(
    private val activity: MainActivity, private val number: String, private val key: String,
    private val startScheduling: () -> Boolean, private val finishScheduling: (String, Long?) -> Unit
) {
    private val ui get() = activity.ui
    private val engine get() = activity.engine
    private val location = CurrentLocation(activity)

    fun close() = location.cancel()

    fun show(
        draft: String, sim: Int?, withAttachment: Boolean, attach: (Attachment) -> Unit, insert: (String) -> Unit
    ) {
        val body = ui.form()
        val sheet = ui.sheet("Message actions", body)
        val actions = AttachmentKind.entries.map { kind -> kind.label to {
            activity.pickChatAttachment(kind, attach)
        } } + listOf(
            "One-time location" to { activity.withChatLocation {
                activity.toast("Looking for your location…")
                location.fetch { fix ->
                    if (fix == null) activity.toast("Couldn’t get your location. Check Android Location settings.")
                    else insert(locationText(fix))
                }
            } },
            "Live location" to { liveLocation(sim) },
            "Share contact" to { activity.chooseChatContact { contact ->
                insert((listOf(contact.name) + contact.numbers).joinToString("\n"))
            } },
            "Schedule message" to { schedule(draft, sim, withAttachment) },
            "My Notes" to { activity.notes.show() }
        )
        for (pair in actions.chunked(2)) {
            body.addView(ui.row().apply {
                pair.forEachIndexed { index, (label, onClick) ->
                    if (index > 0) addView(ui.horizontalSpace(8))
                    addView(ui.button(label) { sheet.dismiss(); onClick() }, ui.weighted())
                }
            })
            body.addView(ui.space(6))
        }
    }

    fun schedule(draft: String, sim: Int?, withAttachment: Boolean) {
        when {
            withAttachment -> activity.toast("Scheduled SMS supports text. Remove the attachment to schedule it.")
            draft.isBlank() -> activity.toast("Write a message before scheduling it.")
            else -> editSchedule(draft, sim)
        }
    }

    fun manageSchedule(message: SmsMessage, sim: Int?) {
        val id = message.localId ?: return
        val details = ui.form().apply {
            addView(ui.note("Scheduled for ${activity.formatDate(message.timestamp)}"))
            activeSmsAccounts(activity)?.firstOrNull { it.id == message.subscription }?.let {
                addView(ui.note(it.label))
            }
            addView(ui.text(message.body, 15))
        }
        ui.sheet("Scheduled SMS", details, actions = listOf(
            SheetAction("Edit", primary = true) { dialog ->
                dialog.dismiss()
                editSchedule(message.body, message.subscription ?: sim, id, message.timestamp)
            },
            SheetAction("Cancel scheduled send", danger = true) { dialog ->
                dialog.dismiss()
                val confirm = ui.form().apply { addView(ui.note("Cancel this SMS to $number?")) }
                ui.sheet("Cancel scheduled send", confirm, actions = listOf(
                    SheetAction("Cancel send", danger = true) {
                        it.dismiss()
                        changeSchedule("Scheduled SMS canceled.") { engine.store.chat.cancelSchedule(id) }
                    }, SheetAction("Keep scheduled")
                ))
            }, SheetAction("Done")
        ))
    }

    private fun editSchedule(text: String, sim: Int?, id: Long? = null, initialTime: Long? = null) {
        val initialSim = sendingSim(sim, strict = true) ?: return
        val simName = activeSmsAccounts(activity)?.firstOrNull { it.id == initialSim }?.label
            ?: "SMS SIM selected"
        val body = ui.form()
        var time = initialTime
        var committed = false
        val input = ui.input(text, "Scheduled message", multiline = true).apply {
            filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
        }
        input.maxLines = 4
        body.addView(input)
        body.addView(ui.space(10))
        val selection = ui.text("", 15, ui.palette.accent, true)
        fun select(value: Long?) {
            time = value
            selection.text = value?.let { "Send on ${activity.formatDate(it)}" } ?: "Choose a time"
        }
        select(initialTime)
        body.addView(selection)
        for (preset in schedulePresets(ZonedDateTime.now())) {
            body.addView(ui.space(6))
            val clock = DateFormat.getTimeFormat(activity).format(java.util.Date(preset.time))
            body.addView(ui.button("${preset.title} · $clock") { select(preset.time) })
        }
        body.addView(ui.space(6))
        body.addView(ui.button("Custom date & time") { pickTime(time) { select(it) } })
        if (Build.VERSION.SDK_INT >= 31 && activity.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() != true) {
            body.addView(ui.note("Android may delay delivery without exact alarm access."))
        }
        ui.sheet("Schedule message", body, subtitle = "$number · $simName", actions = listOf(
            SheetAction("Save schedule", primary = true) { dialog ->
                if (committed) return@SheetAction
                val message = input.text.toString().trim()
                val selected = time
                if (message.isEmpty()) { input.error = "Enter a message"; return@SheetAction }
                if (selected == null || selected <= System.currentTimeMillis()) {
                    activity.toast("Choose a future date and time.")
                    return@SheetAction
                }
                val subscription = sendingSim(initialSim, strict = true) ?: return@SheetAction
                if (id == null && !startScheduling()) return@SheetAction
                committed = true
                dialog.dismiss()
                var created: Long? = null
                changeSchedule("SMS scheduled for ${activity.formatDate(selected)}.", complete = { changed ->
                    if (id == null) finishScheduling(text, created.takeIf { changed })
                }) {
                    if (selected <= System.currentTimeMillis()) false
                    else if (id == null) {
                        created = engine.store.chat.add(key, number, message, selected, subscription, scheduled = true)
                        true
                    } else engine.store.chat.updateSchedule(id, message, selected, subscription)
                }
            }, SheetAction("Cancel")
        ))
    }

    private fun changeSchedule(success: String, complete: (Boolean) -> Unit = {}, change: () -> Boolean) {
        ScheduledSms.worker.execute {
            val changed = platformOr("Cannot change the scheduled SMS", false, change)
            val armed = platformOr("Cannot arm scheduled SMS alarm", false) { ScheduledSms.rearm(engine); true }
            activity.runOnUiThread {
                complete(changed)
                if (!activity.isDestroyed && !activity.isFinishing) activity.toast(when {
                    !changed -> "The SMS schedule couldn’t be changed. It may already be sending."
                    !armed -> "Change saved. Android couldn’t set the alarm."
                    else -> success
                })
            }
            CallerSms.changed()
        }
    }

    private fun pickTime(initial: Long?, selected: (Long) -> Unit) {
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val first = initial?.let { Instant.ofEpochMilli(it).atZone(zone) } ?: now.plusMinutes(5)
        DatePickerDialog(activity, { _, year, month, day ->
            val date = LocalDate.of(year, month + 1, day)
            TimePickerDialog(activity, { _, hour, minute ->
                val dateTime = date.atTime(LocalTime.of(hour, minute))
                val time = dateTime.atZone(zone)
                if (time.toLocalDateTime() != dateTime || time.toInstant().toEpochMilli() <= System.currentTimeMillis()) {
                    activity.toast("Choose a future local date and time.")
                } else selected(time.toInstant().toEpochMilli())
            }, first.hour, first.minute, DateFormat.is24HourFormat(activity)).show()
        }, first.year, first.monthValue - 1, first.dayOfMonth).apply {
            datePicker.minDate = now.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
            show()
        }
    }

    private fun sendingSim(sim: Int?, strict: Boolean = false): Int? {
        when {
            !CallerSms.supported(activity) -> activity.toast("SMS is unavailable on this device.")
            !CallerSms.hasPermission(activity) -> activity.askManualSmsSending()
            !CallerSms.canSendTo(number) -> activity.toast("Enter a valid SMS recipient.")
            else -> {
                val resolved = if (strict && sim != null) CallerSms.scheduledSim(activity, sim)
                    else CallerSms.resolveSim(activity, sim)
                if (strict && sim != null && !scheduledSimMatches(sim, resolved)) {
                    activity.toast("Selected SIM unavailable. Choose an active SIM in the chat.")
                    return null
                }
                if (resolved != null) return resolved
                activity.toast("Choose an active SMS SIM first.")
            }
        }
        return null
    }

    private fun liveLocation(sim: Int?) {
        val active = LocationShareService.activeNumber
        if (active != null) {
            val body = ui.form().apply { addView(ui.note("A location-sharing session is already active.")) }
            ui.sheet("Live SMS location", body, actions = listOf(
                SheetAction("Stop sharing", danger = true) { it.dismiss(); LocationShareService.stop(activity) },
                SheetAction("Done")
            ))
            return
        }
        val selected = sendingSim(sim) ?: return
        activity.withChatLocation {
            if (activity.isFinishing || activity.isDestroyed) return@withChatLocation
            val body = ui.form()
            var duration = 15
            var interval = 5
            val detail = ui.note("")
            fun update() {
                detail.text = "Send a map link to $number now, then every $interval min for $duration min. Each update uses an SMS."
            }
            body.addView(detail)
            body.addView(ui.section("Sharing duration"))
            body.addView(minuteOptions(listOf(5, 15, 30, 60), duration) { duration = it; update() })
            body.addView(ui.section("Update interval"))
            body.addView(minuteOptions(listOf(1, 5, 10), interval) { interval = it; update() })
            update()
            ui.sheet("Live SMS location", body, actions = listOf(
                SheetAction("Start sharing", primary = true) {
                    it.dismiss()
                    val subscription = sendingSim(selected) ?: return@SheetAction
                if (!LocationShareService.start(activity, number, subscription, duration, interval)) {
                        activity.toast("Android couldn’t start location sharing. Check Location access.")
                    }
                }, SheetAction("Cancel")
            ))
        }
    }

    private fun minuteOptions(options: List<Int>, initial: Int, chosen: (Int) -> Unit) = ui.row().apply {
        fun show(selected: Int) {
            removeAllViews()
            for (value in options) {
                if (childCount > 0) addView(ui.horizontalSpace(4))
                addView(ui.button("${value}m", primary = value == selected) { chosen(value); show(value) }, ui.weighted())
            }
        }
        show(initial)
    }
}

private val emojiGroups = linkedMapOf(
    "Smileys" to listOf("😀", "😊", "😂", "🙂", "😅", "😉", "😎", "🤔", "🥹", "😴", "😢", "😮"),
    "Gestures" to listOf("👋", "👍", "🙏", "🙌", "👏", "✌️", "🤝", "👌", "🤞", "👀", "💪", "👊"),
    "Hearts" to listOf("❤️", "🤍", "🖤", "🩶", "💛", "💙", "💚", "💕", "💜", "💖", "♥️", "💔"),
    "Work & study" to listOf("📚", "📖", "📝", "💻", "📅", "📌", "☕", "⏳", "⏰", "🎓", "💡", "🗂️"),
    "Symbols" to listOf("✅", "❌", "⭐", "✨", "🔔", "🔕", "📍", "🚨", "⚠️", "♻️", "❓", "➕")
)

internal fun emojiPicker(ui: PeaceUi, category: Int, select: (Int) -> Unit, insert: (String) -> Unit) = ui.col().apply {
    val tabs = ui.row()
    for ((index, label) in emojiGroups.keys.withIndex()) {
        if (index > 0) tabs.addView(ui.horizontalSpace(4))
        tabs.addView(ui.button(label, primary = category == index) { select(index) })
    }
    addView(HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(tabs, ViewGroup.LayoutParams(-2, -2))
        post { scrollTo(tabs.getChildAt(category * 2).left, 0) }
    })
    for (emojis in emojiGroups.values.elementAt(category).chunked(6)) {
        addView(ui.row().apply {
            for (emoji in emojis) {
                addView(ui.button(emoji) { insert(emoji) }.apply {
                    textSize = 20f
                    setPadding(0, 0, 0, 0)
                }, ui.weighted())
            }
        })
    }
}
