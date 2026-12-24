import importlib.util
import contextlib
import io
import json
import os
import subprocess
import sys
import time
import signal
import fcntl
import textwrap
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('deploy', Path(__file__).with_name('deploy_backend.py'))
deploy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(deploy)


class DeploymentTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.app = Path(self.temp.name)
        self.state = self.app / 'deployment'
        self.state.mkdir()
        (self.app / 'releases').mkdir()
        self.route = self.app / 'upstream.conf'
        self.route.write_text(deploy.route('blue'))
        (self.state / 'active-slot').write_text('blue\n')
        self.old = self.jar('old.jar')
        self.artifact = self.jar('new.jar')
        (self.state / 'blue.jar').symlink_to(self.old)
        self.calls = []
        self.pids = {'daynomy': '101', 'daynomy-green': '202'}
        for name, value in [('APP', self.app), ('STATE', self.state), ('ROUTE', self.route)]:
            p = patch.object(deploy, name, value)
            p.start(); self.addCleanup(p.stop)
        for name in ('probe', 'proxy_probe', 'score', 'candidate_override'):
            p = patch.object(deploy, name)
            p.start(); self.addCleanup(p.stop)
        for name, value in [('available', 1024**3), ('nginx_workers', {'111': '222'}), ('wait_workers', True), ('wait_tasks', True), ('identity', 'start-1')]:
            p = patch.object(deploy, name, return_value=value)
            p.start(); self.addCleanup(p.stop)
        p=patch.object(deploy,'is_active',side_effect=lambda name:name.endswith('.timer'));p.start();self.addCleanup(p.stop)
        p=patch.object(deploy,'task_status',side_effect=lambda slot:{'slot':slot,'executors':{},'scheduled':{'protocol':1,'active':0}});p.start();self.addCleanup(p.stop)
        p = patch.object(deploy.time, 'sleep'); p.start(); self.addCleanup(p.stop)
        p = patch.object(deploy, 'command', side_effect=self.command); p.start(); self.addCleanup(p.stop)

    def command(self, *args):
        self.calls.append(args)
        if args[:2] == ('systemctl','stop'):
            self.pids[args[2]] = '0'
        if args[:2] == ('systemctl','show') and args[-2:] == ('MainPID','--value'):
            return self.pids[args[2]]
        return ''

    def jar(self, name, sql='select 1'):
        path = self.app / name
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('BOOT-INF/classes/org/grit/daynomy/deployment/DeploymentSchedulingConfig.class', b'fixture')
            archive.writestr('BOOT-INF/classes/org/grit/daynomy/deployment/DeploymentTasksEndpoint.class', b'fixture')
            archive.writestr('BOOT-INF/classes/db/migration/V1__schema.sql', sql)
        return path

    def test_success_switches_both_proxies_and_scheduler_owner_then_retires_old(self):
        deploy.deploy(self.artifact, 'a' * 40)
        self.assertEqual((self.state / 'active-slot').read_text(), 'green\n')
        self.assertIn('127.0.0.1:8082', self.route.read_text())
        self.assertIn('127.0.0.1:8182', self.route.read_text())
        self.assertIn(('systemctl', 'stop', 'daynomy'), self.calls)
        self.assertTrue(json.loads((self.state / 'last-deployment.json').read_text())['active'] == 'green')

    def test_nginx_validation_failure_keeps_old_running_and_restores_route(self):
        original = self.route.read_text()
        def fail_new_configuration(*args):
            if args == ('nginx', '-t') and '127.0.0.1:8082' in self.route.read_text():
                raise RuntimeError('Injected nginx validation failure')
            return self.command(*args)
        deploy.command.side_effect = fail_new_configuration
        with self.assertRaises(RuntimeError): deploy.deploy(self.artifact, 'b' * 40)
        self.assertEqual(self.route.read_text(), original)
        self.assertEqual((self.state / 'active-slot').read_text(), 'blue\n')
        self.assertNotIn(('systemctl', 'stop', 'daynomy'), self.calls)
        self.assertIn(('systemctl', 'stop', 'daynomy-green'), self.calls)

    def test_failed_public_verification_rolls_back_before_candidate_stops(self):
        deploy.proxy_probe.side_effect = lambda slot: (_ for _ in ()).throw(RuntimeError('Injected bad proxy')) if slot == 'green' else None
        with self.assertRaises(RuntimeError): deploy.deploy(self.artifact, 'c' * 40)
        self.assertEqual((self.state / 'active-slot').read_text(), 'blue\n')
        self.assertEqual(self.route.read_text(), deploy.route('blue'))
        self.assertNotIn(('systemctl', 'stop', 'daynomy'), self.calls)

    def test_inflight_requests_keep_old_jvm_alive(self):
        deploy.wait_workers.return_value = False
        deploy.deploy(self.artifact, 'd' * 40)
        self.assertNotIn(('systemctl', 'stop', 'daynomy'), self.calls)
        self.assertTrue((self.state / 'retirement.json').exists())

    def test_rollback_also_preserves_candidate_inflight_requests(self):
        deploy.proxy_probe.side_effect = lambda slot: (_ for _ in ()).throw(RuntimeError('Injected bad proxy')) if slot == 'green' else None
        deploy.wait_workers.return_value = False
        with self.assertRaises(RuntimeError): deploy.deploy(self.artifact, 'a' * 40)
        self.assertEqual((self.state / 'active-slot').read_text(), 'blue\n')
        self.assertNotIn(('systemctl', 'stop', 'daynomy-green'), self.calls)
        self.assertEqual(json.loads((self.state/'retirement.json').read_text())['slot'], 'green')

    def test_background_analysis_keeps_old_jvm_after_http_drain(self):
        deploy.wait_tasks.return_value = False
        deploy.deploy(self.artifact, 'd' * 40)
        self.assertNotIn(('systemctl', 'stop', 'daynomy'), self.calls)
        self.assertEqual(json.loads((self.state/'retirement.json').read_text())['slot'], 'blue')

    def test_rollback_preserves_candidate_background_work(self):
        deploy.proxy_probe.side_effect = lambda slot: (_ for _ in ()).throw(RuntimeError('bad proxy')) if slot == 'green' else None
        deploy.wait_tasks.return_value = False
        with self.assertRaises(RuntimeError): deploy.deploy(self.artifact, 'd' * 40)
        self.assertNotIn(('systemctl', 'stop', 'daynomy-green'), self.calls)
        self.assertEqual(json.loads((self.state/'retirement.json').read_text())['slot'], 'green')

    def test_pending_background_work_blocks_next_deployment_before_start(self):
        (self.state/'retirement.json').write_text(json.dumps({'slot': 'green', 'workers': {}}))
        deploy.wait_tasks.return_value = False
        with self.assertRaisesRegex(RuntimeError, 'background tasks are still draining'):
            deploy.deploy(self.artifact, 'a' * 40)
        self.assertFalse(self.calls)

    def test_boot_owner_restores_route_after_interrupted_cutover(self):
        self.route.write_text(deploy.route('green'))
        deploy.prepare_slot('blue')
        self.assertEqual(self.route.read_text(),deploy.route('blue'))
        self.assertIn(('systemctl','reload','nginx'),self.calls)
        self.assertTrue(deploy.owns_slot('blue'))
        self.assertFalse(deploy.owns_slot('green'))

    def test_boot_inactive_slot_does_not_change_route(self):
        original=self.route.read_text()
        deploy.prepare_slot('green')
        self.assertEqual(self.route.read_text(),original)
        self.assertFalse(self.calls)

    def test_schema_difference_is_rejected_before_start(self):
        artifact = self.jar('changed-schema.jar', 'drop table forbidden')
        with self.assertRaisesRegex(RuntimeError, 'Schema migrations differ'):
            deploy.deploy(artifact, 'e' * 40)
        self.assertFalse(self.calls)

    def added_migration(self, name='V204__new_table.sql'):
        with zipfile.ZipFile(self.artifact, 'a') as archive:
            archive.writestr('BOOT-INF/classes/db/migration/' + name, 'create table example(id bigint);')
            archive.writestr('BOOT-INF/classes/org/grit/daynomy/deployment/DeploymentMigration.class', b'fixture')
        return self.artifact

    def test_new_sql_requires_explicit_review(self):
        with self.assertRaisesRegex(RuntimeError, 'explicitly approve'):
            deploy.deploy(self.added_migration(), 'a' * 40)
        self.assertFalse(self.calls)

    def test_review_does_not_allow_mutation_of_existing_history(self):
        for previous in ({'old.sql': 'deleted'}, {next(iter(deploy.migrations(self.old))): 'changed'}):
            with self.subTest(previous=previous), patch.object(deploy, 'migrations', side_effect=[previous, deploy.migrations(self.artifact)]):
                with self.assertRaisesRegex(RuntimeError, 'must not change or disappear'):
                    deploy.deploy(self.artifact, 'a' * 40, True)
        self.assertFalse(self.calls)

    def test_reviewed_addition_runs_before_candidate_start_without_version_allowlist(self):
        self.added_migration('V9876__future_change.sql')
        def migrate(release, old):
            self.assertTrue(release.is_file())
            self.assertEqual(old, 'blue')
            self.assertEqual(self.route.read_text(), deploy.route('blue'))
            self.assertNotIn(('systemctl', 'start', 'daynomy-green'), self.calls)
        with patch.object(deploy, 'migrate_release', side_effect=migrate) as runner:
            deploy.deploy(self.artifact, 'a' * 40, True)
            runner.assert_called_once()
        self.assertEqual((self.state / 'active-slot').read_text(), 'green\n')

    def test_migration_or_old_health_failure_does_not_start_candidate_or_change_traffic(self):
        self.added_migration()
        for reason in ('migration failed', 'old app unhealthy'):
            with self.subTest(reason=reason), patch.object(deploy, 'migrate_release', side_effect=RuntimeError(reason)):
                with self.assertRaisesRegex(RuntimeError, reason):
                    deploy.deploy(self.artifact, 'a' * 40, True)
                self.assertEqual(self.route.read_text(), deploy.route('blue'))
                self.assertEqual((self.state / 'active-slot').read_text(), 'blue\n')
                self.assertNotIn(('systemctl', 'start', 'daynomy-green'), self.calls)
                self.assertNotIn(('systemctl', 'stop', 'daynomy'), self.calls)
                self.assertFalse((self.state / 'retirement.json').exists())

    def test_post_migration_memory_recovers_before_candidate_start(self):
        self.added_migration()
        def migrate(*args):
            deploy.available.side_effect = [727 * 1024**2, 730 * 1024**2, 800 * 1024**2] + [1024**3] * 100
        with patch.object(deploy, 'migrate_release', side_effect=migrate), patch.object(deploy, 'reclaim_management_memory') as reclaim:
            deploy.deploy(self.artifact, 'a' * 40, True)
        reclaim.assert_called_once()
        self.assertEqual((self.state / 'active-slot').read_text(), 'green\n')

    def test_persistent_post_migration_shortage_preserves_old_slot(self):
        self.added_migration()
        def migrate(*args):
            deploy.available.return_value = 727 * 1024**2
        with patch.object(deploy, 'migrate_release', side_effect=migrate), patch.object(deploy, 'reclaim_management_memory') as reclaim:
            with self.assertRaisesRegex(RuntimeError, 'available=744448 KiB, required=753664 KiB'):
                deploy.deploy(self.artifact, 'a' * 40, True)
        reclaim.assert_called_once()
        self.assertEqual(deploy.time.sleep.call_count, 6)
        self.assertEqual((self.state / 'active-slot').read_text(), 'blue\n')
        self.assertNotIn(('systemctl', 'start', 'daynomy-green'), self.calls)
        self.assertNotIn(('systemctl', 'stop', 'daynomy'), self.calls)

    def test_post_migration_wait_aborts_on_old_health_failure(self):
        deploy.available.return_value = 727 * 1024**2
        deploy.probe.side_effect = [None, RuntimeError('old app unhealthy')]
        with patch.object(deploy, 'reclaim_management_memory'), self.assertRaisesRegex(RuntimeError, 'old app unhealthy'):
            deploy.wait_for_post_migration_memory('blue')
        self.assertEqual(deploy.time.sleep.call_count, 1)

    def test_unchanged_sql_does_not_run_migration_even_with_approval(self):
        with patch.object(deploy, 'migrate_release') as runner:
            deploy.deploy(self.artifact, 'a' * 40, True)
            runner.assert_not_called()

    def test_repeatable_addition_is_not_implicitly_approved(self):
        with self.assertRaisesRegex(RuntimeError, 'versioned SQL'):
            deploy.deploy(self.added_migration('R__replace_view.sql'), 'a' * 40, True)
        self.assertFalse(self.calls)

    def test_new_sql_configuration_is_allowed_only_with_its_new_script(self):
        self.added_migration()
        with zipfile.ZipFile(self.artifact, 'a') as archive:
            archive.writestr('BOOT-INF/classes/db/migration/V204__new_table.sql.conf', 'executeInTransaction=false')
        self.assertEqual(len(deploy.migration_additions(self.old, self.artifact, True)), 2)
        with zipfile.ZipFile(self.artifact, 'a') as archive:
            archive.writestr('BOOT-INF/classes/db/migration/V1__schema.sql.conf', 'executeInTransaction=false')
        with self.assertRaisesRegex(RuntimeError, 'versioned SQL'):
            deploy.migration_additions(self.old, self.artifact, True)

    def test_existing_sql_configuration_cannot_disappear(self):
        with zipfile.ZipFile(self.old, 'a') as archive:
            archive.writestr('BOOT-INF/classes/db/migration/V1__schema.sql.conf', 'executeInTransaction=false')
        with self.assertRaisesRegex(RuntimeError, 'must not change or disappear'):
            deploy.migration_additions(self.old, self.artifact, True)

    def test_missing_standalone_entry_point_blocks_migration_before_start(self):
        with zipfile.ZipFile(self.artifact, 'a') as archive:
            archive.writestr('BOOT-INF/classes/db/migration/V204__new_table.sql', 'select 1;')
        with self.assertRaisesRegex(RuntimeError, 'entry point'):
            deploy.deploy(self.artifact, 'a' * 40, True)
        self.assertFalse(self.calls)

    def test_dev_workflow_automatically_applies_migrations_and_propagates_failure(self):
        workflow = (Path(__file__).resolve().parents[2] / '.github/workflows/backend-dev-cd.yml').read_text()
        self.assertNotIn('approve_compatible_migrations:', workflow)
        step = workflow.split('      - name: Deploy and verify\n', 1)[1]
        script = textwrap.dedent(step.split('        run: |\n', 1)[1].split('          rollback() {', 1)[0])
        script = script.replace('APP_DIR="/home/ec2-user/backend"', 'APP_DIR="$TEST_APP_DIR"')
        (self.app / 'deployment-dev').mkdir()
        env = dict(os.environ, TEST_APP_DIR=str(self.app), RUNNER_TEMP=str(self.app),
                   APP_VERSION='a' * 40, BOOTSTRAP_BLUEGREEN='false')
        # Run the actual workflow shell, replacing only privileged execution.
        # A failed controller must stop this step before its successful exit.
        for event in ('push', 'workflow_dispatch'):
            for code in (0, 42):
                with self.subTest(event=event, code=code):
                    env['GITHUB_EVENT_NAME'] = event
                    stub = 'sudo() { printf "%s\\n" "$@"; return ' + str(code) + '; }\n'
                    result = subprocess.run(['bash', '-c', stub + script], env=env,
                                            capture_output=True, text=True)
                    self.assertEqual(result.returncode, code, result.stderr)
                    self.assertIn('--approve-compatible-migrations', result.stdout)
                    self.assertIn('--environment\ndevelopment', result.stdout)
                    self.assertIn('daynomy-' + 'a' * 40 + '.jar', result.stdout)

    def test_migration_runner_uses_active_environment_and_isolates_process(self):
        process_dir = self.app / 'proc' / '101'
        process_dir.mkdir(parents=True)
        (process_dir / 'environ').write_bytes(b'DB_PASSWORD=secret\0SPRING_PROFILES_ACTIVE=dev\0JAVA_TOOL_OPTIONS=-Xmx8g\0')
        (process_dir / 'exe').symlink_to('/bin/sh')
        def command(*args):
            return 'ec2-user' if 'User' in args else '101'
        previous_handler = signal.getsignal(signal.SIGTERM)
        with patch.object(deploy, 'PROC_ROOT', self.app / 'proc'), patch.object(deploy, 'command', side_effect=command), patch.object(deploy.subprocess, 'Popen') as launch:
            launch.return_value.wait.return_value = 0
            deploy.migrate_release(self.artifact, 'blue')
            args, kwargs = launch.call_args
            self.assertNotIn('secret', str(args))
            self.assertEqual(kwargs['env']['DB_PASSWORD'], 'secret')
            self.assertNotIn('JAVA_TOOL_OPTIONS', kwargs['env'])
            self.assertEqual(kwargs['user'], 'ec2-user')
            self.assertTrue(kwargs['start_new_session'])
            deploy.probe.assert_called_with('blue')
            self.assertEqual(signal.getsignal(signal.SIGTERM), previous_handler)
            launch.return_value.wait.return_value = 1
            deploy.probe.reset_mock()
            with self.assertRaisesRegex(RuntimeError, 'Database migration failed'):
                deploy.migrate_release(self.artifact, 'blue')
            deploy.probe.assert_not_called()
            self.assertEqual(signal.getsignal(signal.SIGTERM), previous_handler)
            launch.return_value.wait.side_effect = [deploy.subprocess.TimeoutExpired('java', 300), 0]
            launch.return_value.pid = 999
            with patch.object(deploy.os, 'killpg') as kill:
                with self.assertRaises(deploy.subprocess.TimeoutExpired):
                    deploy.migrate_release(self.artifact, 'blue')
                kill.assert_called_once_with(999, deploy.signal.SIGTERM)
            self.assertEqual(signal.getsignal(signal.SIGTERM), previous_handler)
            launch.return_value.wait.side_effect = [
                deploy.subprocess.TimeoutExpired('java', 300),
                deploy.subprocess.TimeoutExpired('java', 10), 0]
            with patch.object(deploy.os, 'killpg') as kill:
                with self.assertRaises(deploy.subprocess.TimeoutExpired):
                    deploy.migrate_release(self.artifact, 'blue')
                self.assertEqual([args.args[1] for args in kill.call_args_list],
                                 [signal.SIGTERM, signal.SIGKILL])
            self.assertEqual(signal.getsignal(signal.SIGTERM), previous_handler)
            launch.return_value.wait.side_effect = [deploy.subprocess.TimeoutExpired('java', 300), 0]
            with patch.object(deploy.os, 'killpg', side_effect=ProcessLookupError):
                with self.assertRaises(deploy.subprocess.TimeoutExpired):
                    deploy.migrate_release(self.artifact, 'blue')
            self.assertEqual(signal.getsignal(signal.SIGTERM), previous_handler)
            launch.side_effect = OSError('Cannot launch migration')
            with patch.object(deploy.os, 'killpg') as kill:
                with self.assertRaisesRegex(OSError, 'Cannot launch'):
                    deploy.migrate_release(self.artifact, 'blue')
                kill.assert_not_called()
            self.assertEqual(signal.getsignal(signal.SIGTERM), previous_handler)

    def test_sigterm_reaps_migration_group_before_unlock_even_during_spawn(self):
        child_code = r"""
import os, signal, subprocess, sys, time
from pathlib import Path
root = Path(sys.argv[1])
grandchild_code = "import signal,time,sys; from pathlib import Path; signal.signal(signal.SIGTERM, lambda *a: sys.exit(0)); Path(sys.argv[1]).touch(); time.sleep(60)"
grandchild = subprocess.Popen([sys.executable, '-c', grandchild_code, str(root / 'grandchild-ready')])
(root / 'grandchild-pid').write_text(str(grandchild.pid))
def stop(*args):
    (root / 'terminating').touch()
    while not (root / 'allow-exit').exists():
        time.sleep(0.01)
    grandchild.wait(timeout=3)
    sys.exit(0)
signal.signal(signal.SIGTERM, stop)
while not (root / 'grandchild-ready').exists():
    time.sleep(0.01)
(root / 'ready').touch()
time.sleep(60)
"""
        controller_code = r"""
import importlib.util, fcntl, os, signal, subprocess, sys, time
from pathlib import Path
from unittest.mock import patch
root, source, race = Path(sys.argv[1]), sys.argv[2], sys.argv[3] == 'True'
spec = importlib.util.spec_from_file_location('controller', source)
deploy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(deploy)
proc = root / 'proc' / '101'
proc.mkdir(parents=True)
(proc / 'environ').write_bytes(b'')
(proc / 'exe').symlink_to(sys.executable)
deploy.APP, deploy.PROC_ROOT = root, root / 'proc'
deploy.command = lambda *args: 'ec2-user' if 'User' in args else '101'
deploy.probe = lambda old: (root / 'probed').touch()
real_popen = subprocess.Popen
previous = signal.getsignal(signal.SIGTERM)
def launch(*args, **kwargs):
    child = real_popen([sys.executable, str(root / 'child.py'), str(root)], start_new_session=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    (root / 'child-pid').write_text(str(child.pid))
    if race:
        deadline = time.monotonic() + 10
        while not (root / 'ready').exists():
            if time.monotonic() > deadline: raise RuntimeError('Child readiness timed out')
            time.sleep(0.01)
        os.kill(os.getpid(), signal.SIGTERM)
    return child
with (root / 'deploy.lock').open('w') as lock:
    fcntl.flock(lock, fcntl.LOCK_EX)
    try:
        with patch.object(deploy.subprocess, 'Popen', side_effect=launch):
            deploy.migrate_release(root / 'fixture.jar', 'blue')
    finally:
        (root / 'restored').write_text(str(signal.getsignal(signal.SIGTERM) == previous))
"""
        def wait_for(path):
            deadline = time.monotonic() + 10
            while not path.exists() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(path.exists(), str(path))

        for race in (False, True):
            with self.subTest(signal_during_spawn=race), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                (root / 'child.py').write_text(child_code)
                controller = subprocess.Popen([sys.executable, '-c', controller_code, str(root),
                                               str(Path(deploy.__file__).resolve()), str(race)],
                                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                try:
                    wait_for(root / 'ready')
                    if not race:
                        controller.send_signal(signal.SIGTERM)
                    wait_for(root / 'terminating')
                    with (root / 'deploy.lock').open('r') as lock:
                        with self.assertRaises(BlockingIOError):
                            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        controller.send_signal(signal.SIGTERM)
                        time.sleep(0.05)
                        self.assertIsNone(controller.poll())
                        (root / 'allow-exit').touch()
                        stdout, stderr = controller.communicate(timeout=10)
                        self.assertEqual(controller.returncode, 128 + signal.SIGTERM, stdout + stderr)
                        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    self.assertEqual((root / 'restored').read_text(), 'True')
                    self.assertFalse((root / 'probed').exists())
                    for name in ('child-pid', 'grandchild-pid'):
                        with self.assertRaises(ProcessLookupError):
                            os.kill(int((root / name).read_text()), 0)
                finally:
                    (root / 'allow-exit').touch()
                    if controller.poll() is None:
                        controller.kill()
                    if (root / 'child-pid').exists():
                        with contextlib.suppress(ProcessLookupError):
                            os.killpg(int((root / 'child-pid').read_text()), signal.SIGKILL)
                    controller.communicate(timeout=10)

    def test_running_batch_does_not_block_http_and_is_retired_only_after_completion(self):
        active={'blue':1,'green':0}
        deploy.task_status.side_effect=lambda slot:{'slot':slot,'executors':{},'scheduled':{'protocol':1,'active':active[slot]}}
        deploy.wait_tasks.side_effect=lambda slot,**kwargs:active[slot]==0
        with patch.object(deploy,'jobs_lock',side_effect=AssertionError('HTTP must not acquire batch lock')):
            deploy.deploy(self.artifact,'1'*40)
            self.assertEqual((self.state/'active-slot').read_text(),'green\n')
            self.assertNotIn(('systemctl','stop','daynomy'),self.calls)
            self.assertTrue((self.state/'retirement.json').exists())
            deploy.candidate_override.assert_called_with('green',False,retain_priority=True)
            active['blue']=0
            self.assertTrue(deploy.retire_pending())
        self.assertIn(('systemctl','stop','daynomy'),self.calls)
        self.assertFalse((self.state/'retirement.json').exists())


    def pending_old(self):
        deploy.wait_tasks.return_value=False
        deploy.deploy(self.artifact,'2'*40)
        return json.loads((self.state/'retirement.json').read_text())

    def test_failed_new_app_rolls_back_without_waiting_for_old_batch(self):
        self.pending_old()
        deploy.probe.side_effect=lambda slot: (_ for _ in ()).throw(RuntimeError('new app unhealthy')) if slot=='green' else None
        with patch.object(deploy,'jobs_lock',side_effect=AssertionError('rollback must not acquire batch lock')):
            self.assertFalse(deploy.retire_pending())
        self.assertEqual((self.state/'active-slot').read_text(),'blue\n')
        self.assertEqual(self.route.read_text(),deploy.route('blue'))
        self.assertNotIn(('systemctl','stop','daynomy'),self.calls)
        self.assertEqual(json.loads((self.state/'retirement.json').read_text())['slot'],'green')

    def test_pid_reuse_and_changed_release_never_stop_a_jvm(self):
        self.pending_old()
        self.pids['daynomy']='999'
        with self.assertRaisesRegex(RuntimeError,'identity changed'):deploy.retire_pending()
        self.assertNotIn(('systemctl','stop','daynomy'),self.calls)
        self.pids['daynomy']='101'
        self.old.write_bytes(b'changed outside controller')
        with self.assertRaisesRegex(RuntimeError,'bytes changed'):deploy.retire_pending()
        self.assertNotIn(('systemctl','stop','daynomy'),self.calls)

    def test_dead_active_candidate_rolls_back_and_is_not_reported_as_drained(self):
        self.pending_old()
        self.pids['daynomy-green']='0'
        deploy.probe.side_effect=lambda slot: (_ for _ in ()).throw(RuntimeError('candidate exited')) if slot=='green' else None
        self.assertFalse(deploy.retire_pending())
        self.assertEqual((self.state/'active-slot').read_text(),'blue\n')
        self.assertTrue(json.loads((self.state/'retirement.json').read_text())['failed_active_exit'])
        self.assertTrue(deploy.retire_pending())
        self.assertEqual(json.loads((self.state/'last-retirement.json').read_text())['outcome'],'failed_active_exited')
        self.assertNotIn(('systemctl','stop','daynomy'),self.calls)

    def test_failed_candidate_pid_change_is_still_refused(self):
        self.pending_old()
        self.pids['daynomy-green']='0'
        deploy.probe.side_effect=lambda slot: (_ for _ in ()).throw(RuntimeError('candidate exited')) if slot=='green' else None
        self.assertFalse(deploy.retire_pending())
        self.pids['daynomy-green']='999'
        with self.assertRaisesRegex(RuntimeError,'identity changed'):deploy.retire_pending()
        self.assertNotIn(('systemctl','stop','daynomy-green'),self.calls)

    def test_dead_candidate_cleanup_waits_for_public_worker_drain(self):
        self.pending_old()
        self.pids['daynomy-green']='0'
        deploy.probe.side_effect=lambda slot: (_ for _ in ()).throw(RuntimeError('candidate exited')) if slot=='green' else None
        self.assertFalse(deploy.retire_pending())
        deploy.wait_workers.return_value=False
        self.assertFalse(deploy.retire_pending())
        self.assertTrue((self.state/'retirement.json').exists())

    def test_dead_busy_process_is_not_silently_marked_drained(self):
        self.pending_old()
        self.pids['daynomy']='0'
        with self.assertRaisesRegex(RuntimeError,'before work completion'):deploy.retire_pending()
        self.assertEqual(json.loads((self.state/'retirement.json').read_text())['phase'],'unexpected_exit')

    def test_controller_recovers_after_confirmed_stop_without_querying_dead_endpoint(self):
        record=self.pending_old();record['drain_confirmed']=True
        deploy.save_retirement(record)
        self.pids['daynomy']='0'
        deploy.task_status.side_effect=AssertionError('dead endpoint must not be queried')
        self.assertTrue(deploy.retire_pending())
        self.assertFalse((self.state/'retirement.json').exists())

    def test_unavailable_tracking_keeps_old_jvm_running(self):
        self.pending_old()
        deploy.task_status.side_effect=OSError('unknown')
        self.assertFalse(deploy.retire_pending())
        self.assertNotIn(('systemctl','stop','daynomy'),self.calls)

    def test_timer_is_required_before_starting_candidate(self):
        deploy.is_active.side_effect=None;deploy.is_active.return_value=False
        with self.assertRaisesRegex(RuntimeError,'retirement timer'):deploy.deploy(self.artifact,'3'*40)
        self.assertFalse(self.calls)

    def test_legacy_old_jar_requires_actual_lock_release_before_retirement(self):
        deploy.task_status.side_effect=lambda slot:{'slot':slot,'executors':{}}
        with patch.object(deploy,'jobs_lock',side_effect=RuntimeError('busy batch')):
            deploy.deploy(self.artifact,'4'*40)
        self.assertEqual((self.state/'active-slot').read_text(),'green\n')
        self.assertNotIn(('systemctl','stop','daynomy'),self.calls)
        with patch.object(deploy,'jobs_lock',return_value=contextlib.nullcontext()):
            self.assertTrue(deploy.retire_pending())

    def test_low_memory_is_rejected_before_start(self):
        deploy.available.return_value = deploy.RESERVE
        with patch.object(deploy, 'reclaim_management_memory', return_value=[]), self.assertRaisesRegex(RuntimeError, 'Insufficient available memory'):
            deploy.deploy(self.artifact, 'f' * 40)
        self.assertFalse(self.calls)


class CandidatePriorityTest(unittest.TestCase):
    def test_uncommitted_candidate_is_fenced_but_verified_owner_recovers_during_drain(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            with patch.object(deploy,'Path',side_effect=lambda value:root if value=='/etc/systemd/system' else Path(value)),patch.object(deploy,'command'),patch.object(deploy,'owns_slot',return_value=True):
                deploy.candidate_override('green',True)
                file=root/(deploy.SLOTS['green'][0]+'.service.d')/'candidate.conf'
                self.assertIn('ExecCondition=',file.read_text())
                self.assertIn('Restart=no',file.read_text())
                deploy.candidate_override('green',False,retain_priority=True)
                self.assertIn('OOMScoreAdjust=500',file.read_text())
                self.assertNotIn('ExecCondition=',file.read_text())
                self.assertIn('Restart=on-failure',file.read_text())
                deploy.candidate_override('green',False)
                self.assertFalse(file.exists())

    def test_rollback_or_inactive_slot_cannot_enable_restart_during_drain(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder)
            with patch.object(deploy,'Path',side_effect=lambda value:root if value=='/etc/systemd/system' else Path(value)),patch.object(deploy,'command'),patch.object(deploy,'owns_slot',return_value=False):
                deploy.candidate_override('green',True)
                file=root/(deploy.SLOTS['green'][0]+'.service.d')/'candidate.conf'
                before=file.read_bytes()
                with self.assertRaisesRegex(RuntimeError,'committed active slot'):
                    deploy.candidate_override('green',False,retain_priority=True)
                self.assertEqual(file.read_bytes(),before)


class TaskStatusTest(unittest.TestCase):
    def test_live_but_not_ready_candidate_is_rejected_before_public_traffic(self):
        responses = [io.StringIO(json.dumps({'status': 'UP'})),
                     io.StringIO(json.dumps({'status': 'OUT_OF_SERVICE'}))]
        with patch.object(deploy.urllib.request, 'urlopen', side_effect=responses) as request:
            with self.assertRaisesRegex(RuntimeError, 'health/readiness'):
                deploy.probe('green')
        self.assertIn('/actuator/health/readiness', request.call_args_list[-1].args[0])

    def status(self, active=0, queued=0):
        return {'slot': 'blue', 'scheduled': {'protocol':1,'active':0}, 'executors': {
            'portfolioAnalysisTaskExecutor': {'active': active, 'queued': queued, 'pending': active + queued if type(active) is int and type(queued) is int else None},
            'portfolioPriceHistoryTaskExecutor': {'active': 0, 'queued': 0, 'pending': 0}}}

    def read(self, status):
        with patch.object(deploy.urllib.request, 'urlopen', return_value=io.StringIO(json.dumps(status))):
            return deploy.tasks_idle('blue')

    def test_running_and_queued_background_work_prevent_retirement(self):
        self.assertTrue(self.read(self.status()))
        self.assertFalse(self.read(self.status(active=1)))
        self.assertFalse(self.read(self.status(queued=1)))

    def test_missing_executors_or_wrong_slot_are_not_treated_as_idle(self):
        for status in [{'slot': 'blue', 'executors': {}},
                       {**self.status(), 'slot': 'green'}]:
            with self.assertRaises(RuntimeError): self.read(status)

    def test_invalid_counters_are_not_treated_as_idle(self):
        for value in [-1, None, False, '0']:
            with self.assertRaises(RuntimeError): self.read(self.status(active=value))

    def test_scheduled_work_and_unknown_protocol_cannot_be_retired(self):
        busy={**self.status(),'scheduled':{'protocol':1,'active':1}}
        self.assertFalse(self.read(busy))
        for scheduled in ({'protocol':2,'active':0},{'protocol':1,'active':False},
                          {'protocol':1,'active':-1}):
            with self.assertRaises(RuntimeError):self.read({**self.status(),'scheduled':scheduled})
        legacy=self.status();legacy.pop('scheduled')
        with self.assertRaisesRegex(RuntimeError,'tracking'):self.read(legacy)

    def test_unavailable_management_endpoint_keeps_the_jvm_running(self):
        with patch.object(deploy, 'tasks_idle', side_effect=OSError('unreachable')):
            self.assertFalse(deploy.wait_tasks('blue', timeout=0))



class ProductionMemoryAllowlistTest(unittest.TestCase):
    def test_reclaim_excludes_app_frontend_containers_and_security_services(self):
        with patch.object(deploy, 'ENVIRONMENT', 'production'):
            self.assertEqual(deploy.memory_reclaim_units(), (
                'actions.runner.woowacourse-teams-2026-DAYNOMY.frontend-prod-arm64-server.service',
                'actions.runner.woowacourse-teams-2026-DAYNOMY.backend-prod-al2023.service',
                'codedeploy-agent.service',
                'actions.runner.woowacourse-teams-2026-DAYNOMY.daynomy-prod.service',
            ))

    def test_active_ci_worker_is_never_paged_out(self):
        for runner_name in ('backend-prod-al2023', 'daynomy-prod'):
            with self.subTest(runner_name=runner_name), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                proc = root / 'proc'
                proc.mkdir()
                (proc / 'meminfo').write_text('SwapTotal: 2097148 kB\nSwapFree: 2097148 kB\n')
                worker = proc / '1'
                worker.mkdir()
                (worker / 'comm').write_text('Runner.Worker')
                unit = f'actions.runner.woowacourse-teams-2026-DAYNOMY.{runner_name}.service'
                cg = '/system.slice/' + unit
                group = root / cg.lstrip('/')
                group.mkdir(parents=True)
                (group / 'memory.swap.max').write_text('max')
                (group / 'memory.current').write_text(str(200 * 1024**2))
                (group / 'memory.swap.current').write_text('0')
                (group / 'memory.reclaim').touch()
                (group / 'cgroup.procs').write_text('1')
                with (
                    patch.object(deploy, 'ENVIRONMENT', 'production'),
                    patch.object(deploy, 'PROC_ROOT', proc),
                    patch.object(deploy, 'CGROUP_ROOT', root),
                    patch.object(deploy, 'available', return_value=0),
                    patch.object(deploy.os, 'geteuid', return_value=0),
                    patch.object(deploy, 'require_target_instance'),
                    patch.object(deploy, 'command', return_value=cg),
                    patch.object(deploy.subprocess, 'run') as reclaim,
                ):
                    self.assertEqual(deploy.reclaim_management_memory(lambda: None), [])
                    reclaim.assert_not_called()

    def test_wrong_instance_never_receives_reclaim_request(self):
        with patch.object(deploy,'available',return_value=0), patch.object(deploy.os,'geteuid',return_value=0), patch.object(deploy,'require_target_instance',side_effect=RuntimeError('wrong instance')), patch.object(deploy.subprocess,'run') as reclaim:
            with self.assertRaisesRegex(RuntimeError,'wrong instance'):
                deploy.reclaim_management_memory(lambda:None)
            reclaim.assert_not_called()


class DeploymentTargetTest(unittest.TestCase):
    def tearDown(self):
        deploy.configure_environment('production')

    def test_only_the_new_instance_for_the_selected_environment_is_accepted(self):
        targets = {'development': 'i-0f8e0c209271b0279',
                   'production': 'i-0618515972c20bf37'}
        old_instances = ('i-0f2e92d9c7bd8fe06', 'i-0c863ab4dc205e273')
        for environment, expected in targets.items():
            deploy.configure_environment(environment)
            with self.subTest(environment=environment), patch.object(
                    Path, 'read_text', return_value=expected + '\n'):
                deploy.require_target_instance()
            rejected = (*old_instances, *[target for target in targets.values() if target != expected],
                        'i-unknown', '')
            for actual in rejected:
                with self.subTest(environment=environment, actual=actual), patch.object(
                        Path, 'read_text', return_value=actual):
                    with self.assertRaisesRegex(RuntimeError, 'target instance'):
                        deploy.require_target_instance()

    def test_unreadable_instance_identity_does_not_allow_deployment(self):
        with patch.object(Path, 'read_text', side_effect=OSError('unavailable')):
            with self.assertRaises(OSError):
                deploy.require_target_instance()


if __name__ == '__main__': unittest.main()
