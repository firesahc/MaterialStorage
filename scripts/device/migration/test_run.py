import io
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

import run


class MigrationTest(unittest.TestCase):
    @patch('run.subprocess.run')
    def test_requires_execute_and_serial(self, tool):
        with patch('sys.argv', ['run.py', '--serial', 'test']), patch('sys.stdout', io.StringIO()):
            run.main()
        with patch('sys.argv', ['run.py', '--execute']), patch('sys.stderr', io.StringIO()):
            with self.assertRaises(SystemExit):
                run.main()
        tool.assert_not_called()

    @patch('run.run', side_effect=subprocess.CalledProcessError(1, 'mkdir'))
    def test_no_cleanup_when_directory_was_not_created(self, command):
        with patch('sys.stdout', io.StringIO()), self.assertRaises(subprocess.CalledProcessError):
            run.execute(Path('.'), 'test')
        self.assertEqual(command.call_count, 1)
        create = command.call_args.args[-1]
        self.assertIn('2000', create)
        self.assertRegex(create, r'mkdir -m 700 /data/local/tmp/mc-migration-[a-f0-9]{24}$')

    @patch('run.run')
    @patch('run.subprocess.run')
    def test_incomplete_output_fails_and_cleans_own_files(self, shell, command):
        shell.return_value.stdout = 'files OK'
        with patch('sys.stdout', io.StringIO()), self.assertRaises(RuntimeError):
            run.execute(Path('.'), 'test')
        remote = command.call_args_list[0].args[-1].split()[-1]
        self.assertEqual(command.call_args.args[-1],
                         f'rm -f {remote}/probe.jar {remote}/app.apk && rmdir {remote}')
