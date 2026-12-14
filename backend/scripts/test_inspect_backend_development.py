import contextlib
import io
import json
import tempfile
import os
import subprocess
import textwrap
import importlib.util
from types import SimpleNamespace
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('inspect_dev', Path(__file__).with_name('inspect_backend_development.py'))
inspect = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inspect)


class InspectionTest(unittest.TestCase):
    def test_old_development_and_new_production_instances_are_rejected_before_inspection(self):
        for instance in ('i-0f2e92d9c7bd8fe06', 'i-0618515972c20bf37'):
            with self.subTest(instance=instance), patch('sys.argv', ['inspect']), patch.object(
                    Path, 'read_text', return_value=instance), patch.object(
                    inspect.subprocess, 'check_output') as command:
                with self.assertRaisesRegex(RuntimeError, 'non-development instance'):
                    inspect.main()
                command.assert_not_called()

    def setUp(self):
        self.properties = {'ActiveState': 'active', 'MainPID': '123', 'NRestarts': '82',
                           'ExecMainStartTimestampMonotonic': '10000'}
        self.baseline = {'active_unit': 'daynomy-dev', 'properties': self.properties.copy()}

    def test_historical_restarts_do_not_fail_healthy_unchanged_process(self):
        inspect.require_running(self.properties)
        inspect.verify_baseline(self.baseline, 'daynomy-dev', self.properties)

    def test_restart_counter_pid_or_start_time_change_is_rejected(self):
        for field, value in [('NRestarts', '83'), ('NRestarts', '0'), ('MainPID', '456'),
                             ('ExecMainStartTimestampMonotonic', '20000')]:
            with self.subTest(field=field, value=value), self.assertRaisesRegex(RuntimeError, 'restarted'):
                inspect.verify_baseline(self.baseline, 'daynomy-dev', {**self.properties, field: value})

    def test_stopped_or_missing_pid_fails(self):
        for properties in [{**self.properties, 'ActiveState': 'failed'}, {**self.properties, 'MainPID': '0'}]:
            with self.assertRaisesRegex(RuntimeError, 'stopped'):
                inspect.require_running(properties)

    def test_intentional_switch_and_retirement_are_allowed(self):
        new = {**self.properties, 'MainPID': '456', 'NRestarts': '0'}
        old = {**self.properties, 'ActiveState': 'inactive', 'MainPID': '0', 'NRestarts': '0'}
        with patch.object(inspect, 'service_properties', return_value=old):
            inspect.verify_baseline(self.baseline, 'daynomy-dev-green', new)

    def test_new_candidate_restart_is_rejected(self):
        with self.assertRaisesRegex(RuntimeError, 'New development JVM restarted'):
            inspect.verify_baseline(self.baseline, 'daynomy-dev-green', {**self.properties, 'NRestarts': '1'})

    def test_retained_old_jvm_restart_is_rejected(self):
        with patch.object(inspect, 'service_properties', return_value={**self.properties, 'MainPID': '789'}):
            with self.assertRaisesRegex(RuntimeError, 'restarted'):
                inspect.verify_baseline(self.baseline, 'daynomy-dev-green', {**self.properties, 'NRestarts': '0'})

    def test_cli_records_baseline_then_checks_apis_and_detects_late_restart(self):
        with tempfile.TemporaryDirectory() as directory:
            baseline = Path(directory) / 'baseline.json'
            read_text = Path.read_text
            def read(path, *args, **kwargs):
                value = str(path)
                if value.endswith('board_asset_tag'):
                    return 'i-0f8e0c209271b0279'
                if value == '/proc/meminfo':
                    return 'MemAvailable: 744580 kB\n'
                if value.endswith('active-slot'):
                    return 'blue'
                return read_text(path, *args, **kwargs)
            def response(url, **kwargs):
                payload = {'status': 'UP'} if 'actuator' in url else {'items': []}
                stream = io.StringIO(json.dumps(payload))
                stream.headers = {'X-Daynomy-Slot': 'blue'}
                stream.status = 200
                return stream
            with contextlib.ExitStack() as stack:
                stack.enter_context(patch.object(Path, 'read_text', read))
                stack.enter_context(patch.object(Path, 'exists', return_value=True))
                stack.enter_context(patch.object(Path, 'resolve', return_value=Path('fixture.jar')))
                stack.enter_context(patch.object(Path, 'read_bytes', return_value=b'jar'))
                output = '\n'.join(key + '=' + value for key, value in self.properties.items())
                state = stack.enter_context(patch.object(inspect.subprocess, 'check_output', return_value=output))
                stack.enter_context(patch.object(inspect.subprocess, 'run', return_value=SimpleNamespace(stdout='', returncode=0)))
                requests = stack.enter_context(patch.object(inspect.urllib.request, 'urlopen', side_effect=response))
                stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
                with patch('sys.argv', ['inspect', '--record-baseline', str(baseline)]):
                    inspect.main()
                requests.assert_not_called()
                self.assertEqual(json.loads(read_text(baseline)), self.baseline)
                with patch('sys.argv', ['inspect', '--baseline', str(baseline)]):
                    inspect.main()
                    self.assertEqual(requests.call_count, 3)
                    state.side_effect = [output, output, output.replace('NRestarts=82', 'NRestarts=83')]
                    with self.assertRaisesRegex(RuntimeError, 'restarted'):
                        inspect.main()
                with patch('sys.argv', ['inspect', '--baseline', str(baseline.with_name('missing.json'))]):
                    state.side_effect = None
                    with self.assertRaises(FileNotFoundError):
                        inspect.main()

    def test_workflow_passes_the_current_run_baseline_and_propagates_inspection_failure(self):
        workflow = (Path(__file__).resolve().parents[2] / '.github/workflows/backend-dev-cd.yml').read_text()
        step = workflow.split('      - name: Verify development instance and API\n', 1)[1].split('\n  verify-development:', 1)[0]
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            stub = root / 'python3'
            stub.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$ARGUMENTS"\nexit "${INSPECTION_EXIT:-0}"\n')
            stub.chmod(0o755)
            arguments = root / 'arguments'
            env = {**os.environ, 'PATH': str(root) + os.pathsep + os.environ['PATH'],
                   'RUNNER_TEMP': str(root), 'GITHUB_RUN_ID': '123', 'GITHUB_RUN_ATTEMPT': '2',
                   'ARGUMENTS': str(arguments), 'BASELINE_RECORDED': 'true'}
            result = subprocess.run(['bash', '-e', '-c', script], env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(arguments.read_text().splitlines(), [
                'backend/scripts/inspect_backend_development.py', '--baseline',
                str(root / 'daynomy-dev-baseline-123-2.json')])
            result = subprocess.run(['bash', '-e', '-c', script], env={**env, 'INSPECTION_EXIT': '1'}, capture_output=True)
            self.assertEqual(result.returncode, 1)
            result = subprocess.run(['bash', '-e', '-c', script], env={**env, 'BASELINE_RECORDED': ''}, capture_output=True)
            self.assertEqual(result.returncode, 0)
            self.assertEqual(arguments.read_text().splitlines(), ['backend/scripts/inspect_backend_development.py'])

    def test_incomplete_service_state_is_rejected(self):
        with patch.object(inspect.subprocess, 'check_output', return_value='ActiveState=active\n'):
            with self.assertRaisesRegex(RuntimeError, 'Incomplete'):
                inspect.service_properties('daynomy-dev')


if __name__ == '__main__':
    unittest.main()
