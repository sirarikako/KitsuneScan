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

    def test_mapping_two_newest_main_floor_draft_cleanup_and_fail_closed_hold(self) -> None:
        # Both vc10 and vc11 are >90 days old with no live APK; only vc10 (3rd newest) may expire,
        # while vc11 and vc12 (both >90 days old) MUST stay kept as the 2 newest verified main mappings.
        self._publish_mapping(channel="main", code=10, built_at="2026-01-01T00:00:00Z")
        self._publish_mapping(channel="main", code=11, built_at="2026-02-01T00:00:00Z")
        self._publish_mapping(channel="main", code=12, built_at="2026-03-01T00:00:00Z")

        # Tampered digest & unversioned legacy tag must fail closed to 'hold'.
        self._publish_mapping(channel="main", code=13, built_at="2026-01-05T00:00:00Z")
        tampered = self.github.releases[-1]
        tampered["assets"][0]["digest"] = "sha256:" + "0" * 64
        self.github.releases.append({"tag_name": "app-qnn-mapping-main", "id": 500, "draft": False, "body": ""})

        now = life.timestamp("2026-12-22T00:00:00Z")
        decisions = {
            r["tag_name"]: action
            for r, action, _ in life.plan_mappings(self.github.releases, "app-qnn-mapping", now)
        }
        self.assertEqual(decisions["app-qnn-mapping-main-vc10"], "delete")
        self.assertEqual(decisions["app-qnn-mapping-main-vc11"], "keep")
        self.assertEqual(decisions["app-qnn-mapping-main-vc12"], "keep")
        self.assertEqual(decisions["app-qnn-mapping-main-vc13"], "hold")
        self.assertEqual(decisions["app-qnn-mapping-main"], "hold")

        # Abandoned draft cleanup checks age >= 24h, completed run, and source_repo ownership.
        self.github.fail_publish = True
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self._publish_mapping(channel="pr-9", code=30, built_at="2026-12-20T00:00:00Z")
        self.github.fail_publish = False
        draft = self.github.releases[-1]
        header = draft["body"].split(life.MAPPING_MANIFEST)[0]
        meta = life.mapping_manifest(draft)

        def draft_decision(staged_at: str | None, finished: bool, source_repo: str = "sirarikako/KitsuneScan") -> str:
            mutated = dict(meta, staged_at=staged_at, source_repo=source_repo)
            draft["body"] = header + life.MAPPING_MANIFEST + json.dumps(mutated, sort_keys=True) + "\n-->"
            return next(
                action
                for r, action, _ in life.plan_mappings([draft], "app-qnn-mapping", now, lambda _: finished)
                if r is draft
            )

        self.assertEqual(draft_decision(None, True), "hold")
        self.assertEqual(draft_decision("2026-12-21T23:00:00Z", True), "hold")
        self.assertEqual(draft_decision("2026-12-20T00:00:00Z", False), "hold")
        self.assertEqual(draft_decision("2026-12-20T00:00:00Z", True, source_repo="other/repo"), "hold")
        self.assertEqual(draft_decision("2026-12-20T00:00:00Z", True), "delete")

    def test_private_mapping_bounds_compare_calls_and_enforces_stale_and_security_checks(self) -> None:
        # Publish 6 historical main mapping archives with distinct SHAs.
        for idx in range(1, 7):
            sha = f"{idx:040x}"
            self._publish_mapping(channel="main", code=100 + idx, sha=sha)

        # Publishing vc107 must issue at most 2 /compare checks against the 2 newest main builds (not 6),
        # plus 1 /compare in eligible() if tip != sha (here tip == sha so 0 in eligible()).
        self.github.calls.clear()
        self._publish_mapping(channel="main", code=107, sha=f"{7:040x}")
        compare_calls = [path for _, path in self.github.calls if "/compare/" in path]
        self.assertLessEqual(len(compare_calls), 2)

        # Stale lower versionCode must be rejected.
        with self.assertRaisesRegex(life.LifecycleError, "Stale"):
            self._publish_mapping(channel="main", code=100, sha=f"{8:040x}")

        # Non-descendant main commit must be rejected.
        orig_runner = self.github

        def diverged_compare(cmd, env):
            if "/compare/" in cmd[4]:
                return subprocess.CompletedProcess(
                    cmd, 0, json.dumps({"status": "diverged", "merge_base_commit": {"sha": "0" * 40}}), ""
                )
            return orig_runner(cmd, env)

        with self.assertRaisesRegex(life.LifecycleError, "Stale"):
            archiver.publish_private_mapping(
                mapping_path=self.mapping,
                release_apk=self.apk,
                tag_prefix="app-qnn-mapping",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/heads/main",
                sha=f"{9:040x}",
                build_sha=f"{9:040x}",
                source_ref="refs/heads/main",
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
                signing_mode="fixed",
                version_name="0.1.0-dev-qnn+b108.0000009",
                version_code="108",
                built_at="2026-12-22T00:00:00Z",
                require_delivery=True,
                require_fixed_signing=True,
                env=self.env,
                runner=diverged_compare,
            )

        # Non-fixed signing, wrong repo, and optional skip when unconfigured.
        with self.assertRaisesRegex(life.LifecycleError, "fixed signing"):
            archiver.publish_private_mapping(
                mapping_path=self.mapping,
                release_apk=self.apk,
                tag_prefix="app-qnn-mapping",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/heads/main",
                sha="a" * 40,
                build_sha="a" * 40,
                source_ref="refs/heads/main",
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
                signing_mode="ephemeral",
                version_name="0.1.0",
                version_code="109",
                built_at="2026-12-22T00:00:00Z",
                require_delivery=True,
                require_fixed_signing=True,
                env=self.env,
                runner=self.github,
            )

        with self.assertRaisesRegex(life.LifecycleError, "owner repository"):
            archiver.publish_private_mapping(
                mapping_path=self.mapping,
                release_apk=self.apk,
                tag_prefix="app-qnn-mapping",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/heads/main",
                sha="a" * 40,
                build_sha="a" * 40,
                source_ref="refs/heads/main",
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
                signing_mode="fixed",
                version_name="0.1.0",
                version_code="109",
                built_at="2026-12-22T00:00:00Z",
                require_delivery=True,
                require_fixed_signing=True,
                env=dict(PRIVATE_RELEASE_REPO="owner/other", PRIVATE_RELEASE_TOKEN="t"),
                runner=self.github,
            )

        self.assertFalse(
            archiver.publish_private_mapping(
                mapping_path=self.mapping,
                release_apk=self.apk,
                tag_prefix="app-qnn-mapping",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/heads/main",
                sha="a" * 40,
                build_sha="a" * 40,
                source_ref="refs/heads/main",
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
                signing_mode="fixed",
                version_name="0.1.0",
                version_code="109",
                built_at="2026-12-22T00:00:00Z",
                require_delivery=False,
                env={},
                runner=self.github,
            )
        )

    def test_stage_rejects_unsafe_or_colliding_filenames_and_private_release_validates_mapping_tag(self) -> None:
        base_kwargs = dict(
            mapping_path=self.mapping,
            apk_path=self.apk,
            out_dir=self.root / "bad-names",
            variant="standardRelease",
            mapping_name="mapping.txt",
            metadata_name="metadata.json",
            checksum_name="sha256.txt",
            git_sha="a" * 40,
            build_sha="a" * 40,
            source_ref="refs/heads/main",
            version_name="0.1.0",
            version_code="10",
            apk_name="KitsuneScan-release.apk",
            run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/99",
            built_at="2026-12-22T00:00:00Z",
            retention_days=90,
        )
        with self.assertRaisesRegex(life.LifecycleError, "Invalid mapping_name"):
            archiver.stage_mapping_bundle(**{**base_kwargs, "mapping_name": "../escape.txt"})
        with self.assertRaisesRegex(life.LifecycleError, "distinct"):
            archiver.stage_mapping_bundle(**{**base_kwargs, "metadata_name": "mapping.txt"})

        apk_info = delivery(prefix="app-qnn", channel="main", code=10)
        with self.assertRaisesRegex(life.LifecycleError, "Invalid mapping release tag"):
            publisher.publish_private_release(
                **apk_info,
                release_apk=self.apk,
                debug_apk=self.debug_apk,
                mapping_release_tag="app-qnn-mapping-main-vc999",
                env=self.env,
                runner=self.github,
            )

    def _clone_with_manifest(self, base: dict, meta_patch: dict | None = None, release_patch: dict | None = None) -> dict:
        row = json.loads(json.dumps(base))
        if meta_patch is not None:
            header = row["body"].split(life.MAPPING_MANIFEST)[0]
            meta = life.mapping_manifest(row)
            meta.update(meta_patch)
            row["body"] = header + life.MAPPING_MANIFEST + json.dumps(meta, sort_keys=True) + "\n-->"
        if release_patch:
            row.update(release_patch)
        return row

    def test_draft_ownership_consistency_and_incomplete_draft_cleanup(self) -> None:
        # Simulate an incomplete draft (fails on second asset, leaving only 1 of 3 assets uploaded).
        self.github.fail_asset = "-metadata.json"
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self._publish_mapping(channel="pr-9", code=30, built_at="2026-12-20T00:00:00Z")
        self.github.fail_asset = ""
        incomplete_draft = self.github.releases[-1]
        self.assertEqual(len(incomplete_draft["assets"]), 1)

        now = life.timestamp("2026-12-22T00:00:00Z")
        valid_expired_1_asset = self._clone_with_manifest(
            incomplete_draft, {"staged_at": "2026-12-20T00:00:00Z"}
        )
        valid_expired_0_assets = self._clone_with_manifest(
            valid_expired_1_asset, release_patch={"id": 901, "assets": []}
        )

        # Valid expired incomplete drafts (0 or 1 asset) MUST still be eligible for deletion.
        for label, row in (("1-asset", valid_expired_1_asset), ("0-assets", valid_expired_0_assets)):
            with self.subTest(valid_draft=label):
                decision = next(life.plan_mappings([row], "app-qnn-mapping", now, lambda _: True))[1]
                self.assertEqual(decision, "delete")

        # Exact reproduced bug: tag claims main-vc99 while metadata belongs to PR #9 / vc30 -> MUST hold.
        mismatched_cases = [
            ("repro-main-vc99-tag-with-pr9-vc30-meta", {}, {"tag_name": "app-qnn-mapping-main-vc99"}),
            ("channel-ref-mismatch", {"ref": "refs/pull/8/merge"}, {}),
            ("main-ref-on-pr-tag", {"ref": "refs/heads/main"}, {}),
            ("version-code-mismatch", {"version_code": 31}, {}),
            ("version-code-string", {"version_code": "30"}, {}),
            ("version-code-bool", {"version_code": True}, {}),
            ("variant-mismatch", {"variant": "standardRelease"}, {}),
            ("apk-release-tag-mismatch", {"apk_release_tag": "app-qnn-pr-8-vc30"}, {}),
            ("apk-filename-mismatch", {"apk_filename": "kitsunescan-standard-release.apk"}, {}),
            ("signing-mismatch", {"signing": "ephemeral"}, {}),
            ("retention-mismatch", {"retention_days": 90}, {}),
            ("prerelease-mismatch", {}, {"prerelease": False}),
            ("title-mismatch", {}, {"name": "Unrelated Draft Title"}),
            ("missing-apk-release-tag", {"apk_release_tag": None}, {}),
            ("invalid-staged-at-type", {"staged_at": 12345}, {}),
        ]
        for label, meta_patch, release_patch in mismatched_cases:
            with self.subTest(mismatch=label):
                bad = self._clone_with_manifest(valid_expired_1_asset, meta_patch, release_patch)
                decision = next(life.plan_mappings([bad], "app-qnn-mapping", now, lambda _: True))[1]
                self.assertEqual(decision, "hold")

    def test_malformed_mapping_metadata_holds_without_crashing_cleanup_or_publish(self) -> None:
        self._publish_mapping(channel="main", code=10, built_at="2026-01-01T00:00:00Z")
        self._publish_mapping(channel="main", code=11, built_at="2026-02-01T00:00:00Z")
        self._publish_mapping(channel="main", code=12, built_at="2026-03-01T00:00:00Z")
        self._publish_mapping(channel="main", code=13, built_at="2026-04-01T00:00:00Z")
        self._publish_mapping(channel="pr-5", code=20, built_at="2026-11-01T00:00:00Z")
        self._publish_mapping(channel="pr-6", code=21, built_at="2026-12-10T00:00:00Z")
        base_valid = self.github.releases[0]
        base_assets = life.mapping_manifest(base_valid)["assets"]
        mapping_name = "kitsunescan-qnn-release-mapping.txt"

        malformed_variants = [
            ("null-asset-meta", {"assets": {**base_assets, mapping_name: None}}, {}),
            ("assets-manifest-null", {"assets": None}, {}),
            ("assets-manifest-list", {"assets": list(base_assets.keys())}, {}),
            ("asset-size-null", {"assets": {**base_assets, mapping_name: {"size": None, "sha256": "a" * 64}}}, {}),
            ("asset-size-bool", {"assets": {**base_assets, mapping_name: {"size": True, "sha256": "a" * 64}}}, {}),
            ("asset-sha-int", {"assets": {**base_assets, mapping_name: {"size": 10, "sha256": 123}}}, {}),
            ("apk-sha-list", {"apk_sha256": ["a" * 64]}, {}),
            ("source-sha-int", {"source_sha": 42}, {}),
            ("run-url-dict", {"run_url": {"url": "x"}}, {}),
            ("built-at-int", {"built_at": 1700000000}, {}),
            ("version-code-str", {"version_code": "10"}, {}),
            ("version-name-list", {"version_name": ["0.1.0"]}, {}),
            ("release-assets-none", {}, {"assets": None}),
            ("release-assets-contain-null", {}, {"assets": [None, None, None]}),
            ("release-asset-unhashable-name", {}, {"assets": [{"name": ["bad"], "state": "uploaded", "size": 1}, {}, {}]}),
            ("release-asset-size-str", {}, {"assets": [{**a, "size": "123"} for a in base_valid["assets"]]}),
            ("release-body-non-str", None, {"body": 12345}),
            ("release-missing-id", None, {"id": None}),
        ]

        corrupted_rows = []
        base_built = life.timestamp("2026-01-01T00:00:00Z")
        for idx, (label, meta_patch, release_patch) in enumerate(malformed_variants, start=500):
            tag = f"app-qnn-mapping-main-vc{idx}"
            title = life.release_title("KitsuneScan QNN Mapping", "main", idx, "a" * 40, base_built)
            patch_rel = {"id": idx, "tag_name": tag, "name": title, **release_patch}
            if meta_patch is not None:
                # Keep tag, title, and version_code aligned so asset-malformed cases actually reach asset checks.
                patched_meta = {
                    "version_code": idx,
                    "apk_release_tag": f"app-qnn-main-vc{idx}",
                    **meta_patch,
                }
                row = self._clone_with_manifest(base_valid, patched_meta, patch_rel)
            else:
                row = self._clone_with_manifest(base_valid, None, patch_rel)
            with self.subTest(malformed=label):
                if label in (
                    "null-asset-meta",
                    "assets-manifest-null",
                    "assets-manifest-list",
                    "asset-size-null",
                    "asset-size-bool",
                    "asset-sha-int",
                    "release-assets-none",
                    "release-assets-contain-null",
                    "release-asset-unhashable-name",
                    "release-asset-size-str",
                ):
                    self.assertTrue(life.mapping_identity_matches(row, "app-qnn-mapping"))
                self.assertFalse(life.mapping_complete(row, "app-qnn-mapping"))
            corrupted_rows.append((tag, row))

        # Keep vc10 live via APK release to verify live-APK protection alongside malformed rows.
        live_apk = {"tag_name": "app-qnn-main-vc10", "id": 9999}
        mixed_inventory = list(self.github.releases) + [row for _, row in corrupted_rows] + [live_apk, "non-dict-noise"]
        now = life.timestamp("2026-12-22T00:00:00Z")
        decisions = {
            r["tag_name"]: action
            for r, action, _ in life.plan_mappings(mixed_inventory, "app-qnn-mapping", now)
        }

        # Every malformed row must cleanly enter 'hold' without interrupting normal rows.
        for tag, _ in corrupted_rows:
            self.assertEqual(decisions[tag], "hold")
        self.assertEqual(decisions["app-qnn-mapping-main-vc10"], "keep")    # corresponding APK live
        self.assertEqual(decisions["app-qnn-mapping-main-vc11"], "delete")  # >90d, not in 2 newest, APK gone
        self.assertEqual(decisions["app-qnn-mapping-main-vc12"], "keep")    # >90d, 2-newest main floor
        self.assertEqual(decisions["app-qnn-mapping-main-vc13"], "keep")    # >90d, 2-newest main floor
        self.assertEqual(decisions["app-qnn-mapping-pr-5-vc20"], "delete")  # >30d, APK gone
        self.assertEqual(decisions["app-qnn-mapping-pr-6-vc21"], "keep")    # within 30d

        # Publishing a new version must succeed even when malformed historical releases exist in inventory,
        # while a versionCode conflict on an existing malformed release MUST still fail without overwriting.
        self.github.releases.extend(row for _, row in corrupted_rows if row.get("id") is not None)
        self.assertTrue(self._publish_mapping(channel="main", code=600, built_at="2026-12-22T00:00:00Z"))
        with self.assertRaisesRegex(life.LifecycleError, "conflict"):
            self._publish_mapping(channel="main", code=500, built_at="2026-12-22T00:00:00Z")

    def test_draft_asset_ownership_manifest_and_starter_validation(self) -> None:
        self.github.fail_publish = True
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self._publish_mapping(channel="pr-9", code=30, built_at="2026-12-20T00:00:00Z")
        self.github.fail_publish = False
        full_draft = self._clone_with_manifest(self.github.releases[-1], {"staged_at": "2026-12-20T00:00:00Z"})
        now = life.timestamp("2026-12-22T00:00:00Z")
        mapping_name = "kitsunescan-qnn-release-mapping.txt"
        metadata_name = "kitsunescan-qnn-release-mapping-metadata.json"
        checksum_name = "kitsunescan-qnn-release-mapping-sha256.txt"
        base_meta = life.mapping_manifest(full_draft)
        base_assets = base_meta["assets"]

        # Valid 0/1/2/3-asset drafts and drafts with valid starter assets remain eligible for cleanup.
        valid_starter = {"id": 101, "name": metadata_name, "state": "starter", "size": 0}
        valid_drafts = [
            ("0-assets", []),
            ("1-asset", full_draft["assets"][:1]),
            ("2-assets", full_draft["assets"][:2]),
            ("3-assets", full_draft["assets"][:3]),
            ("1-uploaded-1-starter", [full_draft["assets"][0], valid_starter]),
            ("only-starter-no-id", [{"name": mapping_name, "state": "starter", "size": 0}]),
        ]
        for label, assets in valid_drafts:
            with self.subTest(valid_draft=label):
                row = self._clone_with_manifest(full_draft, release_patch={"assets": assets})
                decision = next(life.plan_mappings([row], "app-qnn-mapping", now, lambda _: True))[1]
                self.assertEqual(decision, "delete")

        # Independently reproduced and related anomalous drafts MUST all enter 'hold'.
        bad_sha_asset = dict(full_draft["assets"][0], digest="sha256:" + "0" * 64)
        extra_asset = {
            "id": 201,
            "name": "other.zip",
            "state": "uploaded",
            "size": 12,
            "digest": "sha256:" + "f" * 64,
        }
        abnormal_drafts = [
            ("repro-extra-other-zip", None, {"assets": [full_draft["assets"][0], extra_asset]}),
            ("repro-only-other-zip", None, {"assets": [extra_asset]}),
            ("repro-manifest-assets-null", {"assets": None}, {}),
            ("repro-uploaded-sha256-mismatch", None, {"assets": [bad_sha_asset]}),
            ("manifest-assets-missing-entry", {"assets": {mapping_name: base_assets[mapping_name]}}, {}),
            ("manifest-assets-extra-entry", {"assets": {**base_assets, "other.zip": base_assets[mapping_name]}}, {}),
            ("manifest-mapping-asset-mismatch", {"mapping_asset": {"size": 1, "sha256": "1" * 64}}, {}),
            (
                "manifest-checksum-mismatch",
                {"assets": {**base_assets, checksum_name: {"size": 10, "sha256": "2" * 64}}},
                {},
            ),
            ("duplicate-uploaded-asset", None, {"assets": [full_draft["assets"][0], full_draft["assets"][0]]}),
            (
                "duplicate-uploaded-and-starter",
                None,
                {"assets": [full_draft["assets"][0], {"id": 102, "name": mapping_name, "state": "starter", "size": 0}]},
            ),
            ("uploaded-size-mismatch", None, {"assets": [dict(full_draft["assets"][0], size=999999)]}),
            ("uploaded-size-bool", None, {"assets": [dict(full_draft["assets"][0], size=True)]}),
            ("uploaded-unknown-state", None, {"assets": [dict(full_draft["assets"][0], state="new")]}),
            ("starter-extra-name", None, {"assets": [{"id": 103, "name": "other.zip", "state": "starter", "size": 0}]}),
            ("starter-nonzero-size", None, {"assets": [{"id": 104, "name": metadata_name, "state": "starter", "size": 5}]}),
            ("starter-bool-size", None, {"assets": [{"id": 105, "name": metadata_name, "state": "starter", "size": False}]}),
            (
                "starter-with-digest",
                None,
                {"assets": [{"id": 106, "name": metadata_name, "state": "starter", "size": 0, "digest": "sha256:" + "0" * 64}]},
            ),
            ("starter-invalid-id-none", None, {"assets": [{"id": None, "name": metadata_name, "state": "starter", "size": 0}]}),
            ("starter-invalid-id-zero", None, {"assets": [{"id": 0, "name": metadata_name, "state": "starter", "size": 0}]}),
            ("starter-invalid-id-bool", None, {"assets": [{"id": True, "name": metadata_name, "state": "starter", "size": 0}]}),
            ("release-assets-none", None, {"assets": None}),
            ("release-assets-non-list", None, {"assets": {}}),
            ("release-assets-contains-none", None, {"assets": [None]}),
        ]
        for label, meta_patch, release_patch in abnormal_drafts:
            with self.subTest(abnormal_draft=label):
                row = self._clone_with_manifest(full_draft, meta_patch, release_patch)
                decision = next(life.plan_mappings([row], "app-qnn-mapping", now, lambda _: True))[1]
                self.assertEqual(decision, "hold")

    def test_draft_resume_handles_valid_starter_and_rejects_anomalies_before_mutation(self) -> None:
        orig_github = self.github

        def runner_with_asset_delete(cmd, env):
            method, path = cmd[3:5]
            if method == "DELETE" and "/releases/assets/" in path:
                orig_github.calls.append((method, path))
                asset_id = int(path.rsplit("/", 1)[1])
                for rel in orig_github.releases:
                    rel["assets"] = [a for a in rel.get("assets", []) if a.get("id") != asset_id]
                return subprocess.CompletedProcess(cmd, 0, "", "")
            return orig_github(cmd, env)

        # Create a 1-asset draft for PR #7 vc11.
        self.github.fail_asset = "-metadata.json"
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self._publish_mapping(channel="pr-7", code=11)
        self.github.fail_asset = ""
        base_draft = self.github.releases[-1]
        mapping_name = "kitsunescan-qnn-release-mapping.txt"
        metadata_name = "kitsunescan-qnn-release-mapping-metadata.json"
        valid_starter = {"id": 77, "name": metadata_name, "state": "starter", "size": 0}
        extra_asset = {
            "id": 88,
            "name": "other.zip",
            "state": "uploaded",
            "size": 12,
            "digest": "sha256:" + "f" * 64,
        }

        # Every anomalous draft must be rejected BEFORE any DELETE or POST asset mutation.
        anomalous_resumes = [
            ("extra-other-zip-with-starter", None, [base_draft["assets"][0], valid_starter, extra_asset]),
            ("duplicate-asset", None, [base_draft["assets"][0], base_draft["assets"][0]]),
            (
                "starter-plus-bad-sha-uploaded",
                None,
                [valid_starter, dict(base_draft["assets"][0], digest="sha256:" + "0" * 64)],
            ),
            ("starter-missing-id", None, [base_draft["assets"][0], {"name": metadata_name, "state": "starter", "size": 0}]),
            ("starter-bool-size", None, [base_draft["assets"][0], {"id": 77, "name": metadata_name, "state": "starter", "size": False}]),
            ("release-assets-none", None, None),
            ("malformed-staged-at-date-only", {"staged_at": "2026-12-20"}, base_draft["assets"][:1]),
            ("malformed-staged-at-overflow", {"staged_at": "0001-01-01T00:00:00+09:00"}, base_draft["assets"][:1]),
        ]
        for label, meta_patch, assets_override in anomalous_resumes:
            with self.subTest(anomalous_resume=label):
                self.github.releases = [self._clone_with_manifest(base_draft, meta_patch, {"assets": assets_override})]
                self.github.calls.clear()
                with self.assertRaisesRegex(life.LifecycleError, "Inconsistent"):
                    archiver.publish_private_mapping(
                        mapping_path=self.mapping,
                        release_apk=self.apk,
                        tag_prefix="app-qnn-mapping",
                        source_repo="sirarikako/KitsuneScan",
                        ref="refs/pull/7/merge",
                        sha="a" * 40,
                        build_sha="a" * 40,
                        source_ref="PR #7 (refs/heads/feat)",
                        run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
                        signing_mode="fixed",
                        version_name="0.1.0-dev-qnn+b11.aaaaaaa",
                        version_code="11",
                        built_at="2026-12-11T00:08:30Z",
                        require_delivery=True,
                        require_fixed_signing=True,
                        env=self.env,
                        runner=runner_with_asset_delete,
                    )
                self.assertTrue(all(method == "GET" for method, _ in self.github.calls))

        # Valid draft with 1 uploaded + 1 valid starter resumes cleanly: deletes starter, uploads missing 2, publishes.
        self.github.releases = [self._clone_with_manifest(base_draft, release_patch={"assets": [base_draft["assets"][0], valid_starter]})]
        self.github.calls.clear()
        self.assertTrue(
            archiver.publish_private_mapping(
                mapping_path=self.mapping,
                release_apk=self.apk,
                tag_prefix="app-qnn-mapping",
                source_repo="sirarikako/KitsuneScan",
                ref="refs/pull/7/merge",
                sha="a" * 40,
                build_sha="a" * 40,
                source_ref="PR #7 (refs/heads/feat)",
                run_url="https://github.com/sirarikako/KitsuneScan/actions/runs/42",
                signing_mode="fixed",
                version_name="0.1.0-dev-qnn+b11.aaaaaaa",
                version_code="11",
                built_at="2026-12-11T00:08:30Z",
                require_delivery=True,
                require_fixed_signing=True,
                env=self.env,
                runner=runner_with_asset_delete,
            )
        )
        delete_calls = [path for method, path in self.github.calls if method == "DELETE"]
        upload_calls = [path for method, path in self.github.calls if method == "POST" and "uploads.github.com" in path]
        self.assertEqual(delete_calls, [f"repos/{life.TARGET}/releases/assets/77"])
        self.assertEqual(len(upload_calls), 2)
        self.assertFalse(any(mapping_name in path for path in upload_calls))
        self.assertTrue(life.mapping_complete(self.github.releases[0], "app-qnn-mapping"))

    def test_timestamp_overflow_and_strict_mapping_time_validation(self) -> None:
        # Direct timestamp() overflow protection (including reproduced 0001-01-01T00:00:00+09:00).
        sentinel = life.datetime.max.replace(tzinfo=life.timezone.utc)
        self.assertEqual(life.timestamp("0001-01-01T00:00:00+09:00"), sentinel)
        self.assertEqual(life.timestamp("9999-12-31T23:59:59-09:00"), sentinel)

        # Normal records alongside abnormal timestamp records in the same inventory.
        self._publish_mapping(channel="main", code=10, built_at="2026-01-01T00:00:00Z")
        self._publish_mapping(channel="main", code=11, built_at="2026-02-01T00:00:00Z")
        self._publish_mapping(channel="main", code=12, built_at="2026-03-01T00:00:00Z")
        base_published = self.github.releases[0]

        self.github.fail_publish = True
        with self.assertRaisesRegex(life.LifecycleError, "503"):
            self._publish_mapping(channel="pr-9", code=30, built_at="2026-12-20T00:00:00Z")
        self.github.fail_publish = False
        base_draft = self.github.releases.pop()

        bad_timestamps = [
            ("repro-underflow", "0001-01-01T00:00:00+09:00"),
            ("overflow-utc", "9999-12-31T23:59:59-09:00"),
            ("date-only", "2026-01-01"),
            ("missing-timezone", "2026-01-01T00:00:00"),
            ("invalid-calendar-date", "2026-02-30T00:00:00Z"),
            ("garbage", "not-a-timestamp"),
        ]

        abnormal_rows = []
        next_id = 700
        for label, bad_ts in bad_timestamps:
            pub_tag = f"app-qnn-mapping-main-vc{next_id}"
            pub_row = self._clone_with_manifest(
                base_published,
                {"version_code": next_id, "apk_release_tag": f"app-qnn-main-vc{next_id}", "built_at": bad_ts},
                {"id": next_id, "tag_name": pub_tag},
            )
            abnormal_rows.append((f"pub-built-{label}", pub_tag, pub_row))
            next_id += 1

            pub_staged_tag = f"app-qnn-mapping-main-vc{next_id}"
            pub_staged_title = life.release_title(
                "KitsuneScan QNN Mapping", "main", next_id, "a" * 40, life.timestamp("2026-01-01T00:00:00Z")
            )
            pub_staged_row = self._clone_with_manifest(
                base_published,
                {"version_code": next_id, "apk_release_tag": f"app-qnn-main-vc{next_id}", "staged_at": bad_ts},
                {"id": next_id, "tag_name": pub_staged_tag, "name": pub_staged_title},
            )
            abnormal_rows.append((f"pub-staged-{label}", pub_staged_tag, pub_staged_row))
            next_id += 1

            draft_tag = f"app-qnn-mapping-pr-9-vc{next_id}"
            draft_title = life.release_title(
                "KitsuneScan QNN Mapping", "pr-9", next_id, "a" * 40, life.timestamp("2026-12-20T00:00:00Z")
            )
            draft_row = self._clone_with_manifest(
                base_draft,
                {"version_code": next_id, "apk_release_tag": f"app-qnn-pr-9-vc{next_id}", "staged_at": bad_ts},
                {"id": next_id, "tag_name": draft_tag, "name": draft_title},
            )
            abnormal_rows.append((f"draft-staged-{label}", draft_tag, draft_row))
            next_id += 1

        # Also test Beijing (UTC+8) title-conversion overflow on built_at for published & draft records.
        for kind, base_row, chan in (("pub", base_published, "main"), ("draft", base_draft, "pr-9")):
            tag = f"app-qnn-mapping-{chan}-vc{next_id}"
            row = self._clone_with_manifest(
                base_row,
                {
                    "version_code": next_id,
                    "apk_release_tag": f"app-qnn-{chan}-vc{next_id}",
                    "built_at": "9999-12-31T20:00:00Z",
                    "staged_at": "2026-12-20T00:00:00Z",
                },
                {"id": next_id, "tag_name": tag},
            )
            abnormal_rows.append((f"{kind}-built-overflow-beijing-title", tag, row))
            next_id += 1

        # Also verify a valid explicit non-Z timezone (+08:00) on draft staged_at is accepted for cleanup.
        valid_tz_draft = self._clone_with_manifest(
            base_draft,
            {"staged_at": "2026-12-20T08:00:00+08:00"},
            {"id": 999},
        )

        now = life.timestamp("2026-12-22T00:00:00Z")
        inventory = list(self.github.releases) + [row for _, _, row in abnormal_rows] + [valid_tz_draft]
        decisions = {
            r["tag_name"]: action
            for r, action, _ in life.plan_mappings(inventory, "app-qnn-mapping", now, lambda _: True)
        }

        for label, tag, _ in abnormal_rows:
            with self.subTest(case=label):
                self.assertEqual(decisions[tag], "hold")
        self.assertEqual(decisions["app-qnn-mapping-pr-9-vc30"], "delete")
        self.assertEqual(decisions["app-qnn-mapping-main-vc10"], "delete")
        self.assertEqual(decisions["app-qnn-mapping-main-vc11"], "keep")
        self.assertEqual(decisions["app-qnn-mapping-main-vc12"], "keep")


if __name__ == "__main__":
    unittest.main()
