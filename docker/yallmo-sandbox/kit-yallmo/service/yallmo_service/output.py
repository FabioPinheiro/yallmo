#!/usr/bin/env python3
"""User-owned journal/file output adapter, with bounded persistent log rotation."""
import fcntl
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys

LIMIT = 10 * 1024 * 1024
BACKUPS = 3


def append(path, data, limit=LIMIT):
    if path.exists() and path.stat().st_size + len(data) > limit:
        for index in range(BACKUPS, 0, -1):
            previous = path if index == 1 else path.with_name(path.name + f".{index - 1}")
            if previous.exists():
                previous.replace(path.with_name(path.name + f".{index}"))
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(fd, "ab", closefd=False) as stream:
            stream.write(data)
    finally:
        os.close(fd)


def main():
    if os.geteuid() != 1000 or len(sys.argv) != 2 or sys.argv[1] not in {"bundle", "run"}:
        print("Use agent's fixed yallmo-dev.service unit", file=sys.stderr)
        return 2
    storage_lock = None
    if sys.argv[1] == "run":
        # Fail before touching storage if an unrelated server owns port 8080.
        with socket.socket() as listener:
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                listener.bind(("0.0.0.0", 8080))
            except OSError as error:
                raise RuntimeError("Port 8080 is occupied; stop the old server explicitly first") from error
        storage_lock = os.open(Path.cwd() / "yallmo-storage/.yallmo-runtime.lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        try:
            fcntl.flock(storage_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            os.close(storage_lock)
            print("Another namespace runtime owns this storage; refusing a second writer", file=sys.stderr)
            return 1
    child = subprocess.Popen(["/bin/bash", "--noprofile", "--norc", str(Path(__file__).parent / "assets/launch.sh"), sys.argv[1]],
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    def terminate(signum, _frame):
        if child.poll() is None:
            child.send_signal(signum)
    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGINT, terminate)
    while True:
        data = child.stdout.read1(8192)
        if not data:
            break
        append(Path.cwd() / "yallmo-storage/logs/yallmo.log", data)
        try:
            sys.stdout.buffer.write(data)
            sys.stdout.buffer.flush()
        except BrokenPipeError:
            pass  # Preserve the file log even during journal shutdown.
    code = child.wait()
    if storage_lock is not None:
        os.close(storage_lock)
    return code if code >= 0 else 128 - code


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError) as error:
        message = f"Yallmo launcher failed: {error}\n"
        print(message, file=sys.stderr, end="")
        if os.geteuid() == 1000:
            try:
                append(Path.cwd() / "yallmo-storage/logs/yallmo.log", message.encode())
            except OSError:
                pass
        sys.exit(1)
