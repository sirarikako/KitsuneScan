"""Run and fail-closed validate one AndroidJUnitRunner instrumentation shard via adb."""
from __future__ import annotations

import argparse
from dataclasses import dataclass, field
from pathlib import Path
import re
import subprocess
import sys
import time
from typing import Iterable, Sequence

OK_SUMMARY_RE = re.compile(r"(?m)^\s*OK \((\d+) tests?\)\s*$")
STATUS_START = 1
STATUS_OK = 0
STATUS_ERROR = -1
STATUS_FAILURE = -2
STATUS_IGNORED = -3
STATUS_ASSUMPTION_FAILURE = -4


@dataclass
class ShardResult:
    started: int = 0
    passed: int = 0
    failed: int = 0
    errored: int = 0
    ignored: int = 0
    assumption_failed: int = 0
    instrumentation_code: int | None = None
    result_fields: dict[str, str] = field(default_factory=dict)
    failures: list[str] = field(default_factory=list)


def parse_instrumentation_lines(lines: Iterable[str], *, log_stream=None) -> ShardResult:
    """Parse `adb shell am instrument -w -r` output stream."""
    res = ShardResult()
    status_fields: dict[str, str] = {}
    current_section: str | None = None  # "status" or "result"
    current_key: str | None = None
    test_start_times: dict[str, float] = {}

    def emit(msg: str) -> None:
        if log_stream is not None:
            print(msg, file=log_stream, flush=True)

    for raw in lines:
        line = raw.rstrip("\r\n")
        if line.startswith("INSTRUMENTATION_STATUS: "):
            kv = line[len("INSTRUMENTATION_STATUS: "):]
            if "=" in kv:
                key, value = kv.split("=", 1)
                status_fields[key] = value
                current_section = "status"
                current_key = key
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code_str = line[len("INSTRUMENTATION_STATUS_CODE: "):].strip()
            code = int(code_str)
            cls = status_fields.get("class", "").rsplit(".", 1)[-1]
            test = status_fields.get("test", "")
            label = f"{cls}#{test}" if cls or test else "<unknown>"
            if code == STATUS_START:
                res.started += 1
                test_start_times[label] = time.monotonic()
            elif code == STATUS_OK:
                res.passed += 1
                dt = time.monotonic() - test_start_times.pop(label, time.monotonic())
                emit(f"  PASS  {label} ({dt:.1f}s)")
            elif code == STATUS_ASSUMPTION_FAILURE:
                res.assumption_failed += 1
                test_start_times.pop(label, None)
                emit(f"  SKIP  {label} (assumption)")
            elif code == STATUS_IGNORED:
                res.ignored += 1
                emit(f"  IGNR  {label}")
            elif code == STATUS_FAILURE:
                res.failed += 1
                test_start_times.pop(label, None)
                stack = status_fields.get("stack", "").strip()
                res.failures.append(f"FAILURE {label}: {stack}" if stack else f"FAILURE {label}")
                emit(f"  FAIL  {label}")
                if stack:
                    emit(stack)
            elif code == STATUS_ERROR:
                res.errored += 1
                test_start_times.pop(label, None)
                stack = status_fields.get("stack", "").strip()
                res.failures.append(f"ERROR {label}: {stack}" if stack else f"ERROR {label}")
                emit(f"  ERR   {label}")
                if stack:
                    emit(stack)
            else:
                res.errored += 1
                res.failures.append(f"UNEXPECTED_STATUS_CODE {code} for {label}")
                emit(f"  ERR   {label} (unexpected status code {code})")
            status_fields = {}
            current_section = None
            current_key = None
        elif line.startswith("INSTRUMENTATION_RESULT: "):
            kv = line[len("INSTRUMENTATION_RESULT: "):]
            if "=" in kv:
                key, value = kv.split("=", 1)
                res.result_fields[key] = value
                current_section = "result"
                current_key = key
        elif line.startswith("INSTRUMENTATION_CODE: "):
            res.instrumentation_code = int(line[len("INSTRUMENTATION_CODE: "):].strip())
            current_section = None
            current_key = None
        elif current_section == "status" and current_key is not None:
            status_fields[current_key] = status_fields.get(current_key, "") + "\n" + line
        elif current_section == "result" and current_key is not None:
            res.result_fields[current_key] = res.result_fields.get(current_key, "") + "\n" + line

    return res


