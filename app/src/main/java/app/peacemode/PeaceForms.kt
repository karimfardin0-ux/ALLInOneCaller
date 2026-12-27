package app.peacemode

import android.Manifest
import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.hardware.SensorManager
import android.net.Uri
import android.provider.Settings
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import android.text.InputType
import android.text.InputFilter
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

private enum class ScheduleRepeat(val label: String) {
    MANUAL("Manual only"), ONCE("One time"), WEEKLY("Weekly")
}

internal class PeaceForms(private val activity: MainActivity) {
    private val ui get() = activity.ui
    private val palette get() = ui.palette
    private val engine get() = activity.engine
    private val store get() = engine.store
    private val contactEditor by lazy { ContactWrites(activity) }
    private var writingContact = false
    private var audioRefresh: Pair<String, () -> Unit>? = null

    fun chooseTextStyle() {
        val content = ui.col()
        lateinit var dialog: Dialog
        AppTextStyle.entries.forEach { style ->
            val selected = style == ui.textStyle
            content.addView(ui.button(style.label, primary = selected) {
                dialog.dismiss()
                if (!selected) {
                    Appearance.setTextStyle(activity, style)
                    activity.recreate()
                }
            }.apply {
                isSelected = selected
                typeface = style.headlineTypeface
            })
            content.addView(ui.space(6))
        }
        dialog = ui.sheet("Text style", content, actions = listOf(SheetAction("Cancel")))
    }

    fun chooseDarkBackground() {
        val current = ui.appearance.darkBackground
        val body = ui.col()
        val previewTitle = ui.text("Preview", 14, medium = true)
        val previewHex = ui.text(rgbHex(current), 13, medium = true)
        val previewCardLabel = ui.text("Card surface", 13)
        val previewCard = ui.col().apply {
            setPadding(ui.dp(9), ui.dp(7), ui.dp(9), ui.dp(7))
            addView(previewCardLabel)
        }
        val preview = ui.col().apply {
            setPadding(ui.dp(11), ui.dp(9), ui.dp(11), ui.dp(9))
            addView(ui.row().apply {
                addView(previewTitle, ui.weighted())
                addView(previewHex)
            })
            addView(ui.space(6))
            addView(previewCard)
        }
        val contrastNote = ui.note("").apply { visibility = View.GONE }
        body.addView(preview)
        body.addView(contrastNote)

        val controls = ui.form()
        val hex = ui.input(rgbHex(current), "#RRGGBB").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine()
            setSelectAllOnFocus(true)
        }
        val labels = listOf("Hue", "Saturation", "Brightness")
        val readings = labels.map { ui.text("", 13, palette.muted) }
        val sliders = labels.mapIndexed { index, label ->
            SeekBar(activity).apply {
                max = if (index == 0) 359 else 100
                contentDescription = label
                progressTintList = ColorStateList.valueOf(palette.accent)
                progressBackgroundTintList = ColorStateList.valueOf(palette.inactiveTrack)
                thumbTintList = ColorStateList.valueOf(palette.accent)
            }
        }
        val presets = mutableListOf<Pair<DarkBackgroundPreset, LinearLayout>>()
        var settingHex = false

        fun showColor(requested: Int, updateHex: Boolean = true, updateSliders: Boolean = true) {
            if (updateHex) {
                settingHex = true
                hex.setText(rgbHex(requested))
                hex.setSelection(hex.length())
                settingHex = false
            }
            hex.error = null
            if (updateSliders) {
                val hsv = FloatArray(3)
                Color.colorToHSV(requested, hsv)
                sliders[0].progress = hsv[0].roundToInt().coerceAtMost(359)
                sliders[1].progress = (hsv[1] * 100).roundToInt()
                sliders[2].progress = (hsv[2] * 100).roundToInt()
            }
            readings[0].text = "${sliders[0].progress}°"
            readings[1].text = "${sliders[1].progress}%"
            readings[2].text = "${sliders[2].progress}%"
            val saved = readableDarkBackground(requested)
            val colors = Appearance.darkColors(activity, saved)
            preview.background = ui.shape(colors.background, 14, colors.line)
            previewCard.background = ui.shape(colors.surface, 8, colors.line)
            previewTitle.setTextColor(colors.text)
            previewHex.setTextColor(colors.muted)
            previewHex.text = rgbHex(saved)
            previewCardLabel.setTextColor(colors.muted)
            contrastNote.text = "This shade will save as ${rgbHex(saved)} for readable text."
            contrastNote.visibility = if (saved == requested) View.GONE else View.VISIBLE
            presets.forEach { (preset, row) ->
                val selected = preset.color == requested
                if (row.isSelected != selected) {
                    row.isSelected = selected
                    row.background = ui.ripple(if (selected) palette.accentSurface else palette.raised,
                        12, if (selected) palette.accent else palette.line)
                }
            }
        }

