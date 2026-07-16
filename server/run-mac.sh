#!/bin/bash
# AlertSphere server launcher for macOS.
# One command to set up (if needed) and start the AI brain:
#   ./run-mac.sh
set -e

cd "$(dirname "$0")"

BOLD='\033[1m'; GREEN='\033[0;32m'; YELLOW='\033[0;33m'; RESET='\033[0m'
step() { printf "${BOLD}==> %s${RESET}\n" "$1"; }

# ---------------------------------------------------------------- venv
if [ ! -d ".venv" ]; then
    step "First run — creating virtual environment"
    python3 -m venv .venv
    step "Installing dependencies (this can take a few minutes)"
    .venv/bin/pip install --upgrade pip -q
    .venv/bin/pip install -r requirements.txt -q
fi

# ---------------------------------------------------------------- dataset
if [ ! -f "data/datasets/conversations.csv" ]; then
    step "Generating synthetic training dataset"
    .venv/bin/python data/generate_synthetic.py
fi

# ---------------------------------------------------------------- models
if [ ! -f "models/fraud_clf.joblib" ] || [ ! -f "models/scamtype_clf.joblib" ]; then
    step "Training fraud + scam-type classifiers (about a minute)"
    .venv/bin/python training/train_fraud.py
fi

# ------------------------------------------------- offline mode if cached
# Skips a slow "check for model updates" network call on flaky/restricted
# Wi-Fi — safe once the models are already cached locally.
if [ -d "$HOME/.cache/huggingface/hub/models--Systran--faster-whisper-small" ] && \
   [ -d "$HOME/.cache/huggingface/hub/models--sentence-transformers--all-MiniLM-L6-v2" ]; then
    export HF_HUB_OFFLINE=1
    export TRANSFORMERS_OFFLINE=1
fi

# ---------------------------------------------------------------- launch
LAN_IP=$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || echo "unknown")

echo ""
printf "${GREEN}${BOLD}AlertSphere brain starting${RESET}\n"
echo "  Web console (this Mac) : http://localhost:8000"
echo "  Web console (phone)    : http://${LAN_IP}:8000"
echo "  WebSocket for the app  : ws://${LAN_IP}:8000/ws/analyze"
printf "  ${YELLOW}Phone: use the app's \"Find server on this network\" button instead of typing this.${RESET}\n"
echo ""

exec .venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8000
