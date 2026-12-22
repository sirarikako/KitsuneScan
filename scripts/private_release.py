"""Stage and verify fixed-signature APK delivery in the owner's private repository."""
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
    MANIFEST, PRODUCTS, SHA, TARGET, LifecycleError, api, channel_for_ref, complete, contains_commit,
    current, error_message, managed_tag, manifest, release_title,
)


def asset_metadata(path):
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {"size": path.stat().st_size, "sha256": digest}


def publish_private_release(
    *, release_apk, debug_apk, tag_prefix, asset_prefix, source_repo, ref, sha,
    run_url, signing_mode, source_ref="", build_sha="", version_name="",
    version_code="", require_delivery=False, require_fixed_signing=False,
    built_at="", mapping_release_tag="", env=None, runner=None,
):
    env = os.environ if env is None else env
    token = env.get("PRIVATE_RELEASE_TOKEN", "").strip()
    repo = env.get("PRIVATE_RELEASE_REPO", "").strip()
    if not repo and not token and not require_delivery:
        print("Private delivery configuration absent; skipping upload.")
        return False
    if repo != TARGET or not token:
        raise LifecycleError("Private delivery requires the configured owner repository and token")
    product = PRODUCTS.get(tag_prefix)
    if not product or source_repo != product[0] or asset_prefix != product[2]:
        raise LifecycleError("Source repository, product and asset prefix must match")
    if (require_fixed_signing or token) and signing_mode != "fixed":
        raise LifecycleError("Private APK delivery requires fixed signing")
    channel = channel_for_ref(ref)
    if (not re.fullmatch(r"[1-9][0-9]*", version_code) or not version_name
            or not SHA.fullmatch(sha) or not SHA.fullmatch(build_sha)
            or (channel == "main" and sha != build_sha)
            or not re.fullmatch(rf"https://github.com/{re.escape(source_repo)}/actions/runs/[1-9][0-9]*", run_url)):
        raise LifecycleError("Invalid delivery version or provenance")
    built_at = built_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    build_time = datetime.strptime(built_at, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
    code = int(version_code)
    prerelease = channel != "main"
    tag = f"{tag_prefix}-{channel}-vc{code}"
    label = f"PR #{channel[3:]}" if prerelease else "main"
    title = release_title(product[1], channel, code, sha, build_time)

    def request(path, **kwargs):
        return api(path, token, runner=runner, **kwargs)

    root = f"repos/{repo}"
    if request(root).get("private") is not True:
        raise LifecycleError("Refusing upload: target repository is not private")

    def inventory():
        return [r for page in request(f"{root}/releases?per_page=100", paginate=True) for r in page]

    source_token = env.get("SOURCE_TOKEN", "")

    def eligible():
        if not prerelease:
            tip = api(f"repos/{source_repo}/git/ref/heads/main", source_token, runner=runner)["object"]["sha"]
            if not SHA.fullmatch(tip) or not contains_commit(source_repo, source_token, sha, tip, runner=runner):
                raise LifecycleError("Build is outside current main history")
        if prerelease and not current(ref, source_repo, sha, lambda n: api(
            f"repos/{source_repo}/pulls/{n}", source_token, runner=runner,
        )):
            raise LifecycleError("PR closed or superseded before publication")

    with tempfile.TemporaryDirectory(prefix="private-apk-") as tmp:
        stage = Path(tmp)
        apk_names = [f"{asset_prefix}-release.apk", f"{asset_prefix}-debug.apk"]
        hashes = {}
        for name, path in zip(apk_names, (release_apk, debug_apk)):
            shutil.copyfile(path, stage / name)
            hashes[name] = asset_metadata(stage / name)
            if not hashes[name]["size"]:
                raise LifecycleError("Missing or empty APK")
        identity = dict(source_repo=source_repo, ref=ref, source_ref=source_ref or ref,
                        source_sha=sha, build_sha=build_sha, signing=signing_mode,
                        version_name=version_name, version_code=code, apk_assets=hashes)
        checksum_name = f"{asset_prefix}-sha256.txt"
        hashes_text = "".join(f"{meta['sha256']}  {name}\n" for name, meta in hashes.items())
        (stage / checksum_name).write_text(hashes_text, encoding="utf-8")
        assets = {**hashes, checksum_name: asset_metadata(stage / checksum_name)}
        staged_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        metadata = dict(identity, run_url=run_url, built_at=built_at, staged_at=staged_at, assets=assets)
        if mapping_release_tag:
            expected_mapping_tag = f"{tag_prefix}-mapping-{channel}-vc{code}"
            if mapping_release_tag != expected_mapping_tag:
                raise LifecycleError(
                    f"Invalid mapping release tag {mapping_release_tag!r}; expected {expected_mapping_tag!r}"
                )
        mapping_line = (
            f"- R8 Mapping archive: https://github.com/{repo}/releases/tag/{mapping_release_tag}\n"
            if mapping_release_tag
            else ""
        )
        notes = (
            f"{product[1]} private APK delivery · {label}\n\n"
            f"- Version: `{version_name}` (versionCode `{code}`)\n"
            f"- Source repository: `{source_repo}`\n- Source ref: `{identity['source_ref']}`\n"
            f"- Source SHA: `{sha}`\n- Build SHA: `{build_sha}`\n"
            f"- Built at (UTC): `{built_at}`\n- Workflow run: {run_url}\n"
            f"- Signing mode: `{signing_mode}`\n- Delivery: verified APK pair and checksum file\n"
            f"{mapping_line}"
            f"\n## SHA-256\n\n```text\n{hashes_text}```\n"
            + MANIFEST + json.dumps(metadata, sort_keys=True) + "\n-->"
        )
        payload = stage / "payload.json"

        def write(path, method, fields):
            payload.write_text(json.dumps(fields), encoding="utf-8")
            return request(path, method=method, extra=("--input", str(payload)))

        rows = inventory()
        existing = [r for r in rows if r.get("tag_name") == tag]
        if existing:
            if len(existing) != 1:
                raise LifecycleError(f"Ambiguous releases for {tag}")
            release = existing[0]
            stored = manifest(release) or {}
            if any(stored.get(key) != value for key, value in identity.items()):
                raise LifecycleError(f"versionCode conflict for {tag}; existing delivery retained")
            if complete(release, tag_prefix):
                print(f"Private release already verified: {tag}")
                return True
            if release.get("draft") is not True or stored.get("assets") != assets:
                raise LifecycleError(f"Inconsistent existing delivery for {tag}")
        else:
            release = None

        for candidate in rows:
            match = managed_tag(tag_prefix, candidate.get("tag_name") or "")
            if not match or match[1] != channel:
                continue
            if match[2] and complete(candidate, tag_prefix):
                previous = manifest(candidate)
                if int(match[2]) > code or (not prerelease and not contains_commit(
                    source_repo, source_token, previous["build_sha"], build_sha, runner=runner,
                )):
                    raise LifecycleError(f"Stale build for {tag}; existing delivery retained")
            if not match[2] and not candidate.get("draft"):
                legacy = re.search(r"\bversionCode `([1-9][0-9]*)`", candidate.get("body") or "")
                if legacy and int(legacy[1]) >= code:
                    raise LifecycleError(f"Version does not advance fixed-tag delivery for {tag}")

        eligible()
        if release is None:
            if request(f"{root}/git/ref/tags/{tag}", missing_ok=True):
                raise LifecycleError(f"Unowned existing tag for {tag}")
            release = write(f"{root}/releases", "POST", dict(
                tag_name=tag, name=title, body=notes, draft=True, prerelease=prerelease, make_latest="false",
            ))
        endpoint = f"{root}/releases/{int(release['id'])}"
        upload_url = release["upload_url"].split("{", 1)[0]
        if upload_url != f"https://uploads.github.com/{root}/releases/{int(release['id'])}/assets":
            raise LifecycleError("Unexpected private asset upload endpoint")
        existing_assets = {a["name"]: a for a in release.get("assets", [])}
        for name, meta in assets.items():
            if name in existing_assets:
                asset = existing_assets[name]
                if (asset.get("state"), asset.get("size"), asset.get("digest")) != (
                    "uploaded", meta["size"], "sha256:" + meta["sha256"],
                ):
                    if asset.get("state") != "starter" or asset.get("size") != 0:
                        raise LifecycleError(f"Draft asset requires reconciliation for {tag}")
                    request(f"{root}/releases/assets/{int(asset['id'])}", method="DELETE", missing_ok=True)
                else:
                    continue
            request(f"{upload_url}?{urlencode({'name': name})}", method="POST", extra=(
                "-H", "Content-Type: application/octet-stream", "--input", str(stage / name),
            ))
        staged = request(endpoint)
        if not complete(staged, tag_prefix, draft=True) or manifest(staged) != (stored if existing else metadata):
            raise LifecycleError(f"Private draft verification failed for {tag}")
        eligible()
        write(endpoint, "PATCH", {"draft": False, "make_latest": "false"})
        published = request(endpoint)
        if not complete(published, tag_prefix) or published.get("body") != staged.get("body") or published.get("name") != staged.get("name"):
            raise LifecycleError(f"Private publication verification failed for {tag}")
    print(f"Private release published and verified: {tag}, versionName={version_name}")
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("release-apk", "debug-apk"):
        parser.add_argument(f"--{arg}", type=Path, required=True)
    for arg in ("tag-prefix", "asset-prefix", "source-repo", "ref", "sha", "run-url", "signing-mode",
                "source-ref", "build-sha", "version-name", "version-code", "built-at", "mapping-release-tag"):
        parser.add_argument(f"--{arg}", default="")
    parser.add_argument("--require-delivery", action="store_true")
    parser.add_argument("--require-fixed-signing", action="store_true")
    try:
        publish_private_release(**vars(parser.parse_args()))
    except Exception as exc:
        print(f"::error::{error_message(exc)}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
