#!/usr/bin/env bash
set -euo pipefail

destination="$1"
group="${2-all}"
case "$group" in
  all|layouts|light|dark|large-text|motion) ;;
  *) echo "Unknown screenshot group: $group" >&2; exit 2 ;;
esac

app=com.kitsunescan
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
test_suite=com.kitsunescan.feature.EditorLocalAiAndTouchUpTest
dialog_suite=com.kitsunescan.core.designsystem.ScanDialogScreenshotsTest

# CI uses a hardware keyboard. Enable the real IME only for the S38 capture,
# restoring the original emulator preference even on a failed assertion.
card_ime_before=""
restore_card_ime() {
  case "$card_ime_before" in
    "") return ;;
    null) adb shell settings delete secure show_ime_with_hard_keyboard ;;
    *) adb shell settings put secure show_ime_with_hard_keyboard "$card_ime_before" ;;
  esac
  card_ime_before=""
}

restore_display() {
  restore_card_ime || true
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
  adb shell am instrument -w -r -e class "$testcase" -e comparisonScreenshots true "$runner" \
    | tee "$destination/$label/instrumentation.txt"
  grep -F 'OK (1 test)' "$destination/$label/instrumentation.txt"
  for name in "$@"; do
    adb exec-out run-as "$app" cat "cache/comparison-screenshots/$name" > "$destination/$label/$name"
    test -s "$destination/$label/$name"
  done
}

capture_workspace() {
  capture "$1/workspace" 'com.kitsunescan.feature.PhaseOneFlowTest#workspaceControlsAndCanvasRemainReachable' \
    s05-workspace.png s05-restore-original.png s06-workspace.png s07-workspace.png s08-workspace.png s11-workspace.png \
    workspace-baseline.csv workspace-frame-nanos.txt
}

capture_share() {
  capture "$1/share" 'com.kitsunescan.feature.output.ShareOutputTest#shareAndSelectionScreenshots' \
    s01-home.png s01-selection.png s04-document.png s04-selection.png s37-share.png s37-progress.png s37-error.png
}

capture_print() {
  capture "$1/print" 'com.kitsunescan.feature.DocumentHomeDetailTest#compactPrintLayoutAndAdvancedControls' \
    s10-print.png s10-position.png s10-custom.png
  capture "$1/calibration" 'com.kitsunescan.feature.DocumentHomeDetailTest#printAccuracyTestShowsInstructionsAndOutputOnly' \
    s30-calibration.png s30-instructions.png
  capture "$1/calibration-margins" 'com.kitsunescan.feature.DocumentHomeDetailTest#calibrationMarginsAreTemporary' \
    s30-settings-entry.png s30-margins.png s30-recovered.png s30-settings-return.png s30-small-paper.png
}

capture_settings() {
  local suite=com.kitsunescan.feature.SettingsScreenshotsTest
  local method=allSettingsPages
  if [[ "$2" == compact ]]; then method=largeTextAndRotation; fi
  capture "$1/settings" "$suite#$method" \
    home.png scan.png radio-dialog.png list-menu.png long-menu.png radio-page.png handwriting.png \
    radio-page-end.png engine-switch.png cleanup-switch.png \
    groups.png engine.png diagnostics.png appearance.png frost.png dynamic.png custom.png language.png \
    {enhance,gaussian,edges,ink,recognition,cleanup}{,-end}.png cleanup-toggled.png \
    backend.png models.png model-detail.png about.png
}

