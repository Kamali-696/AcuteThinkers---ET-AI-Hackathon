"""
Synthetic SMS dataset generator for AlertSphere's message-spam classifier.

Three classes mirror the call model so the whole product speaks one language:
  0 = ham    (legitimate: bank alerts, OTP delivery, delivery updates, personal)
  1 = spam   (unsolicited promotions, marketing, generic offers, loan spam)
  2 = fraud  (phishing links, fake KYC, lottery, refund scam, job scam, etc.)

Hard negatives matter here too: a real bank transaction alert and a real OTP
message contain "bank", "OTP", "account", "credited" — they must stay HAM.

Usage:  python data/generate_sms.py  ->  datasets/sms.csv
        columns: text,label,category
"""
import csv
import random
import re
from pathlib import Path

random.seed(7)

OUT = Path(__file__).parent / "datasets" / "sms.csv"

BANKS = ["SBI", "HDFC", "ICICI", "Axis", "PNB", "Kotak", "BoB", "Canara"]
COS = ["Amazon", "Flipkart", "Myntra", "Swiggy", "Zomato", "Meesho", "Ajio"]
AMT = ["499", "1,299", "2,450", "10,000", "50,000", "1,00,000", "5,999", "250", "780"]
BIGAMT = ["25 lakh", "10 lakh", "5,00,000", "12 lakh", "9,90,000", "2 crore"]
DIGITS = ["482190", "882134", "654321", "902176", "335588", "714902"]
BRANDS = ["Nike", "Adidas", "Levis", "Samsung", "OnePlus", "Boat", "Puma"]
LINKS = ["bit.ly/3xKq2", "tinyurl.com/kyc-update", "rb.gy/win99",
         "sbi-verify.co", "hdfc-kyc.xyz", "amzn-offer.info", "short.ly/claim"]

HAM = [
    # bank transaction alerts
    "Dear customer, Rs {amt} debited from your {bank} A/c XX3421 on 12-Jul. Avl Bal Rs 8,540. Not you? Call 18001234.",
    "Rs {amt} credited to your {bank} account XX9087 by UPI. Ref 8873. Balance Rs {amt}.",
    "Your {bank} credit card bill of Rs {amt} is due on 20-Jul. Pay via the app to avoid late fee.",
    "{amt} spent on your {bank} Debit Card at {co}. Available limit Rs {amt}.",
    # legit OTP (says do not share)
    "{digits} is your OTP for {co} login. Valid 10 min. Do NOT share this OTP with anyone.",
    "Use OTP {digits} to verify your {bank} transaction of Rs {amt}. Never share your OTP.",
    "{digits} is your one time password. {bank} never asks for OTP/PIN/CVV. Do not share.",
    # delivery / orders
    "Your {co} order will be delivered today by 7 PM. Track in the app. No payment needed, prepaid.",
    "Your {co} order has been shipped. Arriving tomorrow. Thank you for shopping with us.",
    "Out for delivery: your {co} package. Our agent will call you shortly.",
    # reminders / services
    "Reminder: your electricity bill of Rs {amt} is due on 15-Jul. Pay on the official app.",
    "Your Jio plan expires on 18-Jul. Recharge to continue enjoying unlimited calls.",
    "Appointment confirmed with Dr Menon on Fri 6 PM. Reply CANCEL to reschedule.",
    "Your FASTag balance is low: Rs 120. Recharge via your bank app when convenient.",
    # personal
    "Hey are we still meeting tomorrow for lunch? Let me know the time.",
    "Beta reached office safely. Will call you in the evening. Take care.",
    "Happy birthday! Have a great year ahead. See you at the party on Sunday.",
    "Can you send me the address for the function? I will reach by 5.",
]

