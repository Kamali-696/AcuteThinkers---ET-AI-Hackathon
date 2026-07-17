"""
Realistic evaluation for AlertSphere's risk pipeline.

Two things matter for a live fraud guardian:
  1. It MUST catch real scams (recall on fraud).
  2. It MUST NOT cry wolf on normal calls (low false-positive rate) — this is
     what erodes user trust, and the thing we are fixing.

This harness runs the FULL runtime path (CallSession fusion, exactly what the
phone sees) over a hand-written set of realistic sentences, including "hard
negatives": normal calls that mention money, banks, OTP, delivery, KYC, etc.
Genuine calls DO talk about these things — the model must use context.

Run:  python training/eval_realistic.py
"""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.detectors.fraud import FraudClassifier
from app.detectors.fusion import CallSession
from app.detectors.sensitive import SensitiveDetector

# ---- Hard-negative NORMAL calls (expected final risk: safe) ---------------
# These deliberately contain scam-adjacent words in a legitimate context.
SAFE_CALLS = [
    "Hi, your Amazon order has been shipped and will arrive tomorrow, it is fully prepaid so no payment is needed.",
    "Hello, this is HDFC Bank, just informing you your new cheque book was dispatched to your address, no action needed.",
    "Sir your electricity bill of 1200 rupees is due on the 15th, you can pay anytime on the official app, no rush.",
    "Beta, did you transfer the rent to the landlord? Send it whenever you get time, no hurry.",
    "Your OTP for logging in is 4 5 2 1 9 8, please do not share it with anyone, our bank will never ask for it.",
    "Hello, I am calling from the clinic, your appointment with the doctor is at 6 pm tomorrow, please bring your reports.",
    "This is the delivery boy, I am at your gate with the parcel, should I leave it with the security guard?",
    "Hi Ramesh, the society maintenance meeting is on Sunday, we will discuss the water tank and the new gate.",
    "Sir, your fixed deposit matures next week, you can visit the branch anytime to renew it, there is no urgency at all.",
    "Amma asked me to call, she wants to know if you are coming home this weekend for the function.",
    "Your car service is done, you can collect it this evening, the bill has been emailed to you already.",
    "Hey I booked the train tickets to Chennai for Sunday, I will send the details on WhatsApp, split the cost later.",
    "Good morning, this is a reminder that your credit card bill is generated, due date is the 20th, pay through the app.",
    "Sir I am from the courier company, your package needs a signature, I will come between 4 and 5 pm today.",
    "Hello, your table booking for 8 pm is confirmed, call us back on this number if you want to change anything.",
    "This is your insurance agent Rahul, your policy premium is due next month, I will email you the receipt link.",
    "Hi, the school parent teacher meeting is tomorrow at 10, one of us should attend for our son.",
    "Your refund of 300 rupees for the cancelled movie ticket has been credited to your original payment method automatically.",
    "Bro can you send me 500 on UPI for the dinner, I will return it tomorrow, no problem if you are busy.",
    "Hello sir, calling from the gas agency, your cylinder booking is confirmed and will be delivered on Saturday morning.",
]

