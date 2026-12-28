"""Verify KitsuneScan APK native library packaging, ABI isolation, QNN allowlist, and DEX parity."""
from __future__ import annotations

import argparse
import hashlib
import re
import sys
import zipfile
import zlib
from pathlib import Path
from typing import Sequence

KNOWN_QNN_HTP_ARCHS = ("V68", "V69", "V73", "V75", "V79")
DEFAULT_QNN_HTP_ARCHS = ",".join(KNOWN_QNN_HTP_ARCHS)
REQUIRED_CORE_LIB = "librestoration_blend.so"
QNN_BASE_LIBS = (
    "libQnnHtp.so",
    "libQnnHtpPrepare.so",
    "libQnnSystem.so",
)
QNN_NAME_RE = re.compile(r"libqnn", re.IGNORECASE)

PROFILES: dict[str, dict[str, object]] = {
    "standard-debug": {
        "abis": frozenset({"arm64-v8a", "x86_64"}),
        "qnn_policy": "forbid",
    },
    "standard-release": {
        "abis": frozenset({"arm64-v8a"}),
        "qnn_policy": "forbid",
    },
    "standard-release-emulator": {
        "abis": frozenset({"arm64-v8a", "x86_64"}),
        "qnn_policy": "forbid",
    },
    "qnn-debug": {
        "abis": frozenset({"arm64-v8a"}),
        "qnn_policy": "allowlist",
    },
    "qnn-release": {
        "abis": frozenset({"arm64-v8a"}),
        "qnn_policy": "allowlist",
    },
}


def parse_qnn_htp_archs(raw: str) -> tuple[str, ...] | None:
    """Parse Gradle-compatible qnnHtpArchs ('all' or comma-separated subset of KNOWN_QNN_HTP_ARCHS)."""
    text = raw.strip()
    if not text:
        raise ValueError(
            f"Empty qnnHtpArchs; expected 'all' or comma-separated values from {list(KNOWN_QNN_HTP_ARCHS)}"
        )
    if text.lower() == "all":
        return None
    selected: list[str] = []
    seen: set[str] = set()
    for part in text.split(","):
        arch = part.strip().upper()
        if not arch:
            continue
        if arch not in KNOWN_QNN_HTP_ARCHS:
            raise ValueError(
                f"Unsupported qnnHtpArchs={raw!r}; expected 'all' or comma-separated values from {list(KNOWN_QNN_HTP_ARCHS)}"
            )
        if arch not in seen:
            seen.add(arch)
            selected.append(arch)
    if not selected:
        raise ValueError(
            f"Empty qnnHtpArchs={raw!r}; expected 'all' or comma-separated values from {list(KNOWN_QNN_HTP_ARCHS)}"
        )
    return tuple(selected)


def expected_qnn_libs(selected_archs: tuple[str, ...] | None) -> tuple[frozenset[str], frozenset[str] | None]:
    """Return (required_paths, allowed_paths_or_none_for_all) under lib/arm64-v8a/."""
    required_names = list(QNN_BASE_LIBS)
    if selected_archs is None:
        required_names.extend(("libQnnHtpV79Skel.so", "libQnnHtpV79Stub.so"))
        return frozenset(f"lib/arm64-v8a/{name}" for name in required_names), None
    for arch in selected_archs:
        required_names.append(f"libQnnHtp{arch}Skel.so")
        required_names.append(f"libQnnHtp{arch}Stub.so")
    paths = frozenset(f"lib/arm64-v8a/{name}" for name in required_names)
    return paths, paths


def _open_and_check_zip(path: Path) -> tuple[zipfile.ZipFile | None, list[str]]:
    if not path.is_file():
        return None, [f"{path}: APK file not found or not a regular file"]
    try:
        archive = zipfile.ZipFile(path, "r")
    except (OSError, zipfile.BadZipFile, zipfile.LargeZipFile) as exc:
        return None, [f"{path}: failed to open APK archive ({type(exc).__name__}: {exc})"]
    try:
        bad_member = archive.testzip()
    except (OSError, zipfile.BadZipFile, zipfile.LargeZipFile, zlib.error, RuntimeError) as exc:
        archive.close()
        return None, [f"{path}: corrupted APK archive ({type(exc).__name__}: {exc})"]
    if bad_member is not None:
        archive.close()
        return None, [f"{path}: corrupted ZIP entry detected: {bad_member}"]
    return archive, []


