#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

MODE="single"
SERIAL="${ANDROID_SERIAL:-}"
PKG="${PKG:-org.mobileagent.v2.app}"
APK_PATH=""
ALLOW_DISPLAY_OVERRIDE=0
DO_SCREENCAP=1
IDLE_WAIT_SEC=22
SAMPLE_WINDOW_SEC=5

usage() {
  cat <<'EOF'
Usage: android_verify_matrix.sh [options]

Options:
  --serial <id>                Target adb serial (or set ANDROID_SERIAL)
  --mode <single|matrix>       Verification mode (default: single)
  --apk <path>                 Optional APK to install with adb install -r
  --pkg <package>              Application package (default: org.mobileagent.v2.app)
  --allow-display-override     Allow matrix wm size/density changes on non-emulator devices
  --no-screencap               Skip screencap collection
  -h, --help                   Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --serial)
      [[ $# -ge 2 ]] || { echo "Missing value for --serial" >&2; exit 2; }
      SERIAL="$2"
      shift 2
      ;;
    --mode)
      [[ $# -ge 2 ]] || { echo "Missing value for --mode" >&2; exit 2; }
      MODE="$2"
      shift 2
      ;;
    --apk)
      [[ $# -ge 2 ]] || { echo "Missing value for --apk" >&2; exit 2; }
      APK_PATH="$2"
      shift 2
      ;;
    --pkg)
      [[ $# -ge 2 ]] || { echo "Missing value for --pkg" >&2; exit 2; }
      PKG="$2"
      shift 2
      ;;
    --allow-display-override)
      ALLOW_DISPLAY_OVERRIDE=1
      shift
      ;;
    --no-screencap)
      DO_SCREENCAP=0
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown arg: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

case "$MODE" in
  single|matrix) ;;
  *)
    echo "Unsupported --mode: $MODE (expected single or matrix)" >&2
    exit 2
    ;;
esac

if [[ -n "$APK_PATH" && ! -f "$APK_PATH" ]]; then
  echo "APK not found: $APK_PATH" >&2
  exit 2
fi

if [[ -n "${ADB_BIN:-}" ]]; then
  ADB="$ADB_BIN"
elif [[ -x "/home/user/Android/Sdk/platform-tools/adb" ]]; then
  ADB="/home/user/Android/Sdk/platform-tools/adb"
elif command -v adb >/dev/null 2>&1; then
  ADB="$(command -v adb)"
else
  echo "adb not found; set ADB_BIN or install Android platform-tools" >&2
  exit 127
fi

if [[ ! -x "$ADB" ]] && ! command -v "$ADB" >/dev/null 2>&1; then
  echo "adb is not executable: $ADB" >&2
  exit 127
fi

if [[ -z "$SERIAL" ]]; then
  mapfile -t ONLINE_DEVICES < <("$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }')
  if [[ "${#ONLINE_DEVICES[@]}" -eq 0 ]]; then
    echo "No online adb devices; attach a device or pass --serial" >&2
    exit 1
  fi
  if [[ "${#ONLINE_DEVICES[@]}" -gt 1 ]]; then
    echo "Multiple online adb devices found; pass --serial <id> or set ANDROID_SERIAL" >&2
    printf '  %s\n' "${ONLINE_DEVICES[@]}" >&2
    exit 2
  fi
  SERIAL="${ONLINE_DEVICES[0]}"
fi

if [[ "$MODE" == "matrix" && "$SERIAL" != emulator-* && "$ALLOW_DISPLAY_OVERRIDE" -ne 1 ]]; then
  echo "matrix mode changes wm size/density; refusing non-emulator serial '$SERIAL' without --allow-display-override" >&2
  exit 2
fi

ADB_CMD=("$ADB" -s "$SERIAL")
if ! "${ADB_CMD[@]}" get-state >/dev/null 2>&1; then
  echo "Device '$SERIAL' is not available" >&2
  exit 1
fi

TS="$(date +%Y%m%d_%H%M%S)"
SAFE_SERIAL="$(printf '%s' "$SERIAL" | tr -c 'A-Za-z0-9._-' '_')"
OUT_DIR="$PROJECT_ROOT/app/build/outputs/verification/android_verify_${SAFE_SERIAL}_${TS}"
mkdir -p "$OUT_DIR"

ORIG_ANIMATOR_SCALE="$("${ADB_CMD[@]}" shell settings get global animator_duration_scale 2>/dev/null | tr -d '\r' || true)"
if [[ -z "$ORIG_ANIMATOR_SCALE" || "$ORIG_ANIMATOR_SCALE" == "null" ]]; then
  ORIG_ANIMATOR_SCALE="1.0"
fi

cleanup() {
  set +e
  "${ADB_CMD[@]}" shell settings put global animator_duration_scale "$ORIG_ANIMATOR_SCALE" >/dev/null 2>&1
  "${ADB_CMD[@]}" shell wm size reset >/dev/null 2>&1
  "${ADB_CMD[@]}" shell wm density reset >/dev/null 2>&1
  "${ADB_CMD[@]}" shell settings put system font_scale 1.0 >/dev/null 2>&1
  "${ADB_CMD[@]}" shell am force-stop "$PKG" >/dev/null 2>&1
  return 0
}
trap cleanup EXIT

metadata_value() {
  local value
  value="$("${ADB_CMD[@]}" shell "$@" 2>/dev/null | tr '\r\n' '  ' | sed 's/[[:space:]][[:space:]]*/ /g; s/^ //; s/ $//' || true)"
  echo "$value"
}

capture_metadata() {
  local file="$1"
  {
    echo "serial=$SERIAL"
    echo "manufacturer=$(metadata_value getprop ro.product.manufacturer)"
    echo "model=$(metadata_value getprop ro.product.model)"
    echo "sdk=$(metadata_value getprop ro.build.version.sdk)"
    echo "wm_size=$(metadata_value wm size)"
    echo "wm_density=$(metadata_value wm density)"
    echo "font_scale=$(metadata_value settings get system font_scale)"
  } > "$file"
}

install_apk_if_requested() {
  if [[ -z "$APK_PATH" ]]; then
    return 0
  fi
  echo "Installing APK: $APK_PATH"
  local install_output
  install_output="$("${ADB_CMD[@]}" install -r "$APK_PATH" 2>&1 || true)"
  printf '%s\n' "$install_output" > "$OUT_DIR/install.txt"
  if [[ "$install_output" != *"Success"* ]]; then
    echo "APK install failed; see $OUT_DIR/install.txt" >&2
    exit 1
  fi
}

parse_gfx() {
  local file="$1"
  grep -iE "Total frames rendered|Janky frames|percentile|Number Missed|Number High|Number Slow|GPU" "$file" || true
}

extract_activities_line() {
  local file="$1"
  grep -m1 -E 'Activities:' "$file" 2>/dev/null | tr -d '\r' || true
}

extract_activities_count() {
  local file="$1"
  local raw count
  raw="$(extract_activities_line "$file")"
  count="${raw##*:}"
  count="${count//[[:space:]]/}"
  if [[ -z "$count" || ! "$count" =~ ^[0-9]+$ ]]; then
    count="0"
  fi
  echo "$count"
}

png_dimensions() {
  local file="$1"
  local -a bytes=()
  mapfile -t bytes < <(od -An -v -tu1 -j16 -N8 "$file" 2>/dev/null | tr -s ' ' '\n' | awk 'NF { print $1 }' | head -n 8)
  if [[ "${#bytes[@]}" -ge 8 ]]; then
    local width=$((bytes[0] * 16777216 + bytes[1] * 65536 + bytes[2] * 256 + bytes[3]))
    local height=$((bytes[4] * 16777216 + bytes[5] * 65536 + bytes[6] * 256 + bytes[7]))
    echo "${width}x${height}"
  else
    echo "unknown"
  fi
}

capture_screenshot() {
  local target="$1"
  if [[ "$DO_SCREENCAP" -eq 0 ]]; then
    return 0
  fi
  "${ADB_CMD[@]}" exec-out screencap -p > "$target" 2>/dev/null || rm -f "$target"
}

launch_app() {
  "${ADB_CMD[@]}" shell am force-stop "$PKG" >/dev/null 2>&1 || true
  "${ADB_CMD[@]}" shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
}

run_single() {
  capture_metadata "$OUT_DIR/metadata_single.txt"
  install_apk_if_requested

  "${ADB_CMD[@]}" shell settings put global animator_duration_scale 1.0 >/dev/null
  "${ADB_CMD[@]}" shell am force-stop "$PKG" >/dev/null 2>&1 || true
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
  launch_app
  sleep "$SAMPLE_WINDOW_SEC"
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" > "$OUT_DIR/gfx_cold_start_5s.txt" 2>/dev/null || true
  "${ADB_CMD[@]}" shell dumpsys meminfo "$PKG" > "$OUT_DIR/meminfo.txt" 2>/dev/null || true
  capture_screenshot "$OUT_DIR/01_home_after_cold_start.png"
  grep -iE "TOTAL PSS|TOTAL SWAP PSS|Java Heap|Native Heap|Graphics|GL mtrack|Code" \
    "$OUT_DIR/meminfo.txt" > "$OUT_DIR/meminfo_summary.txt" 2>/dev/null || true
  local activities_line activities_count activities_leak_count
  activities_line="$(extract_activities_line "$OUT_DIR/meminfo.txt")"
  activities_count="$(extract_activities_count "$OUT_DIR/meminfo.txt")"
  if [[ "$activities_count" -gt 1 ]]; then
    activities_leak_count=$((activities_count - 1))
  else
    activities_leak_count=0
  fi

  echo "Idle settle ${IDLE_WAIT_SEC}s then ${SAMPLE_WINDOW_SEC}s still-frame check..."
  sleep "$IDLE_WAIT_SEC"
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
  sleep "$SAMPLE_WINDOW_SEC"
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" > "$OUT_DIR/gfx_home_still_5s.txt" 2>/dev/null || true
  capture_screenshot "$OUT_DIR/02_home_still.png"

  echo "Reduced motion (animator_duration_scale=0) ${SAMPLE_WINDOW_SEC}s still-frame check..."
  "${ADB_CMD[@]}" shell settings put global animator_duration_scale 0 >/dev/null
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
  sleep "$SAMPLE_WINDOW_SEC"
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" > "$OUT_DIR/gfx_reduced_motion_5s.txt" 2>/dev/null || true
  capture_screenshot "$OUT_DIR/03_reduced_motion.png"
  "${ADB_CMD[@]}" shell settings put global animator_duration_scale 1.0 >/dev/null

  echo "Background (HOME) ${SAMPLE_WINDOW_SEC}s still-frame check..."
  "${ADB_CMD[@]}" shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
  sleep 1
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
  sleep "$SAMPLE_WINDOW_SEC"
  "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" > "$OUT_DIR/gfx_background_5s.txt" 2>/dev/null || true

  {
    echo "=== Android Verify Summary ==="
    echo "mode=single"
    echo "serial=$SERIAL"
    echo "out_dir=$OUT_DIR"
    echo "--- Device Metadata ---"
    cat "$OUT_DIR/metadata_single.txt"
    echo "--- Cold Start ${SAMPLE_WINDOW_SEC}s ---"
    parse_gfx "$OUT_DIR/gfx_cold_start_5s.txt"
    echo "--- Memory (cold start) ---"
    cat "$OUT_DIR/meminfo_summary.txt"
    echo "meminfo_activities_line=$activities_line"
    echo "activities_count=$activities_count"
    echo "activities_leak_count=$activities_leak_count"
    echo "--- Home Still ${SAMPLE_WINDOW_SEC}s (after ${IDLE_WAIT_SEC}s idle) ---"
    parse_gfx "$OUT_DIR/gfx_home_still_5s.txt"
    echo "--- Reduced Motion ${SAMPLE_WINDOW_SEC}s ---"
    parse_gfx "$OUT_DIR/gfx_reduced_motion_5s.txt"
    echo "--- Background (HOME) ${SAMPLE_WINDOW_SEC}s ---"
    parse_gfx "$OUT_DIR/gfx_background_5s.txt"
    echo "--- Artifacts ---"
    for png in "$OUT_DIR"/*.png; do
      [[ -f "$png" ]] || continue
      echo "screenshot=$png dimensions=$(png_dimensions "$png")"
    done
  } > "$OUT_DIR/summary.txt"
  cat "$OUT_DIR/summary.txt"
}

run_matrix() {
  local summary_file="$OUT_DIR/summary.txt"
  capture_metadata "$OUT_DIR/metadata_initial.txt"
  install_apk_if_requested

  {
    echo "=== Android Verify Summary ==="
    echo "mode=matrix"
    echo "serial=$SERIAL"
    echo "out_dir=$OUT_DIR"
    echo "--- Initial Device Metadata ---"
    cat "$OUT_DIR/metadata_initial.txt"
    echo "--- Profiles ---"
  } > "$summary_file"

  local overall_fail=0
  local profile name size dpi font_scale
  local actual_size actual_density actual_font fatal_count leaked_count status
  local screenshot dimensions
  local profiles=(
    "phone_1080p_default|1080x2400|420|1.0"
    "phone_720p_1.3x|720x1280|320|1.3"
    "foldable_wide_840dp|1812x2176|340|1.0"
  )

  for profile in "${profiles[@]}"; do
    IFS='|' read -r name size dpi font_scale <<< "$profile"
    echo "=== Matrix profile $name: size=$size dpi=$dpi font_scale=$font_scale ==="
    "${ADB_CMD[@]}" shell wm size "$size" >/dev/null
    "${ADB_CMD[@]}" shell wm density "$dpi" >/dev/null
    "${ADB_CMD[@]}" shell settings put system font_scale "$font_scale" >/dev/null
    sleep 1

    "${ADB_CMD[@]}" shell am force-stop "$PKG" >/dev/null 2>&1 || true
    "${ADB_CMD[@]}" logcat -c >/dev/null 2>&1 || true
    launch_app
    sleep "$SAMPLE_WINDOW_SEC"

    screenshot="$OUT_DIR/matrix_${name}.png"
    capture_screenshot "$screenshot"
    "${ADB_CMD[@]}" shell dumpsys gfxinfo "$PKG" > "$OUT_DIR/gfx_${name}.txt" 2>/dev/null || true
    "${ADB_CMD[@]}" shell dumpsys window displays > "$OUT_DIR/window_displays_${name}.txt" 2>/dev/null || true
    "${ADB_CMD[@]}" logcat -d -v threadtime > "$OUT_DIR/logcat_${name}.txt" 2>/dev/null || true

    actual_size="$(metadata_value wm size)"
    actual_density="$(metadata_value wm density)"
    actual_font="$(metadata_value settings get system font_scale)"
    fatal_count="$(grep -cE 'FATAL EXCEPTION' "$OUT_DIR/logcat_${name}.txt" 2>/dev/null || true)"
    fatal_count="${fatal_count:-0}"
    leaked_count="$(grep -cE 'WindowLeaked' "$OUT_DIR/logcat_${name}.txt" 2>/dev/null || true)"
    leaked_count="${leaked_count:-0}"
    status="PASS"
    if [[ "$fatal_count" -gt 0 || "$leaked_count" -gt 0 ]]; then
      status="FAIL"
      overall_fail=1
    fi
    if [[ -f "$screenshot" ]]; then
      dimensions="$(png_dimensions "$screenshot")"
    else
      dimensions="no-screenshot"
    fi

    {
      echo "profile=$name"
      echo "status=$status"
      echo "requested_size=$size"
      echo "requested_dpi=$dpi"
      echo "requested_font_scale=$font_scale"
      echo "actual_wm_size=$actual_size"
      echo "actual_wm_density=$actual_density"
      echo "actual_font_scale=$actual_font"
      echo "logcat_fatal_count=$fatal_count"
      echo "logcat_window_leaked_count=$leaked_count"
      echo "screenshot=$screenshot"
      echo "screenshot_dimensions=$dimensions"
      echo "logcat=$OUT_DIR/logcat_${name}.txt"
      echo "gfxinfo=$OUT_DIR/gfx_${name}.txt"
      echo "---"
    } >> "$summary_file"
  done

  cat "$summary_file"
  if [[ "$overall_fail" -ne 0 ]]; then
    echo "Matrix verification detected crashes or WindowLeaked; see $summary_file" >&2
    return 1
  fi
  return 0
}

OVERALL_STATUS=0
if [[ "$MODE" == "single" ]]; then
  run_single
else
  run_matrix || OVERALL_STATUS=$?
fi
echo "Saved results to $OUT_DIR"
exit "$OVERALL_STATUS"