"""
Model B — Fraud Conversation Classifier  +  Model C — Scam-Type Identifier.

B: MiniLM embeddings -> LogisticRegression, 3 risk classes
   (0 safe / 1 suspicious / 2 fraud).
C: same features -> LogisticRegression over 18 documented Indian scam
   categories, so alerts can NAME the scam and give targeted advice.

Also tags manipulation-stage red flags via patterns (authority impersonation,
threat, isolation, urgency, money demand, blackmail, advance fee, investment
lure, remote access) so every alert is explainable.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path

MODELS_DIR = Path(__file__).resolve().parents[2] / "models"
CLF_PATH = MODELS_DIR / "fraud_clf.joblib"
TYPE_PATH = MODELS_DIR / "scamtype_clf.joblib"

LABELS = {0: "safe", 1: "suspicious", 2: "fraud"}

# Decision thresholds (safe-by-default). A call is only called fraud when the
# calibrated model is genuinely confident, and only suspicious when the total
# risk mass is meaningful — otherwise it stays safe. This is the main lever
# against false alarms on normal calls that happen to mention money/bank/OTP.
T_FRAUD = 0.55   # P(fraud) needed to raise DANGER from the model alone
T_RISK = 0.50    # P(suspicious)+P(fraud) needed to raise SUSPICIOUS

# Human-readable name + targeted advice for every scam category the type
# classifier can emit. Shown directly in alerts.
TYPE_INFO: dict[str, dict] = {
    "digital_arrest":      {"name": "Digital Arrest scam",
                            "advice": "Police, CBI and ED NEVER arrest over video calls or demand money. Hang up and dial 1930."},
    "courier_customs":     {"name": "Courier / customs parcel scam",
                            "advice": "Couriers never connect you to police. There is no parcel. Hang up."},
    "bank_kyc":            {"name": "Bank KYC scam",
                            "advice": "Banks never update KYC on calls. Visit your branch or official app only."},
    "card_fraud":          {"name": "Card-blocking scam",
                            "advice": "To block a card, call the number printed on the card yourself. Never verify details to an incoming caller."},
    "upi_refund":          {"name": "UPI refund / cashback scam",
                            "advice": "Receiving money NEVER needs your PIN or approving a request. Anyone saying so is stealing."},
    "tech_support_remote": {"name": "Remote-access / tech support scam",
                            "advice": "Never install AnyDesk, TeamViewer or any APK for a caller — they will see and control everything."},
    "utility":             {"name": "Utility disconnection scam",
                            "advice": "Electricity boards send bills, not threat calls. Check dues only on the official app."},
    "lottery_prize":       {"name": "Lottery / prize scam",
                            "advice": "Real prizes never require a fee first. Any 'pay to receive' demand is fraud."},
    "job_task":            {"name": "Task / job deposit scam",
                            "advice": "Genuine jobs never ask for deposits or wallet recharges. Stop paying — money already sent is bait."},
    "investment":          {"name": "Investment / trading scam",
                            "advice": "'Guaranteed returns' are illegal to promise. Apps outside official stores are traps. Verify on SEBI's site."},
    "loan_app":            {"name": "Loan app / recovery scam",
                            "advice": "Never pay a fee to receive a loan. Threat calls about contacts are a known extortion pattern — report to 1930."},
    "family_emergency":    {"name": "Family emergency scam",
                            "advice": "Hang up and call your family member directly on their own number before doing anything."},
    "sextortion":          {"name": "Sextortion / blackmail scam",
                            "advice": "Do not pay — payment invites more demands. Save evidence and report at cybercrime.gov.in."},
    "romance_gift":        {"name": "Romance / gift customs scam",
                            "advice": "The 'gift stuck at customs' story is a classic fraud. There is no gift."},
    "govt_scheme_tax":     {"name": "Government scheme / tax refund scam",
                            "advice": "Tax refunds come only through the official portal, never via callers asking for details."},
    "sim_swap":            {"name": "SIM swap / call-forwarding scam",
                            "advice": "Never dial *401# codes or forward SMS codes — that hijacks your number and OTPs."},
    "marketplace_advance": {"name": "Marketplace advance-payment scam",
                            "advice": "'Army officer' buyers paying in advance are a known OLX fraud. Meet in person, cash only."},
    "insurance":           {"name": "Insurance bonus scam",
                            "advice": "Policy 'bonus' calls demanding fees are fraud. Contact your insurer through official channels."},
}
TYPE_CONF_THRESHOLD = 0.35   # softmax over 18 classes; 0.35 is a strong winner

# Manipulation-stage tags: (tag, human explanation, patterns)
_STAGES = [
    ("authority_impersonation",
     "Caller claims to be police/CBI/ED/customs/bank/government official",
     [r"\b(cbi|enforcement directorate|\bed\b|police|crime branch|cyber cell|customs|narcotics|income tax|rbi|trai|sebi|inspector|constable|officer|head office|army|crpf|fraud (prevention|department) team|government)\b"]),
    ("threat",
     "Threatening arrest, warrant, account freeze, disconnection or legal action",
     [r"\b(arrest|warrant|jail|case (is |has been )?(registered|filed)|legal action|police will come|under investigation|digital arrest|complaint will be filed|gone legal|fir\b|blacklist\w*)\b",
      r"\b(account|card|sim|number|connection|service|pan)s?\b[^.?!]{0,40}\b(blocked?|frozen|freeze|suspend\w*|deactivat\w*|disconnect\w*)\b"]),
    ("isolation",
     "Telling you not to tell anyone / stay on the call — classic digital-arrest tactic",
     [r"\b(do not|don'?t)\s+(tell|inform|share|disclose)\b[^.?!]{0,30}\b(anyone|family|wife|husband|son|daughter|police)\b",
      r"\b(stay|remain|keep)\b[^.?!]{0,25}\b(on (the )?(call|line|video)|connected)\b",
      r"\b(do not|don'?t)\s+(disconnect|cut|hang)\b",
      r"\b(confidential|quietly|secret)\b"]),
    ("urgency",
     "Artificial urgency — 'right now', 'within hours', 'last chance'",
     [r"\b(immediately|right now|urgent\w*|within (two|2|one|1|24) hours?|today itself|last (date|chance|warning)|now itself|hurry|tonight|expir\w+ (today|tonight)|closes (today|tonight|soon))\b"]),
    ("money_demand",
     "Demanding a payment or money transfer",
     [r"\b(transfer|pay|send|deposit|recharge)\b[^.?!]{0,50}\b(rupees|lakh|amount|fee|deposit|charge|money|account|wallet|upi)\b",
      r"\b(safe account|rbi account|verification (fee|amount)|security deposit|processing fee|clearance fee|registration charge|file (opening )?charge|revival fee|gst amount|settlement account)\b"]),
    ("advance_fee",
     "Asking you to pay first to receive a bigger amount — always a scam",
     [r"\b(pay|deposit|transfer|recharge)\b[^.?!]{0,60}\b(first|before|then)\b[^.?!]{0,60}\b(receive|credited|released?|withdraw|claim|refund)\w*\b",
      r"\b(to (claim|receive|withdraw|release))\b[^.?!]{0,50}\b(pay|fee|charge|deposit|tax)\b"]),
    ("blackmail",
     "Threatening to leak videos/photos or shame you to contacts",
     [r"\b(video|photo|recording|chat)s?\b[^.?!]{0,50}\b(viral|leak\w*|sent to|posted|youtube|family|contacts?)\b",
      r"\b(call every contact|send your photos)\b"]),
    ("investment_lure",
     "Promising guaranteed or unrealistic returns",
     [r"\b(guaranteed|assured|100 percent|hundred percent)\b[^.?!]{0,30}\b(returns?|profit)\b",
      r"\b(double\w*|triple\w*)\b[^.?!]{0,30}\b(money|amount|investment|weeks?|days?)\b",
      r"\b(insider|vip (trading|group)|pre-?ipo|allotment quota)\b"]),
    ("remote_access",
     "Pushing you to install remote-control or unknown apps",
     [r"\b(anydesk|any desk|teamviewer|team viewer|quick\s*support|screen\s*shar\w*)\b",
      r"\b(install|download)\b[^.?!]{0,40}\b(apk|app|application)\b[^.?!]{0,40}\b(whatsapp|link|sms|i send|permissions)\b"]),
    ("too_good",
     "Unrealistic reward — lottery, prize, cashback, refund",
     [r"\b(won|winner|lucky draw|lottery|prize|congratulations)\b",
      r"\b(cashback|refund|bonus|unclaimed)\b[^.?!]{0,40}\b(rupees|lakh|amount|claim|receive)\b"]),
]
_STAGES_C = [(t, e, [re.compile(p, re.IGNORECASE) for p in ps]) for t, e, ps in _STAGES]


@dataclass
class FraudClassifier:
    _embedder: object = field(default=None, repr=False)
    _clf: object = field(default=None, repr=False)
    _type_clf: object = field(default=None, repr=False)

    def load(self, embedder=None):
        """Load embedding model + trained classifiers. Pass an existing
        SentenceTransformer to share it with SensitiveDetector."""
        import joblib
        if embedder is not None:
            self._embedder = embedder
        else:
            from sentence_transformers import SentenceTransformer
            self._embedder = SentenceTransformer("all-MiniLM-L6-v2")
        if not CLF_PATH.exists():
            raise FileNotFoundError(
                f"{CLF_PATH} not found - run training/train_fraud.py first")
        self._clf = joblib.load(CLF_PATH)
        self._type_clf = joblib.load(TYPE_PATH) if TYPE_PATH.exists() else None

    def stages(self, text: str) -> list[dict]:
        out = []
        for tag, explanation, patterns in _STAGES_C:
            for pat in patterns:
                m = pat.search(text)
                if m:
                    out.append({"tag": tag, "explanation": explanation,
                                "evidence": m.group(0)[:100]})
                    break
        return out

    def classify(self, window_text: str) -> dict:
        text = window_text.strip()
        if not text:
            return {"label": "safe", "label_id": 0,
                    "probs": {"safe": 1.0, "suspicious": 0.0, "fraud": 0.0},
                    "stages": [], "scam_type": None, "scam_type_conf": 0.0}
        vec = self._embedder.encode([text], normalize_embeddings=True)
        raw = self._clf.predict_proba(vec)[0]
        # Map by actual class ids so ordering is never assumed.
        probs = {int(c): float(raw[i]) for i, c in enumerate(self._clf.classes_)}
        psafe = probs.get(0, 0.0)
        psus = probs.get(1, 0.0)
        pfr = probs.get(2, 0.0)

        # Safe-by-default decision rule (see T_FRAUD / T_RISK above).
        if pfr >= T_FRAUD:
            label_id = 2
        elif (psus + pfr) >= T_RISK:
            label_id = 1
        else:
            label_id = 0

        stages = self.stages(text)
        # Stage assist — corroborated and gentle. Manipulation-stage regexes are
        # broad, so they only nudge when the model is NOT already confidently
        # safe, and only escalate to fraud with real model agreement. This stops
        # a couple of stray regex hits on a normal call from forcing an alarm.
        if psafe < 0.60:
            if len(stages) >= 2 and label_id == 0:
                label_id = 1
            if len(stages) >= 3 and pfr >= 0.30 and label_id < 2:
                label_id = 2

        scam_type, type_conf = None, 0.0
        if label_id >= 1 and self._type_clf is not None:
            tp = self._type_clf.predict_proba(vec)[0]
            ti = int(tp.argmax())
            if float(tp[ti]) >= TYPE_CONF_THRESHOLD:
                scam_type = str(self._type_clf.classes_[ti])
                type_conf = round(float(tp[ti]), 3)

        return {
            "label": LABELS[label_id],
            "label_id": label_id,
            "probs": {"safe": round(psafe, 3), "suspicious": round(psus, 3),
                      "fraud": round(pfr, 3)},
            "stages": stages,
            "scam_type": scam_type,
            "scam_type_conf": type_conf,
        }
