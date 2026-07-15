"""
Synthetic training data generator for AlertSphere (v2).

Produces labeled conversation snippets in three risk classes
  0 = safe, 1 = suspicious, 2 = fraud
plus a scam-type CATEGORY for every risky row, covering 18 documented Indian
fraud patterns (digital arrest, KYC, UPI refund, courier/customs, utility,
lottery, task jobs, investment, loan apps, tech support, family emergency,
sextortion, romance, tax/govt schemes, SIM swap, marketplace advance-fee,
insurance, card fraud).

Also emits NOISE-AUGMENTED copies that imitate speech-to-text errors (dropped
words, corrupted spellings, missing punctuation) so the classifiers stay
reliable on imperfect live transcripts.

Usage:  python generate_synthetic.py  ->  datasets/conversations.csv
        columns: text,label,category
"""
import csv
import random
import re
from pathlib import Path

random.seed(42)

OUT = Path(__file__).parent / "datasets" / "conversations.csv"

# ---------------------------------------------------------------- slot pools
NAMES = ["Ramesh", "Suresh", "Priya", "Anita", "Vijay", "Deepak", "Kavitha",
         "Arjun", "Meena", "Rahul", "Sneha", "Karthik", "Pooja", "Manoj",
         "Sharma", "Verma", "Iyer", "Reddy", "Das", "Patel"]
BANKS = ["SBI", "HDFC Bank", "ICICI Bank", "Axis Bank", "Punjab National Bank",
         "Canara Bank", "Kotak Bank", "Bank of Baroda", "Union Bank", "IDBI Bank"]
AGENCIES = ["CBI", "Enforcement Directorate", "Mumbai Police cyber cell",
            "Delhi Police crime branch", "Customs department", "TRAI",
            "Income Tax department", "Narcotics Control Bureau", "RBI",
            "Hyderabad cyber crime police"]
CRIMES = ["money laundering", "a drug parcel seized at customs",
          "illegal transactions", "a human trafficking case",
          "fraudulent SIM cards issued in your name",
          "a parcel containing illegal items", "hawala transactions",
          "obscene material found in your courier"]
AMOUNTS = ["50,000 rupees", "2 lakh rupees", "1,80,000 rupees", "95,000 rupees",
           "3.5 lakh rupees", "25,000 rupees", "4 lakhs", "9,999 rupees",
           "15 lakh rupees", "62,500 rupees"]
COMPANIES = ["Amazon", "Flipkart", "FedEx", "BlueDart", "Paytm", "PhonePe",
             "Airtel", "Jio", "your electricity board", "DHL", "Myntra"]
SENSITIVE = ["OTP", "one time password", "PIN", "ATM PIN", "UPI PIN", "CVV",
             "card number", "Aadhaar number", "net banking password",
             "debit card details", "account number and IFSC", "PAN number",
             "card expiry date", "mother's maiden name"]
RELATIVES = ["son", "daughter", "nephew", "brother", "friend from college",
             "grandson"]
PLACES = ["Chennai", "Mumbai", "Delhi", "Bangalore", "Hyderabad", "Pune",
          "Kochi", "Lucknow", "Jaipur", "Nagpur"]
TIMES = ["tomorrow morning", "this evening", "on Sunday", "next week",
         "after lunch", "around 6 pm", "on the 15th", "within one hour"]
SAFE_TOPICS = ["the wedding", "the cricket match", "your health checkup",
               "the school admission", "the new flat", "the office project",
               "amma's birthday", "the train tickets", "the function at home",
               "the society meeting", "the weekend trip"]
APPS = ["AnyDesk", "TeamViewer", "QuickSupport", "screen share"]
STOCKS = ["Adani", "Tata Motors", "a pre-IPO allotment", "US dollar trading",
          "Bitcoin", "a new crypto token", "bank nifty options"]

