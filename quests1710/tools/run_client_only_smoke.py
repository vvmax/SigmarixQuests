#!/usr/bin/env python3
"""Run two isolated Minecraft processes prepared by prepareClientOnlySmoke."""
import json
import os
from pathlib import Path
import subprocess
import sys
import shutil
import time

root = Path(__file__).resolve().parents[1] / 'build' / 'client-smoke'
if sys.argv[1:] == ['--singleplayer']:
    fixture = root / 'client' / 'mods' / 'smoke.jar'
    previous = fixture.read_bytes()
    (root / 'PASS-SP.txt').unlink(missing_ok=True)
    try:
        shutil.copy2(root / 'client-singleplayer-fixture.jar', fixture)
        spec = json.loads((root / 'client-command.json').read_text())
        with (root / 'singleplayer.log').open('w') as log:
            result = subprocess.run(spec['command'], cwd=spec['cwd'], stdout=log, stderr=subprocess.STDOUT, timeout=120)
        if result.returncode or not (root / 'PASS-SP.txt').exists():
            raise SystemExit('Singleplayer test failed; see singleplayer.log')
        print((root / 'PASS-SP.txt').read_text())
    finally:
        fixture.write_bytes(previous)
    raise SystemExit(0)
long_test = sys.argv[1:] == ['--benchmark']
reopen = sys.argv[1:] == ['--restart']
if not reopen:
    (root / 'phases.txt').unlink(missing_ok=True)
for name in ('port.txt', 'PASS.txt', 'open-device', 'open-storage'):
    (root / name).unlink(missing_ok=True)
processes = []
try:
    for role in ('host', 'client'):
        spec = json.loads((root / f'{role}-command.json').read_text())
        if long_test:
            spec['command'][1:1] = ['-Dsq.longTest=true', '-Dsigmarixquests.profile=true', '-Dsigmarixquests.traceTicks=true']
        if reopen:
            spec['command'].insert(1, '-Dsq.reopen=' + (root / 'world.txt').read_text())
        name = f'{role}-restart.log' if reopen else f'{role}.log'
        with (root / name).open('w') as log:
            processes.append((role, subprocess.Popen(spec['command'], cwd=spec['cwd'], stdout=log, stderr=subprocess.STDOUT)))
    deadline = time.monotonic() + (600 if long_test else 180)
    while any(p.poll() is None for _, p in processes) and time.monotonic() < deadline:
        if any(p.poll() not in (None, 0) for _, p in processes):
            break
        time.sleep(.5)
finally:
    for role, process in processes:
        if process.poll() is None:
            process.terminate()
        print(role, 'exit', process.wait())
if not (root / 'PASS.txt').exists():
    raise SystemExit(f'Remote client test did not pass; see {root}/host.log and client.log')
print((root / 'PASS.txt').read_text())
