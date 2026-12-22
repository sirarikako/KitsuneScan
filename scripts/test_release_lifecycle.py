import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import private_release as publisher
import release_lifecycle as life
from test_private_release import FakeGitHub, delivery


class LifecycleTest(unittest.TestCase):
    repo = "owner/source"
    sha = "a" * 40

    def pr(self, n, state="open", repo=None, sha=None):
        return {"number": n, "state": state, "head": {
            "repo": {"full_name": repo or self.repo},
            "ref": "feature/one", "sha": sha or self.sha}}

    def test_isolation_and_main(self):
        self.assertEqual(life.channel_for_ref("refs/pull/1/merge"), "pr-1")
        self.assertEqual(life.channel_for_ref("refs/pull/2/merge"), "pr-2")
        self.assertEqual(life.channel_for_ref("refs/heads/main"), "main")
        with self.assertRaises(life.LifecycleError):
            life.channel_for_ref("refs/heads/feature")

    def test_dispatch_and_fork(self):
        args = ({}, "workflow_dispatch", self.repo, "refs/heads/feature/one")
        self.assertEqual(life.resolve(*args, lambda _: [self.pr(7)]), "refs/pull/7/merge")
        self.assertEqual(life.resolve(*args, lambda _: []), "")
        with self.assertRaises(RuntimeError):
            life.resolve(*args, lambda _: [self.pr(7), self.pr(8)])
        self.assertEqual(life.resolve({"pull_request": self.pr(7, repo="fork/source")},
                         "pull_request", self.repo, "refs/pull/7/merge", lambda _: []), "")

    def test_current_rejects_closed_and_superseded_pr(self):
        ref = "refs/pull/7/merge"
        self.assertTrue(life.current(ref, self.repo, self.sha, lambda _: self.pr(7)))
        self.assertFalse(life.current(ref, self.repo, self.sha, lambda _: self.pr(7, state="closed")))
        self.assertFalse(life.current(ref, self.repo, self.sha, lambda _: self.pr(7, sha="b" * 40)))


