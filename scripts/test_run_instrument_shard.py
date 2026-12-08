import unittest

from run_instrument_shard import parse_instrumentation_lines, validate_shard_result


SAMPLE_SUCCESS = """\
INSTRUMENTATION_STATUS: class=com.kitsunescan.feature.PhaseOneFlowTest
INSTRUMENTATION_STATUS: current=1
INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
INSTRUMENTATION_STATUS: numtests=2
INSTRUMENTATION_STATUS: test=openAndSave
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: class=com.kitsunescan.feature.PhaseOneFlowTest
INSTRUMENTATION_STATUS: current=1
INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
INSTRUMENTATION_STATUS: numtests=2
INSTRUMENTATION_STATUS: test=openAndSave
INSTRUMENTATION_STATUS_CODE: 0
INSTRUMENTATION_STATUS: class=com.kitsunescan.core.data.FixedSignatureUpgradeTest
INSTRUMENTATION_STATUS: current=2
INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
INSTRUMENTATION_STATUS: numtests=2
INSTRUMENTATION_STATUS: test=documentSurvivesReplacement
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: class=com.kitsunescan.core.data.FixedSignatureUpgradeTest
INSTRUMENTATION_STATUS: current=2
INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
INSTRUMENTATION_STATUS: numtests=2
INSTRUMENTATION_STATUS: test=documentSurvivesReplacement
INSTRUMENTATION_STATUS_CODE: -4
INSTRUMENTATION_RESULT: stream=

Time: 12.34

OK (2 tests)


INSTRUMENTATION_CODE: -1
"""


class RunInstrumentShardTest(unittest.TestCase):
    def test_valid_shard_with_assumption_skip_passes(self):
        res = parse_instrumentation_lines(SAMPLE_SUCCESS.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertTrue(ok, msg)
        self.assertEqual(res.passed, 1)
        self.assertEqual(res.assumption_failed, 1)
        self.assertIn("passed=1", msg)

    def test_failure_status_code_fails_even_when_instrumentation_code_is_minus_one(self):
        output = """\
INSTRUMENTATION_STATUS: class=com.kitsunescan.ExampleTest
INSTRUMENTATION_STATUS: test=broken
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: class=com.kitsunescan.ExampleTest
INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: boom
    at com.kitsunescan.ExampleTest.broken(ExampleTest.kt:12)
INSTRUMENTATION_STATUS: test=broken
INSTRUMENTATION_STATUS_CODE: -2
INSTRUMENTATION_RESULT: stream=
FAILURES!!!
Tests run: 1,  Failures: 1
INSTRUMENTATION_CODE: -1
"""
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertEqual(res.failed, 1)
        self.assertIn("failures=1", msg)
        self.assertIn("boom", res.failures[0])

    def test_process_crash_fails_closed(self):
        output = """\
INSTRUMENTATION_STATUS: class=com.kitsunescan.ExampleTest
INSTRUMENTATION_STATUS: test=crashes
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
"""
        res = parse_instrumentation_lines(output.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("INSTRUMENTATION_CODE=0", msg)

    def test_zero_tests_or_all_skipped_fails_closed(self):
        empty = """\
INSTRUMENTATION_RESULT: stream=
OK (0 tests)
INSTRUMENTATION_CODE: -1
"""
        res = parse_instrumentation_lines(empty.splitlines())
        ok, msg = validate_shard_result(res, returncode=0)
        self.assertFalse(ok)
        self.assertIn("Incomplete instrumentation run", msg)

        only_skip = """\
INSTRUMENTATION_STATUS: class=com.kitsunescan.FixedSignatureUpgradeTest
INSTRUMENTATION_STATUS: test=documentSurvivesReplacement
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: class=com.kitsunescan.FixedSignatureUpgradeTest
INSTRUMENTATION_STATUS: test=documentSurvivesReplacement
INSTRUMENTATION_STATUS_CODE: -4
INSTRUMENTATION_RESULT: stream=
OK (1 test)
INSTRUMENTATION_CODE: -1
"""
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
