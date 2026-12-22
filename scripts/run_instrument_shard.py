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
TERMINAL_EXECUTION_CODES = {
    STATUS_OK,
    STATUS_ERROR,
    STATUS_FAILURE,
    STATUS_ASSUMPTION_FAILURE,
}


@dataclass
class ShardResult:
    started: int = 0
    passed: int = 0
    failed: int = 0
    errored: int = 0
    ignored: int = 0
    assumption_failed: int = 0
    declared_numtests: int | None = None
    instrumentation_code: int | None = None
    result_fields: dict[str, str] = field(default_factory=dict)
    failures: list[str] = field(default_factory=list)
    integrity_errors: list[str] = field(default_factory=list)
    started_ids: set[str] = field(default_factory=set)
    active_ids: set[str] = field(default_factory=set)
    completed_ids: set[str] = field(default_factory=set)
    ignored_ids: set[str] = field(default_factory=set)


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
            full_cls = status_fields.get("class", "").strip()
            test = status_fields.get("test", "").strip()
            short_cls = full_cls.rsplit(".", 1)[-1]
            label = f"{short_cls}#{test}" if short_cls or test else "<unknown>"
            test_id = f"{full_cls}#{test}" if full_cls and test else ""

            if not test_id:
                res.integrity_errors.append(f"Missing test identity for status code {code}")

            raw_numtests = status_fields.get("numtests", "").strip()
            if raw_numtests:
                if not raw_numtests.isdigit() or int(raw_numtests) <= 0:
                    res.integrity_errors.append(f"Invalid numtests value: {raw_numtests!r}")
                else:
                    parsed_numtests = int(raw_numtests)
                    if res.declared_numtests is None:
                        res.declared_numtests = parsed_numtests
                    elif res.declared_numtests != parsed_numtests:
                        res.integrity_errors.append(
                            f"Conflicting numtests values: {res.declared_numtests} vs {parsed_numtests}"
                        )

            if code == STATUS_START:
                res.started += 1
                if test_id:
                    if test_id in res.started_ids or test_id in res.ignored_ids:
                        res.integrity_errors.append(f"Duplicate start event for {test_id}")
                    else:
                        res.started_ids.add(test_id)
                        res.active_ids.add(test_id)
                        test_start_times[test_id] = time.monotonic()
            elif code in TERMINAL_EXECUTION_CODES:
                if test_id:
                    if test_id in res.completed_ids:
                        res.integrity_errors.append(f"Duplicate completion event for {test_id}")
                    elif test_id not in res.active_ids:
                        res.integrity_errors.append(f"Completion event without matching start for {test_id}")
                    else:
                        res.active_ids.remove(test_id)
                        res.completed_ids.add(test_id)

                if code == STATUS_OK:
                    res.passed += 1
                    dt = time.monotonic() - test_start_times.pop(test_id, time.monotonic())
                    emit(f"  PASS  {label} ({dt:.1f}s)")
                elif code == STATUS_ASSUMPTION_FAILURE:
                    res.assumption_failed += 1
                    test_start_times.pop(test_id, None)
                    emit(f"  SKIP  {label} (assumption)")
                elif code == STATUS_FAILURE:
                    res.failed += 1
                    test_start_times.pop(test_id, None)
                    stack = status_fields.get("stack", "").strip()
                    res.failures.append(f"FAILURE {label}: {stack}" if stack else f"FAILURE {label}")
                    emit(f"  FAIL  {label}")
                    if stack:
                        emit(stack)
                elif code == STATUS_ERROR:
                    res.errored += 1
                    test_start_times.pop(test_id, None)
                    stack = status_fields.get("stack", "").strip()
                    res.failures.append(f"ERROR {label}: {stack}" if stack else f"ERROR {label}")
                    emit(f"  ERR   {label}")
                    if stack:
                        emit(stack)
            elif code == STATUS_IGNORED:
                res.ignored += 1
                if test_id:
                    if test_id in res.ignored_ids or test_id in res.started_ids or test_id in res.completed_ids:
                        res.integrity_errors.append(f"Duplicate or conflicting ignored event for {test_id}")
                    else:
                        res.ignored_ids.add(test_id)
                emit(f"  IGNR  {label}")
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
    if res.integrity_errors:
        return False, f"Instrumentation stream integrity error: {'; '.join(res.integrity_errors[:3])}"
    if res.active_ids:
        sample = ", ".join(sorted(res.active_ids)[:3])
        return False, f"Started tests missing completion event ({len(res.active_ids)}): {sample}"
    if res.started_ids != res.completed_ids:
        return False, (
            f"Started/completed test identity mismatch: started={len(res.started_ids)}, "
            f"completed={len(res.completed_ids)}"
        )

    executed = res.passed + res.assumption_failed
    if res.started <= 0 or executed != res.started or len(res.completed_ids) != executed:
        return False, (
            f"Incomplete instrumentation run: started={res.started}, executed={executed}, "
            f"unique_completed={len(res.completed_ids)}"
        )
    if res.passed <= 0:
        return False, (
            f"Shard executed zero passing tests (started={res.started}, "
            f"assumption_failed={res.assumption_failed}, ignored={res.ignored})"
        )
    if res.declared_numtests is None:
        return False, "Missing numtests declaration in INSTRUMENTATION_STATUS output"
    accounted = executed + res.ignored
    if accounted != res.declared_numtests:
        return False, (
            f"Declared numtests ({res.declared_numtests}) does not match accounted tests "
            f"({accounted}: passed={res.passed}, assumption_skipped={res.assumption_failed}, "
            f"ignored={res.ignored})"
        )

    stream = res.result_fields.get("stream", "")
    if "FAILURES!!!" in stream:
        return False, "Instrumentation summary reported FAILURES!!!"
    match = OK_SUMMARY_RE.search(stream)
    if not match:
        return False, "Missing final 'OK (N tests)' summary in instrumentation output"
    reported = int(match.group(1))
    if reported != executed:
        return False, (
            f"Summary test count ({reported}) does not match executed tests "
            f"({executed}: passed={res.passed}, assumption_skipped={res.assumption_failed})"
        )
    return True, (
        f"Shard OK: declared={res.declared_numtests}, reported={reported}, passed={res.passed}, "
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
    if res.integrity_errors:
        summary += "\nIntegrity errors:\n" + "\n".join(res.integrity_errors) + "\n"
    summary_file.write_text(summary, encoding="utf-8")
    print(summary, flush=True)
    try:
        bench = subprocess.run(
            ["adb", "logcat", "-d", "-s", "PersistentThumbnailBench:I", "-v", "raw"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=15
        )
        bench_lines = [line for line in bench.stdout.splitlines() if line.strip() and not line.startswith("---------")]
        if bench_lines:
            bench_file = args.report_dir / f"shard-{args.shard}-benchmarks.txt"
            bench_text = "\n".join(bench_lines) + "\n"
            bench_file.write_text(bench_text, encoding="utf-8")
            print(f"Benchmarks:\n{bench_text}", flush=True)
    except (OSError, subprocess.TimeoutExpired):
        pass
    if not ok:
        crash_log = args.report_dir / f"shard-{args.shard}-crash.log"
        try:
            logs = subprocess.run(["adb", "logcat", "-b", "crash", "-d"], capture_output=True,
                                  text=True, encoding="utf-8", errors="replace", timeout=15)
            crash_log.write_text(logs.stdout + logs.stderr, encoding="utf-8")
            if logs.stdout.strip():
                print(logs.stdout, flush=True)
        except (OSError, subprocess.TimeoutExpired) as error:
            print(f"Could not capture emulator crash log: {error}", file=sys.stderr, flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