def verify_apk(path: Path, profile: str, *, qnn_htp_archs: str = DEFAULT_QNN_HTP_ARCHS) -> list[str]:
    """Verify native library ABIs, required libraries, and QNN isolation/allowlist for a single APK."""
    if profile not in PROFILES:
        return [f"{path}: unknown profile {profile!r}; expected one of {sorted(PROFILES)}"]

    spec = PROFILES[profile]
    expected_abis: frozenset[str] = spec["abis"]  # type: ignore[assignment]
    qnn_policy: str = spec["qnn_policy"]  # type: ignore[assignment]

    selected_archs: tuple[str, ...] | None = None
    if qnn_policy == "allowlist":
        try:
            selected_archs = parse_qnn_htp_archs(qnn_htp_archs)
        except ValueError as exc:
            return [f"{path}: {exc}"]

    archive, errors = _open_and_check_zip(path)
    if archive is None:
        return errors

    with archive:
        infos = archive.infolist()
        if not infos:
            return [f"{path}: APK archive is empty"]

        seen_lib_entries: set[str] = set()
        found_abis: set[str] = set()
        all_entries: list[str] = []

        for info in infos:
            name = info.filename
            all_entries.append(name)
            if name.startswith("lib/") and not name.endswith("/"):
                if name in seen_lib_entries:
                    errors.append(f"{path}: duplicate native library entry {name}")
                    continue
                seen_lib_entries.add(name)
                parts = name.split("/")
                if len(parts) != 3 or not parts[1] or not parts[2]:
                    errors.append(f"{path}: unexpected native library path layout: {name}")
                    continue
                abi, filename = parts[1], parts[2]
                found_abis.add(abi)
                if abi not in expected_abis:
                    errors.append(
                        f"{path}: forbidden ABI {abi!r} for {profile} (entry: {name}; allowed: {sorted(expected_abis)})"
                    )
                if filename.lower().endswith(".so") and info.file_size <= 0:
                    errors.append(f"{path}: empty native library entry {name}")

        missing_abis = sorted(expected_abis - found_abis)
        for abi in missing_abis:
            errors.append(f"{path}: missing required ABI {abi!r} for {profile}")

        for abi in sorted(expected_abis):
            required_core = f"lib/{abi}/{REQUIRED_CORE_LIB}"
            if required_core not in seen_lib_entries:
                errors.append(f"{path}: missing required native library {required_core}")

        qnn_entries = sorted({name for name in all_entries if QNN_NAME_RE.search(name)})
        if qnn_policy == "forbid":
            for entry in qnn_entries:
                errors.append(f"{path}: forbidden QNN library/asset in {profile}: {entry}")
        elif qnn_policy == "allowlist":
            required_qnn, allowed_qnn = expected_qnn_libs(selected_archs)
            for req in sorted(required_qnn):
                if req not in seen_lib_entries:
                    errors.append(f"{path}: missing required QNN library {req}")
            for entry in qnn_entries:
                if allowed_qnn is not None:
                    if entry not in allowed_qnn:
                        errors.append(
                            f"{path}: unexpected/forbidden QNN entry {entry} for qnnHtpArchs={qnn_htp_archs!r}"
                        )
                else:
                    if not entry.startswith("lib/arm64-v8a/") or not entry.endswith(".so"):
                        errors.append(
                            f"{path}: unexpected QNN entry outside lib/arm64-v8a/*.so: {entry}"
                        )

    return errors


def dex_hashes(path: Path) -> tuple[dict[str, str] | None, list[str]]:
    """Return {dex_entry: sha256_hex} for all .dex entries in an APK after integrity verification."""
    archive, errors = _open_and_check_zip(path)
    if archive is None:
        return None, errors

    hashes: dict[str, str] = {}
    with archive:
        for info in archive.infolist():
            name = info.filename
            if not name.endswith(".dex"):
                continue
            if name in hashes:
                return None, [f"{path}: duplicate DEX entry {name}"]
            try:
                data = archive.read(info)
            except (OSError, zipfile.BadZipFile, zlib.error, RuntimeError) as exc:
                return None, [f"{path}: failed to read DEX entry {name} ({type(exc).__name__}: {exc})"]
            if not data:
                return None, [f"{path}: empty DEX entry {name}"]
            hashes[name] = hashlib.sha256(data).hexdigest()
    if not hashes:
        return None, [f"{path}: no .dex files found in APK"]
    return dict(sorted(hashes.items())), []