# ------------------------------------------------------------- fraud (label 2)
# category -> list of caller-side templates
FRAUD: dict[str, list[str]] = {
    "digital_arrest": [
        "I am calling from {agency}. A case of {crime} has been registered against your Aadhaar number. You must cooperate with the investigation immediately or a warrant will be issued.",
        "This is officer {name} from {agency}. Your name has come up in {crime}. Do not disconnect this call and do not tell anyone about this investigation, it is confidential.",
        "You are under digital arrest. Stay on this video call. If you disconnect, police will come to your house and arrest you in front of your neighbours.",
        "Your bank accounts will be frozen within two hours by order of {agency}. To verify your innocence, transfer {amount} to the RBI safe account we are providing.",
        "We have issued a notice against you for {crime}. To avoid arrest {time}, you must pay a security deposit of {amount} right now. It will be refunded after verification.",
        "I am senior inspector {name}. Your parcel to {place} was seized with illegal items. Stay on the line, we are connecting you to the {agency} for interrogation.",
        "Do not tell your family about this call. This is a national security matter. Keep your phone with you and remain on video until the verification is complete.",
    ],
    "courier_customs": [
        "I am calling from {company} courier. A parcel booked on your Aadhaar to {place} contains illegal items. The case is being transferred to the cyber police.",
        "Your international shipment is held at customs in {place}. Pay the clearance fee of {amount} now or a criminal complaint will be filed against you.",
        "This is {company} customer care. A parcel in your name with drugs was intercepted. Press one to talk to the narcotics officer handling your case.",
        "Your courier contains four passports and credit cards. This is identity theft. To prove your innocence you must verify your bank holdings with the officer.",
    ],
    "bank_kyc": [
        "Sir, I am calling from {bank} head office. Your KYC has expired and your account will be blocked today. Please tell me the {sensitive} to keep your account active.",
        "Your {bank} account will be suspended {time} because your PAN card is not linked. I can link it on this call, just confirm your {sensitive}.",
        "We are updating the bank server. Customers must verify tonight. Please read out your {sensitive}, otherwise your account gets suspended {time}.",
        "Madam, this is the {bank} verification department. Your account shows suspicious KYC documents. Confirm your {sensitive} to avoid freezing.",
    ],
    "card_fraud": [
        "Madam, your debit card is being misused in {place} right now. To block the transaction immediately I need your {sensitive} for verification.",
        "Your {bank} account shows an unauthorized debit of {amount}. To reverse it, share the {sensitive} that has just been sent to your mobile.",
        "This is the {bank} fraud prevention team. Someone tried to take a loan on your account. Confirm your {sensitive} so we can cancel the request.",
        "Your credit card reward points worth {amount} are expiring tonight. To redeem them into your account I need your card number and the {sensitive}.",
    ],
    "upi_refund": [
        "Sir, {amount} was wrongly debited from your account by {company}. I am sending a refund link, just enter your {sensitive} on that page to receive the money.",
        "You have received a cashback of {amount} from {company}. Accept the collect request on your UPI app and enter your {sensitive} to claim it.",
        "I have sent you a QR code. Scan it and enter your {sensitive}, the refund of {amount} will come to your account instantly.",
        "Sir, I transferred {amount} to your number by mistake, my family is in hospital. Please send it back to this UPI id right now, I am begging you.",
    ],
    "tech_support_remote": [
        "Your {company} order was cancelled. For the refund, download the {app} app and tell me the code shown on your screen.",
        "This is technical support. Your phone has a virus that is leaking your bank details. Install {app} so I can clean it remotely, then log in to your bank to check.",
        "Sir, your computer is sending error reports to our server. Allow me remote access through {app} and keep your net banking open for verification.",
        "To activate the offer I am sending an APK file on WhatsApp. Install it and give the permissions, then the {amount} will be credited.",
    ],
    "utility": [
        "Your electricity connection will be disconnected tonight because last month's bill was not updated. Pay {amount} immediately on the number I send you.",
        "This is the gas agency. Your subsidy of {amount} is blocked because your bank is not linked. Give me your {sensitive} to release it.",
        "Your FASTag KYC is incomplete and your vehicle will be blacklisted {time}. Pay the reactivation charge of {amount} on this link now.",
    ],
    "lottery_prize": [
        "Congratulations, your number has won {amount} in the {company} lucky draw. To claim the prize, pay the registration charge and share your {sensitive}.",
        "You have won a lottery of {amount} from the KBC show. Before the prize is released, the GST amount must be paid to the government account we give you.",
        "Your SIM card lucky draw prize of {amount} is approved. Deposit the small processing fee of {amount} first, then the full amount comes to your account.",
    ],
    "job_task": [
        "You are selected for a work from home job paying {amount} per month. First complete the joining formality by transferring the refundable deposit.",
        "Simple online task, just like YouTube videos and rate hotels. You earned {amount} in the trial. To withdraw it, first recharge your task wallet with {amount}.",
        "Madam, your part time job commission of {amount} is stuck. Complete the prepaid task of {amount} and the full amount plus bonus releases together.",
    ],
    "investment": [
        "Sir, our research team gives guaranteed returns. Invest {amount} in {stock} today and it doubles in three weeks, one hundred percent assured profit.",
        "Join our VIP trading group. Members earned {amount} last week from {stock}. Download our institutional trading app, not from Play Store, from the link I send.",
        "Your trading account profit is {amount} but to withdraw you must pay the income tax of {amount} first to our settlement account.",
        "Madam, invest in {stock} through me, my company has insider allotment quota. Transfer to the corporate account today itself, the quota closes {time}.",
    ],
    "loan_app": [
        "Your instant loan of {amount} is approved with no documents. Just pay the processing fee of {amount} first and the loan hits your account in ten minutes.",
        "Sir, your loan EMI is overdue. Pay {amount} today on this UPI or we will call every contact in your phone and send your photos to them.",
        "This is the loan recovery department. Your file has gone legal. Settle {amount} right now or officers will visit your house and office {time}.",
    ],
    "family_emergency": [
        "Uncle, I am your {relative}, I am in serious trouble in {place}, police caught me. Do not tell anyone. Send {amount} to this number right now, please hurry.",
        "Hello, I am calling from {place} hospital. Your {relative} met with an accident and is in the ICU. We need {amount} immediately to start the operation.",
        "Sir, your {relative} has been detained by police in {place} in a ragging case. I am the station writer, pay {amount} quietly and we settle it before the FIR.",
    ],
    "sextortion": [
        "Your video from the video call has been recorded. If you do not pay {amount} right now it will be sent to your family and posted on YouTube.",
        "I am calling from the cyber cell. A girl has filed a complaint with your video. The officer can close the file if you compensate {amount} today.",
        "We have your private chat and screen recording. Pay {amount} on this UPI within one hour or everything goes to your contact list.",
    ],
    "romance_gift": [
        "Hello dear, I sent you a gift box with a phone, jewellery and dollars from London. It is at {place} airport customs, pay the duty of {amount} to release it.",
        "My love, my bank here is blocked, I need {amount} for the flight ticket to come and meet you. I will return everything when we meet, trust me.",
    ],
    "govt_scheme_tax": [
        "This is the Income Tax department. Your refund of {amount} is approved but your account is not validated. Confirm your {sensitive} to receive it today.",
        "Under the PM scheme your family is eligible for {amount}. To register, pay the file charge of {amount} and share your Aadhaar and bank passbook photo.",
        "Your PAN card will be deactivated {time} due to new government rules. Press one and confirm your {sensitive} to keep it active.",
    ],
    "sim_swap": [
        "I am calling from {company} network department. Your SIM will be blocked in 24 hours for KYC. Dial the code star four zero one hash with the number I give to keep it active.",
        "Sir, your number is selected for a free 5G upgrade. I am sending a code by SMS, forward it back to this number to activate the new SIM.",
        "Your SIM verification is pending. Tell me the {sensitive} that just came on your phone and your service will continue without interruption.",
    ],
    "marketplace_advance": [
        "I am army officer {name}, I saw your listing. I cannot come due to posting, I will pay through UPI in advance. First accept the request I sent to receive the token amount.",
        "I want to buy your item, I am from CRPF canteen. I sent {amount} but it shows pending, scan the QR I sent and enter your {sensitive} to receive it.",
        "Madam, regarding the sofa you listed, my driver will collect it. To pay you I need your card number and the {sensitive}, we pay directly from the unit account.",
    ],
    "insurance": [
        "Sir, your LIC policy bonus of {amount} is unclaimed and lapses {time}. Pay the revival fee of {amount} and share your {sensitive} for direct settlement.",
        "This is from the insurance regulatory office. Your policy was mis-sold and you are owed {amount} compensation. To process it, transfer the file opening charge first.",
    ],
}

