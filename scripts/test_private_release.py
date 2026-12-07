import json
from pathlib import Path
import subprocess
import tempfile
import unittest

import private_release as pr


class FakeRunner:
    def __init__(
        self,
        *,
        is_private=True,
        release_exists=False,
        existing_name="KitsuneScan QNN (pr-23 · v0.1.0-dev+b94.aaaaaaa · vc941)",
        existing_body="- Version: `0.1.0-dev+b94.aaaaaaa` (versionCode `941`)",
        fail_create=False,
    ):
        self.is_private = is_private
        self.release_exists = release_exists
        self.existing_name = existing_name
        self.existing_body = existing_body
        self.fail_create = fail_create
        self.calls = []
        self.captured_notes = ""
        self.captured_checksums = ""

    def __call__(self, cmd, env):
        self.calls.append((list(cmd), dict(env)))
        for idx, arg in enumerate(cmd):
            if arg == "--notes-file" and idx + 1 < len(cmd):
                self.captured_notes = Path(cmd[idx + 1]).read_text(encoding="utf-8")
            if arg.endswith("-sha256.txt") and Path(arg).is_file():
                self.captured_checksums = Path(arg).read_text(encoding="utf-8")
        if cmd[:2] == ["gh", "api"]:
            return subprocess.CompletedProcess(
                cmd, 0, stdout=json.dumps({"private": self.is_private}), stderr=""
            )
        if cmd[:3] == ["gh", "release", "view"]:
            if self.release_exists:
                payload = {
                    "tagName": "app-qnn-pr-23",
                    "name": self.existing_name,
                    "body": self.existing_body,
                }
                return subprocess.CompletedProcess(cmd, 0, stdout=json.dumps(payload), stderr="")
            return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="release not found")
        if cmd[:3] == ["gh", "release", "create"] and self.fail_create:
            return subprocess.CompletedProcess(
                cmd,
                1,
                stdout="",
                stderr="HTTP 422: Repository is empty for owner/secret-builds with tok_secret_123",
            )
        return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")


