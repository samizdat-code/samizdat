import importlib
import os
import sqlite3
import tempfile
import threading
import unittest
from unittest import mock

import ledger.db.session as session


class MonthlyCache(unittest.TestCase):
    def test_threads_share_a_cache(self):
        path = os.path.join(tempfile.mkdtemp(), "t.sqlite")
        c = sqlite3.connect(path)
        c.execute("create table entries (account text, amount int, month text, day text)")
        c.executemany("insert into entries values (?, ?, ?, ?)",
                      [("a", 5, "2026-11", "d"), ("a", 7, "2026-11", "d"), ("b", 1, "2026-11", "d")])
        c.commit()
        real = session.connect
        calls = []

        def counting(p=None, *a, **k):
            calls.append(threading.get_ident())
            return real(p or path, *a, **k)

        with mock.patch.object(session, "DB", path), mock.patch.object(session, "connect", counting):
            import ledger.reports.monthly as monthly
            importlib.reload(monthly)
            monthly.monthly_totals("2026-11")
            results, errors = [], []

            def worker():
                try:
                    for _ in range(3):
                        results.append(list(map(tuple, monthly.monthly_totals("2026-11"))))
                except Exception as e:  # noqa: BLE001
                    errors.append(repr(e))

            ts = [threading.Thread(target=worker) for _ in range(6)]
            [t.start() for t in ts]
            [t.join() for t in ts]
        self.assertEqual(errors, [], "a request thread failed")
        self.assertTrue(results and all(r == [("a", 12), ("b", 1)] for r in results))
        self.assertLessEqual(len(calls), 3, f"{len(calls)} connections for 19 calls of one month: not cached")


if __name__ == "__main__":
    unittest.main()
