import unittest
from datetime import date
from unittest import mock

from jobs import export


class ExportTest(unittest.TestCase):
    def test_weekday_average(self):
        with mock.patch("ledger.fx.rates_for", return_value=[("EUR", 1.0), ("GBP", 2.0)]), \
             mock.patch("jobs.export.write_report"):
            self.assertAlmostEqual(export.nightly(date(2026, 12, 2)), 1.5)


if __name__ == "__main__":
    unittest.main()
