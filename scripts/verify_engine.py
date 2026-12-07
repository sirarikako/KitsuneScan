"""Verify the exact Lab gitlink for development builds or for merging into main."""

import argparse
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

LAB = "sirarikako/KitsuneScan.Lab.Android"
LAB_URL = f"https://github.com/{LAB}.git"
WORKFLOW = "validate.yml"
WORKFLOW_PATH = f".github/workflows/{WORKFLOW}"
# This reviewed workflow always checks out the default dispatch SHA on workflow_dispatch.
LEGACY_DEFAULT_CHECKOUT = "3780de15942b5e35a78f70bbc08a89245bfaa7a8"
CHECKOUT_STEP = "Run actions/checkout@v4"
CHECKOUT_PROOF_STEP = "Verify exact candidate checkout"
MERGE_COMPAT_JOB = "pr-merge-compat"
ALLOWED_CANDIDATE_EVENTS = ("pull_request", "workflow_dispatch")
MODULE = "external/engine"
SHA = re.compile(r"[0-9a-f]{40}")
TAG = re.compile(r"engine-v\d+\.\d+\.\d+(?:-[0-9A-Za-z][0-9A-Za-z.-]*)?")
BASELINE = ("engine-v1.0.0-rc1", "0fd17d259aad924e133069cc14f3779ec2e3b9eb")
LAB_JOBS = {
    "android (standard, Standard)",
    "android (qnnExperimental, QnnExperimental)",
    "android-native-smoke",
}
ENGINE_BUILD_PATHS = ("engine-android", "gradle", "build.gradle.kts", "gradle.properties", "settings.gradle.kts")
ENGINE_GRADLE = "engine-android/build.gradle.kts"
VERSION_DEFAULT = re.compile(
    r'^(val engineVersion = providers\.gradleProperty\("engineVersion"\)\.orElse\(")'
    r'[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?("\)\.get\(\))$',
    re.MULTILINE,
)


class GateError(Exception):
    pass


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()


def app_gitlink(repo):
    config = git(repo, "config", "--blob", "HEAD:.gitmodules", "--list").splitlines()
    actual = {line for line in config if line.startswith(f"submodule.{MODULE}.")}
    expected = {
        f"submodule.{MODULE}.path={MODULE}",
        f"submodule.{MODULE}.url={LAB_URL}",
    }
    if actual != expected:
        raise GateError("Require the canonical Lab submodule with no branch or update override")
    entry = git(repo, "ls-tree", "HEAD", "--", MODULE).split()
    if len(entry) != 4 or entry[:2] != ["160000", "commit"] or not SHA.fullmatch(entry[2]):
        raise GateError("Require a committed full Lab gitlink SHA")
    settings = git(repo, "show", "HEAD:settings.gradle.kts")
    if ('project(":engine").projectDir = file("external/engine/engine-android")' not in settings
            or re.search(r":(?:lab-tools|engine-android)", settings)):
        raise GateError("The App must compile only the Lab engine library")
    return entry[2]


def github(path):
    headers = {"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"}
    token = os.environ.get("GH_TOKEN")

    def request(current_headers):
        req = Request(f"https://api.github.com/repos/{LAB}/{path}", headers=current_headers)
        with urlopen(req, timeout=20) as response:
            return json.load(response)

    if token:
        try:
            return request({**headers, "Authorization": f"Bearer {token}"})
        except HTTPError as error:
            # Lab is public. A token scoped to the App may lack cross-repository Actions access.
            if error.code not in (401, 403, 404):
                raise
    return request(headers)


def same_repo_pr_matches(pull, lab_id, head_branch):
    base, head = pull.get("base") or {}, pull.get("head") or {}
    base_repo, head_repo = base.get("repo") or {}, head.get("repo") or {}
    return (
        base.get("ref") == "main"
        and base_repo.get("id") == lab_id
        and base_repo.get("full_name", LAB) == LAB
        and head.get("ref") == head_branch
        and head_repo.get("id") == lab_id
        and head_repo.get("full_name", LAB) == LAB
    )


