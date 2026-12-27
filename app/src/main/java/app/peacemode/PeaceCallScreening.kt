package app.peacemode

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class PeaceCallScreening : CallScreeningService() {
    private val handler = Handler(Looper.getMainLooper())

    private fun respond(details: Call.Details, response: CallResponse): Boolean = try {
        respondToCall(details, response)
        true
    } catch (error: Exception) {
        Log.w(PeacePlatform.TAG, "Telecom screening response failed", error)
        false
    }

    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        if (details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) ||
            details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) ||
            details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)) {
            respond(details, CallResponse.Builder().build())
            return
        }
        val number = details.handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart
        if (number.isNullOrBlank()) {
            respond(details, CallResponse.Builder().build())
            return
        }

        // Snapshot on the main thread. The evaluator must not read the live call map.
        val waiting = PeaceInCallService.live?.hasConnectedLine() == true
        val answered = AtomicBoolean()
        val fallback = Runnable {
            if (answered.compareAndSet(false, true)) respond(details, CallResponse.Builder().build())
        }
        handler.postDelayed(fallback, 3_000L)
        IncomingRules.evaluator.execute {
            try {
                val rules = IncomingRules(this)
                val rule = rules.evaluate(number, waiting = waiting)
                if (rule == null || (waiting && rule.decision.action != CallAction.ALLOWED &&
                        !rules.stillApplies(rule))) {
                    fallback.run()
                    return@execute
                }
                val decision = rule.decision
                val response = when (decision.action) {
                    CallAction.ALLOWED -> CallResponse.Builder().build()
                    CallAction.SILENCED -> CallResponse.Builder().setSilenceCall(true).build()
                    CallAction.DECLINED -> CallResponse.Builder()
                        .setDisallowCall(true).setRejectCall(true)
                        .setSkipCallLog(false).setSkipNotification(true).build()
                }
                if (!answered.compareAndSet(false, true)) return@execute
                val responded = respond(details, response)
                // Even if the Telecom response failed, give the dialer the rejection
                // decision. Only the service that handled the call records and replies.
                if (responded || decision.action == CallAction.DECLINED) {
                    val account = platformOr("Incoming account unavailable", null) { details.accountHandle }
                    val screened = ScreenedCall(rule.copy(account = account))
                    IncomingRules.handoff.remember(details.creationTimeMillis, screened,
                        android.os.SystemClock.elapsedRealtime())
                    if (!responded) return@execute
                    IncomingRules.worker.execute {
                        screened.historyId = platformOr("Screening history unavailable", null) {
                            rules.record(screened.rule)
                        }
                    }
                }
            } catch (error: Exception) {
                Log.w(PeacePlatform.TAG, "Screening could not be completed", error)
                fallback.run()
            } finally {
                handler.removeCallbacks(fallback)
            }
        }
    }
}

internal class PhoneIdentity(private val context: Context) {
    private val region: String? by lazy {
        val telephony = context.getSystemService(TelephonyManager::class.java)
        listOf(
            runCatching { telephony?.simCountryIso }.getOrNull(),
            runCatching { telephony?.networkCountryIso }.getOrNull(),
            Locale.getDefault().country
        ).firstOrNull { !it.isNullOrBlank() }?.uppercase(Locale.ROOT)
    }

    fun key(number: String): String {
        val normalized = PhoneNumberUtils.normalizeNumber(PhoneNumberUtils.extractNetworkPortion(number))
        if (normalized.isNullOrBlank()) return ""
        val international = if (normalized.startsWith("00") && normalized.length > 5)
            "+" + normalized.drop(2) else normalized
        val country = region
        if (country != null) {
            val e164 = PhoneNumberUtils.formatNumberToE164(international, country)
            if (!e164.isNullOrBlank()) return e164
        }
        return if (country == "IN") indianNationalNumber(international)?.let { "+91$it" } ?: international
        else international
    }

    fun matches(number: String, saved: String): Boolean {
        val incoming = key(number)
        val stored = key(saved)
        if (incoming.isBlank() || stored.isBlank()) return false
        if (incoming == stored) return true
        if (!incoming.startsWith("+91") && !stored.startsWith("+91")) return false
        val local = indianNationalNumber(incoming)
        return local != null && local == indianNationalNumber(stored)
    }

    fun name(number: String): String? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }

    fun isStarred(key: String): Boolean {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        return platformOr("Cannot check starred contacts", false) {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(key))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.STARRED),
                null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) if (cursor.getInt(0) != 0) return@use true
                false
            } ?: false
        }
    }

    fun isSaved(normalizedNumber: String): Boolean? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return platformOr("Cannot look up incoming contact", null) {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(normalizedNumber))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID),
                null, null, null)?.use { it.moveToFirst() }
        }
    }
}
