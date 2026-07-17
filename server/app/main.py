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

The SAME endpoint serves the web demo and (later) a telecom media-stream
bridge — only the audio source differs.

Phone channel (ws://host:8000/ws/phone): the Android app connects here while
open and sends {"type":"call_started"} / {"type":"call_ended"} as its call
state changes. The phone does NOT send audio — instead THIS computer captures
its own microphone (the call is on speaker) while a call is active, runs the
same pipeline, and pushes {"type":"analysis", ...} + alerts back to the phone.
This is what avoids Android's in-call microphone restriction entirely.

Monitor channel (ws://host:8000/ws/monitor): a read-only broadcast of every
session happening anywhere — phone calls, the web demo, test scripts — so the
web console shows live activity from OTHER devices, not just whatever
microphone is running in that same browser tab.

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
from pydantic import BaseModel

from . import discovery, mic
from .detectors.fraud import TYPE_INFO, FraudClassifier
from .detectors.fusion import CallSession
from .detectors.sensitive import SensitiveDetector
from .detectors.sms import SmsClassifier
from .stt import SAMPLE_RATE, SpeechToText

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("alertsphere")

WEB_DIR = Path(__file__).resolve().parents[1] / "web"

CHUNK_SECONDS = 2.5          # analysis granularity
CHUNK_SAMPLES = int(SAMPLE_RATE * CHUNK_SECONDS)

stt = SpeechToText(model_size="small")
sensitive = SensitiveDetector()
fraud = FraudClassifier()
sms = SmsClassifier()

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


# ---------------------------------------------------------------- listener
# The phone puts the call on speaker; THIS computer's microphone hears the
# caller. A phone connected on /ws/phone tells us when its call starts/ends;
# while a call is active we capture the laptop mic here, run the same STT +
# fraud pipeline, and push alerts straight back down to the phone. The phone
# records nothing — which is exactly why this sidesteps Android's in-call
# microphone restriction entirely.
class Listener:
    def __init__(self) -> None:
        self._mic = mic.LaptopMic()
        self._session: CallSession | None = None
        self._task: asyncio.Task | None = None
        self._id: str | None = None
        self.subscribers: set[WebSocket] = set()
        self.running = False

    async def ensure_running(self) -> None:
        if self.running:
            return
        self._session = CallSession(sensitive=sensitive, fraud=fraud)
        self._id = uuid.uuid4().hex[:8]
        try:
            await asyncio.to_thread(self._mic.start)
        except mic.MicUnavailable as e:
            log.error("cannot open laptop mic: %s", e)
            await self._send_all({"type": "listen_error", "message": str(e)})
            self.running = False
            return
        self.running = True
        self._task = asyncio.create_task(self._loop())
        log.info("listening on laptop mic [%s]", self._id)
        await broadcast({"type": "session_started", "session_id": self._id,
                         "source": "Phone call \u00b7 on speaker"})

    async def stop(self) -> None:
        if not self.running:
            return
        self.running = False
        if self._task:
            self._task.cancel()
            self._task = None
        await asyncio.to_thread(self._mic.stop)
        risk = self._session.risk if self._session else "safe"
        log.info("stopped listening [%s]: risk=%s", self._id, risk)
        await broadcast({"type": "session_closed", "session_id": self._id,
                         "source": "Phone call \u00b7 on speaker", "risk": risk})

    async def _loop(self) -> None:
        assert self._session is not None
        buffer = np.zeros(0, dtype=np.float32)
        try:
            while self.running:
                block = await asyncio.to_thread(self._mic.get_blocking, 1.0)
                if len(block):
                    buffer = np.concatenate([buffer, block])
                while len(buffer) >= CHUNK_SAMPLES:
                    chunk, buffer = buffer[:CHUNK_SAMPLES], buffer[CHUNK_SAMPLES:]
                    text = await asyncio.to_thread(stt.transcribe, chunk)
                    if text:
                        log.info("heard [%s]: %s", self._id, text)
                    result = await asyncio.to_thread(self._session.add_transcript, text)
                    await self._send_all({"type": "analysis", **result})
                    await broadcast({"type": "session_update", "session_id": self._id,
                                     "source": "Phone call \u00b7 on speaker", **result})
                    for a in result["alerts"]:
                        log.warning("ALERT [%s] %s", result["risk"], a["title"])
        except asyncio.CancelledError:
            pass
        except Exception:
            log.exception("listener loop crashed")

    async def _send_all(self, obj: dict) -> None:
        text = json.dumps(obj)
        dead = []
        for ws in self.subscribers:
            try:
                await ws.send_text(text)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.subscribers.discard(ws)


listener = Listener()


@asynccontextmanager
async def lifespan(app: FastAPI):
    # Start the discovery listener now, but it stays SILENT until models are
    # loaded (discovery.mark_ready below). This guarantees that when the phone
    # "finds" the server, a TCP connect will actually succeed — closing the
    # race where the app latched onto the address mid-startup and timed out.
    discovery.start(http_port=8000)
    log.info("Loading models (first run downloads them, please wait)...")
    await asyncio.to_thread(stt.load)
    await asyncio.to_thread(sensitive.load)
    await asyncio.to_thread(fraud.load, sensitive._model)  # share the embedder
    try:
        await asyncio.to_thread(sms.load, sensitive._model)
        log.info("SMS spam classifier loaded.")
    except FileNotFoundError:
        log.warning("SMS model not found — run training/train_sms.py. "
                    "/sms/classify will be unavailable until then.")
    log.info("All models loaded. AlertSphere brain is live.")
    # Verify the laptop mic can actually capture — this is the whole
    # detection input now, so fail loudly at startup rather than silently
    # during a live demo.
    peak = await asyncio.to_thread(mic.self_test, 0.8)
    if peak < 0:
        log.warning("MIC CHECK: could not capture from the microphone. Grant "
                    "microphone permission to your terminal/IDE in System "
                    "Settings > Privacy & Security > Microphone.")
    elif peak < 0.005:
        log.warning("MIC CHECK: microphone opened but heard near-silence "
                    "(peak=%.3f). If detection stays silent, check the mic "
                    "permission and input device.", peak)
    else:
        log.info("MIC CHECK OK: laptop microphone is capturing (peak=%.3f).", peak)
    # Everything is up and uvicorn is accepting connections — start answering
    # discovery probes so the phone only ever connects to a ready server.
    discovery.mark_ready()
    yield


app = FastAPI(title="AlertSphere", lifespan=lifespan)


@app.get("/")
async def index():
    return FileResponse(WEB_DIR / "index.html")


SERVER_VERSION = "4.0-ml-sms"


@app.get("/health")
async def health():
    # `version` + `phone_channel` let the app confirm it is talking to a
    # server new enough to have the /ws/phone endpoint. An old server would
    # still answer /health (so "Test connection" passed) but reject /ws/phone.
    return {"status": "ok", "version": SERVER_VERSION, "phone_channel": True,
            "stt": stt._model is not None,
            "fraud_clf": fraud._clf is not None,
            "sms_clf": sms.ready,
            "listening": listener.running}


# ---------------------------------------------------------------- SMS spam
class SmsIn(BaseModel):
    id: str | None = None
    sender: str | None = None
    body: str


class SmsBatchIn(BaseModel):
    messages: list[SmsIn]


@app.post("/sms/classify")
async def sms_classify(batch: SmsBatchIn):
    """Classify a batch of SMS as ham / spam / fraud with an explainable reason.
    The phone reads its own inbox and sends the message bodies here; nothing is
    stored server-side."""
    if not sms.ready:
        return {"error": "sms model not loaded", "results": []}
    msgs = [{"id": m.id, "sender": m.sender, "body": m.body} for m in batch.messages]
    results = await asyncio.to_thread(sms.classify_batch, msgs)
    return {"results": results}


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


@app.websocket("/ws/phone")
async def ws_phone(ws: WebSocket):
    """The phone connects here for the whole time the app is open. It sends
    control messages as its call state changes and receives live analysis +
    alerts. The audio is captured on THIS computer's mic, not the phone."""
    await ws.accept()
    source = ws.client.host if ws.client else "unknown"
    await ws.send_text(json.dumps({"type": "ready"}))
    log.info("phone connected from %s", source)
    try:
        while True:
            msg = await ws.receive()
            if msg.get("type") == "websocket.disconnect":
                break
            if msg.get("text") is None:
                continue
            try:
                ctrl = json.loads(msg["text"])
            except json.JSONDecodeError:
                continue
            kind = ctrl.get("type")
            if kind == "call_started":
                listener.subscribers.add(ws)
                await listener.ensure_running()
                await ws.send_text(json.dumps(
                    {"type": "listening", "active": listener.running}))
                log.info("phone %s reported call_started", source)
            elif kind == "call_ended":
                listener.subscribers.discard(ws)
                log.info("phone %s reported call_ended", source)
                if not listener.subscribers:
                    await listener.stop()
    except WebSocketDisconnect:
        pass
    finally:
        listener.subscribers.discard(ws)
        if not listener.subscribers and listener.running:
            await listener.stop()
        log.info("phone disconnected from %s", source)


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
