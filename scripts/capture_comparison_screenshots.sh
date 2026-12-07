#!/usr/bin/env bash
set -euo pipefail

destination="$1"
app=com.kitsunescan
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
test_case=com.kitsunescan.feature.EditorLocalAiAndRegionRestoreTest#brushesInheritComparisonAndOnlyConfirmWithNewStrokes

restore_display() {
  adb shell wm size reset
  adb shell wm density reset
  adb shell cmd uimode night auto
}
trap restore_display EXIT

adb install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/standard/debug/app-standard-debug-androidTest.apk
adb shell wm density 320

capture() {
  local width="$1" height="$2" night="$3" label="$4"
  adb shell wm size "${width}x${height}"
  adb shell cmd uimode night "$night"
  mkdir -p "$destination/$label"
  adb shell am instrument -w -r -e class "$test_case" -e comparisonScreenshots true "$runner" \
    | tee "$destination/$label/instrumentation.txt"
  grep -F 'OK (1 test)' "$destination/$label/instrumentation.txt"
  for name in s13-slide s13-discard s36-result s36-erase s36-magnifier; do
    adb exec-out run-as "$app" cat "cache/comparison-screenshots/$name.png" > "$destination/$label/$name.png"
    test -s "$destination/$label/$name.png"
  done
}

capture 720 1560 no light-360dp
capture 824 1760 yes dark-412dp
