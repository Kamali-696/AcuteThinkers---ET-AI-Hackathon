"""
Model A — Sensitive-Information Request Detector.

Hybrid two-layer design:
  Layer 1 (rules): regex patterns over the transcript window. High precision,
    zero latency. Each pattern is tied to the specific item being demanded
    (OTP, PIN, CVV, ...), so alerts can name exactly what to refuse.
  Layer 2 (embeddings): cosine similarity against a bank of paraphrased
    "demand" sentences, catching phrasings the rules miss
    ("tell me the six digits you just received").

Returns a list of detections: {"item", "evidence", "confidence", "layer"}.
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field


# ---------------------------------------------------------------- Layer 1
# Each entry: (item name, user-facing warning, [regex patterns])
# Patterns match a REQUEST for the item (verbs like tell/share/give/enter/
# read/send/confirm near the item), not a mere mention.
_ASK = r"(tell|share|give|send|read|enter|type|confirm|provide|repeat|bata|batao|bolo|say)\w*"
_RULES: list[tuple[str, str, list[str]]] = [
    ("OTP", "Never share an OTP. Banks, police and companies NEVER ask for it.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(otp|one[- ]?time[- ]?password)\b",
        rf"\b(otp|one[- ]?time[- ]?password)\b[^.?!]{{0,40}}{_ASK}",
        rf"{_ASK}[^.?!]{{0,50}}\b(code|number)\b[^.?!]{{0,30}}\b(received|sent|sms|message|mobile|phone)\b",
        rf"\b(code|otp)\b[^.?!]{{0,30}}\b(just|now)?\s*(came|received|got)\b[^.?!]{{0,30}}{_ASK}",
        rf"\b(six|6|four|4)[- ]?digit\b[^.?!]{{0,40}}\b(code|number|otp)\b",
    ]),
    ("PIN", "Never share your ATM/UPI PIN with anyone, for any reason.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(atm|upi|card|debit|secret)?\s*pin\b",
        rf"\bpin\b[^.?!]{{0,30}}\b(number|code)?\b[^.?!]{{0,30}}{_ASK}",
        rf"\benter\b[^.?!]{{0,30}}\bpin\b",
    ]),
    ("CVV", "The CVV is printed on your card. No genuine caller needs it.", [
        rf"{_ASK}[^.?!]{{0,40}}\bcvv\b",
        rf"\bcvv\b[^.?!]{{0,40}}{_ASK}",
        rf"\b(three|3)[- ]?digit\b[^.?!]{{0,40}}\b(back|behind|reverse)\b[^.?!]{{0,30}}\bcard\b",
    ]),
    ("card number", "Never read out your full card number on a call.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(card|debit|credit)\s*(number|no|details)\b",
        rf"\b(16|sixteen)[- ]?digit\b[^.?!]{{0,40}}\bcard\b",
    ]),
    ("password", "No bank or company will ever ask for your password on a call.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(password|passcode|net\s*banking\s*credential)\w*\b",
        rf"\b(login|net\s*banking|internet\s*banking)\b[^.?!]{{0,40}}\bpassword\b",
    ]),
    ("Aadhaar number", "Do not share your Aadhaar number with unknown callers.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(aadhaa?r|adhar|uid)\s*(number|card|details)?\b",
        rf"\b(12|twelve)[- ]?digit\b[^.?!]{{0,40}}\b(aadhaa?r|adhar)\b",
    ]),
    ("bank account details", "Never share account number, IFSC or balance details.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(account)\s*(number|no|details)\b",
        rf"{_ASK}[^.?!]{{0,40}}\bifsc\b",
    ]),
    ("UPI approval", "Never approve a UPI request or scan a QR to RECEIVE money.", [
        r"\b(accept|approve|open)\b[^.?!]{0,40}\b(collect|payment)?\s*request\b[^.?!]{0,30}\b(upi|paytm|phonepe|gpay|google pay)\b",
        r"\bscan\b[^.?!]{0,30}\bqr\b",
        r"\b(upi|paytm|phonepe|gpay)\b[^.?!]{0,40}\bpin\b",
    ]),
    ("screen-sharing app", "Never install AnyDesk/TeamViewer for a caller — they see everything.", [
        r"\b(download|install|open)\b[^.?!]{0,40}\b(anydesk|any desk|teamviewer|team viewer|quick\s*support|screen\s*shar\w*)\b",
        rf"\b(anydesk|teamviewer)\b[^.?!]{{0,50}}{_ASK}[^.?!]{{0,30}}\b(code|number)\b",
    ]),
    ("money transfer", "Genuine authorities NEVER ask you to transfer money for 'verification'.", [
        r"\btransfer\b[^.?!]{0,50}\b(safe|rbi|verification|security|government|settlement)\s*(account|deposit)\b",
        r"\b(pay|send|deposit)\b[^.?!]{0,40}\b(security\s*deposit|clearance\s*fee|processing\s*fee|registration\s*charge|file\s*(opening\s*)?charge|revival\s*fee|verification\s*(amount|fee))\b",
    ]),
    ("PAN number", "Do not share your PAN with unknown callers — it enables identity theft.", [
        rf"{_ASK}[^.?!]{{0,40}}\bpan\s*(number|card|details)\b",
    ]),
    ("card expiry date", "Card expiry + number + CVV = full card theft. Share nothing.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(expiry|expiration|valid\s*(till|thru|through))\s*(date)?\b",
    ]),
    ("mother's maiden name", "That is a bank security answer. No caller ever needs it.", [
        rf"{_ASK}[^.?!]{{0,40}}\bmother'?s?\s*(maiden)?\s*name\b",
    ]),
    ("date of birth", "DOB + other details lets fraudsters reset your bank access.", [
        rf"{_ASK}[^.?!]{{0,40}}\b(date of birth|birth\s*date|dob)\b",
    ]),
    ("call-forwarding code", "Dialing *401# codes forwards your calls and OTPs to the fraudster's phone.", [
        r"\b(dial|press|type|enter)\b[^.?!]{0,40}\b(star|\*)\s*(401|four zero one|21|67)\b",
        r"\b(star|\*)\s*4\s*0\s*1\s*(hash|#)\b",
    ]),
    ("SMS code forwarding", "Forwarding an SMS code activates the scammer's SIM with YOUR number.", [
        r"\bforward\b[^.?!]{0,40}\b(sms|message|code)\b",
        r"\b(sms|message|code)\b[^.?!]{0,30}\bforward\b",
    ]),
    ("app installation", "Never install apps from links or WhatsApp for a caller — they steal OTPs and banking data.", [
        r"\b(install|download|open)\b[^.?!]{0,40}\b(apk|application|app)\b[^.?!]{0,50}\b(link|whatsapp|sms|i (am )?send\w*|not from play store)\b",
    ]),
]

_COMPILED = [
    (item, warning, [re.compile(p, re.IGNORECASE) for p in pats])
    for item, warning, pats in _RULES
]

# ---------------------------------------------------------------- Layer 2
# Paraphrase bank: demand-sentences embedded once at load time.
_PARAPHRASES: list[tuple[str, str]] = [
    ("OTP", "tell me the code that just came on your mobile"),
    ("OTP", "read out the six digit number you received in the message"),
    ("OTP", "a verification code has been sent to your phone, share it with me"),
    ("OTP", "what is the number in the SMS you just got"),
    ("PIN", "enter your secret four digit number on the keypad now"),
    ("PIN", "I need the four digits you use at the ATM machine"),
    ("password", "give me the credentials you use to log in to your bank"),
    ("card number", "read the long number printed on the front of your card"),
    ("CVV", "tell me the three digits printed on the back side of the card"),
    ("Aadhaar number", "confirm your twelve digit government identity number"),
    ("bank account details", "give me your account number and branch code for the refund"),
    ("money transfer", "move all your funds to the safe account we are giving you"),
    ("money transfer", "pay the deposit amount now to avoid arrest and get refund later"),
    ("screen-sharing app", "install the remote support application and tell me the code on screen"),
    ("UPI approval", "open your payment app and approve the request I sent for the cashback"),
    ("PAN number", "confirm the ten character number on your income tax card"),
    ("call-forwarding code", "dial star four zero one hash followed by the number I give you"),
    ("SMS code forwarding", "forward the message you received back to this same number"),
    ("app installation", "install the application from the link I sent on WhatsApp and allow the permissions"),
    ("date of birth", "verify your date of birth and registered mobile for the policy"),
]
_WARNINGS = {item: warning for item, warning, _ in _RULES}
# Raised from 0.62: a live legitimate sentence can hit ~0.62 cosine with a
# paraphrase by coincidence. 0.72 keeps recall on real demands while cutting
# spurious embedding matches that caused false DANGER alerts.
_EMB_THRESHOLD = 0.72

# Negation guard: a genuine bank/OTP message SAYS "do NOT share your OTP/PIN".
# That must not be read as a demand. If a negation sits just before the ask
# verb, the match is advice, not a request — skip it.
_NEG = re.compile(
    r"(do\s*not|don'?t|never|won'?t|will\s*not|cannot|can'?t|no\s+one\s+(should|will)|"
    r"not\s+(to\s+)?)\s*\w{0,6}\s*"
    r"(share|disclose|reveal|tell|give|provide|send|ask)",
    re.IGNORECASE)


def _is_negated(text: str, match: re.Match) -> bool:
    """True if the request verb near this match is negated (an advisory like
    'never share your OTP'), so we should NOT treat it as a demand."""
    ctx = text[max(0, match.start() - 30): match.end() + 4]
    return bool(_NEG.search(ctx))


@dataclass
class SensitiveDetector:
    use_embeddings: bool = True
    _model: object = field(default=None, repr=False)
    _para_vecs: object = field(default=None, repr=False)

    def load(self):
        """Load the embedding model (call once at startup)."""
        if not self.use_embeddings:
            return
        from sentence_transformers import SentenceTransformer
        self._model = SentenceTransformer("all-MiniLM-L6-v2")
        self._para_vecs = self._model.encode(
            [p for _, p in _PARAPHRASES], normalize_embeddings=True
        )

    def detect(self, window_text: str) -> list[dict]:
        text = window_text.strip()
        if not text:
            return []
        found: dict[str, dict] = {}

        # Layer 1 — rules
        for item, warning, patterns in _COMPILED:
            for pat in patterns:
                m = pat.search(text)
                if m and not _is_negated(text, m):
                    found[item] = {
                        "item": item,
                        "warning": warning,
                        "evidence": m.group(0)[:120],
                        "confidence": 0.95,
                        "layer": "rules",
                    }
                    break

        # Layer 2 — embedding similarity on recent sentences
        if self._model is not None:
            sentences = [s.strip() for s in re.split(r"[.?!]", text) if len(s.strip()) > 12]
            sentences = sentences[-4:]  # only the freshest context
            if sentences:
                vecs = self._model.encode(sentences, normalize_embeddings=True)
                sims = vecs @ self._para_vecs.T  # (n_sent, n_para)
                for si, row in enumerate(sims):
                    pi = int(row.argmax())
                    score = float(row[pi])
                    if score >= _EMB_THRESHOLD:
                        item = _PARAPHRASES[pi][0]
                        if item not in found:  # rules take precedence
                            found[item] = {
                                "item": item,
                                "warning": _WARNINGS[item],
                                "evidence": sentences[si][:120],
                                "confidence": round(score, 2),
                                "layer": "embeddings",
                            }
        return list(found.values())
