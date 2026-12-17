#!/usr/bin/env python3
"""Reversible, conservative HDMI test for a display with unreadable EDID."""
import argparse
import os
from pathlib import Path
import sys
import tempfile

TOKEN = 'video=HDMI-A-1:640x480@60D'


def transform(text, mode):
    if len(text.strip().splitlines()) != 1:
        raise ValueError('Expected a single-line kernel command line; no changes made')
    tokens = text.split()
    other = [t for t in tokens if t.startswith('video=HDMI-A-1:') and t != TOKEN]
    if mode == 'low' and other:
        raise ValueError('An existing HDMI override needs manual review; no changes made')
    tokens = [t for t in tokens if t != TOKEN]
    if mode == 'low':
        tokens.append(TOKEN)
    return ' '.join(tokens) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['low', 'auto'])
    args = parser.parse_args()
    if os.geteuid() != 0:
        parser.error('Administrator access required: run with sudo')
    path = Path('/boot/firmware/cmdline.txt')
    text = path.read_text()
    result = transform(text, args.mode)
    backup = path.with_name('cmdline.txt.before-photo-frame-test')
    if not backup.exists():
        with backup.open('x') as stream:
            stream.write(text)
            stream.flush()
            os.fsync(stream.fileno())
    fd, temporary = tempfile.mkstemp(prefix='.cmdline-photo-frame-', dir=path.parent)
    try:
        with os.fdopen(fd, 'w') as stream:
            stream.write(result)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        os.sync()
    finally:
        Path(temporary).unlink(missing_ok=True)
    print('Saved HDMI test mode: 640x480 at 60 Hz.' if args.mode == 'low'
          else 'Removed the test override; automatic HDMI mode restored.')
    print('Other boot arguments preserved. Original backup:', backup)
    print('Reboot to apply. Keep the intended screen connected and powered on.')
    return 0


if __name__ == '__main__':
    sys.exit(main())
