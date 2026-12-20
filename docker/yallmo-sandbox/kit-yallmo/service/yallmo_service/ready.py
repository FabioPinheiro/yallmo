#!/usr/bin/env python3
"""Notify systemd once port 8080 is owned by this unit and serves HTTP."""
import os
from pathlib import Path
import subprocess
import sys
import time
import urllib.request


def owns_listener():
    inodes = set()
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            for row in Path(table).read_text().splitlines()[1:]:
                fields = row.split()
                if fields[3] == "0A" and int(fields[1].rsplit(":", 1)[1], 16) == 8080:
                    inodes.add("socket:[" + fields[9] + "]")
        except FileNotFoundError:
            pass
    for process in Path("/proc").iterdir():
        if not process.name.isdigit():
            continue
        try:
            group = (process / "cgroup").read_text()
            if "/user@1000.service/" not in group or not any(
                    line.rsplit("/", 1)[-1] == "yallmo-dev.service" for line in group.splitlines()):
                continue
            for fd in (process / "fd").iterdir():
                if str(fd.readlink()) in inodes:
                    return True
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            pass
    return False


def main():
    if os.geteuid() != 1000 or not os.environ.get("NOTIFY_SOCKET"):
        return 2
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    while True:  # systemd enforces the deadline for the entire activation.
        if owns_listener():
            try:
                with opener.open("http://127.0.0.1:8080/", timeout=2) as response:
                    response.read(1024)
                    status = response.status
            except OSError:
                pass
            else:
                if status == 200:
                    return subprocess.run(["/usr/bin/systemd-notify", "--ready"]).returncode
        time.sleep(0.5)


if __name__ == "__main__":
    sys.exit(main())
