"""
Synthetic SMS dataset generator for AlertSphere's message-spam classifier.

Three classes:
  0 = ham    legitimate: bank/txn alerts, real OTPs, delivery updates + open-box
             delivery codes, ride OTPs, bills, bookings, govt/utility, personal
  1 = spam   unsolicited-but-legitimate marketing: store/grocery deals, e-commerce
             sales, food/telecom offers, loan/insurance OFFERS, store lucky draws
  2 = fraud  actual scams: KYC/account phishing, card/OTP theft to unblock an
             account, lottery-with-a-FEE, refund/tax scams, job scams, customs /
             redelivery FEE scams, digital arrest, sextortion, UPI-PIN traps

The hard part (and the source of real false positives) is that legit and scam
messages share vocabulary. The dataset deliberately teaches the boundaries:

  * "Share the Open Box Delivery Code with the delivery agent"      -> HAM
    "Share the OTP to verify/unblock your account"                  -> FRAUD
  * "Shop for Rs2000 and win exciting gifts" (store lucky draw)     -> SPAM
    "You WON Rs 25 lakh, pay processing fee to claim"               -> FRAUD
  * "Get a personal loan up to Rs 5 lakh, apply now"  (offer)       -> SPAM
    "Your loan is APPROVED, pay Rs 2500 processing fee to disburse" -> FRAUD
  * "Rs 500 refund credited to your account"                        -> HAM
    "Your refund failed, update card details to receive"            -> FRAUD

Usage:  python data/generate_sms.py  ->  datasets/sms.csv
        columns: text,label,category
"""
import csv
import random
from pathlib import Path

random.seed(11)

OUT = Path(__file__).parent / "datasets" / "sms.csv"

# ----------------------------------------------------------------- slot pools
BANKS = ["SBI", "HDFC", "ICICI", "Axis", "PNB", "Kotak", "BoB", "Canara",
         "Union Bank", "IDBI", "Yes Bank", "IndusInd"]
COS = ["Amazon", "Flipkart", "Myntra", "Ajio", "Meesho", "Snapdeal", "Tata Cliq"]
COURIERS = ["Ekart", "Delhivery", "BlueDart", "DTDC", "XpressBees", "Shadowfax",
            "Amazon Logistics"]
STORES = ["POTHYS", "Saravana Stores", "DMart", "Reliance Fresh", "More",
          "Spencers", "Big Bazaar", "Nilgiris", "Grand", "Vishal Mega Mart",
          "Star Bazaar", "Ratna Stores"]
FOOD = ["Swiggy", "Zomato", "Dominos", "EatFit", "Behrouz", "FreshMenu"]
TELCO = ["Jio", "Airtel", "Vi", "BSNL"]
BRANDS = ["Nike", "Adidas", "Levis", "Samsung", "OnePlus", "boAt", "Puma",
          "Apple", "Lenovo", "HP", "Realme", "Redmi"]
MODELS = ["iPhone 15", "Galaxy M14", "OnePlus Nord", "boAt Airdopes",
          "Redmi Note 13", "Apple Watch", "Nike Air Max", "Levis Jeans"]
VEG = [("Onion", 26), ("Tomato", 20), ("Potato", 30), ("Sugar", 42),
       ("Rice", 58), ("Dal", 120), ("Oil", 140), ("Apple", 160)]
NAMES = ["Menon", "Sharma", "Kumar", "Iyer", "Reddy", "Das", "Nair", "Rao"]
BILLERS = ["electricity", "water", "broadband", "gas", "DTH", "mobile"]
DAYS = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Weekend"]
GADGETS = ["car", "bike", "iPhone", "gift hamper", "shopping voucher"]
AGENCIES = ["CBI", "Cyber Cell", "TRAI", "Mumbai Police", "Narcotics Dept"]
CODES = ["SAVE50", "FLAT30", "NEW200", "GET40", "WELCOME10", "FEAST25"]


def dig(n=6):
    return "".join(random.choice("0123456789") for _ in range(n))


def amt():
    return random.choice(
        ["49", "99", "199", "250", "499", "780", "999", "1,299", "1,999",
         "2,450", "4,999", "5,999", "8,540", "10,000", "12,500", "49,999"])


def big():
    return random.choice(["1 lakh", "2 lakh", "5 lakh", "10 lakh", "25 lakh",
                           "50 lakh", "9,90,000", "1 crore"])


def track():
    return random.choice("FMPP OD BD SF XB DL".split()) + dig(random.choice([9, 10, 11]))


def acc():
    return dig(4)


PROMO_LINK = ["bit.ly/" + dig(4), "amzn.to/" + dig(4), "myntra.com/sale",
              "fkrt.it/" + dig(4), "swgy.app/" + dig(4)]
