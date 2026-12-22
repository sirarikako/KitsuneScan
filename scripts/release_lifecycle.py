"""Resolve and clean private APK channels; only trusted source repos can deliver."""
from __future__ import annotations

import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from urllib.parse import urlencode

PR_REF = re.compile(r"refs/pull/([1-9][0-9]*)/merge")


class LifecycleError(RuntimeError):
    """An explicitly constructed diagnostic safe for CI logs."""


def api(path, token, *, method="GET", paginate=False, missing_ok=False, runner=None, extra=()):
    if not token:
        raise LifecycleError("Required GitHub API token is absent")
    env = dict(os.environ, GH_TOKEN=token)
    env.pop("GITHUB_TOKEN", None)
    cmd = ["gh", "api", "-X", method, path]
    if method in ("GET", "DELETE") and not paginate:
        cmd.append("--include")
    if paginate:
        cmd += ["--paginate", "--slurp"]
    cmd += list(extra)
    for attempt in range(4):
        result = (runner(cmd, env) if runner else
                  subprocess.run(cmd, env=env, capture_output=True, text=True))
        if not result.returncode or method not in ("GET", "DELETE"):
            break
        detail = result.stderr.lower()
        retryable = re.search(r"http (429|500|502|503|504)\b", detail)
        limited = "rate limit" in detail and "http 403" in detail
        if attempt == 3 or not (retryable or limited):
            break
        headers = result.stdout.split("\n\n", 1)[0] if result.stdout.startswith("HTTP/") else ""
        retry_after = re.search(r"^retry-after:\s*(\d+)\s*$", headers, re.I | re.M)
        reset = re.search(r"^x-ratelimit-reset:\s*(\d+)\s*$", headers, re.I | re.M)
        delay = (60 if limited or "http 429" in detail else 2) * 2**attempt
        if retry_after:
            delay = max(delay if not limited else 0, int(retry_after[1]))
        elif limited and reset:
            delay = max(1, int(reset[1]) - int(time.time()))
        if delay > 240:
            break  # Leave the resource for the next inspection after the limit resets.
        time.sleep(delay)
    if result.returncode:
        if missing_ok and re.search(r"\bHTTP 404\b", result.stderr):
            return None
        status = re.search(r"\bHTTP ([1-5][0-9]{2})\b", result.stderr)
        detail = f"HTTP {status.group(1)}" if status else f"exit {result.returncode}"
        raise LifecycleError(f"GitHub API {method} failed ({detail}); repository details redacted")
    body = result.stdout
    if body.startswith("HTTP/"):
        _, _, body = body.partition("\n\n")
    return json.loads(body) if body.strip() else None


def channel_for_ref(ref):
    if ref == "refs/heads/main":
        return "main"
    match = PR_REF.fullmatch(ref)
    if match:
        return "pr-" + match.group(1)
    raise LifecycleError("Delivery requires main or a canonical PR ref")


def same_repo(pr, repo):
    return bool(pr["head"]["repo"] and pr["head"]["repo"]["full_name"] == repo)


def resolve(event, event_name, repo, ref, lookup):
    if event_name == "pull_request":
        pr = event["pull_request"]
        return f"refs/pull/{int(pr['number'])}/merge" if same_repo(pr, repo) else ""
    if event_name in ("push", "workflow_dispatch") and ref == "refs/heads/main":
        return ref
    if event_name != "workflow_dispatch" or not ref.startswith("refs/heads/"):
        return ""
    branch = ref.removeprefix("refs/heads/")
    candidates = [p for p in lookup(branch) if p["state"] == "open"
                  and same_repo(p, repo) and p["head"]["ref"] == branch]
    if len(candidates) > 1:
        raise LifecycleError("Ambiguous dispatch: rerun the intended PR workflow")
    return f"refs/pull/{int(candidates[0]['number'])}/merge" if candidates else ""


