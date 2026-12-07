# syntax=docker/dockerfile:1
ARG YALLMO_IMAGE
FROM ${YALLMO_IMAGE} AS docker-build
SHELL ["/bin/bash", "-o", "pipefail", "-c"]
USER root
# One engine/configuration owner. Never overwrite another provider silently.
RUN if command -v dockerd >/dev/null || test -e /etc/docker/daemon.json; then \
      echo 'The workload already supplies Docker or daemon.json; select one Docker provider.' >&2; exit 1; \
    fi
# Adapt the signed-package installation from the upstream ubuntu-docker example,
# but use this workload's Ubuntu codename, not a hard-coded noble repository.
RUN <<'INSTALL_DOCKER'
set -eu
. /etc/os-release
if [ "$ID" != ubuntu ]; then
    echo 'kit-docker requires an Ubuntu workload image.' >&2
    exit 1
fi
case "${VERSION_CODENAME:-}" in
    ''|*[!a-z0-9-]*) echo 'Missing or invalid Ubuntu VERSION_CODENAME.' >&2; exit 1 ;;
esac
architecture="$(dpkg --print-architecture)"
case "$architecture" in
    amd64|arm64) ;;
    *) echo "Unsupported Docker kit architecture: $architecture" >&2; exit 1 ;;
esac
dpkg-query -W -f='${binary:Package}\t${Version}\n' | LC_ALL=C sort > /tmp/packages-before
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates curl iptables iproute2
install -m 0755 -d /etc/apt/keyrings
curl --fail --silent --show-error --location --retry 3 --connect-timeout 20 --max-time 120 \
    https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
chmod 0644 /etc/apt/keyrings/docker.asc
printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu %s stable\n' \
    "$architecture" "$VERSION_CODENAME" > /etc/apt/sources.list.d/docker.list
if ! apt-get update; then
    echo "Check Docker repository support for Ubuntu $VERSION_CODENAME and builder network access; no other codename is substituted." >&2
    exit 1
fi
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
INSTALL_DOCKER
# A mixin exports package files, not a replacement OS or dpkg/user/group database.
# Runtime updates are made by rebuilding the kit, not by overlaying apt metadata.
RUN set -eu; \
    dpkg-query -W -f='${binary:Package}\t${Version}\n' | LC_ALL=C sort > /tmp/packages-after; \
    mkdir -p /out/usr/share/yallmo-docker; \
    dpkg-query -W -f='${binary:Package}\t${Version}\t${Architecture}\n' \
      docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin \
      > /out/usr/share/yallmo-docker/packages.tsv; \
    { printf '%s\n' ca-certificates iptables iproute2 docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin; \
      LC_ALL=C comm -13 /tmp/packages-before /tmp/packages-after | cut -f1; } \
      | LC_ALL=C sort -u | xargs -r dpkg-query -L \
      | while IFS= read -r file; do \
          case "$file" in \
            /etc/passwd|/etc/group|/etc/shadow|/etc/gshadow|/etc/subuid|/etc/subgid|/var/lib/dpkg/*|/var/lib/apt/*) continue ;; \
          esac; \
          if [ -f "$file" ] || [ -L "$file" ]; then \
            parent="$(readlink -f "$(dirname "$file")")"; \
            mkdir -p "/out$parent"; \
            cp -a "$file" "/out$parent/"; \
          fi; \
        done
# Package hooks generate the CA store and alternatives links; dpkg -L omits them.
RUN mkdir -p /out/etc/ssl/certs /out/usr/sbin \
    && cp -a /etc/ssl/certs/. /out/etc/ssl/certs/ \
    && for tool in iptables iptables-save iptables-restore ip6tables ip6tables-save ip6tables-restore; do \
         ln -sf xtables-nft-multi "/out/usr/sbin/$tool"; \
       done
COPY --chmod=755 docker-sandbox-check /out/usr/local/bin/docker-sandbox-check
COPY daemon.json /out/etc/docker/daemon.json
# Validate the actual exported delta on a fresh workload layer, not merely the
# build stage with its complete apt installation. No engine is started at build.
FROM ${YALLMO_IMAGE} AS docker-check
USER root
COPY --from=docker-build /out/ /
RUN /usr/sbin/iptables --version \
    && /usr/sbin/ip6tables --version \
    && /usr/sbin/ip -Version \
    && /usr/bin/dockerd --validate --config-file=/etc/docker/daemon.json \
    && /bin/bash -n /usr/local/bin/docker-sandbox-check
USER agent
RUN /usr/bin/docker --version \
    && /usr/bin/dockerd --version \
    && containerd --version \
    && containerd-shim-runc-v2 -v \
    && ctr --version \
    && runc --version \
    && /usr/libexec/docker/docker-init --version \
    && /usr/bin/docker buildx version \
    && /usr/bin/docker compose version \
    && docker-sandbox-check --help
RUN touch /tmp/docker-kit-checked

# Explicit mixin labels merge into the assembled workload (v3 spec section 10).
# Keep all workload launch settings intact; SBX, not a kit hook, owns dockerd.
FROM scratch
LABEL com.docker.sandboxes.start-docker="true"
COPY --from=docker-build /out/ /
COPY --from=docker-check /tmp/docker-kit-checked /usr/share/yallmo-docker/build-checked