SCAM_LINK = ["bit.ly/" + dig(4), "rb.gy/" + dig(4), "tinyurl.com/kyc" + dig(3),
             "sbi-verify.co", "kyc-update.xyz", "npci-refund.top",
             "secure-bank.in", "hdfc-alert.info", "gov-refund.online"]

# ------------------------------------------------------------------ templates
# Each entry: (category, template). {slots} are filled from SLOTS below.
HAM = [
    # --- delivery: open-box codes & delivery OTP (the key hard negatives) ---
    ("delivery_code", "Ekart Update: {model} {track} will be delivered by {time} today. Share Open Box Delivery Code {otp} at the time of open box delivery."),
    ("delivery_code", "Ekart Update: OTP {otp} for your shipment {model} with tracking id {track}. Share the OTP only after checking the product."),
    ("delivery_code", "{courier}: Your {co} order is out for delivery. Share delivery code {otp} with the delivery agent to complete delivery."),
    ("delivery_code", "Flipkart: Delivery code {otp} for order {track}. Provide it to the Wishmaster on delivery. Do not prepay anything."),
    ("delivery_code", "Amazon: Your package arrives today. Give the delivery OTP {otp} to the delivery associate at handover."),
    ("delivery_code", "{courier}: Open box delivery for {model}. Share code {otp} with our executive after inspecting the item."),
    ("ride_otp", "Your Uber is arriving. {model2} {plate}, driver {name}. Share OTP {otp} with the driver to start the ride."),
    ("ride_otp", "Ola ride confirmed. Driver {name}, {plate}. Ride OTP {otp}. Share it only with your driver."),
    # --- delivery status (no code) ---
    ("delivery", "Your {co} order {track} has been shipped and will arrive by {date}. Track in the app."),
    ("delivery", "Out for delivery: your {co} package {track}. Our agent will call before arrival. Prepaid, no payment due."),
    ("delivery", "Your {co} order has been delivered. Thank you for shopping with us!"),
    ("delivery", "Order confirmed! Your {co} order {track} of Rs {amt} will be delivered by {date}."),
    # --- bank / transaction alerts ---
    ("txn", "Dear customer, Rs {amt} debited from your {bank} A/c XX{acc} on {date}. Avl Bal Rs {amt}. Not you? Call 1800customer."),
    ("txn", "Rs {amt} credited to your {bank} A/c XX{acc} via UPI. Ref {ref}. Bal Rs {amt}."),
    ("txn", "Your {bank} Credit Card XX{acc} used for Rs {amt} at {co}. Avl limit Rs {amt}. Not you? Block via app."),
    ("txn", "UPI: You paid Rs {amt} to {store} from A/c XX{acc}. UPI Ref {ref}. -{bank}"),
    ("txn", "{bank}: Rs {amt} auto-debited for your {biller} bill. Available balance Rs {amt}."),
    ("txn", "Rs {amt} refund credited to your {bank} A/c XX{acc} for your {co} return. Ref {ref}."),
    # --- real OTP (advisory, never share) ---
    ("otp", "{otp} is your OTP for {co} login. Valid for 10 minutes. Do not share it with anyone."),
    ("otp", "{otp} is the OTP for your {bank} transaction of Rs {amt}. {bank} never asks for OTP. Do not share."),
    ("otp", "Your verification code is {otp}. Please do not share this code with anyone, including bank staff."),
    ("otp", "{otp} is your one time password for {co}. It expires in 5 minutes. Keep it confidential."),
    # --- bills / reminders / recharge ---
    ("bill", "Reminder: your {biller} bill of Rs {amt} is due on {date}. Pay via the official app or website."),
    ("bill", "Your {telco} plan expires on {date}. Recharge Rs {amt} to continue enjoying services."),
    ("bill", "Your {bank} credit card statement is generated. Total due Rs {amt}, min due Rs {amt}, by {date}."),
    ("bill", "FASTag low balance Rs {amt}. Recharge via your bank app to avoid inconvenience."),
    ("bill", "Your EMI of Rs {amt} for {bank} loan is due on {date}. Please maintain sufficient balance."),
    # --- bookings / appointments ---
    ("booking", "Appointment confirmed with Dr {name} on {date} at {time}. Reply CANCEL to reschedule."),
    ("booking", "Booking confirmed! PNR {ref}, train on {date}. Happy journey. -IRCTC"),
    ("booking", "Your movie tickets are booked. Seats G{acc}. Show at {time}. -BookMyShow"),
    ("booking", "Your table for 4 at {name} restaurant is confirmed for {time} today."),
    # --- govt / utility ---
    ("govt", "Your Aadhaar-linked mobile update was successful. -UIDAI"),
    ("govt", "EPFO: Rs {amt} credited to your PF account. Passbook updated."),
    ("govt", "Your LPG cylinder booking is confirmed. Delivery by {date}. Amount Rs {amt} on delivery."),
    ("govt", "Vehicle {plate}: your PUC certificate expires on {date}. Renew at an authorised centre."),
    # --- personal ---
    ("personal", "Hey are we still on for lunch tomorrow? Let me know the time."),
    ("personal", "Reached home safely. Will call you in the evening. Take care."),
    ("personal", "Happy birthday! Wishing you a wonderful year ahead. See you Sunday."),
    ("personal", "Can you share the address for the function? I will reach by {time}."),
    ("personal", "Please pick up milk and bread on your way back. Thanks!"),
    ("personal", "Meeting moved to {time} tomorrow. Please update your calendar."),
]