# -------------------------------------------------------- suspicious (label 1)
SUSPICIOUS: dict[str, list[str]] = {
    "bank_kyc": [
        "Hello sir, I am calling from {bank} regarding your account. There is an important verification pending. Are you free to complete it now on the call?",
        "Madam, your KYC documents are incomplete. This is the last date for updating. I can do it for you on this call itself in two minutes.",
        "Hello, we noticed unusual activity on your account. Nothing to worry, but we should verify your identity before {time}.",
    ],
    "card_fraud": [
        "Your credit card annual fee will be charged {time}, but I can reverse it today itself. Just keep your card with you and stay on the call.",
        "Sir, this is the card department. Your card has been shortlisted for a limit upgrade. I will need to verify some details to proceed.",
    ],
    "govt_scheme_tax": [
        "I am calling from the {agency} office in {place}. We need to verify some details regarding your PAN card. Is this a good time to talk?",
        "Sir, you have an unclaimed benefit of {amount} pending in your name. I just need to confirm a few personal details to process it.",
    ],
    "loan_app": [
        "Sir, your mobile number is selected for a special loan offer of {amount} with zero interest. I only need some basic details to activate it.",
    ],
    "insurance": [
        "This is regarding your insurance policy. There is a bonus amount to release, but the policy shows a mismatch. Can you confirm your date of birth and account details?",
    ],
    "sim_swap": [
        "Sir, I am from the telecom department. Your number verification is pending, otherwise services may be interrupted. Let me guide you through the steps.",
    ],
    "investment": [
        "Good evening sir, I am from a SEBI registered advisory. Our premium stock tips gave forty percent returns last month. Shall I add you to the group?",
    ],
    "job_task": [
        "Hello, I got your resume from a job portal. There is a high paying online position open, minimal work. Are you interested in the details?",
    ],
    "tech_support_remote": [
        "Sir, this is from {company} customer support. There is a problem with your recent order payment. I will help you fix it, please stay on the line.",
    ],
}