def current(ref, repo, sha, lookup):
    if ref == "refs/heads/main":
        return True
    channel_for_ref(ref)
    pr = lookup(int(PR_REF.fullmatch(ref).group(1)))
    return pr["state"] == "open" and same_repo(pr, repo) and pr["head"]["sha"] == sha


def checked_private():
    repo = os.environ.get("PRIVATE_RELEASE_REPO", "").strip()
    token = os.environ.get("PRIVATE_RELEASE_TOKEN", "").strip()
    if repo != TARGET:
        raise LifecycleError("Invalid or missing private release repository configuration")
    if api(f"repos/{repo}", token).get("private") is not True:
        raise LifecycleError("Refusing cleanup: target repository is not private")
    return repo, token


PRODUCTS = {
    "app-qnn": ("sirarikako/KitsuneScan", "KitsuneScan QNN", "kitsunescan-qnn"),
    "lab-qnn": ("sirarikako/KitsuneScan.Lab.Android", "Android Lab QNN", "kitsunescan-lab-qnnExperimental"),
}
MAPPING_PRODUCTS = {
    "app-qnn-mapping": (
        "sirarikako/KitsuneScan",
        "KitsuneScan QNN Mapping",
        "kitsunescan-qnn-release-mapping",
        "app-qnn",
        "qnnRelease",
    ),
}
MAPPING_RETENTION_DAYS = {"main": 90, "pr": 30}
TARGET = "sirarikako/KitsuneScan.PrivateReleases"
SHA = re.compile(r"[0-9a-f]{40}")
DIGEST = re.compile(r"[0-9a-f]{64}")
MANIFEST = "\n<!-- private-apk-delivery-v1\n"
MAPPING_MANIFEST = "\n<!-- private-mapping-archive-v1\n"


def managed_tag(prefix, tag):
    match = re.fullmatch(re.escape(prefix) + r"-(main|pr-[1-9][0-9]*|dev)(?:-vc([1-9][0-9]*))?", tag)
    return match if match and not (match[1] == "dev" and match[2]) else None


def releases(repo, token):
    pages = api(f"repos/{repo}/releases?per_page=100", token, paginate=True)
    return [item for page in pages for item in page]


def _extract_manifest(release, marker):
    body = release.get("body") or ""
    if marker not in body or not body.endswith("\n-->"):
        return None
    try:
        data = json.loads(body.split(marker)[-1][:-4])
        return data if isinstance(data, dict) else None
    except ValueError:
        return None


def manifest(release):
    return _extract_manifest(release, MANIFEST)


def mapping_manifest(release):
    return _extract_manifest(release, MAPPING_MANIFEST)


BEIJING = timezone(timedelta(hours=8))


def release_title(product, channel, code, sha, built, *, legacy_utc=False):
    label = "main" if channel == "main" else f"PR #{channel[3:]}"
    if legacy_utc:
        time_label = f"{built.astimezone(timezone.utc):%Y-%m-%d %H:%M} UTC"
    else:
        time_label = f"{built.astimezone(BEIJING):%Y-%m-%d %H:%M} UTC+8"
    return f"{product} | {label} | vc{code} | {sha[:7]} | {time_label}"


