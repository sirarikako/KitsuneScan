import unittest

from run_instrument_shard import parse_instrumentation_lines, validate_shard_result


def event_block(cls: str, test: str, code: int, *, numtests: int | None = 2, extra: str = "") -> str:
    lines = [
        f"INSTRUMENTATION_STATUS: class={cls}",
        "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
    ]
    if numtests is not None:
        lines.append(f"INSTRUMENTATION_STATUS: numtests={numtests}")
    if extra:
        lines.append(extra)
    lines.append(f"INSTRUMENTATION_STATUS: test={test}")
    lines.append(f"INSTRUMENTATION_STATUS_CODE: {code}")
    return "\n".join(lines) + "\n"


def result_footer(ok_count: int | None, *, inst_code: int = -1, raw_stream: str | None = None) -> str:
    stream = raw_stream if raw_stream is not None else (f"\nTime: 12.34\n\nOK ({ok_count} tests)\n" if ok_count is not None else "")
    return f"INSTRUMENTATION_RESULT: stream={stream}\nINSTRUMENTATION_CODE: {inst_code}\n"


SAMPLE_SUCCESS = (
    event_block("com.kitsunescan.feature.PhaseOneFlowTest", "openAndSave", 1, numtests=2)
    + event_block("com.kitsunescan.feature.PhaseOneFlowTest", "openAndSave", 0, numtests=2)
    + event_block("com.kitsunescan.core.data.FixedSignatureUpgradeTest", "documentSurvivesReplacement", 1, numtests=2)
    + event_block("com.kitsunescan.core.data.FixedSignatureUpgradeTest", "documentSurvivesReplacement", -4, numtests=2)
    + result_footer(2)
)


class RunInstrumentShardTest(unittest.TestCase):
    def test_valid_shard_with_assumption_skip_passes(self):
        res = parse_instrumentation_lines(SAMPLE_SUCCESS.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertTrue(ok, msg)
        self.assertEqual(res.declared_numtests, 2)
        self.assertEqual(res.passed, 1)
        self.assertEqual(res.assumption_failed, 1)
        self.assertIn("declared=2, reported=2, passed=1", msg)

    def test_valid_shard_with_ignored_test_accounts_for_numtests_and_summary(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "passingCase", 1, numtests=2)
            + event_block("com.kitsunescan.ExampleTest", "passingCase", 0, numtests=2)
            + event_block("com.kitsunescan.ExampleTest", "ignoredCase", -3, numtests=2)
            + result_footer(1)
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertTrue(ok, msg)
        self.assertEqual(res.ignored, 1)

    def test_rejects_numtests_and_summary_mismatch_with_missing_events(self):
        # Runner declares 2 tests and OK (2 tests), but only 1 start/pass pair was observed.
        output = (
            event_block("com.kitsunescan.ExampleTest", "onlyOne", 1, numtests=2)
            + event_block("com.kitsunescan.ExampleTest", "onlyOne", 0, numtests=2)
            + result_footer(2)
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("Declared numtests (2) does not match accounted tests (1", msg)

    def test_rejects_summary_count_higher_or_lower_than_executed(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "onlyOne", 1, numtests=1)
            + event_block("com.kitsunescan.ExampleTest", "onlyOne", 0, numtests=1)
            + result_footer(2)
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("Summary test count (2) does not match executed tests (1", msg)

    def test_rejects_duplicate_completion_event(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "t1", 1, numtests=2)
            + event_block("com.kitsunescan.ExampleTest", "t1", 0, numtests=2)
            + event_block("com.kitsunescan.ExampleTest", "t1", 0, numtests=2)
            + result_footer(2)
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("Duplicate completion event", msg)

    def test_rejects_mismatched_start_and_completion_identity(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "t1", 1, numtests=1)
            + event_block("com.kitsunescan.ExampleTest", "t2", 0, numtests=1)
            + result_footer(1)
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("without matching start", msg)

    def test_rejects_missing_completion_event_and_missing_numtests(self):
        missing_finish = (
            event_block("com.kitsunescan.ExampleTest", "t1", 1, numtests=1)
            + result_footer(1)
        )
        res = parse_instrumentation_lines(missing_finish.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("missing completion event", msg)

        missing_numtests = (
            event_block("com.kitsunescan.ExampleTest", "t1", 1, numtests=None)
            + event_block("com.kitsunescan.ExampleTest", "t1", 0, numtests=None)
            + result_footer(1)
        )
        res2 = parse_instrumentation_lines(missing_numtests.splitlines())
        ok2, msg2 = validate_shard_result(res2, returncode=0)
        self.assertFalse(ok2)
        self.assertIn("Missing numtests", msg2)

    def test_rejects_conflicting_numtests(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "t1", 1, numtests=1)
            + event_block("com.kitsunescan.ExampleTest", "t1", 0, numtests=2)
            + result_footer(1)
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("Conflicting numtests", msg)

    def test_failure_status_code_fails_even_when_instrumentation_code_is_minus_one(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "broken", 1, numtests=1)
            + event_block(
                "com.kitsunescan.ExampleTest",
                "broken",
                -2,
                numtests=1,
                extra="INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: boom\n    at ExampleTest.kt:12",
            )
            + result_footer(None, raw_stream="\nFAILURES!!!\nTests run: 1,  Failures: 1\n")
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertEqual(res.failed, 1)
        self.assertIn("failures=1", msg)
        self.assertIn("boom", res.failures[0])

    def test_process_crash_fails_closed(self):
        output = (
            event_block("com.kitsunescan.ExampleTest", "crashes", 1, numtests=1)
            + "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n"
        )
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("INSTRUMENTATION_CODE=0", msg)

    def test_zero_tests_or_all_skipped_fails_closed(self):
        empty = result_footer(0)
        res = parse_instrumentation_lines(empty.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("Incomplete instrumentation run", msg)

        only_skip = (
            event_block("com.kitsunescan.FixedSignatureUpgradeTest", "documentSurvivesReplacement", 1, numtests=1)
            + event_block("com.kitsunescan.FixedSignatureUpgradeTest", "documentSurvivesReplacement", -4, numtests=1)
            + result_footer(1)
        )
        res2 = parse_instrumentation_lines(only_skip.splitlines())
        ok2, msg2 = validate_shard_result(res2, returncode=0)
        self.assertFalse(ok2)
        self.assertIn("zero passing tests", msg2)

    def test_missing_ok_summary_or_nonzero_exit_fails(self):
        res = parse_instrumentation_lines(SAMPLE_SUCCESS.splitlines())
        ok, _ = validate_shard_result(res, returncode=1)
        self.assertFalse(ok)

        no_summary = SAMPLE_SUCCESS.replace("OK (2 tests)", "DONE")
        res2 = parse_instrumentation_lines(no_summary.splitlines())
        ok2, msg2 = validate_shard_result(res2, returncode=0)
        self.assertFalse(ok2)
        self.assertIn("OK (N tests)", msg2)


if __name__ == "__main__":
    unittest.main()
