#!/usr/bin/env bash
# Relaunches Brave with a CDP debugging port, reusing the real profile so the
# existing douyin login carries over.
#
# Why the explicit --user-data-dir: since Chromium 136 the remote debugging
# port is ignored for the *default* profile location unless --user-data-dir is
# also passed. Pointing it at the same directory Brave would have used anyway
# satisfies that check without changing which profile is loaded.
#
# Brave must not already be running - Chromium only reads --remote-debugging-port
# at startup, and a second launch into a live profile just opens a tab in the
# existing process.

set -euo pipefail

PORT="${1:-9222}"
BRAVE="/c/Program Files/BraveSoftware/Brave-Browser/Application/brave.exe"
PROFILE="$LOCALAPPDATA/BraveSoftware/Brave-Browser/User Data"

if [ ! -f "$BRAVE" ]; then
  echo "brave.exe not found at $BRAVE" >&2
  exit 1
fi

# Counted in PowerShell, compared here: `exit $true` from PowerShell surfaces
# as exit code 1, so a boolean cannot be used directly as the bash condition.
brave_count=$(powershell -NoProfile -Command \
  "(Get-Process brave -ErrorAction SilentlyContinue | Measure-Object).Count" 2>/dev/null | tr -d '\r')
if [ "${brave_count:-0}" != "0" ]; then
  echo "Brave is still running ($brave_count processes). Quit it completely first (including tray/background), then re-run." >&2
  exit 1
fi

echo "launching Brave with CDP on port $PORT"
echo "  profile: $PROFILE"
"$BRAVE" \
  --remote-debugging-port="$PORT" \
  --user-data-dir="$PROFILE" \
  --no-first-run \
  --no-default-browser-check \
  "https://www.douyin.com/" >/dev/null 2>&1 &

for _ in $(seq 1 40); do
  if curl -s --max-time 2 "http://127.0.0.1:$PORT/json/version" >/dev/null 2>&1; then
    echo "CDP is up on $PORT:"
    curl -s "http://127.0.0.1:$PORT/json/version" | head -3
    exit 0
  fi
  sleep 1
done

echo "CDP never came up on port $PORT" >&2
exit 1
