import json
from pathlib import Path
import subprocess
import tempfile
import unittest

import private_release as publisher
import release_lifecycle as life


def delivery(prefix="app-qnn", channel="main", code=10, sha="a" * 40):
    source, _, assets = life.PRODUCTS[prefix]
    return dict(tag_prefix=prefix, asset_prefix=assets, source_repo=source,
                ref="refs/heads/main" if channel == "main" else f"refs/pull/{channel[3:]}/merge",
                version_code=str(code), version_name="1.0", sha=sha, build_sha=sha,
                signing_mode="fixed", run_url=f"https://github.com/{source}/actions/runs/42",
                built_at="2026-12-11T00:08:30Z")


class FakeGitHub:
    def __init__(self):
        self.releases = []
        self.calls = []
        self.fail_asset = ""
        self.fail_publish = False
        self.private = True
        self.tip = "a" * 40
        self.pr_state = "open"

    def __call__(self, cmd, env):
        method, path = cmd[3:5]
        self.calls.append((method, path))
        if "/pulls/" in path:
            repo = path.split("/pulls/")[0].removeprefix("repos/")
            row = {"state": self.pr_state, "head": {"sha": self.tip, "repo": {"full_name": repo}}}
        elif path.endswith("/git/ref/heads/main"):
            row = {"object": {"sha": self.tip}}
        elif "/git/ref/tags/" in path:
            return subprocess.CompletedProcess(cmd, 1, "", "HTTP 404")
        elif path.endswith("/releases?per_page=100"):
            row = [self.releases]
        elif path.endswith("/releases"):
            row = json.loads(Path(cmd[-1]).read_text())
            row.update(id=len(self.releases) + 1, assets=[], created_at="2026-12-11T00:00:00Z")
            row["upload_url"] = f"https://uploads.github.com/{path}/{row['id']}/assets{{?name,label}}"
            self.releases.append(row)
        elif path.startswith("https://uploads.github.com/"):
            name = path.split("name=")[1]
            if name.endswith(self.fail_asset) and self.fail_asset:
                return subprocess.CompletedProcess(cmd, 1, "", "HTTP 503")
            release_id = int(path.split("/releases/")[1].split("/")[0])
            meta = publisher.asset_metadata(Path(cmd[-1]))
            row = dict(name=name, size=meta["size"], state="uploaded", digest="sha256:" + meta["sha256"])
            self.releases[release_id - 1]["assets"].append(row)
        elif "/releases/" in path:
            row = self.releases[int(path.rsplit("/", 1)[1]) - 1]
            if method == "PATCH":
                if self.fail_publish:
                    return subprocess.CompletedProcess(cmd, 1, "", "HTTP 503")
                row.update(json.loads(Path(cmd[-1]).read_text()))
                row["published_at"] = "2026-12-11T00:09:00Z"
        elif "/compare/" in path:
            row = {"status": "ahead", "merge_base_commit": {"sha": path.split("/compare/")[1].split("...")[0]}}
        else:
            row = {"private": self.private}
        return subprocess.CompletedProcess(cmd, 0, json.dumps(row), "")


