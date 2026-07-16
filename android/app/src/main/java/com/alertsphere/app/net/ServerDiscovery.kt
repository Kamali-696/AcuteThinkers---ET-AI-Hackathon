package com.alertsphere.app.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * Finds the AlertSphere server on whatever local Wi-Fi the phone is
 * currently on — no manual IP entry needed, and it keeps working after
 * switching networks since it re-probes every time it's called.
 *
 * Broadcasts a UDP probe to every reachable broadcast address; the server's
 * discovery responder (server/app/discovery.py) replies from its real
 * address, and we read that address directly off the reply packet.
 *
 * Sends to BOTH the generic 255.255.255.255 AND the current interface's own
 * subnet-directed broadcast address (via NetworkInterface, which computes it
 * correctly without needing WifiManager/DhcpInfo — that API's netmask field
 * is unreliable on many real devices). This matters in practice: on one
 * large institutional Wi-Fi network tested here, 255.255.255.255 failed
 * with "no route to host" while the subnet-specific broadcast worked fine.
 */
object ServerDiscovery {
    private const val PORT = 47800
    private val PROBE = "ALERTSPHERE_DISCOVER".toByteArray()
    private const val REPLY = "ALERTSPHERE_HERE"

    /** Blocking network call — always invoke from a background thread.
     *  Returns a ready-to-use ws:// URL, or null if nothing answered. */
    fun discover(timeoutMs: Int = 2500): String? {
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = timeoutMs

                val targets = (subnetBroadcastAddresses() + "255.255.255.255").distinct()
                for (addr in targets) {
                    runCatching {
                        socket.send(DatagramPacket(PROBE, PROBE.size,
                            InetSocketAddress(addr, PORT)))
                    }
                }

                val buf = ByteArray(64)
                val reply = DatagramPacket(buf, buf.size)
                socket.receive(reply)
                val text = String(reply.data, 0, reply.length)
                if (text != REPLY) return null
                "ws://${reply.address.hostAddress}:8000/ws/analyze"
            }
        } catch (e: Exception) {
            null
        }
    }

    /** The Wi-Fi interface's own directed broadcast address (e.g.
     *  10.31.31.255 on a 10.31.0.0/19 network) — reliable across devices,
     *  and the one that actually gets through on networks that block the
     *  generic 255.255.255.255. */
    private fun subnetBroadcastAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.interfaceAddresses.asSequence() }
            .mapNotNull { it.broadcast?.hostAddress }
            .toList()
    } catch (e: Exception) {
        emptyList()
    }
}
