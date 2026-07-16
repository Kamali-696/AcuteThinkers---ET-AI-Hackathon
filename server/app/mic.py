"""
Laptop-microphone capture for AlertSphere.

Architecture: the user puts the phone call on SPEAKER; this computer's own
microphone hears the caller acoustically. Unlike the phone, the laptop has
NO in-call microphone restriction (there is no cellular call happening here),
so once the OS has granted mic access to the process running this server,
capture is completely reliable.

sounddevice delivers audio on a background thread via a callback; we push it
into a thread-safe queue that the async analysis loop drains. Everything is
float32 mono at 16 kHz to match the STT contract.
"""
from __future__ import annotations

import logging
import queue

import numpy as np

log = logging.getLogger("alertsphere")

SAMPLE_RATE = 16000
BLOCK = int(SAMPLE_RATE * 0.2)  # 200 ms callback blocks


class MicUnavailable(RuntimeError):
    """Raised when no input device can be opened (driver missing, no mic,
    or — most commonly on macOS — the terminal lacks microphone permission)."""


class LaptopMic:
    def __init__(self) -> None:
        self._q: "queue.Queue[np.ndarray]" = queue.Queue()
        self._stream = None

    def _callback(self, indata, frames, time_info, status) -> None:  # noqa: ANN001
        if status:
            log.debug("mic status: %s", status)
        # indata: float32 (frames, channels) — keep channel 0, copy out of the
        # driver-owned buffer.
        self._q.put(indata[:, 0].copy())

    def start(self) -> None:
        try:
            import sounddevice as sd
        except Exception as e:  # pragma: no cover - import/runtime env issue
            raise MicUnavailable(f"sounddevice not available: {e}") from e
        try:
            self._stream = sd.InputStream(
                samplerate=SAMPLE_RATE, channels=1, dtype="float32",
                blocksize=BLOCK, callback=self._callback)
            self._stream.start()
        except Exception as e:
            raise MicUnavailable(str(e)) from e
        with self._q.mutex:
            self._q.queue.clear()

    def get_blocking(self, timeout: float = 1.0) -> np.ndarray:
        """Next available audio block, or an empty array if none within
        `timeout` (lets the caller stay responsive to shutdown)."""
        try:
            return self._q.get(timeout=timeout)
        except queue.Empty:
            return np.zeros(0, dtype=np.float32)

    def stop(self) -> None:
        if self._stream is not None:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception:
                pass
            self._stream = None
        with self._q.mutex:
            self._q.queue.clear()


def self_test(seconds: float = 1.0) -> float:
    """Capture briefly and return the peak level in [0, 1].

    Returns -1.0 if capture could not run at all. A peak of ~0 with capture
    succeeding usually means the OS is handing back a muted stream (grant the
    terminal/IDE microphone permission in System Settings > Privacy)."""
    try:
        import sounddevice as sd
    except Exception as e:
        log.warning("mic self-test skipped: %s", e)
        return -1.0
    try:
        rec = sd.rec(int(seconds * SAMPLE_RATE), samplerate=SAMPLE_RATE,
                     channels=1, dtype="float32")
        sd.wait()
        return float(np.max(np.abs(rec)))
    except Exception as e:
        log.warning("mic self-test failed: %s", e)
        return -1.0
