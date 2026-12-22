"""Unit and CLI tests for scripts/archive_mapping.py and private mapping lifecycle retention."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

import archive_mapping as archiver
import private_release as publisher
import release_lifecycle as life
from test_private_release import FakeGitHub, delivery

SCRIPT = Path(__file__).resolve().parent / "archive_mapping.py"

SAMPLE_MAPPING = (
    "# compiler: R8\n"
    "# compiler_version: 8.7.18\n"
    "com.kitsunescan.MainActivity -> a.a:\n"
    "    1:10:void onCreate(android.os.Bundle):12:21 -> onCreate\n"
)


def make_apk(path: Path, dex_bytes: bytes = b"dex-release-bytes") -> Path:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("classes.dex", dex_bytes)
        zf.writestr("lib/arm64-v8a/librestoration_blend.so", b"\x7fELFblend")
    return path


def run_cli(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        capture_output=True,
        text=True,
        check=False,
    )


class ArchiveMappingTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.mapping = self.root / "mapping.txt"
        self.mapping.write_text(SAMPLE_MAPPING, encoding="utf-8")
        self.apk = make_apk(self.root / "KitsuneScan-release.apk")
        self.debug_apk = make_apk(self.root / "KitsuneScan-qnn-debug.apk", b"dex-debug-bytes")
        self.github = FakeGitHub()
        self.env = dict(
            PRIVATE_RELEASE_TOKEN="private",
            PRIVATE_RELEASE_REPO=life.TARGET,
            SOURCE_TOKEN="source",
        )

    def test_validate_mapping_accepts_valid_and_rejects_missing_empty_or_invalid(self) -> None:
        ok = run_cli("validate", "--mapping", str(self.mapping))
        self.assertEqual(ok.returncode, 0, msg=ok.stderr)
        self.assertIn("Validated R8 mapping", ok.stdout)

        missing = run_cli("validate", "--mapping", str(self.root / "missing.txt"))
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("missing", missing.stderr)

        empty = self.root / "empty.txt"
        empty.write_text("", encoding="utf-8")
        self.assertNotEqual(run_cli("validate", "--mapping", str(empty)).returncode, 0)

        spaces = self.root / "spaces.txt"
        spaces.write_text("   \n\t\n", encoding="utf-8")
        self.assertNotEqual(run_cli("validate", "--mapping", str(spaces)).returncode, 0)

        comments_only = self.root / "comments.txt"
        comments_only.write_text("# compiler: R8\n# no mappings\n", encoding="utf-8")
        self.assertNotEqual(run_cli("validate", "--mapping", str(comments_only)).returncode, 0)

        binary = self.root / "binary.txt"
        binary.write_bytes(b"\xff\xfe\x00\x01")
        self.assertNotEqual(run_cli("validate", "--mapping", str(binary)).returncode, 0)

    def test_stage_mapping_bundle_records_provenance_and_exact_apk_sha256(self) -> None:
        out_dir = self.root / "staged"
        res = run_cli(
            "stage",
            "--mapping", str(self.mapping),
            "--apk", str(self.apk),
            "--out-dir", str(out_dir),
            "--variant", "standardRelease",
            "--mapping-name", "kitsunescan-standard-release-mapping.txt",
            "--metadata-name", "kitsunescan-standard-release-mapping-metadata.json",
            "--checksum-name", "kitsunescan-standard-release-mapping-sha256.txt",
            "--git-sha", "a" * 40,
            "--build-sha", "b" * 40,
            "--source-ref", "PR #111 (refs/heads/ci/test)",
            "--version-name", "0.1.0-dev-standard+b50.aaaaaaa",
            "--version-code", "501",
            "--apk-name", "KitsuneScan-release.apk",
            "--run-url", "https://github.com/sirarikako/KitsuneScan/actions/runs/999",
            "--built-at", "2026-12-22T06:00:00Z",
            "--retention-days", "90",
        )
        self.assertEqual(res.returncode, 0, msg=res.stderr)

        staged_mapping = out_dir / "kitsunescan-standard-release-mapping.txt"
        staged_meta = out_dir / "kitsunescan-standard-release-mapping-metadata.json"
        staged_sha = out_dir / "kitsunescan-standard-release-mapping-sha256.txt"
        self.assertEqual(staged_mapping.read_text(encoding="utf-8"), SAMPLE_MAPPING)

        meta = json.loads(staged_meta.read_text(encoding="utf-8"))
        expected_apk_sha = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        expected_map_sha = hashlib.sha256(SAMPLE_MAPPING.encode("utf-8")).hexdigest()
        self.assertEqual(meta["variant"], "standardRelease")
        self.assertEqual(meta["git_sha"], "a" * 40)
        self.assertEqual(meta["build_sha"], "b" * 40)
        self.assertEqual(meta["version_name"], "0.1.0-dev-standard+b50.aaaaaaa")
        self.assertEqual(meta["version_code"], 501)
        self.assertEqual(meta["apk_filename"], "KitsuneScan-release.apk")
        self.assertEqual(meta["apk_sha256"], expected_apk_sha)
        self.assertEqual(meta["mapping_sha256"], expected_map_sha)
        self.assertEqual(meta["dex_sha256"], {"classes.dex": hashlib.sha256(b"dex-release-bytes").hexdigest()})
        self.assertEqual(meta["retention_days"], 90)

        sha_lines = staged_sha.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(sha_lines), 2)
        self.assertIn(f"{expected_map_sha}  kitsunescan-standard-release-mapping.txt", sha_lines)

        # Corrupted APK must fail staging
        bad_apk = self.root / "corrupt.apk"
        bad_apk.write_bytes(b"not-a-zip")
        with self.assertRaisesRegex(life.LifecycleError, "integrity/DEX"):
            archiver.stage_mapping_bundle(
                mapping_path=self.mapping,
                apk_path=bad_apk,
                out_dir=self.root / "bad-stage",
                variant="standardRelease",
                mapping_name="m.txt",
                metadata_name="m.json",
                checksum_name="m.sha256",
                git_sha="a" * 40,
                build_sha="a" * 40,
                source_ref="refs/heads/main",
                version_name="0.1.0",
                version_code="10",
                apk_name="KitsuneScan-release.apk",
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/999",
                built_at="2026-12-22T06:00:00Z",
                retention_days=90,
            )

    def _publish_mapping(self, channel="main", code=10, sha="a" * 40, built_at="2026-12-11T00:08:30Z"):
        self.github.tip = sha
        return archiver.publish_private_mapping(
            mapping_path=self.mapping,
            release_apk=self.apk,
            tag_prefix="app-qnn-mapping",
            source_repo="sirarikako/KitsuneScan",
            ref="refs/heads/main" if channel == "main" else f"refs/pull/{channel[3:]}/merge",
            sha=sha,
            build_sha=sha,
            source_ref="refs/heads/main" if channel == "main" else f"PR #{channel[3:]} (refs/heads/feat)",
            run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
            signing_mode="fixed",
            version_name=f"0.1.0-dev-qnn+b{code}.{sha[:7]}",
            version_code=str(code),
            built_at=built_at,
            require_delivery=True,
            require_fixed_signing=True,
            env=self.env,
            runner=self.github,
        )

    def test_private_mapping_publish_retry_conflict_and_apk_crosslink(self) -> None:
        self.assertTrue(self._publish_mapping(channel="main", code=10))
        mapping_row = self.github.releases[-1]
        self.assertEqual(mapping_row["tag_name"], "app-qnn-mapping-main-vc10")
        self.assertFalse(mapping_row["prerelease"])
        self.assertEqual(mapping_row["make_latest"], "false")
        self.assertTrue(life.mapping_complete(mapping_row, "app-qnn-mapping"))
        self.assertFalse(life.complete(mapping_row, "app-qnn"))

        # Publish matching APK release with cross-link and verify existing complete() still passes.
        apk_info = delivery(prefix="app-qnn", channel="main", code=10)
        self.assertTrue(
            publisher.publish_private_release(
                **apk_info,
                release_apk=self.apk,
                debug_apk=self.debug_apk,
                mapping_release_tag="app-qnn-mapping-main-vc10",
                env=self.env,
                runner=self.github,
            )
        )
        apk_row = self.github.releases[-1]
        self.assertIn("releases/tag/app-qnn-mapping-main-vc10", apk_row["body"])
        self.assertTrue(life.complete(apk_row, "app-qnn"))

        # Identical repeat is read-only; modified mapping triggers conflict error.
        self.github.calls.clear()
        self.assertTrue(self._publish_mapping(channel="main", code=10))
        self.assertTrue(all(method == "GET" for method, _ in self.github.calls))

        self.mapping.write_text(SAMPLE_MAPPING + "com.kitsunescan.Other -> a.b:\n", encoding="utf-8")
        with self.assertRaisesRegex(life.LifecycleError, "conflict"):
            self._publish_mapping(channel="main", code=10)

    def test_private_mapping_draft_resume_and_privacy_guards(self) -> None:
        self.github.fail_asset = "-sha256.txt"
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self._publish_mapping(channel="pr-7", code=11)
        self.assertTrue(self.github.releases[-1]["draft"])
        self.assertEqual(len(self.github.releases[-1]["assets"]), 2)

        self.github.fail_asset = ""
        self.assertTrue(self._publish_mapping(channel="pr-7", code=11))
        self.assertTrue(life.mapping_complete(self.github.releases[-1], "app-qnn-mapping"))
        self.assertTrue(self.github.releases[-1]["prerelease"])

        self.github.private = False
        self.github.calls.clear()
        with self.assertRaisesRegex(life.LifecycleError, "not private"):
            self._publish_mapping(channel="pr-8", code=12)
        self.assertTrue(all(method == "GET" for method, _ in self.github.calls))

    def test_mapping_retention_outlives_apk_cleanup_and_expires_after_window(self) -> None:
        # Three main mappings built on different dates, plus two PR mappings.
        self._publish_mapping(channel="main", code=10, built_at="2026-09-01T00:00:00Z")
        self._publish_mapping(channel="main", code=11, built_at="2026-11-15T00:00:00Z")
        self._publish_mapping(channel="main", code=12, built_at="2026-12-20T00:00:00Z")
        self._publish_mapping(channel="pr-5", code=20, built_at="2026-11-01T00:00:00Z")
        self._publish_mapping(channel="pr-6", code=21, built_at="2026-12-10T00:00:00Z")

        # Only vc12 APK release is still live (simulating vc10/vc11/pr-5/pr-6 APKs already rotated/deleted).
        apk_info = delivery(prefix="app-qnn", channel="main", code=12)
        publisher.publish_private_release(
            **apk_info,
            release_apk=self.apk,
            debug_apk=self.debug_apk,
            env=self.env,
            runner=self.github,
        )

        now = life.timestamp("2026-12-22T00:00:00Z")
        decisions = {
            r["tag_name"]: action
            for r, action, _ in life.plan_mappings(self.github.releases, "app-qnn-mapping", now)
        }
        self.assertEqual(
            decisions,
            {
                "app-qnn-mapping-main-vc10": "delete",  # > 90 days old, not among 2 newest, APK gone
                "app-qnn-mapping-main-vc11": "keep",    # within 90 days & among 2 newest
                "app-qnn-mapping-main-vc12": "keep",    # corresponding APK still live
                "app-qnn-mapping-pr-5-vc20": "delete",  # > 30 days old, APK gone
                "app-qnn-mapping-pr-6-vc21": "keep",    # within 30 days even though PR APK is gone
            },
        )

        # If vc10 APK release were still present, vc10 mapping MUST stay kept even after 90 days.
        self.github.releases.append({"tag_name": "app-qnn-main-vc10", "id": 999})
        decisions_with_live_apk = {
            r["tag_name"]: action
            for r, action, _ in life.plan_mappings(self.github.releases, "app-qnn-mapping", now)
        }
        self.assertEqual(decisions_with_live_apk["app-qnn-mapping-main-vc10"], "keep")


if __name__ == "__main__":
    unittest.main()