# -------------------------------------------------------------- safe (label 0)
SAFE_TEMPLATES = [
    "Hi {name}, how are you? I was thinking we could meet {time} to talk about {topic}.",
    "Hello, this is {name} from the {place} office. The meeting about {topic} has been moved to {time}, please inform the team.",
    "Amma asked me to call you. She wants to know if you are coming home {time} for {topic}.",
    "Sir, your {company} order has been shipped and will be delivered {time}. No payment is pending, it is fully prepaid.",
    "Good morning, this is a reminder from the clinic. Your appointment with the doctor is {time}. Please carry your previous reports.",
    "Hey, did you watch {topic} yesterday? Unbelievable finish. Call me back when you are free.",
    "Hello {name}, the society maintenance meeting is {time}. We will discuss the water tank repair and {topic}.",
    "Sir, I am calling from {bank} just to inform you that your new cheque book has been dispatched to your registered address.",
    "Hi, this is {name}, {relative} of Ramu. We reached {place} safely. The function is {time}, hope you can make it.",
    "Your table booking for {time} is confirmed. For any changes please call us back on this same number. Thank you.",
    "Hello, the school called about {topic}. The parent teacher meeting is {time}. One of us should attend.",
    "Bro, the tickets to {place} are booked for {time}. I will send the details on WhatsApp. Split the cost later, no hurry.",
    "Hi {name}, I saw the flat in {place} today. It is good but let us discuss the rent {time} before deciding.",
    "Sir, your car service is complete. You can collect the vehicle {time}. The bill has been sent to your registered email.",
    "Hello sir, this is the {place} branch. Your fixed deposit matures {time}. You can visit the branch anytime to renew it, no urgency.",
    "Hi, courier from {company} here, I am outside your gate for the delivery. Should I leave the package with security?",
    "Good afternoon, calling from the dental clinic to reschedule your cleaning to {time}. Reply or call back at your convenience.",
    "Hello {name}, coach here. Practice is shifted to {time} because of the rain. Inform the others in the team group.",
]

