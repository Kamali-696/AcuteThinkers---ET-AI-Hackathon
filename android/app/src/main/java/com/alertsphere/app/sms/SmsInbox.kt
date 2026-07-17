package com.alertsphere.app.sms

import android.content.Context
import android.provider.Telephony

/** One inbox SMS plus its classification (filled in after the server responds). */
data class Sms(
    val id: String,
    val sender: String,
    val body: String,
    val date: Long,
    var label: String = "?",          // ham | spam | fraud | ?
    var category: String? = null,
    var reason: String? = null,
)

/**
 * Reads the device SMS inbox. Requires the READ_SMS runtime permission — the
 * Messages screen requests it on demand, so call-protection onboarding is not
 * blocked by an SMS permission the user may not want.
 */
object SmsInbox {
    fun read(ctx: Context, limit: Int = 60): List<Sms> {
        val out = ArrayList<Sms>()
        val cols = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY, Telephony.Sms.DATE)
        ctx.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI, cols, null, null,
            Telephony.Sms.DATE + " DESC"
        )?.use { c ->
            val iId = c.getColumnIndexOrThrow(Telephony.Sms._ID)
            val iAddr = c.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val iBody = c.getColumnIndexOrThrow(Telephony.Sms.BODY)
            val iDate = c.getColumnIndexOrThrow(Telephony.Sms.DATE)
            while (c.moveToNext() && out.size < limit) {
                val body = c.getString(iBody) ?: continue
                if (body.isBlank()) continue
                out.add(Sms(
                    id = c.getString(iId) ?: out.size.toString(),
                    sender = c.getString(iAddr) ?: "unknown",
                    body = body,
                    date = c.getLong(iDate)))
            }
        }
        return out
    }
}
