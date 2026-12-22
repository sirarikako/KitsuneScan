"""Positive and negative tests for scripts/verify_apk_packaging.py."""
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

import verify_apk_packaging as verifier

SCRIPT = Path(__file__).resolve().parent / "verify_apk_packaging.py"

DEFAULT_QNN_LIBS = {
    "lib/arm64-v8a/librestoration_blend.so": b"\x7fELFblend",
    "lib/arm64-v8a/libQnnHtp.so": b"\x7fELFhtp",
    "lib/arm64-v8a/libQnnHtpPrepare.so": b"\x7fELFprep",
    "lib/arm64-v8a/libQnnSystem.so": b"\x7fELFsys",
    "lib/arm64-v8a/libQnnHtpV79Skel.so": b"\x7fELFskel79",
    "lib/arm64-v8a/libQnnHtpV79Stub.so": b"\x7fELFstub79",
}


def write_apk(path: Path, entries: dict[str, bytes] | list[tuple[str, bytes]]) -> Path:
    items = entries.items() if isinstance(entries, dict) else entries
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for name, content in items:
                zf.writestr(name, content)
    return path


def run_cli(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        capture_output=True,
        text=True,
        check=False,
    )


class VerifyApkPackagingTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def _standard_debug_entries(self) -> dict[str, bytes]:
        return {
            "classes.dex": b"dex-debug",
            "lib/arm64-v8a/librestoration_blend.so": b"\x7fELF-arm64",
            "lib/x86_64/librestoration_blend.so": b"\x7fELF-x86_64",
        }

    def _standard_release_entries(self) -> dict[str, bytes]:
        return {
            "classes.dex": b"dex-release-1",
            "classes2.dex": b"dex-release-2",
            "lib/arm64-v8a/librestoration_blend.so": b"\x7fELF-arm64",
        }

    def _standard_release_emu_entries(self) -> dict[str, bytes]:
        return {
            "classes.dex": b"dex-release-1",
            "classes2.dex": b"dex-release-2",
            "lib/arm64-v8a/librestoration_blend.so": b"\x7fELF-arm64",
            "lib/x86_64/librestoration_blend.so": b"\x7fELF-x86_64",
        }

    def _qnn_entries(self) -> dict[str, bytes]:
        return {
            "classes.dex": b"dex-qnn",
            **DEFAULT_QNN_LIBS,
        }

    def test_standard_suite_passes_via_cli(self) -> None:
        debug = write_apk(self.root / "debug.apk", self._standard_debug_entries())
        release = write_apk(self.root / "release.apk", self._standard_release_entries())
        emu = write_apk(self.root / "release-emu.apk", self._standard_release_emu_entries())

        res = run_cli(
            "verify-standard",
            "--debug-apk", str(debug),
            "--release-apk", str(release),
            "--release-emulator-apk", str(emu),
        )
        self.assertEqual(res.returncode, 0, msg=res.stderr)
        self.assertIn("Verified Standard APK native packaging", res.stdout)

    def test_qnn_suite_default_v79_and_custom_archs_pass(self) -> None:
        debug = write_apk(self.root / "qnn-debug.apk", self._qnn_entries())
        release = write_apk(self.root / "qnn-release.apk", self._qnn_entries())
        res = run_cli("verify-qnn", "--debug-apk", str(debug), "--release-apk", str(release))
        self.assertEqual(res.returncode, 0, msg=res.stderr)

        custom_entries = dict(self._qnn_entries())
        custom_entries["lib/arm64-v8a/libQnnHtpV73Skel.so"] = b"\x7fELFskel73"
        custom_entries["lib/arm64-v8a/libQnnHtpV73Stub.so"] = b"\x7fELFstub73"
        custom_apk = write_apk(self.root / "qnn-v73-v79.apk", custom_entries)
        self.assertEqual(
            verifier.verify_apk(custom_apk, "qnn-release", qnn_htp_archs="V73,V79"),
            [],
        )
        # Same custom APK must fail under default V79-only rule.
        errs = verifier.verify_apk(custom_apk, "qnn-release", qnn_htp_archs="V79")
        self.assertTrue(any("libQnnHtpV73Skel.so" in e for e in errs))
        self.assertTrue(any("libQnnHtpV73Stub.so" in e for e in errs))

        all_entries = dict(custom_entries)
        all_entries["lib/arm64-v8a/libQnnGpu.so"] = b"\x7fELFgpu"
        all_entries["lib/arm64-v8a/libQnnDsp.so"] = b"\x7fELFdsp"
        all_apk = write_apk(self.root / "qnn-all.apk", all_entries)
        self.assertEqual(
            verifier.verify_apk(all_apk, "qnn-release", qnn_htp_archs="all"),
            [],
        )

    def test_standard_rejects_forbidden_qnn_libraries_with_nonzero_exit(self) -> None:
        cases = [
            ("standard-debug", self._standard_debug_entries(), "lib/arm64-v8a/libQnnHtp.so"),
            ("standard-release", self._standard_release_entries(), "lib/arm64-v8a/libQnnSystem.so"),
            ("standard-release-emulator", self._standard_release_emu_entries(), "lib/x86_64/libQnnHtpPrepare.so"),
            ("standard-release", self._standard_release_entries(), "assets/libqnn_sneaky.so"),
        ]
        for idx, (profile, base_entries, bad_path) in enumerate(cases):
            with self.subTest(profile=profile, bad_path=bad_path):
                entries = dict(base_entries)
                entries[bad_path] = b"\x7fELFbad"
                apk = write_apk(self.root / f"std-qnn-{idx}.apk", entries)
                res = run_cli("verify-apk", "--profile", profile, str(apk))
                self.assertNotEqual(res.returncode, 0)
                self.assertIn("forbidden QNN", res.stderr)

    def test_qnn_rejects_unlisted_qnn_libraries_with_nonzero_exit(self) -> None:
        forbidden = [
            "lib/arm64-v8a/libQnnGpu.so",
            "lib/arm64-v8a/libQnnDsp.so",
            "lib/arm64-v8a/libQnnDspV66Skel.so",
            "lib/arm64-v8a/libQnnDspV66Stub.so",
            "lib/arm64-v8a/libQnnHtpV68Skel.so",
            "lib/arm64-v8a/libQnnHtpV69Stub.so",
            "lib/arm64-v8a/libQnnHtpV73Skel.so",
            "lib/arm64-v8a/libQnnHtpV75Stub.so",
            "lib/arm64-v8a/libQnnUnknownFuture.so",
        ]
        for idx, bad_lib in enumerate(forbidden):
            with self.subTest(bad_lib=bad_lib):
                entries = dict(self._qnn_entries())
                entries[bad_lib] = b"\x7fELFextra"
                apk = write_apk(self.root / f"qnn-extra-{idx}.apk", entries)
                res = run_cli("verify-apk", "--profile", "qnn-release", str(apk))
                self.assertNotEqual(res.returncode, 0)
                self.assertIn(bad_lib, res.stderr)

    def test_missing_required_libraries_fail(self) -> None:
        # Missing librestoration_blend.so in standard-release
        apk_no_blend = write_apk(
            self.root / "no-blend.apk",
            {"classes.dex": b"dex", "lib/arm64-v8a/libother.so": b"\x7fELF"},
        )
        res = run_cli("verify-apk", "--profile", "standard-release", str(apk_no_blend))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("lib/arm64-v8a/librestoration_blend.so", res.stderr)

        # Missing each required QNN V79 library one by one
        for req_lib in DEFAULT_QNN_LIBS:
            with self.subTest(missing=req_lib):
                entries = dict(self._qnn_entries())
                del entries[req_lib]
                apk = write_apk(self.root / f"qnn-missing-{Path(req_lib).name}.apk", entries)
                res = run_cli("verify-apk", "--profile", "qnn-debug", str(apk))
                self.assertNotEqual(res.returncode, 0)
                self.assertIn(req_lib, res.stderr)

    def test_abi_violations_fail(self) -> None:
        # x86_64 leaked into standard-release
        std_rel_x86 = write_apk(self.root / "std-rel-x86.apk", self._standard_release_emu_entries())
        res = run_cli("verify-apk", "--profile", "standard-release", str(std_rel_x86))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("forbidden ABI 'x86_64'", res.stderr)

        # x86_64 leaked into qnn-release
        qnn_x86_entries = dict(self._qnn_entries())
        qnn_x86_entries["lib/x86_64/librestoration_blend.so"] = b"\x7fELF-x86"
        qnn_x86 = write_apk(self.root / "qnn-x86.apk", qnn_x86_entries)
        res = run_cli("verify-apk", "--profile", "qnn-release", str(qnn_x86))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("forbidden ABI 'x86_64'", res.stderr)

        # Missing x86_64 in standard-debug and standard-release-emulator
        arm64_only = write_apk(self.root / "arm64-only.apk", self._standard_release_entries())
        for profile in ("standard-debug", "standard-release-emulator"):
            res = run_cli("verify-apk", "--profile", profile, str(arm64_only))
            self.assertNotEqual(res.returncode, 0)
            self.assertIn("missing required ABI 'x86_64'", res.stderr)

        # Unexpected armeabi-v7a ABI
        v7a_entries = dict(self._standard_release_entries())
        v7a_entries["lib/armeabi-v7a/libfoo.so"] = b"\x7fELF-v7a"
        v7a_apk = write_apk(self.root / "v7a.apk", v7a_entries)
        res = run_cli("verify-apk", "--profile", "standard-release", str(v7a_apk))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("forbidden ABI 'armeabi-v7a'", res.stderr)

        # No lib/ directory at all
        no_libs = write_apk(self.root / "no-libs.apk", {"classes.dex": b"dex"})
        res = run_cli("verify-apk", "--profile", "standard-release", str(no_libs))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("missing required ABI 'arm64-v8a'", res.stderr)

    def test_corrupted_missing_empty_and_duplicate_apks_fail(self) -> None:
        # Missing file
        res = run_cli("verify-apk", "--profile", "standard-release", str(self.root / "does-not-exist.apk"))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("not found", res.stderr)

        # Non-zip garbage
        garbage = self.root / "garbage.apk"
        garbage.write_bytes(b"not-a-zip-archive-at-all")
        res = run_cli("verify-apk", "--profile", "standard-release", str(garbage))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("failed to open APK archive", res.stderr)

        # Corrupted CRC inside a ZIP archive (flips payload byte in stored entry)
        crc_bad = self.root / "crc-bad.apk"
        with zipfile.ZipFile(crc_bad, "w", compression=zipfile.ZIP_STORED) as zf:
            zf.writestr("classes.dex", b"DEX_PAYLOAD_1234567890")
            zf.writestr("lib/arm64-v8a/librestoration_blend.so", b"\x7fELF_BLEND_CONTENT")
        raw = bytearray(crc_bad.read_bytes())
        idx = raw.index(b"BLEND_CONTENT")
        raw[idx] ^= 0xFF
        crc_bad.write_bytes(bytes(raw))
        res = run_cli("verify-apk", "--profile", "standard-release", str(crc_bad))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("corrupted ZIP entry", res.stderr)

        # Empty 0-byte .so
        empty_so = write_apk(
            self.root / "empty-so.apk",
            {"classes.dex": b"dex", "lib/arm64-v8a/librestoration_blend.so": b""},
        )
        res = run_cli("verify-apk", "--profile", "standard-release", str(empty_so))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("empty native library entry", res.stderr)

        # Duplicate lib/ entry
        dup_apk = write_apk(
            self.root / "dup-lib.apk",
            [
                ("classes.dex", b"dex"),
                ("lib/arm64-v8a/librestoration_blend.so", b"\x7fELF-1"),
                ("lib/arm64-v8a/librestoration_blend.so", b"\x7fELF-2"),
            ],
        )
        res = run_cli("verify-apk", "--profile", "standard-release", str(dup_apk))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("duplicate native library entry", res.stderr)

    def test_dex_consistency_negative_cases(self) -> None:
        release = write_apk(self.root / "r1.apk", self._standard_release_entries())

        # Mismatched DEX content
        diff_entries = dict(self._standard_release_emu_entries())
        diff_entries["classes2.dex"] = b"dex-release-DIFFERENT"
        emu_diff = write_apk(self.root / "r-diff.apk", diff_entries)
        res = run_cli("compare-dex", str(release), str(emu_diff))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("DEX mismatch", res.stderr)

        # Missing DEX files altogether
        no_dex = write_apk(
            self.root / "no-dex.apk",
            {"lib/arm64-v8a/librestoration_blend.so": b"\x7fELF"},
        )
        res = run_cli("compare-dex", str(release), str(no_dex))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("no .dex files found", res.stderr)

        # Invalid qnnHtpArchs arguments
        qnn = write_apk(self.root / "qnn.apk", self._qnn_entries())
        for bad_archs in ("V99", "", "   ", ",,,"):
            with self.subTest(bad_archs=bad_archs):
                res = run_cli("verify-apk", "--profile", "qnn-release", "--qnn-htp-archs", bad_archs, str(qnn))
                self.assertNotEqual(res.returncode, 0)

    def test_edge_cases_empty_zip_nested_lib_uppercase_so_and_mixed_case_archs(self) -> None:
        # 0-entry empty ZIP archive
        empty_zip = write_apk(self.root / "empty.apk", {})
        res = run_cli("verify-apk", "--profile", "standard-release", str(empty_zip))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("empty", res.stderr)

        # Nested path under lib/
        nested_entries = dict(self._standard_release_entries())
        nested_entries["lib/arm64-v8a/sub/libnested.so"] = b"\x7fELF"
        nested_apk = write_apk(self.root / "nested.apk", nested_entries)
        errs = verifier.verify_apk(nested_apk, "standard-release")
        self.assertTrue(any("unexpected native library path layout" in e for e in errs))

        # Empty uppercase .SO entry
        upper_empty = dict(self._standard_release_entries())
        upper_empty["lib/arm64-v8a/libEmpty.SO"] = b""
        upper_apk = write_apk(self.root / "upper-empty.apk", upper_empty)
        errs = verifier.verify_apk(upper_apk, "standard-release")
        self.assertTrue(any("empty native library entry" in e for e in errs))

        # Mixed-case qnnHtpArchs ('v73, V79' and 'ALL')
        custom_entries = dict(self._qnn_entries())
        custom_entries["lib/arm64-v8a/libQnnHtpV73Skel.so"] = b"\x7fELFskel73"
        custom_entries["lib/arm64-v8a/libQnnHtpV73Stub.so"] = b"\x7fELFstub73"
        custom_apk = write_apk(self.root / "qnn-mixed.apk", custom_entries)
        self.assertEqual(verifier.verify_apk(custom_apk, "qnn-release", qnn_htp_archs="v73, V79"), [])
        self.assertEqual(verifier.verify_apk(custom_apk, "qnn-release", qnn_htp_archs="ALL"), [])


if __name__ == "__main__":
    unittest.main()