class PublisherTest(unittest.TestCase):
    def setUp(self):
        stage = tempfile.TemporaryDirectory()
        self.addCleanup(stage.cleanup)
        self.release = Path(stage.name) / "release.apk"
        self.debug = Path(stage.name) / "debug.apk"
        self.release.write_bytes(b"release")
        self.debug.write_bytes(b"debug")
        self.github = FakeGitHub()
        self.env = dict(PRIVATE_RELEASE_TOKEN="private", PRIVATE_RELEASE_REPO=life.TARGET, SOURCE_TOKEN="source")

    def publish(self, **kwargs):
        release_info = delivery(**kwargs)
        return publisher.publish_private_release(
            **release_info, release_apk=self.release, debug_apk=self.debug, env=self.env, runner=self.github,
        )

    def test_main_and_parallel_prs_have_independent_tags(self):
        for prefix, channel in (("app-qnn", "main"), ("app-qnn", "pr-1"), ("app-qnn", "pr-2"),
                                ("lab-qnn", "main"), ("lab-qnn", "pr-1")):
            with self.subTest(prefix=prefix, channel=channel):
                self.assertTrue(self.publish(prefix=prefix, channel=channel))
                row = self.github.releases[-1]
                self.assertEqual(row["tag_name"], f"{prefix}-{channel}-vc10")
                self.assertTrue(life.complete(row, prefix))
                self.assertEqual(row["prerelease"], channel != "main")
                self.assertEqual(row["make_latest"], "false")
                self.assertIn("2026-12-11 08:08 UTC+8", row["name"])

    def test_title_rolls_over_at_beijing_midnight_and_previous_title_is_valid(self):
        product = life.PRODUCTS["app-qnn"][1]
        self.assertTrue(life.release_title(
            product, "main", 10, "a" * 40, life.timestamp("2026-12-10T16:00:00Z"),
        ).endswith("2026-12-11 00:00 UTC+8"))
        self.publish()
        row = self.github.releases[0]
        row["name"] = f"{product} | main | vc10 | aaaaaaa | 2026-12-11 00:08 UTC"
        self.assertTrue(life.complete(row, "app-qnn"))
        row["name"] = f"{product} | main | vc10 | aaaaaaa | 2026-12-11 08:08 北京时间 (UTC+8)"
        self.assertTrue(life.complete(row, "app-qnn"))

    def test_identical_repeat_is_read_only_and_content_conflict_is_rejected(self):
        self.publish()
        self.github.calls.clear()
        self.assertTrue(self.publish())
        self.release.write_bytes(b"different")
        with self.assertRaisesRegex(life.LifecycleError, "conflict"):
            self.publish()
        self.assertTrue(all(method == "GET" for method, _ in self.github.calls))

    def test_older_task_cannot_publish_after_newer_task(self):
        self.publish(code=12)
        with self.assertRaisesRegex(life.LifecycleError, "Stale"):
            self.publish(code=11)
        self.assertEqual(len(self.github.releases), 1)

    def test_failed_upload_preserves_prior_release_and_draft_resumes(self):
        for channel in ("main", "pr-1"):
            with self.subTest(channel=channel):
                self.publish(channel=channel)
                old = self.github.releases[-1].copy()
                self.github.fail_asset = "-sha256.txt"
                with self.assertRaisesRegex(life.LifecycleError, "503"):
                    self.publish(channel=channel, code=11)
                self.assertEqual(self.github.releases[-2], old)
                self.assertTrue(self.github.releases[-1]["draft"])
                self.assertEqual(len(self.github.releases[-1]["assets"]), 2)
                self.github.fail_asset = ""
                self.assertTrue(self.publish(channel=channel, code=11))
                self.assertTrue(life.complete(self.github.releases[-1], "app-qnn"))

    def test_interrupted_publication_retry_and_closed_pr(self):
        self.github.fail_publish = True
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self.publish(channel="pr-1")
        self.assertTrue(self.github.releases[0]["draft"])
        self.assertEqual(len(self.github.releases[0]["assets"]), 3)
        self.github.fail_publish = False
        self.github.pr_state = "closed"
        with self.assertRaisesRegex(life.LifecycleError, "superseded"):
            self.publish(channel="pr-1")
        self.github.pr_state = "open"
        self.assertTrue(self.publish(channel="pr-1"))

    def test_nonprivate_wrong_target_and_ephemeral_never_write(self):
        self.github.private = False
        with self.assertRaisesRegex(life.LifecycleError, "not private"):
            self.publish()
        self.env["PRIVATE_RELEASE_REPO"] = "owner/other"
        with self.assertRaisesRegex(life.LifecycleError, "owner repository"):
            self.publish()
        self.env["PRIVATE_RELEASE_REPO"] = life.TARGET
        info = delivery()
        info["signing_mode"] = "ephemeral"
        with self.assertRaisesRegex(life.LifecycleError, "fixed signing"):
            publisher.publish_private_release(**info, release_apk=self.release, debug_apk=self.debug,
                                                env=self.env, runner=self.github)
        self.assertTrue(all(method == "GET" for method, _ in self.github.calls))


if __name__ == "__main__":
    unittest.main()
