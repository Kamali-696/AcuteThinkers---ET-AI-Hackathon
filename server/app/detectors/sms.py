"""
SMS spam / fraud classifier.

Same backbone as the call model (MiniLM embeddings -> calibrated
LogisticRegression), plus a few high-precision SMS-specific signals (suspicious
shortlinks, "share your OTP" asks) so every verdict is explainable in the app.

Labels: 0 ham, 1 spam, 2 fraud.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path

MODELS_DIR = Path(__file__).resolve().parents[2] / "models"
CLF_PATH = MODELS_DIR / "sms_clf.joblib"
TYPE_PATH = MODELS_DIR / "sms_type_clf.joblib"

LABELS = {0: "ham", 1: "spam", 2: "fraud"}

# ham-by-default thresholds
T_FRAUD = 0.50
T_SPAM = 0.50

SMS_TYPE_INFO = {
    "phishing_kyc":     "Fake KYC / account-block link — banks never update KYC via SMS links.",
    "phishing_bank":    "Fake bank debit alert with a link — do not click; check your bank app.",
    "lottery":          "Lottery / prize scam — real prizes never need a fee first.",
    "refund_scam":      "Fake refund link — genuine refunds are automatic, never need a form.",
    "job_scam":         "Work-from-home task scam — genuine jobs never ask for a deposit.",
    "delivery_scam":    "Fake parcel/customs fee — couriers don't collect fees via random links.",
    "electricity_scam": "Fake disconnection threat — pay only on the official board app.",
    "otp_theft":        "Asks you to share an OTP — never share an OTP with anyone.",
    "sextortion":       "Blackmail message — do not pay; report at cybercrime.gov.in.",
    "digital_arrest":   "Fake agency / 'case filed' message — a known digital-arrest scam.",
    "card_fraud":       "Fake card-block link asking for card number/CVV — ignore it.",
    "loan_spam":        "Unsolicited instant-loan marketing — usually spam, sometimes a trap.",
    "promo":            "Unsolicited promotional message.",
}

# A shortlink / lookalike domain is a strong fraud signal in Indian smishing.
_URL = re.compile(
    r"\b((https?://|www\.)\S+|[a-z0-9-]+\.(co|xyz|info|top|ly|gy|link|online|club)\b\S*|"
    r"(bit\.ly|tinyurl|rb\.gy|short\.ly|t\.me)/\S+)", re.IGNORECASE)
_OTP_ASK = re.compile(
    r"\bshare\b[^.?!]{0,30}\b(otp|code|pin|password)\b|"
    r"\b(otp|code|pin)\b[^.?!]{0,20}\b(send|share|forward|give)\b", re.IGNORECASE)
# Genuine bank/OTP alerts often carry a "do not share" advisory -> keep ham.
_ADVISORY = re.compile(r"(do\s*not|don'?t|never)\s+\w{0,6}\s*share", re.IGNORECASE)


@dataclass
class SmsClassifier:
    _embedder: object = field(default=None, repr=False)
    _clf: object = field(default=None, repr=False)
    _type_clf: object = field(default=None, repr=False)

    def load(self, embedder=None):
        import joblib
        if embedder is not None:
            self._embedder = embedder
        else:
            from sentence_transformers import SentenceTransformer
            self._embedder = SentenceTransformer("all-MiniLM-L6-v2")
        if not CLF_PATH.exists():
            raise FileNotFoundError(
                f"{CLF_PATH} not found - run training/train_sms.py first")
        self._clf = joblib.load(CLF_PATH)
        self._type_clf = joblib.load(TYPE_PATH) if TYPE_PATH.exists() else None

    @property
    def ready(self) -> bool:
        return self._clf is not None

    def classify_one(self, text: str) -> dict:
        text = (text or "").strip()
        if not text:
            return {"label": "ham", "label_id": 0, "category": None,
                    "reason": None, "confidence": 0.0,
                    "probs": {"ham": 1.0, "spam": 0.0, "fraud": 0.0}}
        vec = self._embedder.encode([text], normalize_embeddings=True)
        raw = self._clf.predict_proba(vec)[0]
        p = {int(c): float(raw[i]) for i, c in enumerate(self._clf.classes_)}
        pham, pspam, pfr = p.get(0, 0.0), p.get(1, 0.0), p.get(2, 0.0)

        has_link = bool(_URL.search(text))
        otp_ask = bool(_OTP_ASK.search(text)) and not _ADVISORY.search(text)

        if pfr >= T_FRAUD:
            label_id = 2
        elif pspam >= T_SPAM:
            label_id = 1
        else:
            label_id = 0
        # A clear OTP-theft ask is a strong fraud cue even if the model
        # hesitates. A link only escalates a message that is ALREADY leaning
        # phishing (pfr moderate) — promos legitimately carry shortlinks, so a
        # link alone must not turn spam into fraud.
        if otp_ask:
            label_id = 2
        elif has_link and pfr >= 0.30 and label_id < 2:
            label_id = 2

        category, reason = None, None
        if label_id >= 1 and self._type_clf is not None:
            tp = self._type_clf.predict_proba(vec)[0]
            ti = int(tp.argmax())
            if float(tp[ti]) >= 0.30:
                category = str(self._type_clf.classes_[ti])
                reason = SMS_TYPE_INFO.get(category)
        if reason is None:
            if otp_ask:
                reason = SMS_TYPE_INFO["otp_theft"]
            elif label_id == 2 and has_link:
                reason = "Contains a suspicious link — do not click."
            elif label_id == 1:
                reason = SMS_TYPE_INFO["promo"]

        return {
            "label": LABELS[label_id],
            "label_id": label_id,
            "category": category,
            "reason": reason,
            "confidence": round(max(pham, pspam, pfr), 3),
            "probs": {"ham": round(pham, 3), "spam": round(pspam, 3),
                      "fraud": round(pfr, 3)},
            "has_link": has_link,
        }

    def classify_batch(self, messages: list[dict]) -> list[dict]:
        """messages: [{id, sender, body}] -> [{id, ...classify_one...}]."""
        out = []
        for m in messages:
            res = self.classify_one(m.get("body", ""))
            res["id"] = m.get("id")
            out.append(res)
        return out