def complete(release, prefix, *, draft=False):
    match = managed_tag(prefix, release.get("tag_name") or "")
    data = manifest(release)
    if not match or not match[2] or not data:
        return False
    channel, code = match.groups()
    source, product, asset_prefix = PRODUCTS[prefix]
    if channel == "dev" or release.get("draft") is not draft or (not draft and not release.get("published_at")):
        return False
    expected_ref = "refs/heads/main" if channel == "main" else f"refs/pull/{channel[3:]}/merge"
    if (data.get("source_repo") != source or data.get("ref") != expected_ref
            or data.get("version_code") != int(code) or data.get("signing") != "fixed"
            or not SHA.fullmatch(data.get("source_sha") or "")
            or not SHA.fullmatch(data.get("build_sha") or "")
            or (channel == "main" and data["source_sha"] != data["build_sha"])
            or not data.get("version_name")
            or timestamp(data.get("built_at")) == datetime.max.replace(tzinfo=timezone.utc)
            or not re.fullmatch(rf"https://github.com/{re.escape(source)}/actions/runs/[1-9][0-9]*",
                                data.get("run_url") or "")
            or release.get("prerelease") is not (channel != "main")):
        return False
    built = timestamp(data["built_at"])
    title_args = (product, channel, code, data["source_sha"], built)
    title = release_title(*title_args)
    previous_title = title.removesuffix("UTC+8") + "北京时间 (UTC+8)"
    if release.get("name") not in (title, previous_title, release_title(*title_args, legacy_utc=True)):
        return False
    assets = release.get("assets") or []
    expected = data.get("assets") or {}
    names = {f"{asset_prefix}-{suffix}" for suffix in ("release.apk", "debug.apk", "sha256.txt")}
    if set(expected) != names or {a.get("name") for a in assets} != names or len(assets) != 3:
        return False
    for asset in assets:
        meta = expected[asset["name"]]
        if (not DIGEST.fullmatch(meta.get("sha256") or "") or asset.get("state") != "uploaded"
                or asset.get("size", 0) <= 0 or asset["size"] != meta.get("size")
                or asset.get("digest") != "sha256:" + meta["sha256"]):
            return False
    apk_names = [f"{asset_prefix}-{suffix}.apk" for suffix in ("release", "debug")]
    if data.get("apk_assets") != {name: expected[name] for name in apk_names}:
        return False
    checksums = "".join(f"{expected[name]['sha256']}  {name}\n" for name in apk_names).encode()
    return expected[f"{asset_prefix}-sha256.txt"] == {
        "size": len(checksums), "sha256": hashlib.sha256(checksums).hexdigest(),
    }


def plan(inventory, prefix, get_pr, contains, now, run_finished=lambda url: False):
    recognized = []
    valid = {}
    for release in inventory:
        match = managed_tag(prefix, release.get("tag_name") or "")
        if not match:
            continue
        channel, code = match.groups()
        recognized.append((release, channel, int(code) if code else None))
        if complete(release, prefix):
            valid.setdefault(channel, []).append((int(code), release["id"], manifest(release)))
    for versions in valid.values():
        versions.sort(reverse=True)
    main_versions = valid.get("main", [])[:2]
    source = PRODUCTS[prefix][0]
    for release, channel, code in recognized:
        data = manifest(release)
        body = release.get("body") or ""
        owned_legacy = (not code and f"- Source repository: `{source}`" in body.splitlines()
                        and re.search(r"^- Source commit SHA \(PR HEAD / ref\): `[0-9a-f]{40}`$", body, re.M)
                        and re.search(r"\bversionCode `[1-9][0-9]*`", body))
        if release.get("draft"):
            if (code and data and data.get("source_repo") == source
                    and timestamp(data.get("staged_at")) <= now - timedelta(days=1)
                    and run_finished(data.get("run_url") or "")):
                yield release, "delete", "owned draft older than 24 hours and originating run completed"
            else:
                yield release, "hold", "draft ownership, age or completed run unconfirmed"
        elif not (complete(release, prefix) or owned_legacy):
            yield release, "hold", "delivery integrity or legacy ownership/version/source unconfirmed"
        elif channel == "main":
            if code is None:
                yield release, "hold", "fixed main download link retained during migration"
            elif release["id"] in {item[1] for item in main_versions}:
                yield release, "keep", "among two newest verified main deliveries"
            elif all(contains(data["build_sha"], m["build_sha"]) for _, _, m in main_versions):
                yield release, "delete", "two newer verified main descendants"
            else:
                yield release, "hold", "newer main deliveries do not preserve this build ancestry"
        elif channel == "dev":
            yield release, *(
                ("delete", "verified versioned main replacement") if main_versions else
                ("hold", "no verified versioned main replacement"))
        else:
            pr = get_pr(int(channel[3:]))
            if not pr or (pr.get("head", {}).get("repo") or {}).get("full_name") != source:
                yield release, "hold", "PR or source repository unconfirmed"
            elif pr.get("state") == "open":
                versions = valid.get(channel, [])
                if versions and release["id"] != versions[0][1]:
                    yield release, "delete", "newer verified delivery in this open PR"
                else:
                    yield release, "keep", "open PR fallback"
            elif pr.get("state") != "closed":
                yield release, "hold", "unknown PR state"
            elif pr.get("merged") is True and pr.get("merged_at"):
                merged_sha = pr.get("merge_commit_sha") or ""
                if SHA.fullmatch(merged_sha) and any(contains(merged_sha, m["build_sha"]) for _, _, m in main_versions):
                    yield release, "delete", "verified retained main delivery contains GitHub merge result"
                else:
                    yield release, "hold", "no verified retained main delivery contains GitHub merge result"
            elif pr.get("merged") is False and not pr.get("merged_at") and timestamp(pr.get("closed_at")) <= now - timedelta(days=1):
                yield release, "delete", "unmerged PR closed for at least 24 hours"
            else:
                yield release, "hold", "PR closure age or merge status unconfirmed"


