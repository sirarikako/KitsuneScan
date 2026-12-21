"""Classify KitsuneScan CI change scope and evaluate the unified Required verification gate."""
from __future__ import annotations

import argparse
from pathlib import Path
import subprocess
from typing import Sequence


COMPARISON_SCREENSHOT_PATHS = frozenset(
    {
        "scripts/capture_comparison_screenshots.sh",
        "app/src/androidTest/java/com/kitsunescan/feature/ScreenshotFrames.kt",
        "app/src/main/java/com/kitsunescan/feature/documents/DocumentScreen.kt",
        "app/src/main/java/com/kitsunescan/feature/documents/DocumentPageGrid.kt",
        "app/src/main/java/com/kitsunescan/feature/editor/EditorScreen.kt",
        "app/src/main/java/com/kitsunescan/feature/editor/ComparisonControls.kt",
        "app/src/main/java/com/kitsunescan/feature/editor/BrushEditorScreen.kt",
        "app/src/main/java/com/kitsunescan/feature/editor/BrushPreview.kt",
        "app/src/androidTest/java/com/kitsunescan/feature/EditorLocalAiAndTouchUpTest.kt",
        "app/src/androidTest/java/com/kitsunescan/feature/editor/BrushPreviewSwitchTest.kt",
    }
)


def is_doc_path(path: str) -> bool:
    normalized = path.replace("\\", "/").strip()
    if not normalized or normalized.startswith("/") or ".." in Path(normalized).parts:
        return False
    return normalized.endswith(".md") or normalized.startswith("docs/ui-prototypes/")


def should_capture_screenshots(
    event: str,
    files: Sequence[str] | None,
    *,
    manual_capture: bool = False,
) -> bool:
    if manual_capture:
        return True
    if event != "pull_request" or not files:
        return False
    return any(path.replace("\\", "/").strip() in COMPARISON_SCREENSHOT_PATHS for path in files)


