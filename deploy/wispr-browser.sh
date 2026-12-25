#!/usr/bin/env bash
# Launch the frontend/live wispr Chromium lane. This is lane 0: CDP 9223, mic virtmic_in,
# first tile on DISPLAY :95.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
# shellcheck disable=SC1091
source "$HERE/chrome-paths.sh"
configure_wispr_chrome_env

export DISPLAY="${DISPLAY:-:95}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
export PULSE_SOURCE="${PULSE_SOURCE:-virtmic_in}"
WISPR_STATE_DIR="${WISPR_STATE_DIR:-$HOME/.wispr}"
WISPR_PROFILE_ROOT="${WISPR_PROFILE_ROOT:-$WISPR_STATE_DIR/profiles}"
WISPR_SERVICE_PROFILE="${WISPR_SERVICE_PROFILE:-$WISPR_PROFILE_ROOT/service}"
mkdir -p "$WISPR_SERVICE_PROFILE"
sanitize_wispr_profile_clean_exit "$WISPR_SERVICE_PROFILE"

service_url="${DICTATION_SERVICE_URL:-https://chatgpt.com/}"
startup_args=("$service_url")
# Chromium appends a command-line URL to restored tabs. Check the actual pages
# after restoration instead of interpreting Chromium's saved navigation history.
if python3 - "$WISPR_SERVICE_PROFILE" <<'PY'
import json
import sys
from pathlib import Path

profile = Path(sys.argv[1]) / "Default"
try:
    prefs = json.loads((profile / "Preferences").read_bytes())
    local = prefs.get("session", {}).get("restore_on_startup")
    synced = prefs.get("account_values", {}).get("session", {}).get("restore_on_startup")
    if (synced if synced is not None else local) == 1 and any((profile / "Sessions").glob("Session_*")):
        sys.exit(0)
except (OSError, ValueError, TypeError, AttributeError):
    pass
sys.exit(1)
PY
then
  startup_args=()
  node "$HERE/../server/restore-service-page.js" "$service_url" &
fi

exec "$CHROME" \
  --user-data-dir="$WISPR_SERVICE_PROFILE" \
  --remote-debugging-address=127.0.0.1 --remote-debugging-port=9223 \
  --no-first-run --no-default-browser-check --disable-dev-shm-usage \
  --disable-session-crashed-bubble --hide-crash-restore-bubble --disable-infobars \
  --no-restore-session-state \
  --use-fake-ui-for-media-stream \
  --window-position=0,0 --window-size=470,530 \
  "${startup_args[@]}"
