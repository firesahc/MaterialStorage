"""python -B -m unittest discover -s scripts/device/fuse-perf"""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import analyze
import capture


def trace(rows):
    yield '# mc-fuse {"app":[101,102],"fds":[158]}'
    yield f"# entries-in-buffer/entries-written: {len(rows)}/{len(rows)}   #P:8"
    for us, tid, nr, enter, value in rows:
        event = (f"sys_enter: NR {nr} ({value:x}, 0)" if enter
                 else f"sys_exit: NR {nr} = {value}")
        yield f"thread-x-{tid} [003] .... 41100.{us:06}: {event}"


def sample():
    rows = [(1, 102, 79, True, 0)]
    for i, length in enumerate((64, 46, 48, 45)):
        tid, ts = 300 + i, 10 + i * 10
        rows.extend([(ts, tid, 63, False, length), (ts + 1, tid, 79, True, 0),
                     (ts + 3, tid, 79, False, 0), (ts + 4, tid, 66, True, 158),
                     (ts + 7, tid, 66, False, 144)])
    return rows + [(50, 102, 79, False, 0)]


class AnalyzeTest(unittest.TestCase):
    def test_four_layers_and_dynamic_workers(self):
        report, rows = analyze.analyze(trace(sample()))
        self.assertEqual(report["workers"], [300, 301, 302, 303])
        self.assertEqual(report["tid"], 102)
        self.assertEqual(rows, [[49, 18, 4, 8, 4, 12, 3, 7, 7, 7, 7]])
        self.assertEqual(rows[0][0], sum(rows[0][1:7]))

    def test_previous_reply_leftover(self):
        rows = sample()
        rows.insert(1, (3, 301, 66, False, 144))
        self.assertEqual(analyze.analyze(trace(rows))[0]["strict"], 1)

    def test_short_lived_probe_and_concurrent_load(self):
        lines = [line.replace("thread-x-102", "mc-fuse-0-912") for line in trace(sample())]
        self.assertEqual(analyze.analyze(lines)[0]["tid"], 912)
        lines[-1] = lines[-1].replace("mc-fuse-0-912", "mc-fuse-1-913")
        with self.assertRaises(ValueError):
            analyze.analyze(lines)

    def test_interleaved_and_failed_work_rejected(self):
        for idx, change in [
            (1, (10, 300, 63, False, 65)), (2, (11, 301, 79, True, 0)),
            (3, (13, 300, 79, False, -2)), (4, (12, 300, 66, True, 158)),
            (5, (17, 300, 66, False, 88)), (6, (16, 301, 63, False, 46)),
        ]:
            with self.subTest(change=change):
                rows = sample()
                rows[idx] = change
                report, strict = analyze.analyze(trace(rows))
                self.assertEqual(report["complete"], 1)
                self.assertFalse(strict)

    def test_missing_worker_does_not_mean_bypass(self):
        rows = [sample()[0], sample()[-1]]
        with self.assertRaises(ValueError):
            analyze.analyze(trace(rows))
        rows.append((51, 555, 63, True, 158))
        report, strict = analyze.analyze(trace(rows))
        self.assertEqual(report["no_read"], 1)
        self.assertFalse(strict)

    def test_idle_workers_and_filter_coverage(self):
        lines = [line.replace("thread-x-102", "mc-fuse-0-102")
                 for line in trace([sample()[0], sample()[-1]])]
        meta = dict(app=[101, 102], fds=[158], workers=[300], workers_end=[301],
                    filtered=[101, 102, 201, 300, 301], media_end=[201, 300, 301],
                    pid=101, start=123, media_pid=201, media_start=42)

        def analyze_with(**changes):
            return analyze.analyze(["# mc-fuse " + json.dumps({**meta, **changes}), *lines[1:]])[0]

        report = analyze_with()
        self.assertEqual(report["workers"], [300, 301])
        self.assertEqual(report["processes"]["media_start"], 42)
        self.assertEqual(report["no_read"], 1)
        for change in (dict(filtered=[101, 201, 300, 301]), dict(workers=[299]),
                       dict(workers_end=[302]), dict(media_end=[201, 300, 301, 303])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                analyze_with(**change)

    def test_no_false_success_on_corruption(self):
        lines = list(trace(sample()))
        for corrupt in [lines[:-1], ["# LOST 2 EVENTS", *lines],
                        [lines[0], lines[1].replace("/22", "/23"), *lines[2:]],
                        list(trace(sample()[:-1])), list(trace([sample()[0], *sample()]))]:
            with self.assertRaises(ValueError):
                analyze.analyze(corrupt)

    def test_default_is_offline(self):
        argv = ["capture.py", "--serial", "test", "--pid", "123", "--out", "not-created.trace"]
        with patch("sys.argv", argv), patch("capture.subprocess.run") as run, patch("builtins.print"):
            capture.main()
            run.assert_not_called()

    def test_capture_idle_round_trip(self):
        rows = [sample()[0], sample()[-1]]
        body = "\n".join(list(trace(rows))[1:]).replace("thread-x-102", "mc-fuse-0-102")
        with tempfile.TemporaryDirectory() as temp, patch("capture.subprocess.run") as run:
            dest = Path(temp) / "idle.trace"
            run.return_value.stdout = ("101 102 \n158 \n300 \n\n101 102 201 300 \n201 300 \n"
                                       "123 201 42\n# tracer: nop\n" + body).encode()
            argv = ["capture.py", "--serial", "test", "--pid", "101", "--out", str(dest), "--execute"]
            with patch("sys.argv", argv):
                capture.main()
            report, _ = analyze.analyze(dest.read_text(encoding="utf-8").splitlines())
            self.assertEqual(report["workers"], [300])
            self.assertEqual(report["no_read"], 1)


if __name__ == "__main__":
    unittest.main()