def candidate_pr(run, sha, api, commit_pulls_cache):
    repository = run.get("repository") or {}
    head_repository = run.get("head_repository") or {}
    lab_id = repository.get("id")
    head_branch = run.get("head_branch")
    if (not lab_id or not head_branch or repository.get("full_name") != LAB
            or head_repository.get("full_name") != LAB or head_repository.get("id") != lab_id):
        return None
    for pull in run.get("pull_requests", []):
        if (same_repo_pr_matches(pull, lab_id, head_branch)
                and (pull.get("head") or {}).get("sha") == sha):
            return int(pull["number"])
    if sha not in commit_pulls_cache:
        commit_pulls_cache[sha] = api(f"commits/{sha}/pulls?per_page=100")
    for pull in commit_pulls_cache[sha]:
        if (same_repo_pr_matches(pull, lab_id, head_branch)
                and (pull.get("state") == "open" or bool(pull.get("merged_at")))):
            return int(pull["number"])
    return None


def successful_lab_run(sha, allow_legacy_dispatch, api=github):
    filters = urlencode({"head_sha": sha, "status": "success", "per_page": 100})
    runs = api(f"actions/workflows/{WORKFLOW}/runs?{filters}")["workflow_runs"]
    commit_pulls_cache = {}
    for run in runs:
        event = run.get("event")
        if not (
            run.get("head_sha") == sha
            and event in ALLOWED_CANDIDATE_EVENTS
            and run.get("path") == WORKFLOW_PATH
            and run.get("status") == "completed"
            and run.get("conclusion") == "success"
        ):
            continue
        pull_number = candidate_pr(run, sha, api, commit_pulls_cache)
        if pull_number is None:
            continue
        run_id, attempt = int(run["id"]), int(run["run_attempt"])
        jobs = api(f"actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100")["jobs"]
        required = [job for job in jobs if job["name"] in LAB_JOBS]
        if len(required) != len(LAB_JOBS) or {job["name"] for job in required} != LAB_JOBS:
            continue
        checkout_step = (
            CHECKOUT_STEP
            if event == "workflow_dispatch" and allow_legacy_dispatch
            else CHECKOUT_PROOF_STEP
        )
        for job in required:
            successful_steps = {
                step["name"] for step in job.get("steps", []) if step.get("conclusion") == "success"
            }
            if not (
                job.get("status") == "completed" and job.get("conclusion") == "success"
                and job.get("run_id") == run_id and job.get("run_attempt") == attempt
                and job.get("head_sha") == sha and job.get("head_branch") == run.get("head_branch")
                and checkout_step in successful_steps
            ):
                break
        else:
            if event == "pull_request":
                compat = [job for job in jobs if job["name"] == MERGE_COMPAT_JOB]
                if len(compat) != 1 or not (
                    compat[0].get("status") == "completed"
                    and compat[0].get("conclusion") == "success"
                    and compat[0].get("run_id") == run_id
                    and compat[0].get("run_attempt") == attempt
                    and compat[0].get("head_sha") == sha
                    and compat[0].get("head_branch") == run.get("head_branch")
                ):
                    continue
            return (
                f"https://github.com/{LAB}/actions/runs/{run_id}/attempts/{attempt}",
                f"https://github.com/{LAB}/pull/{pull_number}",
                event,
            )
    raise GateError(
        f"No successful full Lab CI (pull_request or workflow_dispatch) run proving exact checkout of gitlink {sha} for a same-repository PR"
    )


def compare_engine_inputs(lab, tested, frozen):
    changed = git(lab, "diff", "--name-only", tested, frozen, "--", *ENGINE_BUILD_PATHS).splitlines()
    if not changed:
        return
    if changed == [ENGINE_GRADLE]:
        old = git(lab, "show", f"{tested}:{ENGINE_GRADLE}")
        new = git(lab, "show", f"{frozen}:{ENGINE_GRADLE}")
        old_config, old_count = VERSION_DEFAULT.subn(r"\g<1><version>\g<2>", old)
        new_config, new_count = VERSION_DEFAULT.subn(r"\g<1><version>\g<2>", new)
        old_mode = git(lab, "ls-tree", tested, "--", ENGINE_GRADLE).split()[0]
        new_mode = git(lab, "ls-tree", frozen, "--", ENGINE_GRADLE).split()[0]
        if old != new and old_mode == new_mode and old_count == new_count == 1 and old_config == new_config:
            return
    raise GateError(f"The frozen engine source or build inputs differ from the accepted commit: {', '.join(changed)}")


