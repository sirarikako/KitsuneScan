import subprocess
import tempfile
import unittest
from pathlib import Path

from ci_scope import classify_scope, evaluate_gate, git_changed_files_for_pr, is_doc_path


def git(repo: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", str(repo), *args], text=True).strip()


class KitsuneScanCiScopeTest(unittest.TestCase):
    def test_is_doc_path_matches_existing_docs_scope(self):
        self.assertTrue(is_doc_path("AGENTS.md"))
        self.assertTrue(is_doc_path("docs/PHASE_01_ACCEPTANCE.md"))
        self.assertTrue(is_doc_path("docs/ui-prototypes/s01.html"))
        self.assertFalse(is_doc_path("external/engine"))
        self.assertFalse(is_doc_path("app/build.gradle.kts"))
        self.assertFalse(is_doc_path("scripts/verify_engine.py"))
        self.assertFalse(is_doc_path(".github/workflows/android.yml"))
        self.assertFalse(is_doc_path(""))
        self.assertFalse(is_doc_path("../AGENTS.md"))

    def test_only_root_assets_and_docs_skip_android(self):
        for paths in (["assets/image.png"], ["assets/素材/photo.jpg", "README.md"]):
            scope = classify_scope("pull_request", paths)
            self.assertTrue(scope["docs_only"])
            self.assertFalse(scope["run_android"])
            self.assertFalse(scope["capture_screenshots"])
        for path in ("app/src/main/assets/image.png", "assets-old/photo.jpg", "app/Main.kt"):
            self.assertTrue(classify_scope("pull_request", ["assets/image.png", path])["run_android"])
        self.assertTrue(classify_scope("workflow_dispatch", ["assets/image.png"])["run_android"])

    def test_document_detail_requests_layout_screenshots(self):
        for name in ("DocumentScreen", "DocumentPageGrid"):
            path = f"app/src/main/java/com/kitsunescan/feature/documents/{name}.kt"
            self.assertTrue(classify_scope("pull_request", [path])["capture_screenshots"])

    def test_classify_scope_fail_closed_and_non_pr(self):
        self.assertTrue(classify_scope("push", ["AGENTS.md"])["run_android"])
        self.assertTrue(classify_scope("workflow_dispatch", ["AGENTS.md"])["run_android"])
        self.assertTrue(classify_scope("pull_request", [])["run_android"])
        self.assertTrue(classify_scope("pull_request", None, error="git failed")["run_android"])

    def test_classify_scope_docs_vs_gitlink_or_code(self):
        docs = classify_scope("pull_request", ["AGENTS.md", "docs/ui-prototypes/mock.png"])
        self.assertTrue(docs["docs_only"])
        self.assertFalse(docs["run_android"])

        gitlink = classify_scope("pull_request", ["AGENTS.md", "external/engine"])
        self.assertFalse(gitlink["docs_only"])
        self.assertTrue(gitlink["run_android"])
        self.assertFalse(gitlink["capture_screenshots"])

        comparison_ui = classify_scope(
            "pull_request",
            ["app/src/main/java/com/kitsunescan/feature/editor/ComparisonControls.kt"],
        )
        self.assertTrue(comparison_ui["run_android"])
        self.assertTrue(comparison_ui["capture_screenshots"])

        editor_screen = classify_scope(
            "pull_request",
            ["app/src/main/java/com/kitsunescan/feature/editor/EditorScreen.kt"],
        )
        self.assertTrue(editor_screen["run_android"])
        self.assertTrue(editor_screen["capture_screenshots"])

        touch_up = classify_scope(
            "pull_request",
            ["app/src/androidTest/java/com/kitsunescan/feature/EditorLocalAiAndTouchUpTest.kt"],
        )
        self.assertTrue(touch_up["capture_screenshots"])

        unrelated_editor = classify_scope(
            "pull_request",
            ["app/src/main/java/com/kitsunescan/feature/editor/GeometryTools.kt"],
        )
        self.assertTrue(unrelated_editor["run_android"])
        self.assertFalse(unrelated_editor["capture_screenshots"])

        manual = classify_scope("workflow_dispatch", None, manual_capture=True)
        self.assertTrue(manual["capture_screenshots"])

    def test_git_changed_files_for_pr_inspects_full_pr_range(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            git(repo, "init", "-q", "-b", "main")
            git(repo, "config", "user.name", "Test")
            git(repo, "config", "user.email", "test@example.invalid")
            (repo / "Old.kt").write_text("class Old")
            (repo / "README.md").write_text("base\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "base")

            git(repo, "checkout", "-qb", "feat")
            (repo / "assets").mkdir()
            git(repo, "mv", "Old.kt", "assets/Old.kt")
            (repo / "app").mkdir()
            (repo / "app/Main.kt").write_text("class Main\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "app code")

            (repo / "AGENTS.md").write_text("docs follow-up\n")
            git(repo, "add", ".")
            git(repo, "commit", "-qm", "docs commit")

            git(repo, "checkout", "-q", "main")
            git(repo, "merge", "--no-ff", "-qm", "PR merge", "feat")

            files = git_changed_files_for_pr(repo)
            self.assertEqual(sorted(files), ["AGENTS.md", "Old.kt", "app/Main.kt", "assets/Old.kt"])
            self.assertTrue(classify_scope("pull_request", files)["run_android"])

    def test_evaluate_gate_strictly_enforces_same_repo_and_fork_rules(self):
        ok, _ = evaluate_gate(
            event="pull_request",
            detect_result="success",
            docs_only="true",
            run_android="false",
            trusted_signing="true",
            engine_result="skipped",
            verify_result="skipped",
            instrument_result="skipped",
            sign_result="skipped",
            qnn_result="skipped",
        )
        self.assertTrue(ok)

        # Trusted code PR must NOT allow sign-and-verify to be skipped.
        ok, msg = evaluate_gate(
            event="pull_request",
            detect_result="success",
            docs_only="false",
            run_android="true",
            trusted_signing="true",
            engine_result="success",
            verify_result="success",
            instrument_result="success",
            sign_result="skipped",
            qnn_result="success",
        )
        self.assertFalse(ok)
        self.assertIn("sign-and-verify=skipped", msg)

        # Fork code PR allows sign-and-verify skipped, but still requires verify, instrument and qnn.
        ok, _ = evaluate_gate(
            event="pull_request",
            detect_result="success",
            docs_only="false",
            run_android="true",
            trusted_signing="false",
            engine_result="success",
            verify_result="success",
            instrument_result="success",
            sign_result="skipped",
            qnn_result="success",
        )
        self.assertTrue(ok)

        # Failed instrumentation shard must fail Required verification.
        ok, msg = evaluate_gate(
            event="pull_request",
            detect_result="success",
            docs_only="false",
            run_android="true",
            trusted_signing="true",
            engine_result="success",
            verify_result="success",
            instrument_result="failure",
            sign_result="failure",
            qnn_result="skipped",
        )
        self.assertFalse(ok)
        self.assertIn("instrument-standard=failure", msg)

        # Any downstream skipped after upstream failure must fail.
        ok, msg = evaluate_gate(
            event="pull_request",
            detect_result="success",
            docs_only="false",
            run_android="true",
            trusted_signing="true",
            engine_result="success",
            verify_result="failure",
            instrument_result="skipped",
            sign_result="skipped",
            qnn_result="skipped",
        )
        self.assertFalse(ok)
        self.assertIn("verify=failure", msg)
        self.assertIn("instrument-standard=skipped", msg)
        self.assertIn("qnn-verify-and-private-release=skipped", msg)

        # Full trusted success.
        ok, _ = evaluate_gate(
            event="pull_request",
            detect_result="success",
            docs_only="false",
            run_android="true",
            trusted_signing="true",
            engine_result="success",
            verify_result="success",
            instrument_result="success",
            sign_result="success",
            qnn_result="success",
        )
        self.assertTrue(ok)


if __name__ == "__main__":
    unittest.main()