        controls.addView(ui.section("Presets"))
        darkBackgroundPresets.forEach { preset ->
            val row = ui.row().apply {
                background = ui.ripple(palette.raised, 12, palette.line)
                minimumHeight = ui.dp(45)
                setPadding(ui.dp(9), ui.dp(5), ui.dp(9), ui.dp(5))
                addView(ui.colorSwatch(preset.color))
                addView(ui.horizontalSpace(8))
                addView(ui.text(preset.label, 14, medium = true), ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.text(rgbHex(preset.color), 12, palette.muted))
                with(ui) { makeButton { showColor(preset.color) } }
            }
            presets.add(preset to row)
            controls.addView(row)
            controls.addView(ui.space(4))
        }
        controls.addView(ui.section("Custom shade"))
        field(controls, "Hex color", hex)
        hex.watchText { value ->
            if (!settingHex) parseRgbHex(value)?.let { showColor(it, updateHex = false) }
        }
        sliders.forEachIndexed { index, slider ->
            controls.addView(ui.space(8))
            controls.addView(ui.row().apply {
                addView(ui.text(labels[index], 14, medium = true), ui.weighted())
                addView(readings[index])
            })
            controls.addView(slider)
            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val hsv = floatArrayOf(sliders[0].progress.toFloat(), sliders[1].progress / 100f,
                        sliders[2].progress / 100f)
                    showColor(Color.HSVToColor(hsv), updateSliders = false)
                }
                override fun onStartTrackingTouch(view: SeekBar) = Unit
                override fun onStopTrackingTouch(view: SeekBar) = Unit
            })
        }
        controls.addView(ui.button("Reset to #403D3D") { showColor(DEFAULT_DARK_BACKGROUND) })
        body.addView(ui.scroll(controls), LinearLayout.LayoutParams(-1, 0, 1f))
        showColor(current)
        ui.sheet("Dark background", body, scrollBody = false, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                val chosen = parseRgbHex(hex.text.toString())
                if (chosen == null) {
                    fail(hex, "Enter six hex digits, such as #403D3D")
                    return@SheetAction
                }
                val background = readableDarkBackground(chosen)
                Appearance.setDarkBackground(activity, background)
                dialog.dismiss()
                if (background != current || !ui.dark) activity.recreate()
            },
            SheetAction("Cancel")
        ))
    }

    fun chooseMode() {
        val modes = store.modes()
        if (modes.isEmpty()) return editMode(Mode.custom(), creating = true)
        val content = ui.col()
        val active = engine.active()
        lateinit var sheet: Dialog
        modes.forEach { mode ->
            val selected = active?.modeId == mode.id
            content.addView(ui.row().apply {
                setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                background = ui.ripple(if (selected) palette.accentSurface else palette.raised, 16)
                addView(ui.iconTile(mode.icon.name, fill = palette.surface))
                addView(ui.horizontalSpace(10))
                addView(ui.col().apply {
                    addView(ui.text(mode.name, 16, medium = true))
                    if (selected) {
                        addView(ui.space(3))
                        addView(ui.text(if (active?.isPaused == true) "Paused" else "Active", 13, palette.accent, true))
                    }
                }, ui.weighted())
                addView(ui.horizontalSpace(6))
                addView(ui.pill(mode.wakeTime?.let { activity.formatWakeTime(it) } ?: durationText(mode.minutes * MINUTE)))
                with(ui) { makeButton { sheet.dismiss(); startWithDuration(mode) } }
                onPeaceLongClick { confirmDeleteMode(mode, sheet); true }
            })
            content.addView(ui.space(7))
        }
        sheet = ui.sheet("Choose a mode", content, actions = listOf(SheetAction("Cancel")))
    }

    fun startWithDuration(mode: Mode) {
        val content = ui.form()
        val timing = ModeTimingFields(mode)
        val alarm = ModeAlarmEditor(activity, mode.alarm)
        if (mode.id == Mode.STUDY) {
            val presets = ui.row()
            listOf(25, 45, 60, 90).forEachIndexed { index, minutes ->
                if (index > 0) presets.addView(ui.horizontalSpace(5))
                presets.addView(ui.button("${minutes}m") { timing.useCountdown(minutes) }, ui.weighted())
            }
            content.addView(presets)
        }
        content.addView(timing.view)
        content.addView(alarm.view)
        ui.sheet("Start ${mode.name}", content, actions = buildList {
            add(SheetAction("Start", primary = true) { dialog ->
                timing.read()?.let { (minutes, endTime) ->
                    val chosen = mode.copy(alarm = alarm.value())
                    if (chosen.alarm != mode.alarm) engine.saveMode(chosen)
                    dialog.dismiss()
                    activity.start(chosen, minutes, wakeTime = endTime)
                }
            })
            if (mode.id == Mode.STUDY && mode.breakMinutes > 0) {
                add(SheetAction("Start ${mode.breakMinutes}-minute break") { dialog ->
                    dialog.dismiss()
                    activity.start(mode, mode.breakMinutes, asBreak = true)
                })
            }
            add(SheetAction("Cancel"))
        }, onDismiss = { activity.alarmPreview.close() })
    }

    fun editMode(mode: Mode, creating: Boolean = false, createScheduled: Boolean = false) {
        val content = ui.form()
        val name = ui.input(mode.name, "Mode name").apply { filters = arrayOf(InputFilter.LengthFilter(36)) }
        var icon = mode.icon
        if (mode.custom) {
            field(content, "Name", name)
            val iconButton = ui.button("Icon · ${icon.label}") {}
            iconButton.onPeaceClick {
                pick("Mode icon", ModeIcon.entries.map { it.label }, icon.ordinal) {
                    icon = ModeIcon.entries[it]
                    iconButton.text = "Icon · ${icon.label}"
                }
            }
            content.addView(ui.space(8))
            content.addView(iconButton)
        }
        val scheduleFields = ScheduleFields(mode.schedule, createScheduled)
        content.addView(scheduleFields.view)
        content.addView(ui.section("Default timer"))
        val timing = ModeTimingFields(mode)
        val alarm = ModeAlarmEditor(activity, mode.alarm)
        content.addView(timing.view)
        content.addView(ui.note("An earlier end time means the next day. Scheduled runs use the schedule’s end time."))
        content.addView(alarm.view)
        val breakMinutes = ui.input(mode.breakMinutes.toString(), "0–120 minutes", numeric = true)
        if (mode.id == Mode.STUDY) {
            field(content, "Manual break length in minutes", breakMinutes)
            content.addView(ui.note("Set a length to show a break button in the Study start dialog."))
        }

        content.addView(ui.section("Interruptions"))
        var calls = mode.calls
        var seconds = mode.declineSeconds
        val callButton = ui.button(calls.display(seconds)) {}
        callButton.onPeaceClick {
            pickCallPolicy("Incoming call policy", calls, seconds) { policy, delay ->
                calls = policy
                seconds = delay
                callButton.text = calls.display(seconds)
            }
        }
        content.addView(callButton)
        val quiet = ui.toggle("Silence notification sounds", mode.quiet)
        val bypass = ui.toggle("Allow this mode’s priority contacts", mode.allowTrusted)
        content.addView(quiet)
        content.addView(bypass)
        val starred = ui.toggle("Allow starred phone contacts", mode.allowStarred)
        content.addView(starred)
        if (!activity.hasAccess(android.Manifest.permission.READ_CONTACTS)) {
            content.addView(ui.note("Starred contacts need Contacts access in Settings."))
        }
        val repeatChoices = listOf(null, true, false)
        val repeatLabels = listOf("Use global setting", "Allow", "Off")
        var repeats = mode.repeatOverride
        fun repeatLabel() = "Repeat callers · " + repeatLabels[repeatChoices.indexOf(repeats)]
        val repeatButton = ui.button(repeatLabel()) {}
        repeatButton.onPeaceClick {
            pick("Repeat callers", repeatLabels, repeatChoices.indexOf(repeats)) { index ->
                repeats = repeatChoices[index]
                repeatButton.text = repeatLabel()
            }
        }
        content.addView(repeatButton)
        content.addView(ui.note("Always Allowed and Emergency contacts apply across modes."))
        content.addView(ui.section("Auto-reply SMS"))
        content.addView(ui.note("Sent when this mode silences or declines a call and Automatic SMS is enabled. Leave blank to use the default. Use {remaining} for time left."))
        val sms = ui.input(mode.smsTemplate.orEmpty(),
            store.options.smsDefaultTemplate ?: defaultModeSmsTemplate(mode), multiline = true).apply {
            filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
        }
        content.addView(sms)
        content.addView(ui.space(6))
        content.addView(ui.smsPlaceholderChips(sms, MODE_SMS_LIMIT))
        fun smsDraft() = sms.text.toString().trim().takeIf(String::isNotEmpty)
        content.addView(ui.space(8))
        content.addView(ui.button("Preview SMS") {
            val now = engine.now()
            val live = engine.active()?.takeIf {
                it.modeId == mode.id && it.isProtecting && it.remaining(now) > 0L
            }
            val remaining = live?.remaining(now) ?: timing.remaining(now.wall) ?: return@button
            val draft = mode.copy(name = name.text.toString().trim().ifEmpty { mode.name },
                smsTemplate = smsDraft())
            val message = renderModeSms(draft, draft.name, now.wall + remaining,
                caller = null, remaining = remaining, defaultTemplate = store.options.smsDefaultTemplate)
            val timing = if (live != null) "Uses the active timer." else "Shows timing if you start the mode now."
            showSmsPreview(message, "Example for an unsaved caller. $timing")
        })
        content.addView(ui.space(7))
        if (!creating) {
            val audioPanel = ui.col()
            fun updateAudio() {
                audioPanel.removeAllViews()
                if (activity.audio.hasFile(mode.id)) {
                    audioPanel.addView(ui.button("Play saved voice clip") { activity.audio.play(mode.id) })
                    audioPanel.addView(ui.space(7))
                    audioPanel.addView(ui.button("Remove voice clip") {
                        activity.audio.remove(mode.id)
                        updateAudio()
                    })
                    audioPanel.addView(ui.space(7))
                }
                audioPanel.addView(ui.button(if (activity.audio.hasFile(mode.id)) "Replace voice clip" else "Import a voice clip") {
                    activity.importAudio(mode)
                })
            }
            updateAudio()
            audioRefresh = mode.id to ::updateAudio
            content.addView(audioPanel)
            content.addView(ui.space(9))
        }
        content.addView(ui.note("Voice previews play on this phone. Set carrier voicemail greetings in the Phone app or with your carrier."))
        val deleteButton = if (!creating)
            ui.button("Delete this mode", danger = true) {}.also { content.addView(it) } else null

        fun save(dialog: Dialog, start: Boolean) {
            val label = if (mode.custom) name.text.toString().trim() else mode.name
            if (label.isBlank()) { fail(name, "Enter a mode name"); return }
            val schedule = scheduleFields.read().getOrElse { error ->
                activity.toast(error.message ?: "Check the schedule.")
                return
            }
            val (minutes, endTime) = timing.read() ?: return
            val pause = if (mode.id == Mode.STUDY) whole(breakMinutes, 0, 120) ?: return else 0
            val saved = mode.copy(name = label, icon = icon, minutes = minutes, calls = calls, quiet = quiet.isChecked,
                allowTrusted = bypass.isChecked, allowStarred = starred.isChecked, repeatOverride = repeats,
                breakMinutes = pause, schedule = schedule, declineSeconds = seconds,
                smsTemplate = smsDraft(), wakeTime = endTime, alarm = alarm.value())
            engine.saveMode(saved)
            dialog.dismiss()
            if (start) activity.start(saved, minutes) else activity.reload()
        }
        val title = when {
            createScheduled -> "Create scheduled mode"
            creating -> "Create mode"
            else -> "${mode.name} settings"
        }
        val dialog = ui.sheet(title, content, actions = buildList {
            add(SheetAction("Save", primary = true) { save(it, false) })
            if (!creating) add(SheetAction("Save & start") { save(it, true) })
            add(SheetAction("Cancel"))
        }, onDismiss = {
            if (audioRefresh?.first == mode.id) audioRefresh = null
            activity.audio.pause()
            activity.alarmPreview.close()
        })
        deleteButton?.onPeaceClick { confirmDeleteMode(mode, dialog) }
    }

    fun confirmDeleteMode(mode: Mode, parent: Dialog? = null) {
        val active = engine.active()?.modeId == mode.id
        val message = buildString {
            if (active) append("This will end the current session and release its interruption settings. ")
            append("The schedule, saved greeting and Priority Circle exceptions for this mode will be removed. ")
            append("Your session history will stay.")
        }
        ui.sheet("Delete ${mode.name}?", ui.col().apply { addView(ui.note(message)) }, actions = listOf(
            SheetAction("Delete", danger = true) { dialog ->
                dialog.dismiss()
                parent?.dismiss()
                engine.deleteMode(mode.id)
                activity.audio.remove(mode.id)
                activity.reload(keepScroll = true)
            },
            SheetAction("Cancel")
        ))
    }

    fun restoreBuiltIn() {
        val present = store.modes().map { it.id }.toSet()
        val missing = Mode.builtIns.filterNot { it.id in present }
        if (missing.isEmpty()) return
        pick("Restore a built-in mode", missing.map { it.name }, -1) { index ->
            engine.saveMode(missing[index])
            activity.reload(keepScroll = true)
        }
    }

    private inner class ScheduleFields(private val prior: ModeSchedule?, createScheduled: Boolean) {
        val view = ui.col()
        private var repeat = when {
            prior?.date != null -> ScheduleRepeat.ONCE
            prior != null -> ScheduleRepeat.WEEKLY
            createScheduled -> ScheduleRepeat.ONCE
            else -> ScheduleRepeat.MANUAL
        }
        private var date = prior?.date ?: LocalDate.now()
        private var start = prior?.start ?: LocalTime.of(9, 0)
        private var end = prior?.end ?: LocalTime.of(10, 0)
        private var priority = prior?.priority ?: SchedulePriority.NORMAL
        private val enabled = ui.toggle("Enable schedule", prior?.enabled ?: true)
        private val times = ui.col()
        private val oneTimeDate = ui.col()
        private val repeatDays = ui.col()
        private val use24Hour = android.text.format.DateFormat.is24HourFormat(activity)
        private val timeFormat = DateTimeFormatter.ofPattern(if (use24Hour) "HH:mm" else "h:mm a", Locale.getDefault())
        private val dateFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.getDefault())
        private val weekdays = DayOfWeek.values().associateWith { day ->
            val selected = prior?.takeIf { it.date == null }?.let { day in it.days } ?: (day.value <= 5)
            ui.toggle(day.getDisplayName(TextStyle.FULL, Locale.getDefault()), selected)
        }

        init {
            val repeatButton = ui.button(repeat.label) {}
            repeatButton.onPeaceClick {
                pick("When to start", ScheduleRepeat.entries.map { it.label }, repeat.ordinal) {
                    repeat = ScheduleRepeat.entries[it]
                    repeatButton.text = repeat.label
                    updateVisibility()
                }
            }
            view.addView(ui.section("Schedule"))
            view.addView(repeatButton)
            view.addView(times)
            times.addView(enabled)

            val dateButton = ui.button(date.format(dateFormat)) {}
            dateButton.onPeaceClick {
                DatePickerDialog(activity, { _, year, month, day ->
                    date = LocalDate.of(year, month + 1, day)
                    dateButton.text = date.format(dateFormat)
                }, date.year, date.monthValue - 1, date.dayOfMonth).show()
            }
            field(oneTimeDate, "Date", dateButton)
            times.addView(oneTimeDate)

            repeatDays.addView(ui.section("Repeat on"))
            weekdays.values.forEach { repeatDays.addView(it) }
            times.addView(repeatDays)
            field(times, "Start time", timeButton({ start }) { start = it })
            field(times, "End time", timeButton({ end }) { end = it })

            val priorityButton = ui.button(priority.label) {}
            priorityButton.onPeaceClick {
                pick("Schedule priority", SchedulePriority.entries.map { it.label }, priority.ordinal) {
                    priority = SchedulePriority.entries[it]
                    priorityButton.text = priority.label
                }
            }
            field(times, "Priority when schedules overlap", priorityButton)
            updateVisibility()
        }

        fun read(): Result<ModeSchedule?> {
            if (repeat == ScheduleRepeat.MANUAL) return Result.success(null)
            if (end == start) return Result.failure(IllegalArgumentException("Choose different start and end times."))
            val days = if (repeat == ScheduleRepeat.WEEKLY) weekdays.filterValues { it.isChecked }.keys else emptySet()
            if (repeat == ScheduleRepeat.WEEKLY && days.isEmpty()) {
                return Result.failure(IllegalArgumentException("Select at least one day."))
            }
            val schedule = ModeSchedule(date.takeIf { repeat == ScheduleRepeat.ONCE }, days, start, end, priority, enabled.isChecked)
            if (schedule.enabled && schedule.date != null && schedule != prior &&
                schedule.endOn(schedule.date, ZoneId.systemDefault()) <= engine.now().wall) {
                return Result.failure(IllegalArgumentException("Choose a date and end time in the future."))
            }
            return Result.success(schedule)
        }

        private fun updateVisibility() {
            times.visibility = if (repeat == ScheduleRepeat.MANUAL) View.GONE else View.VISIBLE
            oneTimeDate.visibility = if (repeat == ScheduleRepeat.ONCE) View.VISIBLE else View.GONE
            repeatDays.visibility = if (repeat == ScheduleRepeat.WEEKLY) View.VISIBLE else View.GONE
        }

        private fun timeButton(current: () -> LocalTime, set: (LocalTime) -> Unit) =
            ui.button(current().format(timeFormat)) {}.apply {
                onPeaceClick {
                    val time = current()
                    TimePickerDialog(activity, { _, hour, minute ->
                        val chosen = LocalTime.of(hour, minute)
                        set(chosen)
                        text = chosen.format(timeFormat)
                    }, time.hour, time.minute, use24Hour).show()
                }
            }
    }

    fun onAudioChanged(id: String) { audioRefresh?.takeIf { it.first == id }?.second?.invoke() }

    private fun showSmsPreview(message: String?, subtitle: String) {
        val content = ui.card().apply {
            addView(ui.text(message ?: "This template produces an empty reply for this caller.", 16).apply {
                setTextIsSelectable(true)
            })
        }
        ui.sheet("Auto-reply SMS preview", content, subtitle = subtitle)
    }

    fun chooseContact() = pickPhoneContact("Add to Priority Circle", selected = ::editPriorityForCaller)

    fun editPriorityForCaller(person: PhoneContact) {
        val identity = PhoneIdentity(activity)
        val keys = person.numbers.map(identity::key).filter(String::isNotBlank).toSet()
        val prior = store.contacts().firstOrNull { contact ->
            contact.numbers.any { identity.key(it) in keys }
        }
        editContact(prior?.copy(name = person.name, numbers = person.numbers)
            ?: PriorityContact(name = person.name, label = "", numbers = person.numbers,
                always = false, emergency = false, modes = emptySet()), prior != null)
    }

    fun chooseRuleContact() = pickPhoneContact("Choose a contact", selected = ::selectRuleFromCaller)

    fun selectRuleFromCaller(person: PhoneContact) {
        val current = store.contactRule()
        val identity = PhoneIdentity(activity)
        val keys = person.numbers.map(identity::key).filter(String::isNotBlank).toSet()
        val sameContact = current?.takeIf { rule -> rule.numbers.any { identity.key(it) in keys } }
        engine.saveContactRule(sameContact?.copy(name = person.name, numbers = person.numbers)
            ?: ContactRule(person.name, person.numbers, current?.calls ?: CallPolicy.RING))
        activity.navigate(Page.CONTACT_RULE)
    }

    fun chooseContactPolicy(rule: ContactRule) {
        pickCallPolicy("Single-contact call policy", rule.calls, rule.declineSeconds) { policy, delay ->
            store.contactRule()?.takeIf { it.numbers == rule.numbers }?.let { current ->
                engine.saveContactRule(current.copy(calls = policy, declineSeconds = delay))
            }
            activity.reload()
        }
    }

    fun chooseReplyCooldown() {
        val current = store.options.smsCooldown
        val presets = ReplyCooldown.presets
        val customIndex = presets.size
        fun save(cooldown: ReplyCooldown) {
            engine.saveOptions(store.options.copy(smsCooldown = cooldown))
            activity.reload()
        }
        pick("SMS reply cooldown", presets.map { it.label } + "Custom minutes",
            presets.indexOf(current).takeIf { it >= 0 } ?: customIndex) { selection ->
            if (selection < customIndex) {
                save(presets[selection])
            } else {
                val body = ui.form()
                val minutes = ui.input((current.minutes ?: ReplyCooldown.THIRTY.minutes).toString(), "Minutes", numeric = true)
                field(body, "Cooldown in minutes", minutes)
                ui.sheet("Custom cooldown", body, actions = listOf(
                    SheetAction("Save", primary = true) { dialog ->
                        val value = positiveMinutes(minutes) ?: return@SheetAction
                        dialog.dismiss()
                        save(ReplyCooldown(value))
                    },
                    SheetAction("Cancel")
                ))
            }
        }
    }

    fun editEmergencySms() {
        val options = store.options
        val content = ui.form()
        content.addView(ui.note("Separate keywords with commas or new lines. Matches ignore capital letters."))
        val keywords = ui.input(options.smsKeywords.joinToString(", "), "URGENT, EMERGENCY, CALL ME", multiline = true)
        field(content, "Keywords and phrases", keywords)
        val lookback = ui.input(options.smsLookbackMinutes.toString(), "Minutes", numeric = true)
        field(content, "Recent call window in minutes", lookback)
        val breakthrough = ui.input(options.smsBreakthroughMinutes.toString(), "Minutes", numeric = true)
        field(content, "How long the caller can break through in minutes", breakthrough)
        ui.sheet("Emergency SMS settings", content, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                val recent = positiveMinutes(lookback) ?: return@SheetAction
                val grant = positiveMinutes(breakthrough) ?: return@SheetAction
                engine.saveOptions(store.options.copy(smsKeywords = emergencyKeywords(keywords.text.toString()),
                    smsLookbackMinutes = recent, smsBreakthroughMinutes = grant))
                dialog.dismiss()
                activity.reload()
            },
            SheetAction("Cancel")
        ))
    }

    fun editDefaultSmsTemplate() {
        val body = ui.form()
        body.addView(ui.note("Used when a mode or single-contact rule has no custom reply."))
        val input = ui.input(store.options.smsDefaultTemplate ?: DEFAULT_SMS_TEMPLATE,
            "Default auto-reply message", multiline = true).apply {
            filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
        }
        body.addView(input)
        body.addView(ui.space(6))
        body.addView(ui.smsPlaceholderChips(input, MODE_SMS_LIMIT))
        ui.sheet("Default SMS template", body, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                val template = input.text.toString().trim()
                if (template.isEmpty()) {
                    fail(input, "Enter a reply message")
                    return@SheetAction
                }
                engine.saveOptions(store.options.copy(smsDefaultTemplate = template))
                dialog.dismiss()
                activity.reload()
            },
            SheetAction("Cancel")
        ))
    }

    fun hardwareShortcuts(body: LinearLayout) {
        val shortcuts = store.shortcuts
        val sensor = activity.getSystemService(SensorManager::class.java)?.let(ShakeShortcutService::sensor)
        val hasAccess = HardwareKeyService.allowed(activity)
        fun save(update: HardwareShortcuts.() -> HardwareShortcuts, redraw: Boolean = true) {
            engine.saveShortcuts(store.shortcuts.update())
            if (redraw) activity.reload(keepScroll = true)
        }

        body.addView(ui.section("Hardware Shortcuts"))
        body.addView(ui.card().apply {
            addView(ui.text("Slot A · Focus quick-exit", 16, medium = true))
            val ready = if (shortcuts.focusGesture == FocusGesture.VOLUME) shortcuts.focusSequence.isNotEmpty()
                else sensor != null
            addView(ui.toggle("Enable Focus shortcut", shortcuts.focusEnabled) { enabled ->
                save({ copy(focusEnabled = enabled) }, redraw = false)
            }.apply { isEnabled = ready })
            addView(ui.note("Available while a Focus mode is running."))
            addView(ui.button(shortcuts.focusExit.label) {
                pick("Focus shortcut action", FocusExit.entries.map { it.label }, shortcuts.focusExit.ordinal) {
                    save({ copy(focusExit = FocusExit.entries[it]) })
                }
            })
            addView(ui.button(shortcuts.focusGesture.label) {
                pick("Focus shortcut gesture", FocusGesture.entries.map { it.label }, shortcuts.focusGesture.ordinal) { index ->
                    val gesture = FocusGesture.entries[index]
                    save({
                        val configured = if (gesture == FocusGesture.VOLUME) focusSequence.isNotEmpty() else sensor != null
                        copy(focusGesture = gesture, focusEnabled = focusEnabled && configured)
                    })
                }
            })
            if (shortcuts.focusGesture == FocusGesture.VOLUME) {
                addView(sequenceChips(shortcuts.focusSequence))
                addView(ui.button(recordLabel(shortcuts.focusSequence)) { recordVolumeSequence(ShortcutSlot.FOCUS) })
            } else {
                val labels = listOf("Low", "Medium", "High")
                addView(ui.button("Shake sensitivity · ${labels[shortcuts.sensitivity.ordinal]}") {
                    pick("Shake sensitivity", labels, shortcuts.sensitivity.ordinal) {
                        save({ copy(sensitivity = ShakeSensitivity.entries[it]) })
                    }
                })
                addView(ui.note(when {
                    sensor == null -> "Shake detection is unavailable on this phone."
                    !sensor.isWakeUpSensor -> "Wake the screen before shaking. This phone’s accelerometer may sleep with the display off."
                    else -> "Shake detection shows a status notification during an active Focus mode."
                }))
            }
        })
        body.addView(ui.space(8))
        body.addView(ui.card().apply {
            addView(ui.text("Slot B · Unknown Number Protection", 16, medium = true))
            addView(ui.toggle("Enable unknown-number shortcut", shortcuts.unknownEnabled) { enabled ->
                save({ copy(unknownEnabled = enabled) }, redraw = false)
            }.apply { isEnabled = shortcuts.unknownSequence.isNotEmpty() })
            addView(ui.note("Toggles protection even when Focus is off. One long pulse means on. Two short pulses mean off."))
            addView(sequenceChips(shortcuts.unknownSequence))
            addView(ui.button(recordLabel(shortcuts.unknownSequence)) { recordVolumeSequence(ShortcutSlot.UNKNOWN) })
        })
        body.addView(ui.space(8))
        body.addView(ui.card().apply {
            if (!hasAccess) {
                addView(ui.note("In Accessibility settings, enable PeaceMode hardware shortcuts to use recorded buttons outside the app. If Android blocks setup, check PeaceMode’s app info for Allow restricted settings."))
                addView(ui.button("Open Accessibility settings") { activity.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            } else addView(ui.note("Accessibility access is enabled. Volume buttons still adjust volume."))
            addView(ui.note("If buttons don’t register while asleep, wake the screen and try again. You can also add the Unknown Protection tile in Quick Settings."))
        })
    }

    private fun recordLabel(sequence: List<VolumePress>) = if (sequence.isEmpty()) "Record sequence" else "Re-record sequence"

    private fun sequenceChips(sequence: List<VolumePress>) = ui.row().apply {
        if (sequence.isEmpty()) addView(ui.note("No volume sequence recorded"))
        sequence.forEachIndexed { index, key ->
            if (index > 0) addView(ui.horizontalSpace(5))
            addView(ui.pill(key.label))
        }
    }

    private fun recordVolumeSequence(slot: ShortcutSlot) {
        val keys = mutableListOf<VolumePress>()
        var firstAt = 0L
        val body = ui.form()
        val chips = ui.col()
        val status = ui.note("Press your first volume button.")
        fun showSequence() {
            chips.removeAllViews()
            chips.addView(sequenceChips(keys))
        }
        body.addView(ui.note("Press volume up or down 2–4 times within two seconds."))
        body.addView(chips)
        body.addView(status)
        body.addView(ui.space(6))
        body.addView(ui.button("Clear recording") {
            keys.clear()
            status.text = "Press your first volume button."
            showSequence()
        })
        showSequence()
        val dialog = ui.sheet(if (slot == ShortcutSlot.FOCUS) "Record Slot A" else "Record Slot B", body,
            actions = listOf(SheetAction("Save sequence", primary = true) { sheet ->
                val current = store.shortcuts
                val other = if (slot == ShortcutSlot.FOCUS) current.unknownSequence else current.focusSequence
                if (keys.size < 2) {
                    status.text = "Record at least two presses."
                    return@SheetAction
                }
                if (volumeSequencesConflict(keys, other)) {
                    status.text = "This overlaps the other slot. Clear the recording and try another sequence."
                    return@SheetAction
                }
                val recorded = keys.toList()
                engine.saveShortcuts(if (slot == ShortcutSlot.FOCUS) current.copy(focusSequence = recorded)
                    else current.copy(unknownSequence = recorded))
                sheet.dismiss()
                activity.reload(keepScroll = true)
            }, SheetAction("Cancel")), onDismiss = { HardwareKeyService.setRecording(false) })
        dialog.setOnKeyListener { _, _, event ->
            val key = event.volumePress() ?: return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (keys.isEmpty()) firstAt = event.eventTime
                if (event.eventTime - firstAt > VOLUME_WINDOW_MS || keys.size == MAX_VOLUME_SEQUENCE) {
                    status.text = "Save this sequence or clear it to record again."
                } else {
                    keys += key
                    showSequence()
                    status.text = if (keys.size < 2) "Press at least one more button." else "Save sequence when ready."
                }
            }
            true
        }
        HardwareKeyService.setRecording(true)
    }

    fun editUnknownSms() {
        val body = ui.form()
        body.addView(ui.note("Leave blank to use the default unknown-number reply."))
        val input = ui.input(store.options.unknownSmsTemplate.orEmpty(), DEFAULT_UNKNOWN_SMS_TEMPLATE, multiline = true).apply {
            filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
        }
        fun draft() = input.text.toString().trim().takeIf(String::isNotEmpty)
        body.addView(input)
        body.addView(ui.space(8))
        body.addView(ui.button("Preview SMS") {
            showSmsPreview(renderUnknownSms(draft()), "Example for an unsaved caller.")
        })
        ui.sheet("Unknown-number SMS", body, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                engine.saveOptions(store.options.copy(unknownSmsTemplate = draft()))
                dialog.dismiss()
                activity.reload()
            },
            SheetAction("Cancel")
        ))
    }

    fun editUnknownDuration() {
        editDeclineCountdown(store.options.unknownDeclineSeconds) { seconds ->
            engine.saveOptions(store.options.copy(unknownDeclineSeconds = seconds))
            activity.reload()
        }
    }

    private fun editDeclineCountdown(current: Int, apply: (Int) -> Unit) {
        val body = ui.form()
        val seconds = ui.input(current.toString(), "Seconds", numeric = true)
        field(body, "Seconds before declining", seconds)
        body.addView(ui.note("Choose 1–$MAX_DECLINE_SECONDS seconds. Delayed decline requires PeaceMode as the default Phone app."))
        ui.sheet("Decline countdown", body, actions = listOf(
            SheetAction("Apply", primary = true) { dialog ->
                val value = whole(seconds, 1, MAX_DECLINE_SECONDS) ?: return@SheetAction
                dialog.dismiss()
                apply(value)
            },
            SheetAction("Cancel")
        ))
    }

    private fun positiveMinutes(field: EditText): Int? {
        val minutes = field.text.toString().toIntOrNull()?.takeIf { it > 0 }
        if (minutes == null) fail(field, "Enter positive whole minutes")
        return minutes
    }

    private fun pickCallPolicy(title: String, current: CallPolicy, delay: Int, select: (CallPolicy, Int) -> Unit) {
        pick(title, CallPolicy.entries.map { it.display(delay) }, current.ordinal) { index ->
            val policy = CallPolicy.entries[index]
            if (policy != CallPolicy.DELAYED_REJECT) {
                select(policy, delay)
            } else {
                editDeclineCountdown(delay) { select(policy, it) }
            }
        }
    }

    fun confirmCaptionSms(recipient: String, caption: String, send: (String) -> Unit) {
        val body = ui.form()
        val text = ui.input(caption, "Message", multiline = true).apply {
            maxLines = 5
            filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
        }
        body.addView(text)
        ui.sheet("Send caption as SMS", body, subtitle = "To $recipient", actions = listOf(
            SheetAction("Send SMS", primary = true) { sheet ->
                val message = text.text.toString().trim()
                if (message.isEmpty()) {
                    text.error = "Enter a message"
                } else {
                    sheet.dismiss()
                    send(message)
                }
            },
            SheetAction("Cancel")
        ))
    }

    fun pickSavedChatAttachment(chosen: (Attachment) -> Unit) {
        val rows = ui.form().apply { addView(ui.note("Loading attachments…")) }
        val sheet = ui.sheet("Chat attachments", rows, actions = listOf(SheetAction("Cancel")))
        activity.tasks.execute {
            val files = platformOr("Cannot read saved chat attachments", emptyList()) {
                store.chat.attachments().mapNotNull { it.attachment }.distinctBy { it.token }
            }
            activity.runOnUiThread {
                if (!sheet.isShowing || activity.isDestroyed) return@runOnUiThread
                rows.removeAllViews()
                if (files.isEmpty()) rows.addView(ui.note("No chat attachments yet."))
                for (file in files) {
                    rows.addView(ui.button("${file.name} · ${attachmentDetails(activity, file)}") {
                        sheet.dismiss()
                        chosen(file)
                    })
                    rows.addView(ui.space(6))
                }
            }
        }
    }

    fun pickPhoneContact(title: String, includeWithoutNumbers: Boolean = false, selected: (PhoneContact) -> Unit) {
        if (!activity.status().contacts) {
            activity.askContacts()
            return
        }
        val container = ui.form()
        val search = ui.input("", "Search contacts or phone numbers")
        container.addView(search)
        container.addView(ui.space(8))
        val results = ui.col()
        container.addView(results)
        results.addView(ui.note("Reading contacts…"))
        val dialog = ui.sheet(title, container, actions = listOf(SheetAction("Cancel")))
        activity.tasks.execute {
            val contacts = runCatching { readPhoneContacts(activity.contentResolver, includeWithoutNumbers) }
            activity.runOnUiThread {
                if (!dialog.isShowing || activity.isDestroyed) return@runOnUiThread
                val people = contacts.getOrElse {
                    results.removeAllViews()
                    results.addView(ui.note("Android could not read your contacts."))
                    return@runOnUiThread
                }
                fun showMatches(query: String) {
                    results.removeAllViews()
                    val match = people.asSequence().filter { person ->
                        phoneSearchMatches(query, person.name, null) ||
                            person.numbers.any { phoneSearchMatches(query, person.name, it) }
                    }.take(81).toList()
                    if (match.isEmpty()) results.addView(ui.note(if (includeWithoutNumbers) "No contacts match." else "No contacts with phone numbers match."))
                    match.take(80).forEach { person ->
                        results.addView(ui.row().apply {
                            setPadding(ui.dp(9), ui.dp(6), ui.dp(9), ui.dp(6))
                            background = ui.ripple(palette.raised, 12, palette.line)
                            addView(ContactAvatar(ui, 38).apply { bind(person) })
                            addView(ui.horizontalSpace(10))
                            addView(ui.text(person.name, 16, medium = true), ui.weighted())
                            with(ui) { makeButton { dialog.dismiss(); selected(person) } }
                        })
                        results.addView(ui.space(4))
                    }
                    if (match.size > 80) results.addView(ui.note("Search to narrow the list."))
                }
                showMatches(search.text.toString())
                search.watchText(::showMatches)
            }
        }
    }

    fun saveNewContact(prefill: String, committed: () -> Unit) {
        val body = ui.form()
        val name = contactNameField("")
        val phone = contactPhoneField(prefill)
        field(body, "Full Name", name)
        field(body, "Phone Number", phone)
        val tag = contactTagEditor(body, null)
        var selection: ContactAccount? = null
        val account = ui.button("Reading accounts…") {}.apply { isEnabled = false }
        field(body, "Save to Account", account)
        val sheet = ui.sheet("Save contact", body, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                val fullName = name.text.toString().trim()
                if (fullName.isEmpty()) {
                    fail(name, "Enter a name")
                    return@SheetAction
                }
                val number = readContactNumber(phone) ?: return@SheetAction
                val destination = selection ?: return@SheetAction
                val savedTag = tag.read()?.tag
                writeContact(dialog, committed, success = { "Saved $fullName" }) {
                    contactEditor.create(fullName, number, destination, savedTag)
                }
            },
            SheetAction("Cancel")
        ))
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        name.requestFocus()
        name.post { if (sheet.isShowing) activity.getSystemService(InputMethodManager::class.java)
            ?.showSoftInput(name, InputMethodManager.SHOW_IMPLICIT) }
        activity.tasks.execute {
            val accounts = platformOr("Cannot read writable contacts accounts", null) { contactEditor.availableAccounts() }
            activity.runOnUiThread {
                if (!sheet.isShowing || activity.isDestroyed) return@runOnUiThread
                if (accounts == null) {
                    account.text = "Couldn’t read contact accounts"
                    return@runOnUiThread
                }
                val labels = accounts.choices.map { it.label(accounts.local) }
                selection = accounts.choices.first()
                account.text = labels.first()
                account.isEnabled = true
                account.onPeaceClick {
                    pick("Save to Account", labels, accounts.choices.indexOf(selection)) {
                        selection = accounts.choices[it]
                        account.text = labels[it]
                    }
                }
            }
        }
    }

    fun addNumberToContact(number: String, committed: () -> Unit) {
        activity.withNativeContactAccess(Manifest.permission.READ_CONTACTS) {
            pickPhoneContact("Add to existing contact", includeWithoutNumbers = true) { person ->
                val reference = person.reference ?: return@pickPhoneContact
                writeContact(null, committed, success = { "Added number to ${it.displayName}" }) {
                    contactEditor.append(reference, number)
                }
            }
        }
    }

    fun editMatchingContact(people: List<PhoneContact>, committed: () -> Unit) {
        chooseMatchingContact("Edit", people) { person ->
            person.reference?.let { editSavedContact(it, committed) }
        }
    }

    fun chooseMatchingContact(action: String, people: List<PhoneContact>, chosen: (PhoneContact) -> Unit) {
        if (people.size == 1) return chosen(people.single())
        val labels = people.map { it.name + "\n" + it.numbers.joinToString(" · ") }
        pick("Choose contact to ${action.lowercase()}", labels, -1) { chosen(people[it]) }
    }

    fun confirmContactDeletion(person: PhoneContact, number: String, committed: () -> Unit) {
        val reference = person.reference ?: return
        readSavedContact("Delete contact", { contactEditor.previewRemoval(reference, number) }) { preview ->
            val body = ui.col().apply {
                addView(ui.headline(preview.name, 19))
                addView(ui.space(6))
                addView(ui.text(preview.numbers.joinToString("\n"), 16))
                addView(ui.space(12))
                val scope = if (preview.writable.size == 1) "the saved contact"
                    else "all ${preview.writable.size} linked, editable entries"
                addView(ui.note("This deletes $scope, including all saved numbers. Synced accounts may also remove it on other devices."))
                if (preview.hasReadOnly) addView(ui.note("Read-only entries will remain."))
                addView(ui.note("Your call history, messages, PeaceMode photos and rules will stay."))
            }
            ui.sheet("Delete contact?", body, actions = listOf(
                SheetAction("Delete", danger = true) { dialog ->
                    commitContact(dialog, committed) {
                        contactEditor.remove(preview)
                        if (preview.hasReadOnly) "Editable entries deleted. Read-only entries remain."
                        else "Contact deleted"
                    }
                },
                SheetAction("Cancel")
            ))
        }
    }

    private fun editSavedContact(reference: ContactReference, committed: () -> Unit) {
        readSavedContact("Edit contact", { contactEditor.read(reference) }) {
            showContactEditor(it, reference, committed)
        }
    }

    private fun <T> readSavedContact(title: String, read: () -> T, ready: (T) -> Unit) {
        activity.withNativeContactAccess(Manifest.permission.READ_CONTACTS) {
            val loading = ui.form().apply { addView(ui.note("Reading contact…")) }
            val progress = ui.sheet(title, loading, actions = listOf(SheetAction("Cancel")))
            activity.tasks.execute {
                val found = runCatching(read)
                activity.runOnUiThread {
                    if (!progress.isShowing || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    progress.dismiss()
                    found.fold(onSuccess = ready,
                        onFailure = { activity.toast(contactError(it)) })
                }
            }
        }
    }

    private fun showContactEditor(contact: EditableContact, reference: ContactReference, committed: () -> Unit) {
        val body = ui.form()
        body.addView(ui.contactPhotoControl(PhoneContact(contact.name, contact.phones.map { it.field.value }, reference)))
        if (contact.needsEditableEntry) {
            body.addView(ui.note("Saving creates an editable entry linked to this contact. Android can still show details from the original account."))
        }
        val name = contactNameField(contact.name)
        field(body, "Full Name", name)
        val tag = contactTagEditor(body, contact.relation?.tag)
        if (contact.relation?.field?.writable == false) {
            body.addView(ui.note("Android can continue to show the original tag from the read-only account."))
        }
        val list = ui.col()
        body.addView(list)
        val rows = mutableListOf<Pair<EditablePhone?, EditText>>()
        fun addRow(original: EditablePhone?) {
            val editor = contactPhoneField(original?.field?.value.orEmpty())
            val writable = contact.needsEditableEntry || original?.field?.writable != false
            editor.isEnabled = writable
            val container = ui.col()
            val type = original?.let { Phone.getTypeLabel(activity.resources, it.type, it.label).toString() }
            field(container, listOfNotNull("Phone Number", type, "Read-only".takeUnless { writable }).joinToString(" · "), editor)
            val entry = original to editor
            rows.add(entry)
            if (writable) container.addView(ui.button("Remove number") {
                rows.remove(entry)
                list.removeView(container)
            })
            list.addView(container)
        }
        contact.phones.forEach(::addRow)
        body.addView(ui.button("+ Add phone number") { addRow(null) })
        ui.sheet("Edit contact", body, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                val fullName = name.text.toString().trim()
                if (fullName.isBlank()) {
                    fail(name, "Enter a name")
                    return@SheetAction
                }
                val entries = mutableListOf<ContactNumberDraft>()
                for ((original, input) in rows) {
                    val value = original?.field?.value?.takeIf { it == input.text.toString() || !input.isEnabled }
                    if (value == null && original == null && input.text.isBlank()) continue
                    val number = value ?: readContactNumber(input) ?: return@SheetAction
                    entries.add(ContactNumberDraft(original, number))
                }
                if (contact.phones.isNotEmpty() && entries.isEmpty()) {
                    activity.toast("Keep at least one phone number.")
                    return@SheetAction
                }
                val tagChange = tag.read()
                writeContact(dialog, committed, success = { "Contact updated" }) {
                    contactEditor.edit(contact, fullName, entries, tagChange)
                }
            },
            SheetAction("Cancel")
        ))
    }

    private fun contactTagEditor(body: LinearLayout, original: ContactTag?): ContactTagEditor {
        val choices = ContactTag.presets
        val custom = ui.input(original?.takeUnless { it in choices }?.label.orEmpty(), "Custom tag").apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(60))
        }
        var index = if (original == null) 0 else choices.indexOf(original).let { if (it == -1) choices.size + 1 else it + 1 }
        val labels = listOf("None") + choices.map { it.label } + "Custom tag"
        val selector = ui.button(labels[index]) {}
        selector.onPeaceClick {
            pick("Relationship / Tag", labels, index) {
                index = it
                selector.text = labels[index]
                custom.visibility = if (index == labels.lastIndex) View.VISIBLE else View.GONE
            }
        }
        field(body, "Relationship / Tag", selector)
        custom.visibility = if (index == labels.lastIndex) View.VISIBLE else View.GONE
        body.addView(custom)
        return ContactTagEditor {
            val next = when (index) {
                0 -> null
                labels.lastIndex -> custom.text.toString().trim().takeIf(String::isNotEmpty)?.let { label ->
                    original?.takeIf { it.label == label } ?: ContactTag(label)
                }
                else -> choices[index - 1]
            }
            if (next == original) null else ContactTagChange(next)
        }
    }

    private class ContactTagEditor(val read: () -> ContactTagChange?)

    private fun contactPhoneField(value: String) = ui.input(value, "Phone Number").apply {
        inputType = InputType.TYPE_CLASS_PHONE
    }

    private fun contactNameField(value: String) = ui.input(value, "Full Name").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME or InputType.TYPE_TEXT_FLAG_CAP_WORDS
    }

    private fun readContactNumber(input: EditText): String? {
        val value = input.text.toString().trim()
        if (value.none(Char::isDigit)) {
            fail(input, "Enter a phone number")
            return null
        }
        return value
    }

    private fun writeContact(
        dialog: Dialog?, committed: () -> Unit, success: (ContactChange) -> String, operation: () -> ContactChange
    ) {
        commitContact(dialog, committed) { success(operation().also(activity::cacheContactChange)) }
    }

    private fun commitContact(dialog: Dialog?, committed: () -> Unit, operation: () -> String) {
        activity.withNativeContactAccess(Manifest.permission.WRITE_CONTACTS) {
            if (writingContact || dialog?.isShowing == false) return@withNativeContactAccess
            writingContact = true
            dialog?.setCanceledOnTouchOutside(false)
            activity.tasks.execute {
                val result = runCatching(operation)
                activity.runOnUiThread {
                    writingContact = false
                    if (activity.isDestroyed) return@runOnUiThread
                    result.fold(onSuccess = {
                        dialog?.dismiss()
                        committed()
                        activity.refreshContactViews()
                        activity.toast(it)
                    }, onFailure = {
                        dialog?.setCanceledOnTouchOutside(true)
                        activity.toast(contactError(it))
                    })
                }
            }
        }
    }

    private fun contactError(error: Throwable): String {
        if (error !is ContactEditException) Log.w("PeaceModeContacts", "Contacts provider operation failed", error)
        return when (error) {
            is ContactEditException -> error.message.orEmpty()
            is SecurityException -> "Allow Contacts access and Modify contacts to continue."
            is android.content.OperationApplicationException -> "Android couldn’t apply the changes. Reopen the contact and try again."
            is IllegalArgumentException -> "The Contacts provider rejected this change. Details are in the device log."
            else -> "Android couldn’t read or change this contact."
        }
    }

    fun editContact(person: PriorityContact, exists: Boolean = true) {
        val content = ui.form()
        content.addView(ui.note(person.numbers.joinToString(" · ")))
        var label = person.label
        val roles = listOf("", "Mom", "Dad", "Sister", "Brother", "Special person")
        val roleButton = ui.button(label.ifBlank { "Relationship label" }) {}
        roleButton.onPeaceClick {
            pick("Relationship", roles.map { it.ifBlank { "None" } }, roles.indexOf(label)) {
                label = roles[it]
                roleButton.text = label.ifBlank { "Relationship label" }
            }
        }
        content.addView(roleButton)
        val always = ui.toggle("Always Allowed", person.always)
        val urgent = ui.toggle("Emergency contact", person.emergency)
        content.addView(always)
        content.addView(urgent)
        content.addView(ui.section("Selected modes"))
        val selected = store.modes().associate { it.id to ui.toggle(it.name, it.id in person.modes) }
        selected.values.forEach { content.addView(it) }
        ui.sheet(person.name, content, actions = buildList {
            add(SheetAction("Save", primary = true) { dialog ->
                val next = person.copy(label = label, always = always.isChecked, emergency = urgent.isChecked,
                    modes = selected.filterValues { it.isChecked }.keys)
                store.setContacts(store.contacts().filterNot { it.id == person.id } + next)
                dialog.dismiss()
                activity.reload()
            })
            if (exists) {
                add(SheetAction("Remove", danger = true) { dialog ->
                    confirm("Remove ${person.name} from your circle?", "Remove this person’s Priority Circle exceptions.") {
                        store.setContacts(store.contacts().filterNot { it.id == person.id })
                        dialog.dismiss()
                        activity.reload()
                    }
                })
            }
            add(SheetAction("Cancel"))
        })
    }

    fun editEmergency() {
        val options = store.options
        val content = ui.form()
        val enabled = ui.toggle("Allow urgent repeat calls", options.repeatEnabled)
        content.addView(enabled)
        var trigger = options.repeatTrigger
        val choice = ui.button("Ring on call $trigger") {}
        choice.onPeaceClick {
            pick("When to allow the call", listOf("Second call", "Third call"), trigger - 2) {
                trigger = it + 2
                choice.text = "Ring on call $trigger"
            }
        }
        content.addView(choice)
        val window = ui.input(options.repeatMinutes.toString(), "1–30 minutes", numeric = true)
        field(content, "Repeat window in minutes", window)
        content.addView(ui.note("After one urgent repeat is allowed, further attempts from that number follow the mode policy until the window passes."))
        ui.sheet("Emergency override", content, actions = listOf(
            SheetAction("Save", primary = true) { dialog ->
                whole(window, 1, 30)?.let { minutes ->
                    engine.saveOptions(options.copy(repeatEnabled = enabled.isChecked,
                        repeatTrigger = trigger, repeatMinutes = minutes))
                    dialog.dismiss()
                    activity.reload()
                }
            },
            SheetAction("Cancel")
        ))
    }

    fun chooseQuickMode() {
        val modes = store.modes()
        if (modes.isEmpty()) return editMode(Mode.custom(), creating = true)
        pick("Quick Settings tile mode", modes.map { it.name }, modes.indexOfFirst { it.id == store.options.quickMode }) {
            engine.saveOptions(store.options.copy(quickMode = modes[it].id))
            activity.reload()
        }
    }

    fun manageInbox() {
        val content = ui.col()
        lateinit var sheet: Dialog
        content.addView(ui.button("Mark all as read") {
            sheet.dismiss()
            store.markRead()
            activity.reload()
        })
        content.addView(ui.space(6))
        content.addView(ui.button("Clear records older than 30 days") {
            sheet.dismiss()
            confirm("Clear older records?", "Remove screened-call records more than 30 days old.") {
                store.clearCalls(engine.now().wall - 30 * 24 * 60 * MINUTE)
                activity.reload()
            }
        })
        content.addView(ui.space(6))
        content.addView(ui.button("Clear all screened calls", danger = true) {
            sheet.dismiss()
            confirm("Clear all screened calls?", "This removes the screened-call entries from your PeaceMode inbox.") {
                store.clearCalls()
                activity.reload()
            }
        })
        sheet = ui.sheet("Manage inbox", content, actions = listOf(SheetAction("Cancel")))
    }

    fun showCall(event: CallEvent) {
        store.markRead(event.id)
        activity.reload()
        showCallDetails(event.name, event.number, event.time, store.callCount(event.id), event, null, null, false)
    }

    fun showRecentCall(call: DeviceCall, count: Int, contact: PhoneContact?, closeHistory: () -> Unit = {}) {
        call.event?.takeUnless { it.isRead }?.let {
            store.markRead(it.id)
            activity.reload()
        }
        showCallDetails(call.name, call.number, call.time, call.event?.let { store.callCount(it.id) } ?: count,
            call.event, call.type.label, contact, call.screened, closeHistory)
    }

    private fun showCallDetails(
        name: String?, number: String?, time: Long, count: Int, event: CallEvent?, direction: String?,
        contact: PhoneContact?, screened: Boolean, closeHistory: () -> Unit = {}
    ) {
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(java.util.Date(time))
        val content = ui.col()
        if (!number.isNullOrBlank()) {
            content.addView(ui.contactPhotoControl(contact ?: PhoneContact(name ?: number, listOf(number)), 78))
        }
        val badges = ui.row().apply {
            val status = event?.action?.label ?: if (screened) "PeaceMode screened" else direction.orEmpty()
            if (status.isNotBlank()) {
                val declined = event?.action == CallAction.DECLINED
                addView(ui.pill(status, filled = declined))
            }
        }
        val smsBadge = ui.pill("", filled = true).apply { visibility = View.GONE }
        badges.addView(ui.horizontalSpace(6))
        badges.addView(smsBadge)
        content.addView(badges)
        content.addView(ui.space(12))
        val mode = event?.activeMode ?: event?.mode?.takeUnless { event.reason == CallReason.SINGLE_CONTACT }
        content.addView(detailPair("Mode Active", mode ?: "—", "Rule Triggered",
            event?.reason?.label ?: if (screened) "PeaceMode screening" else "—"))
        content.addView(ui.space(7))
        content.addView(detailPair("Date / Time", date, "Call Count", count.toString()))
        content.addView(ui.space(14))
        val deliveryStatus = ui.text("", 14)
        val replyMessage = ui.text("", 14).apply { setTextIsSelectable(true) }
        fun updateSms(latest: CallEvent?) {
            val sms = latest?.smsReply
            smsBadge.text = sms?.label.orEmpty()
            smsBadge.visibility = if (sms != null) View.VISIBLE else View.GONE
            deliveryStatus.text = when (sms) {
                SmsReplyStatus.DELIVERED -> latest.smsDeliveredAt?.let { "Delivered · ${activity.formatDate(it)}" }
                    ?: sms.label
                SmsReplyStatus.QUEUED -> "Waiting for send result"
                else -> sms?.label ?: "No reply recorded"
            }
            replyMessage.text = latest?.smsMessage ?: "—"
        }
        content.addView(ui.card(12).apply {
            listOf("Policy Applied" to ui.text(event?.action?.label ?: "—", 14),
                "SMS Delivery Status" to deliveryStatus, "Auto-Reply Message" to replyMessage
            ).forEachIndexed { index, (label, value) ->
                if (index > 0) addView(ui.rule())
                addView(ui.row().apply {
                    gravity = Gravity.TOP
                    setPadding(0, ui.dp(9), 0, ui.dp(9))
                    addView(ui.text(label, 13, palette.muted, medium = true), ui.weighted())
                    addView(ui.horizontalSpace(12))
                    addView(value, ui.weighted())
                })
            }
        })
        lateinit var sheet: Dialog
        if (number != null) content.addView(contactActions(activity, this, number, contact) {
            sheet.dismiss()
            closeHistory()
        })
        if (contact != null) {
            content.addView(ui.space(10))
            content.addView(ui.button("Set Single-Contact Rule") {
                sheet.dismiss()
                selectRuleFromCaller(contact)
            })
            content.addView(ui.space(6))
            content.addView(ui.button("Add to Priority Circle") {
                sheet.dismiss()
                editPriorityForCaller(contact)
            })
        }
        val observer: () -> Unit = {
            val latest = event?.id?.let(store::callEvent) ?: event
            updateSms(latest)
        }
        observer()
        sheet = ui.sheet(name?.takeIf(String::isNotBlank) ?: "Unknown caller", content,
            subtitle = number ?: "Number unavailable", actions = buildList {
                if (number != null) add(SheetAction("Open dial pad", primary = true) { dialog ->
                    dialog.dismiss()
                    activity.openDialPad(number)
                })
                add(SheetAction("Done"))
            }, onDismiss = { CallerSms.observers.remove(observer) })
        if (event != null) CallerSms.observers.add(observer)
    }

    private fun detailPair(firstLabel: String, first: String, secondLabel: String, second: String) = ui.row().apply {
        fun cell(label: String, value: String) = ui.col().apply {
            background = ui.shape(palette.raised, 12)
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            addView(ui.text(label, 12, palette.muted, medium = true))
            addView(ui.space(5))
            addView(ui.text(value, 15, medium = true))
        }
        addView(cell(firstLabel, first), LinearLayout.LayoutParams(0, -1, 1f))
        addView(ui.horizontalSpace(7))
        addView(cell(secondLabel, second), LinearLayout.LayoutParams(0, -1, 1f))
    }

    private fun confirm(title: String, message: String, proceed: () -> Unit) {
        val content = ui.col().apply { addView(ui.note(message)) }
        ui.sheet(title, content, actions = listOf(
            SheetAction("Remove", danger = true) { dialog -> dialog.dismiss(); proceed() },
            SheetAction("Cancel")
        ))
    }

    private fun pick(title: String, choices: List<String>, checked: Int, selected: (Int) -> Unit) {
        val content = ui.col()
        lateinit var dialog: Dialog
        choices.forEachIndexed { index, choice ->
            content.addView(ui.button(choice, primary = index == checked) {
                dialog.dismiss()
                selected(index)
            }.apply { isSelected = index == checked })
            content.addView(ui.space(6))
        }
        dialog = ui.sheet(title, content, actions = listOf(SheetAction("Cancel")))
    }

    private fun field(parent: LinearLayout, title: String, control: android.view.View) {
        parent.addView(ui.text(title, 14, palette.muted, true).apply {
            setPadding(0, ui.dp(10), 0, ui.dp(6))
            control.id = android.view.View.generateViewId()
            labelFor = control.id
        })
        parent.addView(control)
    }

    private fun fail(field: EditText, text: String) {
        field.error = text
        field.requestFocus()
    }

    private fun whole(field: EditText, low: Int, high: Int): Int? {
        val value = field.text.toString().toIntOrNull()
        if (value == null || value !in low..high) {
            fail(field, "Enter $low–$high")
            return null
        }
        return value
    }

    private inner class DurationFields(val view: LinearLayout, val hours: EditText, val minutes: EditText) {
        fun setMinutes(value: Int) {
            hours.setText((value / 60).toString())
            minutes.setText((value % 60).toString())
        }

        fun read(): Int? {
            val h = whole(hours, 0, 24) ?: return null
            val m = whole(minutes, 0, 59) ?: return null
            val sum = h * 60 + m
            if (sum !in 1..MAX_DURATION) {
                fail(minutes, "Choose a duration from 1 minute to 24 hours")
                return null
            }
            return sum
        }
    }

    private fun durationFields(value: Int): DurationFields {
        val hours = ui.input((value / 60).toString(), "0", numeric = true)
        val minutes = ui.input((value % 60).toString(), "0", numeric = true)
        val row = ui.row().apply {
            addView(ui.col().apply { field(this, "Hours", hours) }, ui.weighted())
            addView(ui.horizontalSpace(8))
            addView(ui.col().apply { field(this, "Minutes", minutes) }, ui.weighted())
        }
        return DurationFields(row, hours, minutes)
    }

    private inner class ModeTimingFields(private val mode: Mode) {
        private val duration = durationFields(mode.minutes)
        private var wakeTime = mode.wakeTime ?: if (mode.id == Mode.SLEEP) LocalTime.of(7, 0)
            else LocalTime.now().plusHours(1).withSecond(0).withNano(0)
        private val exact = ui.toggle("Use exact end / wake-up time", mode.wakeTime != null)
        private val wake = ui.button("") {
            TimePickerDialog(activity, { _, hour, minute ->
                wakeTime = LocalTime.of(hour, minute)
                update()
            }, wakeTime.hour, wakeTime.minute, android.text.format.DateFormat.is24HourFormat(activity)).show()
        }
        val view = ui.col().apply {
            addView(exact)
            addView(duration.view)
            addView(wake)
        }

        init {
            exact.setOnCheckedChangeListener { _, _ -> update() }
            update()
        }

        private fun update() {
            duration.view.visibility = if (exact.isChecked) View.GONE else View.VISIBLE
            wake.visibility = if (exact.isChecked) View.VISIBLE else View.GONE
            wake.text = "End at ${activity.formatWakeTime(wakeTime)}"
        }

        fun useCountdown(minutes: Int) {
            exact.isChecked = false
            duration.setMinutes(minutes)
        }

        fun read(): Pair<Int, LocalTime?>? = if (exact.isChecked) mode.minutes to wakeTime
            else duration.read()?.let { it to null }

        fun remaining(now: Long): Long? = if (exact.isChecked) nextModeEnd(wakeTime, now, ZoneId.systemDefault()) - now
            else duration.read()?.times(MINUTE)
    }
}
