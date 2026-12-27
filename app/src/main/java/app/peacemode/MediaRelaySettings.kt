package app.peacemode

import android.app.Dialog
import android.text.InputType
import android.view.View

internal fun showMediaRelaySettings(activity: MainActivity) {
    val ui = activity.ui
    val current = MediaRelay.session(activity)
    val body = ui.form()
    body.addView(ui.note("Public links use tmp0.cc and expire after 7 days. Anyone with the link can open the attachment. The host can access uploaded files."))
    if (MediaRelay.usesVerifiedRelay(activity)) body.addView(ui.button("Use public links · tmp0.cc") {
        MediaRelay.chooseVerifiedRelay(activity, false)
        activity.toast("New attachments will use public links.")
    })
    if (current != null && !MediaRelay.usesVerifiedRelay(activity)) body.addView(ui.button("Use saved verified relay") {
        MediaRelay.chooseVerifiedRelay(activity, true)
        activity.toast("New attachments will use your verified relay.")
    })
    body.addView(ui.section("Optional custom relay"))
    body.addView(ui.note("Use a Node.js relay for carrier SMS links. The original PeaceMode relay additionally supports in-app media and synced deletion."))
    val address = ui.input(MediaRelay.savedOrigin(activity), "Relay HTTPS URL").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        typeface = ui.textStyle.bodyTypeface
    }
    val legacy = ui.toggle("Use original PeaceMode relay API", current?.node == false)
    val number = ui.input(MediaRelay.savedNumber(activity), "Your number with country code").apply {
        inputType = InputType.TYPE_CLASS_PHONE
        typeface = ui.textStyle.bodyTypeface
    }
    val code = ui.input("", "SMS verification code", numeric = true)
    val status = ui.note("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    var requested: Triple<String, String, Boolean>? = null
    lateinit var sheet: Dialog
    fun entered(): Triple<String, String, Boolean>? {
        val host = mediaRelayOrigin(address.text.toString())
        val phone = smsPhoneNumber(number.text.toString())?.let(PhoneIdentity(activity)::key).orEmpty()
        if (host == null) {
            status.text = "Enter the relay’s HTTPS URL."
            return null
        }
        if (!relayNumber.matches(phone)) {
            status.text = "Enter your phone number with its country code."
            return null
        }
        return Triple(host, phone, !legacy.isChecked)
    }
    if (current != null) body.addView(ui.pill("Verified · ${current.number}"))
    for (input in listOf(address, number)) body.addView(input)
    body.addView(legacy)
    lateinit var verify: View
    val request = ui.button("Send verification code") {
        val target = entered() ?: return@button
        val (host, phone, node) = target
        status.text = "Requesting a verification code…"
        verify.isEnabled = false
        MediaRelay.requestCode(host, phone, node) { error ->
            if (sheet.isShowing) {
                requested = if (error == null) target else null
                status.text = error ?: "Enter the code sent to $phone."
                verify.isEnabled = error == null
                code.visibility = if (error == null) View.VISIBLE else View.GONE
            }
        }
    }
    body.addView(request)
    body.addView(code.apply { visibility = View.GONE })
    verify = ui.button("Verify number", primary = true) {
        val selected = entered() ?: return@button
        if (selected != requested) {
            status.text = "Request a code for this relay and phone number first."
            return@button
        }
        val typed = code.text.toString().trim()
        if (typed.length !in 4..10 || typed.any { it !in '0'..'9' }) {
            status.text = "Enter the digits from your verification SMS."
            return@button
        }
        status.text = "Verifying your number…"
        verify.isEnabled = false
        request.isEnabled = false
        MediaRelay.verify(activity.applicationContext, selected.first, selected.second, typed, selected.third) { error ->
            if (sheet.isShowing && !activity.isDestroyed) {
                if (error == null) {
                    sheet.dismiss()
                    activity.toast("Internet media is ready.")
                } else {
                    status.text = error
                    verify.isEnabled = true
                    request.isEnabled = true
                }
            }
        }
    }.apply { isEnabled = false }
    body.addView(verify)
    body.addView(status)
    if (current != null) body.addView(ui.button("Disconnect relay", danger = true) {
        MediaRelay.signOut(activity)
        sheet.dismiss()
    })
    sheet = ui.sheet("Internet media setup", body, actions = listOf(SheetAction("Done")))
}
