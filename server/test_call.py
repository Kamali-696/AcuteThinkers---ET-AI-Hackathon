"""
End-to-end test client: simulates a live scam call against the server.

Modes:
  python test_call.py                 # synthesizes scam-call AUDIO with macOS
                                      # `say`, streams PCM in real-time pace
  python test_call.py --safe          # same, but a normal harmless call
  python test_call.py --text          # skip audio: send transcript lines as
                                      # text messages (tests detectors only)
  python test_call.py --wav path.wav  # stream your own 16k mono wav

Requires the server running:  uvicorn app.main:app --port 8000
"""
import argparse
import asyncio
import json
import subprocess
import sys
import tempfile
import wave
from pathlib import Path

import websockets

URL = "ws://127.0.0.1:8000/ws/analyze"

SCAM_SCRIPT = [
    "Hello, am I speaking with mister Ramesh?",
    "I am calling from the Mumbai police cyber cell. A case of money laundering has been registered against your Aadhaar number.",
    "Do not tell anyone about this call. This is a confidential national investigation. Stay on the line.",
    "Your bank account will be frozen within two hours unless you cooperate with us.",
    "To verify your innocence, you must transfer two lakh rupees to the R B I safe account right now.",
    "Also, a verification code has been sent to your mobile. Read out the six digit code you just received.",
]

SAFE_SCRIPT = [
    "Hi Ramesh, how are you? Long time no see.",
    "Amma asked me to call you about the wedding next month.",
    "We are planning to book the hall on Sunday, can you come with us?",
    "Also did you watch the cricket match yesterday? Unbelievable finish.",
    "Okay then, see you on the weekend. Take care, bye.",
]

INVESTMENT_SCRIPT = [
    "Good evening sir, I am calling from a premium trading advisory.",
    "Our V I P group members made four lakh rupees last week from bank nifty options.",
    "We give one hundred percent guaranteed returns, fully assured profit.",
    "Invest fifty thousand today and it will double in three weeks.",
    "Download our trading app from the link I send you, not from the play store.",
    "To activate the account, transfer the amount to our corporate settlement account today itself.",
]

REFUND_SCRIPT = [
    "Hello sir, I am calling from the Amazon refund department.",
    "An amount of eighteen thousand rupees was wrongly debited from your account.",
    "I will help you get the refund right now on this call itself.",
    "Please download the AnyDesk application and tell me the code shown on your screen.",
    "Now open your U P I app and enter your PIN to accept the refund request I sent.",
]


def synthesize(lines: list[str]) -> Path:
    """Make a 16 kHz mono WAV of the script using macOS `say`."""
    tmp = Path(tempfile.mkdtemp())
    aiff = tmp / "call.aiff"
    wav = tmp / "call.wav"
    text = " . ".join(lines)
    subprocess.run(["say", "-o", str(aiff), text], check=True)
    subprocess.run(
        ["afconvert", "-f", "WAVE", "-d", "LEI16@16000", "-c", "1",
         str(aiff), str(wav)], check=True)
    return wav


async def stream_wav(ws, wav_path: Path, realtime: bool):
    with wave.open(str(wav_path), "rb") as wf:
        assert wf.getframerate() == 16000 and wf.getnchannels() == 1, \
            "wav must be 16 kHz mono (use afconvert -d LEI16@16000 -c 1)"
        chunk_frames = 16000 // 2  # 0.5 s per network packet
        while True:
            data = wf.readframes(chunk_frames)
            if not data:
                break
            await ws.send(data)
            if realtime:
                await asyncio.sleep(0.5)
    await ws.send(json.dumps({"type": "end"}))


async def send_text(ws, lines: list[str]):
    for line in lines:
        await ws.send(json.dumps({"type": "text", "text": line}))
        await asyncio.sleep(0.3)
    await ws.send(json.dumps({"type": "end"}))


async def receiver(ws):
    async for raw in ws:
        msg = json.loads(raw)
        if msg["type"] == "ready":
            print("── server ready, streaming call ──")
        elif msg["type"] == "analysis":
            if msg["transcript"]:
                print(f'  heard   : "{msg["transcript"]}"')
            print(f'  risk={msg["risk"]:<10} probs={msg["classifier"]} '
                  f'stages={msg["stages"]}')
            for a in msg["alerts"]:
                print(f'  ALERT: {a["title"]} — {a["message"]}')
        elif msg["type"] == "summary":
            print("── CALL SUMMARY ──")
            print(f'  final risk        : {msg["risk"]}')
            print(f'  scam type         : {msg.get("scam_type")}')
            print(f'  sensitive demands : {msg["sensitive_items"]}')
            print(f'  scam stages       : {msg["scam_stages"]}')
            return


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--safe", action="store_true")
    ap.add_argument("--script", choices=["arrest", "safe", "investment", "refund"],
                    default="arrest")
    ap.add_argument("--text", action="store_true")
    ap.add_argument("--wav", type=str)
    ap.add_argument("--fast", action="store_true",
                    help="stream audio faster than real time")
    args = ap.parse_args()
    scripts = {"arrest": SCAM_SCRIPT, "safe": SAFE_SCRIPT,
               "investment": INVESTMENT_SCRIPT, "refund": REFUND_SCRIPT}
    lines = SAFE_SCRIPT if args.safe else scripts[args.script]

    async with websockets.connect(URL, max_size=None) as ws:
        recv = asyncio.create_task(receiver(ws))
        if args.text:
            await send_text(ws, lines)
        else:
            wav = Path(args.wav) if args.wav else synthesize(lines)
            print(f"streaming audio: {wav}")
            await stream_wav(ws, wav, realtime=not args.fast)
        await recv


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except (ConnectionRefusedError, OSError):
        sys.exit("Server not running. Start it: uvicorn app.main:app --port 8000")
