import json, sqlite3, tempfile, unittest
from pathlib import Path

import bench


class MemoryReplay(unittest.TestCase):
    def test_verdict_says_no_more_than_the_pair_supports(self):
        self.assertIn("not measured", bench.memory_verdict(0.2, 0.9, 0))
        self.assertEqual("better with memory", bench.memory_verdict(0.5, 0.6, 3))
        self.assertEqual("worse with memory", bench.memory_verdict(0.6, 0.5, 3))
        self.assertEqual("no visible difference", bench.memory_verdict(0.5, 0.52, 3))

    def trial(self, shown):
        d = Path(tempfile.mkdtemp())
        (d / "agent").mkdir()
        c = sqlite3.connect(d / "agent/samizdat.sqlite3")
        c.executescript("""create table runs (id text, started_at text);
                           create table knowledge (id text, run_id text);
                           create table events (run_id text, kind text, data text);
                           insert into runs values ('old', '1'), ('new', '2');
                           insert into knowledge values ('k-old', 'old'), ('k-new', 'new');""")
        for kind, ids in shown:
            c.execute("insert into events values ('new', ?, ?)", (kind, json.dumps({"ids": ids})))
        c.commit()
        return d

    def test_only_an_earlier_runs_memory_counts_as_delivered(self):
        self.assertEqual(0, bench.delivered(self.trial([("exposed", ["k-new"])])))
        self.assertEqual(1, bench.delivered(self.trial([("exposed", ["k-new", "k-old"]), ("recall", ["k-old"])])))
        self.assertEqual(0, bench.delivered(self.trial([])))


class ProviderRefusal(unittest.TestCase):
    # fh3/mb, 2026-12-04: GLM's 5-hour cap refused every call of a third of the
    # trials, which then scored 0 as if the model had failed the task.
    def test_a_trial_the_provider_refused_is_not_a_model_result(self):
        from collections import Counter
        self.assertTrue(bench.refused(Counter({"__provider_error__": 300})))
        self.assertTrue(bench.refused(Counter({"__provider_error__": 117, "eval": 30, "write_file": 4})))
        self.assertFalse(bench.refused(Counter({"__provider_error__": 2, "eval": 40})))
        self.assertFalse(bench.refused(Counter()))


class NoStart(unittest.TestCase):
    # mb2, 2026-12-04: setup (apt-get, the bundle) runs 4-6 min against harbor's
    # 360 s, and six trials whose agent never ran were averaged in as 0.
    def test_a_trial_whose_agent_never_started_is_not_a_result(self):
        self.assertTrue(bench.never_started("AgentSetupTimeoutError"))
        self.assertTrue(bench.never_started("EnvironmentStartTimeoutError"))
        self.assertFalse(bench.never_started("AgentTimeoutError"))
        self.assertFalse(bench.never_started(None))

    def test_an_empty_store_reads_as_no_activity(self):
        d = Path(tempfile.mkdtemp())
        (d / "agent").mkdir()
        (d / "agent/samizdat.sqlite3").write_bytes(b"")
        self.assertEqual({}, dict(bench.samizdat_trial(d)["tools"]))

    def test_setup_gets_more_than_harbors_default(self):
        cmd = bench.harbor_cmd("x", "samizdat", bench.argparse.Namespace(
            provider="glm", effort=None, window=None, acceptance_build=False, concurrent=1, attempts=1, tasks=None))
        self.assertIn("--agent-setup-timeout-multiplier", cmd)


if __name__ == "__main__":
    unittest.main()
