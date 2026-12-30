"""Final app environment, installed layout, and unit-owned HTTP readiness."""
import os
import shlex
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / "docker/yallmo-sandbox/kit-yallmo/service"
sys.path.insert(0, str(SERVICE))
from yallmo_service import ready, runtime
from yallmo_service.environment import environment, write_workload_environment

PROXIES = {"HTTP_PROXY": "http://proxy.example:3128", "HTTPS_PROXY": "http://proxy.example:3128"}


class AppRuntimeTests(unittest.TestCase):
    def test_bootstrap_environment_is_separate_from_workload_settings(self):
        values = environment({**PROXIES, "OPENAI_API_KEY": "synthetic-private", "GH_TOKEN": "synthetic-private",
                              "JAVA_TOOL_OPTIONS": "synthetic-private", "SSH_AUTH_SOCK": "synthetic-private",
                              "YALLMO_NEW_SETTING": "synthetic-private"})
        self.assertNotIn("synthetic-private", " ".join(values.values()))
        self.assertEqual(values["HOME"], "/home/agent")
        self.assertEqual(values["BASH_ENV"], "/usr/local/libexec/coursier-env.sh")
        self.assertNotIn("YALLMO_NEW_SETTING", values)
        self.assertEqual(values["YALLMO_SBX_HTTP_PROXY"], "true")
        self.assertIn("/opt/java/openjdk/lib/security/cacerts", values["JAVA_TOOL_OPTIONS"])
        self.assertEqual(values["XDG_RUNTIME_DIR"], "/run/user/1000")

    def test_workload_environment_is_a_private_prefix_filtered_snapshot(self):
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary) / "yallmo-workload.env"
            source = {"YALLMO_SBX_OPENAI_ACCESS_TOKEN": "not-a-fixed-placeholder",
                      "YALLMO_FUTURE": 'line one\nOTHER="quoted"\\$HOME',
                      "YALLMO_EMPTY": "", "GH_TOKEN": "must-not-pass", "OTHER_YALLMO_SETTING": "ignored"}
            write_workload_environment(source, target)
            self.assertEqual(target.stat().st_mode & 0o777, 0o600)
            self.assertEqual(target.read_text(),
                             'YALLMO_SBX_OPENAI_ACCESS_TOKEN="not-a-fixed-placeholder"\n'
                             'YALLMO_FUTURE="line one\nOTHER=\\"quoted\\"\\\\$HOME"\n'
                             'YALLMO_EMPTY=""\n')
            write_workload_environment({"YALLMO_NEW": "value"}, target)
            self.assertEqual(target.read_text(), 'YALLMO_NEW="value"\n')
            self.assertEqual(list(target.parent.iterdir()), [target])

    def test_workload_entrypoint_publishes_received_environment_before_opening_shell(self):
        with tempfile.TemporaryDirectory() as temporary:
            workspace = Path(temporary)
            target = workspace / "yallmo-workload.env"
            entrypoint = (SERVICE.parent / "start.sh").read_text().replace(
                "/usr/local/libexec/yallmo-user-bus.sh", "/dev/null"
            ).replace("timeout 180", "fake-timeout 180").replace(
                "/usr/bin/python3 -I /opt/yallmo-service/yallmo_service/environment.py",
                f"{shlex.quote(sys.executable)} -I {shlex.quote(str(SERVICE / 'yallmo_service/environment.py'))}"
            ).replace("/run/yallmo-service/user/yallmo-workload.env", shlex.quote(str(target)))
            script = workspace / "start.sh"
            script.write_text(entrypoint)
            timeout = workspace / "fake-timeout"
            timeout.write_text("#!/bin/sh\nexit 0\n")
            timeout.chmod(0o755)
            env = {"PATH": str(workspace) + os.pathsep + os.defpath, "WORKSPACE_DIR": str(workspace),
                   "YALLMO_FUTURE_PROVIDER": "public-placeholder", "GH_TOKEN": "do-not-forward"}
            result = subprocess.run(["/bin/bash", str(script), "-c", 'test -f "$1"', "bash", str(target)],
                                    env=env, capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(target.read_text(), 'YALLMO_FUTURE_PROVIDER="public-placeholder"\n')

    def test_proxy_userinfo_is_rejected_without_printing_it(self):
        for changes in ({"HTTPS_PROXY": "http://user:synthetic-private@proxy.example:3128"},
                        {"HTTP_PROXY": "http://proxy.example:3128\nEXTRA=value"}):
            with self.subTest(keys=list(changes)), self.assertRaises(ValueError) as failure:
                environment({**PROXIES, **changes})
            self.assertNotIn("synthetic-private", str(failure.exception))

    def test_user_manager_runs_as_agent_without_missing_pam_or_outer_logind(self):
        unit = (runtime.ASSETS / "system/user@1000.service").read_text()
        for required in ("User=agent", "Group=agent", "Delegate=yes", "DelegateSubgroup=init.scope",
                         "Environment=XDG_RUNTIME_DIR=/run/user/1000", "--user --unit=yallmo-namespace.target"):
            self.assertIn(required, unit)
        self.assertNotIn("PAMName=", unit)
        self.assertNotIn("systemd-logind", unit)
        self.assertTrue(all("DefaultDependencies=no" in path.read_text()
                            for path in (runtime.ASSETS / "system").iterdir()))

    def test_final_layout_remains_readable_with_a_restrictive_root_umask(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(runtime.os, "chown"):
            state = Path(temporary)
            previous = os.umask(0o077)
            try:
                runtime.prepare(state, Path("/checkout with spaces"), environment(PROXIES))
            finally:
                os.umask(previous)
            units = state / "user-units"
            self.assertEqual((state / "machine-id").stat().st_mode & 0o777, 0o444)
            for path in (state / "run", state / "run/systemd", state / "run/user", units):
                self.assertEqual(path.stat().st_mode & 0o777, 0o755)
            for path in (units / "yallmo-dev.env", units / "yallmo-dev.service"):
                self.assertEqual(path.stat().st_mode & 0o777, 0o644)
            self.assertEqual((state / "run/user/1000").stat().st_mode & 0o777, 0o700)
            self.assertEqual((state / "home").stat().st_mode & 0o777, 0o700)
            self.assertEqual((state / "tmp").stat().st_mode & 0o1777, 0o1777)
            self.assertFalse((state / "run/yallmo").exists())
            unit = (units / "yallmo-dev.service").read_text()
            self.assertIn("WorkingDirectory=/checkout with spaces", unit)
            self.assertIn("EnvironmentFile=/etc/systemd/user/yallmo-dev.env", unit)
            self.assertIn("EnvironmentFile=-%t/yallmo-workload.env", unit)
            launch = runtime.ASSETS / "launch.sh"
            self.assertNotIn("--dev-restart", launch.read_text())
            self.assertIn("--port 8080", launch.read_text())
            checked = subprocess.run(["bash", "-n", str(launch)], capture_output=True, timeout=5)
            self.assertEqual(checked.returncode, 0, checked.stderr)
            self.assertIn("Storage=volatile", (state / "run/systemd/journald.conf.d/yallmo.conf").read_text())
            self.assertFalse(any(path.name in {"command.sh", "ready.py", "output.py", "config.yaml"}
                                 for path in state.rglob("*")))

    def test_git_signing_requires_the_fixed_root_owned_socket_and_kit_assets(self):
        with tempfile.TemporaryDirectory() as temporary, socket.socket(socket.AF_UNIX) as agent:
            root = Path(temporary)
            path = root / "agent.sock"
            public = root / "signing.pub"
            allowed = root / "allowed_signers"
            with patch.object(runtime, "SSH_AGENT_SOCKET", path), \
                    patch.object(runtime, "GIT_SIGNING_KEY", public), \
                    patch.object(runtime, "GIT_ALLOWED_SIGNERS", allowed):
                self.assertFalse(runtime.ssh_commit_signing_available())
                public.touch()
                path.touch()
                self.assertFalse(runtime.ssh_commit_signing_available())
                path.unlink()
                agent.bind(str(path))
                # Simulate the root-owned socket without requiring root in tests.
                info = path.lstat()
                with patch.object(Path, "lstat") as lstat:
                    lstat.return_value.st_mode = info.st_mode
                    lstat.return_value.st_uid = 0
                    self.assertFalse(runtime.ssh_commit_signing_available())
                    allowed.touch()
                    self.assertTrue(runtime.ssh_commit_signing_available())
                    lstat.return_value.st_uid = 1000
                    self.assertFalse(runtime.ssh_commit_signing_available())
                alias = root / "alias.sock"
                alias.symlink_to(path)
                with patch.object(runtime, "SSH_AGENT_SOCKET", alias):
                    self.assertFalse(runtime.ssh_commit_signing_available())

    def test_git_signing_prepares_defaults_without_publishing_them(self):
        for enabled in (False, True):
            with self.subTest(enabled=enabled), tempfile.TemporaryDirectory() as temporary, \
                    patch.object(runtime.os, "chown"):
                state = Path(temporary)
                values = environment({**PROXIES, "SSH_AUTH_SOCK": "/some/outer/socket"})
                runtime.prepare(state, Path("/checkout"), values, ssh_commit_signing=enabled)
                envfile = (state / "user-units/yallmo-dev.env").read_text()
                gitconfig = state / "git-signing.gitconfig"
                self.assertNotIn("SSH_AUTH_SOCK", envfile)
                self.assertNotIn("SSH_AUTH_SOCK", values)
                self.assertFalse((state / "home/.gitconfig").exists())
                self.assertEqual((state / "run/ssh-agent.sock").is_file(), enabled)
                self.assertEqual(gitconfig.exists(), enabled)
                if enabled:
                    self.assertEqual(gitconfig.stat().st_mode & 0o777, 0o600)
                    text = gitconfig.read_text()
                    self.assertIn("format = ssh", text)
                    self.assertIn(f"signingKey = {runtime.GIT_SIGNING_KEY}", text)
                    self.assertIn(f"allowedSignersFile = {runtime.GIT_ALLOWED_SIGNERS}", text)
                    self.assertNotIn("email =", text)
                    self.assertNotIn("name =", text)

    def test_optional_namespace_bind_publishes_signing_only_on_success(self):
        for socket_present, bind_ok in ((False, False), (True, False), (True, True)):
            with self.subTest(socket_present=socket_present, bind_ok=bind_ok), \
                    tempfile.TemporaryDirectory() as temporary, socket.socket(socket.AF_UNIX) as agent, \
                    patch.object(runtime.os, "chown"):
                state = Path(temporary)
                runtime.prepare(state, Path("/checkout"), environment(PROXIES), ssh_commit_signing=True)
                source = state / "outer.sock"
                if socket_present:
                    agent.bind(str(source))
                script = (runtime.ASSETS / "namespace.sh").read_text().replace(
                    "agent_socket=/run/ssh-agent.sock", f"agent_socket={shlex.quote(str(source))}"
                )
                # Stub mounts, stopping at the private /run overlay before the rest of namespace init.
                stub = f'''mount() {{
                  if [[ "$1" == --rbind && "$2" == "$state/run" && "$3" == /run ]]; then
                    printf '%s\\n' 'Reached private /run overlay'
                    exit 0
                  fi
                  if [[ "$1" == --bind && "$2" == "${{agent_socket:-}}" && "$3" == "$state/run/ssh-agent.sock" ]]; then
                    return {0 if bind_ok else 1}
                  fi
                }}
                '''
                result = subprocess.run(["bash", "-s", "--", str(state), "/unused", "/unused"],
                                        input=stub + script, text=True, capture_output=True, timeout=5)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("Reached private /run overlay", result.stdout)
                self.assertEqual("continuing without Git signing defaults" in result.stderr, not bind_ok)
                envfile = (state / "user-units/yallmo-dev.env").read_text()
                self.assertEqual('SSH_AUTH_SOCK="/run/ssh-agent.sock"' in envfile, bind_ok)
                self.assertEqual((state / "home/.gitconfig").is_file(), bind_ok)
                self.assertEqual((state / "run/ssh-agent.sock").exists(), bind_ok)
                self.assertFalse((state / "git-signing.gitconfig").exists())

    def test_launch_resolves_sbxenv_relative_paths_before_sbt_forks(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            workspace = root / "checkout with spaces"
            workspace.mkdir()
            binary = root / "sbt"
            binary.write_text('#!/bin/sh\ncd /\nprintf "%s\\n" "$@"\n')
            binary.chmod(0o755)
            (root / "id").write_text('#!/bin/sh\nprintf "1000\\n"\n')
            (root / "id").chmod(0o755)
            launch = root / "launch.sh"
            launch.write_text((runtime.ASSETS / "launch.sh").read_text().replace("/usr/local/bin/sbt", shlex.quote(str(binary))))
            env = {"PATH": str(root) + os.pathsep + os.defpath}
            run = subprocess.run(["/bin/bash", "--noprofile", "--norc", str(launch), "run"],
                                 cwd=workspace, env=env, capture_output=True, text=True, timeout=5)
            self.assertEqual(run.returncode, 0, run.stderr)
            options = run.stdout.splitlines()
            self.assertEqual(options[:2], ["--server", "-no-server"])
            self.assertEqual(shlex.split(options[2]), ["server/run", "--storage", str(workspace / "yallmo-storage"),
                                                      "--config", str(workspace / "yallmo.yaml"), "--workspace", str(workspace),
                                                      "--port", "8080"])

    def test_start_aborts_before_backend_or_probe_when_bundle_fails(self):
        with tempfile.TemporaryDirectory() as temporary:
            service = Path(temporary)
            launch = service / "assets/start.sh"
            launch.parent.mkdir()
            launch.write_text((runtime.ASSETS / "start.sh").read_text())
            (service / "output.py").write_text("import sys\nprint(sys.argv[1])\nsys.exit(42)\n")
            (service / "ready.py").write_text("print('probe started')\n")
            result = subprocess.run(["/bin/bash", str(launch)], env={"NOTIFY_SOCKET": "/unused"},
                                    capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 42, result.stderr)
            self.assertEqual(result.stdout, "bundle\n")

    def test_build_context_includes_all_reviewable_assets_but_no_trial_runners(self):
        rules = (SERVICE.parent / ".dockerignore").read_text().splitlines()
        package = SERVICE / "yallmo_service"
        for path in [*package.glob("*.py"), *[p for p in runtime.ASSETS.rglob("*") if p.is_file()]]:
            self.assertIn("!" + str(path.relative_to(SERVICE.parent)), rules)
        for name in ("integration.py", "probe.py", "post.py"):
            self.assertFalse((package / name).exists())
        self.assertNotIn("YALLMO_SERVICE_PORT", (SERVICE.parent / "kit.yaml").read_text())

    def test_unit_specifiers_are_escaped_and_unsupported_paths_rejected(self):
        self.assertEqual(runtime.unit_path("/checkout % name"), "/checkout %% name")
        for path in ('/checkout "name"', "/checkout\nname", " /checkout", "/checkout\\name"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                runtime.unit_path(path)

    def listener_result(self, group, socket_target):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "net").mkdir()
            (root / "net/tcp").write_text("header\n0: 00000000:1F90 00000000:0000 0A 0 0 0 1000 0 123\n")
            (root / "42/fd").mkdir(parents=True)
            (root / "42/cgroup").write_text(group)
            (root / "42/fd/7").symlink_to(socket_target)
            def proc_path(value):
                value = str(value)
                return root if value == "/proc" else root / value.removeprefix("/proc/")
            with patch.object(ready, "Path", side_effect=proc_path):
                return ready.owns_listener()

    def test_listener_accepts_only_the_expected_user_unit_and_socket(self):
        group = "0::/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service\n"
        self.assertTrue(self.listener_result(group, "socket:[123]"))
        self.assertFalse(self.listener_result(group.replace("yallmo-dev", "other"), "socket:[123]"))
        self.assertFalse(self.listener_result(group, "socket:[999]"))
        self.assertFalse(self.listener_result(group.replace("user@1000.service/", ""), "socket:[123]"))

    def test_readiness_notifies_only_after_owned_listener_returns_http_200(self):
        opener = MagicMock()
        failed = MagicMock()
        failed.__enter__.return_value.status = 503
        healthy = MagicMock()
        healthy.__enter__.return_value.status = 200
        opener.open.side_effect = [failed, healthy]
        with patch.object(ready.os, "geteuid", return_value=1000), \
                patch.dict(os.environ, {"NOTIFY_SOCKET": "/unused"}), \
                patch.object(ready, "owns_listener", side_effect=[False, True, True]) as owned, \
                patch.object(ready.urllib.request, "build_opener", return_value=opener), \
                patch.object(ready.time, "sleep"), \
                patch.object(ready.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as notify:
            self.assertEqual(ready.main(), 0)
        self.assertEqual(owned.call_count, 3)
        self.assertEqual(opener.open.call_count, 2)
        notify.assert_called_once_with(["/usr/bin/systemd-notify", "--ready"])


if __name__ == "__main__":
    unittest.main()
