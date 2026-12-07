import subprocess
import tempfile
import unittest
from pathlib import Path

from verify_engine import (
    CHECKOUT_PROOF_STEP, CHECKOUT_STEP, ENGINE_GRADLE, GateError, LAB, LAB_JOBS,
    MERGE_COMPAT_JOB, WORKFLOW_PATH, git, successful_lab_run, verify,
)

CANDIDATE = "b" * 40


class CandidateEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.repository = {"id": 42, "full_name": LAB}
        head = {"ref": "feature", "repo": self.repository, "sha": CANDIDATE}
        pull = {"number": 16, "head": head, "base": {"ref": "main", "repo": self.repository}}
        self.run = dict(id=99, run_attempt=3, head_sha=CANDIDATE, event="pull_request",
                        path=WORKFLOW_PATH, head_branch="feature", repository=self.repository,
                        head_repository=self.repository, pull_requests=[pull],
                        status="completed", conclusion="success")
        self.jobs = [
            dict(name=name, status="completed", conclusion="success", run_id=99, run_attempt=3,
                 head_sha=CANDIDATE, head_branch="feature",
                 steps=[dict(name=CHECKOUT_PROOF_STEP, conclusion="success")])
            for name in sorted(LAB_JOBS)
        ] + [
            dict(name=MERGE_COMPAT_JOB, status="completed", conclusion="success", run_id=99, run_attempt=3,
                 head_sha=CANDIDATE, head_branch="feature",
                 steps=[dict(name="Check PR merge tree against exact candidate head", conclusion="success")])
        ]
        self.commit_pulls = []

    def api(self, resource):
        if resource.startswith("actions/workflows/validate.yml/runs?"):
            self.assertIn(f"head_sha={CANDIDATE}", resource)
            return {"workflow_runs": [self.run]}
        if resource == f"commits/{CANDIDATE}/pulls?per_page=100":
            return self.commit_pulls
        self.assertEqual("actions/runs/99/attempts/3/jobs?per_page=100", resource)
        return {"jobs": self.jobs}

    def test_uses_exact_pull_request_with_all_jobs_and_merge_compat(self):
        run, pull, event = successful_lab_run(CANDIDATE, False, self.api)
        self.assertTrue(run.endswith("/99/attempts/3"))
        self.assertTrue(pull.endswith("/pull/16"))
        self.assertEqual("pull_request", event)

    def test_uses_exact_workflow_dispatch_backup_without_merge_compat(self):
        self.run["event"] = "workflow_dispatch"
        self.jobs = [job for job in self.jobs if job["name"] != MERGE_COMPAT_JOB]
        run, pull, event = successful_lab_run(CANDIDATE, False, self.api)
        self.assertTrue(run.endswith("/99/attempts/3"))
        self.assertTrue(pull.endswith("/pull/16"))
        self.assertEqual("workflow_dispatch", event)

    def test_rejects_pull_request_missing_or_failed_merge_compat(self):
        self.jobs[-1]["conclusion"] = "failure"
        with self.assertRaisesRegex(GateError, "exact checkout"):
            successful_lab_run(CANDIDATE, False, self.api)
        self.jobs.pop()
        with self.assertRaisesRegex(GateError, "exact checkout"):
            successful_lab_run(CANDIDATE, False, self.api)

    def test_rejects_wrong_sha_disallowed_event_or_fork(self):
        for change in (
            {"head_sha": "c" * 40},
            {"event": "push"},
            {"head_repository": {"id": 77, "full_name": "fork/Lab"}},
            {"path": ".github/workflows/other.yml"},
        ):
            with self.subTest(change=change):
                original = self.run.copy()
                self.run.update(change)
                with self.assertRaisesRegex(GateError, "exact checkout"):
                    successful_lab_run(CANDIDATE, False, self.api)
                self.run = original

    def test_rejects_skipped_required_job(self):
        self.jobs[0]["conclusion"] = "skipped"
        with self.assertRaisesRegex(GateError, "exact checkout"):
            successful_lab_run(CANDIDATE, False, self.api)

    def test_preserves_verified_candidate_after_pr_subsequent_commits_or_merge(self):
        # Live pull_requests head.sha moved to a newer commit on the same PR.
        self.run["pull_requests"][0]["head"]["sha"] = "d" * 40
        self.commit_pulls = [
            {
                "number": 16,
                "state": "open",
                "merged_at": None,
                "head": {"ref": "feature", "repo": self.repository, "sha": "d" * 40},
                "base": {"ref": "main", "repo": self.repository},
            }
        ]
        run, pull, event = successful_lab_run(CANDIDATE, False, self.api)
        self.assertTrue(run.endswith("/99/attempts/3"))
        self.assertTrue(pull.endswith("/pull/16"))
        self.assertEqual("pull_request", event)

        # Merged PR clears run.pull_requests; commits/{sha}/pulls still associates the merged PR.
        self.run["pull_requests"] = []
        self.commit_pulls[0]["state"] = "closed"
        self.commit_pulls[0]["merged_at"] = "2026-12-07T02:00:00Z"
        run, pull, _ = successful_lab_run(CANDIDATE, False, self.api)
        self.assertTrue(pull.endswith("/pull/16"))

    def test_rejects_closed_unmerged_or_orphaned_or_fork_pr(self):
        self.run["pull_requests"][0]["head"]["sha"] = "d" * 40
        # Orphaned commit (e.g. force-pushed away)
        self.commit_pulls = []
        with self.assertRaisesRegex(GateError, "same-repository PR"):
            successful_lab_run(CANDIDATE, False, self.api)

        # Closed without merge
        self.commit_pulls = [
            {
                "number": 16,
                "state": "closed",
                "merged_at": None,
                "head": {"ref": "feature", "repo": self.repository, "sha": "d" * 40},
                "base": {"ref": "main", "repo": self.repository},
            }
        ]
        with self.assertRaisesRegex(GateError, "same-repository PR"):
            successful_lab_run(CANDIDATE, False, self.api)

        # Fork PR head repo
        self.commit_pulls[0]["state"] = "open"
        self.commit_pulls[0]["head"]["repo"] = {"id": 99, "full_name": "fork/Lab"}
        with self.assertRaisesRegex(GateError, "same-repository PR"):
            successful_lab_run(CANDIDATE, False, self.api)

    def test_rejects_jobs_from_another_run_attempt_or_checkout(self):
        job = self.jobs[0]
        for replacement in ({"run_id": 100}, {"run_attempt": 2}, {"head_sha": "d" * 40}):
            with self.subTest(replacement=replacement):
                previous = job.copy()
                job.update(replacement)
                with self.assertRaisesRegex(GateError, "exact checkout"):
                    successful_lab_run(CANDIDATE, False, self.api)
                job.update(previous)

    def test_legacy_checkout_only_allowed_for_workflow_dispatch_not_pull_request(self):
        for job in self.jobs[:3]:
            job["steps"] = [dict(name=CHECKOUT_STEP, conclusion="success")]
        # Legacy pull_request checked out the merge ref, so it must NEVER be accepted.
        with self.assertRaisesRegex(GateError, "exact checkout"):
            successful_lab_run(CANDIDATE, True, self.api)
        # Legacy workflow_dispatch checked out $GITHUB_SHA directly.
        self.run["event"] = "workflow_dispatch"
        with self.assertRaisesRegex(GateError, "exact checkout"):
            successful_lab_run(CANDIDATE, False, self.api)
        self.assertTrue(successful_lab_run(CANDIDATE, True, self.api)[0].endswith("/99/attempts/3"))


