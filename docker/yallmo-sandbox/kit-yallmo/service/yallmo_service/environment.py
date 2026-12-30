"""Build trusted runtime defaults and forward the agent's Yallmo settings separately."""
import os
from pathlib import Path
import re
import sys
import tempfile
import urllib.parse


def environment(source):
    values = {}
    proxies = {}
    for key in ("HTTP_PROXY", "HTTPS_PROXY"):
        value = source.get(key) or source.get(key.lower()) or ""
        try:
            uri = urllib.parse.urlsplit(value)
            valid = (uri.scheme == "http" and uri.hostname and uri.port and uri.username is None and
                     not uri.password and not uri.query and not uri.fragment and uri.path in {"", "/"} and
                     re.fullmatch(r"[A-Za-z0-9_.:-]+", uri.hostname) and
                     not any(character in value for character in '\n\r\x00"\\'))
        except ValueError:
            valid = False
        if not valid:
            raise ValueError(f"{key} must be a credential-free HTTP sandbox proxy URL with an explicit port")
        values[key] = values[key.lower()] = value
        proxies[key] = uri
    http, https = proxies["HTTP_PROXY"], proxies["HTTPS_PROXY"]
    values.update({
        "HOME": "/home/agent", "XDG_RUNTIME_DIR": "/run/user/1000",
        "JAVA_HOME": "/opt/java/openjdk", "BASH_ENV": "/usr/local/libexec/coursier-env.sh",
        "PATH": "/opt/java/openjdk/bin:/usr/local/bin:/usr/bin:/bin", "TMPDIR": "/tmp",
        "NO_PROXY": "localhost,127.0.0.1,::1", "no_proxy": "localhost,127.0.0.1,::1",
        "YALLMO_SBX_HTTP_PROXY": "true", "SSL_CERT_FILE": "/etc/ssl/certs/ca-certificates.crt",
        "CURL_CA_BUNDLE": "/etc/ssl/certs/ca-certificates.crt",
        "REQUESTS_CA_BUNDLE": "/etc/ssl/certs/ca-certificates.crt",
        "NODE_EXTRA_CA_CERTS": "/etc/ssl/certs/ca-certificates.crt",
        "JAVA_TOOL_OPTIONS": (f"-Dhttp.proxyHost={http.hostname} -Dhttp.proxyPort={http.port} "
                              f"-Dhttps.proxyHost={https.hostname} -Dhttps.proxyPort={https.port} "
                              "-Dhttp.nonProxyHosts=localhost|127.*|[::1] "
                              "-Djavax.net.ssl.trustStore=/opt/java/openjdk/lib/security/cacerts"),
    })
    return values


def write_workload_environment(source, target):
    """Publish the current workload's YALLMO_* variables to the user unit only."""
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=target.parent,
                                         prefix=".yallmo-workload-", delete=False) as stream:
            temporary = Path(stream.name)
            for key, value in source.items():
                if re.fullmatch(r"YALLMO_[A-Za-z0-9_]*", key):
                    # EnvironmentFile uses double-quoted shell-style escapes, without expansion.
                    escaped = value.replace("\\", "\\\\").replace('"', '\\"')
                    stream.write(f'{key}="{escaped}"\n')
        temporary.replace(target)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    try:
        write_workload_environment(os.environ, Path(sys.argv[1]))
    except (OSError, UnicodeError):
        sys.exit("Could not publish Yallmo workload environment.")
