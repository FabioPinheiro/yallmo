"""Final app environment, installed layout, and unit-owned HTTP readiness."""
import os
import shlex
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

ROOT = Path(__file__).resolve().parents[2]
SERVICE = ROOT / "docker/yallmo-sandbox/kit-yallmo/service"
sys.path.insert(0, str(SERVICE))
from yallmo_service import ready, runtime
from yallmo_service.environment import environment

PROXIES = {"HTTP_PROXY": "http://proxy.example:3128", "HTTPS_PROXY": "http://proxy.example:3128"}


class AppRuntimeTests(unittest.TestCase):
    def test_environment_is_allowlisted_with_public_sentinels_only(self):
        values = environment({**PROXIES, "OPENAI_API_KEY": "synthetic-private", "GH_TOKEN": "synthetic-private",
                              "JAVA_TOOL_OPTIONS": "synthetic-private", "SSH_AUTH_SOCK": "synthetic-private"})
        self.assertNotIn("synthetic-private", " ".join(values.values()))
        self.assertEqual(values["HOME"], "/home/agent")
        self.assertEqual(values["BASH_ENV"], "/usr/local/libexec/coursier-env.sh")
        self.assertEqual(values["YALLMO_SBX_OPENAI_ACCESS_TOKEN"], "oai-oat01-proxy-managed")
        self.assertIn("/opt/java/openjdk/lib/security/cacerts", values["JAVA_TOOL_OPTIONS"])
        self.assertEqual(values["XDG_RUNTIME_DIR"], "/run/user/1000")

    def test_credentials_and_proxy_userinfo_are_rejected_without_printing_them(self):
        for changes in ({"YALLMO_SBX_OPENAI_ACCESS_TOKEN": "synthetic-private"},
                        {"HTTPS_PROXY": "http://user:synthetic-private@proxy.example:3128"},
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
            launch = runtime.ASSETS / "launch.sh"
            self.assertNotIn("--dev-restart", launch.read_text())
            self.assertIn("--port 8080", launch.read_text())
            checked = subprocess.run(["bash", "-n", str(launch)], capture_output=True, timeout=5)
            self.assertEqual(checked.returncode, 0, checked.stderr)
            self.assertIn("Storage=volatile", (state / "run/systemd/journald.conf.d/yallmo.conf").read_text())
            self.assertFalse(any(path.name in {"command.sh", "ready.py", "output.py", "config.yaml"}
                                 for path in state.rglob("*")))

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
            env = {"PATH": str(root) + os.pathsep + os.defpath,
                   "YALLMO_SBX_OPENAI_ACCESS_TOKEN": "oai-oat01-proxy-managed",
                   "YALLMO_SBX_OPENAI_REFRESH_TOKEN": "oai-ort01-proxy-managed"}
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
