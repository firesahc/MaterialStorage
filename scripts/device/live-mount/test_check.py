"""python -B -m unittest discover -s scripts/device/live-mount"""
import io
import json
import unittest
from unittest.mock import patch

import check


NAMES = ['com.example', 'com.example:push']
IDENTITIES = ['com.example 112 1010012 1234 mnt:[13]', 'com.example:push 113 1010012 1440 mnt:[14]']
PHYSICAL = ['22 123 1023 1023 771 41f9', '22 456 1023 1023 700 41c0']
VISIBLE = '51 789 0 9997 770 41f8'
ARGS = ['--serial', 'fake', '--user', '10', '--package', 'com.example',
        '--process', NAMES[0], '--process', NAMES[1], '--source', 'A', '--target', 'B']


def sample():
    return IDENTITIES + PHYSICAL + [VISIBLE] * 4 + PHYSICAL + IDENTITIES


class CheckTest(unittest.TestCase):
    def test_same_view(self):
        result = check.parse('\n'.join(sample()), 10, NAMES)
        self.assertTrue(result['matched'])
        self.assertEqual(result['physical']['target']['mode'], '700')
        self.assertEqual(result['processes'][1]['startTicks'], 1440)

    def test_first_process_lost_view(self):
        for key in ['51 456', '99 789']:
            lines = sample()
            lines[5] = VISIBLE.replace('51 789', key)
            result = check.parse('\n'.join(lines), 10, NAMES)
            self.assertFalse(result['matched'])
            self.assertEqual([p['matched'] for p in result['processes']], [False, True])

    def test_uncertain_samples(self):
        for index, value in [(-1, IDENTITIES[1].replace('1440', '1441')),
                             (-2, IDENTITIES[0].replace('[13]', '[15]')),
                             (-3, PHYSICAL[1].replace('456', '457')),
                             (4, VISIBLE.replace('41f8', '81f8'))]:
            lines = sample()
            lines[index] = value
            with self.assertRaises(ValueError):
                check.parse('\n'.join(lines), 10, NAMES)
        with self.assertRaises(ValueError):
            check.parse('\n'.join(sample()), 0, NAMES)
        with self.assertRaises(ValueError):
            check.parse('\n'.join(sample()[:-1]), 10, NAMES)

    @patch('check.subprocess.run')
    def test_preview_and_invalid_paths_never_touch_device(self, run):
        with patch('sys.stdout', new_callable=io.StringIO) as out, patch('sys.stderr', io.StringIO()):
            self.assertEqual(check.main(ARGS), 0)
            self.assertFalse(json.loads(out.getvalue())['execute'])
            for bad in ['../B', '/B', 'A', 'B\nC']:
                with self.assertRaises(SystemExit):
                    check.main(ARGS[:-1] + [bad, '--execute'])
        run.assert_not_called()

    @patch('check.subprocess.run')
    def test_explicit_execution(self, run):
        run.return_value.stdout = '\n'.join(sample()).encode()
        with patch('sys.stdout', new_callable=io.StringIO) as out:
            self.assertEqual(check.main(ARGS + ['--execute']), 0)
            self.assertTrue(json.loads(out.getvalue())['matched'])
        self.assertEqual(run.call_args.args[0][:3], ['adb', '-s', 'fake'])
        run.return_value.stdout = b''
        with patch('sys.stdout', new_callable=io.StringIO) as out:
            self.assertEqual(check.main(ARGS + ['--execute']), 2)
            self.assertIsNone(json.loads(out.getvalue())['matched'])
