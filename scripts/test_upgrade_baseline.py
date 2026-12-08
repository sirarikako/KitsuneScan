import tempfile
import unittest
from pathlib import Path

from upgrade_baseline import (
    BaselineError,
    DEFAULT_REPO,
    REQUIRED_ARTIFACTS,
    REQUIRED_JOBS,
    SCHEMA_DB_DIR,
    SCHEMA_ROOT,
    WORKFLOW_PATH,
    git,
    resolve_baseline,
    verify_downloaded_artifacts,
)


class UpgradeBaselineTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        git(self.repo, "init", "-q", "-b", "main")
        git(self.repo, "config", "user.name", "Test")
        git(self.repo, "config", "user.email", "test@example.invalid")
        self.write(f"{SCHEMA_ROOT}/{SCHEMA_DB_DIR}/4.json", '{"formatVersion":1,"database":{"version":4}}\n')
        self.write("README.md", "base\n")
        self.main_v4 = self.commit("v4 baseline")
        self.write("README.md", "docs update\n")
        self.main_v4_docs = self.commit("docs on main")
        self.repo_meta = {"id": 1001, "full_name": DEFAULT_REPO}

    def write(self, rel: str, content: str):
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")

    def commit(self, msg: str) -> str:
        git(self.repo, "add", ".")
        git(self.repo, "commit", "-qm", msg)
        return git(self.repo, "rev-parse", "HEAD")

    def make_pr_merge(self, *, bump_schema: bool) -> str:
        git(self.repo, "checkout", "-qb", "feat/test", self.main_v4_docs)
        if bump_schema:
            self.write(f"{SCHEMA_ROOT}/{SCHEMA_DB_DIR}/5.json", '{"formatVersion":1,"database":{"version":5}}\n')
        else:
            self.write("app.txt", "no schema change\n")
        pr_head = self.commit("pr change")
        # Simulate GitHub refs/pull/N/merge commit where HEAD^1 = main and HEAD^2 = pr_head.
        git(self.repo, "checkout", "--detach", self.main_v4_docs)
        git(self.repo, "merge", "--no-ff", "-qm", "merge pr", pr_head)
        return git(self.repo, "rev-parse", "HEAD")

    def make_run(self, run_id: int, head_sha: str, run_number: int = 103, attempt: int = 1):
        return {
            "id": run_id,
            "run_number": run_number,
            "run_attempt": attempt,
            "head_sha": head_sha,
            "head_branch": "main",
            "event": "push",
            "path": WORKFLOW_PATH,
            "status": "completed",
            "conclusion": "success",
            "repository": self.repo_meta,
            "head_repository": self.repo_meta,
        }

    def make_api(self, runs, jobs_map, artifacts_map):
        runs_by_id = {str(r["id"]): r for r in runs}

        def api(path: str):
            if path.startswith("actions/workflows/android.yml/runs?"):
                return {"workflow_runs": runs}
            if path.startswith("actions/runs/"):
                rest = path[len("actions/runs/"):]
                if "/attempts/" in rest:
                    run_id = rest.split("/")[0]
                    return {"jobs": jobs_map.get(int(run_id), [])}
                if "/artifacts" in rest:
                    run_id = rest.split("/")[0]
                    return {"artifacts": artifacts_map.get(int(run_id), [])}
                return runs_by_id[rest]
            raise AssertionError(f"Unexpected API path: {path}")

        return api

    def ok_jobs(self, run_id: int, head_sha: str, attempt: int = 1):
        return [
            {
                "name": name,
                "status": "completed",
                "conclusion": "success",
                "run_id": run_id,
                "run_attempt": attempt,
                "head_sha": head_sha,
                "head_branch": "main",
            }
            for name in REQUIRED_JOBS
        ]

    def ok_artifacts(self, expired: bool = False):
        return [{"name": name, "expired": expired} for name in REQUIRED_ARTIFACTS]

    def test_skips_cross_version_when_no_schema_change(self):
        self.make_pr_merge(bump_schema=False)
        res = resolve_baseline(
            self.repo,
            repo=DEFAULT_REPO,
            event="pull_request",
            ref="refs/pull/28/merge",
            current_run_id=999,
            api=lambda _: (_ for _ in ()).throw(AssertionError("Should not call GitHub API")),
        )
        self.assertFalse(res["required"])
        self.assertEqual("no_schema_change", res["reason"])

    def test_auto_discovers_latest_eligible_main_run_across_doc_commit(self):
        self.make_pr_merge(bump_schema=True)
        # Newer run has expired artifacts; older eligible main v4 run is selected.
        runs = [
            self.make_run(200, self.main_v4_docs, run_number=104),
            self.make_run(100, self.main_v4, run_number=103),
        ]
        jobs_map = {
            200: self.ok_jobs(200, self.main_v4_docs),
            100: self.ok_jobs(100, self.main_v4),
        }
        artifacts_map = {
            200: self.ok_artifacts(expired=True),
            100: self.ok_artifacts(expired=False),
        }
        res = resolve_baseline(
            self.repo,
            repo=DEFAULT_REPO,
            event="pull_request",
            ref="refs/pull/27/merge",
            current_run_id=999,
            api=self.make_api(runs, jobs_map, artifacts_map),
        )
        self.assertTrue(res["required"])
        self.assertEqual("auto_room_schema_change", res["reason"])
        self.assertEqual(100, res["baseline_run_id"])
        self.assertEqual(self.main_v4, res["baseline_sha"])
        self.assertEqual(4, res["base_schema"])
        self.assertEqual(5, res["current_schema"])

    def test_auto_detects_schema_change_on_main_push(self):
        git(self.repo, "checkout", "-q", "main")
        self.write(f"{SCHEMA_ROOT}/{SCHEMA_DB_DIR}/5.json", '{"formatVersion":1,"database":{"version":5}}\n')
        new_main = self.commit("merge pr27 into main")
        runs = [
            self.make_run(300, new_main, run_number=105),
            self.make_run(100, self.main_v4, run_number=103),
        ]
        jobs_map = {
            300: self.ok_jobs(300, new_main),
            100: self.ok_jobs(100, self.main_v4),
        }
        artifacts_map = {
            300: self.ok_artifacts(expired=False),
            100: self.ok_artifacts(expired=False),
        }
        res = resolve_baseline(
            self.repo,
            repo=DEFAULT_REPO,
            event="push",
            ref="refs/heads/main",
            before=self.main_v4_docs,
            current_run_id=300,
            api=self.make_api(runs, jobs_map, artifacts_map),
        )
        self.assertTrue(res["required"])
        self.assertEqual(100, res["baseline_run_id"])
        self.assertEqual(self.main_v4, res["baseline_sha"])

    def test_fails_explicitly_when_no_eligible_baseline_found(self):
        self.make_pr_merge(bump_schema=True)
        runs = [self.make_run(100, self.main_v4, run_number=103)]
        jobs_map = {100: [self.ok_jobs(100, self.main_v4)[0]]}  # missing sign-and-verify
        artifacts_map = {100: self.ok_artifacts(expired=False)}
        with self.assertRaisesRegex(BaselineError, "no eligible successful main fixed-signature baseline run"):
            resolve_baseline(
                self.repo,
                repo=DEFAULT_REPO,
                event="pull_request",
                ref="refs/pull/27/merge",
                current_run_id=999,
                api=self.make_api(runs, jobs_map, artifacts_map),
            )

    def test_manual_override_works_as_backup_and_enforces_provenance(self):
        self.make_pr_merge(bump_schema=False)
        runs = [self.make_run(100, self.main_v4, run_number=103)]
        jobs_map = {100: self.ok_jobs(100, self.main_v4)}
        artifacts_map = {100: self.ok_artifacts(expired=False)}
        res = resolve_baseline(
            self.repo,
            repo=DEFAULT_REPO,
            event="pull_request",
            ref="refs/pull/28/merge",
            current_run_id=999,
            manual_run_id="100",
            api=self.make_api(runs, jobs_map, artifacts_map),
        )
        self.assertTrue(res["required"])
        self.assertEqual("manual_override", res["reason"])

        # Reject manual run with expired artifacts.
        artifacts_map[100] = self.ok_artifacts(expired=True)
        with self.assertRaisesRegex(BaselineError, "missing or expired baseline artifacts"):
            resolve_baseline(
                self.repo,
                repo=DEFAULT_REPO,
                event="pull_request",
                ref="refs/pull/28/merge",
                current_run_id=999,
                manual_run_id="100",
                api=self.make_api(runs, jobs_map, artifacts_map),
            )

    def test_verify_downloaded_artifacts_checks_schema_and_apk_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            old_dir = base / "old"
            cur_dir = base / "cur"
            (old_dir / SCHEMA_DB_DIR).mkdir(parents=True)
            (cur_dir / SCHEMA_DB_DIR).mkdir(parents=True)
            (old_dir / SCHEMA_DB_DIR / "4.json").write_text('{"formatVersion":1,"database":{"version":4}}\n', encoding="utf-8")
            (cur_dir / SCHEMA_DB_DIR / "4.json").write_text('{"formatVersion":1,"database":{"version":4}}\n', encoding="utf-8")
            (cur_dir / SCHEMA_DB_DIR / "5.json").write_text('{"formatVersion":1,"database":{"version":5}}\n', encoding="utf-8")

            sha7 = self.main_v4[:7]
            old_badging = f"package: name='com.kitsunescan' versionCode='1031' versionName='0.1.0-dev-standard+b103.{sha7}'\n"
            new_badging = "package: name='com.kitsunescan' versionCode='1101' versionName='0.1.0-dev-standard+b110.aaaaaaa'\n"
            test_badging = "package: name='com.kitsunescan.test' versionCode='' versionName=''\n"

            report = verify_downloaded_artifacts(
                self.repo,
                baseline_run_id=100,
                baseline_sha=self.main_v4,
                baseline_run_number=103,
                old_schema_dir=old_dir,
                current_schema_dir=cur_dir,
                old_apk_badging=old_badging,
                new_apk_badging=new_badging,
                old_test_apk_badging=test_badging,
            )
            self.assertIn("Room schema: 4 -> 5", report)

            # Tampered schema file must fail.
            (old_dir / SCHEMA_DB_DIR / "4.json").write_text('{"tampered":true}\n', encoding="utf-8")
            with self.assertRaisesRegex(BaselineError, "differs from"):
                verify_downloaded_artifacts(
                    self.repo,
                    baseline_run_id=100,
                    baseline_sha=self.main_v4,
                    baseline_run_number=103,
                    old_schema_dir=old_dir,
                    current_schema_dir=cur_dir,
                    old_apk_badging=old_badging,
                    new_apk_badging=new_badging,
                    old_test_apk_badging=test_badging,
                )

            # Wrong run number in baseline APK versionName must fail.
            (old_dir / SCHEMA_DB_DIR / "4.json").write_text('{"formatVersion":1,"database":{"version":4}}\n', encoding="utf-8")
            bad_apk = f"package: name='com.kitsunescan' versionCode='1031' versionName='0.1.0-dev-standard+b999.{sha7}'\n"
            with self.assertRaisesRegex(BaselineError, "does not match baseline run number"):
                verify_downloaded_artifacts(
                    self.repo,
                    baseline_run_id=100,
                    baseline_sha=self.main_v4,
                    baseline_run_number=103,
                    old_schema_dir=old_dir,
                    current_schema_dir=cur_dir,
                    old_apk_badging=bad_apk,
                    new_apk_badging=new_badging,
                    old_test_apk_badging=test_badging,
                )

    def test_sharded_baseline_requires_all_shards_when_present(self):
        self.make_pr_merge(bump_schema=True)
        runs = [self.make_run(100, self.main_v4, run_number=103)]
        shard_0 = {
            "name": "instrument-standard (0)",
            "status": "completed",
            "conclusion": "success",
            "run_id": 100,
            "run_attempt": 1,
            "head_sha": self.main_v4,
            "head_branch": "main",
        }
        shard_1_ok = dict(shard_0, name="instrument-standard (1)")
        shard_1_fail = dict(shard_1_ok, conclusion="failure")

        # Missing shard 1 fails closed when sharded workflow is detected.
        jobs_map = {100: self.ok_jobs(100, self.main_v4) + [shard_0]}
        artifacts_map = {100: self.ok_artifacts(expired=False)}
        with self.assertRaisesRegex(BaselineError, "no eligible successful main fixed-signature baseline run"):
            resolve_baseline(
                self.repo,
                repo=DEFAULT_REPO,
                event="pull_request",
                ref="refs/pull/40/merge",
                current_run_id=999,
                api=self.make_api(runs, jobs_map, artifacts_map),
            )

        # Failed shard 1 fails closed.
        jobs_map[100] = self.ok_jobs(100, self.main_v4) + [shard_0, shard_1_fail]
        with self.assertRaisesRegex(BaselineError, "no eligible successful main fixed-signature baseline run"):
            resolve_baseline(
                self.repo,
                repo=DEFAULT_REPO,
                event="pull_request",
                ref="refs/pull/40/merge",
                current_run_id=999,
                api=self.make_api(runs, jobs_map, artifacts_map),
            )

        # Both shards succeeded -> accepted.
        jobs_map[100] = self.ok_jobs(100, self.main_v4) + [shard_0, shard_1_ok]
        res = resolve_baseline(
            self.repo,
            repo=DEFAULT_REPO,
            event="pull_request",
            ref="refs/pull/40/merge",
            current_run_id=999,
            api=self.make_api(runs, jobs_map, artifacts_map),
        )
        self.assertTrue(res["required"])
        self.assertEqual(100, res["baseline_run_id"])


if __name__ == "__main__":
    unittest.main()
