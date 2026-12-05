#!/usr/bin/env bash
# Paid latency probe of production Gemini Live (LiveLatencyHilTest) on an emulator or phone whose
# CyanBridge already holds a linked paid account (ProAccountSetupHilTest#linkApiToken).
# Opens two new Live sessions (the relay allows six per ten minutes per account); takes ~8 min.
# Usage: bash tools/hil/run_pro_live_latency.sh <adb-serial> [economy|private] [test-method]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SERIAL="${1:?Usage: bash tools/hil/run_pro_live_latency.sh <adb-serial> [economy|private] [test-method]}"
MODE="${2:-economy}"
METHOD="${3:-}"
case "$MODE" in private|economy) ;; *) echo "Mode must be private or economy" >&2; exit 2 ;; esac
CLASS=com.fersaiyan.cyanbridge.hil.audio.LiveLatencyHilTest
[ -n "$METHOD" ] && CLASS="$CLASS#$METHOD"
OUT="$ROOT/build/hil/pro-live-latency/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"
adb -s "$SERIAL" get-state >/dev/null
adb -s "$SERIAL" shell pm grant com.fersaiyan.cyanbridge android.permission.RECORD_AUDIO
adb -s "$SERIAL" logcat -c || true
adb -s "$SERIAL" shell am instrument -w -r \
  -e proLiveMode "$MODE" \
  -e class "$CLASS" \
  com.fersaiyan.cyanbridge.test/androidx.test.runner.AndroidJUnitRunner | tee "$OUT/result.txt"
adb -s "$SERIAL" logcat -d -v time -s LiveLatencyHil:I GeminiLiveClient:I > "$OUT/logcat.txt" || true
grep -o 'LiveLatencyHil=.*' "$OUT/result.txt" | sed 's/^LiveLatencyHil=//' | tr -d '\r' > "$OUT/metrics.txt" || true
echo "Metrics: $OUT/metrics.txt"
cat "$OUT/metrics.txt"
# am instrument can exit zero even when JUnit fails or skips a test.
if grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|INSTRUMENTATION_STATUS_CODE: -[234]|AssumptionViolated' "$OUT/result.txt" ||
   ! grep -Eq '^OK \([0-9]+ tests?\)' "$OUT/result.txt"; then
  echo "Live latency test failed or skipped; see $OUT/result.txt" >&2
  exit 1
fi