def formal_archive(lab, sha, tag):
    if tag == BASELINE[0] and sha != BASELINE[1]:
        raise GateError(f"The historical {tag} tag moved away from its accepted commit")
    if git(lab, "cat-file", "-t", f"refs/tags/{tag}") != "tag":
        raise GateError(f"{tag} must be an annotated Lab tag")
    on_main = subprocess.run(
        ["git", "-C", str(lab), "merge-base", "--is-ancestor", sha, "refs/heads/main"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    if on_main.returncode != 0:
        raise GateError(f"Formal engine tag {tag} ({sha}) must be reachable from Lab main")
    archive = f"docs/releases/{tag}.md"
    if git(lab, "cat-file", "-t", f"{sha}:{archive}") != "blob":
        raise GateError(f"Missing Lab acceptance archive {archive}")
    contents = git(lab, "show", f"{sha}:{archive}")
    lines = contents.splitlines()
    fields = [
        "Owner approval: confirmed",
        "Personal-use license review: confirmed",
        "ARM64 real-device acceptance: passed",
    ]
    if (tag, sha) == BASELINE:
        # The existing rc1 archived an actual App device smoke before this template existed.
        fields[-1] = "ARM64 real-device acceptance: smoke-passed-for-personal-use"
        if not all(any(line == field or line.startswith(field + " (") for line in lines) for field in fields):
            raise GateError("The historical rc1 acceptance evidence is incomplete")
        return archive
    if not all(lines.count(field) == 1 for field in fields):
        raise GateError(f"Missing confirmed acceptance fields in {archive}")
    tested = re.findall(r"^Tested engine commit: ([0-9a-f]{40})$", contents, re.MULTILINE)
    evidence = re.findall(r"^Acceptance evidence: (\S.*)$", contents, re.MULTILINE)
    if len(tested) != 1 or len(evidence) != 1:
        raise GateError(f"Record one tested engine SHA and one acceptance evidence reference in {archive}")
    ensure_commit(lab, tested[0])
    tested_ancestor = subprocess.run(
        ["git", "-C", str(lab), "merge-base", "--is-ancestor", tested[0], sha],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    if tested_ancestor.returncode != 0:
        raise GateError(
            f"Tested engine commit {tested[0]} must be an ancestor of formal engine tag {tag} ({sha})"
        )
    compare_engine_inputs(lab, tested[0], sha)
    return archive


def ensure_commit(lab, sha):
    probe = subprocess.run(["git", "-C", str(lab), "cat-file", "-e", f"{sha}^{{commit}}"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    if probe.returncode:
        git(lab, "fetch", "--no-tags", "--no-recurse-submodules", "origin", sha)
    if git(lab, "cat-file", "-t", sha) != "commit":
        raise GateError(f"{sha} does not identify a Lab commit")


def verify(lab, sha, mode, api=github):
    ensure_commit(lab, sha)
    tags = [tag for tag in git(lab, "tag", "--points-at", sha).splitlines() if TAG.fullmatch(tag)]
    if tags:
        if len(tags) != 1:
            raise GateError(f"The Lab gitlink must have one formal tag. Found {', '.join(tags)}")
        archive = formal_archive(lab, sha, tags[0])
        return f"formal engine {tags[0]} ({sha}), Lab archive {archive}"
    if mode == "formal":
        raise GateError(f"Lab gitlink {sha} requires a frozen engine-v* tag before merging into main")
    base = git(lab, "merge-base", "refs/heads/main", sha)
    if git(lab, "diff", "--name-only", base, sha, "--", WORKFLOW_PATH):
        raise GateError("Merge Lab workflow changes into Lab main before using that workflow as candidate evidence")
    workflow_blob = git(lab, "rev-parse", f"{sha}:{WORKFLOW_PATH}")
    url, pull, event = successful_lab_run(sha, workflow_blob == LEGACY_DEFAULT_CHECKOUT, api)
    return f"development engine {sha}, Lab PR {pull}, exact Lab CI ({event}) {url}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("integration", "formal"))
    args = parser.parse_args()
    try:
        sha = app_gitlink(Path.cwd())
        with tempfile.TemporaryDirectory(prefix="kitsunescan-lab-") as path:
            subprocess.run(["git", "clone", "--quiet", "--bare", "--no-tags", "--single-branch",
                            "--branch", "main", LAB_URL, path], check=True)
            git(path, "fetch", "--no-recurse-submodules", "origin", "refs/tags/engine-v*:refs/tags/engine-v*")
            print(verify(path, sha, args.mode))
    except (GateError, subprocess.CalledProcessError, URLError, ValueError, KeyError) as error:
        parser.exit(1, f"Engine gate: {error}\n")


if __name__ == "__main__":
    main()
