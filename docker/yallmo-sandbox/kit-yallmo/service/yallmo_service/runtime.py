"""Root-only namespace lifetime. The exposed interface is agent's own user bus, not root RPC."""
import contextlib
import fcntl
import os
from pathlib import Path
import pwd
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time
import uuid

from . import namespace as linux
from .environment import environment

ASSETS = Path(__file__).parent / "assets"
RUNTIME = Path("/run/yallmo-service")
USER_RUNTIME = RUNTIME / "user"
SSH_AGENT_SOCKET = Path("/run/ssh-agent.sock")
GIT_SIGNING_KEY = Path("/usr/local/share/yallmo/git/sbx-signing.pub")
GIT_ALLOWED_SIGNERS = GIT_SIGNING_KEY.with_name("allowed_signers")


def ssh_commit_signing_available():
    """Use only SBX's fixed socket and kit-git's public files, not outer home or env."""
    try:
        info = SSH_AGENT_SOCKET.lstat()
    except FileNotFoundError:
        return False
    return (stat.S_ISSOCK(info.st_mode) and info.st_uid == 0 and
            GIT_SIGNING_KEY.is_file() and GIT_ALLOWED_SIGNERS.is_file())


def secure_runtime():
    path = RUNTIME
    path.mkdir(mode=0o755, exist_ok=True)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
        raise RuntimeError("Refusing unsafe root runtime directory")
    path.chmod(0o755)  # agent must traverse this prefix even when the hook has umask 077.
    return path


def as_agent(*arguments, environment=None, timeout=120):
    return subprocess.run(["/usr/bin/setpriv", "--reuid=1000", "--regid=1000", "--init-groups", *arguments],
                          env=environment or linux.ENV, capture_output=True, text=True, timeout=timeout,
                          check=True)


def initialize_user_paths(workspace):
    # Validate in the same UID/filesystem view as Yallmo. Never chown host data.
    try:
        as_agent("/bin/bash", "--noprofile", "--norc", str(ASSETS / "prepare-agent.sh"), str(workspace),
                 environment={**linux.ENV, "HOME": "/home/agent", "JAVA_HOME": "/opt/java/openjdk"})
    except subprocess.CalledProcessError as error:
        detail = "\n".join((error.stderr or "Agent directory initialization failed").splitlines()[-20:])
        raise RuntimeError(f"Could not prepare directories as agent:\n{detail}") from error


def unit_path(value):
    value = str(value)
    if value != value.strip() or any(character in value for character in '\n\r\x00"\\'):
        raise ValueError("Unsupported checkout path")
    return value.replace("%", "%%")


def prepare(state, workspace, values, *, ssh_commit_signing=False):
    """Install the final layout directly; all mutations are inside fresh private state."""
    for name in ("units", "user-units", "run", "run/user", "run/systemd", "run/systemd/journald.conf.d"):
        path = state / name
        path.mkdir(parents=True, exist_ok=True)
        path.chmod(0o755)
    for name in ("run/user/1000", "home", "home/.sbt", "home/.sbt/boot"):
        path = state / name
        path.mkdir(mode=0o700)
        path.chmod(0o700)
        os.chown(path, 1000, 1000)
    if ssh_commit_signing:
        # Prepare public defaults outside the service home. The namespace
        # publishes them only if the optional socket bind succeeds.
        (state / "run" / SSH_AGENT_SOCKET.name).touch()
        gitconfig = state / "git-signing.gitconfig"
        gitconfig.write_text(f"[gpg]\n\tformat = ssh\n[gpg \"ssh\"]\n"
                             f"\tallowedSignersFile = {GIT_ALLOWED_SIGNERS}\n"
                             f"[user]\n\tsigningKey = {GIT_SIGNING_KEY}\n"
                             "[commit]\n\tgpgSign = true\n")
        gitconfig.chmod(0o600)
        os.chown(gitconfig, 1000, 1000)
    (state / "tmp").mkdir()
    (state / "tmp").chmod(0o1777)
    (state / "machine-id").write_text(uuid.uuid4().hex + "\n")
    (state / "machine-id").chmod(0o444)
    (state / "console.log").touch()
    files = {source: state / "units" / source.name for source in (ASSETS / "system").iterdir()}
    files.update({source: state / "user-units" / source.name for source in (ASSETS / "user").iterdir()})
    files[ASSETS / "journal.conf"] = state / "run/systemd/journald.conf.d/yallmo.conf"
    for source, target in files.items():
        text = source.read_text()
        text = text.replace("@WORKSPACE@", unit_path(workspace))
        text = text.replace("@SERVICE@", unit_path(Path(__file__).parent.resolve()))
        target.write_text(text)
        target.chmod(0o644)
    with (state / "user-units/yallmo-dev.env").open("w") as stream:
        for key, value in values.items():
            if any(character in value for character in '\n\r\x00"\\'):
                raise ValueError("Unsafe character in service environment")
            stream.write(f'{key}="{value}"\n')
    (state / "user-units/yallmo-dev.env").chmod(0o644)  # Trusted runtime defaults, separate from workload values.


def publish(shared):
    # A stable root-owned symlink gives every new shell the same bus address.
    temporary = RUNTIME / (".user-" + uuid.uuid4().hex)
    try:
        temporary.symlink_to(shared.name, target_is_directory=True)
        os.replace(temporary, USER_RUNTIME)
    finally:
        temporary.unlink(missing_ok=True)


