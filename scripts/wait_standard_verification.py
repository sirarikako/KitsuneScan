"""Gate Standard signing inputs and final delivery on the same verify job.

Only the trusted Standard signing job polls. QNN retains its native job dependencies
and never holds the private release channel lock while waiting for Standard.
"""
from __future__ import annotations

import argparse
import http.client
import json
import os
import time
import urllib.error
import urllib.request

VERIFY_JOB = "verify"
READY_STEP = "Standard signing inputs ready"
TRANSIENT_HTTP = {408, 429, 500, 502, 503, 504}


def github_get(api, token, path, *, deadline, clock=time.monotonic,
               sleep=time.sleep, opener=urllib.request.urlopen):
    headers = {
        "Authorization": "Bearer " + token,
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    for attempt in range(5):
        remaining = deadline - clock()
        if remaining <= 0:
            raise RuntimeError("Standard verification API deadline exceeded")
        retry_after = 0
        try:
            request = urllib.request.Request(api + path, headers=headers)
            with opener(request, timeout=min(20, remaining)) as response:
                return json.load(response)
        except urllib.error.HTTPError as exc:
            error_headers = exc.headers or {}
            rate_limited = exc.code == 403 and (
                error_headers.get("Retry-After") is not None
                or error_headers.get("X-RateLimit-Remaining") == "0"
            )
            if exc.code not in TRANSIENT_HTTP and not rate_limited:
                raise RuntimeError(f"Standard verification API HTTP {exc.code}") from None
            raw = error_headers.get("Retry-After") or ""
            if raw.isdigit():
                retry_after = int(raw)
            if error_headers.get("X-RateLimit-Remaining") == "0":
                reset = error_headers.get("X-RateLimit-Reset") or ""
                if reset.isdigit():
                    retry_after = max(retry_after, int(reset) - int(time.time()))
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError,
                http.client.HTTPException, json.JSONDecodeError):
            pass
        if attempt == 4:
            raise RuntimeError("Standard verification API retries exhausted") from None
        delay = max(2 ** attempt, retry_after)
        if clock() + delay >= deadline:
            raise RuntimeError("Standard verification API retry exceeds deadline")
        print(f"Transient Standard verification API failure; retry in {delay}s", flush=True)
        sleep(delay)
    raise AssertionError("unreachable")


def one_verify_job(payload, run_id, head_sha, attempt, *, allow_older=False):
    jobs = payload.get("jobs")
    if not isinstance(jobs, list) or payload.get("total_count") != len(jobs) or len(jobs) > 100:
        raise RuntimeError("Cannot verify complete Standard job listing")
    matches = [j for j in jobs if j.get("name") == VERIFY_JOB]
    if not matches:
        return None
    if len(matches) != 1:
        raise RuntimeError("Ambiguous Standard verify job")
    job = matches[0]
    job_attempt = job.get("run_attempt")
    if (str(job.get("run_id")) != run_id or job.get("head_sha") != head_sha
            or not isinstance(job.get("id"), int)
            or not isinstance(job_attempt, int) or not 1 <= job_attempt <= attempt
            or (not allow_older and job_attempt != attempt)):
        raise RuntimeError("Unexpected Standard verify job provenance")
    if job_attempt < attempt and (
        job.get("status") != "completed" or job.get("conclusion") != "success"
    ):
        # The current attempt may not have registered its replacement verify yet.
        return None
    return job


def verify_state(job, phase, expected_id=None):
    if job is None:
        return "pending"
    if expected_id is not None and str(job["id"]) != expected_id:
        raise RuntimeError("Standard verify job changed after signing inputs were selected")
    if job.get("status") == "completed" and job.get("conclusion") != "success":
        raise RuntimeError(f"Standard verify job concluded {job.get('conclusion')}")
    steps = [s for s in job.get("steps", []) if s.get("name") == READY_STEP]
    if len(steps) > 1:
        raise RuntimeError("Ambiguous Standard signing readiness step")
    if steps and steps[0].get("status") == "completed":
        if steps[0].get("conclusion") != "success":
            raise RuntimeError("Standard signing inputs were not produced successfully")
        if phase == "inputs" or job.get("status") == "completed":
            return "success"
    if job.get("status") == "completed":
        raise RuntimeError("Successful Standard job lacks the required signing readiness step")
    return "pending"


def wait_for_verify(get, run_path, run_id, attempt, phase, *, expected_id=None,
                    deadline, clock=time.monotonic, sleep=time.sleep):
    consecutive_missing = 0
    while clock() < deadline:
        run = get(run_path)
        if str(run.get("id")) != run_id or run.get("run_attempt") != attempt:
            raise RuntimeError("Workflow run identity or attempt changed")
        if run.get("status") == "completed":
            raise RuntimeError("Workflow is no longer active")
        head_sha = run.get("head_sha")
        if not isinstance(head_sha, str) or not head_sha:
            raise RuntimeError("Missing workflow head SHA")
        job = one_verify_job(
            get(f"{run_path}/attempts/{attempt}/jobs?per_page=100"),
            run_id, head_sha, attempt,
        )
        consecutive_missing = consecutive_missing + 1 if job is None else 0
        if attempt > 1 and consecutive_missing >= 2:
            # Allow time for a new verify job to register before consulting older jobs.
            # Re-run failed jobs can retain a successful verify from an earlier attempt.
            # Prefer the exact attempt, and pin the selected job ID through final delivery.
            job = one_verify_job(
                get(f"{run_path}/jobs?filter=latest&per_page=100"),
                run_id, head_sha, attempt, allow_older=True,
            )
        if verify_state(job, phase, expected_id) == "success":
            print(f"Standard {phase} gate passed (verify job {job['id']}).", flush=True)
            return job["id"]
        print(f"Waiting for Standard {phase} gate...", flush=True)
        remaining = deadline - clock()
        if remaining > 0:
            sleep(min(20, remaining))
    raise RuntimeError(f"Timed out waiting for Standard {phase}; APK delivery blocked")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("inputs", "complete"))
    phase = parser.parse_args().phase
    repo = os.environ["GITHUB_REPOSITORY"]
    run_id = os.environ["GITHUB_RUN_ID"]
    attempt = int(os.environ["GITHUB_RUN_ATTEMPT"])
    deadline = time.monotonic() + 40 * 60
    expected_id = os.environ["STANDARD_VERIFY_JOB_ID"] if phase == "complete" else None
    if phase == "complete" and not expected_id.isdigit():
        raise RuntimeError("Missing pinned Standard verify job ID")

    def get(path):
        return github_get(os.environ["GITHUB_API_URL"], os.environ["GH_TOKEN"],
                          path, deadline=deadline)

    job_id = wait_for_verify(get, f"/repos/{repo}/actions/runs/{run_id}",
                             run_id, attempt, phase, expected_id=expected_id,
                             deadline=deadline)
    if phase == "inputs":
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"verify_job_id={job_id}\n")


if __name__ == "__main__":
    main()
