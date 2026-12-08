"""Auto-detect Room schema changes, resolve an eligible main baseline run, and verify baseline artifacts."""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import Any, Callable
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

DEFAULT_REPO = "sirarikako/KitsuneScan"
WORKFLOW = "android.yml"
WORKFLOW_PATH = f".github/workflows/{WORKFLOW}"
SCHEMA_ROOT = "app/schemas"
SCHEMA_DB_DIR = "com.kitsunescan.core.data.ScanDatabase"
REQUIRED_JOBS = ("verify", "sign-and-verify")
SHARDED_INSTRUMENT_PREFIX = "instrument-standard"
SHARDED_INSTRUMENT_JOBS = ("instrument-standard (0)", "instrument-standard (1)")
REQUIRED_ARTIFACTS = (
    "kitsunescan-debug-fixed-signature",
    "kitsunescan-signing-inputs-ci",
    "room-schema",
)
SHA_RE = re.compile(r"^[0-9a-f]{40}$")
ZERO_SHA = "0" * 40
PACKAGE_LINE_RE = re.compile(r"^package: name='([^']+)'(.*)$", re.MULTILINE)
VERSION_CODE_RE = re.compile(r"\bversionCode='([0-9]+)'")
VERSION_NAME_RE = re.compile(r"\bversionName='([^']*)'")
BUILD_META_RE = re.compile(r"\+b([0-9]+)(?:\.([0-9]+))?(?:\.([0-9a-f]{7}))?$")
SCHEMA_FILE_RE = re.compile(r"^([0-9]+)\.json$")


class BaselineError(Exception):
    pass


