package com.alertsphere.app.call

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log
import com.alertsphere.app.EventLog

/**
 * Secondary number source for the persistent ProtectionService (see that
 * class for the full architecture explanation). Fires for every incoming
 * call on devices whose dialer honors the call-screening role — some OEM
 * dialers skip it entirely, which is why PhoneStateReceiver exists as the
 * primary, more reliable source.
 *
 * This service used to call Context.startForegroundService() directly from
 * here to launch protection per-call. On real hardware that threw
 * ForegroundServiceStartNotAllowedException (starting a NEW foreground
 * service from a background system callback is not a reliably granted
 * exemption) — confirmed by testing. It no longer attempts that; it only
 * writes the caller info for the already-running guardian service to read.
 */
class CallScreenService : CallScreeningService() {

    override fun onScreenCall(details: Call.Details) {
        val number = details.handle?.schemeSpecificPart ?: ""
        // Always let the call through — we protect, we don't block.
        respondToCall(details, CallResponse.Builder().build())

        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        if (number.isEmpty()) return

        val known = isSavedContact(number)
        Log.i(TAG, "incoming call number=$number known=$known")
        EventLog.log(this, "ring from $number known=$known (screening)")

        getSharedPreferences("alertsphere", Context.MODE_PRIVATE).edit()
            .putString("pending_caller_number", number)
            .putLong("pending_caller_time", System.currentTimeMillis())
            .apply()
    }

    /** True if the number exists in the user's contacts. */
    private fun isSavedContact(number: String): Boolean = try {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        contentResolver.query(
            uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null
        )?.use { it.count > 0 } ?: false
    } catch (e: SecurityException) {
        Log.w(TAG, "no contacts permission, treating caller as unknown")
        false
    }

    companion object { private const val TAG = "AlertSphere.Screen" }
}