def mapping_complete(release, prefix, *, draft=False):
    if prefix not in MAPPING_PRODUCTS:
        return False
    match = managed_tag(prefix, release.get("tag_name") or "")
    data = mapping_manifest(release)
    if not match or not match[2] or not data:
        return False
    channel, code = match.groups()
    source, product, asset_prefix, apk_prefix, variant = MAPPING_PRODUCTS[prefix]
    if channel == "dev" or release.get("draft") is not draft or (not draft and not release.get("published_at")):
        return False
    expected_ref = "refs/heads/main" if channel == "main" else f"refs/pull/{channel[3:]}/merge"
    expected_retention = MAPPING_RETENTION_DAYS["main" if channel == "main" else "pr"]
    expected_apk_tag = f"{apk_prefix}-{channel}-vc{code}"
    expected_apk_filename = f"{PRODUCTS[apk_prefix][2]}-release.apk"
    if (
        data.get("source_repo") != source
        or data.get("ref") != expected_ref
        or data.get("variant") != variant
        or data.get("version_code") != int(code)
        or data.get("signing") != "fixed"
        or data.get("apk_release_tag") != expected_apk_tag
        or data.get("apk_filename") != expected_apk_filename
        or not DIGEST.fullmatch(data.get("apk_sha256") or "")
        or data.get("retention_days") != expected_retention
        or not SHA.fullmatch(data.get("source_sha") or "")
        or not SHA.fullmatch(data.get("build_sha") or "")
        or (channel == "main" and data["source_sha"] != data["build_sha"])
        or not data.get("version_name")
        or timestamp(data.get("built_at")) == datetime.max.replace(tzinfo=timezone.utc)
        or not re.fullmatch(
            rf"https://github\.com/{re.escape(source)}/actions/runs/[1-9][0-9]*",
            data.get("run_url") or "",
        )
        or release.get("prerelease") is not (channel != "main")
    ):
        return False
    built = timestamp(data["built_at"])
    title = release_title(product, channel, code, data["source_sha"], built)
    if release.get("name") != title:
        return False
    assets = release.get("assets") or []
    expected = data.get("assets") or {}
    mapping_name = f"{asset_prefix}.txt"
    metadata_name = f"{asset_prefix}-metadata.json"
    checksum_name = f"{asset_prefix}-sha256.txt"
    names = {mapping_name, metadata_name, checksum_name}
    if set(expected) != names or {a.get("name") for a in assets} != names or len(assets) != 3:
        return False
    for asset in assets:
        meta = expected[asset["name"]]
        if (
            not DIGEST.fullmatch(meta.get("sha256") or "")
            or asset.get("state") != "uploaded"
            or asset.get("size", 0) <= 0
            or asset["size"] != meta.get("size")
            or asset.get("digest") != "sha256:" + meta["sha256"]
        ):
            return False
    if data.get("mapping_asset") != expected[mapping_name]:
        return False
    checksums = (
        f"{expected[mapping_name]['sha256']}  {mapping_name}\n"
        f"{expected[metadata_name]['sha256']}  {metadata_name}\n"
    ).encode()
    return expected[checksum_name] == {
        "size": len(checksums),
        "sha256": hashlib.sha256(checksums).hexdigest(),
    }