SPAM = [
    # promotions
    ("promo", "MEGA SALE! Flat 70% OFF on {brand} at {co}. Shop now before stock runs out! {link}"),
    ("promo", "Get {amt} cashback on your first order! Use code NEW50. Limited period offer. {link}"),
    ("promo", "Upgrade to our premium plan and get 3 months FREE. Reply YES to know more."),
    ("promo", "Lowest EMI on the new {brand} phone. No cost EMI available. Visit your nearest store."),
    ("promo", "Weekend dhamaka! Buy 1 Get 1 FREE on all {brand} products. Hurry!"),
    # loan / credit marketing (aggressive but not clearly phishing)
    ("loan_spam", "Instant personal loan up to Rs {big}! No documents. Approval in 5 min. Call now."),
    ("loan_spam", "Your {bank} pre-approved loan of Rs {big} is ready. Reply LOAN to activate."),
    ("loan_spam", "Need cash urgently? Get Rs {amt} in 10 minutes. Low interest. SMS BACK to apply."),
    # generic marketing
    ("promo", "Win exciting prizes! Complete this quick survey and get a free voucher. {link}"),
    ("promo", "Double your investment returns with our expert tips. Join our free group today."),
]

FRAUD = [
    ("phishing_kyc", "URGENT: Your {bank} account will be BLOCKED today. Update KYC now: {link}"),
    ("phishing_kyc", "Dear customer your {bank} netbanking is suspended. Verify immediately at {link} to reactivate."),
    ("phishing_bank", "Your {bank} account has been debited Rs {amt}. If not you, cancel here: {link}"),
    ("lottery", "Congratulations! You WON Rs {big} in the KBC lucky draw. Claim now: {link} Pay processing fee first."),
    ("lottery", "Your number won a lottery of Rs {big}! To receive, share your bank details and pay GST at {link}."),
    ("refund_scam", "Your {co} refund of Rs {amt} is pending. Complete verification here to receive: {link}"),
    ("refund_scam", "You are eligible for a Rs {amt} income tax refund. Update your account: {link}"),
    ("job_scam", "Earn Rs 5000/day from home! Simple task, just like videos. Join: {link}"),
    ("job_scam", "Part time job offer! Rs {amt} weekly. Register with small deposit: {link}"),
    ("delivery_scam", "Your parcel is held. Pay Rs 25 customs charge to release: {link}"),
    ("electricity_scam", "Your electricity will be disconnected tonight. Update now: {link} or call 98xxxxxx to avoid."),
    ("otp_theft", "Your account is at risk. Share the OTP sent to secure it immediately or lose access."),
    ("sextortion", "We have your private video. Pay Rs {amt} or it goes to your contacts. Reply now."),
    ("digital_arrest", "This is CBI. A case is filed against your Aadhaar. Call immediately or warrant issued: {link}"),
    ("card_fraud", "Your debit card is blocked. Reactivate by verifying card number and CVV at {link}."),
]

SLOTS = {"bank": BANKS, "co": COS, "amt": AMT, "big": BIGAMT, "digits": DIGITS,
         "brand": BRANDS, "link": LINKS}


def fill(t: str) -> str:
    return re.sub(r"\{(\w+)\}", lambda m: random.choice(SLOTS[m.group(1)]), t)


def sms_noise(text: str) -> str:
    """Light SMS-style noise: some messages lowercased or with a sender tag."""
    if random.random() < 0.3:
        tag = "-" + random.choice(["SBIINB", "HDFCBK", "AMAZON", "TX-INFO", "AD"])
        text = text + " " + tag
    if random.random() < 0.2:
        text = text.lower()
    return text


def build_rows():
    rows = []
    for t in HAM:
        for _ in range(28):
            rows.append((sms_noise(fill(t)), 0, "ham"))
    for cat, t in SPAM:
        for _ in range(24):
            rows.append((sms_noise(fill(t)), 1, cat))
    for cat, t in FRAUD:
        for _ in range(20):
            rows.append((sms_noise(fill(t)), 2, cat))
    rows = list({r[0]: r for r in rows}.values())
    random.shuffle(rows)
    return rows


def main():
    rows = build_rows()
    OUT.parent.mkdir(parents=True, exist_ok=True)
    with open(OUT, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["text", "label", "category"])
        w.writerows(rows)
    counts = {0: 0, 1: 0, 2: 0}
    for _, lb, _ in rows:
        counts[lb] += 1
    print(f"Wrote {len(rows)} SMS rows -> {OUT}")
    print(f"  ham={counts[0]}  spam={counts[1]}  fraud={counts[2]}")


if __name__ == "__main__":
    main()
