"""Execute the workflow's account-selection block with synthetic values only."""
import base64
import gzip
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[4]
WORKFLOW = (ROOT / '.github/workflows/k6-dev.yml').read_text()
PREFIX = 'K6_ACCOUNTS_JSON_GZ_BASE64'
DEDICATED = 'K6_ASYNC_ACCOUNTS_JSON_GZ_BASE64'
ASYNC_SCRIPT = 'loadtest/portfolio/analysis/portfolio-analysis-async.js'
START = '          if [[ "$K6_SCRIPT" == ' + ASYNC_SCRIPT + ' ]]; then\n'
END = '          unset K6_ASYNC_ACCOUNTS_JSON_GZ_BASE64\n'
BLOCK = START + WORKFLOW.split(START, 1)[1].split(END, 1)[0] + END
spec = importlib.util.spec_from_file_location(
    'decoder', ROOT / 'loadtest/portfolio/support/decode-accounts.py')
decoder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(decoder)


def encoded(member):
    return base64.b64encode(gzip.compress(json.dumps([{'memberId': member}]).encode())).decode()


class AsyncAccountSelectionTest(unittest.TestCase):
    def select(self, script=ASYNC_SCRIPT, dedicated=None, split=None):
        original = {
            'PATH': os.defpath, 'K6_SCRIPT': script,
            PREFIX: encoded(111), PREFIX + '_MANIFEST': 'synthetic-shared-manifest',
            DEDICATED: encoded(222) if dedicated is None else dedicated,
            'PORTFOLIO_ACCOUNTS_JSON_GZ_BASE64': 'synthetic-transaction-accounts',
        }
        original.update({PREFIX + f'_PART_{n:02}': f'synthetic-part-{n}' for n in range(2, 17)})
        original.update(split or {})
        # Captured output contains only the synthetic environment constructed above.
        capture = 'import json,os; print(json.dumps(dict(os.environ)))'
        command = 'set -Eeuo pipefail\n' + BLOCK + '\n' + shlex.quote(sys.executable) + ' -c ' + shlex.quote(capture)
        result = subprocess.run(['bash', '-c', command], env=original,
                                capture_output=True, text=True)
        return original, result

    def test_selects_dedicated_accounts_and_clears_every_shared_split_setting(self):
        self.assertIn("inputs.scenario == 'portfolio-analysis-async' && secrets." + DEDICATED, WORKFLOW)
        _, result = self.select()
        self.assertEqual(result.returncode, 0, result.stderr)
        selected = json.loads(result.stdout)
        self.assertEqual(json.loads(decoder.decode(selected)), [{'memberId': 222}])
        self.assertNotIn(DEDICATED, selected)
        self.assertNotIn(PREFIX + '_MANIFEST', selected)
        for number in range(2, 17):
            self.assertNotIn(PREFIX + f'_PART_{number:02}', selected)

    def test_missing_dedicated_secret_stops_even_when_shared_accounts_exist(self):
        _, result = self.select(dedicated='')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Set ' + DEDICATED, result.stdout)
        self.assertNotIn(encoded(111), result.stdout + result.stderr)

    def test_invalid_dedicated_secret_is_rejected_without_shared_fallback(self):
        _, result = self.select(dedicated='invalid-synthetic-data')
        self.assertEqual(result.returncode, 0, result.stderr)
        with self.assertRaises(decoder.AccountSecretError):
            decoder.decode(json.loads(result.stdout))

    def split_fixture(self):
        value = encoded(222)
        midpoint = len(value) // 2
        return value[:midpoint], {
            DEDICATED + '_PART_02': value[midpoint:],
            DEDICATED + '_MANIFEST': '2:' + hashlib.sha256(value.encode()).hexdigest(),
        }

    def test_split_dedicated_accounts_reconstruct_and_clear_dedicated_environment(self):
        first, split = self.split_fixture()
        _, result = self.select(dedicated=first, split=split)
        self.assertEqual(result.returncode, 0, result.stderr)
        selected = json.loads(result.stdout)
        self.assertEqual(json.loads(decoder.decode(selected)), [{'memberId': 222}])
        self.assertFalse(any(key.startswith(DEDICATED) for key in selected))
        for suffix in ['_MANIFEST'] + [f'_PART_{n:02}' for n in range(2, 17)]:
            self.assertIn("inputs.scenario == 'portfolio-analysis-async' && secrets." + DEDICATED + suffix, WORKFLOW)

    def test_invalid_split_accounts_do_not_use_shared_parts(self):
        first, valid = self.split_fixture()
        variants = {
            'missing part': {DEDICATED + '_MANIFEST': valid[DEDICATED + '_MANIFEST']},
            'missing manifest': {DEDICATED + '_PART_02': valid[DEDICATED + '_PART_02']},
            'mixed part': dict(valid, **{DEDICATED + '_PART_02': encoded(333)}),
            'invalid manifest': dict(valid, **{DEDICATED + '_MANIFEST': 'invalid'}),
        }
        for name, split in variants.items():
            with self.subTest(name=name):
                _, result = self.select(dedicated=first, split=split)
                self.assertEqual(result.returncode, 0, result.stderr)
                with self.assertRaises(decoder.AccountSecretError):
                    decoder.decode(json.loads(result.stdout))

    def test_other_scenario_preserves_shared_accounts_with_dedicated_parts_present(self):
        first, split = self.split_fixture()
        original, result = self.select(script='loadtest/portfolio/api/get-portfolio.js',
                                       dedicated=first, split=split)
        self.assertEqual(result.returncode, 0, result.stderr)
        selected = json.loads(result.stdout)
        for key, value in original.items():
            if not key.startswith(DEDICATED):
                self.assertEqual(selected[key], value)
        self.assertFalse(any(key.startswith(DEDICATED) for key in selected))

    def test_other_scripts_preserve_all_existing_account_values(self):
        for script in ('portfolio/analysis/portfolio-analysis-v1.js',
                       'portfolio/analysis/portfolio-analysis-v2.js',
                       'portfolio/transactions/transactions-v1.js',
                       'portfolio/api/get-portfolio.js'):
            with self.subTest(script=script):
                original, result = self.select(script='loadtest/' + script, dedicated='')
                self.assertEqual(result.returncode, 0, result.stderr)
                selected = json.loads(result.stdout)
                for key, value in original.items():
                    if not key.startswith(DEDICATED):
                        self.assertEqual(selected[key], value)
                self.assertNotIn(DEDICATED, selected)


if __name__ == '__main__':
    unittest.main()
