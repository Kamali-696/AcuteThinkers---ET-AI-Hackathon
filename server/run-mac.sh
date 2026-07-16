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

# ------------------------------------------------- macOS firewall allow-list
# The #1 cause of "phone finds the server but Connect times out on the same
# Wi-Fi" is the macOS Application Firewall silently DROPPING incoming TCP to
# the Python process (UDP discovery still works, so it looks connected but
# isn't). If the firewall is on, make sure our interpreter is explicitly
# allowed so the phone's connection is never dropped.
FW=/usr/libexec/ApplicationFirewall/socketfilterfw
if [ -x "$FW" ] && "$FW" --getglobalstate 2>/dev/null | grep -q "enabled"; then
    PYBIN="$(cd "$(dirname "$(readlink "$PWD/.venv/bin/python" || echo "$PWD/.venv/bin/python")")" && pwd)/$(basename "$(readlink "$PWD/.venv/bin/python" || echo python)")"
    REALPY="$(.venv/bin/python -c 'import sys,os;print(os.path.realpath(sys.executable))' 2>/dev/null)"
    NEEDS_FIX=0
    for P in "$PWD/.venv/bin/python" "$REALPY"; do
        [ -e "$P" ] || continue
        if ! "$FW" --getappblocked "$P" 2>/dev/null | grep -q "permitted"; then NEEDS_FIX=1; fi
    done
    if [ "$NEEDS_FIX" = "1" ]; then
        step "macOS firewall is on — allowing Python to accept the phone's connection"
        # Best-effort without prompting; if it needs a password, tell the user.
        if ! sudo -n "$FW" --add "$REALPY" >/dev/null 2>&1 || \
           ! sudo -n "$FW" --unblockapp "$REALPY" >/dev/null 2>&1; then
            printf "${YELLOW}  Could not auto-allow. If the phone can't connect, run this once:${RESET}\n"
            printf "    sudo %s --add \"%s\"\n" "$FW" "$REALPY"
            printf "    sudo %s --unblockapp \"%s\"\n" "$FW" "$REALPY"
            printf "${YELLOW}  ...or simply turn the Firewall off for the demo (System Settings > Network > Firewall).${RESET}\n"
        fi
    fi
fi

# ---------------------------------------------------------------- launch
LAN_IP=$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || echo "unknown")

echo ""
printf "${GREEN}${BOLD}AlertSphere brain starting${RESET}\n"
echo "  Web console (this Mac) : http://localhost:8000"
echo "  Web console (phone)    : http://${LAN_IP}:8000"
echo "  WebSocket for the app  : ws://${LAN_IP}:8000/ws/phone"
printf "  ${YELLOW}Phone: the app connects AUTOMATICALLY — just open it on the same Wi-Fi.${RESET}\n"
printf "  ${YELLOW}This computer LISTENS to the call: put the phone on SPEAKER nearby.${RESET}\n"
printf "  ${YELLOW}If macOS asks for microphone access, allow it (needed to hear the call).${RESET}\n"
echo ""

exec .venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8000
