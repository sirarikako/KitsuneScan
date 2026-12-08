"""Gate Standard fixed-signature APK upload on all sharded instrumentation jobs.

`sign-and-verify` starts via native `needs: verify` in parallel with the sharded
`instrument-standard` emulator jobs and only waits at the very end before uploading
fixed-signature APKs. QNN retains native `needs` and never polls while holding its
private release channel lock.
"""
from __future__ import annotations

import argparse
import http.client
import json
import os
import time
import urllib.error
import urllib.request

REQUIRED_INSTRUMENT_JOBS = ("instrument-standard (0)", "instrument-standard (1)")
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


def find_required_job(payload, job_name, run_id, head_sha, attempt, *, allow_older=False):
    jobs = payload.get("jobs")
    if not isinstance(jobs, list) or payload.get("total_count") != len(jobs) or len(jobs) > 100:
        raise RuntimeError("Cannot verify complete Standard job listing")
    matches = [j for j in jobs if j.get("name") == job_name]
    if not matches:
        return None
    if len(matches) != 1:
        raise RuntimeError(f"Ambiguous Standard job: {job_name}")
    job = matches[0]
    job_attempt = job.get("run_attempt")
    if (str(job.get("run_id")) != run_id or job.get("head_sha") != head_sha
            or not isinstance(job.get("id"), int)
            or not isinstance(job_attempt, int) or not 1 <= job_attempt <= attempt
            or (not allow_older and job_attempt != attempt)):
        raise RuntimeError(f"Unexpected provenance for Standard job: {job_name}")
    if job_attempt < attempt and (
        job.get("status") != "completed" or job.get("conclusion") != "success"
    ):
        # The current attempt may not have registered its replacement shard yet.
        return None
    return job


def jobs_state(resolved_jobs, required_names=REQUIRED_INSTRUMENT_JOBS):
    all_done = True
    for name in required_names:
        job = resolved_jobs.get(name)
        if job is None:
            all_done = False
            continue
        if job.get("status") == "completed":
            if job.get("conclusion") != "success":
                raise RuntimeError(f"Standard job {name} concluded {job.get('conclusion')}")
        else:
            all_done = False
    return "success" if all_done else "pending"


def wait_for_instrumentation(
    get,
    run_path,
    run_id,
    attempt,
    *,
    required_names=REQUIRED_INSTRUMENT_JOBS,
    deadline,
    clock=time.monotonic,
    sleep=time.sleep,
):
    consecutive_missing = {name: 0 for name in required_names}
    while clock() < deadline:
        run = get(run_path)
        if str(run.get("id")) != run_id or run.get("run_attempt") != attempt:
            raise RuntimeError("Workflow run identity or attempt changed")
        if run.get("status") == "completed":
            raise RuntimeError("Workflow is no longer active")
        head_sha = run.get("head_sha")
        if not isinstance(head_sha, str) or not head_sha:
            raise RuntimeError("Missing workflow head SHA")

        attempt_payload = get(f"{run_path}/attempts/{attempt}/jobs?per_page=100")
        latest_payload = None
        resolved = {}
        for name in required_names:
            job = find_required_job(attempt_payload, name, run_id, head_sha, attempt)
            consecutive_missing[name] = consecutive_missing[name] + 1 if job is None else 0
            if job is None and attempt > 1 and consecutive_missing[name] >= 2:
                if latest_payload is None:
                    latest_payload = get(f"{run_path}/jobs?filter=latest&per_page=100")
                job = find_required_job(
                    latest_payload, name, run_id, head_sha, attempt, allow_older=True
                )
            resolved[name] = job

        if jobs_state(resolved, required_names) == "success":
            summary = ", ".join(f"{name}={resolved[name]['id']}" for name in required_names)
            print(f"All required Standard instrumentation shards succeeded ({summary}).", flush=True)
            return {name: resolved[name]["id"] for name in required_names}

        pending = [
            name for name in required_names
            if resolved[name] is None or resolved[name].get("status") != "completed"
        ]
        print(f"Waiting for Standard instrumentation shards: {', '.join(pending)}...", flush=True)
        remaining = deadline - clock()
        if remaining > 0:
            sleep(min(15, remaining))
    raise RuntimeError("Timed out waiting for Standard instrumentation shards; APK delivery blocked")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--job",
        action="append",
        dest="jobs",
        help="Required instrumentation job name (repeatable; defaults to both shards).",
    )
    args = parser.parse_args()
    required_names = tuple(args.jobs) if args.jobs else REQUIRED_INSTRUMENT_JOBS
    repo = os.environ["GITHUB_REPOSITORY"]
    run_id = os.environ["GITHUB_RUN_ID"]
    attempt = int(os.environ["GITHUB_RUN_ATTEMPT"])
    deadline = time.monotonic() + 30 * 60

    def get(path):
        return github_get(os.environ["GITHUB_API_URL"], os.environ["GH_TOKEN"],
                          path, deadline=deadline)

    wait_for_instrumentation(
        get,
        f"/repos/{repo}/actions/runs/{run_id}",
        run_id,
        attempt,
        required_names=required_names,
        deadline=deadline,
    )


if __name__ == "__main__":
    main()
