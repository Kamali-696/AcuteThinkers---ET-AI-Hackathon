package com.alertsphere.app

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny persistent event trail shown in the app's Diagnostics card.
 * Lets us see exactly which stage of the trigger chain ran on a real device
 * (screening fired? receiver fired? OFFHOOK seen? capture started?) without
 * needing adb/logcat access.
 */
object EventLog {
    private const val KEY = "event_log"
    private const val MAX_LINES = 40

    fun log(ctx: Context, msg: String) {
        val prefs = ctx.getSharedPreferences("alertsphere", Context.MODE_PRIVATE)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val existing = prefs.getString(KEY, "") ?: ""
        val lines = (listOf("$ts  $msg") +
                existing.split("\n").filter { it.isNotBlank() }).take(MAX_LINES)
        prefs.edit().putString(KEY, lines.joinToString("\n")).apply()
    }

    fun read(ctx: Context): List<String> {
        val prefs = ctx.getSharedPreferences("alertsphere", Context.MODE_PRIVATE)
        return (prefs.getString(KEY, "") ?: "")
            .split("\n").filter { it.isNotBlank() }
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences("alertsphere", Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }
}