def git_changed_files_for_pr(repo_dir: Path) -> list[str]:
    for rev in ("HEAD^1", "HEAD^2"):
        probe = subprocess.run(
            ["git", "-C", str(repo_dir), "rev-parse", "--verify", rev],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
        if probe.returncode != 0:
            raise RuntimeError(f"Missing PR merge parent {rev}")
    raw = subprocess.check_output(
        ["git", "-C", str(repo_dir), "diff", "--no-renames", "--name-only", "-z", "HEAD^1", "HEAD"]
    )
    return [item.decode("utf-8", errors="surrogateescape") for item in raw.split(b"\x00") if item]


def classify_scope(
    event: str,
    files: Sequence[str] | None,
    *,
    error: str = "",
    manual_capture: bool = False,
) -> dict[str, object]:
    capture = should_capture_screenshots(event, files, manual_capture=manual_capture)
    if event != "pull_request":
        return {
            "docs_only": False,
            "run_android": True,
            "capture_screenshots": capture,
            "reason": f"non_pr_event:{event}",
            "changed_count": len(files) if files else 0,
        }
    if error:
        return {
            "docs_only": False,
            "run_android": True,
            "capture_screenshots": False,
            "reason": f"fail_closed:{error}",
            "changed_count": 0,
        }
    if not files:
        return {
            "docs_only": False,
            "run_android": True,
            "capture_screenshots": False,
            "reason": "fail_closed:empty_pr_diff",
            "changed_count": 0,
        }
    # Keep the existing docs_only gate output for all non-build inputs.
    docs_only = all(is_doc_path(path) for path in files)
    if docs_only or all(is_doc_path(path) or path.startswith("assets/") for path in files):
        return {
            "docs_only": True,
            "run_android": False,
            "capture_screenshots": False,
            "reason": "docs_only_pr" if docs_only else "assets_and_optional_docs_pr",
            "changed_count": len(files),
        }
    return {
        "docs_only": False,
        "run_android": True,
        "capture_screenshots": capture,
        "reason": "non_doc_changes",
        "changed_count": len(files),
    }


def evaluate_gate(
    *,
    event: str,
    detect_result: str,
    docs_only: str,
    run_android: str,
    trusted_signing: str,
    engine_result: str,
    verify_result: str,
    instrument_result: str = "success",
    sign_result: str,
    qnn_result: str,
) -> tuple[bool, str]:
    if detect_result != "success":
        return False, f"Scope detection did not succeed (result={detect_result!r})."

    if event == "pull_request" and docs_only == "true" and run_android == "false":
        for name, result in (
            ("engine-integration", engine_result),
            ("verify", verify_result),
            ("instrument-standard", instrument_result),
            ("sign-and-verify", sign_result),
            ("qnn-verify-and-private-release", qnn_result),
        ):
            if result not in ("skipped", "success"):
                return False, f"Docs/assets PR expected {name} to be skipped or success, got {result!r}."
        return True, "Docs/assets PR verified; Android CI skipped (Formal engine for main runs independently)."

    failures: list[str] = []
    if engine_result != "success":
        failures.append(f"engine-integration={engine_result or 'missing'}")
    if verify_result != "success":
        failures.append(f"verify={verify_result or 'missing'}")
    if instrument_result != "success":
        failures.append(f"instrument-standard={instrument_result or 'missing'}")
    if trusted_signing == "false":
        if sign_result not in ("skipped", "success"):
            failures.append(f"sign-and-verify={sign_result or 'missing'}")
    elif sign_result != "success":
        failures.append(f"sign-and-verify={sign_result or 'missing'}")
    if qnn_result != "success":
        failures.append(f"qnn-verify-and-private-release={qnn_result or 'missing'}")

    if failures:
        return False, f"Required KitsuneScan Android checks did not all succeed: {', '.join(failures)}."
    return True, "All required KitsuneScan Android verification checks succeeded."


def write_github_output(path: Path, values: dict[str, object]) -> None:
    with path.open("a", encoding="utf-8") as handle:
        for key, value in values.items():
            if isinstance(value, bool):
                rendered = "true" if value else "false"
            else:
                rendered = str(value)
            handle.write(f"{key}={rendered}\n")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_detect = sub.add_parser("detect", help="Detect PR change scope (fail-closed to full CI)")
    p_detect.add_argument("--event", required=True)
    p_detect.add_argument("--repo", type=Path, default=Path.cwd())
    p_detect.add_argument("--manual-capture", default="false")
    p_detect.add_argument("--github-output", type=Path, default=None)

    p_gate = sub.add_parser("gate", help="Evaluate unified Required verification gate")
    p_gate.add_argument("--event", required=True)
    p_gate.add_argument("--detect-result", required=True)
    p_gate.add_argument("--docs-only", default="")
    p_gate.add_argument("--run-android", default="")
    p_gate.add_argument("--trusted-signing", required=True)
    p_gate.add_argument("--engine-result", required=True)
    p_gate.add_argument("--verify-result", required=True)
    p_gate.add_argument("--instrument-result", required=True)
    p_gate.add_argument("--sign-result", required=True)
    p_gate.add_argument("--qnn-result", required=True)

    args = parser.parse_args(argv)
    if args.command == "detect":
        files: list[str] | None = None
        err = ""
        if args.event == "pull_request":
            try:
                files = git_changed_files_for_pr(args.repo)
            except (RuntimeError, subprocess.CalledProcessError) as exc:
                err = str(exc)
        manual_capture = str(args.manual_capture).strip().lower() == "true"
        result = classify_scope(args.event, files, error=err, manual_capture=manual_capture)
        if args.github_output:
            write_github_output(
                args.github_output,
                {
                    "docs_only": result["docs_only"],
                    "run_android": result["run_android"],
                    "capture_screenshots": result["capture_screenshots"],
                    "reason": result["reason"],
                },
            )
        print(
            f"KitsuneScan CI scope: docs_only={result['docs_only']} run_android={result['run_android']} "
            f"capture_screenshots={result['capture_screenshots']} reason={result['reason']} "
            f"changed_files={result['changed_count']}"
        )
        return 0

    ok, message = evaluate_gate(
        event=args.event,
        detect_result=args.detect_result,
        docs_only=args.docs_only,
        run_android=args.run_android,
        trusted_signing=args.trusted_signing,
        engine_result=args.engine_result,
        verify_result=args.verify_result,
        instrument_result=args.instrument_result,
        sign_result=args.sign_result,
        qnn_result=args.qnn_result,
    )
    print(message)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
