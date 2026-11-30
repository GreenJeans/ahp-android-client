#!/usr/bin/env bash
# Measurement only (spec Step 1.10, record D1): background notification-post latency on a real phone.
# Runs on the Mac with the phone on adb. Changes nothing on the phone and nothing in the app: it reads Android's own
# event log (notification_enqueue) and runs the existing read-only probe with --capture as the host-side clock.
#
#   tools/measure-notification-latency.sh --serial <adb-serial> --seconds <watch-seconds> [--package <id>] -- <probe args>
#
# Probe args choose the host, as for `:core-ahp:probe` (README "Live probe"), for example:
#   -- --direct ws://127.0.0.1:9187        (ahpd on this Mac; AHPD_TOKEN set; host and reference clock on one machine)
#   -- --tunnel <name>                     (VS Code Remote Tunnel Access; the reference is when the Mac saw the frame)
#
# Before running: the app is installed and connected to the same host, background monitoring is on, the app is in the
# background, and notifications are allowed. During the watch, raise ~20 questions in sessions on that host and leave each
# one waiting at least ~8 s (the app waits 3 s, then up to 4 s for the question text) before answering it.
#
# Output stays local in captures/ (gitignored): host-frames.jsonl (holds session titles), device-events.log (this app's
# notification_enqueue lines only), offsets, and report.md.
set -euo pipefail

serial="" seconds="" pkg="com.greenjeans.ahpclient"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --serial) serial="$2"; shift 2 ;;
    --seconds) seconds="$2"; shift 2 ;;
    --package) pkg="$2"; shift 2 ;;
    --) shift; break ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done
[[ -n "$serial" && -n "$seconds" && $# -gt 0 ]] || { sed -n '6,10p' "$0" >&2; exit 2; }

repo="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo"
out="captures/notification-latency-$(date +%Y%m%dT%H%M%S)"
mkdir -p "$out"
analyzer="tools/notification-latency.mjs"

adb -s "$serial" get-state >/dev/null
adb -s "$serial" shell pm path "$pkg" >/dev/null || { echo "$pkg is not installed on $serial" >&2; exit 2; }
{
  echo "device: $(adb -s "$serial" shell getprop ro.product.model | tr -d '\r'), Android $(adb -s "$serial" shell getprop ro.build.version.release | tr -d '\r')"
  echo "app: $pkg $(adb -s "$serial" shell dumpsys package "$pkg" | grep -m1 versionName | tr -d ' \r')"
  echo "probe args: $*"
} > "$out/run.txt"
cat "$out/run.txt"

node "$analyzer" offset --serial "$serial" > "$out/offset-before.json"
echo "clock offset before: $(cat "$out/offset-before.json")"

# Only this app's notification_enqueue lines are kept; other apps' notifications never reach the file.
adb -s "$serial" logcat -b events -v epoch -T 1 \
  | grep --line-buffered "notification_enqueue: \[[0-9]*,[0-9]*,${pkg}," > "$out/device-events.log" &
logcat_pid=$!
trap 'kill $logcat_pid 2>/dev/null || true' EXIT

probe_args="--watch $seconds --capture $out/host-frames.jsonl $*"
./gradlew -q --console=plain :core-ahp:probe --args="$probe_args"

kill $logcat_pid 2>/dev/null || true
node "$analyzer" offset --serial "$serial" > "$out/offset-after.json"
echo "clock offset after: $(cat "$out/offset-after.json")"

# The offset applied is the mean of before and after (drift over the run is reported so a large one is visible).
read -r offset uncertainty < <(node -e '
  const fs = require("fs");
  const [a, b] = process.argv.slice(1).map((f) => JSON.parse(fs.readFileSync(f, "utf8")));
  const drift = Math.abs(b.offsetMs - a.offsetMs);
  console.log(Math.round((a.offsetMs + b.offsetMs) / 2), Math.max(a.uncertaintyMs, b.uncertaintyMs) + Math.ceil(drift / 2));
' "$out/offset-before.json" "$out/offset-after.json")

node "$analyzer" analyze --host "$out/host-frames.jsonl" --device "$out/device-events.log" \
  --offset-ms "$offset" --uncertainty-ms "$uncertainty" --package "$pkg" > "$out/report.md"
{ echo; cat "$out/run.txt"; } >> "$out/report.md"
cat "$out/report.md"
echo "saved in $out"
