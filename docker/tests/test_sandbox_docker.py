"""SBX-managed Docker mixin contracts. No real Docker, root, registries or credentials."""
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest

try:
    import yaml
except ModuleNotFoundError:
    yaml = None

ROOT = Path(__file__).resolve().parents[2]
KIT = ROOT / "docker/yallmo-sandbox/kit-docker"
PACKAGES = {"docker-ce", "docker-ce-cli", "containerd.io", "docker-buildx-plugin", "docker-compose-plugin"}


def executable(path, body):
    path.write_text(f"#!{sys.executable}\n" + body)
    path.chmod(0o755)


class DockerKitTests(unittest.TestCase):
    def test_overlay_sets_only_additive_startup_label_not_workload_launch_settings(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        final = dockerfile.split("FROM scratch\n", 1)[1]
        self.assertIn('LABEL com.docker.sandboxes.start-docker="true"', final)
        self.assertNotRegex(final, r"(?m)^(USER|ENV|ENTRYPOINT|CMD|VOLUME|EXPOSE) ")
        self.assertIn("COPY --from=docker-build /out/ /", final)
        self.assertIn("COPY --from=docker-check", final)
        self.assertNotIn("modprobe", dockerfile)
        for obsolete in ("docker-service", "install.py", "versions.json"):
            self.assertFalse((KIT / obsolete).exists())
            self.assertNotIn(obsolete, dockerfile)

    def test_export_is_checked_against_a_fresh_matching_workload_as_agent(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        check = dockerfile.split("FROM ${YALLMO_IMAGE} AS docker-check\n", 1)[1].split("FROM scratch", 1)[0]
        self.assertIn("COPY --from=docker-build /out/ /", check)
        self.assertIn("dockerd --validate --config-file=/etc/docker/daemon.json", check)
        for command in ("/usr/sbin/iptables --version", "containerd-shim-runc-v2 -v", "runc --version",
                        "/usr/libexec/docker/docker-init --version"):
            self.assertIn(command, check)
        agent_check = check.split("USER agent\n", 1)[1]
        self.assertIn("/usr/bin/docker buildx version", agent_check)
        self.assertIn("/usr/bin/docker compose version", agent_check)
        self.assertIn("docker-sandbox-check --help", agent_check)
        self.assertIn("already supplies Docker or daemon.json", dockerfile)

    def test_generated_files_and_group_configuration_are_explicit(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        self.assertIn("cp -a /etc/ssl/certs/. /out/etc/ssl/certs/", dockerfile)
        self.assertIn('ln -sf xtables-nft-multi', dockerfile)
        self.assertIn("COPY daemon.json /out/etc/docker/daemon.json", dockerfile)
        self.assertEqual(json.loads((KIT / "daemon.json").read_text()), {"group": "agent", "log-driver": "local"})

    def test_build_context_admits_only_public_inputs(self):
        lines = (KIT / ".dockerignore").read_text().splitlines()
        self.assertEqual(lines[0], "**")
        self.assertEqual({line[1:] for line in lines if line.startswith("!")},
                         {"kit.yaml", "kit.dockerfile", "docker-sandbox-check", "daemon.json"})

    @unittest.skipUnless(yaml, "PyYAML required for descriptor checks")
    def test_runtime_owns_startup_and_storage_with_upstream_compatibility_pattern(self):
        kit = yaml.safe_load((KIT / "kit.yaml").read_text())
        self.assertEqual(kit["schemaVersion"], "3")
        self.assertEqual(kit["kind"], "mixin")
        self.assertEqual(kit["args"]["image"]["buildArg"], "YALLMO_IMAGE")
        caps = {cap["type"].split("/")[-1]: cap for cap in kit["capabilities"]}
        self.assertEqual(set(caps), {"dockerd@1", "privileged@1", "long-running@1", "network-policy@1", "lifecycle@1"})
        self.assertIs(caps["dockerd@1"]["optional"], True)
        self.assertNotIn("config", caps["dockerd@1"])  # default autoStart=true
        self.assertNotIn("optional", caps["privileged@1"])
        self.assertNotIn("config", caps["privileged@1"])
        self.assertNotIn("volume@1", caps)
        self.assertNotIn("host-mount@1", caps)
        hook, = caps["lifecycle@1"]["config"]["startup"]
        self.assertEqual(hook["command"], ["/usr/local/bin/docker-sandbox-check"])
        self.assertEqual(hook["user"], "agent")
        self.assertIs(hook["background"], False)
        self.assertNotIn("env", hook)
        allowed = caps["network-policy@1"]["config"]["runtime"]["allow"]
        self.assertIn("registry-1.docker.io:443", allowed)
        self.assertTrue(all(host.endswith(":443") and "*" not in host for host in allowed))

    def test_helper_has_no_daemon_lifecycle_or_permission_mutation(self):
        script = (KIT / "docker-sandbox-check").read_text()
        result = subprocess.run(["bash", "-n", str(KIT / "docker-sandbox-check")], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotRegex(script, r"(?m)^\s*(dockerd|chgrp|chmod|kill|nohup)\s")
        self.assertNotIn("tcp://", script)
        self.assertNotIn("/home/agent/.local", script)


class PackageInstallationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="docker-apt-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.apt = self.root / "apt"
        (self.apt / "sources.list.d").mkdir(parents=True)
        self.release = self.root / "os-release"
        self.release.write_text('ID=ubuntu\nVERSION_CODENAME="noble"\n')
        self.trace = self.root / "trace.jsonl"
        self.env = {**os.environ, "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
                    "TEST_TRACE": str(self.trace), "TEST_APT": str(self.apt), "TEST_ARCH": "arm64"}
        executable(self.bin / "dpkg", 'import os\nprint(os.environ["TEST_ARCH"])\n')
        executable(self.bin / "dpkg-query", 'print("synthetic-package\\t1")\n')
        executable(self.bin / "curl", '''import os,sys
from pathlib import Path
Path(sys.argv[sys.argv.index("-o")+1]).write_text("synthetic signing key")
''')
        executable(self.bin / "apt-get", '''import json,os,sys
from pathlib import Path
with open(os.environ["TEST_TRACE"],"a") as trace:trace.write(json.dumps(sys.argv[1:])+"\\n")
if os.environ.get("FAIL_DOCKER_UPDATE") and sys.argv[1:]==["update"] and (Path(os.environ["TEST_APT"])/"sources.list.d/docker.list").exists():sys.exit(100)
''')

    def install(self):
        dockerfile = (KIT / "kit.dockerfile").read_text()
        script = dockerfile.split("RUN <<'INSTALL_DOCKER'\n", 1)[1].split("\nINSTALL_DOCKER", 1)[0]
        script = script.replace("/etc/os-release", shlex.quote(str(self.release)))
        script = script.replace("/etc/apt", str(self.apt))
        script = script.replace("/tmp/packages-before", str(self.root / "before"))
        return subprocess.run(["bash", "-e", "-o", "pipefail", "-c", script], env=self.env,
                              capture_output=True, text=True, timeout=5)

    def test_signed_repository_uses_actual_codename_and_native_architecture(self):
        for codename, architecture in (("noble", "arm64"), ("questing", "amd64")):
            with self.subTest(codename=codename, architecture=architecture):
                self.release.write_text(f'ID=ubuntu\nVERSION_CODENAME="{codename}"\n')
                self.env["TEST_ARCH"] = architecture
                result = self.install()
                self.assertEqual(result.returncode, 0, result.stderr)
                source = (self.apt / "sources.list.d/docker.list").read_text()
                self.assertIn(f"arch={architecture} signed-by={self.apt}/keyrings/docker.asc", source)
                self.assertIn(f"https://download.docker.com/linux/ubuntu {codename} stable", source)
                self.assertNotIn("trusted=yes", source)
                calls = [json.loads(line) for line in self.trace.read_text().splitlines()]
                self.assertTrue(PACKAGES.issubset(set(calls[-1])))
                self.assertIn("--no-install-recommends", calls[-1])
                self.assertNotIn("--allow-unauthenticated", self.trace.read_text())

    def test_unsupported_image_architecture_and_invalid_codename_fail_before_apt(self):
        for release, architecture, expected in (
                ("ID=debian\nVERSION_CODENAME=trixie\n", "arm64", "requires an Ubuntu"),
                ("ID=ubuntu\nVERSION_CODENAME=noble\n", "riscv64", "Unsupported"),
                ("ID=ubuntu\n", "arm64", "invalid Ubuntu"),
                ('ID=ubuntu\nVERSION_CODENAME="noble other"\n', "arm64", "invalid Ubuntu")):
            with self.subTest(release=release, architecture=architecture):
                self.release.write_text(release)
                self.env["TEST_ARCH"] = architecture
                result = self.install()
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(expected, result.stderr)
                self.assertFalse(self.trace.exists())

    def test_signing_key_download_failure_stops_before_engine_installation(self):
        executable(self.bin / "curl", 'import sys\nsys.exit(22)\n')
        result = self.install()
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.apt / "sources.list.d/docker.list").exists())
        calls = [json.loads(line) for line in self.trace.read_text().splitlines()]
        self.assertTrue(all(not PACKAGES.intersection(call) for call in calls))

    def test_unavailable_release_is_not_silently_substituted(self):
        self.release.write_text("ID=ubuntu\nVERSION_CODENAME=future\n")
        self.env["FAIL_DOCKER_UPDATE"] = "1"
        result = self.install()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Ubuntu future", result.stderr)
        self.assertIn("no other codename is substituted", result.stderr)
        source = (self.apt / "sources.list.d/docker.list").read_text()
        self.assertIn("future stable", source)
        self.assertNotIn("noble", source)

    def test_package_export_preserves_links_and_excludes_databases(self):
        files = self.root / "package-files"
        files.mkdir()
        (files / "binary").write_text("synthetic runtime binary")
        (files / "alias").symlink_to("binary")
        before = self.root / "before"
        before.write_text("libsame\t1\nlibupgrade\t1\n")
        executable(self.bin / "dpkg-query", '''import json,os,sys
from pathlib import Path
if "-L" in sys.argv:
    Path(os.environ["TEST_TRACE"]).write_text(json.dumps(sys.argv[1:]))
    files=Path(os.environ["TEST_FILES"])
    print(files/"binary");print(files/"alias")
    print("/etc/group");print("/etc/passwd");print("/var/lib/dpkg/status")
elif any("Architecture" in arg for arg in sys.argv):print("docker-ce\\t29.test\\tarm64")
else:print("libsame\\t1\\nlibupgrade\\t2\\nlibnew\\t1")
''')
        self.env["TEST_FILES"] = str(files)
        dockerfile = (KIT / "kit.dockerfile").read_text()
        script = re.search(r"RUN set -eu; \\\n.*?(?=\n# Package hooks)", dockerfile, re.S).group(0)[4:]
        script = script.replace("/tmp/packages-before", str(before)).replace("/tmp/packages-after", str(self.root / "after"))
        script = script.replace("/out", str(self.root / "out"))
        result = subprocess.run(["bash", "-e", "-o", "pipefail", "-c", script], env=self.env,
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        copied = self.root / "out" / str(files).lstrip("/")
        self.assertTrue((copied / "alias").is_symlink())
        self.assertEqual((copied / "alias").read_text(), "synthetic runtime binary")
        for path in ("etc/group", "etc/passwd", "var/lib/dpkg/status"):
            self.assertFalse((self.root / "out" / path).exists())
        exported = set(json.loads(self.trace.read_text()))
        self.assertTrue(PACKAGES.issubset(exported))
        self.assertIn("libnew", exported)
        self.assertIn("libupgrade", exported)
        self.assertNotIn("libsame", exported)
        self.assertIn("29.test", (self.root / "out/usr/share/yallmo-docker/packages.tsv").read_text())


@unittest.skipUnless(shutil.which("timeout") and hasattr(socket, "AF_UNIX"), "GNU timeout and Unix sockets required")
class ReadinessTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="dc-", dir="/tmp")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.socket = self.root / "docker.sock"
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(str(self.socket))
        self.addCleanup(self.server.close)
        script = (KIT / "docker-sandbox-check").read_text().replace("/var/run/docker.sock", str(self.socket))
        script = script.replace("/usr/bin/docker", str(self.bin / "docker"))
        self.check = self.root / "check"
        self.check.write_text(script)
        executable(self.bin / "docker", '''import json,os,sys,time
from pathlib import Path
keys=["DOCKER_HOST","DOCKER_CONTEXT","DOCKER_TLS","DOCKER_TLS_VERIFY","DOCKER_CERT_PATH","DOCKER_API_VERSION"]
Path(os.environ["TEST_TRACE"]).write_text(json.dumps({"args":sys.argv[1:],"overrides":{k:os.environ[k] for k in keys if k in os.environ}}))
mode=os.environ.get("TEST_MODE","ready")
if mode=="hang":time.sleep(30)
if mode=="fail":print("synthetic socket permission denied",file=sys.stderr);sys.exit(1)
print("synthetic harmless warning",file=sys.stderr)
print(os.environ.get("TEST_DATA_ROOT","/var/lib/docker"))
''')
        executable(self.bin / "id", 'print("4242")\n')
        executable(self.bin / "stat", 'import os\nprint(os.environ.get("TEST_PERMISSIONS","0:4242:660"))\n')
        self.env = {**os.environ, "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
                    "TEST_TRACE": str(self.root / "trace.json"),
                    **{key: "synthetic-remote-override" for key in (
                        "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_TLS", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH", "DOCKER_API_VERSION")}}

    def call(self, *args):
        return subprocess.run(["bash", str(self.check), *args], env=self.env, capture_output=True, text=True, timeout=5)

    def test_success_requires_local_server_response_and_ignores_remote_client_overrides(self):
        result = self.call("1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("engine ready", result.stdout)
        recorded = json.loads((self.root / "trace.json").read_text())
        self.assertEqual(recorded["args"], ["--host", f"unix://{self.socket}", "info", "--format", "{{.DockerRootDir}}"])
        self.assertEqual(recorded["overrides"], {})
        # stderr warnings on a successful info call must not corrupt the data root.
        self.assertNotIn("harmless warning", result.stdout)

    def test_missing_unsafe_socket_or_unexpected_engine_is_never_ready(self):
        for permissions in ("1000:4242:660", "0:0:660", "0:4242:666"):
            with self.subTest(permissions=permissions):
                self.env["TEST_PERMISSIONS"] = permissions
                result = self.call("1")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("root:agent mode 0660", result.stderr)
        self.env.pop("TEST_PERMISSIONS")
        self.env["TEST_DATA_ROOT"] = "/unexpected"
        self.assertIn("Unexpected engine data root", self.call("1").stderr)
        self.env.pop("TEST_DATA_ROOT")
        self.socket.unlink()
        self.assertNotEqual(self.call("1").returncode, 0)

    def test_failure_and_hung_cli_are_bounded_and_do_not_start_a_daemon(self):
        for mode in ("fail", "hang"):
            with self.subTest(mode=mode):
                self.env["TEST_MODE"] = mode
                start = time.monotonic()
                result = self.call("1")
                self.assertLess(time.monotonic() - start, 3)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("did not become usable within 1s", result.stderr)
                if mode == "fail":
                    self.assertIn("synthetic socket permission denied", result.stderr)
                self.assertTrue(self.socket.exists())

    def test_argument_validation_and_help_do_not_contact_an_engine(self):
        self.assertEqual(self.call("--help").returncode, 0)
        for arguments in (("0",), ("301",), ("-1",), ("abc",), ("01",), ("1", "extra")):
            self.assertEqual(self.call(*arguments).returncode, 2)
        self.assertFalse((self.root / "trace.json").exists())


if __name__ == "__main__":
    unittest.main()
