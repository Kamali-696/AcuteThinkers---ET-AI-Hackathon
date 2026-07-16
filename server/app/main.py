"""
AlertSphere real-time analysis server.

WebSocket protocol (ws://host:8000/ws/analyze):
  client -> server:
    binary frames : raw PCM audio, 16-bit signed LE, mono, 16 kHz
    text frames   : JSON control messages
                    {"type": "text", "text": "..."}   analyze text directly
                                                      (SMS mode / no-audio tests)
                    {"type": "end"}                   end of call/session
  server -> client (JSON):
    {"type": "ready"}                                 models loaded, start sending
    {"type": "analysis", ...fusion result...}         after each processed chunk
    {"type": "summary", ...}                          on session end

The SAME endpoint serves the web demo, the Android app, and (later) a telecom
media-stream bridge — only the audio source differs.

Monitor channel (ws://host:8000/ws/monitor): a read-only broadcast of every
/ws/analyze session happening anywhere — phone calls, the web demo, test
scripts — so the web console can show live activity from OTHER devices, not
just whatever microphone is running in that same browser tab.

Run:  uvicorn app.main:app --host 0.0.0.0 --port 8000
"""
from __future__ import annotations

import asyncio
import json
import logging
import uuid
from contextlib import asynccontextmanager
from pathlib import Path

import numpy as np
from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse

from . import discovery
from .detectors.fraud import TYPE_INFO, FraudClassifier
from .detectors.fusion import CallSession
from .detectors.sensitive import SensitiveDetector
from .stt import SAMPLE_RATE, SpeechToText

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("alertsphere")

WEB_DIR = Path(__file__).resolve().parents[1] / "web"

CHUNK_SECONDS = 2.5          # analysis granularity
CHUNK_SAMPLES = int(SAMPLE_RATE * CHUNK_SECONDS)

stt = SpeechToText(model_size="small")
sensitive = SensitiveDetector()
fraud = FraudClassifier()

# ---------------------------------------------------------------- monitor
# Every browser tab open on the console auto-subscribes here (no button
# needed) and gets a live feed of ALL analyze sessions — whichever device
# they come from — so the dashboard reflects real phone calls, not just
# whatever's happening in that one tab's own microphone.
monitor_clients: set[WebSocket] = set()


async def broadcast(event: dict) -> None:
    if not monitor_clients:
        return
    text = json.dumps(event)
    dead = []
    for client in monitor_clients:
        try:
            await client.send_text(text)
        except Exception:
            dead.append(client)
    for client in dead:
        monitor_clients.discard(client)


@asynccontextmanager
async def lifespan(app: FastAPI):
    discovery.start()
    log.info("Loading models (first run downloads them, please wait)...")
    await asyncio.to_thread(stt.load)
    await asyncio.to_thread(sensitive.load)
    await asyncio.to_thread(fraud.load, sensitive._model)  # share the embedder
    log.info("All models loaded. AlertSphere brain is live.")
    yield


app = FastAPI(title="AlertSphere", lifespan=lifespan)


@app.get("/")
async def index():
    return FileResponse(WEB_DIR / "index.html")


@app.get("/health")
async def health():
    return {"status": "ok", "stt": stt._model is not None,
            "fraud_clf": fraud._clf is not None}


@app.websocket("/ws/monitor")
async def ws_monitor(ws: WebSocket):
    """Read-only: the console connects here on page load (not tied to the
    Start Protection button) and receives every session's activity live."""
    await ws.accept()
    monitor_clients.add(ws)
    log.info("monitor client connected (%d total)", len(monitor_clients))
    try:
        while True:
            # No client messages expected; just detect disconnect.
            msg = await ws.receive()
            if msg.get("type") == "websocket.disconnect":
                break
    except WebSocketDisconnect:
        pass
    finally:
        monitor_clients.discard(ws)
        log.info("monitor client disconnected (%d total)", len(monitor_clients))


@app.websocket("/ws/analyze")
async def ws_analyze(ws: WebSocket):
    await ws.accept()
    session_id = uuid.uuid4().hex[:8]
    source = ws.client.host if ws.client else "unknown"
    session = CallSession(sensitive=sensitive, fraud=fraud)
    buffer = np.zeros(0, dtype=np.float32)
    processed_chunks = 0
    await ws.send_text(json.dumps({"type": "ready"}))
    log.info("session started [%s] from %s", session_id, source)
    await broadcast({"type": "session_started", "session_id": session_id, "source": source})

    async def analyze_text(text: str):
        nonlocal processed_chunks
        result = await asyncio.to_thread(session.add_transcript, text)
        processed_chunks += 1
        await ws.send_text(json.dumps({"type": "analysis", **result}))
        await broadcast({"type": "session_update", "session_id": session_id,
                         "source": source, **result})
        for a in result["alerts"]:
            log.warning("ALERT [%s] %s", result["risk"], a["title"])

    try:
        while True:
            msg = await ws.receive()
            if msg.get("type") == "websocket.disconnect":
                break

            # ---- binary: PCM audio
            if msg.get("bytes") is not None:
                buffer = np.concatenate([buffer, stt.pcm16_to_float(msg["bytes"])])
                while len(buffer) >= CHUNK_SAMPLES:
                    chunk, buffer = buffer[:CHUNK_SAMPLES], buffer[CHUNK_SAMPLES:]
                    text = await asyncio.to_thread(stt.transcribe, chunk)
                    if text:
                        log.info("heard [%s]: %s", session_id, text)
                    await analyze_text(text)

            # ---- text: control / direct-text analysis
            elif msg.get("text") is not None:
                try:
                    ctrl = json.loads(msg["text"])
                except json.JSONDecodeError:
                    continue
                if ctrl.get("type") == "text":
                    await analyze_text(ctrl.get("text", ""))
                elif ctrl.get("type") == "end":
                    # flush remainder
                    if len(buffer) > SAMPLE_RATE // 2:
                        text = await asyncio.to_thread(stt.transcribe, buffer)
                        await analyze_text(text)
                    summary = {
                        "type": "summary",
                        "risk": session.risk,
                        "scam_type": (TYPE_INFO[session.identified_type]["name"]
                                      if session.identified_type else None),
                        "sensitive_items": sorted(session.alerted_items),
                        "scam_stages": sorted(session.alerted_stages),
                        "chunks": processed_chunks,
                    }
                    await ws.send_text(json.dumps(summary))
                    await broadcast({"type": "session_ended", "session_id": session_id,
                                     "source": source, **summary})
                    break
    except WebSocketDisconnect:
        pass
    finally:
        log.info("session ended [%s]: risk=%s items=%s stages=%s",
                 session_id, session.risk, session.alerted_items, session.alerted_stages)
        await broadcast({"type": "session_closed", "session_id": session_id, "source": source,
                         "risk": session.risk})
