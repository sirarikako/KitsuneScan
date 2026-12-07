"""Wait for the Standard checks in the current workflow run before private delivery."""
from __future__ import annotations

import json
import os
import time
import urllib.request

REQUIRED = ("verify", "sign-and-verify")


def standard_state(jobs, run_id, head_sha):
    for name in REQUIRED:
        matches = [j for j in jobs if j.get("name") == name]
        if not matches:
            return "pending"
        if len(matches) != 1:
            raise RuntimeError(f"Ambiguous Standard job: {name}")
        job = matches[0]
        if str(job.get("run_id")) != run_id or job.get("head_sha") != head_sha:
            raise RuntimeError(f"Unexpected provenance for Standard job: {name}")
        if job.get("status") == "completed" and job.get("conclusion") != "success":
            raise RuntimeError(f"Standard job {name} concluded {job.get('conclusion')}")
    return "success" if all(
        next(j for j in jobs if j.get("name") == name).get("status") == "completed"
        for name in REQUIRED
    ) else "pending"


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    run_id = os.environ["GITHUB_RUN_ID"]
    # The run's head SHA may differ from the PR merge checkout (GITHUB_SHA).
    api = os.environ["GITHUB_API_URL"]
    headers = {
        "Authorization": "Bearer " + os.environ["GH_TOKEN"],
        "Accept": "application/vnd.github+json",
    }

    def get(path):
        request = urllib.request.Request(api + path, headers=headers)
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)

    run_path = f"/repos/{repo}/actions/runs/{run_id}"
    deadline = time.monotonic() + 40 * 60
    while time.monotonic() < deadline:
        run = get(run_path)
        if str(run.get("id")) != run_id or str(run.get("run_attempt")) != os.environ["GITHUB_RUN_ATTEMPT"]:
            raise RuntimeError("Workflow run identity or attempt changed")
        if run.get("status") == "completed":
            raise RuntimeError("Workflow is no longer active")
        # Latest jobs includes successful jobs retained when rerunning failed jobs.
        result = get(run_path + "/jobs?filter=latest&per_page=100")
        if result.get("total_count", 101) > 100:
            raise RuntimeError("Cannot verify all jobs from one page")
        if standard_state(result["jobs"], run_id, run["head_sha"]) == "success":
            print("Both required Standard jobs succeeded; private delivery may proceed.", flush=True)
            return
        print("Waiting for required Standard verification jobs...", flush=True)
        time.sleep(15)
    raise RuntimeError("Timed out waiting for Standard verification; private delivery blocked")


if __name__ == "__main__":
    main()
