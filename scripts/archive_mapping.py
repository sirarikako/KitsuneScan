"""Validate, stage, and privately archive R8 mapping.txt bundles with APK provenance."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
from urllib.parse import urlencode

from release_lifecycle import (
    MAPPING_MANIFEST,
    MAPPING_PRODUCTS,
    MAPPING_RETENTION_DAYS,
    PRODUCTS,
    SHA,
    TARGET,
    LifecycleError,
    api,
    channel_for_ref,
    contains_commit,
    current,
    error_message,
    managed_tag,
    mapping_complete,
    mapping_identity_matches,
    mapping_manifest,
    release_title,
)
from verify_apk_packaging import dex_hashes

ALLOWED_VARIANTS = frozenset({"standardRelease", "qnnRelease"})
SAFE_BASENAME_RE = re.compile(r"^[A-Za-z0-9._-]+$")


def _validate_safe_basename(name: str, label: str) -> None:
    if not name or name in (".", "..") or ".." in name or not SAFE_BASENAME_RE.fullmatch(name):
        raise LifecycleError(f"Invalid {label} filename: {name!r}")


def file_metadata(path: Path) -> dict[str, object]:
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {"size": path.stat().st_size, "sha256": digest}


def validate_mapping_file(path: Path) -> dict[str, object]:
    """Ensure mapping.txt exists, is non-empty UTF-8 text, and contains R8/ProGuard mapping lines."""
    if not path.is_file():
        raise LifecycleError(f"Release mapping file is missing: {path}")
    size = path.stat().st_size
    if size <= 0:
        raise LifecycleError(f"Release mapping file is empty: {path}")

    has_mapping_line = False
    non_whitespace_lines = 0
    try:
        with path.open("r", encoding="utf-8") as stream:
            for line in stream:
                stripped = line.strip()
                if not stripped:
                    continue
                non_whitespace_lines += 1
                if not stripped.startswith("#") and " -> " in stripped:
                    has_mapping_line = True
    except UnicodeDecodeError as exc:
        raise LifecycleError(f"Release mapping file is not valid UTF-8 text: {path} ({exc})") from exc
    except OSError as exc:
        raise LifecycleError(f"Failed to read release mapping file {path}: {exc}") from exc

    if non_whitespace_lines == 0:
        raise LifecycleError(f"Release mapping file contains only whitespace: {path}")
    if not has_mapping_line:
        raise LifecycleError(f"Release mapping file contains no R8/ProGuard ' -> ' mappings: {path}")

    return file_metadata(path)


def stage_mapping_bundle(
    *,
    mapping_path: Path,
    apk_path: Path,
    out_dir: Path,
    variant: str,
    mapping_name: str,
    metadata_name: str,
    checksum_name: str,
    git_sha: str,
    build_sha: str,
    source_ref: str,
    version_name: str,
    version_code: str,
    apk_name: str,
    run_url: str,
    built_at: str,
    retention_days: int,
    apk_release_tag: str = "",
) -> dict[str, object]:
    """Validate mapping.txt and delivered APK, then write mapping, metadata JSON, and SHA-256 checksums."""
    if variant not in ALLOWED_VARIANTS:
        raise LifecycleError(f"Unsupported mapping variant {variant!r}; expected one of {sorted(ALLOWED_VARIANTS)}")
    _validate_safe_basename(mapping_name, "mapping_name")
    _validate_safe_basename(metadata_name, "metadata_name")
    _validate_safe_basename(checksum_name, "checksum_name")
    if len({mapping_name, metadata_name, checksum_name}) != 3:
        raise LifecycleError("mapping_name, metadata_name, and checksum_name must be distinct")
    if not SHA.fullmatch(git_sha) or not SHA.fullmatch(build_sha):
        raise LifecycleError("Mapping archival requires valid 40-character git_sha and build_sha")
    if not re.fullmatch(r"[1-9][0-9]*", str(version_code)) or not version_name.strip():
        raise LifecycleError("Mapping archival requires valid version_name and numeric version_code")
    if not apk_name.strip() or not source_ref.strip():
        raise LifecycleError("Mapping archival requires apk_name and source_ref")
    if not re.fullmatch(r"https://github\.com/[^/]+/[^/]+/actions/runs/[1-9][0-9]*", run_url):
        raise LifecycleError("Mapping archival requires a valid GitHub Actions run URL")
    try:
        datetime.strptime(built_at, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    except ValueError as exc:
        raise LifecycleError(f"Invalid built_at timestamp: {built_at!r}") from exc
    if retention_days <= 0:
        raise LifecycleError("retention_days must be positive")

    mapping_meta = validate_mapping_file(mapping_path)
    if not apk_path.is_file() or apk_path.stat().st_size <= 0:
        raise LifecycleError(f"Delivered Release APK is missing or empty: {apk_path}")
    dex_map, dex_errors = dex_hashes(apk_path)
    if dex_errors or dex_map is None:
        raise LifecycleError(f"Delivered Release APK failed integrity/DEX check: {'; '.join(dex_errors)}")
    apk_meta = file_metadata(apk_path)

    out_dir.mkdir(parents=True, exist_ok=True)
    staged_mapping = out_dir / mapping_name
    if mapping_path.resolve() != staged_mapping.resolve():
        shutil.copyfile(mapping_path, staged_mapping)

    metadata: dict[str, object] = {
        "schema_version": 1,
        "variant": variant,
        "git_sha": git_sha,
        "build_sha": build_sha,
        "source_ref": source_ref,
        "version_name": version_name,
        "version_code": int(version_code),
        "apk_filename": apk_name,
        "apk_sha256": apk_meta["sha256"],
        "apk_size": apk_meta["size"],
        "dex_sha256": dex_map,
        "mapping_filename": mapping_name,
        "mapping_sha256": mapping_meta["sha256"],
        "mapping_size": mapping_meta["size"],
        "built_at": built_at,
        "run_url": run_url,
        "retention_days": retention_days,
    }
    if apk_release_tag:
        metadata["apk_release_tag"] = apk_release_tag

    staged_metadata = out_dir / metadata_name
    staged_metadata.write_text(json.dumps(metadata, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    metadata_meta = file_metadata(staged_metadata)

    checksums_text = (
        f"{mapping_meta['sha256']}  {mapping_name}\n"
        f"{metadata_meta['sha256']}  {metadata_name}\n"
    )
    staged_checksum = out_dir / checksum_name
    staged_checksum.write_text(checksums_text, encoding="utf-8")
    checksum_meta = file_metadata(staged_checksum)

    return {
        "metadata": metadata,
        "checksums_text": checksums_text,
        "assets": {
            mapping_name: mapping_meta,
            metadata_name: metadata_meta,
            checksum_name: checksum_meta,
        },
    }


def publish_private_mapping(
    *,
    mapping_path: Path,
    release_apk: Path,
    tag_prefix: str,
    source_repo: str,
    ref: str,
    sha: str,
    build_sha: str,
    source_ref: str,
    run_url: str,
    signing_mode: str,
    version_name: str,
    version_code: str,
    built_at: str = "",
    require_delivery: bool = False,
    require_fixed_signing: bool = False,
    env=None,
    runner=None,
) -> bool:
    """Publish a verified QNN Release R8 mapping bundle to the owner's private repository."""
    env = os.environ if env is None else env
    token = env.get("PRIVATE_RELEASE_TOKEN", "").strip()
    repo = env.get("PRIVATE_RELEASE_REPO", "").strip()
    if not repo and not token and not require_delivery:
        print("Private delivery configuration absent; skipping mapping archive upload.")
        return False
    if repo != TARGET or not token:
        raise LifecycleError("Private mapping archive requires the configured owner repository and token")
    product = MAPPING_PRODUCTS.get(tag_prefix)
    if not product or source_repo != product[0]:
        raise LifecycleError("Source repository and mapping archive prefix must match")
    _, display_name, asset_prefix, apk_prefix, variant = product
    apk_asset_prefix = PRODUCTS[apk_prefix][2]
    if (require_fixed_signing or token) and signing_mode != "fixed":
        raise LifecycleError("Private QNN mapping archive requires fixed signing")
    channel = channel_for_ref(ref)
    if (
        not re.fullmatch(r"[1-9][0-9]*", version_code)
        or not version_name
        or not SHA.fullmatch(sha)
        or not SHA.fullmatch(build_sha)
        or (channel == "main" and sha != build_sha)
        or not re.fullmatch(rf"https://github\.com/{re.escape(source_repo)}/actions/runs/[1-9][0-9]*", run_url)
    ):
        raise LifecycleError("Invalid mapping archive version or provenance")

    built_at = built_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    build_time = datetime.strptime(built_at, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    code = int(version_code)
    prerelease = channel != "main"
    retention_days = MAPPING_RETENTION_DAYS["main" if channel == "main" else "pr"]
    tag = f"{tag_prefix}-{channel}-vc{code}"
    apk_release_tag = f"{apk_prefix}-{channel}-vc{code}"
    apk_filename = f"{apk_asset_prefix}-release.apk"
    label = f"PR #{channel[3:]}" if prerelease else "main"
    title = release_title(display_name, channel, code, sha, build_time)

    def request(path, **kwargs):
        return api(path, token, runner=runner, **kwargs)

    root = f"repos/{repo}"
    if request(root).get("private") is not True:
        raise LifecycleError("Refusing mapping upload: target repository is not private")

    def inventory():
        return [r for page in request(f"{root}/releases?per_page=100", paginate=True) for r in page]

    source_token = env.get("SOURCE_TOKEN", "")

    def eligible():
        if not prerelease:
            tip = api(f"repos/{source_repo}/git/ref/heads/main", source_token, runner=runner)["object"]["sha"]
            if not SHA.fullmatch(tip) or not contains_commit(source_repo, source_token, sha, tip, runner=runner):
                raise LifecycleError("Mapping build is outside current main history")
        if prerelease and not current(
            ref,
            source_repo,
            sha,
            lambda n: api(f"repos/{source_repo}/pulls/{n}", source_token, runner=runner),
        ):
            raise LifecycleError("PR closed or superseded before mapping publication")

    mapping_name = f"{asset_prefix}.txt"
    metadata_name = f"{asset_prefix}-metadata.json"
    checksum_name = f"{asset_prefix}-sha256.txt"

    with tempfile.TemporaryDirectory(prefix="private-mapping-") as tmp:
        stage = Path(tmp)
        staged_bundle = stage_mapping_bundle(
            mapping_path=mapping_path,
            apk_path=release_apk,
            out_dir=stage,
            variant=variant,
            mapping_name=mapping_name,
            metadata_name=metadata_name,
            checksum_name=checksum_name,
            git_sha=sha,
            build_sha=build_sha,
            source_ref=source_ref or ref,
            version_name=version_name,
            version_code=version_code,
            apk_name=apk_filename,
            run_url=run_url,
            built_at=built_at,
            retention_days=retention_days,
            apk_release_tag=apk_release_tag,
        )
        bundle_meta = staged_bundle["metadata"]
        assets = staged_bundle["assets"]
        checksums_text = staged_bundle["checksums_text"]

        identity = dict(
            source_repo=source_repo,
            ref=ref,
            source_ref=source_ref or ref,
            source_sha=sha,
            build_sha=build_sha,
            signing=signing_mode,
            variant=variant,
            version_name=version_name,
            version_code=code,
            apk_release_tag=apk_release_tag,
            apk_filename=apk_filename,
            apk_sha256=bundle_meta["apk_sha256"],
            retention_days=retention_days,
            mapping_asset=assets[mapping_name],
        )
        staged_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        manifest_data = dict(
            identity,
            run_url=run_url,
            built_at=built_at,
            staged_at=staged_at,
            assets=assets,
        )
        notes = (
            f"{display_name} private R8 mapping archive · {label}\n\n"
            f"- Variant: `{variant}`\n"
            f"- Version: `{version_name}` (versionCode `{code}`)\n"
            f"- Source repository: `{source_repo}`\n"
            f"- Source ref: `{identity['source_ref']}`\n"
            f"- Source SHA: `{sha}`\n"
            f"- Build SHA: `{build_sha}`\n"
            f"- Built at (UTC): `{built_at}`\n"
            f"- Workflow run: {run_url}\n"
            f"- Corresponding APK release: `{apk_release_tag}` (`{apk_filename}`)\n"
            f"- Corresponding APK SHA-256: `{bundle_meta['apk_sha256']}`\n"
            f"- Retention: `{retention_days}` days (retained independently after APK rotation)\n"
            f"\n## SHA-256\n\n```text\n{checksums_text}```\n"
            + MAPPING_MANIFEST
            + json.dumps(manifest_data, sort_keys=True)
            + "\n-->"
        )
        payload = stage / "payload.json"

        def write(path, method, fields):
            payload.write_text(json.dumps(fields), encoding="utf-8")
            return request(path, method=method, extra=("--input", str(payload)))

        rows = inventory()
        existing = [r for r in rows if isinstance(r, dict) and r.get("tag_name") == tag]
        if existing:
            if len(existing) != 1:
                raise LifecycleError(f"Ambiguous mapping releases for {tag}")
            release = existing[0]
            stored = mapping_manifest(release) or {}
            if any(stored.get(key) != value for key, value in identity.items()):
                raise LifecycleError(f"versionCode conflict for {tag}; existing mapping archive retained")
            if mapping_complete(release, tag_prefix):
                print(f"Private mapping archive already verified: {tag}")
                return True
            if (
                release.get("draft") is not True
                or not mapping_identity_matches(release, tag_prefix, draft=True)
                or stored.get("assets") != assets
            ):
                raise LifecycleError(f"Inconsistent existing mapping archive for {tag}")
        else:
            release = None

        complete_channel: list[tuple[int, str]] = []
        for candidate in rows:
            if not isinstance(candidate, dict):
                continue
            match = managed_tag(tag_prefix, candidate.get("tag_name"))
            if not match or match[1] != channel or not match[2]:
                continue
            if mapping_complete(candidate, tag_prefix):
                prev_code = int(match[2])
                if prev_code > code:
                    raise LifecycleError(f"Stale build for {tag}; existing mapping archive retained")
                previous = mapping_manifest(candidate)
                complete_channel.append((prev_code, previous["build_sha"]))

        if not prerelease and complete_channel:
            complete_channel.sort(reverse=True)
            checked_shas: set[str] = set()
            for _, prev_sha in complete_channel[:2]:
                if prev_sha in checked_shas:
                    continue
                checked_shas.add(prev_sha)
                if not contains_commit(source_repo, source_token, prev_sha, build_sha, runner=runner):
                    raise LifecycleError(f"Stale build for {tag}; existing mapping archive retained")

        eligible()
        if release is None:
            if request(f"{root}/git/ref/tags/{tag}", missing_ok=True):
                raise LifecycleError(f"Unowned existing tag for {tag}")
            release = write(
                f"{root}/releases",
                "POST",
                dict(
                    tag_name=tag,
                    name=title,
                    body=notes,
                    draft=True,
                    prerelease=prerelease,
                    make_latest="false",
                ),
            )
        if not isinstance(release, dict) or type(release.get("id")) is not int or not isinstance(release.get("upload_url"), str):
            raise LifecycleError(f"Unexpected private mapping release payload for {tag}")
        endpoint = f"{root}/releases/{release['id']}"
        upload_url = release["upload_url"].split("{", 1)[0]
        if upload_url != f"https://uploads.github.com/{root}/releases/{release['id']}/assets":
            raise LifecycleError("Unexpected private mapping asset upload endpoint")
        raw_assets = release.get("assets")
        if raw_assets is None:
            raw_assets = []
        if not isinstance(raw_assets, list) or any(
            not isinstance(a, dict) or not isinstance(a.get("name"), str) for a in raw_assets
        ):
            raise LifecycleError(f"Inconsistent draft mapping assets for {tag}")
        existing_assets = {a["name"]: a for a in raw_assets}
        for name, meta in assets.items():
            if name in existing_assets:
                asset = existing_assets[name]
                if (asset.get("state"), asset.get("size"), asset.get("digest")) != (
                    "uploaded",
                    meta["size"],
                    "sha256:" + meta["sha256"],
                ):
                    if asset.get("state") != "starter" or asset.get("size") != 0 or type(asset.get("id")) is not int:
                        raise LifecycleError(f"Draft mapping asset requires reconciliation for {tag}")
                    request(f"{root}/releases/assets/{asset['id']}", method="DELETE", missing_ok=True)
                else:
                    continue
            request(
                f"{upload_url}?{urlencode({'name': name})}",
                method="POST",
                extra=("-H", "Content-Type: application/octet-stream", "--input", str(stage / name)),
            )
        staged = request(endpoint)
        if not mapping_complete(staged, tag_prefix, draft=True) or mapping_manifest(staged) != (
            stored if existing else manifest_data
        ):
            raise LifecycleError(f"Private mapping draft verification failed for {tag}")
        eligible()
        write(endpoint, "PATCH", {"draft": False, "make_latest": "false"})
        published = request(endpoint)
        if (
            not mapping_complete(published, tag_prefix)
            or published.get("body") != staged.get("body")
            or published.get("name") != staged.get("name")
        ):
            raise LifecycleError(f"Private mapping publication verification failed for {tag}")

    print(
        f"Private mapping archive published and verified: {tag}, "
        f"versionName={version_name}, apkSha256={bundle_meta['apk_sha256']}"
    )
    return True


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_val = sub.add_parser("validate", help="Validate that mapping.txt exists, is non-empty, and is valid R8 text")
    p_val.add_argument("--mapping", type=Path, required=True)

    p_stage = sub.add_parser("stage", help="Stage mapping.txt + metadata JSON + SHA-256 checksums for archiving")
    p_stage.add_argument("--mapping", type=Path, required=True)
    p_stage.add_argument("--apk", type=Path, required=True)
    p_stage.add_argument("--out-dir", type=Path, required=True)
    p_stage.add_argument("--variant", required=True, choices=sorted(ALLOWED_VARIANTS))
    p_stage.add_argument("--mapping-name", required=True)
    p_stage.add_argument("--metadata-name", required=True)
    p_stage.add_argument("--checksum-name", required=True)
    p_stage.add_argument("--git-sha", required=True)
    p_stage.add_argument("--build-sha", required=True)
    p_stage.add_argument("--source-ref", required=True)
    p_stage.add_argument("--version-name", required=True)
    p_stage.add_argument("--version-code", required=True)
    p_stage.add_argument("--apk-name", required=True)
    p_stage.add_argument("--run-url", required=True)
    p_stage.add_argument("--built-at", required=True)
    p_stage.add_argument("--retention-days", type=int, required=True)
    p_stage.add_argument("--apk-release-tag", default="")

    p_pub = sub.add_parser("publish-private", help="Publish verified QNN mapping archive to private repository")
    p_pub.add_argument("--mapping", type=Path, required=True)
    p_pub.add_argument("--release-apk", type=Path, required=True)
    for arg in (
        "tag-prefix",
        "source-repo",
        "ref",
        "sha",
        "build-sha",
        "source-ref",
        "run-url",
        "signing-mode",
        "version-name",
        "version-code",
        "built-at",
    ):
        p_pub.add_argument(f"--{arg}", default="")
    p_pub.add_argument("--require-delivery", action="store_true")
    p_pub.add_argument("--require-fixed-signing", action="store_true")

    args = parser.parse_args(argv)
    try:
        if args.command == "validate":
            meta = validate_mapping_file(args.mapping)
            print(f"Validated R8 mapping: {args.mapping} ({meta['size']} bytes, sha256={meta['sha256']})")
        elif args.command == "stage":
            result = stage_mapping_bundle(
                mapping_path=args.mapping,
                apk_path=args.apk,
                out_dir=args.out_dir,
                variant=args.variant,
                mapping_name=args.mapping_name,
                metadata_name=args.metadata_name,
                checksum_name=args.checksum_name,
                git_sha=args.git_sha,
                build_sha=args.build_sha,
                source_ref=args.source_ref,
                version_name=args.version_name,
                version_code=args.version_code,
                apk_name=args.apk_name,
                run_url=args.run_url,
                built_at=args.built_at,
                retention_days=args.retention_days,
                apk_release_tag=args.apk_release_tag,
            )
            meta = result["metadata"]
            print(
                f"Staged {meta['variant']} R8 mapping bundle in {args.out_dir}: "
                f"version={meta['version_name']} (vc{meta['version_code']}), "
                f"apk_sha256={meta['apk_sha256']}, mapping_sha256={meta['mapping_sha256']}"
            )
        else:
            publish_private_mapping(
                mapping_path=args.mapping,
                release_apk=args.release_apk,
                tag_prefix=args.tag_prefix,
                source_repo=args.source_repo,
                ref=args.ref,
                sha=args.sha,
                build_sha=args.build_sha,
                source_ref=args.source_ref,
                run_url=args.run_url,
                signing_mode=args.signing_mode,
                version_name=args.version_name,
                version_code=args.version_code,
                built_at=args.built_at,
                require_delivery=args.require_delivery,
                require_fixed_signing=args.require_fixed_signing,
            )
    except Exception as exc:
        print(f"::error::{error_message(exc)}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
