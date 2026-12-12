import http.client
import io
import json
import unittest
import urllib.error
from unittest.mock import Mock

from wait_standard_verification import (
    QNN_PREREQUISITES,
    REQUIRED_INSTRUMENT_JOBS,
    find_required_job,
    github_get,
    jobs_state,
    wait_for_instrumentation,
)

RUN = "/repos/test/repo/actions/runs/123"
TWO_SHARDS = REQUIRED_INSTRUMENT_JOBS[:2]
SHARD_0, SHARD_1 = TWO_SHARDS


def job(name=SHARD_0, status="completed", conclusion="success", attempt=1, job_id=7,
        run_id=123, head_sha="abc"):
    return dict(name=name, id=job_id, status=status, conclusion=conclusion,
                run_id=run_id, head_sha=head_sha, run_attempt=attempt)


def listing(*jobs):
    return dict(total_count=len(jobs), jobs=list(jobs))


def run(attempt=1, status="in_progress"):
    return dict(id=123, run_attempt=attempt, head_sha="abc", status=status)


class Clock:
    def __init__(self):
        self.now = 0

    def clock(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class WaitStandardVerificationTest(unittest.TestCase):
    def test_jobs_state_success_pending_and_failures(self):
        def state(jobs):
            return jobs_state(jobs, TWO_SHARDS)

        self.assertEqual(
            state({SHARD_0: job(SHARD_0), SHARD_1: job(SHARD_1, job_id=8)}),
            "success",
        )
        self.assertEqual(
            state({SHARD_0: job(SHARD_0), SHARD_1: None}),
            "pending",
        )
        self.assertEqual(
            state({SHARD_0: job(SHARD_0), SHARD_1: job(SHARD_1, status="in_progress", conclusion=None)}),
            "pending",
        )
        for conclusion in ("failure", "cancelled", "skipped", "timed_out", None):
            with self.subTest(conclusion=conclusion), self.assertRaises(RuntimeError):
                state({SHARD_0: job(SHARD_0), SHARD_1: job(SHARD_1, conclusion=conclusion)})
        # Even while shard 0 is still pending, shard 1 failing must fail fast.
        with self.assertRaisesRegex(RuntimeError, "concluded failure"):
            state({SHARD_0: None, SHARD_1: job(SHARD_1, conclusion="failure")})

    def test_provenance_and_listing(self):
        for invalid in (job(run_id=999), job(head_sha="wrong"), job(attempt=2)):
            with self.assertRaises(RuntimeError):
                find_required_job(listing(invalid), SHARD_0, "123", "abc", 1)
        with self.assertRaises(RuntimeError):
            find_required_job(listing(job(), job()), SHARD_0, "123", "abc", 1)
        with self.assertRaises(RuntimeError):
            find_required_job(dict(total_count=101, jobs=[job()]), SHARD_0, "123", "abc", 1)
        with self.assertRaises(RuntimeError):
            find_required_job(listing(job()), SHARD_0, "123", "abc", 2)
        self.assertEqual(
            find_required_job(listing(job()), SHARD_0, "123", "abc", 2, allow_older=True)["id"],
            7,
        )
        for old in (
            job(conclusion="failure"),
            job(status="in_progress", conclusion=None),
            job(conclusion="cancelled"),
            job(conclusion="skipped"),
        ):
            with self.subTest(old=old):
                self.assertIsNone(find_required_job(listing(old), SHARD_0, "123", "abc", 2, allow_older=True))

    def wait(self, get, attempt=1, deadline=60, required_names=TWO_SHARDS):
        clock = Clock()
        return wait_for_instrumentation(
            get, RUN, "123", attempt, required_names=required_names,
            deadline=deadline, clock=clock.clock, sleep=clock.sleep,
        )

    def test_default_requires_every_shard(self):
        shards = {name: job(name, job_id=i + 10) for i, name in enumerate(REQUIRED_INSTRUMENT_JOBS)}
        self.assertEqual(jobs_state(shards), "success")
        del shards["instrument-standard (3)"]
        self.assertEqual(jobs_state(shards), "pending")

    def test_qnn_waits_for_standard_delivery_and_all_four_shards(self):
        shards = [job(f"instrument-standard ({i})", job_id=10 + i) for i in range(4)]
        signing = job("sign-and-verify", job_id=20)
        pending = dict(signing, status="in_progress", conclusion=None)
        get = Mock(side_effect=[
            run(), listing(*shards, pending),
            run(), listing(*shards, signing),
        ])
        resolved = self.wait(get, required_names=QNN_PREREQUISITES)
        self.assertEqual(resolved, {j["name"]: j["id"] for j in [*shards, signing]})
        self.assertEqual(get.call_count, 4)

    def test_qnn_does_not_accept_incomplete_or_unsuccessful_standard_jobs(self):
        jobs = [job(name, job_id=i + 10) for i, name in enumerate(QNN_PREREQUISITES)]
        for current in jobs:
            other = [j for j in jobs if j != current]
            with self.subTest(missing=current["name"]), self.assertRaisesRegex(RuntimeError, "Timed out"):
                self.wait(Mock(side_effect=[run(), listing(*other)]), deadline=15,
                          required_names=QNN_PREREQUISITES)
            for result in ("skipped", "cancelled", "failure", "timed_out"):
                with self.subTest(name=current["name"], result=result):
                    get = Mock(side_effect=[run(), listing(*other, dict(current, conclusion=result))])
                    with self.assertRaisesRegex(RuntimeError, f"concluded {result}"):
                        self.wait(get, required_names=QNN_PREREQUISITES)

    def test_current_attempt_waits_for_both_shards(self):
        get = Mock(side_effect=[
            run(), listing(job(SHARD_0, job_id=7), job(SHARD_1, status="in_progress", conclusion=None, job_id=8)),
            run(), listing(job(SHARD_0, job_id=7), job(SHARD_1, job_id=8)),
        ])
        self.assertEqual(self.wait(get), {SHARD_0: 7, SHARD_1: 8})
        self.assertEqual(get.call_args_list[1].args[0], RUN + "/attempts/1/jobs?per_page=100")

    def test_partial_rerun_retains_shard_0_after_grace_window(self):
        get = Mock(side_effect=[
            run(2), listing(job(SHARD_1, attempt=2, job_id=18)),
            run(2), listing(job(SHARD_1, attempt=2, job_id=18)),
            listing(job(SHARD_0, attempt=1, job_id=7), job(SHARD_1, attempt=2, job_id=18)),
        ])
        self.assertEqual(self.wait(get, attempt=2), {SHARD_0: 7, SHARD_1: 18})
        self.assertEqual([call.args[0] for call in get.call_args_list], [
            RUN, RUN + "/attempts/2/jobs?per_page=100",
            RUN, RUN + "/attempts/2/jobs?per_page=100",
            RUN + "/jobs?filter=latest&per_page=100",
        ])

    def test_rerun_old_failure_waits_for_replacement_or_times_out(self):
        get = Mock(side_effect=[
            run(2), listing(job(SHARD_1, attempt=2, job_id=18)),
            run(2), listing(job(SHARD_1, attempt=2, job_id=18)),
            listing(job(SHARD_0, attempt=1, conclusion="failure", job_id=7)),
            run(2), listing(job(SHARD_0, attempt=2, job_id=17), job(SHARD_1, attempt=2, job_id=18)),
        ])
        self.assertEqual(self.wait(get, attempt=2), {SHARD_0: 17, SHARD_1: 18})

    def test_attempt_change_completed_run_and_timeout(self):
        for info in (run(2), run(status="completed")):
            with self.assertRaises(RuntimeError):
                self.wait(Mock(return_value=info))
        get = Mock(side_effect=[run(), listing()] * 4)
        with self.assertRaisesRegex(RuntimeError, "Timed out"):
            self.wait(get, deadline=45)

    def test_api_retries_incomplete_read_invalid_json_and_missing_headers(self):
        clock = Clock()
        opener = Mock(side_effect=[
            urllib.error.HTTPError("https://api.github.com", 503, "unavailable", None, None),
            http.client.IncompleteRead(b'{"ok":'),
            io.BytesIO(b'{"ok":'),
            io.BytesIO(b'{"ok": true}'),
        ])
        self.assertEqual(
            github_get("https://api.github.com", "token", RUN, deadline=60,
                       clock=clock.clock, sleep=clock.sleep, opener=opener),
            {"ok": True},
        )
        self.assertEqual(opener.call_count, 4)
        self.assertEqual(opener.call_args.args[0].get_header("X-github-api-version"), "2022-11-28")

        denied = Mock(side_effect=urllib.error.HTTPError("https://api.github.com", 403, "forbidden", None, None))
        with self.assertRaisesRegex(RuntimeError, "HTTP 403"):
            github_get("https://api.github.com", "token", RUN, deadline=30,
                       clock=clock.clock, sleep=clock.sleep, opener=denied)
        self.assertEqual(denied.call_count, 1)


if __name__ == "__main__":
    unittest.main()