SPAM = [
    # --- supermarket / grocery deals (POTHYS-style: the key spam pattern) ---
    ("store_deal", "{store} {day} Deals! {veg1} Rs {p1}/kg, {veg2} Rs {p2}/kg, {veg3} Rs {p3}/kg. Visit your nearest store today!"),
    ("store_deal", "{store}: Mega {day} Sale! Up to 50% off on groceries and household. Shop in-store this week."),
    ("store_deal", "New arrivals at {store}! Fresh stock of {brand} now available. Visit us today for best prices."),
    ("store_deal", "{store} lucky draw: shop for Rs {amt} this week and win exciting gifts! T&C apply."),
    ("store_deal", "Buy 1 Get 1 FREE on all {brand} at {store}. Offer valid till {date}. Hurry!"),
    ("store_deal", "{store} Big Savings: flat {p1}% off on {veg1}, {veg2} and more. Offer ends {date}."),
    # --- e-commerce sales ---
    ("promo", "MEGA SALE! Flat 70% OFF on {brand} at {co}. Shop now before stock runs out! {plink}"),
    ("promo", "{co} Big Billion Days: up to {p1}% off + extra {p2}% on {brand}. Shop now: {plink}"),
    ("promo", "Your {co} cart is waiting! Get Rs {amt} off with code {code}. Limited time. {plink}"),
    ("promo", "Flash Sale on {co}! {brand} starting Rs {amt}. Ends midnight tonight. {plink}"),
    # --- food / restaurant ---
    ("promo", "{food}: Flat {p1}% off on your next order! Use code {code}. Order now. {plink}"),
    ("promo", "Hungry? Get {p1}% off + free delivery on {food}. Code {code}. Order before 11 PM."),
    # --- loan / insurance / card OFFERS (not phishing) ---
    ("loan_spam", "Get a personal loan up to Rs {big} at low interest. Instant approval, minimal documents. Call now."),
    ("loan_spam", "Your {bank} pre-approved loan of Rs {big} is ready. Reply LOAN or call to know more."),
    ("loan_spam", "Secure your family with {bank} term insurance. Cover Rs {big} at just Rs {amt}/month."),
    ("loan_spam", "Upgrade your {bank} credit card to Platinum with zero annual fee. Reply YES to apply."),
    # --- telecom / dth offers ---
    ("promo", "{telco} offer: recharge Rs {amt} and get 2GB/day extra data free! Recharge now."),
    ("promo", "Special {telco} offer for you: unlimited calls + 2GB/day at Rs {amt}. Upgrade today."),
    # --- generic marketing ---
    ("promo", "Win exciting prizes! Take our quick survey and get a free voucher. {plink}"),
    ("promo", "Double your returns! Join our free stock market tips group today. {plink}"),
    ("promo", "Learn digital marketing online! Flat {p1}% off on all courses this week. Enroll now. {plink}"),
    ("promo", "Book your dream home at prime location! Prices from Rs {big}. Free site visit. Call now."),
]

