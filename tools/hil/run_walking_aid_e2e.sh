#!/usr/bin/env bash
# Walking Aid end-to-end sessions on an emulator (WalkingAidSessionE2eTest): a recorded glasses clip instead of the
# live stream, the real detector (the YOLOX walking detector; WALKING_AID_E2E_DETECTOR=yolo11n for the old one),
# PP-OCR, speech and voice filter, and the production Pro relay (CI Pro account) for mid-session questions.
# Writes per-session event timelines plus a pace report to build/hil/results/walking-aid-e2e/.
#
#   bash tools/hil/run_walking_aid_e2e.sh <emulator-serial> [test-method]
#
# Needs the debug + androidTest APKs installed, the two clips (tools/hil/walking_aid_e2e_clips.tsv) in
# $WALKING_AID_E2E_CLIPS_DIR (default ~/.cache/cyanbridge/walking-aid-e2e; build them with
# tools/hil/make_walking_aid_e2e_clips.py), and a Pro token in CYANBRIDGE_HIL_PRO_API_TOKEN (or the CI account file
# ~/.config/cyanbridge-ci/pro-test-account.env). Without clips or token it exits 0 with a SKIP line, so CI stays green
# on runners that do not have them. Pro calls use real quota: each run asks two questions.
set -euo pipefail
source "$(dirname "$0")/common.sh"

serial="${1:-${CYANBRIDGE_HIL_SERIAL:-}}"
method="${2:-}"
[[ -n "$serial" ]] || serial="$(find_serial emulator || true)"
[[ "$serial" == emulator-* ]] || { echo "Walking Aid e2e requires an emulator serial" >&2; exit 3; }

clips_dir="${WALKING_AID_E2E_CLIPS_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/cyanbridge/walking-aid-e2e}"
model_cache="${WALKING_AID_CI_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/cyanbridge/walking-aid-model-ci}"
result_dir="$HIL_BUILD_DIR/results/walking-aid-e2e"
device_dir="files/walking_aid_e2e"
app_files="/data/user/0/$CYANBRIDGE_PACKAGE"
mkdir -p "$result_dir"

# --- Clips: pinned by size + SHA-256 ------------------------------------------------------------------------------
while IFS=$'\t' read -r name size sha; do
  [[ -z "$name" || "$name" == \#* ]] && continue
  file="$clips_dir/$name"
  if [[ ! -f "$file" ]]; then
    echo "SKIP Walking Aid e2e: $file missing (build with tools/hil/make_walking_aid_e2e_clips.py)"
    exit 0
  fi
  [[ "$(stat -c %s "$file")" == "$size" && "$(sha256sum "$file" | awk '{print $1}')" == "$sha" ]] || {
    echo "Walking Aid e2e clip $name does not match tools/hil/walking_aid_e2e_clips.tsv" >&2
    exit 4
  }
done < "$HIL_REPO_ROOT/tools/hil/walking_aid_e2e_clips.tsv"

# --- Pro account (secret: never printed, passed by run_instrumentation.sh through a mode-600 file) ------------------
if [[ -z "${CYANBRIDGE_HIL_PRO_API_TOKEN:-}" && -f "$HOME/.config/cyanbridge-ci/pro-test-account.env" ]]; then
  set -a; source "$HOME/.config/cyanbridge-ci/pro-test-account.env"; set +a
fi
if [[ -z "${CYANBRIDGE_HIL_PRO_API_TOKEN:-}" ]]; then
  echo "SKIP Walking Aid e2e: no CYANBRIDGE_HIL_PRO_API_TOKEN"
  exit 0
fi

adb_retry() {
  local attempt
  for attempt in 1 2 3 4 5; do
    if timeout 120s "$ADB_BIN" -s "$serial" wait-for-device >/dev/null 2>&1 && adb_for "$serial" "$@"; then
      return 0
    fi
    sleep 2
  done
  return 1
}

[[ "$(adb_retry shell pm path "$CYANBRIDGE_TEST_PACKAGE" | tr -d '\r')" == package:* ]] || {
  echo "Install the debug and androidTest APKs first (tools/hil/install.sh)" >&2
  exit 5
}

# Detector: the YOLOX walking detector (the default), or YOLO11n for a comparison run. The app runs YOLOX whenever its
# file is present, so a YOLO11n run removes it (read-only instances only: their changes are discarded on exit).
case "${WALKING_AID_E2E_DETECTOR:-yolox}" in
  yolox) detector_file=yolox_s_walking_416_fp16w.tflite ;;
  yolo11n) detector_file=yolo11n_float16.tflite ;;
  *) echo "WALKING_AID_E2E_DETECTOR must be yolox or yolo11n" >&2; exit 3 ;;
esac
yolox_file=yolox_s_walking_416_fp16w.tflite