def validate_shard_result(res: ShardResult, *, returncode: int) -> tuple[bool, str]:
    if returncode != 0:
        return False, f"am instrument exited with code {returncode}"
    if res.instrumentation_code != -1:
        return False, f"Unexpected INSTRUMENTATION_CODE={res.instrumentation_code!r} (expected -1)"
    short_msg = (res.result_fields.get("shortMsg") or "").strip()
    if short_msg:
        return False, f"Instrumentation aborted: {short_msg}"
    if res.failed > 0 or res.errored > 0 or res.failures:
        return False, (
            f"Instrumentation had failures={res.failed}, errors={res.errored}: "
            f"{'; '.join(res.failures[:3])}"
        )
    completed = res.passed + res.failed + res.errored + res.assumption_failed
    if res.started <= 0 or completed != res.started:
        return False, (
            f"Incomplete instrumentation run: started={res.started}, completed={completed}"
        )
    if res.passed <= 0:
        return False, (
            f"Shard executed zero passing tests (started={res.started}, "
            f"assumption_failed={res.assumption_failed}, ignored={res.ignored})"
        )
    stream = res.result_fields.get("stream", "")
    if "FAILURES!!!" in stream:
        return False, "Instrumentation summary reported FAILURES!!!"
    match = OK_SUMMARY_RE.search(stream)
    if not match:
        return False, "Missing final 'OK (N tests)' summary in instrumentation output"
    reported = int(match.group(1))
    if reported < res.passed:
        return False, f"Summary test count ({reported}) is smaller than passed count ({res.passed})"
    return True, (
        f"Shard OK: reported={reported}, passed={res.passed}, "
        f"assumption_skipped={res.assumption_failed}, ignored={res.ignored}"
    )


def run_adb(args: Sequence[str]) -> None:
    cmd = ["adb", *args]
    print(f"+ {' '.join(cmd)}", flush=True)
    subprocess.run(cmd, check=True)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app-apk", type=Path, required=True)
    parser.add_argument("--test-apk", type=Path, required=True)
    parser.add_argument("--runner", default="com.kitsunescan.test/androidx.test.runner.AndroidJUnitRunner")
    parser.add_argument("--shard", type=int, required=True)
    parser.add_argument("--total-shards", type=int, required=True)
    parser.add_argument("--report-dir", type=Path, required=True)
    args = parser.parse_args(argv)

    if args.total_shards < 1 or not (0 <= args.shard < args.total_shards):
        raise SystemExit(f"Invalid shard configuration: shard={args.shard}, total={args.total_shards}")
    for label, path in (("app APK", args.app_apk), ("test APK", args.test_apk)):
        if not path.is_file() or path.stat().st_size == 0:
            raise SystemExit(f"Missing or empty {label}: {path}")

    args.report_dir.mkdir(parents=True, exist_ok=True)
    raw_log = args.report_dir / f"shard-{args.shard}-raw.log"
    summary_file = args.report_dir / f"shard-{args.shard}-summary.txt"

    run_adb(["install", "-r", "-g", str(args.app_apk)])
    run_adb(["install", "-r", "-t", str(args.test_apk)])

    cmd = [
        "adb", "shell", "am", "instrument", "-w", "-r",
        "-e", "numShards", str(args.total_shards),
        "-e", "shardIndex", str(args.shard),
        args.runner,
    ]
    print(f"+ {' '.join(cmd)}", flush=True)
    started_at = time.monotonic()

    def stream_lines(proc: subprocess.Popen[str], raw_handle) -> Iterable[str]:
        assert proc.stdout is not None
        for line in proc.stdout:
            raw_handle.write(line)
            yield line

    with raw_log.open("w", encoding="utf-8") as raw_handle:
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        res = parse_instrumentation_lines(stream_lines(proc, raw_handle), log_stream=sys.stdout)
        returncode = proc.wait()

    elapsed = time.monotonic() - started_at
    ok, message = validate_shard_result(res, returncode=returncode)
    summary = f"shard={args.shard}/{args.total_shards} elapsed={elapsed:.1f}s status={'PASS' if ok else 'FAIL'}\n{message}\n"
    if res.failures:
        summary += "\nFailures:\n" + "\n".join(res.failures) + "\n"
    summary_file.write_text(summary, encoding="utf-8")
    print(summary, flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
