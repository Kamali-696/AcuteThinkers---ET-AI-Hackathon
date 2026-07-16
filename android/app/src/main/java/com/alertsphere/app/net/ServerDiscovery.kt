package com.alertsphere.app.net

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * Finds the AlertSphere server on whatever local Wi-Fi the phone is currently
 * on — no manual IP entry needed, and it keeps working after switching
 * networks since it re-probes every time it's called.
 *
 * Broadcasts a UDP probe to every reachable broadcast address; the server's
 * discovery responder (server/app/discovery.py) replies from its real address
 * with "ALERTSPHERE_HERE:<port>". We read the IP off the packet's source
 * address and the port off the payload, so the app never hard-codes 8000.
 *
 * The responder only answers once the server is fully started (models loaded,
 * accepting connections), so a successful discover() means a TCP connect will
 * actually succeed — no more "found it but Connect times out".
 *
 * Sends to BOTH 255.255.255.255 AND the interface's own subnet-directed
 * broadcast (via NetworkInterface, reliable across devices): on some large
 * institutional Wi-Fi networks 255.255.255.255 fails with "no route to host"
 * while the subnet-specific broadcast works fine.
 */
object ServerDiscovery {
    private const val PORT = 47800
    private val PROBE = "ALERTSPHERE_DISCOVER".toByteArray()
    private const val REPLY_PREFIX = "ALERTSPHERE_HERE"
    private const val TAG = "AlertSphere.Discover"

    /** Blocking network call — always invoke from a background thread.
     *  Returns a ready-to-use ws:// URL, or null if nothing answered.
     *  Retries a few short rounds because the first UDP broadcast is
     *  occasionally dropped on a busy network. */
    fun discover(totalTimeoutMs: Int = 3000): String? {
        val deadline = System.currentTimeMillis() + totalTimeoutMs
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val targets = (subnetBroadcastAddresses() + "255.255.255.255").distinct()
                while (System.currentTimeMillis() < deadline) {
                    for (addr in targets) {
                        runCatching {
                            socket.send(DatagramPacket(PROBE, PROBE.size,
                                InetSocketAddress(addr, PORT)))
                        }
                    }
                    // Listen for a valid reply for up to ~700ms, then re-probe.
                    val roundEnd = System.currentTimeMillis() + 700
                    while (System.currentTimeMillis() < roundEnd) {
                        socket.soTimeout = (roundEnd - System.currentTimeMillis())
                            .coerceIn(1, 700).toInt()
                        val buf = ByteArray(64)
                        val reply = DatagramPacket(buf, buf.size)
                        try {
                            socket.receive(reply)
                        } catch (e: java.net.SocketTimeoutException) {
                            break // re-probe
                        }
                        val text = String(reply.data, 0, reply.length)
                        if (!text.startsWith(REPLY_PREFIX)) continue
                        val port = text.substringAfter(':', "8000").trim()
                            .toIntOrNull() ?: 8000
                        val url = "ws://${reply.address.hostAddress}:$port/ws/phone"
                        Log.i(TAG, "discovered $url")
                        return url
                    }
                }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "discovery failed: ${e.message}")
            null
        }
    }

    /** The Wi-Fi interface's own directed broadcast address (e.g.
     *  10.31.31.255 on a 10.31.0.0/19 network) — reliable across devices, and
     *  the one that gets through on networks that block 255.255.255.255. */
    private fun subnetBroadcastAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses.asSequence() }
            .mapNotNull { it.broadcast?.hostAddress }
            .toList()
    } catch (e: Exception) {
        emptyList()
    }
}
