# AlertSphere — Real-Time Call Fraud Guardian

**Stops fraud at the exact second the scammer asks for the OTP — on the call,
before a single rupee moves.**

India lost ₹1,776 crore to "digital arrest" scams in nine months of 2024.
Law enforcement gets evidence after the money is gone; AlertSphere intervenes
*during* the call.

## What it does

When an **unknown number** calls, the Android app automatically:
1. Detects the call via the system **call-screening role** (like Truecaller)
2. Switches to speaker when answered and streams audio to the AI brain
3. Transcribes speech in real time (**faster-whisper**)
4. Runs two models on a 20-second sliding window:
   - **Model A** — sensitive-info demand detector (OTP / PIN / CVV / Aadhaar /
     UPI / AnyDesk / "safe account" transfers) — regex rules + MiniLM embeddings
   - **Model B** — fraud conversation classifier (safe / suspicious / fraud)
     + digital-arrest stage tags (impersonation, threat, isolation, urgency,
     money demand)
5. Shows a **red warning over the call screen within ~3 seconds** of the
   demand being spoken, with an END CALL button

## Repo layout

```
server/    Python brain: FastAPI + WebSocket + STT + both models + web demo
           -> see server/README.md  (setup, run, tests)
android/   AlertSphere app: onboarding wizard, call screening, capture,
           overlay alerts -> see android/README.md
```

## Quick start (laptop demo, no phone needed)

```bash
cd server
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
.venv/bin/python data/generate_synthetic.py
.venv/bin/python training/train_fraud.py
.venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8000
# open http://localhost:8000  → press Start → read a scam script aloud
```

Or without a mic: `.venv/bin/python test_call.py` (synthesizes a scam call
as real audio and streams it like a phone would).

## Design principles

- **One WebSocket protocol** for web demo, Android app, and future telecom
  media-streams — the AI core never changes when the audio source changes
- **Escalation-only risk**: once a call turns suspicious it can't talk its
  way back to green
- **Explainable alerts**: every warning shows what was heard and why it fired
- **Privacy**: contacts' calls never monitored, audio never stored, always a
  visible notification, deployable on-premise
