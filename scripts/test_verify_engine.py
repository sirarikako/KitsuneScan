import subprocess
import tempfile
import unittest
from pathlib import Path

from verify_engine import (
    CHECKOUT_PROOF_STEP, CHECKOUT_STEP, ENGINE_GRADLE, GateError, LAB, LAB_JOBS,
    WORKFLOW_PATH, git, successful_lab_run, verify,
)

CANDIDATE = "b" * 40


class CandidateEvidenceTest(unittest.TestCase):
    def setUp(self):
        repository = {"id": 42, "full_name": LAB}
        head = {"ref": "feature", "repo": repository, "sha": CANDIDATE}
        pull = {"number": 16, "head": head, "base": {"ref": "main", "repo": repository}}
        self.run = dict(id=99, run_attempt=3, head_sha=CANDIDATE, event="workflow_dispatch",
                        path=WORKFLOW_PATH, head_branch="feature", repository=repository,
                        head_repository=repository, pull_requests=[pull],
                        status="completed", conclusion="success")
        self.jobs = [
            dict(name=name, status="completed", conclusion="success", run_id=99, run_attempt=3,
                 head_sha=CANDIDATE, head_branch="feature",
                 steps=[dict(name=CHECKOUT_PROOF_STEP, conclusion="success")])
            for name in sorted(LAB_JOBS)
        ]

    def api(self, resource):
        if resource.startswith("workflows/validate.yml/runs?"):
            self.assertIn(f"head_sha={CANDIDATE}", resource)
            return {"workflow_runs": [self.run]}
        self.assertEqual("runs/99/attempts/3/jobs?per_page=100", resource)
        return {"jobs": self.jobs}

    def test_uses_exact_dispatch_with_all_jobs(self):
        run, pull = successful_lab_run(CANDIDATE, True, self.api)
        self.assertTrue(run.endswith("/99/attempts/3"))
        self.assertTrue(pull.endswith("/pull/16"))

    def test_rejects_wrong_sha_merge_preview_or_fork(self):
        for change in (
            {"head_sha": "c" * 40},
            {"event": "pull_request"},
            {"head_repository": {"full_name": "fork/Lab"}},
            {"path": ".github/workflows/other.yml"},
        ):
            with self.subTest(change=change):
                original = self.run.copy()
                self.run.update(change)
                with self.assertRaisesRegex(GateError, "exact gitlink"):
                    successful_lab_run(CANDIDATE, True, self.api)
                self.run = original

    def test_rejects_skipped_required_job(self):
        self.jobs[0]["conclusion"] = "skipped"
        with self.assertRaisesRegex(GateError, "exact gitlink"):
            successful_lab_run(CANDIDATE, True, self.api)

    def test_rejects_pr_without_same_repository_and_exact_head(self):
        head = self.run["pull_requests"][0]["head"]
        for replacement in ({"sha": "d" * 40}, {"repo": {"id": 99}}):
            with self.subTest(replacement=replacement):
                previous = head.copy()
                head.update(replacement)
                with self.assertRaisesRegex(GateError, "same-repository PR"):
                    successful_lab_run(CANDIDATE, True, self.api)
                head.clear()
                head.update(previous)

    def test_rejects_jobs_from_another_run_attempt_or_checkout(self):
        job = self.jobs[0]
        for replacement in ({"run_id": 100}, {"run_attempt": 2}, {"head_sha": "d" * 40}):
            with self.subTest(replacement=replacement):
                previous = job.copy()
                job.update(replacement)
                with self.assertRaisesRegex(GateError, "exact gitlink"):
                    successful_lab_run(CANDIDATE, True, self.api)
                job.update(previous)

    def test_requires_checkout_proof_except_for_reviewed_legacy_workflow(self):
        for job in self.jobs:
            job["steps"] = [dict(name=CHECKOUT_STEP, conclusion="success")]
        with self.assertRaisesRegex(GateError, "exact gitlink"):
            successful_lab_run(CANDIDATE, True, self.api)
        self.assertTrue(successful_lab_run(CANDIDATE, False, self.api)[0].endswith("/99/attempts/3"))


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
        with self.assertRaises(subprocess.CalledProcessError):
            verify(self.repo, self.freeze(), "formal")

    def test_integration_rejects_changed_candidate_workflow(self):
        git(self.repo, "switch", "-qc", "unmerged")
        self.write(WORKFLOW_PATH, "new workflow\n")
        with self.assertRaisesRegex(GateError, "Merge Lab workflow changes"):
            verify(self.repo, self.commit(), "integration")
