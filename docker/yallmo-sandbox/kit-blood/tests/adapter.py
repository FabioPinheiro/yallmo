"""Run against a provisioned kit on a Linux host with Bubblewrap enabled."""

import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest


KIT = Path(__file__).resolve().parents[1]
RUNNER = Path(sys.argv.pop(1)).absolute() if len(sys.argv) > 1 else KIT / 'bin/yallmo-blood'
ENV = {'PATH': '/usr/local/bin:/usr/bin:/bin'}
LOOP = b'''pub fn main() {
    loop (i: u64 = 0) {
        continue(i + 1)
    }
}
'''


def descendants(pid):
    try:
        children = Path(f'/proc/{pid}/task/{pid}/children').read_text().split()
    except FileNotFoundError:
        return set()
    return set(children).union(*(descendants(child) for child in children))


def alive(pid):
    try:
        return Path(f'/proc/{pid}/stat').read_text().rsplit(')', 1)[1].split()[0] != 'Z'
    except FileNotFoundError:
        return False


class BloodAdapterTest(unittest.TestCase):
    def run_adapter(self, args, data=b'', env=ENV, runner=RUNNER):
        return subprocess.run([runner, *args], input=data, capture_output=True, env=env, timeout=130)

    def assert_rejected(self, result, detail):
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, b'')
        self.assertLessEqual(len(result.stderr), 65536)
        self.assertIn(detail, result.stderr)

    def test_wasm_probe_uses_kit_cache(self):
        with tempfile.TemporaryDirectory() as work:
            override = Path(work) / 'packages'
            result = self.run_adapter(['probe', 'wasm'], env={**ENV, 'BLOOD_PKG_CACHE': str(override)})
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout, b'')
            self.assertFalse(override.exists())

    def test_native_probe(self):
        result = self.run_adapter(['probe', 'native'])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, b'')

    def test_switches_surface(self):
        source = (KIT / 'examples/preview/switches.blood').read_bytes()
        result = self.run_adapter(['wasm'], source)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(result.stdout.startswith(b'\0asm\1\0\0\0'))
        self.assertLessEqual(len(result.stdout), 8 * 1024**2)
        with tempfile.TemporaryDirectory() as work:
            artifact = Path(work) / 'surface.wasm'
            artifact.write_bytes(result.stdout)
            subprocess.run(['node', KIT / 'tests/switches.mjs', artifact], check=True, timeout=10)

    def test_validation_failures_have_no_stdout(self):
        self.assert_rejected(self.run_adapter(['wasm'], b'\xff'), b'UTF-8')
        self.assert_rejected(self.run_adapter(['wasm'], b'x' * (128 * 1024 + 1)), b'source exceeds')
        self.assert_rejected(self.run_adapter(['wasm'], b'not valid Blood'), b'sandbox exited')
        self.assert_rejected(self.run_adapter(['native'], b'pub fn main() -> u8 { 9 }'), b'status 9')

    def test_missing_locked_cache_disables_wasm(self):
        with tempfile.TemporaryDirectory() as work:
            bin_dir = Path(work) / 'bin'
            bin_dir.mkdir()
            runner = shutil.copy2(RUNNER, bin_dir / RUNNER.name)
            # With neither host package assets nor the locked cache, fail before running.
            (Path(work) / 'resources').mkdir()
            shutil.copy2(KIT / 'resources/build.py', Path(work) / 'resources/build.py')
            self.assert_rejected(self.run_adapter(['probe', 'wasm'], runner=runner), b'locked package cache is missing')

    def test_native_omits_host_files_environment_and_network(self):
        with tempfile.TemporaryDirectory() as work:
            canary = Path(work) / 'workspace-canary'
            canary.write_text('must stay on the host')
            source = f'''pub fn main() -> u8 fails {{ std.sys.IoError }} {{
    provide {{ std.sys.Host }} {{
        match (try std.sys.Net.socket(.V4, .Stream)) {{
            .Ok(fd) => {{
                std.sys.Net.close(move fd)?
                return 42
            }}
            .Err(_) => {{}}
        }}
        let canary = std.sys.Fs.exists("{canary}")?
        let compiler = std.sys.Fs.exists("/opt/blood/blood")?
        let docker = std.sys.Fs.exists("/var/run/docker.sock")?
        let proc = std.sys.Fs.exists("/proc/1/root")?
        assert !canary && !compiler && !docker && !proc
        assert std.sys.Env.var("YALLMO_TEST_SECRET").is_none()
        std.sys.Stdio.write_out("native isolation ok\\n")?
        0
    }}
}}
'''
            result = self.run_adapter(['native'], source.encode(), {**ENV, 'YALLMO_TEST_SECRET': 'host-only'})
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout, b'native isolation ok\n')

    def test_native_stdout_is_safe_to_display(self):
        source = b'''pub fn main() needs { std.sys.Stdio } fails { std.sys.IoError } {
    std.sys.Stdio.write_out("before\x1b[31m\\treadable\\r\\n")?
}
'''
        result = self.run_adapter(['native'], source)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, b'before[31m\treadable\n')

    def test_native_output_and_cpu_bounded(self):
        flood = b'''pub fn main() needs { std.sys.Stdio } fails { std.sys.IoError } {
    loop (i: u64 = 0) {
        std.sys.Stdio.write_out(" flood payload\\n")?
        continue(i + 1)
    }
}
'''
        self.assert_rejected(self.run_adapter(['native'], flood), b'stdout exceeds')
        self.assert_rejected(self.run_adapter(['native'], LOOP), b'sandbox exited with status')

    def test_cancel_active_build(self):
        source = (KIT / 'examples/preview/switches.blood').read_bytes()
        with subprocess.Popen([RUNNER, 'wasm'], env=ENV, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as runner:
            try:
                runner.stdin.write(source)
                runner.stdin.close()
                runner.stdin = None
                deadline = time.monotonic() + 8
                while len(pids := descendants(runner.pid)) < 3 and time.monotonic() < deadline:
                    time.sleep(0.02)
                self.assertGreaterEqual(len(pids), 3, 'expected a live Bubblewrap build')
                runner.terminate()
                stdout, stderr = runner.communicate(timeout=10)
                self.assertNotEqual(runner.returncode, 0)
                self.assertEqual(stdout, b'')
                self.assertIn(b'cancelled', stderr)
                deadline = time.monotonic() + 3
                while any(map(alive, pids)) and time.monotonic() < deadline:
                    time.sleep(0.02)
                self.assertFalse(any(map(alive, pids)), f'sandbox descendants left after cancellation: {pids}')
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait()


if __name__ == '__main__':
    unittest.main(verbosity=2)
