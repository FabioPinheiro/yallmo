"""Offline MCPFS mixin contracts; real build/FUSE acceptance is documented separately."""
from pathlib import Path
import re
import subprocess
import unittest

try:
    import yaml
except ModuleNotFoundError:
    yaml = None

ROOT = Path(__file__).resolve().parents[2]
KIT = ROOT / "docker/yallmo-sandbox/kit-mcpfs"


class McpfsKitTests(unittest.TestCase):
    def test_revision_is_a_full_commit_and_consistent_across_inputs(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        revision = re.search(r"^ARG MCPFS_REVISION=([0-9a-f]{40})$", dockerfile, re.M).group(1)
        self.assertIn(f"default: {revision}", (KIT / "kit.yaml").read_text())
        self.assertIn(f"mcpfs_revision: {revision}", (KIT / "README.md").read_text())
        # Execute the actual validation expression with good and bad inputs.
        guard = next(line.removeprefix("RUN ").removesuffix(" \\")
                     for line in dockerfile.splitlines() if line.startswith('RUN [[ "$MCPFS_REVISION"'))
        for value in (revision, "main", "v1.0", "a" * 39, "a" * 41, "A" * 40, "$(touch /tmp/nope)"):
            with self.subTest(value=value):
                result = subprocess.run(["bash", "-c", guard], env={"MCPFS_REVISION": value},
                                        capture_output=True, timeout=5)
                self.assertEqual(result.returncode == 0, value == revision)
        self.assertIn('test "$(git rev-parse HEAD)" = "$MCPFS_REVISION"', dockerfile)
        self.assertIn("cargo build --workspace --locked --release", dockerfile)
        self.assertIn("cargo test --workspace --locked --release", dockerfile)

    def test_runtime_overlay_excludes_build_toolchain_and_launch_configuration(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        runtime = dockerfile.split("AS mcpfs-runtime\n", 1)[1].split("FROM mcpfs-runtime AS mcpfs-build", 1)[0]
        for package in ("bash", "ca-certificates", "fuse3", "libssl3t64", "libgcc-s1"):
            self.assertIn(package, runtime)
        self.assertNotIn("build-essential", runtime)
        self.assertNotIn("libssl-dev", runtime)
        self.assertIn("FROM rust:1.95.0-slim-bookworm AS mcpfs-rust", dockerfile)
        final = dockerfile.split("FROM scratch\n", 1)[1]
        self.assertNotRegex(final, r"(?m)^(ENV|USER|ENTRYPOINT|CMD|VOLUME|EXPOSE|LABEL) ")
        self.assertIn("COPY --from=mcpfs-runtime /out/ /", final)
        self.assertIn("COPY --from=mcpfs-build /artifacts/ /", final)
        self.assertNotIn("/usr/local/cargo", final)
        self.assertNotIn("/usr/local/rustup", final)
        self.assertIn("COPY --from=mcpfs-check", final)

    def test_runtime_export_preserves_helper_and_generated_certificates(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        self.assertIn('cp -a "$file" "/out$parent/"', dockerfile)
        self.assertIn("cp -a /etc/ssl/certs/. /out/etc/ssl/certs/", dockerfile)
        self.assertIn("/etc/passwd|/etc/group|/etc/shadow|/etc/gshadow|/var/lib/dpkg/*|/var/lib/apt/*", dockerfile)
        self.assertIn("/out/usr/share/mcpfs/packages.tsv", dockerfile)
        self.assertIn("stat -c '%u:%a' /out/usr/bin/fusermount3", dockerfile)
        self.assertIn("'0:4755'", dockerfile)
        self.assertNotIn("user_allow_other", dockerfile)
        # Syntax-check the complete export script, not individual fragments.
        script = dockerfile.split("RUN <<'EXPORT_RUNTIME'\n", 1)[1].split("\nEXPORT_RUNTIME", 1)[0]
        result = subprocess.run(["bash", "-n"], input=script, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_generated_mtab_symlink_is_exported_and_resolves_live_mounts(self):
        import tempfile
        dockerfile = (KIT / "kit.dockerfile").read_text()
        command = next(line for line in dockerfile.splitlines()
                       if line.startswith("ln -sfn /proc/self/mounts /out/etc/mtab"))
        with tempfile.TemporaryDirectory() as temporary:
            etc = Path(temporary) / "etc"
            etc.mkdir()
            result = subprocess.run(["bash", "-ec", command.replace("/out/etc", str(etc))],
                                    text=True, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            mtab = etc / "mtab"
            self.assertEqual(str(mtab.readlink()), "/proc/self/mounts")
            self.assertIn(" / ", mtab.read_text())
        self.assertIn('test "$(readlink /etc/mtab)" = /proc/self/mounts', dockerfile)
        self.assertIn("test -r /etc/mtab", dockerfile)

    def test_validation_uses_clean_workload_and_non_root_cli_checks(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        check = dockerfile.split("FROM ${YALLMO_IMAGE} AS mcpfs-check\n", 1)[1].split("FROM scratch", 1)[0]
        self.assertIn('ldd "$tool"', check)
        self.assertIn("not found", check)
        agent = check.split("USER agent\n", 1)[1]
        for command in ("mcpfs --help", "mcpfs-fusefs --help", "mcpfs-virtiofs --help", "fusermount3 --version"):
            self.assertIn(command, agent)
        self.assertNotIn(" mount ", agent)

    def test_build_context_is_public_and_minimal(self):
        lines = (KIT / ".dockerignore").read_text().splitlines()
        self.assertEqual(lines, ["**", "!kit.yaml", "!kit.dockerfile", "!mcpfs-metals"])

    @unittest.skipUnless(yaml, "PyYAML required for descriptor checks")
    def test_descriptor_has_no_privilege_fallback_or_implicit_connections(self):
        kit = yaml.safe_load((KIT / "kit.yaml").read_text())
        self.assertEqual(kit["schemaVersion"], "3")
        self.assertEqual(kit["kind"], "mixin")
        self.assertEqual(kit["dockerfile"], "./kit.dockerfile")
        self.assertEqual(kit["args"]["image"]["buildArg"], "YALLMO_IMAGE")
        self.assertEqual(kit["args"]["mcpfs_revision"]["buildArg"], "MCPFS_REVISION")
        # SBX v0.56.0 cannot resolve fuse@1; the user disabled the declaration.
        # If re-enabled on a supporting runtime, never substitute blanket privilege.
        caps = kit.get("capabilities", [])
        self.assertLessEqual(len(caps), 1)
        for cap in caps:
            self.assertEqual(cap["type"], "com.docker.sandbox/fuse@1")
            self.assertNotIn("config", cap)
            self.assertNotIn("optional", cap)
        self.assertNotIn("env", kit)


class MetalsMountTests(unittest.TestCase):
    def setUp(self):
        import os
        import tempfile
        self.temp = tempfile.TemporaryDirectory(prefix="metals-mount-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.workspace = self.root / "Scala project"
        self.mountpoint = self.root / "Metals mount"
        self.workspace.mkdir()
        self.mountpoint.mkdir()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.trace = self.root / "arguments"
        for name, body in {
            "metals-mcp": "exit 99",
            "mcpfs-fusefs": 'printf "%s\\0" "$@" > "$TRACE"',
        }.items():
            executable = self.bin / name
            executable.write_text("#!/bin/bash\n" + body + "\n")
            executable.chmod(0o755)
        self.env = {**os.environ, "PATH": str(self.bin) + ":" + os.environ["PATH"],
                    "TRACE": str(self.trace)}
        self.env.pop("BASH_ENV", None)
        self.mtab = self.root / "mtab"
        self.mtab.symlink_to("/proc/self/mounts")
        self.helper = self.root / "mcpfs-metals"
        self.helper.write_text((KIT / "mcpfs-metals").read_text()
                               .replace("/etc/mtab", str(self.mtab)))

    def run_helper(self, *args):
        return subprocess.run(["bash", str(self.helper), *map(str, args)],
                              env=self.env, text=True, capture_output=True, timeout=5)

    def test_stdio_mount_preserves_spaced_paths_and_does_not_launch_metals_separately(self):
        result = self.run_helper(self.workspace, self.mountpoint)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.trace.read_bytes().decode().split("\0")[:-1],
                         ["mount", "stdio://", str(self.mountpoint), "--", "metals-mcp",
                          "--workspace", str(self.workspace), "--transport", "stdio"])

    def test_help_requires_no_metals_install_and_no_mount(self):
        (self.bin / "metals-mcp").unlink()
        result = self.run_helper("--help")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Usage:", result.stdout)
        self.assertFalse(self.trace.exists())

    def test_invalid_missing_nested_nonempty_and_already_mounted_paths_are_rejected(self):
        nested = self.workspace / "mount"
        nested.mkdir()
        file = self.root / "not-directory"
        file.touch()
        (self.mountpoint / ".hidden").touch()
        cases = [(), (self.workspace,), (self.root / "missing", self.mountpoint),
                 (file, self.mountpoint), (self.workspace, nested),
                 (nested, self.workspace), (self.workspace, self.workspace),
                 ("/", self.mountpoint), (self.workspace, self.mountpoint)]
        for args in cases:
            with self.subTest(args=args):
                self.assertNotEqual(self.run_helper(*args).returncode, 0)
                self.assertFalse(self.trace.exists())
        (self.mountpoint / ".hidden").unlink()
        command = self.bin / "mountpoint"
        command.write_text("#!/bin/sh\nexit 0\n")
        command.chmod(0o755)
        result = self.run_helper(self.workspace, self.mountpoint)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("already mounted", result.stderr)
        self.assertFalse(self.trace.exists())

    def test_missing_mtab_fails_before_mount_and_help_remains_available(self):
        self.mtab.unlink()
        result = self.run_helper(self.workspace, self.mountpoint)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("fusermount3 cannot safely unmount", result.stderr)
        self.assertFalse(self.trace.exists())
        self.assertEqual(self.run_helper("--help").returncode, 0)

    def test_smoke_preflight_refuses_missing_mtab_before_starting_any_server(self):
        smoke = self.root / "smoke.sh"
        smoke.write_text((ROOT / "docker/tests/smoke_metals_mcpfs.sh").read_text()
                         .replace("/etc/mtab", str(self.root / "missing-mtab")))
        helper = self.bin / "mcpfs-metals"
        helper.write_text('#!/bin/sh\necho unexpected-server > "$TRACE"\n')
        helper.chmod(0o755)
        result = subprocess.run(["bash", str(smoke)], env=self.env,
                                text=True, capture_output=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing/unreadable", result.stderr)
        self.assertFalse(self.trace.exists())

    def test_missing_metals_reports_actionable_error(self):
        (self.bin / "metals-mcp").unlink()
        # Avoid any host installation masking a missing command in this fixture.
        self.env["PATH"] = str(self.bin)
        result = subprocess.run(["/bin/bash", str(KIT / "mcpfs-metals"),
                                 str(self.workspace), str(self.mountpoint)],
                                env=self.env, text=True, capture_output=True, timeout=5)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing required command: metals-mcp", result.stderr)
        self.assertFalse(self.trace.exists())

    def test_workload_provisions_standalone_launcher_with_cache_safe_wrapper(self):
        workload = ROOT / "docker/yallmo-sandbox/kit-yallmo"
        dockerfile = (workload / "kit.dockerfile").read_text()
        self.assertIn("--jvm system metals bloop metals-mcp", dockerfile)
        self.assertIn("COPY --chmod=755 metals-mcp /usr/local/bin/metals-mcp", dockerfile)
        self.assertIn("RUN metals-mcp --help", dockerfile.split("USER agent\n", 1)[1])
        wrapper = (workload / "metals-mcp").read_text()
        self.assertIn("source /usr/local/libexec/coursier-env.sh || exit 1", wrapper)
        self.assertIn('exec /usr/share/coursier/bin/metals-mcp "$@"', wrapper)
        result = subprocess.run(["bash", "-n"], input=wrapper, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == "__main__":
    unittest.main()
