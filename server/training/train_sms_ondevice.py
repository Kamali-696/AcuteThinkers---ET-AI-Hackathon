"""
Trains a COMPACT, ON-DEVICE SMS spam/fraud classifier and exports it as a small
JSON asset the Android app runs entirely on the phone — SMS content never
leaves the device.

Why bag-of-words logistic regression (not MiniLM): SMS spam is highly separable
with word unigrams+bigrams, so a linear model is ~as accurate while being tiny
(a few hundred KB of weights) and trivial to run in pure Kotlin with ZERO extra
Android dependencies and no network.

CRITICAL: the tokenizer here (`analyze`) must be byte-for-byte identical to the
Kotlin one in OnDeviceSms.kt, or features won't line up. Keep them in sync.

Output: android/app/src/main/assets/sms_model.json
  { labels, intercept[3], vocab[N], coef[3][N] }   # binary bag-of-words

Usage:
  python data/generate_sms.py
  python training/train_sms_ondevice.py
"""
import csv
import json
import math
import re
import sys
from pathlib import Path

import numpy as np
from sklearn.feature_extraction.text import CountVectorizer
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import classification_report
from sklearn.model_selection import train_test_split

ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT.parent
DATA = ROOT / "data" / "datasets" / "sms.csv"
OUT = REPO / "android" / "app" / "src" / "main" / "assets" / "sms_model.json"

LABELS = ["ham", "spam", "fraud"]

# ---- tokenizer: MUST match OnDeviceSms.kt exactly -------------------------
_TOK = re.compile(r"[a-z0-9]{2,}")


def analyze(text: str):
    toks = _TOK.findall(text.lower())
    grams = list(toks)
    for i in range(len(toks) - 1):
        grams.append(toks[i] + " " + toks[i + 1])
    return grams


def main():
    if not DATA.exists():
        sys.exit(f"Dataset not found: {DATA}\nRun data/generate_sms.py first.")

    texts, labels = [], []
    with open(DATA) as f:
        for row in csv.DictReader(f):
            texts.append(row["text"])
            labels.append(int(row["label"]))
    y = np.array(labels)
    print(f"Loaded {len(texts)} SMS (ham={sum(y==0)}, spam={sum(y==1)}, fraud={sum(y==2)})")

    vec = CountVectorizer(analyzer=analyze, binary=True, min_df=2, max_features=5000)
    X = vec.fit_transform(texts)
    print(f"vocabulary: {len(vec.vocabulary_)} features")

    X_tr, X_te, y_tr, y_te = train_test_split(
        X, y, test_size=0.2, stratify=y, random_state=42)
    clf = LogisticRegression(max_iter=3000, C=4.0,
                             class_weight={0: 1.0, 1: 0.9, 2: 1.1})
    clf.fit(X_tr, y_tr)
    print("\n=== on-device SMS classifier (held-out) ===")
    print(classification_report(y_te, clf.predict(X_te),
                                target_names=LABELS, zero_division=0))

    # ---- export: vocab (index by position) + coef rows aligned to LABELS ----
    # sklearn classes_ = [0,1,2] -> rows already align to ham/spam/fraud.
    inv_vocab = {i: t for t, i in vec.vocabulary_.items()}
    vocab = [inv_vocab[i] for i in range(len(inv_vocab))]
    coef = [[round(float(w), 5) for w in row] for row in clf.coef_]
    intercept = [round(float(b), 5) for b in clf.intercept_]

    OUT.parent.mkdir(parents=True, exist_ok=True)
    with open(OUT, "w") as f:
        json.dump({"labels": LABELS, "intercept": intercept,
                   "vocab": vocab, "coef": coef}, f, separators=(",", ":"))
    print(f"\nExported -> {OUT}  ({OUT.stat().st_size/1024:.0f} KB)")

    # ---- self-test: re-implement the KOTLIN inference from the exported JSON
    # to prove the port will behave identically ----
    model = json.loads(OUT.read_text())
    vindex = {t: i for i, t in enumerate(model["vocab"])}

    def predict(text):
        scores = list(model["intercept"])
        present = set(analyze(text)) & set(vindex.keys())
        for g in present:
            j = vindex[g]
            for c in range(3):
                scores[c] += model["coef"][c][j]
        m = max(scores)
        exps = [math.exp(s - m) for s in scores]
        tot = sum(exps)
        probs = [e / tot for e in exps]
        # ham-by-default thresholds, mirrored in Kotlin
        if probs[2] >= 0.50:
            lab = 2
        elif probs[1] >= 0.50:
            lab = 1
        else:
            lab = 0
        return LABELS[lab], probs

    tests = [
        # --- the real false positives from the user's phone (must NOT be fraud) ---
        ("POTHYS Supermarket Wednesday Deals Onion Big:Rs26/kg Tomato Rs20/kg Sugar Rs42/kg. Visit today!", "spam"),
        ("Ekart Update: OTP 014516 for your shipment Apple with tracking id FMPP3348270737. Share the OTP only after checking the product.", "ham"),
        ("Ekart Update: Apple iPhone 15 will be delivered by 11 pm today. Share Open Box Delivery Code 014516 at the time of open box delivery.", "ham"),
        # --- other legit hard negatives ---
        ("Rs 2450 debited from your HDFC A/c XX3421. Avl Bal Rs 8540.", "ham"),
        ("482190 is your OTP for Amazon login. Do NOT share this OTP with anyone.", "ham"),
        ("Your Flipkart order will be delivered today by 7 PM. Prepaid.", "ham"),
        ("Your Uber is arriving. Swift TN01AB1234, driver Kumar. Share OTP 4471 with the driver to start the ride.", "ham"),
        ("Hey are we still meeting tomorrow for lunch?", "ham"),
        # --- spam ---
        ("MEGA SALE 70% OFF on Nike. Shop now bit.ly/3xKq2", "spam"),
        ("Instant personal loan up to Rs 10 lakh! No documents. Call now.", "spam"),
        ("Saravana Stores lucky draw: shop for Rs 2000 this week and win exciting gifts!", "spam"),
        # --- fraud ---
        ("URGENT: Your SBI account will be BLOCKED today. Update KYC now: sbi-verify.co", "fraud"),
        ("Congratulations! You WON Rs 25 lakh in KBC. Claim: rb.gy/win99 pay processing fee first.", "fraud"),
        ("Your parcel is held at customs. Pay Rs 25 clearance fee to release: short.ly/claim", "fraud"),
        ("Dear customer, share the OTP sent to your mobile to verify and unblock your SBI account.", "fraud"),
        ("Your loan of Rs 5 lakh is APPROVED! Pay Rs 2500 processing fee to disburse: bit.ly/loan9", "fraud"),
    ]
    print("\n=== self-test (mimics Kotlin inference from the exported asset) ===")
    ok = 0
    for text, exp in tests:
        lab, probs = predict(text)
        good = lab == exp
        ok += good
        print(f"[{lab:5}] {'ok ' if good else 'MISS'} p={[round(p,2) for p in probs]}  {text[:46]}")
    print(f"{ok}/{len(tests)} correct")


if __name__ == "__main__":
    main()
