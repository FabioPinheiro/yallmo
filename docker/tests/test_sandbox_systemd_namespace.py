"""Production namespace contracts. No init or real cgroup mutations."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "docker/yallmo-sandbox/kit-yallmo/service"))
from yallmo_service import namespace as linux, runtime


class NamespaceTests(unittest.TestCase):
    def test_cgroup_path_is_relative_to_the_cgroup_v2_mount(self):
        with patch.object(Path, "read_text", return_value="0::/docker/own/exec\n"):
            self.assertEqual(linux.current_cgroup(), Path("/sys/fs/cgroup/docker/own/exec"))

    def test_cgroup_path_traversal_and_non_unified_layout_are_rejected(self):
        for value in ("0::/../other\n", "1:memory:/own\n"):
            with self.subTest(value=value), patch.object(Path, "read_text", return_value=value):
                with self.assertRaises(RuntimeError):
                    linux.current_cgroup()

    def test_command_moves_only_its_child_and_passes_paths_as_arguments(self):
        paths = [Path(p) for p in ("/tmp/private", "/sys/fs/cgroup/own/app", "/sockets with spaces")]
        args = linux.command(*paths)
        self.assertIn('printf "%s" "$$" > "$1/cgroup.procs"; shift; exec "$@"', args)
        for required in ("/usr/bin/unshare", "--mount", "--pid", "--cgroup", "--uts", "--ipc",
                         "--fork", "--kill-child=SIGKILL", "--mount-proc"):
            self.assertIn(required, args)
        for forbidden in ("docker", "sudo", "--user", "--map-root-user", "--net"):
            self.assertNotIn(forbidden, args)
        self.assertEqual(args[-3:], [str(p) for p in paths])

    def test_final_mount_script_is_valid_and_restricts_shared_state(self):
        script = (runtime.ASSETS / "namespace.sh").read_text()
        checked = subprocess.run(["bash", "-n"], input=script, text=True, capture_output=True, timeout=5)
        self.assertEqual(checked.returncode, 0, checked.stderr)
        self.assertNotIn("mount --rbind / /", script)
        self.assertLess(script.index("mount --make-rprivate /"), script.index('mount --bind "$state" "$state"'))
        self.assertLess(script.index("mount --bind /var/cache/coursier/1000"),
                        script.index("mount -o remount,bind,ro /\n"))
        self.assertIn("agent_socket=/run/ssh-agent.sock", script)
        socket_mount = 'mount --bind "$agent_socket" "$state/run/ssh-agent.sock"'
        self.assertIn(socket_mount, script)
        self.assertLess(script.index(socket_mount), script.index('mount --rbind "$state/run" /run'))
        for required in ('mount --rbind "$state/run" /run', 'mount --bind "$cgroup" /sys/fs/cgroup',
                         'mount --bind "$state/units" /etc/systemd/system',
                         'mount --bind "$state/console.log" /dev/console',
                         "mount -o remount,bind,ro /etc/machine-id",
                         'mount --rbind "$state/home" /home/agent', "--unit=yallmo-namespace.target"):
            self.assertIn(required, script)
        for forbidden in ("mount --bind /proc/self/fd/2", "--make-rshared", "cgroup.subtree_control", "chown"):
            self.assertNotIn(forbidden, script)
        self.assertLess(script.index('mount --bind "$state/console.log" /dev/console'),
                        script.index('mount --bind "$state/tmp" /tmp'))

    @unittest.skipUnless(sys.platform == "linux", "requires Linux namespaces")
    def test_private_readonly_root_allows_nested_user_namespaces(self):
        # Test the real root mount sequence in an unprivileged, disposable mount
        # namespace. Stop before service-specific paths, cgroups or init setup.
        if not all(shutil.which(tool) for tool in ("unshare", "mount")):
            self.skipTest("requires unshare and mount")
        command = ["unshare", "--user", "--map-root-user", "--mount", "--"]
        nested = ["unshare", "--user", "--map-root-user", "true"]
        baseline = subprocess.run(command + nested, capture_output=True, text=True, timeout=5)
        if baseline.returncode:
            self.skipTest(f"nested user namespaces unavailable: {baseline.stderr.strip()}")
        script = (runtime.ASSETS / "namespace.sh").read_text()
        prefix = script[:script.index('mount --bind "$shared"')]
        check = prefix.replace('/var/cache/coursier/1000', '"$state/cache"') + '''
awk '$5 == "/" && $6 ~ /^ro(,|$)/ { ro=1 } END { exit !ro }' /proc/self/mountinfo
touch "$state/writable" "$state/cache/writable"
exec unshare --user --map-root-user true
'''
        with tempfile.TemporaryDirectory() as state:
            (Path(state) / "cache").mkdir()
            result = subprocess.run(command + ["bash", "-s", "--", state, "unused", "unused"],
                                    input=check, capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_namespace_control_uses_pinned_handles_and_target_root(self):
        process = MagicMock()
        process.poll.return_value = None
        manager = linux.Namespace(process)
        manager.fds = [10, 11, 12, 13]
        with patch.object(linux.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "", "")) as run:
            manager.run("/usr/bin/systemctl", "--no-block", "exit")
        args = run.call_args.args[0]
        for expected in ("--mount=/proc/self/fd/10", "--pid=/proc/self/fd/11",
                         "--cgroup=/proc/self/fd/12", "--root=/proc/self/fd/13", "--wdns=/"):
            self.assertIn(expected, args)
        self.assertNotIn("--target", args)
        self.assertEqual(run.call_args.kwargs["env"], linux.ENV)
        self.assertEqual(run.call_args.kwargs["pass_fds"], manager.fds)

    def test_namespace_stop_closes_handles_even_after_a_failed_exit(self):
        for code in (0, 1):
            with self.subTest(code=code):
                process = MagicMock()
                process.poll.return_value = code
                process.returncode = code
                manager = linux.Namespace(process)
                manager.fds = [10, 11, 12, 13]
                with patch.object(linux.os, "close") as close:
                    if code:
                        with self.assertRaises(RuntimeError):
                            manager.stop()
                    else:
                        manager.stop()
                self.assertEqual([call.args[0] for call in close.call_args_list], [10, 11, 12, 13])
                self.assertEqual(manager.fds, [])

    def test_console_diagnostics_are_bounded_and_optional(self):
        with tempfile.TemporaryDirectory() as temporary:
            state = Path(temporary)
            self.assertEqual(linux.console_tail(state), "")
            (state / "console.log").write_text("old line\n" * 10000 + "last diagnostic\n")
            evidence = linux.console_tail(state)
            self.assertLessEqual(len(evidence.splitlines()), 36)
            self.assertLessEqual(len(evidence), 32800)
            self.assertIn("last diagnostic", evidence)

    def test_cgroup_cleanup_never_walks_an_ancestor(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            child = root / "private"
            child.mkdir()
            (root / "sibling").mkdir()
            # Simulate the kernel-owned control files: no ordinary files can be
            # removed by cgroup rmdir, so use mocks for those reads/writes only.
            with patch.object(Path, "read_text", return_value="populated 0\n"):
                linux.cleanup_cgroup(child)
            self.assertTrue((root / "sibling").is_dir())
            self.assertFalse(child.exists())


if __name__ == "__main__":
    unittest.main()
