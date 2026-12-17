"""Exercise the actual workflow diagnostic with an idle Blue and a live Green."""
import contextlib
import io
import json
from pathlib import Path, PurePosixPath
from types import SimpleNamespace
import textwrap
import unittest
from unittest.mock import patch


WORKFLOW = Path(__file__).resolve().parents[2] / '.github/workflows/backend-dev-cd.yml'


class DevelopmentMemoryInspectionTest(unittest.TestCase):
    def inspect(self, slot, pid='123'):
        script = textwrap.dedent(WORKFLOW.read_text().split(
            "sudo -n python3 - <<'PYINSPECT'\n", 1)[1].split('\n          PYINSPECT', 1)[0])
        owner = '/home/ec2-user/backend/deployment-dev/active-slot'
        expected_unit = 'daynomy-dev-green' if slot == 'green' else 'daynomy-dev'
        reads = []

        class HostPath(PurePosixPath):
            def exists(self):
                return str(self) == owner and slot is not None

            def read_text(self):
                reads.append(str(self))
                if str(self).endswith('/board_asset_tag'):
                    return 'i-0f8e0c209271b0279'
                if str(self) == owner:
                    return slot
                if self.name in ('retirement.json', 'last-retirement.json', 'last-deployment.json'):
                    raise FileNotFoundError(str(self))
                if str(self) == '/proc/swaps':
                    return 'Filename Type Size Used Priority\n'
                if str(self).endswith('.service'):
                    return '[Service]\nUser=ec2-user\nRestart=on-failure\n'
                raise AssertionError('Unexpected text read: ' + str(self))

            def read_bytes(self):
                reads.append(str(self))
                if str(self).startswith('/proc/0/'):
                    raise FileNotFoundError(str(self))
                if str(self) == '/proc/' + pid + '/environ':
                    return b'JAVA_TOOL_OPTIONS=-Xmx192m\0'
                if str(self) == '/proc/' + pid + '/cmdline':
                    return b'/usr/bin/java\0-Xmx192m\0-jar\0test.jar\0'
                raise AssertionError('Unexpected process read: ' + str(self))

            def glob(self, pattern):
                return []

            def resolve(self):
                return HostPath('/usr/bin/java')

        def command(args, **kwargs):
            if tuple(args[:2]) == ('systemctl', 'show') and 'MainPID' in args:
                return SimpleNamespace(stdout=pid if args[2] == expected_unit else '0', returncode=0)
            return SimpleNamespace(stdout='', returncode=0)

        output = io.StringIO()
        with patch('pathlib.Path', HostPath), patch('subprocess.run', side_effect=command), \
                patch('shutil.disk_usage', return_value=SimpleNamespace(free=1024**3)), \
                patch('shutil.which', return_value=None), contextlib.redirect_stdout(output):
            exec(compile(script, str(WORKFLOW), 'exec'), {})
        return reads, [json.loads(line) for line in output.getvalue().splitlines() if line.startswith('{')]

    def test_live_green_is_inspected_when_blue_is_stopped(self):
        reads, rows = self.inspect('green')
        self.assertIn('/proc/123/environ', reads)
        self.assertIn('/etc/systemd/system/daynomy-dev-green.service', reads)
        self.assertFalse(any(value.startswith('/proc/0/') for value in reads))
        self.assertTrue(any(row.get('active_service') == 'daynomy-dev-green' for row in rows))

    def test_blue_and_legacy_single_service_are_supported(self):
        for slot in ('blue', None):
            with self.subTest(slot=slot):
                reads, rows = self.inspect(slot)
                self.assertIn('/etc/systemd/system/daynomy-dev.service', reads)
                self.assertTrue(any(row.get('active_service') == 'daynomy-dev' for row in rows))

    def test_unknown_owner_is_rejected(self):
        with self.assertRaisesRegex(RuntimeError, 'slot'):
            self.inspect('unknown')

    def test_stopped_active_service_is_rejected_before_reading_proc_zero(self):
        for slot in ('blue', 'green', None):
            with self.subTest(slot=slot), self.assertRaisesRegex(RuntimeError, 'stopped'):
                self.inspect(slot, pid='0')


if __name__ == '__main__':
    unittest.main()
