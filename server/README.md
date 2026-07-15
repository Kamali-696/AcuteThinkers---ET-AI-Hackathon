# AlertSphere — Real-Time Call Fraud Guardian (Server Brain)

Detects fraud and sensitive-information demands on live calls in ~3 seconds.
One WebSocket endpoint serves the web demo, the Android app, and future
telecom media-stream integration.

## Architecture

```
audio (PCM 16k mono) ──► faster-whisper STT ──► 20s sliding window
                                                    │
                              ┌─────────────────────┴────────────────────┐
                              ▼                                          ▼
                  Model A: sensitive-info detector          Model B: fraud classifier
                  (regex rules + MiniLM embeddings)         (MiniLM + LogisticRegression
                  OTP / PIN / CVV / Aadhaar / UPI /          safe|suspicious|fraud +
                  AnyDesk / money transfer ...)              digital-arrest stage tags)
                              └─────────────────────┬────────────────────┘
                                                    ▼
                                     risk fusion (escalation-only)
                                                    ▼
                                     JSON alerts ──► client UI
```

## Setup (one time)

```bash
cd server
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/python data/generate_synthetic.py     # build the dataset
.venv/bin/python training/train_fraud.py        # train Model B (~1 min)
```

## Run

```bash
.venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8000
```

First start downloads Whisper + MiniLM models (~1 GB total), then it's fast.

- Web demo:   http://localhost:8000  (allow microphone, press Start)
- Health:     http://localhost:8000/health

## Test without a microphone

```bash
.venv/bin/python test_call.py           # synthesized SCAM call (real audio via macOS `say`)
.venv/bin/python test_call.py --safe    # synthesized normal call — should stay green
.venv/bin/python test_call.py --text    # detector-only test, no audio
```

## WebSocket protocol (`/ws/analyze`)

Client → server: binary frames of raw PCM (16-bit LE, mono, 16 kHz), or JSON
text frames `{"type":"text","text":"..."}` / `{"type":"end"}`.
Server → client: `{"type":"ready"}`, then per-chunk
`{"type":"analysis", risk, transcript, classifier, stages, sensitive, alerts[]}`,
finally `{"type":"summary", ...}`.

Android app and telecom bridges speak this exact protocol — the AI core never
changes when the audio source changes.
