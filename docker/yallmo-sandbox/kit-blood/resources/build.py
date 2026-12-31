# Runs inside the compiler namespace, never on the caller's filesystem.
import errno
import os
import resource
import shutil
import signal
import socket
import stat
import subprocess
import sys


BLOOD = '/opt/blood/blood'
TARGET = sys.argv[1]
TASK_LIMIT = int(sys.argv[2])
resource.setrlimit(resource.RLIMIT_NPROC, (TASK_LIMIT, TASK_LIMIT))
os.umask(0o077)
os.mkdir('/tmp/home')
os.chdir('/src')


def verify_limits():
    with open('/proc/self/status') as status:
        fields = dict(line.split(':', 1) for line in status if ':' in line)
    if (int(fields['NoNewPrivs']) != 1 or int(fields['Seccomp']) != 2 or
            any(int(fields[name], 16) for name in ('CapEff', 'CapPrm', 'CapBnd'))):
        raise RuntimeError('sandbox privilege or seccomp policy is not active')
    vfs = os.statvfs('/tmp')
    if vfs.f_frsize * vfs.f_blocks > 256 * 1024**2 or len(os.sched_getaffinity(0)) != 1:
        raise RuntimeError('sandbox disk or CPU affinity limit is not active')
    if TARGET == 'wasm' and not os.statvfs('/package-seed').f_flag & os.ST_RDONLY:
        raise RuntimeError('locked package seed is not mounted read-only')
    try:
        with socket.socket():
            pass
    except OSError as error:
        if error.errno != errno.EPERM:
            raise
    else:
        raise RuntimeError('sandbox socket policy is not active')
    children = []
    try:
        for _ in range(TASK_LIMIT):
            try:
                pid = os.fork()
            except OSError as error:
                if error.errno == errno.EAGAIN and children:
                    break
                raise
            if pid == 0:
                signal.pause()
                os._exit(1)
            children.append(pid)
        else:
            raise RuntimeError('sandbox task limit is not active')
    finally:
        for pid in children:
            os.kill(pid, signal.SIGKILL)
            os.waitpid(pid, 0)


def run(command, **kwargs):
    return subprocess.run(command, stdin=subprocess.DEVNULL, stdout=sys.stderr, check=True, **kwargs)


def emit_file(path, limit):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= limit:
            raise RuntimeError('compiler output is not a regular file within the size limit')
        data = stream.read(limit + 1)
        if len(data) != info.st_size:
            raise RuntimeError('compiler output changed while reading')
        sys.stdout.buffer.write(data)


try:
    if sys.argv[3] == 'probe':
        verify_limits()
        version = subprocess.check_output([BLOOD, '--version'], stdin=subprocess.DEVNULL)
        if not version.startswith(b'blood 0.0.26 '):
            raise RuntimeError('Blood 0.0.26 is required')
    if TARGET == 'wasm':
        # Blood requires caller ownership. Copy trees and receipts from the
        # read-only seed into this job's private, size-limited tmpfs.
        cache = '/tmp/packages'
        shutil.copytree('/package-seed', cache, symlinks=True)
        os.environ['BLOOD_PKG_CACHE'] = cache
        if sys.argv[3] == 'probe':
            run([BLOOD, 'pkg', 'fetch', '--frozen'])
            # Continue through the same compile and link path as user builds.
    common = [BLOOD, '--db', '/tmp/db', 'build', '--frozen']
    if TARGET == 'wasm':
        run(common + ['--target', 'wasm32-unknown', '--emit', 'cdylib', '-o', '/tmp/surface.wasm'])
        emit_file('/tmp/surface.wasm', 8 * 1024**2)
    else:
        run(common + ['main', '-o', '/tmp/main'])
        emit_file('/tmp/main', 16 * 1024**2)
except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
    print(f'compiler sandbox: {error}', file=sys.stderr)
    sys.exit(1)
