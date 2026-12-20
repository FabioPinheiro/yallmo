# syntax=docker/dockerfile:1

# Rolling, Ubuntu-based Temurin default (currently JDK 25). This is NOT a Docker Hardened Image.
# `latest` can change the JDK/Ubuntu release: native amd64/arm64 smoke tests are the compatibility gate.
FROM eclipse-temurin:latest AS base
SHELL ["/bin/bash", "-o", "pipefail", "-c"]
USER root
RUN apt-get update \
    && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends \
    bash ca-certificates curl git jq libatomic1 openssh-client python3 python3-pip python3-venv \
    ripgrep tini unzip util-linux xz-utils \
    && ln -sf /usr/bin/python3 /usr/local/bin/python \
    && rm -rf /var/lib/apt/lists/*
# Ubuntu may already reserve UID/GID 1000. Reuse that account, as required by Docker Sandbox.
RUN if getent passwd 1000 >/dev/null; then \
    old_user="$(getent passwd 1000 | cut -d: -f1)"; \
    usermod --login agent --home /home/agent --move-home "$old_user"; \
    else useradd --uid 1000 --user-group --create-home --shell /bin/bash agent; fi \
    && usermod --shell /bin/bash agent \
    && if [[ "$(id -gn agent)" != agent ]]; then groupmod --new-name agent "$(id -gn agent)"; fi \
    && mkdir -p /home/agent/.cache/coursier /home/agent/.sbt /home/agent/.ivy2 /home/agent/.npm \
    /data /config /workspace /opt/yallmo \
    && chown -R agent:agent /home/agent \
    && chown agent:agent /data /config /workspace /opt/yallmo
# Home/cache ownership is established at image build time only; never chown mounted workspaces at startup.
ENV HOME=/home/agent \
    XDG_CACHE_HOME=/home/agent/.cache
WORKDIR /workspace

# Node's rolling official binary is glibc-compatible with this Ubuntu base.
FROM node:latest AS node
FROM base AS toolchain
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules /usr/local/lib/node_modules
RUN ln -s /usr/local/lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && ln -s /usr/local/lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx
# FIXME: Once an official npm release bundles patched tar 8 and migrates all its consumers, remove
# npm-tar8.patch and the manual tar replacement below, restore npm@latest, and remove the patch allowlist/docs.
# Track upstream: https://github.com/npm/cli/issues/10404
# Temporary downstream migration: published npm still bundles vulnerable tar 7. A tar-only override breaks
# package installation, so pin npm and adapt all its tar consumers before replacing tar. See README-DOCKER.md.
# Vendored patches are checked against the exact release; do not fetch or apply moving upstream branches.
COPY docker/image/npm-tar8.patch /tmp/npm-tar8.patch
RUN set -eu; \
    export HOME=/root XDG_CACHE_HOME=/root/.cache; \
    npm install --global --ignore-scripts --registry=https://registry.npmjs.org/ npm@12.2.3; \
    npm_dir="$(npm root --global)/npm"; \
    temporary="$(mktemp -d)"; \
    npm install --prefix "$temporary" --ignore-scripts --no-audit --no-fund \
    --registry=https://registry.npmjs.org/ tar@8.1.3; \
    git -C "$npm_dir" apply --check /tmp/npm-tar8.patch; \
    git -C "$npm_dir" apply /tmp/npm-tar8.patch; \
    rm -rf "$npm_dir/node_modules/tar"; \
    cp -a "$temporary/node_modules/tar" "$npm_dir/node_modules/tar"; \
    npm cache clean --force; \
    rm -rf "$temporary" /tmp/npm-tar8.patch
COPY docker/image/install-sbt.py docker/image/install-coursier.py /tmp/
# Keep all image-built launchers and the public artifacts they reference outside /root.
RUN HOME=/root XDG_CACHE_HOME=/root/.cache python3 /tmp/install-sbt.py \
    && python3 /tmp/install-coursier.py \
    && mkdir -p /usr/share/coursier/bin \
    && HOME=/root XDG_CACHE_HOME=/usr/share/coursier/bootstrap/xdg \
    COURSIER_CACHE=/usr/share/coursier/bootstrap/cache \
    COURSIER_ARCHIVE_CACHE=/usr/share/coursier/bootstrap/arc \
    COURSIER_JVM_CACHE=/usr/share/coursier/bootstrap/jvm \
    /usr/share/coursier/cs install --dir /usr/share/coursier/bin --jvm system scala-cli \
    # Use Scala CLI for scala too, without the Scala distribution's bundled offline repository. \
    && ln -s scala-cli /usr/share/coursier/bin/scala \
    && chmod -R a+rX,go-w /usr/share/coursier /opt/sbt \
    && rm /tmp/install-sbt.py /tmp/install-coursier.py
COPY --chmod=755 docker/image/coursier-env.sh docker/image/coursier-tool.sh /usr/local/libexec/
# Never make shared executables/JARs writable by other users. Each UID gets private writable state.
RUN install -d -m 1777 /var/cache/coursier \
    && for tool in cs scala scala-cli sbt; do \
    ln -sf /usr/local/libexec/coursier-tool.sh "/usr/local/bin/$tool"; \
    done \
    && printf '\nsource /usr/local/libexec/coursier-env.sh\n' >> /etc/bash.bashrc
ENV BASH_ENV=/usr/local/libexec/coursier-env.sh

FROM toolchain AS build
WORKDIR /build
RUN chown agent:agent /build
# Only source/build inputs enter the context. Never embed secrets in those allowed files.
COPY --chown=agent:agent . .
USER agent
# Fail early on home/cache permissions, before downloading the sbt launcher as the non-root user.
RUN test -w "$HOME" && test -w "$XDG_CACHE_HOME/coursier" \
    && npm --prefix web-harness/vite ci
RUN sbt --server -no-server 'dockerStage'

# One published image: application plus Scala CLI/sbt/Node. Metals, Bloop and Pi belong to the Sandbox kit.
FROM toolchain AS runtime
# Ubuntu's Rockcraft base ships Pebble outside apt. Yallmo uses tini instead. Removed becuase of vulnerabilities (v1.33.2)
RUN rm -f /usr/bin/pebbl
COPY --from=build /build/target/docker/lib /opt/yallmo/lib
COPY --chmod=755 docker/image/entrypoint.sh /usr/local/bin/yallmo
ENV NODE_EXTRA_CA_CERTS=/etc/ssl/certs/ca-certificates.crt
USER agent
WORKDIR /workspace
# Offline scalamode also needs its pinned compiler/dependency cache; provisioning remains pending.
EXPOSE 8080
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/yallmo"]
CMD ["server"]
