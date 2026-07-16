package com.alertsphere.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import javax.net.SocketFactory

/**
 * Network helpers for reaching the LAN server reliably during a call.
 *
 * The problem this solves: when a cellular call is answered, Android can move
 * the process's default network selection (e.g. briefly onto cellular), which
 * makes the server's Wi-Fi LAN IP suddenly unreachable — even though "Test
 * connection" worked seconds earlier while the app was in the foreground.
 *
 * Binding our sockets explicitly to the Wi-Fi network pins LAN traffic to
 * Wi-Fi regardless of what the call does to the default route. We do NOT
 * require the Wi-Fi to have internet capability, because venue/hackathon
 * Wi-Fi is often LAN-only (no internet) yet the server is right there on it.
 */
object Net {
    fun wifiSocketFactory(ctx: Context): SocketFactory? = wifiNetwork(ctx)?.socketFactory

    /** Best-effort: the currently-connected Wi-Fi network, or null. */
    private fun wifiNetwork(ctx: Context): android.net.Network? = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    } catch (e: Exception) {
        Log.w("AlertSphere.Net", "wifi lookup failed: ${e.message}")
        null
    }
}
