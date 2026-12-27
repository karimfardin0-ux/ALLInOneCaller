package app.peacemode

import android.app.Dialog
import android.view.View

internal class ModeAlarmEditor(private val activity: MainActivity, initial: ModeAlarmOptions) {
    private val ui get() = activity.ui
    private var sound = initial.tone
    private var soundName = initial.toneName
    private val enable = ui.toggle("Ring alarm when mode ends", initial.enabled)
    private val ramp = ui.toggle("Gradual volume ramp", initial.gradual)
    private val vibrate = ui.toggle("Vibrate", initial.vibrate)
    private val controls = ui.col()
    private val soundButton = ui.button(soundLabel(), click = ::chooseSound)
    val view = ui.col().apply {
        addView(ui.section("Mode-end alarm"))
        addView(enable)
        addView(controls.apply {
            addView(soundButton)
            addView(ramp)
            addView(vibrate)
            addView(ui.note("Uses Android’s alarm volume. The volume ramp takes 30 seconds."))
            activity.wakeAlarmAccessIssue()?.let { issue ->
                addView(ui.note(issue))
                addView(ui.button("Open alarm access") { activity.askWakeAlarmAccess() })
            }
        })
        enable.setOnCheckedChangeListener { _, checked -> controls.visibility = if (checked) View.VISIBLE else View.GONE }
        controls.visibility = if (enable.isChecked) View.VISIBLE else View.GONE
    }

    fun value() = ModeAlarmOptions(enable.isChecked, sound, soundName, ramp.isChecked, vibrate.isChecked)

    private fun soundLabel() = "Alarm sound · ${soundName ?: "System default"}"

    private fun chooseSound() {
        lateinit var picker: Dialog
        val body = ui.form()
        val selection = ui.note(soundLabel())
        body.addView(selection)
        fun use(value: String?, label: String?) {
            sound = value
            soundName = label
            soundButton.text = soundLabel()
            selection.text = soundLabel()
        }
        body.addView(ui.button("Use system default") { activity.alarmPreview.close(); use(null, null) })
        body.addView(ui.button("Choose a device alarm sound") {
            activity.pickModeAlarmSound(sound, fromFile = false, ::use)
        })
        body.addView(ui.button("Choose an audio file") {
            activity.pickModeAlarmSound(sound, fromFile = true, ::use)
        })
        body.addView(ui.button("Preview sound") {
            activity.alarmPreview.start(sound, looping = false, gradual = false) {
                activity.toast("Android couldn’t preview the alarm sound.")
            }
        })
        body.addView(ui.button("Stop preview") { activity.alarmPreview.close() })
        picker = ui.sheet("Alarm sound", body, actions = listOf(SheetAction("Done") { picker.dismiss() }),
            onDismiss = { activity.alarmPreview.close() })
    }
}