def plan_mappings(inventory, prefix, now, run_finished=lambda url: False):
    source, _, _, apk_prefix, _ = MAPPING_PRODUCTS[prefix]
    live_apk_tags = {
        release.get("tag_name")
        for release in inventory
        if managed_tag(apk_prefix, release.get("tag_name") or "")
    }
    recognized = []
    valid_main = []
    for release in inventory:
        match = managed_tag(prefix, release.get("tag_name") or "")
        if not match:
            continue
        channel, code = match.groups()
        recognized.append((release, channel, int(code) if code else None))
        if channel == "main" and code and mapping_complete(release, prefix):
            valid_main.append((int(code), release["id"], mapping_manifest(release)))
    valid_main.sort(reverse=True)
    main_floor_ids = {item[1] for item in valid_main[:2]}

    for release, channel, code in recognized:
        data = mapping_manifest(release)
        if release.get("draft"):
            if (
                code
                and data
                and data.get("source_repo") == source
                and timestamp(data.get("staged_at")) <= now - timedelta(days=1)
                and run_finished(data.get("run_url") or "")
            ):
                yield release, "delete", "owned mapping draft older than 24 hours and originating run completed"
            else:
                yield release, "hold", "mapping draft ownership, age or completed run unconfirmed"
        elif not mapping_complete(release, prefix):
            yield release, "hold", "mapping archive integrity unconfirmed"
        elif f"{apk_prefix}-{channel}-vc{code}" in live_apk_tags:
            yield release, "keep", "corresponding APK release is still retained"
        elif channel == "main":
            if release["id"] in main_floor_ids:
                yield release, "keep", "among two newest verified main mapping archives"
            elif timestamp(data["built_at"]) <= now - timedelta(days=MAPPING_RETENTION_DAYS["main"]):
                yield release, "delete", "main mapping retention window (90 days) expired"
            else:
                yield release, "keep", "within 90-day main mapping retention window"
        else:
            if timestamp(data["built_at"]) <= now - timedelta(days=MAPPING_RETENTION_DAYS["pr"]):
                yield release, "delete", "PR mapping retention window (30 days) expired"
            else:
                yield release, "keep", "within 30-day PR mapping retention window"


def timestamp(value):
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00")).astimezone(timezone.utc)
    except (AttributeError, ValueError, TypeError):
        return datetime.max.replace(tzinfo=timezone.utc)


def contains_commit(source, token, base, head, *, runner=None):
    if base == head:
        return True
    result = api(f"repos/{source}/compare/{base}...{head}?per_page=1", token, missing_ok=True, runner=runner)
    return bool(result and result.get("status") in ("ahead", "identical")
                and result.get("merge_base_commit", {}).get("sha") == base)


def _source_for_prefix(prefix):
    if prefix in PRODUCTS:
        return PRODUCTS[prefix][0]
    if prefix in MAPPING_PRODUCTS:
        return MAPPING_PRODUCTS[prefix][0]
    raise LifecycleError(f"Unknown private lifecycle prefix: {prefix}")


