#!/usr/bin/env python3
"""Validate this local skill without contacting or changing the Raspberry Pi.

Use --test with an environment containing assets/program/requirements.lock.
No dependencies are installed and no display/boot/systemd commands are executed.
"""
import argparse
import ast
import configparser
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import os
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]


def validate():
    skill = (ROOT / 'SKILL.md').read_text()
    assert skill.startswith('---\n'), 'Missing skill frontmatter'
    frontmatter = skill.split('---', 2)[1]
    name = re.search(r'^name: (.+)$', frontmatter, re.M).group(1)
    assert name == ROOT.name == 'rpi3', 'Unexpected skill name'
    assert re.fullmatch(r'[a-z0-9]+(?:-[a-z0-9]+)*', name) and len(name) <= 64
    description = re.search(r'^description: (.+)$', frontmatter, re.M).group(1)
    description = json.loads(description)  # This skill uses a quoted YAML/JSON scalar.
    assert 0 < len(description) <= 1024
    for path in ROOT.rglob('*.md'):
        for target in re.findall(r'\[[^\]]+\]\(([^)]+)\)', path.read_text()):
            if '://' in target or target.startswith('#'):
                continue
            resolved = (path.parent / target.split('#', 1)[0]).resolve()
            assert resolved.is_relative_to(ROOT), f'Link escapes skill: {path}: {target}'
            assert resolved.is_file(), f'Broken link: {path}: {target}'
    for path in ROOT.rglob('*.py'):
        ast.parse(path.read_text(), filename=str(path))
    cfg = json.loads((ROOT / 'assets/program/config.example.json').read_text())
    assert cfg['interval_seconds'] > 0 and isinstance(cfg['shuffle'], bool)
    assert type(cfg['screen_rotation']) is int and cfg['screen_rotation'] == 0
    assert cfg['album_url'] == 'REPLACE_WITH_APPROVED_SHARED_GOOGLE_PHOTOS_LINK'
    for path in (ROOT / 'assets/systemd').iterdir():
        unit = configparser.ConfigParser(interpolation=None)
        unit.read(path)
        assert 'Unit' in unit, f'Missing Unit section: {path}'
    display = configparser.ConfigParser(interpolation=None)
    display.read(ROOT / 'assets/systemd/photo-frame-display.service')
    assert display['Service']['User'] == 'fabio'
    assert display['Service']['TTYPath'] == '/dev/tty7'
    assert display['Service']['StandardInput'] == 'tty'
    assert display['Service']['ExecStartPre'] == '+/usr/bin/chvt 7'
    assert display['Service']['ExecStopPost'] == '+/usr/bin/chvt 1'
    timer = configparser.ConfigParser(interpolation=None)
    timer.read(ROOT / 'assets/systemd/photo-frame-sync.timer')
    assert timer['Timer']['OnUnitInactiveSec'] == '5min'
    assert timer['Timer']['Unit'] == 'photo-frame-sync.service'
    for line in (ROOT / 'assets/SHA256SUMS').read_text().splitlines():
        digest, name = line.split('  ', 1)
        path = (ROOT / 'assets' / name).resolve()
        assert path.is_relative_to(ROOT / 'assets'), 'Hash path escapes assets'
        assert hashlib.sha256(path.read_bytes()).hexdigest() == digest, f'Hash mismatch: {name}'
    spec = importlib.util.spec_from_file_location('display_mode', ROOT / 'assets/program/display-mode.py')
    mode = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mode)
    original = 'console=tty1 root=PARTUUID=example rootwait\n'
    low = mode.transform(original, 'low')
    assert low.split().count(mode.TOKEN) == 1
    assert mode.transform(low, 'low') == low
    assert mode.transform(low, 'auto') == original
    assert mode.transform(original, 'auto') == original
    for bad in ['a\nb\n', 'root=example video=HDMI-A-1:1920x1080@60D']:
        try:
            mode.transform(bad, 'low')
        except ValueError:
            continue
        raise AssertionError('Expected invalid/conflicting boot arguments to be rejected')
    print('PASS: frontmatter, relative links, Python syntax, config, unit structure, asset hashes and mode helper')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--test', action='store_true', help='Also run the offline program tests')
    args = parser.parse_args()
    sys.dont_write_bytecode = True
    validate()
    if args.test:
        env = dict(os.environ, PYTHONDONTWRITEBYTECODE='1', OPENBLAS_NUM_THREADS='1')
        subprocess.run([sys.executable, '-m', 'unittest', '-v'],
                       cwd=ROOT / 'assets/program', env=env, check=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
