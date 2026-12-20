"""Allowlisted app environment: public proxy credentials and trust settings only."""
import re
import urllib.parse


def environment(source):
    values = {}
    for key, sentinel in (("YALLMO_SBX_OPENAI_ACCESS_TOKEN", "oai-oat01-proxy-managed"),
                          ("YALLMO_SBX_OPENAI_REFRESH_TOKEN", "oai-ort01-proxy-managed")):
        if source.get(key, sentinel) != sentinel:
            raise ValueError("Refusing non-sentinel sandbox credentials; no credentials copied")
        values[key] = sentinel
    deepseek_key = "YALLMO_SBX_DEEPSEEK_TOKEN"
    if deepseek_key in source:
        if source[deepseek_key] != "sbx-cs-deepseek-proxy-managed":
            raise ValueError("Refusing non-sentinel sandbox credentials; no credentials copied")
        values[deepseek_key] = source[deepseek_key]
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