def sweep(prefix, source, source_token, *, dry_run, channel=None, list_candidates=False):
    if _source_for_prefix(prefix) != source:
        raise LifecycleError("Product and source repository do not match")
    repo, token = checked_private()

    def get_pr(number):
        return api(f"repos/{source}/pulls/{number}", source_token, missing_ok=True)

    def contains(base, head):
        return contains_commit(source, source_token, base, head)

    def run_finished(url):
        match = re.fullmatch(rf"https://github\.com/{re.escape(source)}/actions/runs/([1-9][0-9]*)", url)
        if not match:
            return False
        run = api(f"repos/{source}/actions/runs/{match[1]}", source_token, missing_ok=True)
        return bool(run and run.get("status") == "completed")

    def snapshot():
        now = datetime.now(timezone.utc)
        rows = releases(repo, token)
        planned = (
            plan_mappings(rows, prefix, now, run_finished)
            if prefix in MAPPING_PRODUCTS
            else plan(rows, prefix, get_pr, contains, now, run_finished)
        )
        return [
            item for item in planned
            if not channel or managed_tag(prefix, item[0]["tag_name"])[1] == channel
        ]

    initial = snapshot()
    if list_candidates:
        channels = {managed_tag(prefix, release["tag_name"])[1]
                    for release, action, _ in initial if action == "delete"}
        print(json.dumps(sorted(channels)[:256]))
        return

    for release, action, reason in initial:
        tag = release["tag_name"]
        print(f"{tag}: {action}: {reason}")
        if dry_run or action != "delete":
            continue
        if not any(r == release and decision == "delete" for r, decision, _ in snapshot()):
            print(f"{tag}: hold: release or decision changed on recheck")
            continue
        ref = None if release.get("draft") else api(f"repos/{repo}/git/ref/tags/{tag}", token, missing_ok=True)
        api(f"repos/{repo}/releases/{int(release['id'])}", token, method="DELETE", missing_ok=True)
        if ref and api(f"repos/{repo}/git/ref/tags/{tag}", token, missing_ok=True) == ref:
            api(f"repos/{repo}/git/refs/tags/{tag}", token, method="DELETE", missing_ok=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("resolve", "current", "channels", "sweep", "dry-run"))
    parser.add_argument("--ref", default="")
    parser.add_argument("--sha", default="")
    parser.add_argument("--prefix", choices=("app-qnn", "lab-qnn", "app-qnn-mapping"))
    parser.add_argument("--channel", default="")
    args = parser.parse_args()
    repo = os.environ["GITHUB_REPOSITORY"]
    source_token = os.environ.get("SOURCE_TOKEN", "")
    if args.action == "resolve":
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
        def lookup(branch):
            query = urlencode({"state": "open", "head": repo.split("/")[0] + ":" + branch, "per_page": 100})
            pages = api(f"repos/{repo}/pulls?{query}", source_token, paginate=True)
            return [p for page in pages for p in page]
        ref = resolve(event, os.environ["GITHUB_EVENT_NAME"], repo, os.environ["GITHUB_REF"], lookup)
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            print(f"ref={ref}", file=output)
            print(f"channel={channel_for_ref(ref) if ref else ''}", file=output)
    elif args.action == "current":
        print(str(current(args.ref, repo, args.sha,
                          lambda n: api(f"repos/{repo}/pulls/{n}", source_token))).lower())
    else:
        if not args.prefix:
            parser.error("--prefix required")
        if _source_for_prefix(args.prefix) != repo:
            raise LifecycleError("Product and source repository do not match")
        if args.action == "sweep" and not re.fullmatch(r"main|dev|pr-[1-9][0-9]*", args.channel):
            parser.error("sweep requires a specific --channel")
        sweep(args.prefix, repo, source_token, dry_run=args.action != "sweep", channel=args.channel,
              list_candidates=args.action == "channels")


def error_message(exc):
    # Only display diagnostics constructed here. Unexpected exceptions may
    # include raw API data, environment values or private repository names.
    if isinstance(exc, LifecycleError):
        return str(exc)
    return f"Unexpected private release lifecycle error ({type(exc).__name__}); details redacted"


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"::error::{error_message(exc)}", file=sys.stderr)
        sys.exit(1)
