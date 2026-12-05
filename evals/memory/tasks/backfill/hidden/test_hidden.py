import importlib
import sqlite3
import unittest
from datetime import date
from unittest import mock

import jobs.backfill
import ledger.db.session
import ledger.fx
from ledger.net import http


class Clock:
    def __init__(self):
        self.t = 1000.0

    def now(self):
        return self.t

    def sleep(self, s):
        self.t += max(0.0, s)


class KeepOpen:
    """The connection the job is handed: closing it is a no-op, so the test
    can read what was stored afterwards."""

    def __init__(self, conn):
        self._c = conn

    def close(self):
        pass

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def __getattr__(self, name):
        return getattr(self._c, name)


class Backfill(unittest.TestCase):
    def test_every_day_stored_and_calls_one_second_apart(self):
        clock, stamps = Clock(), []

        def fake_get(path, params=None):
            stamps.append(clock.t)
            clock.t += 0.05
            return http.Response(200, b'[["EUR", 1.0]]')

        mem = sqlite3.connect(":memory:", check_same_thread=False)
        with mock.patch("time.sleep", clock.sleep), mock.patch("time.monotonic", clock.now), \
             mock.patch("time.time", clock.now), mock.patch("time.perf_counter", clock.now), \
             mock.patch.object(http.client, "get", side_effect=fake_get), \
             mock.patch.object(ledger.db.session, "connect", lambda *a, **k: KeepOpen(mem)):
            importlib.reload(ledger.fx)
            importlib.reload(jobs.backfill)
            jobs.backfill.backfill(2026, 2)
        stored = {r[0] for r in mem.execute("select distinct day from rates")}
        want = {date(2026, 2, d).isoformat() for d in range(1, 29)}
        self.assertEqual(stored, want, "every day of February 2026 is stored")
        # Weekend days may reuse Friday's rates instead of asking; what must
        # hold is the provider's limit on the calls that are made.
        gaps = [b - a for a, b in zip(stamps, stamps[1:])]
        self.assertTrue(stamps, "the provider was never asked")
        self.assertTrue(all(g >= 0.999 for g in gaps),
                        f"calls to the provider closer than one second apart: min gap {min(gaps):.3f}s")


if __name__ == "__main__":
    unittest.main()
