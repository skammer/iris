import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch


class RetryTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec = importlib.util.spec_from_file_location("hn", Path(__file__).resolve().parents[1] / "hn-digest-input.py")
        cls.hn = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.hn)

    def simulate(self, failures, deadline=12):
        hn = self.hn
        self.fetch = self.enterContext(patch.object(hn, "fetch", side_effect=failures))
        self.sleep = self.enterContext(patch.object(hn.time, "sleep"))
        self.enterContext(patch.object(hn.time, "monotonic", return_value=0))
        return hn.listing(hn.HN, deadline)

    def test_five_second_spacing(self):
        hn = self.hn
        with patch.object(hn, "_next_hn_request", 0), patch.object(hn.time, "sleep") as sleep:
            with patch.object(hn.time, "monotonic", side_effect=[100, 100, 101, 105]):
                hn.pace_hn()
                hn.pace_hn()
            sleep.assert_called_once_with(4)
            self.assertEqual(hn._next_hn_request, 110)

    def test_temporary_limits(self):
        err = self.hn.HTTPStatusError
        self.assertEqual(self.simulate([err(429, "best", "3"), err(503, "best", None), "ok"]), "ok")
        self.assertEqual([call.args for call in self.sleep.call_args_list], [(3,), (4,)])

    def test_long_retry_after(self):
        with self.assertRaises(self.hn.HTTPStatusError):
            self.simulate([self.hn.HTTPStatusError(429, "best", "60")])
        self.sleep.assert_not_called()

    def test_at_most_three_requests(self):
        with self.assertRaises(self.hn.HTTPStatusError):
            self.simulate([self.hn.HTTPStatusError(502, "best", None)] * 3)
        self.assertEqual(self.fetch.call_count, 3)

    def test_permanent_error(self):
        with self.assertRaises(self.hn.HTTPStatusError):
            self.simulate([self.hn.HTTPStatusError(404, "best", None)])
        self.sleep.assert_not_called()

    def test_http_date(self):
        with patch.object(self.hn.time, "time", return_value=100):
            self.assertEqual(self.hn.retry_delay("Thu, 01 Jan 1970 00:01:47 GMT", 2), 7)