FRAUD = [
    # --- KYC / account phishing ---
    ("phishing_kyc", "URGENT: Your {bank} account will be BLOCKED today. Complete KYC now: {slink}"),
    ("phishing_kyc", "Dear customer, your {bank} netbanking is suspended. Verify at {slink} to reactivate immediately."),
    ("phishing_kyc", "Your {bank} A/c is on hold due to incomplete KYC. Update PAN and Aadhaar here: {slink}"),
    ("phishing_kyc", "Your {telco} SIM will be deactivated in 24 hrs. Complete KYC verification: {slink}"),
    # --- card / OTP theft to unblock account (fraud OTP, NOT delivery) ---
    ("card_fraud", "Your {bank} debit card is blocked. Reactivate by verifying card number and CVV at {slink}."),
    ("otp_theft", "Dear customer, share the OTP sent to your mobile to verify and unblock your {bank} account."),
    ("otp_theft", "Someone tried to access your {bank} account. Share the OTP to secure it or call {phone} now."),
    ("otp_theft", "You have received Rs {amt}. To accept, enter your UPI PIN here within 10 minutes: {slink}"),
    ("reward_scam", "Your {bank} reward points worth Rs {amt} expire today. Login and redeem now: {slink}"),
    # --- lottery / prize WITH a fee (vs store lucky-draw = spam) ---
    ("lottery", "Congratulations! You WON Rs {big} in the KBC lucky draw. Pay processing fee to claim: {slink}"),
    ("lottery", "Your number won a lottery of Rs {big}! Share bank details and pay GST at {slink} to receive."),
    ("lottery", "You are today's lucky winner of a {gadget}! Pay registration Rs {amt} to claim: {slink}"),
    # --- refund / tax / bill scams ---
    ("refund_scam", "Your {co} refund of Rs {amt} failed. Update your card details to receive it: {slink}"),
    ("refund_scam", "Income Tax refund of Rs {amt} approved. Verify your bank account to receive: {slink}"),
    ("refund_scam", "Your electricity bill payment failed. Avoid disconnection tonight, pay here: {slink}"),
    ("electricity_scam", "Your electricity will be disconnected tonight. Update now or call {phone} to avoid. {slink}"),
    # --- job scams ---
    ("job_scam", "Earn Rs {amt}/day from home! Easy task, just like YouTube videos. Join WhatsApp {phone}."),
    ("job_scam", "You are selected for a part-time job! Rs {amt} weekly. Pay Rs {amt} registration: {slink}"),
    # --- delivery / customs FEE scams (asks for money, unlike legit delivery) ---
    ("delivery_scam", "Your parcel is held at customs. Pay Rs {amt} clearance fee to release it: {slink}"),
    ("delivery_scam", "Your courier could not be delivered. Pay Rs {amt} redelivery charge here: {slink}"),
    ("delivery_scam", "Your package is pending due to an unpaid Rs {amt} shipping fee. Pay now: {slink}"),
    # --- loan approved, pay fee ---
    ("loan_scam", "Your loan of Rs {big} is APPROVED! Pay Rs {amt} processing fee to disburse: {slink}"),
    # --- digital arrest / threat / sextortion ---
    ("digital_arrest", "This is {agency}. A case is registered against your Aadhaar. Call {phone} immediately or a warrant will be issued."),
    ("digital_arrest", "Your Aadhaar was used in illegal activity. Contact {agency} at {phone} now to avoid arrest."),
    ("sextortion", "We have your private video. Pay Rs {amt} or it will be sent to all your contacts. Reply now."),
]


def phone():
    return random.choice(["+9198", "+9199", "+9170", "+9188", "9876", "8123"]) + dig(6)


def plate():
    st = random.choice(["TN", "KA", "MH", "DL", "AP", "KL"])
    return f"{st}{dig(2)}{random.choice('ABXYZ')}{dig(4)}"


def fill(t: str) -> str:
    veg = random.sample(VEG, 3)
    repl = {
        "bank": random.choice(BANKS), "co": random.choice(COS),
        "store": random.choice(STORES), "courier": random.choice(COURIERS),
        "food": random.choice(FOOD), "telco": random.choice(TELCO),
        "brand": random.choice(BRANDS), "model": random.choice(MODELS),
        "model2": random.choice(["Swift", "WagonR", "i20", "Nexon", "Baleno"]),
        "amt": amt(), "big": big(), "otp": dig(6), "track": track(),
        "acc": acc(), "ref": dig(random.choice([6, 8])), "date": f"{random.randint(1,28)}-Jul",
        "time": f"{random.randint(1,11)} {random.choice(['AM','PM'])}",
        "name": random.choice(NAMES), "biller": random.choice(BILLERS),
        "day": random.choice(DAYS), "gadget": random.choice(GADGETS),
        "agency": random.choice(AGENCIES), "code": random.choice(CODES),
        "phone": phone(), "plate": plate(),
        "plink": random.choice(PROMO_LINK), "slink": random.choice(SCAM_LINK),
        "veg1": veg[0][0], "veg2": veg[1][0], "veg3": veg[2][0],
        "p1": str(veg[0][1]), "p2": str(veg[1][1]), "p3": str(veg[2][1]),
    }
    import re
    return re.sub(r"\{(\w+)\}", lambda m: repl[m.group(1)], t)


def noise(text: str) -> str:
    if random.random() < 0.18:
        text = text.lower()
    return text


def build_rows():
    rows = []
    plan = [(HAM, 0, 42), (SPAM, 1, 42), (FRAUD, 2, 40)]
    for pool, label, reps in plan:
        for cat, t in pool:
            for _ in range(reps):
                rows.append((noise(fill(t)), label, cat))
    rows = list({r[0]: r for r in rows}.values())  # dedup on text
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
