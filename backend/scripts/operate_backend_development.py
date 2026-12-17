#!/usr/bin/env python3
"""Explicit development-only bootstrap/switch of the already verified running JAR."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
import re
import subprocess
import threading
import time
import urllib.request
from pathlib import Path

import bootstrap_backend
import deploy_backend
import prepare_backend_development_memory


def transition_sample():
    row={'at_ms':int(time.time()*1000),'jvms':{}}
    row['available_kib']=int(re.search(r'^MemAvailable:\s+(\d+)',Path('/proc/meminfo').read_text(),re.M)[1])
    for slot,(unit,_,_) in deploy_backend.SLOTS.items():
        pid=subprocess.check_output(['systemctl','show',unit,'-p','MainPID','--value'],text=True,timeout=3).strip()
        if not pid.isdigit():raise RuntimeError('Unexpected JVM PID')
        if pid=='0':continue
        try:status=Path('/proc/'+pid+'/status').read_text()
        except FileNotFoundError:continue  # A retiring JVM may exit between reads.
        row['jvms'][slot]={key:int(match[1]) for key in ('VmRSS','VmSwap')
                           if (match:=re.search(r'^'+key+r':\s+(\d+)',status,re.M))}
    cg=subprocess.check_output(['systemctl','show',deploy_backend.SLICE,'-p','ControlGroup','--value'],text=True,timeout=3).strip()
    if cg.startswith('/') and '..' not in Path(cg).parts:
        root=Path('/sys/fs/cgroup')/cg.lstrip('/')
        for name in ('memory.current','memory.peak','memory.max','memory.swap.current','memory.swap.max'):
            try:row[name]=int((root/name).read_text().strip())
            except (FileNotFoundError,ValueError):pass
        try:row['memory.events']={key:int(value) for key,value in (line.split() for line in (root/'memory.events').read_text().splitlines())}
        except FileNotFoundError:pass
    return row


@contextlib.contextmanager
def observe_transition():
    stopped=threading.Event()
    def sample():
        try:print(json.dumps({'development_transition_sample':transition_sample()}),flush=True)
        except Exception as error:print(json.dumps({'development_transition_observation_error':type(error).__name__}),flush=True)
    def observe():
        while not stopped.wait(2):sample()
    sample()
    observer=threading.Thread(target=observe,daemon=True)
    observer.start()
    try:yield
    finally:
        stopped.set()
        observer.join(timeout=12)
        sample()


def current_artifact(app):
    state = app / 'deployment-dev'
    if state.exists():
        slot = (state / 'active-slot').read_text().strip()
        if slot not in ('blue', 'green'):
            raise RuntimeError('Unknown active development slot')
        return (state / (slot + '.jar')).resolve(strict=True)
    return (app / 'current.jar').resolve(strict=True)


def repair_proxy():
    slot=(deploy_backend.STATE/'active-slot').read_text().strip()
    if slot not in deploy_backend.SLOTS:
        raise RuntimeError('Unknown active development slot')
    deploy_backend.probe(slot)
    previous=deploy_backend.ROUTE.read_text()
    try:
        deploy_backend.prepare_slot(slot)
        # Reload signals Nginx asynchronously; the previous worker can answer briefly.
        for attempt in range(10):
            try:
                with urllib.request.urlopen('http://127.0.0.1:8081/actuator/health',timeout=5) as response:
                    if json.load(response).get('status')!='UP':
                        raise RuntimeError('Stable management proxy is not UP')
                deploy_backend.proxy_probe(slot)
                break
            except Exception:
                if attempt==9:raise
                time.sleep(.5)
        # Keep boot recovery from reinstalling the obsolete proxy configuration.
        deploy_backend.atomic(bootstrap_backend.BOOT_HELPER,Path(deploy_backend.__file__).read_text(),mode=0o755)
    except Exception:
        deploy_backend.atomic(deploy_backend.ROUTE,previous)
        deploy_backend.command('nginx','-t')
        deploy_backend.command('systemctl','reload','nginx')
        raise
    print(json.dumps({'development_proxy_repaired':True,'active':slot,'probe_attempts':attempt+1}),flush=True)


def restore_host_swap(artifact):
    slot = (deploy_backend.STATE / 'active-slot').read_text().strip()
    if slot not in deploy_backend.SLOTS or current_artifact(deploy_backend.APP) != artifact:
        raise RuntimeError('Active development release changed before swap restoration')
    unit = deploy_backend.SLOTS[slot][0]
    pid = deploy_backend.command('systemctl', 'show', unit, '-p', 'MainPID', '--value')
    start = deploy_backend.identity(pid)
    if not pid.isdigit() or pid == '0' or start is None:
        raise RuntimeError('Active development JVM is stopped')

    def verify_active():
        if ((deploy_backend.STATE / 'active-slot').read_text().strip() != slot
                or deploy_backend.command('systemctl', 'show', unit, '-p', 'MainPID', '--value') != pid
                or deploy_backend.identity(pid) != start):
            raise RuntimeError('Active development JVM changed during swap restoration')
        deploy_backend.probe(slot)
        deploy_backend.proxy_probe(slot)

    before = transition_sample()
    if before.get('memory.swap.max') != 0 or before.get('memory.swap.current') != 0:
        raise RuntimeError('Development application slice must have swap disabled')
    verify_active()
    print(json.dumps({'swap_restore_before': before, 'active_slot': slot,
                      'pid': pid, 'tasks': deploy_backend.task_status(slot)}), flush=True)
    prepare_backend_development_memory.ensure_swap()
    swaps = Path('/proc/swaps').read_text().splitlines()[1:]
    if sum(int(entry.split()[2]) for entry in swaps) < 1024**2 - 4:
        raise RuntimeError('Host swap capacity must be at least 1 GiB')
    deploy_backend.reclaim_development_memory(verify_active)
    verify_active()
    after = transition_sample()
    print(json.dumps({'swap_restore_after': after, 'active_slot': slot,
                      'pid': pid, 'tasks': deploy_backend.task_status(slot),
                      'swaps': swaps}), flush=True)
    if after.get('memory.swap.max') != 0 or after.get('memory.swap.current') != 0:
        raise RuntimeError('Development application slice swap protection changed')
    if after['available_kib'] * 1024 <= deploy_backend.candidate_available_required():
        raise RuntimeError('Available memory must exceed 736 MiB before deployment')


def audit_batch_events(events, old_slot, switched_ms, retired_ms):
    running = {}
    intervals = []
    for at_ms, slot, kind in sorted(events, key=lambda event: event[0]):
        if kind == 'started':
            if slot in running:
                raise RuntimeError('Scheduled batch logs contain an unmatched start')
            running[slot] = at_ms
        elif slot in running:
            intervals.append((running.pop(slot), at_ms, slot))
    crossed = [(start, end) for start, end, slot in intervals
               if slot == old_slot and start <= switched_ms < end <= retired_ms]
    if len(crossed) != 1:
        raise RuntimeError('No unique old-slot scheduled start and finish spanning the switch')
    start, end = crossed[0]
    open_intervals = [(began, retired_ms + 1, slot) for slot, began in running.items()]
    duplicate_starts = sum(slot != old_slot and began < end and finished > start
                           for began, finished, slot in intervals + open_intervals)
    old_starts_after_switch = sum(kind == 'started' and switched_ms < at_ms <= retired_ms
                                  and slot == old_slot for at_ms, slot, kind in events)
    new_starts_through_retirement = sum(kind == 'started' and start <= at_ms <= retired_ms
                                        and slot != old_slot for at_ms, slot, kind in events)
    return {'old_job_started_ms': start, 'old_job_finished_ms': end,
            'switched_ms': switched_ms, 'retired_ms': retired_ms,
            'overlapping_new_slot_starts': duplicate_starts,
            'old_slot_starts_after_switch': old_starts_after_switch,
            'new_slot_starts_through_retirement': new_starts_through_retirement}


def audit_batch_handoff():
    state = deploy_backend.STATE
    pending = state / 'retirement.json'
    try:
        record = json.loads(pending.read_text())
        print(json.dumps({'batch_handoff_pending': {key: record[key] for key in
                          ('slot', 'active', 'pid', 'phase', 'live_batch_switched_ms') if key in record}}),
              flush=True)
        return False
    except FileNotFoundError:
        record = json.loads((state / 'last-retirement.json').read_text())
    switched_ms = record.get('live_batch_switched_ms')
    if (not isinstance(switched_ms, int) or record.get('outcome') != 'drained'
            or record.get('drain_confirmed') is not True
            or (state / 'active-slot').read_text().strip() != record.get('active')):
        raise RuntimeError('Guarded live batch handoff did not complete a verified drain')
    old, new = record['slot'], record['active']
    pids = {record['pid']: old, record['live_batch_new_pid']: new}
    retired_ms = record['timestamp_ms']
    journal = subprocess.check_output(['journalctl', '--no-pager', '-o', 'json',
        '--since', f'@{switched_ms // 1000 - 21600}', '--until', f'@{retired_ms // 1000 + 2}',
        '--grep', r'deployment\.scheduled\.(started|finished)|Unexpected error occurred in scheduled task',
        '_PID=' + record['pid'], '+', '_PID=' + record['live_batch_new_pid']], text=True, timeout=30)
    events = []
    starts = []
    errors = []
    for line in journal.splitlines():
        row = json.loads(line)
        slot = pids.get(row.get('_PID'))
        if slot is None:
            continue
        at_ms = int(row['__REALTIME_TIMESTAMP']) // 1000
        try:
            fields = json.loads(row['MESSAGE'])
            message = fields.get('message', '')
        except (ValueError, AttributeError):
            fields = {}
            message = row['MESSAGE']
        if message in ('deployment.scheduled.started', 'deployment.scheduled.finished'):
            kind = message.rsplit('.', 1)[1]
            events.append((at_ms, slot, kind))
            if kind == 'started':
                thread = fields.get('thread_name')
                starts.append({'at_ms': at_ms, 'slot': slot,
                               'thread': thread if isinstance(thread, str)
                               and re.fullmatch(r'[a-zA-Z0-9_.-]{1,64}', thread) else None})
        elif 'Unexpected error occurred in scheduled task' in message:
            errors.append((at_ms, slot))
    audit = audit_batch_events(events, old, switched_ms, retired_ms)
    audit['scheduled_starts'] = [
        start for start in starts if audit['old_job_started_ms'] <= start['at_ms'] <= retired_ms
    ]
    audit['old_slot_task_errors'] = sum(slot == old and audit['old_job_started_ms'] <= at <= retired_ms
                                        for at, slot in errors)
    print(json.dumps({'batch_handoff_audit': audit, 'old_pid': record['pid'],
                      'new_pid': record['live_batch_new_pid'], 'outcome': 'drained'}), flush=True)
    if (audit['overlapping_new_slot_starts'] or audit['old_slot_starts_after_switch']
            or audit['old_slot_task_errors']):
        raise RuntimeError('Scheduled handoff audit detected overlap or a task failure')
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--operation', choices=('bootstrap', 'switch', 'repair-proxy', 'install-retirement',
                        'restore-host-swap', 'switch-during-batch', 'audit-batch-handoff'), required=True)
    parser.add_argument('--expected-current-sha256', required=True)
    parser.add_argument('--version')
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    if os.geteuid() != 0:
        raise RuntimeError('Run as root')
    bootstrap_backend.configure_environment('development')
    deploy_backend.require_target_instance()
    if not re.fullmatch(r'[a-f0-9]{64}', args.expected_current_sha256):
        raise RuntimeError('An inspected current JAR SHA256 is required')
    artifact = current_artifact(deploy_backend.APP)
    checksum = hashlib.sha256(artifact.read_bytes()).hexdigest()
    if checksum != args.expected_current_sha256:
        raise RuntimeError('Active JAR changed; inspect latest development state')
    print(json.dumps({'operation': args.operation, 'artifact': artifact.name, 'sha256': checksum}), flush=True)
    if not args.apply:
        if args.operation == 'bootstrap':
            bootstrap_backend.preflight(artifact)
        return
    memory_state = Path('/var/lib/daynomy-dev-memory-943')
    memory_state.mkdir(mode=0o700, exist_ok=True)
    with (memory_state / 'operations.lock').open('a+') as operations:
        fcntl.flock(operations, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with observe_transition():
            if args.operation == 'bootstrap':
                bootstrap_backend.apply(artifact, checksum, reuse_initialized_development_release=True)
            else:
                with (deploy_backend.STATE / 'deploy.lock').open('a+') as deployment:
                    fcntl.flock(deployment, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    if args.operation=='repair-proxy':
                        repair_proxy()
                    elif args.operation=='install-retirement':
                        bootstrap_backend.install_retirement_timer()
                        print(json.dumps({'retirement_timer_installed':True}),flush=True)
                    elif args.operation=='restore-host-swap':
                        restore_host_swap(artifact)
                    elif args.operation=='audit-batch-handoff':
                        audit_batch_handoff()
                    else:
                        deploy_backend.deploy(artifact, args.version or '',
                                              wait_for_live_batch=args.operation=='switch-during-batch')
        if args.operation == 'switch-during-batch':
            for _ in range(40):
                if not (deploy_backend.STATE / 'retirement.json').exists():
                    break
                time.sleep(15)
            audit_batch_handoff()


if __name__ == '__main__':
    main()