capture_portrait() {
  local width="$1" height="$2" night="$3" locale="$4" label="$5"
  adb shell wm size "${width}x${height}"
  adb shell cmd uimode night "$night"
  adb shell cmd locale set-app-locales "$app" --user 0 --locales "$locale"
  capture "$label/dialogs" "$dialog_suite#compareFourDialogs" {single,double,delete,triple}-{before,after}.png
  capture "$label" "$test_suite#brushesInheritComparisonAndOnlyConfirmWithNewStrokes" \
    s11-handwriting.png s13-result.png s13-more.png s13-slide.png s13-discard.png s36-result.png s36-erase.png s36-magnifier.png s36-magnifier-bottom.png
  capture_workspace "$label"
  capture "$label/rename" 'com.kitsunescan.feature.DocumentHomeDetailTest#renameSelectsOnceFromHomeAndDetail' \
    s01-rename.png s04-rename.png
  capture "$label/batch" 'com.kitsunescan.feature.BatchProcessingUiTest#documentDetailBatchRunsForegroundServiceAndCommitsAllPages' \
    s11-batch.png
  capture "$label/batch-follow" 'com.kitsunescan.feature.BatchProcessingUiTest#runningSelectionFollowsLastPageAndReopensAtItsActualId' \
    s12-follow.png s01-batch-running.png s01-batch-partial.png
  capture "$label/batch-conflict" 'com.kitsunescan.feature.BatchProcessingUiTest#ownerReopensProgressWhileOtherDocumentExplainsConflictUntilEnd' \
    s04-batch-conflict.png
  capture "$label/scanner" 'com.kitsunescan.feature.MlKitScannerSettingsTest#scannerSettingsKeepModeAndDpiWithoutPageFilterChoices' \
    s17-scanner.png
  capture_settings "$label" all
  for kind in single batch; do
    capture "$label/settings-$kind" "com.kitsunescan.feature.PostScanHandoffTest#${kind}SettingsRoundTripWithInstalledModels" \
      entry.png engine.png returned.png
  done
  capture "$label/reuse" "$test_suite#editorPreviewRoundTrips" editor-reuse.csv editor-reuse-nanos.txt
  card_ime_before=$(adb shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')
  adb shell settings put secure show_ime_with_hard_keyboard 1
  capture "$label/id-card" 'com.kitsunescan.feature.idcard.CardLayoutFlowTest#portraitWatermarkAndSharedFiles' \
    s38-home-selection.png s38-detail-selection.png s38-save-menu.png s38-share-menu.png \
    s38-off.png s38-frame-rotated.png s38-frame-empty.png s38-sources.png s38-off-options.png s38-on.png s38-keyboard.png s38-input.png s38-manual.png s38-closed.png s38-purpose.png s38-marked.png s38-test.png s38-test.pdf
  capture "$label/id-card-l4" 'com.kitsunescan.feature.idcard.CardLayoutFlowTest#neverRestoredPageUsesSavedL4PixelsInCardPreviewPngAndPdf' s38-no-ai-saved-l4.png
  capture "$label/template-extremes" 'com.kitsunescan.feature.idcard.CardLayoutFlowTest#extremeCustomSlotsRemainSelectableWithoutChangingPhysicalOutput' \
    template-subpixel-{portrait,landscape}.png subpixel-readback.csv
  capture "$label/templates" 'com.kitsunescan.feature.idcard.CardLayoutFlowTest#templateScreensAndActualPhysicalExports' \
    template-{ID,BANK,SOCIAL,PASSPORT,DRIVER,VEHICLE,HOUSEHOLD,CUSTOM,keyboard,custom-portrait,no-space}.png \
    sample-{id,passport,driver,household,custom}.{png,pdf} physical-readback.csv
  restore_card_ime
  capture_share "$label"
  capture_print "$label"
}

if [[ "$group" == all || "$group" == layouts || "$group" == light ]]; then
  capture_portrait 720 1560 no en-US light-360dp-en
fi
if [[ "$group" == all || "$group" == layouts || "$group" == dark ]]; then
  capture_portrait 824 1760 yes zh-CN dark-412dp-zh
fi

adb shell wm size 720x1560
adb shell cmd uimode night no
adb shell cmd locale set-app-locales "$app" --user 0 --locales en-US

if [[ "$group" == all || "$group" == motion ]]; then
  capture p1a-entry 'com.kitsunescan.feature.PhaseOneFlowTest#s04DrawnThumbnailSurvivesAllEntryStagesAndIsReplacedInPlace' \
    p1a-s04-before.png p1a-s05-first-image.png p1a-s05-slow.png p1a-s05-ready.png p1a-entry-draws.csv
  capture p1b-page-turn 'com.kitsunescan.feature.PhaseOneFlowTest#s05PageTurnRecordsEveryDrawAcrossCloseOpenAndReady' \
    p1b-before.png p1b-closing.png p1b-slow.png p1b-ready.png p1b-draws.csv
  capture p1c1-loading-back 'com.kitsunescan.feature.PhaseOneFlowTest#loadingBackCancelsSnapshotWithoutReleasingItsGate' \
    p1c1-s05-snapshot.png p1c1-s04-returned.png
  capture editor-thumbnail 'com.kitsunescan.feature.DetailGridReturnTest#imageTracksBothEdgesAndCancellationKeepsDraft' \
    editor-back-20.png editor-back-75.png
  capture p1c2-grid-return 'com.kitsunescan.feature.DetailGridReturnTest#sameAndFarPageReturnFromFirstLayout' \
    p1c2-before.png p1c2-before.txt p1c2-same.png p1c2-same.txt p1c2-far.png p1c2-far.txt \
    p1c2-first-{same,nearby,far}.txt
  capture p1c2-grid-gap 'com.kitsunescan.feature.DetailGridReturnTest#gapBoundaryReturnPreservesExactViewport' \
    p1c2-gap-{0,1,2}-{before,same,nearby}.{png,txt} p1c2-first-gap-{0,1,2}-{same,nearby}.txt
  capture p1c2-grid-room 'com.kitsunescan.feature.DetailGridReturnTest#delayedRoomAndRepeatedPublicationCannotReplayConsumedPosition' \
    p1c2-first-delayed.txt p1c2-active-scroll.txt
  capture p1c2-grid-empty 'com.kitsunescan.feature.DetailGridReturnTest#authoritativeEmptyRoomClearsRestoreBeforeNewPagesArrive' \
    p1c2-empty-room.txt
  capture p1c1-closed 'com.kitsunescan.feature.editor.EditorBottomChromeStabilityTest#snapshotCloseKeepsVerifiedEntryPixelsUntilUnmount' \
    p1c1-s05-closed.png
  capture w7-crop 'com.kitsunescan.feature.editor.EditorWorkspaceVisualTest#realEditorKeepsItsImageAndCoordinatesWhileCropChromeMovesBothWays' \
    w7-crop-editor-start.png w7-crop-waiting-layout.png w7-crop-enter-middle.png w7-crop-enter-end.png \
    w7-crop-return-start.png w7-crop-return-middle.png w7-crop-return-end.png \
    w7-crop-zoom-first-frame.png w7-crop-zoom-cancelled.png w7-crop-pss.csv
  capture w7-brush "$test_suite#bothBrushEntriesHoldTheirVisibleImageThroughLoadFailureRetryAndReturn" \
    w7-brush-waiting-from-editor.png w7-brush-waiting-from-editor-ready.png \
    w7-brush-waiting-from-compare.png w7-brush-waiting-from-compare-ready.png \
    w7-brush-roundtrips.csv w7-brush-frame-nanos.txt
  capture w8-crop-hint 'com.kitsunescan.feature.editor.EditorWorkspaceVisualTest#cropHintAppearsOnlyForSlowPreparationAndStopsOnCancelOrFailure' \
    w8-crop-slow-hint.png
  capture w8-crop-cancel 'com.kitsunescan.feature.editor.EditorWorkspaceVisualTest#cropCancelUsesTheSavedRangeWhileApplyUsesTheNewRange' \
    w8-crop-full-cancel-middle.png w8-crop-saved-cancel-middle.png w8-crop-transform-cancel-middle.png
  capture w8-crop-mask 'com.kitsunescan.feature.editor.EditorWorkspaceVisualTest#cropMaskCoversTheVisibleSourceInRootCoordinates' \
    w8-mask-fit.png w8-mask-zoom-pan.png w8-mask-enter.png w8-mask-exit.png w8-mask-transformed.png
  capture w8-brush-early 'com.kitsunescan.feature.editor.EditorWorkspaceVisualTest#readyBrushRasterKeepsOneImageWhenTheAnimationHasNotStarted' \
    w8-brush-ready-before-motion.png
  capture w8-brush "$test_suite#brushModesDrawOneRegisteredImageAtIntermediateFrames" \
    w8-editor-brush-entry-{0,1,2,3,4}.png w8-editor-brush-ready.png w8-editor-brush-return-{0,1,2,3,4}.png \
    w8-compare-brush-entry-{0,1,2,3,4}.png w8-compare-brush-ready.png \
    w8-compare-brush-return-{0,1,2,3,4}.png
fi

if [[ "$group" == all || "$group" == layouts || "$group" == large-text ]]; then
  adb shell settings put system font_scale 2.0
  capture portrait-font-200 "$test_suite#comparisonActionsAndPanelsRemainReachable" s13-adaptive-layout.png s36-adaptive-layout.png
  capture_settings portrait-font-200 compact
  capture portrait-font-200/dialogs "$dialog_suite#editorActionsRemainReachable" editor-actions.png
  capture_workspace portrait-font-200
  capture_share portrait-font-200
  capture_print portrait-font-200
  adb shell wm size 824x1760
  adb shell wm user-rotation lock 1
  capture landscape-font-200 "$test_suite#comparisonActionsAndPanelsRemainReachable" s13-adaptive-layout.png s36-adaptive-layout.png
  capture_workspace landscape-font-200
  adb shell cmd locale set-app-locales "$app" --user 0 --locales zh-CN
  capture_settings landscape-font-200 compact
  capture landscape-font-200/dialogs "$dialog_suite#editorActionsRemainReachable" editor-actions.png
fi
