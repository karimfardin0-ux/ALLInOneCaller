package app.peacemode

import android.Manifest
import android.telephony.PhoneNumberUtils
import android.view.View
import android.widget.LinearLayout

internal fun contactActions(
    activity: MainActivity, forms: PeaceForms, number: String, known: PhoneContact? = null, committed: () -> Unit
): LinearLayout {
    val ui = activity.ui
    val actions = ui.col().apply { visibility = View.GONE }
    if (number.trimStart().startsWith("-")) return actions
    val destination = PhoneNumberUtils.extractNetworkPortion(number)?.takeIf { it.any(Char::isDigit) } ?: return actions
    activity.tasks.execute {
        val allowed = activity.hasAccess(Manifest.permission.READ_CONTACTS)
        val saved = if (allowed) {
            if (known?.reference != null) listOf(known) else platformOr("Cannot check whether this contact is saved", emptyList()) {
                findContactsByNumber(activity.contentResolver, destination, PhoneIdentity(activity)::key)
            }
        } else emptyList()
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            actions.addView(ui.space(8))
            if (saved.isNotEmpty()) {
                actions.addView(ui.button("Edit contact") { forms.editMatchingContact(saved, committed) })
                actions.addView(ui.space(8))
                actions.addView(ui.row().apply {
                    addView(ui.button("Share contact") {
                        forms.chooseMatchingContact("Share", saved) { shareContact(activity, it.name, number) }
                    }, ui.weighted())
                    addView(ui.horizontalSpace(8))
                    addView(ui.button("Delete contact", danger = true) {
                        forms.chooseMatchingContact("Delete", saved) {
                            forms.confirmContactDeletion(it, number, committed)
                        }
                    }, ui.weighted())
                })
            } else {
                actions.addView(ui.row().apply {
                    addView(ui.button("Save contact") { forms.saveNewContact(destination, committed) }, ui.weighted())
                    addView(ui.horizontalSpace(8))
                    addView(ui.button("Add to existing") { forms.addNumberToContact(destination, committed) }, ui.weighted())
                })
                actions.addView(ui.space(8))
                actions.addView(ui.button("Share number") { shareContact(activity, null, number) })
                if (!allowed) {
                    actions.addView(ui.space(6))
                    actions.addView(ui.button("Allow Contacts to edit or delete") {
                        activity.withNativeContactAccess(Manifest.permission.READ_CONTACTS) {
                            committed()
                            activity.refreshContactViews()
                            activity.toast("Reopen the number to manage its saved contacts.")
                        }
                    })
                }
            }
            actions.visibility = View.VISIBLE
        }
    }
    return actions
}
