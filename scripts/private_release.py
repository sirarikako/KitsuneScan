"""Upload restricted personal-use APKs to the owner's private GitHub Release.

Never prints PRIVATE_RELEASE_TOKEN or PRIVATE_RELEASE_REPO in logs or errors.
Refuses to upload unless GitHub confirms the target repository is private.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from typing import Callable, Mapping, Sequence

REPO_SLUG_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
TAG_PREFIX_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$")
ASSET_PREFIX_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
BODY_VERSION_CODE_RE = re.compile(r"\bversionCode\s+`?([0-9]+)`?")
TITLE_VERSION_CODE_RE = re.compile(r"\bvc([0-9]+)\b")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def sanitize_text(text: str, secrets: Sequence[str]) -> str:
    out = text
    for secret in secrets:
        if secret:
            out = out.replace(secret, "<redacted>")
            if "/" in secret:
                owner, repo_name = secret.split("/", 1)
                if repo_name:
                    out = out.replace(repo_name, "<redacted>")
                if owner and repo_name:
                    out = out.replace(f"{owner}/{repo_name}", "<redacted>")
    return out


def validate_repo_slug(repo: str) -> str:
    cleaned = repo.strip()
    if not REPO_SLUG_RE.fullmatch(cleaned):
        raise ValueError("Invalid PRIVATE_RELEASE_REPO format; expected 'owner/repo'.")
    return cleaned


def parse_version_code(raw: str) -> int | None:
    cleaned = raw.strip()
    if not cleaned:
        return None
    if not cleaned.isdigit() or int(cleaned) <= 0:
        raise ValueError(f"Invalid versionCode: {raw!r}")
    return int(cleaned)


def extract_release_version_code(name: str, body: str) -> int | None:
    found: list[int] = []
    for match in BODY_VERSION_CODE_RE.finditer(body or ""):
        found.append(int(match.group(1)))
    for match in TITLE_VERSION_CODE_RE.finditer(name or ""):
        found.append(int(match.group(1)))
    return max(found) if found else None


def resolve_release_target(
    tag_prefix: str,
    ref: str,
    *,
    title_prefix: str = "KitsuneScan QNN",
    version_name: str = "",
    version_code: str = "",
) -> tuple[str, str, bool]:
    if not TAG_PREFIX_RE.fullmatch(tag_prefix):
        raise ValueError(f"Invalid tag prefix: {tag_prefix!r}")
    is_main = ref == "refs/heads/main"
    if is_main:
        channel = "main"
    else:
        match = re.fullmatch(r"refs/pull/([1-9][0-9]*)/merge", ref)
        if not match:
            raise ValueError("Private release requires main or a canonical PR ref")
        channel = f"pr-{match.group(1)}"
    tag = f"{tag_prefix}-{channel}"
    label = title_prefix.strip() or "KitsuneScan QNN"
    if version_name and version_code:
        title = f"{label} ({channel} · v{version_name} · vc{version_code})"
    elif version_name:
        title = f"{label} ({channel} · v{version_name})"
    else:
        title = f"{label} ({channel})"
    return tag, title, not is_main


def build_notes(
    *,
    source_repo: str,
    source_ref: str,
    sha: str,
    build_sha: str,
    run_url: str,
    signing_mode: str,
    timestamp_utc: str,
    hashes: Sequence[tuple[str, str]],
    version_name: str = "",
    version_code: str = "",
) -> str:
    lines = [
        "Personal-use KitsuneScan QNN APKs (private delivery only; never published to public artifacts or releases).",
        "",
    ]
    if version_name or version_code:
        lines.append(
            f"- Version: `{version_name or 'unknown'}` (versionCode `{version_code or 'unknown'}`)"
        )
    lines.extend(
        [
            f"- Source repository: `{source_repo}`",
            f"- Source ref: `{source_ref}`",
            f"- Source commit SHA (PR HEAD / ref): `{sha}`",
        ]
    )
    if build_sha:
        lines.append(f"- Built checkout SHA: `{build_sha}`")
    lines.extend(
        [
            f"- Signing mode: `{signing_mode}`",
            f"- Built at (UTC): `{timestamp_utc}`",
            f"- Workflow run: {run_url}",
            "",
            "## SHA-256",
            "```text",
        ]
    )
    for filename, digest in hashes:
        lines.append(f"{digest}  {filename}")
    lines.append("```")
    lines.append("")
    return "\n".join(lines)


def _default_runner(
    cmd: Sequence[str], env: Mapping[str, str]
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        list(cmd),
        env=dict(env),
        capture_output=True,
        text=True,
        check=False,
    )


def _run_gh(
    runner: Callable[[Sequence[str], Mapping[str, str]], subprocess.CompletedProcess[str]],
    args: Sequence[str],
    env: Mapping[str, str],
    secrets: Sequence[str],
    *,
    allow_failure: bool = False,
) -> subprocess.CompletedProcess[str]:
    proc = runner(["gh", *args], env)
    if proc.returncode != 0 and not allow_failure:
        detail = sanitize_text((proc.stderr or proc.stdout or "").strip(), secrets)
        if "Repository is empty" in detail or "422" in detail:
            detail += " (Ensure the private target repository has at least one initial commit.)"
        raise RuntimeError(f"gh {' '.join(args[:2])} failed (exit {proc.returncode}): {detail}")
    return proc


def publish_private_release(
    *,
    release_apk: Path,
    debug_apk: Path,
    tag_prefix: str,
    asset_prefix: str,
    source_repo: str,
    ref: str,
    sha: str,
    run_url: str,
    signing_mode: str,
    title_prefix: str = "KitsuneScan QNN",
    source_ref: str = "",
    build_sha: str = "",
    version_name: str = "",
    version_code: str = "",
    require_delivery: bool = False,
    require_fixed_signing: bool = False,
    env: Mapping[str, str] | None = None,
    runner: Callable[[Sequence[str], Mapping[str, str]], subprocess.CompletedProcess[str]] = _default_runner,
) -> bool:
    src_env = os.environ if env is None else env
    token = src_env.get("PRIVATE_RELEASE_TOKEN", "").strip()
    raw_repo = src_env.get("PRIVATE_RELEASE_REPO", "").strip()
    if not token and not raw_repo:
        if require_delivery:
            raise ValueError(
                "Private QNN APK delivery is required on this trigger, but PRIVATE_RELEASE_TOKEN "
                "and PRIVATE_RELEASE_REPO secrets are missing."
            )
        print("Private release secrets absent; skipping private QNN APK upload.")
        return False
    if not token:
        raise ValueError("PRIVATE_RELEASE_REPO is configured, but PRIVATE_RELEASE_TOKEN secret is missing.")
    if not raw_repo:
        raise ValueError(
            "PRIVATE_RELEASE_TOKEN is configured, but PRIVATE_RELEASE_REPO secret is missing "
            "(expected repository secret in 'owner/repo' format)."
        )
    if require_fixed_signing and signing_mode != "fixed":
        raise ValueError(
            f"Refusing private release upload: fixed signing is required, got signing_mode={signing_mode!r}."
        )

    incoming_vc = parse_version_code(version_code)
    if require_delivery and incoming_vc is None:
        raise ValueError("Private QNN APK delivery requires a valid positive integer --version-code.")

    repo = validate_repo_slug(raw_repo)
    if not ASSET_PREFIX_RE.fullmatch(asset_prefix):
        raise ValueError(f"Invalid asset prefix: {asset_prefix!r}")
    for label, apk in (("release APK", release_apk), ("debug APK", debug_apk)):
        if not apk.is_file() or apk.stat().st_size == 0:
            raise FileNotFoundError(f"Missing or empty {label}: {apk}")

    display_ref = source_ref.strip() or ref
    resolved_build_sha = build_sha.strip() or sha
    tag, title, is_prerelease = resolve_release_target(
        tag_prefix,
        ref,
        title_prefix=title_prefix,
        version_name=version_name,
        version_code=version_code,
    )
    secrets = (token, repo)

    gh_env = {k: v for k, v in src_env.items() if k != "GITHUB_TOKEN"}
    gh_env["GH_TOKEN"] = token

    # Verify target repository is strictly private before uploading any bytes.
    repo_check = _run_gh(runner, ["api", f"repos/{repo}"], gh_env, secrets)
    try:
        meta = json.loads(repo_check.stdout)
    except json.JSONDecodeError as exc:
        raise RuntimeError("Failed to parse target repository metadata from GitHub API.") from exc
    if meta.get("private") is not True:
        raise RuntimeError("Refusing upload: target repository is not private.")

    timestamp_utc = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    release_name = f"{asset_prefix}-release.apk"
    debug_name = f"{asset_prefix}-debug.apk"
    checksums_name = f"{asset_prefix}-sha256.txt"

    release_hash = sha256_file(release_apk)
    debug_hash = sha256_file(debug_apk)
    hashes = [(release_name, release_hash), (debug_name, debug_hash)]
    notes = build_notes(
        source_repo=source_repo,
        source_ref=display_ref,
        sha=sha,
        build_sha=resolved_build_sha,
        run_url=run_url,
        signing_mode=signing_mode,
        timestamp_utc=timestamp_utc,
        hashes=hashes,
        version_name=version_name,
        version_code=version_code,
    )

    with tempfile.TemporaryDirectory(prefix="private-release-") as tmp:
        stage = Path(tmp)
        staged_release = stage / release_name
        staged_debug = stage / debug_name
        staged_checksums = stage / checksums_name
        notes_file = stage / "notes.md"

        shutil.copy2(release_apk, staged_release)
        shutil.copy2(debug_apk, staged_debug)
        version_meta = ""
        if version_name or version_code:
            version_meta = f" versionName={version_name} versionCode={version_code}"
        staged_checksums.write_text(
            f"# source={source_repo} ref={display_ref} source_sha={sha} build_sha={resolved_build_sha}"
            f"{version_meta} signing={signing_mode} built_utc={timestamp_utc}\n"
            f"{release_hash}  {release_name}\n"
            f"{debug_hash}  {debug_name}\n",
            encoding="utf-8",
        )
        notes_file.write_text(notes, encoding="utf-8")

        assets = [str(staged_release), str(staged_debug), str(staged_checksums)]
        view = _run_gh(
            runner,
            ["release", "view", tag, "-R", repo, "--json", "tagName,name,body"],
            gh_env,
            secrets,
            allow_failure=True,
        )
        if view.returncode == 0:
            try:
                existing = json.loads(view.stdout)
            except json.JSONDecodeError as exc:
                raise RuntimeError("Failed to parse existing private release metadata.") from exc
            existing_vc = extract_release_version_code(
                str(existing.get("name") or ""),
                str(existing.get("body") or ""),
            )
            if existing_vc is not None and incoming_vc is not None and incoming_vc <= existing_vc:
                raise RuntimeError(
                    f"Refusing to overwrite {tag}: incoming versionCode {incoming_vc} "
                    f"is not newer than existing versionCode {existing_vc}."
                )
            # Upload assets before updating release title/notes so metadata never outruns binaries.
            _run_gh(
                runner,
                ["release", "upload", tag, *assets, "-R", repo, "--clobber"],
                gh_env,
                secrets,
            )
            edit_args = [
                "release",
                "edit",
                tag,
                "-R",
                repo,
                "--title",
                title,
                "--notes-file",
                str(notes_file),
            ]
            if is_prerelease:
                edit_args.append("--prerelease")
            else:
                edit_args.extend(["--prerelease=false", "--latest"])
            _run_gh(runner, edit_args, gh_env, secrets)
            action = "updated"
        else:
            create_args = [
                "release",
                "create",
                tag,
                *assets,
                "-R",
                repo,
                "--title",
                title,
                "--notes-file",
                str(notes_file),
            ]
            if is_prerelease:
                create_args.append("--prerelease")
            else:
                create_args.append("--latest")
            _run_gh(runner, create_args, gh_env, secrets)
            action = "created"

    version_summary = f", version={version_name}(vc{version_code})" if version_name or version_code else ""
    print(
        f"Private release {action}: tag={tag}{version_summary}, signing={signing_mode}, "
        f"assets={len(assets)} (target repository redacted)."
    )
    return True


def main(argv: Sequence[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="Publish KitsuneScan QNN APKs to a private GitHub Release.")
    p.add_argument("--release-apk", type=Path, required=True)
    p.add_argument("--debug-apk", type=Path, required=True)
    p.add_argument("--tag-prefix", required=True)
    p.add_argument("--title-prefix", default="KitsuneScan QNN")
    p.add_argument("--asset-prefix", required=True)
    p.add_argument("--source-repo", required=True)
    p.add_argument("--ref", required=True)
    p.add_argument("--source-ref", default="")
    p.add_argument("--sha", required=True)
    p.add_argument("--build-sha", default="")
    p.add_argument("--run-url", required=True)
    p.add_argument("--signing-mode", choices=("fixed", "ephemeral"), required=True)
    p.add_argument("--version-name", default="")
    p.add_argument("--version-code", default="")
    p.add_argument("--require-delivery", action="store_true")
    p.add_argument("--require-fixed-signing", action="store_true")
    args = p.parse_args(argv)
    try:
        publish_private_release(
            release_apk=args.release_apk,
            debug_apk=args.debug_apk,
            tag_prefix=args.tag_prefix,
            title_prefix=args.title_prefix,
            asset_prefix=args.asset_prefix,
            source_repo=args.source_repo,
            ref=args.ref,
            source_ref=args.source_ref,
            sha=args.sha,
            build_sha=args.build_sha,
            run_url=args.run_url,
            signing_mode=args.signing_mode,
            version_name=args.version_name,
            version_code=args.version_code,
            require_delivery=args.require_delivery,
            require_fixed_signing=args.require_fixed_signing,
        )
    except Exception as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
