import http.client
import io
import json
import unittest
import urllib.error
from unittest.mock import Mock

from wait_standard_verification import (
    READY_STEP, github_get, one_verify_job, verify_state, wait_for_verify,
)

RUN = "/repos/test/repo/actions/runs/123"


def job(status="completed", conclusion="success", attempt=1, job_id=7,
        run_id=123, head_sha="abc", ready=True, ready_conclusion="success"):
    return dict(name="verify", id=job_id, status=status, conclusion=conclusion,
                run_id=run_id, head_sha=head_sha, run_attempt=attempt,
                steps=[dict(name=READY_STEP, status="completed", conclusion=ready_conclusion)]
                if ready else [])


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
    def test_readiness_and_final_success(self):
        active = job(status="in_progress", conclusion=None)
        self.assertEqual(verify_state(active, "inputs"), "success")
        self.assertEqual(verify_state(active, "complete"), "pending")
        self.assertEqual(verify_state(job(), "complete", "7"), "success")
        self.assertEqual(verify_state(job(status="in_progress", conclusion=None, ready=False), "inputs"), "pending")
        self.assertEqual(verify_state(None, "inputs"), "pending")

    def test_fail_closed(self):
        for conclusion in ("failure", "cancelled", "skipped", "timed_out", None):
            with self.subTest(conclusion=conclusion), self.assertRaises(RuntimeError):
                verify_state(job(conclusion=conclusion), "complete")
        for phase in ("inputs", "complete"):
            with self.assertRaises(RuntimeError):
                verify_state(job(ready=False), phase)
            with self.assertRaises(RuntimeError):
                verify_state(job(ready_conclusion="failure"), phase)
        with self.assertRaises(RuntimeError):
            verify_state(job(job_id=8), "complete", "7")

    def test_provenance_and_listing(self):
        for invalid in (job(run_id=999), job(head_sha="wrong"), job(attempt=2)):
            with self.assertRaises(RuntimeError):
                one_verify_job(listing(invalid), "123", "abc", 1)
        with self.assertRaises(RuntimeError):
            one_verify_job(listing(job(), job()), "123", "abc", 1)
        with self.assertRaises(RuntimeError):
            one_verify_job(dict(total_count=101, jobs=[job()]), "123", "abc", 1)
        with self.assertRaises(RuntimeError):
            one_verify_job(listing(job()), "123", "abc", 2)
        self.assertEqual(one_verify_job(listing(job()), "123", "abc", 2, allow_older=True)["id"], 7)
        for old in (job(conclusion="failure"), job(status="in_progress", conclusion=None),
                    job(conclusion="cancelled"), job(conclusion="skipped")):
            with self.subTest(old=old):
                self.assertIsNone(one_verify_job(listing(old), "123", "abc", 2, allow_older=True))
        with self.assertRaises(RuntimeError):
            one_verify_job(listing(job(run_id=999)), "123", "abc", 2, allow_older=True)

    def wait(self, get, phase="complete", attempt=1, expected_id=None, deadline=60):
        clock = Clock()
        return wait_for_verify(get, RUN, "123", attempt, phase,
                               expected_id=expected_id, deadline=deadline,
                               clock=clock.clock, sleep=clock.sleep)

    def test_current_attempt_waits_until_completed(self):
        get = Mock(side_effect=[run(), listing(job(status="in_progress", conclusion=None)),
                                run(), listing(job())])
        self.assertEqual(self.wait(get, expected_id="7"), 7)
        self.assertEqual(get.call_args_list[1].args[0], RUN + "/attempts/1/jobs?per_page=100")

    def test_partial_rerun_and_current_attempt_precedence(self):
        get = Mock(side_effect=[run(2), listing(), run(2), listing(), listing(job())])
        self.assertEqual(self.wait(get, attempt=2, expected_id="7"), 7)
        self.assertEqual([call.args[0] for call in get.call_args_list], [
            RUN, RUN + "/attempts/2/jobs?per_page=100",
            RUN, RUN + "/attempts/2/jobs?per_page=100",
            RUN + "/jobs?filter=latest&per_page=100",
        ])
        get = Mock(side_effect=[run(2), listing(job(attempt=2, job_id=8))])
        with self.assertRaisesRegex(RuntimeError, "changed"):
            self.wait(get, attempt=2, expected_id="7")

    def test_rerun_registration_window_prefers_new_verify(self):
        get = Mock(side_effect=[run(2), listing(), run(2), listing(job(attempt=2, job_id=8))])
        self.assertEqual(self.wait(get, phase="inputs", attempt=2), 8)
        self.assertEqual([call.args[0] for call in get.call_args_list], [
            RUN, RUN + "/attempts/2/jobs?per_page=100",
            RUN, RUN + "/attempts/2/jobs?per_page=100",
        ])

    def test_rerun_old_failure_is_pending_until_new_verify(self):
        get = Mock(side_effect=[
            run(2), listing(),
            run(2), listing(), listing(job(conclusion="failure")),
            run(2), listing(job(attempt=2, job_id=8)),
        ])
        self.assertEqual(self.wait(get, phase="inputs", attempt=2), 8)

    def test_rerun_old_failure_times_out_without_delivery(self):
        get = Mock(side_effect=[
            run(2), listing(),
            run(2), listing(), listing(job(conclusion="failure")),
            run(2), listing(), listing(job(conclusion="failure")),
        ])
        with self.assertRaisesRegex(RuntimeError, "Timed out"):
            self.wait(get, attempt=2)

    def test_rerun_current_failure_is_not_ignored(self):
        get = Mock(side_effect=[run(2), listing(job(attempt=2, conclusion="failure"))])
        with self.assertRaisesRegex(RuntimeError, "concluded failure"):
            self.wait(get, attempt=2)

    def test_attempt_change_completed_run_and_timeout(self):
        for info in (run(2), run(status="completed")):
            with self.assertRaises(RuntimeError):
                self.wait(Mock(return_value=info))
        get = Mock(side_effect=[run(), listing(), run(), listing(), run(), listing()])
        with self.assertRaisesRegex(RuntimeError, "Timed out"):
            self.wait(get)

    def test_api_retries_and_version_header(self):
        clock = Clock()
        opener = Mock(side_effect=[
            urllib.error.HTTPError("https://api.github.com", 503, "unavailable", {}, None),
            urllib.error.URLError("temporary network failure"),
            io.BytesIO(json.dumps({"ok": True}).encode()),
        ])
        self.assertEqual(github_get("https://api.github.com", "token", RUN, deadline=30,
                                    clock=clock.clock, sleep=clock.sleep, opener=opener), {"ok": True})
        self.assertEqual(clock.now, 3)
        self.assertEqual(opener.call_args.args[0].get_header("X-github-api-version"), "2022-11-28")

    def test_api_incomplete_read_and_invalid_json_retry(self):
        clock = Clock()
        opener = Mock(side_effect=[
            http.client.IncompleteRead(b'{"ok":'),
            io.BytesIO(b'{"ok":'),
            io.BytesIO(b'{"ok": true}'),
        ])
        self.assertEqual(github_get("https://api.github.com", "token", RUN, deadline=30,
                                    clock=clock.clock, sleep=clock.sleep, opener=opener), {"ok": True})
        self.assertEqual(opener.call_count, 3)
        self.assertEqual(clock.now, 3)

    def test_api_parse_retry_is_bounded(self):
        clock = Clock()
        opener = Mock(side_effect=json.JSONDecodeError("truncated", "", 0))
        with self.assertRaisesRegex(RuntimeError, "retries exhausted"):
            github_get("https://api.github.com", "token", RUN, deadline=60,
                       clock=clock.clock, sleep=clock.sleep, opener=opener)
        self.assertEqual(opener.call_count, 5)

    def test_api_missing_error_headers(self):
        clock = Clock()
        opener = Mock(side_effect=[
            urllib.error.HTTPError("https://api.github.com", 503, "unavailable", None, None),
            io.BytesIO(b'{"ok": true}'),
        ])
        self.assertEqual(github_get("https://api.github.com", "token", RUN, deadline=30,
                                    clock=clock.clock, sleep=clock.sleep, opener=opener), {"ok": True})
        self.assertEqual(opener.call_count, 2)
        denied = Mock(side_effect=urllib.error.HTTPError(
            "https://api.github.com", 403, "forbidden", None, None))
        with self.assertRaisesRegex(RuntimeError, "HTTP 403"):
            github_get("https://api.github.com", "token", RUN, deadline=30,
                       clock=clock.clock, sleep=clock.sleep, opener=denied)
        self.assertEqual(denied.call_count, 1)

    def test_api_nontransient_and_deadline(self):
        clock = Clock()
        denied = Mock(side_effect=urllib.error.HTTPError("https://api.github.com", 403, "forbidden", {}, None))
        with self.assertRaisesRegex(RuntimeError, "HTTP 403"):
            github_get("https://api.github.com", "token", RUN, deadline=30,
                       clock=clock.clock, sleep=clock.sleep, opener=denied)
        self.assertEqual(denied.call_count, 1)
        limited = Mock(side_effect=urllib.error.HTTPError("https://api.github.com", 429, "limit",
                                                          {"Retry-After": "60"}, None))
        with self.assertRaisesRegex(RuntimeError, "deadline"):
            github_get("https://api.github.com", "token", RUN, deadline=30,
                       clock=clock.clock, sleep=clock.sleep, opener=limited)


if __name__ == "__main__":
    unittest.main()