SLOTS = {
    "name": NAMES, "bank": BANKS, "agency": AGENCIES, "crime": CRIMES,
    "amount": AMOUNTS, "company": COMPANIES, "sensitive": SENSITIVE,
    "relative": RELATIVES, "place": PLACES, "time": TIMES,
    "topic": SAFE_TOPICS, "app": APPS, "stock": STOCKS,
}

FILLERS_PRE = ["", "", "Hello. ", "Hello sir. ", "Yes madam, listen. ",
               "Okay listen carefully. ", "See, ", "Actually, ", "Look, "]
FILLERS_POST = ["", "", " Are you understanding?", " Please cooperate.",
                " This is very urgent.", " Do it now itself.", " Okay?",
                " Please note it down.", " Time is very less."]
SAFE_POST = ["", "", " Talk to you later.", " Okay then, bye.",
             " Take care.", " See you soon.", " Thanks, bye."]


def fill(template: str) -> str:
    return re.sub(r"\{(\w+)\}", lambda m: random.choice(SLOTS[m.group(1)]), template)


# ----------------------------------------------------- STT-noise augmentation
def stt_noise(text: str) -> str:
    """Imitate live-transcription damage: lost words, corrupted words,
    flattened punctuation — the classifier must survive all of it."""
    words = text.split()
    out = []
    for w in words:
        r = random.random()
        if r < 0.06:
            continue                      # word dropped entirely
        if r < 0.12 and len(w) > 4:
            i = random.randrange(1, len(w) - 1)   # corrupted spelling
            w = w[:i] + random.choice("aeioubdgpt") + w[i + 1:]
        out.append(w)
    noisy = " ".join(out)
    if random.random() < 0.5:
        noisy = noisy.replace(",", "").replace(".", "")
    return noisy


def build_rows():
    rows: list[tuple[str, int, str]] = []

    for category, templates in FRAUD.items():
        for t in templates:
            for _ in range(10):
                text = random.choice(FILLERS_PRE) + fill(t) + random.choice(FILLERS_POST)
                rows.append((text.strip(), 2, category))

    for category, templates in SUSPICIOUS.items():
        for t in templates:
            for _ in range(14):
                text = random.choice(FILLERS_PRE) + fill(t) + random.choice(FILLERS_POST)
                rows.append((text.strip(), 1, category))

    for t in SAFE_TEMPLATES:
        for _ in range(34):
            rows.append((fill(t) + random.choice(SAFE_POST), 0, "none"))

    # STT-noise copies of ~35% of everything
    noisy = [(stt_noise(t), lb, cat) for t, lb, cat in rows if random.random() < 0.35]
    rows += noisy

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
    cats = set()
    for _, lb, cat in rows:
        counts[lb] += 1
        if lb == 2:
            cats.add(cat)
    print(f"Wrote {len(rows)} rows -> {OUT}")
    print(f"  safe={counts[0]}  suspicious={counts[1]}  fraud={counts[2]}")
    print(f"  fraud categories ({len(cats)}): {sorted(cats)}")


if __name__ == "__main__":
    main()