staged_detector=false
cleanup() {
  set +e
  adb_retry shell run-as "$CYANBRIDGE_PACKAGE" rm -rf "$device_dir" >/dev/null 2>&1
  if [[ "$staged_detector" == true ]]; then
    adb_retry shell run-as "$CYANBRIDGE_PACKAGE" rm -f "files/$detector_file" >/dev/null 2>&1
    adb_retry shell run-as "$CYANBRIDGE_PACKAGE" rm -f "files/walking-aid-installs/yolox-s-walking-416.json" >/dev/null 2>&1
  fi
  adb_retry shell rm -rf /data/local/tmp/cyanbridge-walking-aid-e2e >/dev/null 2>&1
}
trap cleanup EXIT

stage() { # host file -> app files/<target>
  local host="$1" target="$2" remote="/data/local/tmp/cyanbridge-walking-aid-e2e/$(basename "$2")"
  adb_retry shell mkdir -p /data/local/tmp/cyanbridge-walking-aid-e2e
  adb_retry push "$host" "$remote" >/dev/null
  adb_retry shell chmod 0644 "$remote"
  adb_retry shell run-as "$CYANBRIDGE_PACKAGE" cp "$remote" "$target"
  adb_retry shell rm -f "$remote"
}

# --- Detector -----------------------------------------------------------------------------------------------------
# YOLOX comes through the app's own download path (HF manifest on main, files pinned to the commit it resolved to;
# WalkingAidModelDownloadHilTest checks the install record). WALKING_AID_E2E_STAGE=pinned stages the pinned file from
# tools/hil/walking_aid_assets.tsv instead (offline runs). YOLO11n is always staged from the pinned list.
if [[ "$detector_file" != "$yolox_file" ]] && adb_retry shell run-as "$CYANBRIDGE_PACKAGE" ls "files/$yolox_file" >/dev/null 2>&1; then
  is_read_only_emulator "$serial" || { echo "A YOLO11n run needs a read-only emulator ($yolox_file is installed)" >&2; exit 3; }
  adb_retry shell run-as "$CYANBRIDGE_PACKAGE" rm -f "files/$yolox_file"
