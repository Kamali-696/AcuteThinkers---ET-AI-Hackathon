"""
UDP discovery responder so the Android app can auto-find this server on
whatever local network it's on, without the user typing an IP address.
LAN-only, unauthenticated — matches this app's local-network threat model.

Protocol: phone broadcasts b"ALERTSPHERE_DISCOVER" to 255.255.255.255:47800;
this responder replies b"ALERTSPHERE_HERE:<port>" from its real address, and
the phone reads the server's IP directly off the reply packet's source address
and the HTTP/WebSocket port off the payload.

IMPORTANT — readiness gating: the responder stays SILENT until the models are
loaded and the HTTP server is accepting connections (see `mark_ready`). This is
what prevents the classic failure where the phone "finds" the server within a
second of launch, taps Connect, and times out because uvicorn hasn't finished
its (sometimes slow, first-run-downloads) startup yet. Once we answer a probe,
a TCP connect to <ip>:<port> is guaranteed to succeed.
"""
import logging
import socket
import threading

log = logging.getLogger("alertsphere.discovery")

DISCOVERY_PORT = 47800
PROBE = b"ALERTSPHERE_DISCOVER"
REPLY_PREFIX = b"ALERTSPHERE_HERE"

_ready = threading.Event()
_http_port = 8000


def mark_ready() -> None:
    """Called once the models are loaded and the server is accepting
    connections. Only after this do we answer discovery probes."""
    _ready.set()
    log.info("discovery is now advertising the server (models ready)")


def _serve() -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
    except OSError as e:
        log.warning("discovery UDP bind failed on port %d: %s", DISCOVERY_PORT, e)
        return
    log.info("discovery responder listening on UDP %d (silent until ready)",
             DISCOVERY_PORT)
    reply = REPLY_PREFIX + f":{_http_port}".encode()
    while True:
        try:
            data, addr = sock.recvfrom(1024)
            if data != PROBE:
                continue
            if not _ready.is_set():
                # Server still starting up — stay silent so the phone doesn't
                # latch onto an address it can't yet TCP-connect to.
                log.info("discovery probe from %s ignored (not ready yet)", addr)
                continue
            sock.sendto(reply, addr)
            log.info("discovery probe answered -> %s (port %d)", addr, _http_port)
        except OSError:
            break


def start(http_port: int = 8000) -> None:
    """Starts the UDP responder in a background daemon thread. Stays silent
    until `mark_ready()` is called."""
    global _http_port
    _http_port = http_port
    threading.Thread(target=_serve, daemon=True, name="discovery").start()
