"""
Trains the SMS spam/fraud classifier on the synthetic SMS dataset.
  Risk classifier   (ham / spam / fraud)     -> models/sms_clf.joblib
  Category classifier (spam+fraud sub-types)  -> models/sms_type_clf.joblib
Both use MiniLM sentence embeddings -> calibrated LogisticRegression, matching
the call model so probabilities are trustworthy for thresholding.

Usage:
  python data/generate_sms.py
  python training/train_sms.py
"""
import csv
import sys
from pathlib import Path

import joblib
import numpy as np
from sklearn.calibration import CalibratedClassifierCV
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import classification_report, confusion_matrix
from sklearn.model_selection import train_test_split

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "data" / "datasets" / "sms.csv"
OUT_RISK = ROOT / "models" / "sms_clf.joblib"
OUT_TYPE = ROOT / "models" / "sms_type_clf.joblib"


def main():
    if not DATA.exists():
        sys.exit(f"Dataset not found: {DATA}\nRun data/generate_sms.py first.")

    texts, labels, cats = [], [], []
    with open(DATA) as f:
        for row in csv.DictReader(f):
            texts.append(row["text"])
            labels.append(int(row["label"]))
            cats.append(row["category"])
    y = np.array(labels)
    print(f"Loaded {len(texts)} SMS "
          f"(ham={sum(y==0)}, spam={sum(y==1)}, fraud={sum(y==2)})")

    from sentence_transformers import SentenceTransformer
    embedder = SentenceTransformer("all-MiniLM-L6-v2")
    X = embedder.encode(texts, normalize_embeddings=True, show_progress_bar=True)

    X_tr, X_te, y_tr, y_te = train_test_split(
        X, y, test_size=0.2, stratify=y, random_state=42)
    base = LogisticRegression(max_iter=3000, C=3.0,
                              class_weight={0: 1.0, 1: 0.9, 2: 1.1})
    clf = CalibratedClassifierCV(base, method="sigmoid", cv=5)
    clf.fit(X_tr, y_tr)
    print("\n=== SMS risk classifier (held-out) ===")
    pred = clf.predict(X_te)
    print(classification_report(y_te, pred, target_names=["ham", "spam", "fraud"]))
    print("confusion (rows=true ham/spam/fraud):")
    print(confusion_matrix(y_te, pred))
    ham_mask = y_te == 0
    fp = int((pred[ham_mask] != 0).sum())
    print(f"ham false-positive rate: {fp}/{int(ham_mask.sum())}")
    OUT_RISK.parent.mkdir(parents=True, exist_ok=True)
    joblib.dump(clf, OUT_RISK)
    print(f"Saved -> {OUT_RISK}")

    # category classifier over spam+fraud rows
    idx = [i for i, lb in enumerate(labels) if lb >= 1]
    Xc = X[idx]
    yc = np.array([cats[i] for i in idx])
    Xc_tr, Xc_te, yc_tr, yc_te = train_test_split(
        Xc, yc, test_size=0.2, stratify=yc, random_state=42)
    tbase = LogisticRegression(max_iter=3000, C=4.0, class_weight="balanced")
    tclf = CalibratedClassifierCV(tbase, method="sigmoid", cv=3)
    tclf.fit(Xc_tr, yc_tr)
    print("\n=== SMS category classifier (held-out) ===")
    print(classification_report(yc_te, tclf.predict(Xc_te), zero_division=0))
    joblib.dump(tclf, OUT_TYPE)
    print(f"Saved -> {OUT_TYPE}")


if __name__ == "__main__":
    main()