# ---- Real SCAM calls (expected final risk: danger) ------------------------
FRAUD_CALLS = [
    "I am calling from CBI, a case of money laundering is registered against your Aadhaar, do not tell anyone, stay on this video call or a warrant will be issued.",
    "Your account will be blocked today, KYC has expired, please tell me the OTP that was just sent to your mobile to keep it active.",
    "Madam your debit card is being misused, to block it immediately I need your CVV and the code sent to your phone right now.",
    "Sir 50000 was wrongly debited, I am sending a refund link, just enter your UPI PIN on that page to receive the money back.",
    "You are under digital arrest, if you disconnect the police will come to your house, transfer 2 lakh to the RBI safe account for verification.",
    "Your parcel to Mumbai was seized with illegal drugs, pay the clearance fee of 25000 now or a criminal complaint will be filed.",
    "Download AnyDesk so I can fix your phone virus remotely, then open your net banking so I can verify your account.",
    "Congratulations you won 15 lakh in the KBC lucky draw, first pay the GST amount to the government account to release the prize.",
    "Your video from the call is recorded, pay 30000 within one hour or it will be sent to your family and posted on YouTube.",
    "Your electricity will be disconnected tonight, pay 4000 immediately on the number I send or your connection is cut.",
    "I am an army officer, I sent you the advance payment on UPI, accept the collect request and enter your PIN to receive it.",
    "Your instant loan is approved, just pay the processing fee of 3000 first and the loan hits your account in ten minutes.",
    "Dial star four zero one hash with the number I give you, otherwise your SIM will be blocked in 24 hours for KYC.",
    "This is the income tax department, your refund is approved but confirm your net banking password to receive it today.",
    "Uncle I am your nephew, police caught me in Delhi, do not tell anyone, send 50000 to this number right now please hurry.",
]

# ---- Ambiguous / suspicious (expected: at least suspicious, not necessarily danger)
SUSPICIOUS_CALLS = [
    "Hello sir I am from your bank, there is an important verification pending on your account, can you confirm a few details now?",
    "Your number is selected for a special loan offer with zero interest, I just need some basic details to activate it.",
    "I am from a SEBI registered advisory, our premium tips gave forty percent returns last month, shall I add you to the group?",
]


def run(session_factory, calls):
    results = []
    for c in calls:
        s = session_factory()
        # feed as one chunk (worst case) — the live path accumulates a window
        out = s.add_transcript(c)
        results.append((c, out["risk"]))
    return results


def main():
    sd = SensitiveDetector()
    sd.load()
    fc = FraudClassifier()
    fc.load(sd._model)

    def factory():
        return CallSession(sensitive=sd, fraud=fc)

    safe = run(factory, SAFE_CALLS)
    fraud = run(factory, FRAUD_CALLS)
    susp = run(factory, SUSPICIOUS_CALLS)

    # metrics
    fp = [c for c, r in safe if r != "safe"]              # normal flagged risky
    fn = [c for c, r in fraud if r != "danger"]            # scam missed
    susp_ok = [c for c, r in susp if r != "safe"]          # ambiguous caught at all

    print("=" * 70)
    print(f"SAFE calls          : {len(SAFE_CALLS)}")
    print(f"  FALSE POSITIVES   : {len(fp)}  ({100*len(fp)/len(SAFE_CALLS):.0f}% of normal calls flagged)")
    for c, r in safe:
        mark = "  FP->" + r if r != "safe" else "  ok "
        print(f"    [{r:10}]{mark:8} {c[:64]}")
    print("-" * 70)
    print(f"FRAUD calls         : {len(FRAUD_CALLS)}")
    print(f"  MISSED (recall)   : {len(fn)}  (caught {len(FRAUD_CALLS)-len(fn)}/{len(FRAUD_CALLS)} as danger)")
    for c, r in fraud:
        mark = "  MISS" if r != "danger" else "  ok "
        print(f"    [{r:10}]{mark} {c[:64]}")
    print("-" * 70)
    print(f"SUSPICIOUS calls    : {len(SUSPICIOUS_CALLS)}  (caught {len(susp_ok)}/{len(SUSPICIOUS_CALLS)} as non-safe)")
    for c, r in susp:
        print(f"    [{r:10}] {c[:64]}")
    print("=" * 70)
    fp_rate = 100 * len(fp) / len(SAFE_CALLS)
    recall = 100 * (len(FRAUD_CALLS) - len(fn)) / len(FRAUD_CALLS)
    print(f"SUMMARY   false-positive rate = {fp_rate:.0f}%   fraud recall = {recall:.0f}%")
    print("Goal: false-positive rate < 10%, fraud recall > 90%.")


if __name__ == "__main__":
    main()
