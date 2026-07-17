"""
Risk fusion + per-call session state.

Holds the sliding transcript window, runs both detectors on each new chunk,
and fuses their outputs into ONE risk verdict with escalation-only semantics:
once a call goes suspicious/danger it never de-escalates mid-call (a scammer
saying something harmless for 10 seconds must not clear the warning).

Risk levels: safe -> suspicious -> danger
"""
from __future__ import annotations

import time
from dataclasses import dataclass, field

from .fraud import TYPE_INFO, FraudClassifier
from .sensitive import SensitiveDetector

RISK_ORDER = {"safe": 0, "suspicious": 1, "danger": 2}
WINDOW_SECONDS = 20.0  # sliding transcript context

# Action-type demands need their own phrasing ("asking for your X" reads wrong)
_ALERT_TITLES = {
    "money transfer": "Caller is demanding a MONEY TRANSFER",
    "screen-sharing app": "Caller wants you to install a SCREEN-SHARING app",
    "UPI approval": "Caller wants you to APPROVE a UPI payment request",
}


def _alert_title(item: str) -> str:
    return _ALERT_TITLES.get(item, f"Caller is asking for your {item.upper()}")


@dataclass
class CallSession:
    sensitive: SensitiveDetector
    fraud: FraudClassifier
    segments: list[tuple[float, str]] = field(default_factory=list)  # (time, text)
    risk: str = "safe"
    alerted_items: set = field(default_factory=set)
    alerted_stages: set = field(default_factory=set)
    identified_type: str | None = None

    def _window(self) -> str:
        now = time.monotonic()
        self.segments = [(t, s) for t, s in self.segments if now - t <= WINDOW_SECONDS]
        return " ".join(s for _, s in self.segments)

    def add_transcript(self, text: str) -> dict:
        """Feed a new transcribed chunk; returns the fused result for the UI."""
        text = text.strip()
        if text:
            self.segments.append((time.monotonic(), text))
        window = self._window()

        detections = self.sensitive.detect(window)
        verdict = self.fraud.classify(window)

        # --- fuse into a risk level (DANGER needs corroboration, not a lone
        # weak signal). The classifier calling "fraud", or a high-precision
        # RULES-layer demand (OTP/PIN/CVV/… explicitly asked for), each justify
        # DANGER. An embedding-only demand match is softer -> SUSPICIOUS only.
        candidate = "safe"
        if verdict["label"] == "suspicious":
            candidate = "suspicious"
        if verdict["label"] == "fraud":
            candidate = "danger"
        for d in detections:
            level = "danger" if d.get("layer") == "rules" else "suspicious"
            if RISK_ORDER[level] > RISK_ORDER[candidate]:
                candidate = level
        # escalation-only
        if RISK_ORDER[candidate] > RISK_ORDER[self.risk]:
            self.risk = candidate

        # --- build alerts, but only for NEW findings (no repeat spam)
        alerts = []

        # scam-type identification (once per call, needs elevated risk)
        stype = verdict.get("scam_type")
        if (stype and self.identified_type is None and verdict["label_id"] >= 1
                and stype in TYPE_INFO):
            self.identified_type = stype
            info = TYPE_INFO[stype]
            alerts.append({
                "type": "scam_identified",
                "title": f"Pattern match: {info['name']}",
                "message": info["advice"],
                "evidence": "",
                "confidence": verdict["scam_type_conf"],
            })
        for d in detections:
            if d["item"] not in self.alerted_items:
                self.alerted_items.add(d["item"])
                alerts.append({
                    "type": "sensitive_request",
                    "title": _alert_title(d["item"]),
                    "message": d["warning"],
                    "evidence": d["evidence"],
                    "confidence": d["confidence"],
                })
        for s in verdict["stages"]:
            if s["tag"] not in self.alerted_stages:
                self.alerted_stages.add(s["tag"])
                if verdict["label_id"] >= 1:  # only alert stages on risky calls
                    alerts.append({
                        "type": "scam_pattern",
                        "title": "Scam pattern detected",
                        "message": s["explanation"],
                        "evidence": s["evidence"],
                        "confidence": verdict["probs"].get("fraud", 0),
                    })

        scam_name = (TYPE_INFO[self.identified_type]["name"]
                     if self.identified_type else None)
        return {
            "transcript": text,
            "window": window,
            "risk": self.risk,
            "classifier": verdict["probs"],
            "label": verdict["label"],
            "stages": [s["tag"] for s in verdict["stages"]],
            "sensitive": [d["item"] for d in detections],
            "scam_type": scam_name,
            "alerts": alerts,
        }