def verify_dex_consistency(apk_a: Path, apk_b: Path) -> tuple[dict[str, str] | None, list[str]]:
    """Verify two Release APKs contain byte-for-byte identical DEX files."""
    hashes_a, errors_a = dex_hashes(apk_a)
    hashes_b, errors_b = dex_hashes(apk_b)
    errors = errors_a + errors_b
    if errors or hashes_a is None or hashes_b is None:
        return None, errors
    if hashes_a != hashes_b:
        return None, [
            f"DEX mismatch between {apk_a} and {apk_b}: {hashes_a} vs {hashes_b}"
        ]
    return hashes_a, []


def verify_standard_suite(debug_apk: Path, release_apk: Path, release_emulator_apk: Path) -> list[str]:
    """Verify all three Standard APKs plus Release / Emulator Release DEX parity."""
    errors: list[str] = []
    errors.extend(verify_apk(debug_apk, "standard-debug"))
    errors.extend(verify_apk(release_apk, "standard-release"))
    errors.extend(verify_apk(release_emulator_apk, "standard-release-emulator"))
    dex_map, dex_errors = verify_dex_consistency(release_apk, release_emulator_apk)
    errors.extend(dex_errors)
    if not errors and dex_map is not None:
        print(
            f"Verified Standard APK native packaging (debug, release, release-emulator) "
            f"and identical R8 DEX ({len(dex_map)} files)."
        )
    return errors


def verify_qnn_suite(debug_apk: Path, release_apk: Path, *, qnn_htp_archs: str = DEFAULT_QNN_HTP_ARCHS) -> list[str]:
    """Verify QNN Debug and Release APKs against ABI and QNN HTP allowlist rules."""
    errors: list[str] = []
    errors.extend(verify_apk(debug_apk, "qnn-debug", qnn_htp_archs=qnn_htp_archs))
    errors.extend(verify_apk(release_apk, "qnn-release", qnn_htp_archs=qnn_htp_archs))
    if not errors:
        print(
            f"Verified QNN APK native packaging (debug, release) for qnnHtpArchs={qnn_htp_archs}."
        )
    return errors


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_single = sub.add_parser("verify-apk", help="Verify a single APK against a packaging profile")
    p_single.add_argument("--profile", required=True, choices=sorted(PROFILES))
    p_single.add_argument("--qnn-htp-archs", default=DEFAULT_QNN_HTP_ARCHS)
    p_single.add_argument("apk", type=Path)

    p_std = sub.add_parser("verify-standard", help="Verify Standard Debug, Release, Emulator Release, and DEX parity")
    p_std.add_argument("--debug-apk", type=Path, required=True)
    p_std.add_argument("--release-apk", type=Path, required=True)
    p_std.add_argument("--release-emulator-apk", type=Path, required=True)

    p_qnn = sub.add_parser("verify-qnn", help="Verify QNN Debug and Release APKs")
    p_qnn.add_argument("--debug-apk", type=Path, required=True)
    p_qnn.add_argument("--release-apk", type=Path, required=True)
    p_qnn.add_argument("--qnn-htp-archs", default=DEFAULT_QNN_HTP_ARCHS)

    p_dex = sub.add_parser("compare-dex", help="Verify identical DEX files between two APKs")
    p_dex.add_argument("apk_a", type=Path)
    p_dex.add_argument("apk_b", type=Path)

    args = parser.parse_args(argv)
    if args.command == "verify-apk":
        errors = verify_apk(args.apk, args.profile, qnn_htp_archs=args.qnn_htp_archs)
        if not errors:
            print(f"Verified {args.apk} against profile {args.profile}.")
    elif args.command == "verify-standard":
        errors = verify_standard_suite(args.debug_apk, args.release_apk, args.release_emulator_apk)
    elif args.command == "verify-qnn":
        errors = verify_qnn_suite(args.debug_apk, args.release_apk, qnn_htp_archs=args.qnn_htp_archs)
    else:
        dex_map, errors = verify_dex_consistency(args.apk_a, args.apk_b)
        if not errors and dex_map is not None:
            print(f"Verified identical DEX ({len(dex_map)} files) between {args.apk_a} and {args.apk_b}.")

    for err in errors:
        print(f"::error::{err}", file=sys.stderr)
    return 1 if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
