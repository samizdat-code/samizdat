import os
import sqlite3
import tempfile
import unittest
from unittest import mock

from ledger.reports import monthly


class MonthlyTest(unittest.TestCase):
    def test_totals(self):
        path = os.path.join(tempfile.mkdtemp(), "t.sqlite")
        c = sqlite3.connect(path)
        c.execute("create table entries (account text, amount int, month text, day text)")
        c.executemany("insert into entries values (?, ?, ?, ?)",
                      [("a", 5, "2026-11", "2026-11-02"), ("a", 7, "2026-11", "2026-11-03"), ("b", 1, "2026-11", "2026-11-03")])
        c.commit()
        with mock.patch("ledger.db.session.DB", path):
            self.assertEqual(monthly.monthly_totals("2026-11"), [("a", 12), ("b", 1)])


if __name__ == "__main__":
    unittest.main()