fi
det_row="$(grep -P "^model\t${detector_file//./\\.}\t" "$HIL_REPO_ROOT/tools/hil/walking_aid_assets.tsv")"
IFS=$'\t' read -r _ det_name det_size det_sha det_url <<< "$det_row"
installed_sha="$(adb_retry shell run-as "$CYANBRIDGE_PACKAGE" sha256sum "files/$det_name" 2>/dev/null | awk '{print $1}' || true)"
if [[ "$detector_file" == "$yolox_file" && -z "$installed_sha" && "${WALKING_AID_E2E_STAGE:-app}" == app ]]; then
  echo "Installing YOLOX through the app's download path (HF manifest)"
  staged_detector=true
  mkdir -p "$result_dir"
  bash "$HIL_REPO_ROOT/tools/hil/run_instrumentation.sh" "$serial" emulator \
    com.fersaiyan.cyanbridge.hil.WalkingAidModelDownloadHilTest#yoloxDownloadFollowsTheHfManifest
  adb_retry shell run-as "$CYANBRIDGE_PACKAGE" cat files/walking-aid-installs/yolox-s-walking-416.json \
    >"$result_dir/yolox_install_record.json" 2>/dev/null || true
  grep -q '"source": "manifest"' "$result_dir/yolox_install_record.json" || {
    echo "YOLOX was not installed through the HF manifest; see $result_dir/yolox_install_record.json" >&2
    exit 1
  }
  installed_sha="$det_sha"   # checked by the test against the manifest's sha256 and size
fi
if [[ "$installed_sha" != "$det_sha" ]]; then
  mkdir -p "$model_cache"
  if [[ ! -f "$model_cache/$det_name" || "$(sha256sum "$model_cache/$det_name" | awk '{print $1}')" != "$det_sha" ]]; then
    curl --fail --location --retry 3 --output "$model_cache/$det_name.part" "$det_url"
    [[ "$(sha256sum "$model_cache/$det_name.part" | awk '{print $1}')" == "$det_sha" ]] || { echo "$det_name checksum mismatch" >&2; exit 4; }
    mv "$model_cache/$det_name.part" "$model_cache/$det_name"
  fi
  stage "$model_cache/$det_name" "files/$det_name"
  staged_detector=true
fi

# --- Clips into the app sandbox (LibVLC reads them like a stream) ---------------------------------------------------
adb_retry shell run-as "$CYANBRIDGE_PACKAGE" mkdir -p "$device_dir"
for name in session_bus.mp4 session_bus.json session_ride.mp4 session_ride.json; do
  stage "$clips_dir/$name" "$device_dir/$name"
done
# Extra street clips for the Walking session (space-separated .mp4 paths, each with a .json holding "duration_s"; not
# pinned, not in git): WALKING_AID_E2E_WALKING_CLIPS. Each runs busWalking_describeNarratesBesideWarnings after the
# main run, as session walking_<clip name>.
walking_clips=(${WALKING_AID_E2E_WALKING_CLIPS:-})
for clip in "${walking_clips[@]}"; do
  stage "$clip" "$device_dir/$(basename "$clip")"
  stage "${clip%.mp4}.json" "$device_dir/$(basename "${clip%.mp4}").json"
done

# --- Room on /data: the persistent Pixel_9a image carries ~2.5 GB of another lane's LiteRT eval files, which fill the
# disk of a fresh instance. Read-only instances discard every change on exit, so they are removed there only.
if is_read_only_emulator "$serial"; then
  adb_retry shell rm -rf "/sdcard/Android/data/$CYANBRIDGE_PACKAGE/files/litert-eval" >/dev/null 2>&1 || true
fi

# --- Point the relay at the CI account's server ----------------------------------------------------------------------
# The persistent Pixel_9a's app talks to the local E2E website (http://10.0.2.2:3100). A read-only instance discards
# every change on exit, so it may be pointed at the CI Pro account's (production) relay for this run.
relay="${CYANBRIDGE_CI_PRO_RELAY_BASE_URL:-https://cyanbridgelabs.com}"
if is_read_only_emulator "$serial"; then
  adb_retry shell am force-stop "$CYANBRIDGE_PACKAGE"
  for pref in relay_server:base_url ai_provider_prefs:relay_base_url; do
    file="shared_prefs/${pref%%:*}.xml" key="${pref##*:}" tmp_xml="$(mktemp)"
    adb_retry shell run-as "$CYANBRIDGE_PACKAGE" cat "$file" >"$tmp_xml" 2>/dev/null || true
    if grep -q "name=\"$key\"" "$tmp_xml"; then
      python3 -I -c 'import re,sys; p,k,v=sys.argv[1:]; s=open(p).read(); open(p,"w").write(re.sub(r"(<string name=\""+k+r"\">)[^<]*(</string>)", lambda m: m.group(1)+v+m.group(2), s))' \
        "$tmp_xml" "$key" "$relay"
      stage "$tmp_xml" "$file"
    fi
    rm -f "$tmp_xml"
  done
else
  echo "Note: $serial is not a read-only instance; its relay setting is left as it is" >&2
fi

# --- Link the CI Pro account, then run the sessions -----------------------------------------------------------------
bash "$HIL_REPO_ROOT/tools/hil/run_instrumentation.sh" "$serial" emulator \
  com.fersaiyan.cyanbridge.hil.audio.ProAccountSetupHilTest#linkApiToken

settle_emulator "$serial"
adb_retry shell rm -rf "/sdcard/Android/data/$CYANBRIDGE_PACKAGE/files/walking-aid-e2e" >/dev/null 2>&1 || true
class="com.fersaiyan.cyanbridge.hil.WalkingAidSessionE2eTest${method:+#$method}"
out="$result_dir/instrumentation.txt"
set +e
adb_retry shell am instrument -w -r -e class "$class" -e wa_e2e_dir "$app_files/$device_dir" \
  "$CYANBRIDGE_TEST_PACKAGE/$CYANBRIDGE_TEST_RUNNER" | tee "$out"
for clip in "${walking_clips[@]}"; do
  settle_emulator "$serial"
  adb_retry shell am instrument -w -r -e class "com.fersaiyan.cyanbridge.hil.WalkingAidSessionE2eTest#busWalking_describeNarratesBesideWarnings" \
    -e wa_e2e_dir "$app_files/$device_dir" -e wa_walking_clip "$(basename "$clip")" \
    "$CYANBRIDGE_TEST_PACKAGE/$CYANBRIDGE_TEST_RUNNER" | tee -a "$out"
done
set -e
adb_retry logcat -d -v time -s WalkingAidService WalkingAidReader OcrModelStore ImageQuestionAudio ImageQuestionTransfer \
  AIHijack TestRunner >"$result_dir/logcat.txt" 2>/dev/null || true
adb_retry pull "/sdcard/Android/data/$CYANBRIDGE_PACKAGE/files/walking-aid-e2e/." "$result_dir/" >/dev/null 2>&1 || true
python3 -I "$HIL_REPO_ROOT/tools/hil/walking_aid_e2e_report.py" "$result_dir" "$clips_dir" || true

if grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$out" || ! grep -q '^OK (' "$out"; then
  echo "Walking Aid e2e failed; see $result_dir" >&2
  exit 1
fi
echo "Walking Aid e2e passed; report: $result_dir/report.md"
