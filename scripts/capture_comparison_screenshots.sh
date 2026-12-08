#!/usr/bin/env bash
set -euo pipefail

destination="$1"
app=com.kitsunescan
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
test_suite=com.kitsunescan.feature.EditorLocalAiAndRegionRestoreTest

restore_display() {
  adb shell wm size reset || true
  adb shell wm density reset || true
  adb shell cmd uimode night auto || true
  adb shell cmd locale set-app-locales "$app" --user 0 || true
  adb shell settings delete system font_scale || true
  adb shell wm user-rotation free || true
}
trap restore_display EXIT

adb install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/standard/debug/app-standard-debug-androidTest.apk
adb shell wm density 320

capture() {
  local label="$1" testcase="$2"
  shift 2
  mkdir -p "$destination/$label"
  adb shell am instrument -w -r -e class "$test_suite#$testcase" -e comparisonScreenshots true "$runner" \
    | tee "$destination/$label/instrumentation.txt"
  grep -F 'OK (1 test)' "$destination/$label/instrumentation.txt"
  for name in "$@"; do
    adb exec-out run-as "$app" cat "cache/comparison-screenshots/$name.png" > "$destination/$label/$name.png"
    test -s "$destination/$label/$name.png"
  done
}

capture_portrait() {
  local width="$1" height="$2" night="$3" locale="$4" label="$5"
  adb shell wm size "${width}x${height}"
  adb shell cmd uimode night "$night"
  adb shell cmd locale set-app-locales "$app" --user 0 --locales "$locale"
  capture "$label" brushesInheritComparisonAndOnlyConfirmWithNewStrokes \
    s13-slide s13-discard s36-result s36-erase s36-magnifier
}

capture_portrait 720 1560 no en-US light-360dp-en
capture_portrait 824 1760 yes zh-CN dark-412dp-zh

adb shell wm size 720x1560
adb shell cmd uimode night no
adb shell cmd locale set-app-locales "$app" --user 0 --locales en-US
adb shell settings put system font_scale 2.0
capture portrait-font-200 comparisonActionsAndPanelsRemainReachable s13-adaptive-layout s36-adaptive-layout
adb shell wm size 824x1760
adb shell wm user-rotation lock 1
capture landscape-font-200 comparisonActionsAndPanelsRemainReachable s13-adaptive-layout s36-adaptive-layout
