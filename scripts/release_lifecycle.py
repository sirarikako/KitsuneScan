"""Resolve and clean private APK channels; only trusted source repos can deliver."""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlencode

PR_REF = re.compile(r"refs/pull/([1-9][0-9]*)/merge")
TEMP_CHANNEL = re.compile(r"(?:dev|pr-[1-9][0-9]*)")
REPO = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")


class LifecycleError(RuntimeError):
    """An explicitly constructed diagnostic safe for CI logs."""


def api(path, token, *, method="GET", paginate=False, missing_ok=False):
    if not token:
        raise LifecycleError("Required GitHub API token is absent")
    env = dict(os.environ, GH_TOKEN=token)
    env.pop("GITHUB_TOKEN", None)
    cmd = ["gh", "api", "-X", method, path]
    if paginate:
        cmd += ["--paginate", "--slurp"]
    result = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if result.returncode:
        if missing_ok and re.search(r"\bHTTP 404\b", result.stderr):
            return None
        status = re.search(r"\bHTTP ([1-5][0-9]{2})\b", result.stderr)
        detail = f"HTTP {status.group(1)}" if status else f"exit {result.returncode}"
        raise LifecycleError(f"GitHub API {method} failed ({detail}); repository details redacted")
    return json.loads(result.stdout) if result.stdout.strip() else None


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
    if not REPO.fullmatch(repo):
        raise LifecycleError("Invalid or missing private release repository configuration")
    if api(f"repos/{repo}", token).get("private") is not True:
        raise LifecycleError("Refusing cleanup: target repository is not private")
    return repo, token


def managed_channels(prefix, tags):
    start = prefix + "-"
    return sorted({tag[len(start):] for tag in tags if isinstance(tag, str) and tag.startswith(start)
                   and TEMP_CHANNEL.fullmatch(tag[len(start):])})


def unknown_pr_warning(channel):
    print(f"::warning::PR #{int(channel[3:])} not found; retaining unverified temporary channel", file=sys.stderr)


def discover_channels(prefix, repo, source_token):
    private_repo, token = checked_private()
    pages = api(f"repos/{private_repo}/releases?per_page=100", token, paginate=True)
    tags = [r.get("tag_name") for page in pages for r in page]
    refs = api(f"repos/{private_repo}/git/matching-refs/tags/{prefix}-", token)
    tags.extend(r["ref"].removeprefix("refs/tags/") for r in refs)
    closed = []
    for channel in managed_channels(prefix, tags):
        if channel == "dev":
            closed.append(channel)
            continue
        pr = api(f"repos/{repo}/pulls/{int(channel[3:])}", source_token, missing_ok=True)
        if pr is None:
            unknown_pr_warning(channel)
        elif pr["state"] == "closed":
            closed.append(channel)
    # Matrix limit is 256; later events retry the remainder.
    return closed[:256]


def delete_channel(prefix, channel, source_repo, source_token):
    if not TEMP_CHANNEL.fullmatch(channel):
        raise LifecycleError("Refusing to delete a non-temporary channel")
    if channel != "dev":
        pr = api(f"repos/{source_repo}/pulls/{int(channel[3:])}", source_token, missing_ok=True)
        if pr is None:
            unknown_pr_warning(channel)
            return
        if pr["state"] != "closed":
            print("PR is open; retain private release.")
            return
    repo, token = checked_private()
    tag = f"{prefix}-{channel}"
    release = api(f"repos/{repo}/releases/tags/{tag}", token, missing_ok=True)
    if release is not None:
        api(f"repos/{repo}/releases/{int(release['id'])}", token, method="DELETE", missing_ok=True)
    ref = f"repos/{repo}/git/refs/tags/{tag}"
    # Explicit GET avoids treating a missing tag's DELETE 422 as success.
    if api(f"repos/{repo}/git/ref/tags/{tag}", token, missing_ok=True) is not None:
        api(ref, token, method="DELETE", missing_ok=True)
    print(f"Temporary private release and tag removed or already absent: {tag}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("resolve", "current", "discover", "delete"))
    parser.add_argument("--ref", default="")
    parser.add_argument("--sha", default="")
    parser.add_argument("--prefix", choices=("app-qnn", "lab-qnn"))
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
    elif args.action == "discover":
        if not args.prefix:
            parser.error("--prefix required")
        print(json.dumps(discover_channels(args.prefix, repo, source_token)))
    else:
        if not args.prefix:
            parser.error("--prefix required")
        delete_channel(args.prefix, args.channel, repo, source_token)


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
