package app.peacemode

import android.app.Dialog
import android.text.InputFilter
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.Toast

internal fun PeaceUi.incomingReplySheet(
    number: String, accounts: List<SmsAccount>, initialSim: Int?,
    onSend: (CallReply) -> Unit, onDismiss: () -> Unit
): Dialog {
    var selected = initialSim
    val body = form()
    val choices = row()
    fun updateChoices() {
        choices.removeAllViews()
        accounts.forEach { account ->
            choices.addView(button(account.label, primary = account.id == selected) {
                selected = account.id
                updateChoices()
            }.apply { isSelected = account.id == selected }, weighted().apply { marginEnd = dp(4) })
        }
    }
    if (accounts.size > 1) {
        updateChoices()
        body.addView(choices)
    } else {
        selected = accounts.singleOrNull()?.id ?: initialSim
        body.addView(note(accounts.singleOrNull()?.label ?: "Android SMS SIM"))
    }
    body.addView(space(10))
    val messages = col()
    body.addView(messages)
    fun submit(text: String) {
        val sim = selected
        if (sim == null) {
            Toast.makeText(activity, "Choose a SIM first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (text.isNotBlank()) onSend(CallReply(number, text.trim(), sim))
    }
    for (text in listOf("Can't talk right now. What's up?", "I'll call you back soon.",
        "In a meeting/class, text me.")) {
        messages.addView(button(text) { submit(text) }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL })
        messages.addView(space(6))
    }
    messages.addView(button("Write your own…") {
        messages.removeAllViews()
        val input = input("", "Your reply", multiline = true).apply {
            filters = arrayOf(InputFilter.LengthFilter(MODE_SMS_LIMIT))
            minLines = 2
            maxLines = 4
        }
        messages.addView(input, LinearLayout.LayoutParams(-1, -2))
        messages.addView(space(8))
        val send = button("Decline & send", primary = true) { submit(input.text.toString()) }
        send.isEnabled = false
        input.watchText { send.isEnabled = input.text.isNotBlank() }
        messages.addView(send)
        input.requestFocus()
        input.post {
            if (input.isAttachedToWindow) activity.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    })
    return sheet("SMS reply", body, subtitle = "Choose a reply to decline and send to $number.",
        actions = listOf(SheetAction("Cancel")), onDismiss = onDismiss)
}
