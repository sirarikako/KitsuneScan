import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch
import release_lifecycle as life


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

    def test_cleanup_owns_only_exact_temporary_channels(self):
        self.assertEqual(life.managed_channels("app-qnn", [
            "app-qnn-main", "app-qnn-dev", "app-qnn-pr-7", "lab-qnn-pr-7",
            "app-qnn-pr-7-extra", "app-qnn-pr-7"]), ["dev", "pr-7"])

    @patch.object(life, "checked_private", return_value=("owner/private", "secret"))
    @patch.object(life, "api")
    def test_delete_and_reopen(self, api, private):
        api.return_value = {"state": "open"}
        life.delete_channel("app-qnn", "pr-7", self.repo, "source")
        private.assert_not_called()
        api.reset_mock()
        api.side_effect = [{"state": "closed"}, {"id": 8}, None, {"ref": "refs/tags/app-qnn-pr-7"}, None]
        life.delete_channel("app-qnn", "pr-7", self.repo, "source")
        self.assertEqual(api.call_args_list[-1].args[0], "repos/owner/private/git/refs/tags/app-qnn-pr-7")
        self.assertEqual(api.call_args_list[-1].kwargs["method"], "DELETE")
        api.reset_mock()
        api.side_effect = [{"state": "closed"}, None, None]
        life.delete_channel("app-qnn", "pr-7", self.repo, "source")
        self.assertEqual(api.call_count, 3)
        with self.assertRaises(life.LifecycleError):
            life.delete_channel("app-qnn", "main", self.repo, "source")


    @patch.object(life.subprocess, "run")
    def test_api_missing_and_other_errors(self, run):
        run.return_value = subprocess.CompletedProcess([], 1, "", "gh: Not Found (HTTP 404)")
        self.assertIsNone(life.api("private/path", "secret", missing_ok=True))
        with self.assertRaisesRegex(life.LifecycleError, "HTTP 404"):
            life.api("private/path", "secret")
        run.return_value = subprocess.CompletedProcess([], 1, "", "secret private/path (HTTP 403)")
        with self.assertRaisesRegex(life.LifecycleError, "HTTP 403") as err:
            life.api("private/path", "secret", missing_ok=True)
        self.assertNotIn("secret", str(err.exception))
        self.assertNotIn("private/path", str(err.exception))
        run.return_value = subprocess.CompletedProcess([], 0, '{"ok": true}', "")
        self.assertEqual(life.api("private/path", "secret"), {"ok": True})

    @patch.object(life, "checked_private", return_value=("owner/private", "secret"))
    @patch.object(life, "api")
    def test_discover_skips_unknown_pr_and_null_tag(self, api, private):
        api.side_effect = [
            [[{"tag_name": None}, {}, {"tag_name": "app-qnn-pr-1"},
              {"tag_name": "app-qnn-pr-2"}, {"tag_name": "lab-qnn-pr-3"},
              {"tag_name": "app-qnn-main"}]],
            [{"ref": "refs/tags/app-qnn-pr-3"}, {"ref": "refs/tags/app-qnn-dev"}],
            None, {"state": "closed"}, {"state": "open"},
        ]
        stderr = io.StringIO()
        with redirect_stderr(stderr):
            self.assertEqual(life.discover_channels("app-qnn", self.repo, "source"),
                             ["dev", "pr-2"])
        self.assertIn("PR #1", stderr.getvalue())
        self.assertTrue(api.call_args_list[2].kwargs["missing_ok"])

    @patch.object(life, "checked_private", return_value=("owner/private", "secret"))
    @patch.object(life, "api")
    def test_discover_matrix_limit(self, api, private):
        api.side_effect = [
            [[{"tag_name": f"app-qnn-pr-{n}"} for n in range(1, 260)]],
            [],
        ] + [{"state": "closed"}] * 259
        channels = life.discover_channels("app-qnn", self.repo, "source")
        self.assertEqual(len(channels), 256)

    @patch.object(life, "checked_private")
    @patch.object(life, "api", return_value=None)
    def test_delete_unknown_pr_never_accesses_private_repo(self, api, private):
        with redirect_stderr(io.StringIO()):
            life.delete_channel("app-qnn", "pr-7", self.repo, "source")
        private.assert_not_called()

    def test_diagnostic_is_readable_without_leaking_unexpected_errors(self):
        self.assertIn("Ambiguous dispatch", life.error_message(
            life.LifecycleError("Ambiguous dispatch: rerun the intended PR workflow")))
        self.assertNotIn("private-secret", life.error_message(ValueError("private-secret")))

    def test_resolve_cli_writes_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            event_path = Path(tmp) / "event.json"
            event_path.write_text(json.dumps({"pull_request": self.pr(7)}))
            output = Path(tmp) / "output"
            env = {"GITHUB_REPOSITORY": self.repo, "GITHUB_EVENT_PATH": str(event_path),
                   "GITHUB_EVENT_NAME": "pull_request", "GITHUB_REF": "refs/pull/7/merge",
                   "GITHUB_OUTPUT": str(output)}
            with patch.dict(os.environ, env), patch.object(sys, "argv", ["life", "resolve"]):
                life.main()
            self.assertEqual(output.read_text(), "ref=refs/pull/7/merge\nchannel=pr-7\n")

    @patch.object(life, "discover_channels", return_value=["pr-7"])
    def test_discover_cli_outputs_only_json(self, discover):
        stdout = io.StringIO()
        with patch.dict(os.environ, {"GITHUB_REPOSITORY": self.repo, "SOURCE_TOKEN": "source"}), \
                patch.object(sys, "argv", ["life", "discover", "--prefix", "app-qnn"]), \
                redirect_stdout(stdout):
            life.main()
        self.assertEqual(json.loads(stdout.getvalue()), ["pr-7"])
        discover.assert_called_once_with("app-qnn", self.repo, "source")

if __name__ == "__main__":
    unittest.main()
