package com.alertsphere.app.call

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.alertsphere.app.EventLog

/**
 * Number source for the persistent ProtectionService. Every dialer fires the
 * PHONE_STATE broadcast on ringing (confirmed reliable by real-device
 * testing, unlike CallScreeningService which some OEM dialers skip
 * entirely). This receiver's ONLY job is to capture the incoming number the
 * instant it's available and hand it to the already-running guardian
 * service via SharedPreferences.
 *
 * It deliberately does NOT call startForegroundService() — that call is
 * what threw ForegroundServiceStartNotAllowedException on real hardware,
 * because starting a NEW foreground service from a background broadcast is
 * not a reliably granted exemption. ProtectionService is started exactly
 * once, from MainActivity while the app is in the foreground, and stays
 * alive listening for calls itself — this receiver just feeds it data.
 */
class PhoneStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Unconditional — logged before any filtering, so we can tell for
        // certain whether this receiver is invoked at all on a given device.
        EventLog.log(context, "receiver invoked: action=${intent.action}")

        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        if (state != TelephonyManager.EXTRA_STATE_RINGING) return

        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        EventLog.log(context, "ring broadcast: number=${number ?: "hidden"}")
        if (number == null) return // ProtectionService defaults to "armed" if no number arrives

        context.getSharedPreferences("alertsphere", Context.MODE_PRIVATE).edit()
            .putString("pending_caller_number", number)
            .putLong("pending_caller_time", System.currentTimeMillis())
            .apply()
    }
}
