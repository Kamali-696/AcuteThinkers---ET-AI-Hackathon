"""
UDP discovery responder so the Android app can auto-find this server on
whatever local network it's on, without the user typing an IP address.
LAN-only, unauthenticated — matches this app's local-network threat model.

Protocol: phone broadcasts b"ALERTSPHERE_DISCOVER" to 255.255.255.255:47800;
this responder replies b"ALERTSPHERE_HERE" from its real address, and the
phone reads the server's IP directly off the reply packet's source address.
"""
import logging
import socket
import threading

log = logging.getLogger("alertsphere.discovery")

DISCOVERY_PORT = 47800
PROBE = b"ALERTSPHERE_DISCOVER"
REPLY = b"ALERTSPHERE_HERE"


def _serve():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
    except OSError as e:
        log.warning("discovery UDP bind failed on port %d: %s", DISCOVERY_PORT, e)
        return
    log.info("discovery responder listening on UDP %d", DISCOVERY_PORT)
    while True:
        try:
            data, addr = sock.recvfrom(1024)
            if data == PROBE:
                sock.sendto(REPLY, addr)
                log.info("discovery probe answered -> %s", addr)
        except OSError:
            break


def start():
    """Starts the UDP responder in a background daemon thread."""
    threading.Thread(target=_serve, daemon=True, name="discovery").start()
