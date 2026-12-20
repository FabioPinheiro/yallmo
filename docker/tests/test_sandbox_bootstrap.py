"""Root namespace bootstrap contracts. App control uses the real systemctl client."""
import contextlib
import io
import os
import shutil
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / "docker/yallmo-sandbox/kit-yallmo/service"
sys.path.insert(0, str(SERVICE))
from yallmo_service import output, ready, runtime
from yallmo_service.environment import environment


def result(text="", code=0):
    return subprocess.CompletedProcess([], code, text, "")


class RootBootstrapContracts(unittest.TestCase):
    def test_boot_cannot_be_called_as_agent(self):
        with patch.object(runtime.os, "geteuid", return_value=1000), patch.object(runtime, "secure_runtime") as state:
            with self.assertRaisesRegex(RuntimeError, "root lifecycle"):
                runtime.boot()
            state.assert_not_called()

    def test_boot_refuses_to_initialize_outside_sbx_even_as_root(self):
        with patch.object(runtime.os, "geteuid", return_value=0), patch.dict(os.environ, {}, clear=True), \
                patch.object(runtime, "secure_runtime") as state:
            with self.assertRaisesRegex(RuntimeError, "Linux SBX"):
                runtime.boot()
            state.assert_not_called()

    def test_root_prefix_is_traversable_even_with_a_restrictive_umask(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary)
            path.chmod(0o700)
            with patch.object(runtime, "RUNTIME", path), \
                    patch.object(Path, "lstat", return_value=SimpleNamespace(st_mode=0o40700, st_uid=0)):
                self.assertEqual(runtime.secure_runtime(), path)
            self.assertEqual(path.stat().st_mode & 0o777, 0o755)

    def test_preparation_uses_existing_workspace_data_without_staging_it(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(runtime.os, "chown"):
            root = Path(temporary)
            state = root / "private"
            state.mkdir()
            workspace = root / "checkout with spaces"
            workspace.mkdir()
            config = workspace / "yallmo.yaml"
            config.write_text('users: {}\n')
            (workspace / "yallmo-storage").mkdir()
            (workspace / "yallmo-storage/keep").write_text("existing records")
            runtime.prepare(state, workspace,
                            environment({"HTTP_PROXY": "http://proxy.example:3128",
                                         "HTTPS_PROXY": "http://proxy.example:3128"}))
            self.assertEqual((workspace / "yallmo-storage/keep").read_text(), "existing records")
            self.assertEqual(config.read_text(), 'users: {}\n')
            self.assertFalse((state / "run/yallmo").exists())
            self.assertFalse(any(path.name == "config.yaml" for path in state.rglob("*")))
            script = (runtime.ASSETS / "namespace.sh").read_text()
            self.assertNotIn("persistent", script)
            self.assertNotIn("/run/yallmo/", script)
            self.assertIn('mount --bind "$state/user-units" /etc/systemd/user', script)
            checked = subprocess.run(["bash", "-n"], input=script, text=True, capture_output=True, timeout=5)
            self.assertEqual(checked.returncode, 0, checked.stderr)
            user_manager = (state / "units/user@1000.service").read_text()
            self.assertIn("User=agent", user_manager)
            self.assertIn("SYSTEMD_UNIT_PATH=/etc/systemd/user:/usr/lib/systemd/user", user_manager)
            unit = (state / "user-units/yallmo-dev.service").read_text()
            self.assertIn(f"WorkingDirectory={workspace}", unit)
            self.assertEqual([line for line in unit.splitlines() if line.startswith("ExecStart")],
                             [f'ExecStart=/bin/bash "{SERVICE}/yallmo_service/assets/start.sh"'])
            for setting in ("Type=notify", "NotifyAccess=all", "TimeoutStartSec=5min",
                            "TimeoutStartFailureMode=kill", "TimeoutStopSec=2min", "Restart=no"):
                self.assertIn(setting, unit.splitlines())
            self.assertIn("EnvironmentFile=/etc/systemd/user/yallmo-dev.env", unit)
            self.assertIn("StandardOutput=journal", unit)
            target = (state / "user-units/yallmo-namespace.target").read_text()
            self.assertNotIn("Wants=yallmo-dev.service", target)
            self.assertIn("Wants=basic.target dbus.socket", target)

    @unittest.skipUnless(shutil.which("systemd-analyze") and sys.platform == "linux" and os.geteuid() != 0,
                         "Requires non-root Linux user and systemd-analyze")
    def test_persistent_user_unit_passes_offline_verification(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(runtime.os, "chown"):
            root = Path(temporary)
            state = root / "private"
            state.mkdir()
            persistent = root / "data"
            persistent.mkdir()
            (persistent / "yallmo.yaml").write_text('users: {}\n')
            shared = root / "user-runtime"
            shared.mkdir(mode=0o700)
            runtime.prepare(state, Path("/checkout with spaces"),
                            environment({"HTTP_PROXY": "http://proxy.example:3128",
                                                     "HTTPS_PROXY": "http://proxy.example:3128"}))
            units = state / "user-units"
            verified = subprocess.run(["systemd-analyze", "--user", "verify", "--man=no", "--generators=no",
                                       *[str(p) for p in units.iterdir() if p.suffix in {".service", ".target"}]], capture_output=True, text=True, timeout=20,
                                      env={"PATH": os.defpath, "LANG": "C.UTF-8", "HOME": temporary,
                                           "XDG_RUNTIME_DIR": str(shared),
                                           "SYSTEMD_UNIT_PATH": f"{units}:/usr/lib/systemd/user"})
            self.assertEqual(verified.returncode, 0, verified.stdout + verified.stderr)

    def test_root_path_initialization_drops_to_agent_before_any_host_directory_creation(self):
        with patch.object(runtime.subprocess, "run", return_value=result()) as run:
            runtime.as_agent("/bin/true")
        self.assertEqual(run.call_args.args[0][:4],
                         ["/usr/bin/setpriv", "--reuid=1000", "--regid=1000", "--init-groups"])
        self.assertNotIn("OPENAI_API_KEY", run.call_args.kwargs["env"])

    def test_boot_never_starts_the_app_and_cleans_only_private_state(self):
        for autostart, bus_error in (("0", False), ("1", False), ("1", True)):
            with self.subTest(autostart=autostart, bus_error=bus_error), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                persistent = root / "workspace"
                persistent.mkdir()
                (persistent / "yallmo.yaml").write_text("original config")
                (persistent / "yallmo-storage").mkdir()
                (persistent / "yallmo-storage/keep").write_text("original records")
                (persistent / "build.sbt").touch()
                cgroups = root / "cgroups"
                cgroups.mkdir()
                prefix = root / "runtime"
                prefix.mkdir()
                process = MagicMock()
                process.wait.return_value = 0
                manager = MagicMock()
                manager.process = process
                manager.fds = [10, 11, 12, 13]
                published = []
                publish_original = runtime.publish
                def publish(value):
                    published.append(value)
                    publish_original(value)
                env = {"IS_SANDBOX": "1", "WORKSPACE_DIR": str(persistent),
                       "YALLMO_AUTOSTART": autostart, "HTTP_PROXY": "http://proxy.example:3128",
                       "HTTPS_PROXY": "http://proxy.example:3128"}
                agent = MagicMock()
                launch = MagicMock(return_value=process)
                cleanup = MagicMock(side_effect=lambda path: path.rmdir())
                contexts = (
                    patch.dict(os.environ, env, clear=True), patch.object(runtime.os, "geteuid", return_value=0),
                    patch.object(runtime.os, "chown"), patch.object(runtime.os, "fchown"),
                    patch.object(runtime.pwd, "getpwnam", return_value=SimpleNamespace(pw_uid=1000)),
                    patch.object(runtime, "RUNTIME", prefix), patch.object(runtime, "USER_RUNTIME", prefix / "user"),
                    patch.object(runtime, "secure_runtime", return_value=prefix),
                    patch.object(runtime, "initialize_user_paths"), patch.object(runtime, "as_agent", agent),
                    patch.object(runtime.linux, "current_cgroup", return_value=cgroups),
                    patch.object(runtime.subprocess, "Popen", launch),
                    patch.object(runtime.linux, "Namespace", return_value=manager),
                    patch.object(runtime, "wait_bus", side_effect=RuntimeError("bus unavailable") if bus_error else None),
                    patch.object(runtime.linux, "diagnostics"),
                    patch.object(runtime.linux, "cleanup_cgroup", cleanup),
                    patch.object(runtime, "publish", side_effect=publish),
                    contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()),
                )
                with contextlib.ExitStack() as stack:
                    for context in contexts:
                        stack.enter_context(context)
                    self.assertEqual(runtime.boot(), 1 if bus_error else 0)
                args = launch.call_args.args[0]
                self.assertEqual(Path(args[-1]).parent, prefix)
                self.assertRegex(Path(args[-1]).name, r"^user-[0-9a-f]{32}$")
                self.assertEqual(process.stdin.write.call_args.args[0], (runtime.ASSETS / "namespace.sh").read_text())
                manager.stop.assert_called_once()
                cleanup.assert_called_once()
                self.assertEqual(list(cgroups.iterdir()), [])
                self.assertFalse((prefix / "user").is_symlink())
                self.assertEqual(list(prefix.glob("user-*")), [])
                self.assertFalse(Path(args[-3]).exists())
                self.assertEqual((persistent / "yallmo-storage/keep").read_text(), "original records")
                self.assertEqual((persistent / "yallmo.yaml").read_text(), "original config")
                agent.assert_not_called()
                self.assertEqual(len(published), 0 if bus_error else 1)
                if published:
                    self.assertEqual(published[0].parent, prefix)
                    self.assertRegex(published[0].name, r"^user-[0-9a-f]{32}$")

    def test_directory_checks_run_as_agent_without_root_stat_on_host_mounts(self):
        with patch.object(runtime, "as_agent", return_value=result()) as agent, \
                patch.object(Path, "stat", side_effect=AssertionError("Unexpected root-side stat")):
            runtime.initialize_user_paths(Path("/host mounted data"))
        self.assertEqual(agent.call_args.args,
                         ("/bin/bash", "--noprofile", "--norc", str(runtime.ASSETS / "prepare-agent.sh"),
                          "/host mounted data"))
        self.assertNotIn("BASH_ENV", agent.call_args.kwargs["environment"])

    def test_directory_initialization_failure_reports_the_path(self):
        failure = subprocess.CalledProcessError(1, ["/bin/bash"], stderr="Not a writable/searchable agent directory: /data/logs\n")
        with patch.object(runtime, "as_agent", side_effect=failure):
            with self.assertRaisesRegex(RuntimeError, "/data/logs"):
                runtime.initialize_user_paths(Path("/data"))

    @unittest.skipUnless(os.geteuid() == 1000, "Directory checks require agent UID 1000")
    def test_agent_directory_script_accepts_host_access_and_names_a_blocked_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            cache, boot, data = root / "cache", root / "boot", root / "host data"
            for path in (cache, boot, data):
                path.mkdir(mode=0o700)
            script = (runtime.ASSETS / "prepare-agent.sh").read_text()
            script = script.replace("source /usr/local/libexec/coursier-env.sh", ":")
            script = script.replace("/var/cache/coursier/1000", str(cache)).replace("/home/agent/.sbt/boot", str(boot))
            (data / "yallmo.yaml").write_text("existing config")
            (data / "yallmo-storage").mkdir()
            (data / "yallmo-storage/keep").write_text("existing records")
            (data / "yallmo-storage/logs").mkdir()
            def run():
                return subprocess.run(["/bin/bash", "-c", script, "bash", str(data)],
                                      env={"PATH": os.defpath}, capture_output=True, text=True, timeout=5)
            self.assertEqual(run().returncode, 0)
            (data / "yallmo-storage/logs").chmod(0o500)
            failed = run()
            self.assertEqual(failed.returncode, 1)
            self.assertIn(str(data / "yallmo-storage/logs"), failed.stderr)
            self.assertEqual((data / "yallmo-storage/keep").read_text(), "existing records")
            (data / "yallmo-storage/logs").chmod(0o700)
            boot.rmdir()
            boot.symlink_to(cache, target_is_directory=True)
            rejected = run()
            self.assertEqual(rejected.returncode, 1)
            self.assertIn("non-symlink", rejected.stderr)
            boot.unlink()
            boot.mkdir()
            (data / "yallmo.yaml").unlink()
            missing_config = run()
            self.assertNotEqual(missing_config.returncode, 0)
            self.assertIn("yallmo.yaml", missing_config.stderr)
            (data / "yallmo.yaml").write_text("existing config")
            (data / "yallmo-storage").rename(data / "saved-storage")
            missing_storage = run()
            self.assertNotEqual(missing_storage.returncode, 0)
            self.assertIn("yallmo-storage", missing_storage.stderr)
            self.assertFalse((data / "yallmo-storage").exists())

    def test_outer_bus_probe_reports_the_actual_connection_failure(self):
        manager = MagicMock()
        manager.process.poll.return_value = None
        error = subprocess.CalledProcessError(1, ["systemctl"], stderr="Failed to connect to bus: Permission denied\n")
        with patch.object(runtime, "as_agent", side_effect=error) as agent, \
                patch.object(runtime.time, "monotonic", side_effect=[0, 0, 41]), \
                patch.object(runtime.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "Permission denied"):
                runtime.wait_bus(Path("/run/yallmo-service/user-" + "a" * 32), manager)
        env = agent.call_args.kwargs["environment"]
        self.assertNotIn("XDG_RUNTIME_DIR", env)
        self.assertTrue(env["DBUS_SESSION_BUS_ADDRESS"].endswith("/bus"))

    def test_outer_bus_probe_accepts_a_loaded_unit(self):
        manager = MagicMock()
        manager.process.poll.return_value = None
        with patch.object(runtime, "as_agent", return_value=result("loaded\n")) as agent:
            runtime.wait_bus(Path("/run/yallmo-service/user-" + "a" * 32), manager)
        self.assertEqual(agent.call_args.args, ("/usr/bin/systemctl", "--user", "show", "yallmo-dev.service",
                                               "--property=LoadState", "--value"))

    def test_published_bus_path_is_stable_across_namespace_instances(self):
        with tempfile.TemporaryDirectory() as temporary:
            prefix = Path(temporary)
            address = prefix / "user"
            first, second = prefix / "user-first", prefix / "user-second"
            for path in (first, second):
                path.mkdir()
                (path / "bus").touch()
            with patch.object(runtime, "RUNTIME", prefix), patch.object(runtime, "USER_RUNTIME", address):
                runtime.publish(first)
                self.assertEqual(address.readlink(), Path("user-first"))
                runtime.publish(second)
                self.assertEqual(address.readlink(), Path("user-second"))
            self.assertTrue((first / "bus").exists())
            self.assertTrue((address / "bus").exists())
            self.assertEqual(list(prefix.glob(".user-*")), [])

    def test_occupied_port_is_rejected_before_starting_another_storage_writer(self):
        socket = MagicMock()
        socket.__enter__.return_value.bind.side_effect = OSError("Address already in use")
        with patch.object(output.os, "geteuid", return_value=1000), patch.object(sys, "argv", ["output.py", "run"]), \
                patch.object(output.socket, "socket", return_value=socket), \
                patch.object(output.os, "open") as storage, patch.object(output.subprocess, "Popen") as child:
            with self.assertRaisesRegex(RuntimeError, "Port 8080"):
                output.main()
        storage.assert_not_called()
        child.assert_not_called()

    def test_root_entrypoint_is_absolute_isolated_and_not_a_user_path_lookup(self):
        kit = (SERVICE.parent / "kit.yaml").read_text()
        self.assertIn("command: [/usr/bin/python3, -I, /opt/yallmo-service/boot.py]", kit)
        self.assertIn('user: "0"', kit)
        image = (SERVICE.parent / "kit.dockerfile").read_text()
        self.assertIn("systemd dbus-user-session", image)
        self.assertNotIn("supervisor", image)
        self.assertFalse((SERVICE / "supervisord.conf").exists())
        self.assertTrue((SERVICE / "boot.py").read_text().startswith("#!/usr/bin/python3 -I\n"))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            marker = root / "untrusted-site-loaded"
            (root / "sitecustomize.py").write_text(f"open({str(marker)!r},'w').close()\n")
            run = subprocess.run([sys.executable, "-I", str(SERVICE / "boot.py")],
                                 env={"PATH": os.defpath, "HOME": temporary, "PYTHONPATH": temporary},
                                 capture_output=True, text=True, timeout=10)
            self.assertNotEqual(run.returncode, 0)  # No root SBX lifecycle environment.
            self.assertFalse(marker.exists())

    def test_fixed_logger_and_readiness_helpers_refuse_root(self):
        with patch.object(output.os, "geteuid", return_value=0), patch.object(sys, "argv", ["output.py", "run"]), \
                patch.object(output.subprocess, "Popen") as launch, contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(output.main(), 2)
            launch.assert_not_called()
        with patch.object(ready.os, "geteuid", return_value=0):
            self.assertEqual(ready.main(), 2)

    def test_log_rotation_is_bounded_and_appends_without_losing_old_run(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "yallmo.log"
            output.append(path, b"first\n", limit=10)
            output.append(path, b"second\n", limit=10)
            self.assertEqual(path.read_bytes(), b"second\n")
            self.assertEqual(path.with_name("yallmo.log.1").read_bytes(), b"first\n")
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            for _ in range(10):
                output.append(path, b"more output\n", limit=10)
            self.assertEqual(len(list(Path(temporary).iterdir())), 4)


if __name__ == "__main__":
    unittest.main()
