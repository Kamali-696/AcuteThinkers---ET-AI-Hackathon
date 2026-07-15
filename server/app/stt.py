"""
Speech-to-text: faster-whisper wrapper for streaming PCM chunks.

Input contract (matches the WebSocket protocol and the Android client):
  raw PCM, 16-bit signed little-endian, mono, 16 kHz.

transcribe() takes a numpy float32 array in [-1, 1] and returns text.
Uses the built-in Silero VAD filter so silence/noise chunks return "".
"""
from __future__ import annotations

import numpy as np

SAMPLE_RATE = 16000


class SpeechToText:
    def __init__(self, model_size: str = "small", device: str = "auto"):
        self.model_size = model_size
        self.device = device
        self._model = None

    def load(self):
        from faster_whisper import WhisperModel
        # int8 keeps it fast on CPU; auto picks metal/cuda when available
        self._model = WhisperModel(self.model_size, device=self.device,
                                   compute_type="int8")

    @staticmethod
    def pcm16_to_float(pcm_bytes: bytes) -> np.ndarray:
        audio = np.frombuffer(pcm_bytes, dtype=np.int16)
        return audio.astype(np.float32) / 32768.0

    def transcribe(self, audio: np.ndarray, language: str | None = "en") -> str:
        if self._model is None:
            raise RuntimeError("call load() first")
        if len(audio) < SAMPLE_RATE // 4:  # <0.25s, skip
            return ""
        segments, _info = self._model.transcribe(
            audio,
            language=language,          # None = autodetect (slower); "en" for demo
            beam_size=1,                # greedy = fastest
            vad_filter=True,
            vad_parameters={"min_silence_duration_ms": 300},
            condition_on_previous_text=False,
            without_timestamps=True,
        )
        return " ".join(seg.text.strip() for seg in segments).strip()
