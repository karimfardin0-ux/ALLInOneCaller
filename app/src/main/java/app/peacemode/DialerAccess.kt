package app.peacemode

import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager

internal fun holdsDialerRole(context: Context): Boolean {
    val phoneApp = platformOr("Cannot check Telecom's default Phone app", null) {
        context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage?.takeIf(String::isNotBlank)
    }
    return if (phoneApp != null) phoneApp == context.packageName else dialerRoleAssigned(context)
}

internal fun dialerRoleAssigned(context: Context): Boolean = platformOr("Cannot read default phone role", false) {
    context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true
}

internal fun telecomHasManagedCall(context: Context): Boolean = platformOr("Cannot check the managed call state", false) {
    context.getSystemService(TelecomManager::class.java)?.isInManagedCall == true
}

internal fun dialerRoleAvailable(context: Context): Boolean = platformOr("Cannot check default phone role", false) {
    context.getSystemService(RoleManager::class.java)?.isRoleAvailable(RoleManager.ROLE_DIALER) == true
}

internal fun fullScreenCallsAllowed(context: Context): Boolean =
    Build.VERSION.SDK_INT < 34 ||
        context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true

internal data class DialAccount(
    val handle: PhoneAccountHandle, val label: String, val slot: Int, val subscription: Int?
)

internal fun dialAccounts(context: Context): List<DialAccount> = platformOr("Cannot read available SIMs", emptyList()) {
    val telecom = context.getSystemService(TelecomManager::class.java) ?: return@platformOr emptyList()
    val active = activeSmsAccounts(context).orEmpty()
    val phones = context.getSystemService(TelephonyManager::class.java)
    telecom.callCapablePhoneAccounts.mapNotNull { handle ->
        val account = telecom.getPhoneAccount(handle) ?: return@mapNotNull null
        if (!account.isEnabled || !account.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)) return@mapNotNull null
        val sub = if (Build.VERSION.SDK_INT >= 30) platformOr("Cannot read calling SIM", null) {
            phones?.createForPhoneAccountHandle(handle)?.subscriptionId?.takeIf(::usableSmsId)
        } else null
        val sim = active.firstOrNull { it.id == sub }
        DialAccount(handle, sim?.label ?: account.label?.toString().orEmpty().trim(), sim?.slotIndex ?: -1, sub)
    }.distinctBy { it.handle }.sortedBy { if (it.slot < 0) Int.MAX_VALUE else it.slot }.let { found ->
        // On older devices the system can hide subscription details. The button still
        // carries the actual Telecom handle, never a slot number or a parsed account ID.
        val used = found.map { it.slot }.toMutableSet()
        found.map { entry ->
            if (entry.slot >= 0) entry else {
                val slot = (0..found.size).first { it !in used }
                used.add(slot)
                val title = "SIM ${slot + 1}"
                val name = entry.label.takeUnless { it.isBlank() || it == title }
                entry.copy(slot = slot, label = if (name == null) title else "$title · $name")
            }
        }.sortedBy { it.slot }
    }
}
