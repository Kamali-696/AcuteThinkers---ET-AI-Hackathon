package com.alertsphere.app

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * One entry per required permission/setting. The onboarding wizard renders
 * these as a checklist: status, why it's needed, and a button that opens the
 * exact place to grant it. Setup is complete only when every item passes.
 */
data class SetupItem(
    val id: String,
    val title: String,
    val why: String,
    val isGranted: (Context) -> Boolean,
    val request: (Activity) -> Unit,
)

object SetupChecker {

    private const val REQ_PERMS = 100

    /**
     * Runtime-permission request that survives "Don't ask again": Android
     * silently ignores requestPermissions() once the user has permanently
     * denied, leaving the wizard stuck. We remember that we already asked;
     * if we asked before AND the system says it won't show a rationale
     * (= permanently denied), we deep-link to the app's settings page where
     * the user can actually grant it.
     */
    private fun runtime(activity: Activity, id: String, vararg perms: String) {
        val prefs = activity.getSharedPreferences("alertsphere", Context.MODE_PRIVATE)
        val askedBefore = prefs.getBoolean("asked_$id", false)
        val dialogStillPossible = perms.any {
            ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
        } || !askedBefore
        if (dialogStillPossible) {
            prefs.edit().putBoolean("asked_$id", true).apply()
            ActivityCompat.requestPermissions(activity, perms, REQ_PERMS)
        } else {
            activity.startActivity(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}")))
        }
    }

    private fun granted(ctx: Context, perm: String) =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    val items: List<SetupItem> = listOf(
        SetupItem(
            id = "mic",
            title = "Microphone access",
            why = "Required by Android to keep call protection running in the " +
                "background. The phone itself does not record — your computer " +
                "listens on speaker and does the detection.",
            isGranted = { granted(it, Manifest.permission.RECORD_AUDIO) },
            request = { runtime(it, "mic", Manifest.permission.RECORD_AUDIO) },
        ),
        SetupItem(
            id = "phone",
            title = "Phone state & call control",
            why = "To know when a call starts and ends, see the caller's number, and offer the End Call button on fraud alerts.",
            isGranted = {
                granted(it, Manifest.permission.READ_PHONE_STATE) &&
                granted(it, Manifest.permission.ANSWER_PHONE_CALLS) &&
                granted(it, Manifest.permission.READ_CALL_LOG)
            },
            request = {
                runtime(it, "phone", Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.ANSWER_PHONE_CALLS,
                    Manifest.permission.READ_CALL_LOG)
            },
        ),
        SetupItem(
            id = "contacts",
            title = "Contacts",
            why = "To know which callers are unknown. Calls from your saved contacts are never monitored.",
            isGranted = { granted(it, Manifest.permission.READ_CONTACTS) },
            request = { runtime(it, "contacts", Manifest.permission.READ_CONTACTS) },
        ),
        SetupItem(
            id = "notifications",
            title = "Notifications",
            why = "To show the protection status while a call is being guarded.",
            isGranted = {
                Build.VERSION.SDK_INT < 33 ||
                    granted(it, Manifest.permission.POST_NOTIFICATIONS)
            },
            request = {
                if (Build.VERSION.SDK_INT >= 33)
                    runtime(it, "notifications", Manifest.permission.POST_NOTIFICATIONS)
            },
        ),
        SetupItem(
            id = "screening",
            title = "Caller ID & spam app role",
            why = "Lets AlertSphere see incoming calls automatically and legally record during them. This is the same system role Truecaller uses.",
            isGranted = {
                val rm = it.getSystemService(RoleManager::class.java)
                rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
            },
            request = {
                val rm = it.getSystemService(RoleManager::class.java)
                it.startActivityForResult(
                    rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING), 101)
            },
        ),
        SetupItem(
            id = "overlay",
            title = "Display over other apps",
            why = "To show the red fraud warning ON TOP of your call screen while the call is still going on.",
            isGranted = { Settings.canDrawOverlays(it) },
            request = {
                it.startActivity(Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${it.packageName}")))
            },
        ),
        SetupItem(
            id = "battery",
            title = "Unrestricted battery",
            why = "So the phone doesn't kill AlertSphere in the middle of a call. Protection must survive in the background.",
            isGranted = {
                it.getSystemService(PowerManager::class.java)
                    .isIgnoringBatteryOptimizations(it.packageName)
            },
            request = {
                it.startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${it.packageName}")))
            },
        ),
    )

    fun allGranted(ctx: Context) = items.all { it.isGranted(ctx) }
}
