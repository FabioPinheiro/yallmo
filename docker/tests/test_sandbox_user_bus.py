"""Fresh-shell native systemctl setup; no root, systemd boot, or app start required."""
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
KIT = ROOT / "docker/yallmo-sandbox/kit-yallmo"
HELPER = KIT / "service/user-bus.sh"


class UserBusShellTests(unittest.TestCase):
    def run_shell(self, uid="1000", inside=False, shell="bash"):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            marker = root / "namespace-systemd"
            if inside:
                marker.mkdir()
            binaries = root / "bin"
            binaries.mkdir()
            (binaries / "id").write_text(f"#!/bin/sh\nprintf '%s\\n' {uid}\n")
            (binaries / "id").chmod(0o755)
            helper = root / "user-bus.sh"
            helper.write_text(HELPER.read_text().replace("/run/systemd/system", str(marker)))
            toolchain = root / "coursier-env.sh"
            toolchain.write_text("export WORKLOAD_TOOLCHAIN_READY=yes\n")
            wrapper = root / "bash-env.sh"
            wrapper.write_text((KIT / "service/bash-env.sh").read_text()
                               .replace("/usr/local/libexec/coursier-env.sh", shlex.quote(str(toolchain)))
                               .replace("/usr/local/libexec/yallmo-user-bus.sh", shlex.quote(str(helper))))
            env = {"HOME": temporary, "PATH": str(binaries) + os.pathsep + os.defpath,
                   "BASH_ENV": str(wrapper), "ZDOTDIR": temporary,
                   "DBUS_SESSION_BUS_ADDRESS": "unix:path=/original/bus", "XDG_RUNTIME_DIR": "/original/runtime"}
            # Simulate the installed global zshenv hook without changing this image.
            (root / ".zshenv").write_text(". " + shlex.quote(str(helper)) + "\n")
            command = 'printf "%s\\n" "$DBUS_SESSION_BUS_ADDRESS" "${XDG_RUNTIME_DIR-unset}"; command -v systemctl; printf "%s\\n" "${WORKLOAD_TOOLCHAIN_READY-unset}"'
            run = subprocess.run([shutil.which(shell), "-c", command], env=env,
                                 capture_output=True, text=True, timeout=5)
            self.assertEqual(run.returncode, 0, run.stderr)
            return run.stdout.splitlines()

    def test_fresh_bash_has_native_bus_settings_without_manual_exports(self):
        values = self.run_shell()
        self.assertEqual(values[3], "yes")
        self.assertEqual(values[:2], ["unix:path=/run/yallmo-service/user/bus", "unset"])
        self.assertEqual(Path(values[2]).resolve(), Path(shutil.which("systemctl")).resolve())

    @unittest.skipUnless(shutil.which("zsh"), "Zsh not installed")
    def test_fresh_zsh_has_native_bus_settings_without_manual_exports(self):
        values = self.run_shell(shell="zsh")
        self.assertEqual(values[:2], ["unix:path=/run/yallmo-service/user/bus", "unset"])
        self.assertEqual(Path(values[2]).resolve(), Path(shutil.which("systemctl")).resolve())

    def test_root_and_other_users_keep_their_own_environment(self):
        for uid in ("0", "1001"):
            with self.subTest(uid=uid):
                self.assertEqual(self.run_shell(uid=uid)[:2], ["unix:path=/original/bus", "/original/runtime"])

    def test_app_inside_the_namespace_keeps_its_runtime_settings(self):
        self.assertEqual(self.run_shell(inside=True)[:2], ["unix:path=/original/bus", "/original/runtime"])

    def test_workload_composition_preserves_toolchain_failure(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            toolchain, bus, wrapper, marker = (root / name for name in ("toolchain", "bus", "wrapper", "marker"))
            toolchain.write_text("return 7\n")
            bus.write_text("touch " + shlex.quote(str(marker)) + "\n")
            wrapper.write_text((KIT / "service/bash-env.sh").read_text()
                               .replace("/usr/local/libexec/coursier-env.sh", shlex.quote(str(toolchain)))
                               .replace("/usr/local/libexec/yallmo-user-bus.sh", shlex.quote(str(bus))))
            run = subprocess.run(["/bin/bash", "--noprofile", "--norc", "-c", ". " + shlex.quote(str(wrapper))],
                                 env={"PATH": os.defpath}, capture_output=True, timeout=5)
            self.assertEqual(run.returncode, 7)
            self.assertFalse(marker.exists())

    def test_setup_is_installed_for_login_interactive_and_noninteractive_shells(self):
        image = (KIT / "kit.dockerfile").read_text()
        for path in ("/etc/profile.d/yallmo-user-bus.sh", "/etc/bash.bashrc"):
            self.assertIn(path, image)
        self.assertIn("BASH_ENV=/opt/yallmo-service/bash-env.sh", image)
        self.assertNotIn(">> /usr/local/libexec/coursier-env.sh", image)
        wrapper = (KIT / "service/bash-env.sh").read_text()
        self.assertIn(". /usr/local/libexec/coursier-env.sh || return", wrapper)
        self.assertIn(". /usr/local/libexec/yallmo-user-bus.sh", wrapper)
        zsh = (ROOT / "docker/yallmo-sandbox/kit-zsh/kit.dockerfile").read_text()
        self.assertIn("if [ -r /usr/local/libexec/yallmo-user-bus.sh ]", zsh)
        self.assertIn(">> /out/etc/zsh/zshenv", zsh)
        self.assertNotIn("/usr/local/bin/yallmo-service", image)
        self.assertFalse((KIT / "service/control.py").exists())
        self.assertFalse((KIT / "service/yallmo_service/control.py").exists())
        rules = (KIT / ".dockerignore").read_text().splitlines()
        self.assertIn("!service/boot.py", rules)
        self.assertIn("!service/bash-env.sh", rules)
        self.assertIn("!service/user-bus.sh", rules)


if __name__ == "__main__":
    unittest.main()