def git(repo_dir: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", str(repo_dir), *args], text=True).strip()


def git_bytes(repo_dir: Path, *args: str) -> bytes:
    return subprocess.check_output(["git", "-C", str(repo_dir), *args])


def git_ok(repo_dir: Path, *args: str) -> bool:
    return (
        subprocess.run(
            ["git", "-C", str(repo_dir), *args],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        ).returncode
        == 0
    )


def make_github_api(repo: str) -> Callable[[str], Any]:
    headers = {
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")

    def call(path: str) -> Any:
        url = f"https://api.github.com/repos/{repo}/{path}"

        def request(current_headers: dict[str, str]) -> Any:
            req = Request(url, headers=current_headers)
            with urlopen(req, timeout=20) as response:
                return json.load(response)

        if token:
            try:
                return request({**headers, "Authorization": f"Bearer {token}"})
            except HTTPError as error:
                if error.code not in (401, 403):
                    raise
        return request(headers)

    return call


def resolve_base_ref(repo_dir: Path, repo: str, event: str, ref: str, before: str = "") -> str:
    if event == "pull_request":
        if not git_ok(repo_dir, "rev-parse", "--verify", "HEAD^1"):
            raise BaselineError("Pull request checkout is missing base parent HEAD^1")
        return git(repo_dir, "rev-parse", "HEAD^1")
    if event == "push" and ref == "refs/heads/main":
        if before and SHA_RE.fullmatch(before) and before != ZERO_SHA and git_ok(repo_dir, "cat-file", "-e", f"{before}^{{commit}}"):
            return before
        if git_ok(repo_dir, "rev-parse", "--verify", "HEAD^1"):
            return git(repo_dir, "rev-parse", "HEAD^1")
        raise BaselineError("Cannot determine previous main commit for push event")
    if event == "workflow_dispatch":
        if ref == "refs/heads/main":
            if not git_ok(repo_dir, "rev-parse", "--verify", "HEAD^1"):
                raise BaselineError("Cannot determine previous main commit for workflow_dispatch on main")
            return git(repo_dir, "rev-parse", "HEAD^1")
        if not git_ok(repo_dir, "rev-parse", "--verify", "refs/remotes/origin/main"):
            remote = f"https://github.com/{repo}.git"
            if not git_ok(repo_dir, "fetch", "--no-tags", "origin", "main:refs/remotes/origin/main"):
                git(repo_dir, "fetch", "--no-tags", remote, "main:refs/remotes/origin/main")
        return git(repo_dir, "rev-parse", "refs/remotes/origin/main")
    raise BaselineError(f"Unsupported event/ref combination for baseline resolution: event={event!r}, ref={ref!r}")


def schema_diff_files(repo_dir: Path, base_rev: str, head_rev: str = "HEAD") -> list[str]:
    out = git(repo_dir, "diff", "--name-only", base_rev, head_rev, "--", SCHEMA_ROOT)
    return [line for line in out.splitlines() if line.strip()]


def schema_version_at(repo_dir: Path, rev: str) -> int:
    target = f"{SCHEMA_ROOT}/{SCHEMA_DB_DIR}"
    out = git(repo_dir, "ls-tree", "-r", "--name-only", rev, "--", target)
    versions = []
    for path in out.splitlines():
        match = SCHEMA_FILE_RE.fullmatch(Path(path).name)
        if match:
            versions.append(int(match.group(1)))
    if not versions:
        raise BaselineError(f"No Room schema files found at {rev}:{target}")
    return max(versions)


def schema_version_in_dir(directory: Path) -> int:
    versions = []
    for file in directory.rglob("*.json"):
        if file.parent.name != SCHEMA_DB_DIR:
            continue
        match = SCHEMA_FILE_RE.fullmatch(file.name)
        if match:
            versions.append(int(match.group(1)))
    if not versions:
        raise BaselineError(f"No Room schema files found under {directory}")
    return max(versions)


def validate_candidate_run(
    repo_dir: Path,
    repo: str,
    run: dict[str, Any],
    *,
    current_run_id: int,
    ancestor_target: str,
    schema_match_ref: str | None,
    api: Callable[[str], Any],
) -> tuple[bool, str]:
    run_id = int(run.get("id") or 0)
    if run_id <= 0 or run_id == current_run_id:
        return False, "run matches current workflow run"
    repository = run.get("repository") or {}
    head_repository = run.get("head_repository") or {}
    repo_id = repository.get("id")
    if (
        not repo_id
        or repository.get("full_name") != repo
        or head_repository.get("full_name") != repo
        or head_repository.get("id") != repo_id
    ):
        return False, "run does not belong to the canonical repository"
    if (
        run.get("head_branch") != "main"
        or run.get("event") != "push"
        or run.get("path") != WORKFLOW_PATH
        or run.get("status") != "completed"
        or run.get("conclusion") != "success"
    ):
        return False, "run is not a successful main push of android.yml"
    head_sha = str(run.get("head_sha") or "")
    if not SHA_RE.fullmatch(head_sha):
        return False, "run has invalid head_sha"
    if not git_ok(repo_dir, "cat-file", "-e", f"{head_sha}^{{commit}}"):
        return False, f"commit {head_sha} is not present in local history"
    if not git_ok(repo_dir, "merge-base", "--is-ancestor", head_sha, ancestor_target):
        return False, f"commit {head_sha} is not an ancestor of {ancestor_target}"
    if schema_match_ref is not None and schema_diff_files(repo_dir, head_sha, schema_match_ref):
        return False, f"commit {head_sha} Room schema differs from base {schema_match_ref}"

    attempt = int(run.get("run_attempt") or 1)
    jobs = api(f"actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100").get("jobs") or []
    jobs_by_name = {job.get("name"): job for job in jobs}
    required_names = list(REQUIRED_JOBS)
    sharded_names = [
        str(job.get("name"))
        for job in jobs
        if isinstance(job.get("name"), str) and job.get("name").startswith(SHARDED_INSTRUMENT_PREFIX)
    ]
    if sharded_names:
        for name in SHARDED_INSTRUMENT_JOBS:
            if name not in required_names:
                required_names.append(name)
        for name in sharded_names:
            if name not in required_names:
                required_names.append(name)
    for job_name in required_names:
        job = jobs_by_name.get(job_name)
        if not job:
            return False, f"missing required job {job_name}"
        if not (
            job.get("status") == "completed"
            and job.get("conclusion") == "success"
            and int(job.get("run_id") or 0) == run_id
            and int(job.get("run_attempt") or 0) == attempt
            and job.get("head_sha") == head_sha
            and job.get("head_branch") == "main"
        ):
            return False, f"job {job_name} did not succeed for this run attempt"

    artifacts = api(f"actions/runs/{run_id}/artifacts?per_page=100").get("artifacts") or []
    valid_artifacts = {
        str(item.get("name"))
        for item in artifacts
        if item.get("expired") is False
    }
    missing = [name for name in REQUIRED_ARTIFACTS if name not in valid_artifacts]
    if missing:
        return False, f"missing or expired baseline artifacts: {', '.join(missing)}"
    return True, "ok"


def resolve_baseline(
    repo_dir: Path,
    *,
    repo: str,
    event: str,
    ref: str,
    current_run_id: int,
    before: str = "",
    manual_run_id: str = "",
    api: Callable[[str], Any] | None = None,
    max_pages: int = 3,
) -> dict[str, Any]:
    api_fn = api or make_github_api(repo)
    base_rev = resolve_base_ref(repo_dir, repo, event, ref, before=before)
    changed = schema_diff_files(repo_dir, base_rev, "HEAD")
    base_schema = schema_version_at(repo_dir, base_rev)
    current_schema = schema_version_at(repo_dir, "HEAD")
    manual = manual_run_id.strip()

    if not manual and not changed:
        return {
            "required": False,
            "reason": "no_schema_change",
            "base_schema": base_schema,
            "current_schema": current_schema,
            "changed_files": [],
        }

    if manual:
        if not manual.isdigit():
            raise BaselineError(f"Invalid upgrade_baseline_run ID: {manual!r}")
        run = api_fn(f"actions/runs/{manual}")
        ancestor_target = base_rev if (changed or ref != "refs/heads/main") else git(repo_dir, "rev-parse", "HEAD")
        ok, reason = validate_candidate_run(
            repo_dir,
            repo,
            run,
            current_run_id=current_run_id,
            ancestor_target=ancestor_target,
            schema_match_ref=None,
            api=api_fn,
        )
        if not ok:
            raise BaselineError(f"Manual upgrade_baseline_run {manual} is ineligible: {reason}")
        baseline_sha = str(run["head_sha"])
        baseline_schema = schema_version_at(repo_dir, baseline_sha)
        if baseline_schema > current_schema:
            raise BaselineError(
                f"Manual baseline run {manual} schema v{baseline_schema} is newer than candidate schema v{current_schema}"
            )
        return {
            "required": True,
            "reason": "manual_override",
            "baseline_run_id": int(run["id"]),
            "baseline_sha": baseline_sha,
            "baseline_run_number": int(run["run_number"]),
            "baseline_run_attempt": int(run.get("run_attempt") or 1),
            "base_schema": baseline_schema,
            "current_schema": current_schema,
            "changed_files": changed,
        }

    if base_schema > current_schema:
        raise BaselineError(
            f"Candidate Room schema v{current_schema} regressed below base main schema v{base_schema}"
        )

    inspected = 0
    rejection_notes: list[str] = []
    for page in range(1, max_pages + 1):
        query = urlencode(
            {
                "branch": "main",
                "event": "push",
                "status": "success",
                "per_page": 100,
                "page": page,
            }
        )
        payload = api_fn(f"actions/workflows/{WORKFLOW}/runs?{query}")
        runs = payload.get("workflow_runs") or []
        if not runs:
            break
        for run in runs:
            inspected += 1
            ok, reason = validate_candidate_run(
                repo_dir,
                repo,
                run,
                current_run_id=current_run_id,
                ancestor_target=base_rev,
                schema_match_ref=base_rev,
                api=api_fn,
            )
            if ok:
                return {
                    "required": True,
                    "reason": "auto_room_schema_change",
                    "baseline_run_id": int(run["id"]),
                    "baseline_sha": str(run["head_sha"]),
                    "baseline_run_number": int(run["run_number"]),
                    "baseline_run_attempt": int(run.get("run_attempt") or 1),
                    "base_schema": base_schema,
                    "current_schema": current_schema,
                    "changed_files": changed,
                }
            if len(rejection_notes) < 5:
                rejection_notes.append(f"run {run.get('id')}: {reason}")
        if len(runs) < 100:
            break

    detail = "; ".join(rejection_notes) if rejection_notes else "no successful main android.yml push runs returned"
    raise BaselineError(
        f"Room schema changed ({', '.join(changed)}; v{base_schema} -> v{current_schema}), "
        f"but no eligible successful main fixed-signature baseline run was found after inspecting {inspected} runs ({detail})."
    )


def _normalize_schema_root(directory: Path) -> Path:
    nested = directory / SCHEMA_ROOT
    return nested if nested.is_dir() else directory


def verify_schema_matches_commit(repo_dir: Path, baseline_sha: str, old_schema_dir: Path) -> int:
    root = _normalize_schema_root(old_schema_dir)
    expected_paths = [
        line for line in git(repo_dir, "ls-tree", "-r", "--name-only", baseline_sha, "--", SCHEMA_ROOT).splitlines()
        if line.strip()
    ]
    if not expected_paths:
        raise BaselineError(f"Baseline commit {baseline_sha} contains no files under {SCHEMA_ROOT}")
    prefix = f"{SCHEMA_ROOT}/"
    expected_rel = {path[len(prefix):]: path for path in expected_paths if path.startswith(prefix)}
    actual_rel = {
        file.relative_to(root).as_posix(): file
        for file in root.rglob("*")
        if file.is_file()
    }
    if set(actual_rel.keys()) != set(expected_rel.keys()):
        raise BaselineError(
            f"Downloaded baseline room-schema files do not match commit {baseline_sha}: "
            f"expected {sorted(expected_rel)}, got {sorted(actual_rel)}"
        )
    for rel, git_path in sorted(expected_rel.items()):
        expected_bytes = git_bytes(repo_dir, "show", f"{baseline_sha}:{git_path}")
        actual_bytes = actual_rel[rel].read_bytes()
        if actual_bytes != expected_bytes:
            raise BaselineError(f"Downloaded baseline schema {rel} differs from {baseline_sha}:{git_path}")
    return schema_version_in_dir(root)


def parse_package_badging(badging: str, expected_package: str) -> tuple[int, str, str]:
    match = PACKAGE_LINE_RE.search(badging)
    if not match:
        raise BaselineError(f"Failed to parse package metadata from badging output for {expected_package}")
    pkg = match.group(1)
    if pkg != expected_package:
        raise BaselineError(f"Unexpected package name {pkg!r}, expected {expected_package!r}")
    line = re.sub(r" platformBuildVersion.*$", "", match.group(0))
    vc_match = VERSION_CODE_RE.search(line)
    vn_match = VERSION_NAME_RE.search(line)
    if expected_package == "com.kitsunescan":
        if not vc_match or not vn_match:
            raise BaselineError(f"Missing versionCode or versionName for {expected_package}: {line}")
        return int(vc_match.group(1)), vn_match.group(1), line
    vc = int(vc_match.group(1)) if vc_match else 0
    vn = vn_match.group(1) if vn_match else ""
    return vc, vn, line


def verify_downloaded_artifacts(
    repo_dir: Path,
    *,
    baseline_run_id: int,
    baseline_sha: str,
    baseline_run_number: int,
    old_schema_dir: Path,
    current_schema_dir: Path,
    old_apk_badging: str,
    new_apk_badging: str,
    old_test_apk_badging: str,
) -> str:
    old_schema = verify_schema_matches_commit(repo_dir, baseline_sha, old_schema_dir)
    new_schema = schema_version_in_dir(_normalize_schema_root(current_schema_dir))
    if old_schema > new_schema:
        raise BaselineError(f"Baseline Room schema v{old_schema} is newer than candidate schema v{new_schema}")

    old_vc, old_vn, old_pkg_line = parse_package_badging(old_apk_badging, "com.kitsunescan")
    new_vc, new_vn, new_pkg_line = parse_package_badging(new_apk_badging, "com.kitsunescan")
    if old_vc >= new_vc:
        raise BaselineError(
            f"Candidate versionCode {new_vc} must be strictly greater than baseline versionCode {old_vc}"
        )

    meta = BUILD_META_RE.search(old_vn)
    if meta:
        apk_run_num = int(meta.group(1))
        apk_sha7 = meta.group(3)
        if apk_run_num != baseline_run_number:
            raise BaselineError(
                f"Baseline APK versionName {old_vn!r} run number {apk_run_num} does not match baseline run number {baseline_run_number}"
            )
        if apk_sha7 and apk_sha7.lower() != baseline_sha[:7].lower():
            raise BaselineError(
                f"Baseline APK versionName {old_vn!r} commit {apk_sha7} does not match baseline commit {baseline_sha[:7]}"
            )

    parse_package_badging(old_test_apk_badging, "com.kitsunescan.test")

    return "\n".join(
        [
            f"Baseline Actions run: {baseline_run_id} (run #{baseline_run_number})",
            f"Baseline commit: {baseline_sha}",
            f"Baseline APK: {old_pkg_line}",
            f"Candidate APK: {new_pkg_line}",
            f"Room schema: {old_schema} -> {new_schema}",
            "Baseline room-schema artifact: verified byte-for-byte against baseline commit",
        ]
    )


def write_github_output(path: Path, values: dict[str, Any]) -> None:
    with path.open("a", encoding="utf-8") as handle:
        for key, value in values.items():
            if isinstance(value, bool):
                rendered = "true" if value else "false"
            else:
                rendered = str(value)
            handle.write(f"{key}={rendered}\n")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_resolve = sub.add_parser("resolve", help="Detect Room schema changes and resolve baseline main run")
    p_resolve.add_argument("--repo", default=DEFAULT_REPO)
    p_resolve.add_argument("--event", required=True)
    p_resolve.add_argument("--ref", required=True)
    p_resolve.add_argument("--before", default="")
    p_resolve.add_argument("--current-run-id", type=int, required=True)
    p_resolve.add_argument("--manual-run-id", default="")
    p_resolve.add_argument("--github-output", type=Path, default=None)

    p_verify = sub.add_parser("verify-artifacts", help="Verify downloaded baseline artifacts against baseline commit")
    p_verify.add_argument("--baseline-run-id", type=int, required=True)
    p_verify.add_argument("--baseline-sha", required=True)
    p_verify.add_argument("--baseline-run-number", type=int, required=True)
    p_verify.add_argument("--old-schema-dir", type=Path, required=True)
    p_verify.add_argument("--current-schema-dir", type=Path, required=True)
    p_verify.add_argument("--old-apk-badging-file", type=Path, required=True)
    p_verify.add_argument("--new-apk-badging-file", type=Path, required=True)
    p_verify.add_argument("--old-test-apk-badging-file", type=Path, required=True)

    args = parser.parse_args(argv)
    try:
        repo_dir = Path.cwd()
        if args.command == "resolve":
            result = resolve_baseline(
                repo_dir,
                repo=args.repo,
                event=args.event,
                ref=args.ref,
                current_run_id=args.current_run_id,
                before=args.before,
                manual_run_id=args.manual_run_id,
            )
            outputs = {
                "required": result["required"],
                "reason": result["reason"],
                "baseline_run_id": result.get("baseline_run_id", ""),
                "baseline_sha": result.get("baseline_sha", ""),
                "baseline_run_number": result.get("baseline_run_number", ""),
                "baseline_run_attempt": result.get("baseline_run_attempt", ""),
                "base_schema": result["base_schema"],
                "current_schema": result["current_schema"],
            }
            if args.github_output:
                write_github_output(args.github_output, outputs)
            if result["required"]:
                print(
                    f"Cross-version upgrade required ({result['reason']}): "
                    f"Room schema v{result['base_schema']} -> v{result['current_schema']}, "
                    f"baseline run {result['baseline_run_id']} (commit {result['baseline_sha']})"
                )
            else:
                print(
                    f"No Room schema change detected (v{result['current_schema']}); "
                    "skipping cross-version upgrade baseline."
                )
            return 0

        report = verify_downloaded_artifacts(
            repo_dir,
            baseline_run_id=args.baseline_run_id,
            baseline_sha=args.baseline_sha,
            baseline_run_number=args.baseline_run_number,
            old_schema_dir=args.old_schema_dir,
            current_schema_dir=args.current_schema_dir,
            old_apk_badging=args.old_apk_badging_file.read_text(encoding="utf-8"),
            new_apk_badging=args.new_apk_badging_file.read_text(encoding="utf-8"),
            old_test_apk_badging=args.old_test_apk_badging_file.read_text(encoding="utf-8"),
        )
        print(report)
        return 0
    except (BaselineError, subprocess.CalledProcessError, URLError, ValueError, KeyError, OSError) as exc:
        print(f"::error::Upgrade baseline gate: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