class RetentionTest(unittest.TestCase):
    prefix = "app-qnn"
    source = life.PRODUCTS[prefix][0]
    now = life.timestamp("2026-12-12T00:00:00Z")
    merge = "b" * 40

    def setUp(self):
        self.github = FakeGitHub()
        stage = tempfile.TemporaryDirectory()
        self.addCleanup(stage.cleanup)
        self.apk = Path(stage.name) / "apk"
        self.apk.write_bytes(b"apk")
        self.pr = {
            "state": "closed", "merged": True, "merged_at": "2026-12-11T01:00:00Z",
            "merge_commit_sha": self.merge, "closed_at": "2026-12-11T01:00:00Z",
            "head": {"sha": "f" * 40, "repo": {"full_name": self.source}},
        }

    def publish(self, **kwargs):
        info = delivery(**kwargs)
        self.github.tip = info["sha"]
        publisher.publish_private_release(
            **info, release_apk=self.apk, debug_apk=self.apk, runner=self.github,
            env=dict(PRIVATE_RELEASE_REPO=life.TARGET, PRIVATE_RELEASE_TOKEN="private", SOURCE_TOKEN="source"),
        )
        return self.github.releases[-1]

    def decisions(self, contains=lambda base, head: False):
        return {r["tag_name"]: decision for r, decision, _ in life.plan(
            self.github.releases, self.prefix, lambda _: self.pr, contains, self.now,
        )}

    def test_merged_pr_before_during_or_after_failed_or_skipped_main(self):
        self.publish(channel="pr-1")
        for outcome in ("not started", "building", "failed", "cancelled", "success without APK"):
            with self.subTest(outcome=outcome):
                self.assertEqual(self.decisions()["app-qnn-pr-1-vc10"], "hold")
        self.github.fail_asset = "sha256.txt"
        with self.assertRaises(life.LifecycleError):
            self.publish(code=12, sha=self.merge)
        self.assertEqual(self.decisions()["app-qnn-pr-1-vc10"], "hold")

    def test_pr_uses_github_merge_result_for_merge_squash_and_rebase(self):
        self.publish(channel="pr-1")
        main = self.publish(code=15, sha="c" * 40)
        for method in ("merge", "squash", "rebase"):
            with self.subTest(method=method):
                probe = Mock(return_value=True)
                self.assertEqual(self.decisions(probe)["app-qnn-pr-1-vc10"], "delete")
                probe.assert_called_once_with(self.merge, "c" * 40)
        self.assertEqual(self.decisions()["app-qnn-pr-1-vc10"], "hold")
        main["assets"][0]["digest"] = None
        self.assertEqual(self.decisions(lambda *_: True)["app-qnn-pr-1-vc10"], "hold")

    def test_open_parallel_prs_and_closed_grace_and_reopen(self):
        self.publish(channel="pr-1")
        self.publish(channel="pr-1", code=11)
        self.publish(channel="pr-2")
        self.pr["state"] = "open"
        self.assertEqual(self.decisions(), {"app-qnn-pr-1-vc10": "delete", "app-qnn-pr-1-vc11": "keep",
                                            "app-qnn-pr-2-vc10": "keep"})
        self.pr.update(state="closed", merged=False, merged_at=None)
        self.assertEqual(set(self.decisions().values()), {"hold"})
        self.pr["closed_at"] = "2026-12-11T00:00:00Z"
        self.assertEqual(set(self.decisions().values()), {"delete"})
        self.pr["state"] = "open"
        self.assertEqual(self.decisions()["app-qnn-pr-2-vc10"], "keep")

    def test_two_main_descendants_and_fixed_link_and_product_isolation(self):
        for code in (10, 11, 12):
            self.publish(code=code)
        self.publish(prefix="lab-qnn")
        self.github.releases.extend([
            {"tag_name": "app-qnn-main", "body": (
                f"- Source repository: `{self.source}`\n"
                f"- Source commit SHA (PR HEAD / ref): `{'a' * 40}`\nversionCode `9`"
            )},
            {"tag_name": "app-qnn-main-vc1-extra"},
        ])
        self.assertEqual(self.decisions(lambda *_: True), {
            "app-qnn-main-vc10": "delete", "app-qnn-main-vc11": "keep",
            "app-qnn-main-vc12": "keep", "app-qnn-main": "hold",
        })
        self.assertEqual(self.decisions()["app-qnn-main-vc10"], "hold")

    def test_dry_run_and_concurrent_state_change(self):
        self.publish(channel="pr-1")
        self.publish(code=11, sha=self.merge)
        with patch.object(life, "checked_private", return_value=(life.TARGET, "token")), \
             patch.object(life, "releases", return_value=self.github.releases), \
             patch.object(life, "api", return_value=self.pr) as request:
            life.sweep(self.prefix, self.source, "source", dry_run=True)
            self.assertTrue(all(call.kwargs.get("method", "GET") == "GET" for call in request.call_args_list))
            request.reset_mock()
            request.side_effect = [self.pr, dict(self.pr, state="open")]
            life.sweep(self.prefix, self.source, "source", dry_run=False, channel="pr-1")
            self.assertTrue(all(call.kwargs.get("method", "GET") == "GET" for call in request.call_args_list))

    def test_draft_age_uses_staging_time_and_finished_run(self):
        self.github.fail_publish = True
        with self.assertRaises(life.LifecycleError):
            self.publish(channel="pr-1")
        draft = self.github.releases[0]
        draft["created_at"] = "2026-12-06T00:00:00Z"
        header = draft["body"].split(life.MANIFEST)[0]
        metadata = life.manifest(draft)

        def decision(staged_at, finished):
            metadata["staged_at"] = staged_at
            draft["body"] = header + life.MANIFEST + json.dumps(metadata) + "\n-->"
            return next(life.plan(self.github.releases, self.prefix, lambda _: self.pr,
                                  lambda *_: False, self.now, lambda _: finished))[1]

        self.assertEqual(decision(None, True), "hold")
        self.assertEqual(decision("0001-01-01T00:00:00+09:00", True), "hold")
        self.assertEqual(decision("2026-12-11T23:00:00Z", True), "hold")
        self.assertEqual(decision("2026-12-11T00:00:00Z", False), "hold")
        self.assertEqual(decision("2026-12-11T00:00:00Z", True), "delete")

    def test_persistent_api_failure_aborts_without_delete(self):
        self.publish(channel="pr-1")
        with patch.object(life, "checked_private", return_value=(life.TARGET, "token")), \
             patch.object(life, "releases", return_value=self.github.releases), \
             patch.object(life, "api", side_effect=life.LifecycleError("API unavailable")) as request:
            with self.assertRaises(life.LifecycleError):
                life.sweep(self.prefix, self.source, "source", dry_run=False, channel="pr-1")
            self.assertEqual(request.call_count, 1)
            self.assertNotIn("method", request.call_args.kwargs)

    def test_retry_503_then_succeed(self):
        error = subprocess.CompletedProcess([], 1, "", "HTTP 503")
        ok = subprocess.CompletedProcess([], 0, "HTTP/2.0 200 OK\n\n{}", "")
        with patch.object(life.time, "sleep") as sleep:
            runner = Mock(side_effect=[error, ok])
            self.assertEqual(life.api("repos/example", "token", runner=runner), {})
            sleep.assert_called_once_with(2)


if __name__ == "__main__":
    unittest.main()
