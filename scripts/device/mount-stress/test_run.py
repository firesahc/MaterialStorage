"""python -B -m unittest discover -s scripts/device/mount-stress"""
import io
import json
import subprocess
import sys
import unittest
from unittest.mock import patch

import run


class StressTest(unittest.TestCase):
    def test_dry_run_does_not_call_tools(self):
        with patch.object(sys, 'argv', ['run.py']), patch('run.subprocess.run') as tool, \
                patch('sys.stdout', new_callable=io.StringIO) as out:
            self.assertEqual(run.main(), 0)
            self.assertFalse(json.loads(out.getvalue())['execute'])
            tool.assert_not_called()

    def test_execute_requires_serial(self):
        with patch.object(sys, 'argv', ['run.py', '--execute']), patch('run.subprocess.run') as tool:
            with self.assertRaises(ValueError):
                run.main()
            tool.assert_not_called()

    def test_namespace_fd_and_target_disposition_are_isolated(self):
        source = (run.ROOT / run.CPP / 'Mount.cpp').read_text(encoding='utf-8')
        transformed = run.isolate(source)
        self.assertIn('static void terminate_target_if_same(', transformed)
        self.assertIn('sys_kill(child, SIGKILL)', transformed)
        self.assertEqual(transformed.count('sys_open("/dev/null",'), 1)
        self.assertEqual(transformed.count('++forkCalls; int child_pid = sys_fork();'), 1)
        self.assertIn('setns(nsFd, CLONE_NEWNS)', transformed)
        with self.assertRaises(ValueError):
            run.isolate(source.replace('switch_mnt_ns', 'switch_namespace'))
        self.assertEqual(transformed.count('terminate_target_if_same('), 1)
        with self.assertRaises(ValueError):
            run.isolate(transformed)
        with self.assertRaises(ValueError):
            run.isolate(source + '\nterminate_target_if_same(x);')
        with self.assertRaises(ValueError):
            run.isolate(source + '\nsys_mount(x);')

    def test_invalid_plan_must_fail_before_fork(self):
        for i, (_, stage, index, error) in enumerate(run.INVALID):
            expected = dict(plan='invalid', success=False, stage=stage, failedIndex=index,
                            errno=error, phase=0, phaseName='prepare', namespaceDirty=False,
                            forkCalls=0, childExit=-1, childSignal=0, targetTerminated=False,
                            targetDisposition='')
            self.assertTrue(run.check_invalid(expected.copy(), i))
            for key, value in [('forkCalls', 1), ('namespaceDirty', True), ('phase', 3),
                               ('stage', 'success'), ('failedIndex', index + 1), ('errno', 0)]:
                row = {**expected, key: value}
                self.assertFalse(run.check_invalid(row, i))
                self.assertEqual(row['mismatches'], [key])

    def test_invalid_bypasses_pressure_and_rejects_baseline(self):
        with patch.object(sys, 'argv', ['run.py', '--plan', 'invalid']), \
                patch('sys.stdout', new_callable=io.StringIO) as out:
            self.assertEqual(run.main(), 0)
            options = json.loads(out.getvalue())
            self.assertEqual(options['iterations'], 10)
            self.assertEqual(options['pressure'], 'none')
            sys.argv.extend(['--variant', 'baseline'])
            with patch('sys.stderr', io.StringIO()), self.assertRaises(SystemExit):
                run.main()

    def test_failure_is_reported_and_only_owned_files_are_cleaned(self):
        status = b'{"iteration":0,"uid":2000,"success":false,"stage":"child_result_timeout"}\n'
        adb = subprocess.CompletedProcess([], 0, stdout=status)
        digest = run.hashlib.sha256(b'probe').hexdigest()
        args = ['run.py', '--execute', '--serial', 'isolated']
        with patch.object(sys, 'argv', args), patch('run.subprocess.run', return_value=adb) as tool, \
                patch('run.Path.read_text', return_value=json.dumps({'sha256': digest})), \
                patch('run.Path.read_bytes', return_value=b'probe'), \
                patch('sys.stdout', new_callable=io.StringIO) as out:
            self.assertEqual(run.main(), 1)
            self.assertEqual(json.loads(out.getvalue())['stage'], 'child_result_timeout')
            commands = [call.args[0] for call in tool.call_args_list]
            for command in commands:
                self.assertEqual(command[:3], ['adb', '-s', 'isolated'])
            root = commands[0][-1].split()[-1]
            self.assertRegex(root, r'^/data/local/tmp/mc-mount-stress-[a-f0-9]{24}$')
            self.assertEqual(commands[-1][-1], f'rm -f {root}/probe.jar {root}/libstress.so && rmdir {root}')