def wait_bus(shared, namespace):
    deadline = time.monotonic() + 40
    last_error = "The user manager has not reported its unit loaded"
    while time.monotonic() < deadline:
        if namespace.process.poll() is not None:
            raise RuntimeError("Namespace init exited before its user bus became available")
        try:
            result = as_agent("/usr/bin/systemctl", "--user", "show", "yallmo-dev.service",
                              "--property=LoadState", "--value", environment={**linux.ENV, "DBUS_SESSION_BUS_ADDRESS": f"unix:path={shared}/bus"}, timeout=5)
            if result.stdout.strip() == "loaded":
                return
            last_error = f"User unit LoadState: {result.stdout.strip()}"
        except subprocess.CalledProcessError as error:
            last_error = "\n".join((error.stderr or error.stdout or str(error)).splitlines()[-12:])
        except (subprocess.SubprocessError, OSError) as error:
            last_error = str(error)
        time.sleep(0.25)
    raise RuntimeError(f"The outer agent could not reach its namespace user bus: {last_error}")


def boot():
    if os.geteuid() != 0:
        raise RuntimeError("Only the SBX root lifecycle hook can bootstrap namespaces")
    if sys.platform != "linux" or os.environ.get("IS_SANDBOX") != "1":
        raise RuntimeError("Namespace bootstrap is restricted to the Linux SBX environment")
    runtime = secure_runtime()
    lock_fd = os.open(runtime / "boot.lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock_fd)
        print("Yallmo namespace bootstrap is already running")
        return 0
    USER_RUNTIME.unlink(missing_ok=True)  # Only the published link, never its target or application data.
    nonce = uuid.uuid4().hex
    shared = runtime / ("user-" + nonce)
    namespace = None
    cgroup = None
    temporary = None
    log = None
    published = False
    exit_code = 1
    def interrupted(_signal, _frame):
        raise KeyboardInterrupt
    previous_term = signal.signal(signal.SIGTERM, interrupted)
    try:
        log_fd = os.open(runtime / "manager.log", os.O_CREAT | os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW, 0o640)
        os.fchown(log_fd, 0, 1000)
        os.fchmod(log_fd, 0o640)
        log = os.fdopen(log_fd, "a", buffering=1)
        if not os.environ.get("WORKSPACE_DIR"):
            raise ValueError("WORKSPACE_DIR must be supplied by SBX")
        workspace = Path(os.environ["WORKSPACE_DIR"]).resolve()
        if not (workspace / "build.sbt").is_file() or workspace.is_relative_to(Path("/home/agent")):
            raise ValueError("Expected a Yallmo checkout outside /home/agent")
        if pwd.getpwnam("agent").pw_uid != 1000:
            raise ValueError("Expected agent UID 1000")
        values = environment(os.environ)
        initialize_user_paths(workspace)
        shared.mkdir(mode=0o700)
        os.chown(shared, 1000, 1000)
        shared.chmod(0o700)
        temporary = tempfile.TemporaryDirectory(prefix="yallmo-service-")
        state = Path(temporary.name)
        prepare(state, workspace, values, ssh_commit_signing=ssh_commit_signing_available())
        allocated = linux.current_cgroup() / ("yallmo-service-" + nonce)
        allocated.mkdir()
        cgroup = allocated
        process = subprocess.Popen(["/usr/bin/setpriv", "--pdeathsig=KILL", *linux.command(state, cgroup, shared)],
                                   stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT,
                                   text=True, env=linux.ENV)
        namespace = linux.Namespace(process)
        process.stdin.write((ASSETS / "namespace.sh").read_text())
        process.stdin.close()
        namespace.connect()
        wait_bus(shared, namespace)  # Actual outer UID 1000 authentication, not a root nsenter shortcut.
        publish(shared)
        published = True
        message = "Namespace ready; use systemctl --user start yallmo-dev.service as agent"
        print(message, flush=True)
        log.write(message + "\n")
        code = process.wait()  # No disposable timer/hold limit. SBX owns this hook's lifetime.
        if code != 0:
            raise RuntimeError(f"Namespace manager exited with {code}")
        exit_code = 0
    except KeyboardInterrupt:
        exit_code = 0
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Namespace bootstrap failed: {error}", file=sys.stderr)
        if log:
            log.write(f"Namespace bootstrap failed: {error}\n")
            if namespace is not None and temporary is not None:
                with contextlib.redirect_stderr(log):
                    linux.diagnostics(namespace, Path(temporary.name))
    finally:
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        if published:
            USER_RUNTIME.unlink(missing_ok=True)
        if namespace is not None and namespace.fds:
            try:
                namespace.stop()
            except (OSError, RuntimeError, subprocess.SubprocessError) as error:
                print(f"Namespace shutdown: {error}", file=sys.stderr)
                exit_code = 1
        if cgroup is not None:
            try:
                linux.cleanup_cgroup(cgroup)
            except OSError as error:
                print(f"Scoped cgroup cleanup failed: {error}", file=sys.stderr)
                exit_code = 1
        if namespace is not None:
            try:
                namespace.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                namespace.process.kill()
                namespace.process.wait(timeout=5)
        if temporary is not None:
            temporary.cleanup()
        if shared.exists() and shutil.rmtree.avoids_symlink_attacks:
            shutil.rmtree(shared)  # Only this boot's private runtime sockets, never application data.
        if log:
            log.close()
        os.close(lock_fd)
        signal.signal(signal.SIGTERM, previous_term)
    return exit_code
