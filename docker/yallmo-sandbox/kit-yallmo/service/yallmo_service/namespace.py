"""Private namespace ownership, pinned control handles, and scoped cgroup cleanup."""
import os
from pathlib import Path
import subprocess
import sys
import time


ENV = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LANG": "C.UTF-8", "container": "sbx-systemd"}


def current_cgroup():
    for line in Path("/proc/self/cgroup").read_text().splitlines():
        if line.startswith("0::"):
            relative = Path(line[3:].lstrip("/"))
            if ".." in relative.parts:
                raise RuntimeError("Unexpected cgroup path")
            return Path("/sys/fs/cgroup") / relative
    raise RuntimeError("Namespace setup requires cgroup v2")


def cleanup_cgroup(cgroup):
    # This function is called only with the fresh, uniquely named child created
    # by boot(). It never removes or changes the parent or any sibling cgroup.
    events = cgroup / "cgroup.events"
    if "populated 1" in events.read_text():
        (cgroup / "cgroup.kill").write_text("1")
        deadline = time.monotonic() + 5
        while "populated 1" in events.read_text() and time.monotonic() < deadline:
            time.sleep(0.05)
    for root, directories, _ in os.walk(cgroup, topdown=False):
        for directory in directories:
            (Path(root) / directory).rmdir()
    cgroup.rmdir()


def console_tail(state):
    try:
        with (state / "console.log").open("rb") as stream:
            stream.seek(0, os.SEEK_END)
            stream.seek(max(0, stream.tell() - 32768))
            lines = stream.read(32768).decode(errors="replace").splitlines()
        return "Private systemd console:\n" + "\n".join(lines[-35:])
    except OSError:
        return ""


def command(state, cgroup, shared):
    # Only the private child enters the allocated cgroup; the waiting parent
    # stays outside it. Then create the cgroup namespace before starting init.
    return [
        "/usr/bin/unshare", "--mount", "--pid", "--uts", "--ipc", "--fork",
        "--kill-child=SIGKILL", "--mount-proc", "/bin/sh", "-c",
        'printf "%s" "$$" > "$1/cgroup.procs"; shift; exec "$@"', "sh", str(cgroup),
        "/usr/bin/unshare", "--cgroup", "/bin/bash", "--noprofile", "--norc", "-seu",
        "--", str(state), str(cgroup), str(shared),
    ]


def diagnostics(namespace, state):
    for arguments in (("/usr/bin/systemctl", "status", "user@1000.service", "--no-pager", "--lines=8"),
                      ("/usr/bin/setpriv", "--reuid=1000", "--regid=1000", "--init-groups", "/usr/bin/env",
                       "XDG_RUNTIME_DIR=/run/user/1000", "/usr/bin/systemctl", "--user", "status",
                       "yallmo-namespace.target", "dbus.socket", "dbus.service", "--no-pager", "--lines=8"),
                      ("/usr/bin/journalctl", "_SYSTEMD_USER_UNIT=yallmo-dev.service", "--no-pager", "--lines=30")):
        try:
            result = namespace.run(*arguments, check=False)
            print((result.stdout + result.stderr).rstrip(), file=sys.stderr)
        except (OSError, RuntimeError, subprocess.SubprocessError):
            pass
    print(console_tail(state), file=sys.stderr)


class Namespace:
    def __init__(self, process):
        self.process = process
        self.fds = []

    def connect(self):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                raise RuntimeError(f"Namespace init exited early ({self.process.returncode})")
            children = Path(f"/proc/{self.process.pid}/task/{self.process.pid}/children").read_text().split()
            if len(children) == 1:
                pid = children[0]
                try:
                    if Path(f"/proc/{pid}/exe").readlink() == Path("/usr/lib/systemd/systemd"):
                        # Pin namespace identities: later control never trusts a recycled PID.
                        try:
                            for name in ("mnt", "pid", "cgroup"):
                                self.fds.append(os.open(f"/proc/{pid}/ns/{name}", os.O_RDONLY | os.O_CLOEXEC))
                            self.fds.append(os.open(f"/proc/{pid}/root", os.O_PATH | os.O_DIRECTORY | os.O_CLOEXEC))
                            return
                        except OSError:
                            for fd in self.fds:
                                os.close(fd)
                            self.fds = []
                            raise
                except FileNotFoundError:
                    pass
            time.sleep(0.1)
        raise RuntimeError("Private systemd PID 1 did not become available")

    def run(self, *arguments, check=True, timeout=15):
        if self.process.poll() is not None or len(self.fds) != 4:
            raise RuntimeError("The namespace manager is not running")
        command = ["/usr/bin/nsenter", *[f"--{kind}=/proc/self/fd/{fd}" for kind, fd in
                                       zip(("mount", "pid", "cgroup"), self.fds[:3])],
                   f"--root=/proc/self/fd/{self.fds[3]}", "--wdns=/", "--"]
        result = subprocess.run([*command, *arguments], capture_output=True, text=True, timeout=timeout,
                                env=ENV, pass_fds=self.fds)
        if check and result.returncode:
            detail = "\n".join((result.stdout + result.stderr).splitlines()[-25:])
            raise RuntimeError(f"Namespace command {arguments[0]} failed ({result.returncode}):\n{detail}")
        return result

    def stop(self):
        try:
            if self.process.poll() is None:
                if self.fds:
                    self.run("/usr/bin/systemctl", "--no-block", "exit", check=False)
                self.process.wait(timeout=140)
            if self.process.returncode != 0:
                raise RuntimeError(f"Namespace manager did not exit cleanly ({self.process.returncode})")
        finally:
            for fd in self.fds:
                os.close(fd)
            self.fds = []
