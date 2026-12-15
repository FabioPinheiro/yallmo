#!/usr/bin/env python3
"""User-unit startup check: port 8080 must be owned by this unit and serve HTTP."""
import os
from pathlib import Path
import sys
import time
import urllib.error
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
    if os.geteuid() != 1000:
        return 2
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    deadline = time.monotonic() + 600
    while time.monotonic() < deadline:
        if owns_listener():
            try:
                with opener.open("http://127.0.0.1:8080/", timeout=2) as response:
                    response.read(1024)
                    if response.status == 200:
                        return 0
            except (OSError, urllib.error.URLError):
                pass
        time.sleep(0.5)
    print("Yallmo did not become ready; inspect the persistent logs/yallmo.log", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