class PrivateReleaseTest(unittest.TestCase):
    def test_pr_channel_isolation_and_rejects_branch(self):
        self.assertEqual(pr.resolve_release_target("app-qnn", "refs/pull/1/merge")[0], "app-qnn-pr-1")
        self.assertEqual(pr.resolve_release_target("app-qnn", "refs/pull/2/merge")[0], "app-qnn-pr-2")
        with self.assertRaises(ValueError):
            pr.resolve_release_target("app-qnn", "refs/heads/feature")

    def _make_apks(self, root: Path):
        rel = root / "KitsuneScan-qnn-release.apk"
        dbg = root / "KitsuneScan-qnn-debug.apk"
        rel.write_bytes(b"fake-release-apk-bytes")
        dbg.write_bytes(b"fake-debug-apk-bytes")
        return rel, dbg

    def test_skips_when_secrets_missing_and_optional(self):
        with tempfile.TemporaryDirectory() as tmp:
            rel, dbg = self._make_apks(Path(tmp))
            runner = FakeRunner()
            uploaded = pr.publish_private_release(
                release_apk=rel,
                debug_apk=dbg,
                tag_prefix="app-qnn",
                asset_prefix="kitsunescan-qnn",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/heads/main",
                sha="a" * 40,
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/1",
                signing_mode="fixed",
                env={},
                runner=runner,
            )
            self.assertFalse(uploaded)
            self.assertEqual(runner.calls, [])

    def test_fails_when_delivery_required_and_secrets_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            rel, dbg = self._make_apks(Path(tmp))
            runner = FakeRunner()
            with self.assertRaisesRegex(ValueError, "delivery is required"):
                pr.publish_private_release(
                    release_apk=rel,
                    debug_apk=dbg,
                    tag_prefix="app-qnn",
                    asset_prefix="kitsunescan-qnn",
                    source_repo="sirarikako/KitsuneScan",
                    ref="refs/heads/main",
                    sha="a" * 40,
                    run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/1",
                    signing_mode="fixed",
                    version_code="941",
                    require_delivery=True,
                    env={},
                    runner=runner,
                )
            self.assertEqual(runner.calls, [])

    def test_refuses_ephemeral_signing_when_fixed_signing_required(self):
        with tempfile.TemporaryDirectory() as tmp:
            rel, dbg = self._make_apks(Path(tmp))
            runner = FakeRunner()
            with self.assertRaisesRegex(ValueError, "fixed signing is required"):
                pr.publish_private_release(
                    release_apk=rel,
                    debug_apk=dbg,
                    tag_prefix="app-qnn",
                    asset_prefix="kitsunescan-qnn",
                    source_repo="sirarikako/KitsuneScan",
                    ref="refs/pull/23/merge",
                    sha="a" * 40,
                    run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/1",
                    signing_mode="ephemeral",
                    version_code="941",
                    require_delivery=True,
                    require_fixed_signing=True,
                    env={
                        "PRIVATE_RELEASE_TOKEN": "tok_secret_123",
                        "PRIVATE_RELEASE_REPO": "owner/secret-builds",
                    },
                    runner=runner,
                )
            self.assertEqual(runner.calls, [])

    def test_refuses_public_target_repo(self):
        with tempfile.TemporaryDirectory() as tmp:
            rel, dbg = self._make_apks(Path(tmp))
            runner = FakeRunner(is_private=False)
            with self.assertRaisesRegex(RuntimeError, "not private"):
                pr.publish_private_release(
                    release_apk=rel,
                    debug_apk=dbg,
                    tag_prefix="app-qnn",
                    asset_prefix="kitsunescan-qnn",
                    source_repo="sirarikako/KitsuneScan",
                    ref="refs/heads/main",
                    sha="b" * 40,
                    run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/2",
                    signing_mode="fixed",
                    version_code="941",
                    env={
                        "PRIVATE_RELEASE_TOKEN": "tok_secret_123",
                        "PRIVATE_RELEASE_REPO": "owner/secret-builds",
                        "GITHUB_TOKEN": "public_token_should_be_stripped",
                    },
                    runner=runner,
                )
            self.assertEqual(len(runner.calls), 1)
            self.assertNotIn("GITHUB_TOKEN", runner.calls[0][1])

    def test_creates_main_release_and_updates_pr_release_in_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            rel, dbg = self._make_apks(Path(tmp))
            runner_create = FakeRunner(is_private=True, release_exists=False)
            pr.publish_private_release(
                release_apk=rel,
                debug_apk=dbg,
                tag_prefix="app-qnn",
                asset_prefix="kitsunescan-qnn",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/heads/main",
                sha="c" * 40,
                build_sha="c" * 40,
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/3",
                signing_mode="fixed",
                version_name="0.1.0-dev+b95.ccccccc",
                version_code="951",
                require_delivery=True,
                require_fixed_signing=True,
                env={
                    "PRIVATE_RELEASE_TOKEN": "tok_secret_123",
                    "PRIVATE_RELEASE_REPO": "owner/secret-builds",
                },
                runner=runner_create,
            )
            self.assertIn("app-qnn-main", runner_create.calls[2][0])
            self.assertIn("--latest", runner_create.calls[2][0])
            self.assertIn("KitsuneScan QNN (main · v0.1.0-dev+b95.ccccccc · vc951)", runner_create.calls[2][0])

            runner_update = FakeRunner(is_private=True, release_exists=True)
            pr.publish_private_release(
                release_apk=rel,
                debug_apk=dbg,
                tag_prefix="app-qnn",
                asset_prefix="kitsunescan-qnn",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/pull/23/merge",
                source_ref="PR #23 (refs/heads/feat/qnn)",
                sha="d" * 40,
                build_sha="9" * 40,
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/4",
                signing_mode="fixed",
                version_name="0.1.0-dev+b95.ddddddd",
                version_code="951",
                require_delivery=True,
                require_fixed_signing=True,
                env={
                    "PRIVATE_RELEASE_TOKEN": "tok_secret_123",
                    "PRIVATE_RELEASE_REPO": "owner/secret-builds",
                },
                runner=runner_update,
            )
            self.assertEqual(
                [c[0][:3] for c in runner_update.calls],
                [
                    ["gh", "api", "repos/owner/secret-builds"],
                    ["gh", "release", "view"],
                    ["gh", "release", "upload"],
                    ["gh", "release", "edit"],
                ],
            )
            self.assertIn(f"`{'d' * 40}`", runner_update.captured_notes)
            self.assertIn(f"`{'9' * 40}`", runner_update.captured_notes)

    def test_refuses_downgrade_or_equal_version_code(self):
        for incoming in ("931", "941"):
            with self.subTest(incoming=incoming):
                with tempfile.TemporaryDirectory() as tmp:
                    rel, dbg = self._make_apks(Path(tmp))
                    runner = FakeRunner(is_private=True, release_exists=True)
                    with self.assertRaisesRegex(RuntimeError, "not newer than existing versionCode 941"):
                        pr.publish_private_release(
                            release_apk=rel,
                            debug_apk=dbg,
                            tag_prefix="app-qnn",
                            asset_prefix="kitsunescan-qnn",
                            source_repo="sirarikako/KitsuneScan",
                            ref="refs/pull/23/merge",
                            sha="d" * 40,
                            run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/4",
                            signing_mode="fixed",
                            version_name="0.1.0-dev+b93.ddddddd",
                            version_code=incoming,
                            require_delivery=True,
                            require_fixed_signing=True,
                            env={
                                "PRIVATE_RELEASE_TOKEN": "tok_secret_123",
                                "PRIVATE_RELEASE_REPO": "owner/secret-builds",
                            },
                            runner=runner,
                        )
                    self.assertEqual(len(runner.calls), 2)

    def test_redacts_secrets_in_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            rel, dbg = self._make_apks(Path(tmp))
            runner = FakeRunner(is_private=True, release_exists=False, fail_create=True)
            with self.assertRaises(RuntimeError) as ctx:
                pr.publish_private_release(
                    release_apk=rel,
                    debug_apk=dbg,
                    tag_prefix="app-qnn",
                    asset_prefix="kitsunescan-qnn",
                    source_repo="sirarikako/KitsuneScan",
                    ref="refs/heads/main",
                    sha="e" * 40,
                    run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/5",
                    signing_mode="fixed",
                    version_code="951",
                    env={
                        "PRIVATE_RELEASE_TOKEN": "tok_secret_123",
                        "PRIVATE_RELEASE_REPO": "owner/secret-builds",
                    },
                    runner=runner,
                )
            msg = str(ctx.exception)
            self.assertNotIn("tok_secret_123", msg)
            self.assertNotIn("secret-builds", msg)


if __name__ == "__main__":
    unittest.main()