class FormalGateTest(unittest.TestCase):
    VERSION_CONFIG = 'val engineVersion = providers.gradleProperty("engineVersion").orElse("1.2.3-rc1").get()\n'

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name)
        git(self.repo, "init", "-q", "-b", "main")
        git(self.repo, "config", "user.name", "Test")
        git(self.repo, "config", "user.email", "test@example.invalid")
        self.write("engine-android/src.txt", "accepted engine\n")
        self.write(ENGINE_GRADLE, self.VERSION_CONFIG)
        self.tested_sha = self.commit()

    def write(self, name, contents):
        file = self.repo / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(contents)

    def commit(self):
        git(self.repo, "add", ".")
        git(self.repo, "commit", "-qm", "Fixture")
        return git(self.repo, "rev-parse", "HEAD")

    def freeze(self, include_evidence=True):
        tag = "engine-v1.2.3"
        if include_evidence:
            self.write(f"docs/releases/{tag}.md", f"""Owner approval: confirmed
Personal-use license review: confirmed
ARM64 real-device acceptance: passed
Tested engine commit: {self.tested_sha}
Acceptance evidence: Main App ARM64 test record
""")
        self.write("docs/summary.md", "release notes\n")
        revision = self.commit()
        git(self.repo, "tag", "-a", tag, "-m", "Accepted")
        return revision

    def test_formal_rejects_untagged_commit(self):
        with self.assertRaisesRegex(GateError, "before merging"):
            verify(self.repo, self.tested_sha, "formal")

    def test_formal_accepts_unchanged_engine_on_archive_commit(self):
        self.assertIn("formal engine engine-v1.2.3", verify(self.repo, self.freeze(), "formal"))

    def test_formal_rejects_changed_engine(self):
        self.write("engine-android/src.txt", "changed after acceptance\n")
        with self.assertRaisesRegex(GateError, "differ from the accepted commit"):
            verify(self.repo, self.freeze(), "formal")

    def test_formal_accepts_engine_version_label_only(self):
        self.write(ENGINE_GRADLE, self.VERSION_CONFIG.replace("1.2.3-rc1", "1.2.3"))
        self.assertIn("formal engine engine-v1.2.3", verify(self.repo, self.freeze(), "formal"))

    def test_formal_rejects_dependency_change_even_with_version_label(self):
        self.write(ENGINE_GRADLE, self.VERSION_CONFIG.replace("1.2.3-rc1", "1.2.3") + "dependencies {}\n")
        with self.assertRaisesRegex(GateError, "differ from the accepted commit"):
            verify(self.repo, self.freeze(), "formal")

    def test_formal_rejects_non_main_tag(self):
        git(self.repo, "switch", "-qc", "unmerged")
        with self.assertRaisesRegex(GateError, "reachable from Lab main"):
            verify(self.repo, self.freeze(), "formal")

    def test_formal_accepts_same_pr_merge_commit_preserving_tested_ancestor(self):
        git(self.repo, "switch", "-qc", "feat/pr-freeze")
        self.write("engine-android/src.txt", "accepted candidate v2\n")
        self.write(ENGINE_GRADLE, self.VERSION_CONFIG.replace("1.2.3-rc1", "1.2.3-pr"))
        self.tested_sha = self.commit()
        # Append acceptance archive + version bump on the same feature PR branch.
        self.write(ENGINE_GRADLE, self.VERSION_CONFIG.replace("1.2.3-rc1", "1.2.3"))
        self.write("docs/releases/engine-v1.2.3.md", f"""Owner approval: confirmed
Personal-use license review: confirmed
ARM64 real-device acceptance: passed
Tested engine commit: {self.tested_sha}
Acceptance evidence: Main App ARM64 test record
""")
        self.commit()
        git(self.repo, "switch", "-q", "main")
        git(self.repo, "merge", "--no-ff", "-qm", "Merge PR #16", "feat/pr-freeze")
        merge_sha = git(self.repo, "rev-parse", "HEAD")
        git(self.repo, "tag", "-a", "engine-v1.2.3", "-m", "Accepted")
        self.assertIn("formal engine engine-v1.2.3", verify(self.repo, merge_sha, "formal"))

    def test_formal_rejects_tested_commit_not_ancestor_of_formal_tag(self):
        git(self.repo, "switch", "-qc", "feat/squashed")
        self.write("engine-android/src.txt", "squashed engine\n")
        self.tested_sha = self.commit()
        git(self.repo, "switch", "-q", "main")
        self.write("engine-android/src.txt", "squashed engine\n")
        with self.assertRaisesRegex(GateError, "must be an ancestor"):
            verify(self.repo, self.freeze(), "formal")

    def test_integration_rejects_changed_candidate_workflow(self):
        git(self.repo, "switch", "-qc", "unmerged")
        self.write(WORKFLOW_PATH, "new workflow\n")
        with self.assertRaisesRegex(GateError, "Merge Lab workflow changes"):
            verify(self.repo, self.commit(), "integration")
