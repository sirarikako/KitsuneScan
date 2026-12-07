import unittest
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
        with self.assertRaises(ValueError):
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
        with self.assertRaises(ValueError):
            life.delete_channel("app-qnn", "main", self.repo, "source")


if __name__ == "__main__":
    unittest.main()
