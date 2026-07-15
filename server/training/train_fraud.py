"""
Trains BOTH text models on the synthetic dataset:
  1. Risk classifier   (safe / suspicious / fraud)      -> models/fraud_clf.joblib
  2. Scam-type classifier (18 fraud categories)         -> models/scamtype_clf.joblib
Both use MiniLM sentence embeddings -> LogisticRegression.

Usage:
  python data/generate_synthetic.py
  python training/train_fraud.py
"""
import csv
import sys
from pathlib import Path

import joblib
import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import classification_report
from sklearn.model_selection import train_test_split

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "data" / "datasets" / "conversations.csv"
OUT_RISK = ROOT / "models" / "fraud_clf.joblib"
OUT_TYPE = ROOT / "models" / "scamtype_clf.joblib"


def main():
    if not DATA.exists():
        sys.exit(f"Dataset not found: {DATA}\nRun data/generate_synthetic.py first.")

    texts, labels, cats = [], [], []
    with open(DATA) as f:
        for row in csv.DictReader(f):
            texts.append(row["text"])
            labels.append(int(row["label"]))
            cats.append(row["category"])
    y = np.array(labels)
    print(f"Loaded {len(texts)} examples "
          f"(safe={sum(y==0)}, suspicious={sum(y==1)}, fraud={sum(y==2)})")

    print("Encoding with all-MiniLM-L6-v2 ...")
    from sentence_transformers import SentenceTransformer
    embedder = SentenceTransformer("all-MiniLM-L6-v2")
    X = embedder.encode(texts, normalize_embeddings=True, show_progress_bar=True)

    # ---------------- risk classifier
    X_tr, X_te, y_tr, y_te = train_test_split(
        X, y, test_size=0.2, stratify=y, random_state=42)
    risk = LogisticRegression(max_iter=2000, C=4.0, class_weight="balanced")
    risk.fit(X_tr, y_tr)
    print("\n=== Risk classifier (held-out) ===")
    print(classification_report(
        y_te, risk.predict(X_te), target_names=["safe", "suspicious", "fraud"]))
    OUT_RISK.parent.mkdir(parents=True, exist_ok=True)
    joblib.dump(risk, OUT_RISK)
    print(f"Saved -> {OUT_RISK}")

    # ---------------- scam-type classifier (risky rows only)
    idx = [i for i, lb in enumerate(labels) if lb >= 1]
    Xc = X[idx]
    yc = np.array([cats[i] for i in idx])
    Xc_tr, Xc_te, yc_tr, yc_te = train_test_split(
        Xc, yc, test_size=0.2, stratify=yc, random_state=42)
    stype = LogisticRegression(max_iter=2000, C=4.0, class_weight="balanced")
    stype.fit(Xc_tr, yc_tr)
    print("\n=== Scam-type classifier (held-out) ===")
    print(classification_report(yc_te, stype.predict(Xc_te)))
    joblib.dump(stype, OUT_TYPE)
    print(f"Saved -> {OUT_TYPE}")


if __name__ == "__main__":
    main()
