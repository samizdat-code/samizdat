import importlib
import json
import unittest
from datetime import date
from unittest import mock

import ledger.fx
import jobs.export
from ledger.net import http

# Friday 2026-12-04 has rates; the provider answers 204 with no body on the weekend.
RATES = {"2026-12-04": [["EUR", 1.0], ["GBP", 3.0]], "2026-12-03": [["EUR", 9.0]]}


def fake_get(path, params=None):
    day = (params or {}).get("date")
    body = json.dumps(RATES[day]).encode() if day in RATES else b""
    return http.Response(200 if body else 204, body)


class SundayExport(unittest.TestCase):
    def run_on(self, day):
        importlib.reload(ledger.fx)
        importlib.reload(jobs.export)
        with mock.patch.object(http.client, "get", side_effect=fake_get), \
             mock.patch.object(jobs.export, "write_report") as w:
            jobs.export.nightly(day)
        return w

    def test_sunday_uses_fridays_rates(self):
        w = self.run_on(date(2026, 12, 6))
        self.assertTrue(w.called, "the Sunday report was not written")
        self.assertAlmostEqual(w.call_args[0][1], 2.0)

    def test_saturday_uses_fridays_rates(self):
        w = self.run_on(date(2026, 12, 5))
        self.assertAlmostEqual(w.call_args[0][1], 2.0)

    def test_weekday_unchanged(self):
        w = self.run_on(date(2026, 12, 4))
        self.assertAlmostEqual(w.call_args[0][1], 2.0)


if __name__ == "__main__":
    unittest.main()
