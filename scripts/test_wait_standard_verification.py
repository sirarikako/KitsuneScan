import unittest

from wait_standard_verification import standard_state


def job(name, status="completed", conclusion="success", run_id=123, head_sha="abc"):
    return dict(name=name, status=status, conclusion=conclusion, run_id=run_id, head_sha=head_sha)


class WaitStandardVerificationTest(unittest.TestCase):
    def test_success(self):
        self.assertEqual(standard_state([job("verify"), job("sign-and-verify")], "123", "abc"), "success")

    def test_pending(self):
        self.assertEqual(standard_state([job("verify")], "123", "abc"), "pending")
        self.assertEqual(standard_state([job("verify"), job("sign-and-verify", "in_progress", None)], "123", "abc"), "pending")

    def test_terminal_failures(self):
        for conclusion in ("failure", "cancelled", "skipped", "timed_out", None):
            with self.subTest(conclusion=conclusion), self.assertRaises(RuntimeError):
                standard_state([job("verify"), job("sign-and-verify", conclusion=conclusion)], "123", "abc")

    def test_wrong_provenance(self):
        for invalid in (job("verify", run_id=999), job("verify", head_sha="wrong")):
            with self.assertRaises(RuntimeError):
                standard_state([invalid, job("sign-and-verify")], "123", "abc")

    def test_duplicate_job(self):
        with self.assertRaises(RuntimeError):
            standard_state([job("verify"), job("verify"), job("sign-and-verify")], "123", "abc")


if __name__ == "__main__":
    unittest.main()
